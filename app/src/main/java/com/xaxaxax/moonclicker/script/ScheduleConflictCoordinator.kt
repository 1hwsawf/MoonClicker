package com.xaxaxax.moonclicker.script

import kotlinx.coroutines.CancellationException
import timber.log.Timber

/**
 * 定时任务触发时的并发冲突处理策略（目标显示器被其他脚本占用或本脚本已在运行）。
 */
enum class ScheduleConflictPolicy(val label: String) {
    /** 跳过本次定时触发，并落盘告警日志（默认，向后兼容旧行为）。 */
    SKIP("跳过"),

    /** 停止冲突中的脚本（自身或占用目标显示器的脚本），等待退出后重新启动。 */
    RESTART("重启"),

    /** 加入等待队列，在后续调度心跳中自动重试直至成功或超时自动取消。 */
    QUEUE("排队"),
    ;

    companion object {
        fun parseOrNull(raw: String?): ScheduleConflictPolicy? {
            val token = raw?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return null
            return entries.firstOrNull { it.name == token }
        }

        fun parseOrDefault(raw: String?, default: ScheduleConflictPolicy = SKIP): ScheduleConflictPolicy =
            parseOrNull(raw) ?: default
    }
}

/** 定时任务触发前校验的系统环境快照（充电状态与 Wi-Fi 连接状态）。 */
data class ScheduleEnvironmentSnapshot(
    val isCharging: Boolean = true,
    val isWifiConnected: Boolean = true,
)

/** 解耦 Android 系统服务的环境状态提供器，便于 JVM 契约单测确定性注入。 */
fun interface ScheduleEnvironmentProvider {
    fun snapshot(): ScheduleEnvironmentSnapshot
}

/** 定时任务执行结果通知回调接口，默认空实现以便无 Android 上下文单测。 */
fun interface ScheduleResultNotifier {
    fun notifyResult(scriptId: String, title: String, detail: String, isSuccess: Boolean)
}

/** 定时并发调度器所需的最小执行端口，解耦 Android Context 与 ScriptSession 便于契约单测。 */
interface ScheduleExecutionPort {
    fun isRunning(scriptId: String): Boolean
    suspend fun start(scriptId: String): ScriptStartOutcome
    suspend fun stopAndAwait(scriptId: String)
}

enum class ScheduleDispatchStatus {
    STARTED,
    RESTARTED,
    SKIPPED_ALREADY_RUNNING,
    SKIPPED_DISPLAY_BUSY,
    SKIPPED_CONDITION_UNMET,
    QUEUED,
    QUEUE_EXPIRED,
    FAILED,
}

data class ScheduleDispatchResult(
    val status: ScheduleDispatchStatus,
    val detail: String,
    /** 若策略为 QUEUE 且仍需等待，则为非 0 的入队时间戳；已执行/跳过/超时则为 0。 */
    val queuedAtMs: Long = 0L,
    /** 若本次成功启动且配置了最长运行时长，返回计算后的自动停止截止时间戳；否则 0。 */
    val autoStopAtMs: Long = 0L,
    /** 若本次失败并安排了自动重试，记录已安排的重试次数（1..maxRetryCount）；否则 0。 */
    val pendingRetryCount: Int = 0,
    /** 若本次失败并安排了自动重试，记录下一次重试的毫秒时间戳；否则 0。 */
    val nextRetryAtMs: Long = 0L,
)

/**
 * 定时任务并发冲突、条件约束、失败自动重试与结果通知协调器（AUD-D1 + M5-4）：
 * - 触发前校验充电（`requireCharging`）与 Wi-Fi（`requireWifi`）条件约束，不满足时跳过并落盘告警。
 * - 统一处理 `AlreadyRunning` 与 `DisplayBusy` 两类并发冲突（`SKIP` / `RESTART` / `QUEUE`）。
 * - 启动失败时按 `maxRetryCount` 与 `retryDelaySeconds` 自动安排重试并在重试耗尽或成功时发出结果通知。
 * - 所有冲突、条件跳过、重试、入队、出队与超时事件均落盘至 [PersistentLogStore]，杜绝黑盒静默失败。
 */
class ScheduleConflictCoordinator(
    private val port: ScheduleExecutionPort,
    private val logStore: PersistentLogStore,
    private val environmentProvider: ScheduleEnvironmentProvider = ScheduleEnvironmentProvider {
        ScheduleEnvironmentSnapshot(isCharging = true, isWifiConnected = true)
    },
    private val resultNotifier: ScheduleResultNotifier = ScheduleResultNotifier { _, _, _, _ -> },
) {
    /** 首次命中定时触发点时分发启动请求。 */
    suspend fun dispatchScheduledStart(
        schedule: ScriptSchedule,
        nowMs: Long,
    ): ScheduleDispatchResult = executeAttempt(
        schedule = schedule,
        nowMs = nowMs,
        existingQueuedAtMs = 0L,
        fromQueue = false,
        retryAttempt = 0,
    )

    /** 调度心跳中评估处于排队状态的任务：超时则自动取消，否则重试启动。 */
    suspend fun processQueuedRetry(
        schedule: ScriptSchedule,
        nowMs: Long,
    ): ScheduleDispatchResult {
        val queuedAt = schedule.queuedAtMs
        if (queuedAt <= 0L) {
            return ScheduleDispatchResult(
                status = ScheduleDispatchStatus.FAILED,
                detail = "无待排队任务",
            )
        }
        val timeoutMs = schedule.queueTimeoutMinutes
            .coerceIn(1, ScriptSchedule.MAX_DURATION_LIMIT_MINUTES) * 60_000L
        if (nowMs - queuedAt >= timeoutMs) {
            val detail = "排队超时 (${schedule.queueTimeoutMinutes} 分钟)，已自动取消本次定时触发"
            logStore.appendSystem(schedule.scriptId, "SCHEDULER", "WARN $detail", nowMs)
            maybeNotify(schedule, "定时任务排队超时：${schedule.scriptId}", detail, isSuccess = false, nowMs = nowMs)
            return ScheduleDispatchResult(
                status = ScheduleDispatchStatus.QUEUE_EXPIRED,
                detail = detail,
                queuedAtMs = 0L,
            )
        }
        return executeAttempt(
            schedule = schedule,
            nowMs = nowMs,
            existingQueuedAtMs = queuedAt,
            fromQueue = true,
            retryAttempt = 0,
        )
    }

    /** 调度心跳中执行失败后的自动重试（attempt 从 1 开始递增）。 */
    suspend fun processFailureRetry(
        schedule: ScriptSchedule,
        nowMs: Long,
    ): ScheduleDispatchResult {
        val attempt = schedule.pendingRetryCount.coerceAtLeast(1)
        return executeAttempt(
            schedule = schedule,
            nowMs = nowMs,
            existingQueuedAtMs = 0L,
            fromQueue = false,
            retryAttempt = attempt,
        )
    }

    private suspend fun executeAttempt(
        schedule: ScriptSchedule,
        nowMs: Long,
        existingQueuedAtMs: Long,
        fromQueue: Boolean,
        retryAttempt: Int,
    ): ScheduleDispatchResult {
        val scriptId = schedule.scriptId
        val unmetReasons = evaluateUnmetConditions(schedule, nowMs)
        if (unmetReasons.isNotEmpty()) {
            val detail = "条件约束未满足（需要${unmetReasons.joinToString("、")}），跳过本次定时触发"
            logStore.appendSystem(scriptId, "SCHEDULER", "WARN $detail", nowMs)
            maybeNotify(schedule, "定时任务已跳过：$scriptId", detail, isSuccess = false, nowMs = nowMs)
            return ScheduleDispatchResult(
                status = ScheduleDispatchStatus.SKIPPED_CONDITION_UNMET,
                detail = detail,
                queuedAtMs = 0L,
                pendingRetryCount = 0,
                nextRetryAtMs = 0L,
            )
        }

        val alreadyRunning = runCatching { port.isRunning(scriptId) }
            .onFailure { Timber.w(it, "ScheduleConflictCoordinator isRunning failed for %s", scriptId) }
            .getOrDefault(false)
        if (alreadyRunning) {
            return handleSelfConflict(schedule, nowMs, existingQueuedAtMs, fromQueue, retryAttempt)
        }

        val outcome = safeStart(scriptId)
        return when (outcome) {
            ScriptStartOutcome.Started -> {
                val autoStop = computeAutoStop(schedule, nowMs)
                val msg = when {
                    retryAttempt > 0 -> "第 $retryAttempt 次自动重试启动脚本成功"
                    fromQueue -> "排队等待结束，已成功启动脚本"
                    else -> "定时触发启动脚本成功"
                }
                logStore.appendSystem(scriptId, "SCHEDULER", msg, nowMs)
                maybeNotify(schedule, "定时任务已启动：$scriptId", msg, isSuccess = true, nowMs = nowMs)
                ScheduleDispatchResult(
                    status = ScheduleDispatchStatus.STARTED,
                    detail = msg,
                    queuedAtMs = 0L,
                    autoStopAtMs = autoStop,
                    pendingRetryCount = 0,
                    nextRetryAtMs = 0L,
                )
            }

            ScriptStartOutcome.AlreadyRunning ->
                handleSelfConflict(schedule, nowMs, existingQueuedAtMs, fromQueue, retryAttempt)

            is ScriptStartOutcome.DisplayBusy ->
                handleDisplayBusy(schedule, outcome, nowMs, existingQueuedAtMs, fromQueue, retryAttempt)

            is ScriptStartOutcome.Failed ->
                handleFailure(schedule, "定时启动失败：${outcome.message}", nowMs, retryAttempt)
        }
    }

    private suspend fun safeStart(scriptId: String): ScriptStartOutcome = try {
        port.start(scriptId)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Timber.w(e, "ScheduleConflictCoordinator port.start threw for %s", scriptId)
        ScriptStartOutcome.Failed(e.message ?: e.javaClass.simpleName)
    }

    private suspend fun safeStopAndAwait(scriptId: String): Throwable? = try {
        port.stopAndAwait(scriptId)
        null
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        Timber.w(e, "ScheduleConflictCoordinator port.stopAndAwait threw for %s", scriptId)
        e
    }

    private fun evaluateUnmetConditions(schedule: ScriptSchedule, nowMs: Long): List<String> {
        if (!schedule.requireCharging && !schedule.requireWifi) return emptyList()
        val env = runCatching { environmentProvider.snapshot() }
            .onFailure {
                Timber.w(it, "Failed to query schedule environment snapshot for %s", schedule.scriptId)
                logStore.appendSystem(
                    schedule.scriptId,
                    "SCHEDULER",
                    "WARN 环境状态检测异常，按条件未满足保守跳过：${it.message ?: it.javaClass.simpleName}",
                    nowMs,
                )
            }
            .getOrNull()
            ?: ScheduleEnvironmentSnapshot(isCharging = false, isWifiConnected = false)
        return buildList {
            if (schedule.requireCharging && !env.isCharging) add("充电中")
            if (schedule.requireWifi && !env.isWifiConnected) add("连接 Wi-Fi")
        }
    }

    private fun handleFailure(
        schedule: ScriptSchedule,
        baseMessage: String,
        nowMs: Long,
        retryAttempt: Int,
    ): ScheduleDispatchResult {
        val scriptId = schedule.scriptId
        val maxRetries = schedule.maxRetryCount.coerceIn(0, ScriptSchedule.MAX_RETRY_COUNT)
        val delaySec = schedule.retryDelaySeconds.coerceIn(
            ScriptSchedule.MIN_RETRY_DELAY_SECONDS,
            ScriptSchedule.MAX_RETRY_DELAY_SECONDS,
        )
        if (maxRetries > 0 && retryAttempt < maxRetries) {
            val nextAttempt = retryAttempt + 1
            val nextRetryAt = nowMs + delaySec * 1000L
            val msg = "$baseMessage（已安排第 $nextAttempt/$maxRetries 次自动重试，${delaySec} 秒后执行）"
            logStore.appendSystem(scriptId, "SCHEDULER", "WARN $msg", nowMs)
            return ScheduleDispatchResult(
                status = ScheduleDispatchStatus.FAILED,
                detail = msg,
                queuedAtMs = 0L,
                pendingRetryCount = nextAttempt,
                nextRetryAtMs = nextRetryAt,
            )
        }

        val finalMsg = if (maxRetries > 0 && retryAttempt > 0) {
            "$baseMessage（已连续重试 $retryAttempt/$maxRetries 次仍失败，放弃本次触发）"
        } else {
            baseMessage
        }
        logStore.appendSystem(scriptId, "SCHEDULER", "ERROR $finalMsg", nowMs)
        maybeNotify(schedule, "定时任务启动失败：$scriptId", finalMsg, isSuccess = false, nowMs = nowMs)
        return ScheduleDispatchResult(
            status = ScheduleDispatchStatus.FAILED,
            detail = finalMsg,
            queuedAtMs = 0L,
            pendingRetryCount = 0,
            nextRetryAtMs = 0L,
        )
    }

    private suspend fun handleSelfConflict(
        schedule: ScriptSchedule,
        nowMs: Long,
        existingQueuedAtMs: Long,
        fromQueue: Boolean,
        retryAttempt: Int,
    ): ScheduleDispatchResult {
        val scriptId = schedule.scriptId
        return when (schedule.conflictPolicy) {
            ScheduleConflictPolicy.SKIP -> {
                val msg = "并发冲突(SKIP)：脚本已在运行中，跳过本次定时触发"
                logStore.appendSystem(scriptId, "SCHEDULER", "WARN $msg", nowMs)
                ScheduleDispatchResult(
                    status = ScheduleDispatchStatus.SKIPPED_ALREADY_RUNNING,
                    detail = msg,
                )
            }

            ScheduleConflictPolicy.RESTART -> {
                logStore.appendSystem(
                    scriptId,
                    "SCHEDULER",
                    "WARN 并发冲突(RESTART)：脚本已在运行，先停止旧实例再重启",
                    nowMs,
                )
                val stopErr = safeStopAndAwait(scriptId)
                if (stopErr != null) {
                    return handleFailure(
                        schedule,
                        "并发冲突(RESTART) 停止旧实例失败：${stopErr.message ?: stopErr.javaClass.simpleName}",
                        nowMs,
                        retryAttempt,
                    )
                }
                when (val retry = safeStart(scriptId)) {
                    ScriptStartOutcome.Started -> {
                        val autoStop = computeAutoStop(schedule, nowMs)
                        val msg = "并发冲突(RESTART)：已成功重启脚本"
                        logStore.appendSystem(scriptId, "SCHEDULER", msg, nowMs)
                        maybeNotify(schedule, "定时任务已重启：$scriptId", msg, isSuccess = true, nowMs = nowMs)
                        ScheduleDispatchResult(
                            status = ScheduleDispatchStatus.RESTARTED,
                            detail = msg,
                            autoStopAtMs = autoStop,
                        )
                    }
                    is ScriptStartOutcome.DisplayBusy ->
                        handleFailure(
                            schedule,
                            "并发冲突(RESTART) 重启失败：显示器 ${retry.displayId} 仍被 ${retry.scriptId} 占用",
                            nowMs,
                            retryAttempt,
                        )
                    ScriptStartOutcome.AlreadyRunning ->
                        handleFailure(
                            schedule,
                            "并发冲突(RESTART) 重启失败：旧实例未能在超时内退出",
                            nowMs,
                            retryAttempt,
                        )
                    is ScriptStartOutcome.Failed ->
                        handleFailure(
                            schedule,
                            "并发冲突(RESTART) 重启失败：${retry.message}",
                            nowMs,
                            retryAttempt,
                        )
                }
            }

            ScheduleConflictPolicy.QUEUE -> {
                val qTs = if (existingQueuedAtMs > 0L) existingQueuedAtMs else nowMs
                val msg = "并发冲突(QUEUE)：脚本已在运行中，保持排队等待（超时 ${schedule.queueTimeoutMinutes} 分钟）"
                if (!fromQueue) {
                    logStore.appendSystem(scriptId, "SCHEDULER", "WARN $msg", nowMs)
                }
                ScheduleDispatchResult(
                    status = ScheduleDispatchStatus.QUEUED,
                    detail = msg,
                    queuedAtMs = qTs,
                )
            }
        }
    }

    private suspend fun handleDisplayBusy(
        schedule: ScriptSchedule,
        busy: ScriptStartOutcome.DisplayBusy,
        nowMs: Long,
        existingQueuedAtMs: Long,
        fromQueue: Boolean,
        retryAttempt: Int,
    ): ScheduleDispatchResult {
        val scriptId = schedule.scriptId
        return when (schedule.conflictPolicy) {
            ScheduleConflictPolicy.SKIP -> {
                val msg = "并发冲突(SKIP)：显示器 ${busy.displayId} 正被「${busy.scriptId}」占用，跳过本次定时触发"
                logStore.appendSystem(scriptId, "SCHEDULER", "WARN $msg", nowMs)
                ScheduleDispatchResult(
                    status = ScheduleDispatchStatus.SKIPPED_DISPLAY_BUSY,
                    detail = msg,
                )
            }

            ScheduleConflictPolicy.RESTART -> {
                logStore.appendSystem(
                    scriptId,
                    "SCHEDULER",
                    "WARN 并发冲突(RESTART)：显示器 ${busy.displayId} 被「${busy.scriptId}」占用，停止占用脚本后启动",
                    nowMs,
                )
                val stopErr = safeStopAndAwait(busy.scriptId)
                if (stopErr != null) {
                    return handleFailure(
                        schedule,
                        "并发冲突(RESTART) 停止占用脚本「${busy.scriptId}」失败：${stopErr.message ?: stopErr.javaClass.simpleName}",
                        nowMs,
                        retryAttempt,
                    )
                }
                when (val retry = safeStart(scriptId)) {
                    ScriptStartOutcome.Started -> {
                        val autoStop = computeAutoStop(schedule, nowMs)
                        val msg = "并发冲突(RESTART)：已释放显示器 ${busy.displayId} 并成功启动脚本"
                        logStore.appendSystem(scriptId, "SCHEDULER", msg, nowMs)
                        maybeNotify(schedule, "定时任务已重启：$scriptId", msg, isSuccess = true, nowMs = nowMs)
                        ScheduleDispatchResult(
                            status = ScheduleDispatchStatus.RESTARTED,
                            detail = msg,
                            autoStopAtMs = autoStop,
                        )
                    }
                    is ScriptStartOutcome.DisplayBusy ->
                        handleFailure(
                            schedule,
                            "并发冲突(RESTART) 失败：显示器 ${retry.displayId} 仍被「${retry.scriptId}」占用",
                            nowMs,
                            retryAttempt,
                        )
                    ScriptStartOutcome.AlreadyRunning ->
                        handleFailure(
                            schedule,
                            "并发冲突(RESTART) 失败：脚本已在运行中",
                            nowMs,
                            retryAttempt,
                        )
                    is ScriptStartOutcome.Failed ->
                        handleFailure(
                            schedule,
                            "并发冲突(RESTART) 失败：${retry.message}",
                            nowMs,
                            retryAttempt,
                        )
                }
            }

            ScheduleConflictPolicy.QUEUE -> {
                val qTs = if (existingQueuedAtMs > 0L) existingQueuedAtMs else nowMs
                val msg = "并发冲突(QUEUE)：显示器 ${busy.displayId} 正被「${busy.scriptId}」占用，已加入等待队列（超时 ${schedule.queueTimeoutMinutes} 分钟）"
                if (!fromQueue) {
                    logStore.appendSystem(scriptId, "SCHEDULER", "WARN $msg", nowMs)
                }
                ScheduleDispatchResult(
                    status = ScheduleDispatchStatus.QUEUED,
                    detail = msg,
                    queuedAtMs = qTs,
                )
            }
        }
    }

    private fun maybeNotify(
        schedule: ScriptSchedule,
        title: String,
        detail: String,
        isSuccess: Boolean,
        nowMs: Long,
    ) {
        if (!schedule.notifyOnResult) return
        runCatching { resultNotifier.notifyResult(schedule.scriptId, title, detail, isSuccess) }
            .onFailure {
                Timber.w(it, "Failed to dispatch schedule result notification for %s", schedule.scriptId)
                logStore.appendSystem(
                    schedule.scriptId,
                    "SCHEDULER",
                    "WARN 发送定时任务结果通知失败：${it.message ?: it.javaClass.simpleName}",
                    nowMs,
                )
            }
    }

    private fun computeAutoStop(schedule: ScriptSchedule, nowMs: Long): Long =
        if (schedule.maxDurationMinutes > 0) nowMs + schedule.maxDurationMinutes * 60_000L else 0L
}
