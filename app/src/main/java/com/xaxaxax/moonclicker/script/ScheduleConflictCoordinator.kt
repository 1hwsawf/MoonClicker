package com.xaxaxax.moonclicker.script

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
)

/**
 * 定时任务并发冲突策略协调器（AUD-D1）：
 * - 统一处理 `AlreadyRunning` 与 `DisplayBusy` 两类并发冲突。
 * - 支持 `SKIP`（跳过）/ `RESTART`（停旧启新）/ `QUEUE`（排队重试 + 超时自清）三种策略。
 * - 所有冲突、重启、入队、出队与超时事件均落盘至 [PersistentLogStore]，杜绝黑盒静默失败。
 */
class ScheduleConflictCoordinator(
    private val port: ScheduleExecutionPort,
    private val logStore: PersistentLogStore,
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
        )
    }

    private suspend fun executeAttempt(
        schedule: ScriptSchedule,
        nowMs: Long,
        existingQueuedAtMs: Long,
        fromQueue: Boolean,
    ): ScheduleDispatchResult {
        val scriptId = schedule.scriptId
        val policy = schedule.conflictPolicy
        val alreadyRunning = port.isRunning(scriptId)

        if (alreadyRunning) {
            return handleSelfConflict(schedule, nowMs, existingQueuedAtMs, fromQueue)
        }

        return when (val outcome = port.start(scriptId)) {
            ScriptStartOutcome.Started -> {
                val autoStop = computeAutoStop(schedule, nowMs)
                val msg = if (fromQueue) "排队等待结束，已成功启动脚本" else "定时触发启动脚本成功"
                logStore.appendSystem(scriptId, "SCHEDULER", msg, nowMs)
                ScheduleDispatchResult(
                    status = ScheduleDispatchStatus.STARTED,
                    detail = msg,
                    queuedAtMs = 0L,
                    autoStopAtMs = autoStop,
                )
            }

            ScriptStartOutcome.AlreadyRunning ->
                handleSelfConflict(schedule, nowMs, existingQueuedAtMs, fromQueue)

            is ScriptStartOutcome.DisplayBusy ->
                handleDisplayBusy(schedule, outcome, nowMs, existingQueuedAtMs, fromQueue)

            is ScriptStartOutcome.Failed -> {
                val msg = "定时启动失败：${outcome.message}"
                logStore.appendSystem(scriptId, "SCHEDULER", "ERROR $msg", nowMs)
                ScheduleDispatchResult(
                    status = ScheduleDispatchStatus.FAILED,
                    detail = msg,
                    queuedAtMs = 0L,
                )
            }
        }
    }

    private suspend fun handleSelfConflict(
        schedule: ScriptSchedule,
        nowMs: Long,
        existingQueuedAtMs: Long,
        fromQueue: Boolean,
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
                port.stopAndAwait(scriptId)
                when (val retry = port.start(scriptId)) {
                    ScriptStartOutcome.Started -> {
                        val autoStop = computeAutoStop(schedule, nowMs)
                        val msg = "并发冲突(RESTART)：已成功重启脚本"
                        logStore.appendSystem(scriptId, "SCHEDULER", msg, nowMs)
                        ScheduleDispatchResult(
                            status = ScheduleDispatchStatus.RESTARTED,
                            detail = msg,
                            autoStopAtMs = autoStop,
                        )
                    }
                    is ScriptStartOutcome.DisplayBusy -> {
                        val msg = "并发冲突(RESTART) 重启失败：显示器 ${retry.displayId} 仍被 ${retry.scriptId} 占用"
                        logStore.appendSystem(scriptId, "SCHEDULER", "ERROR $msg", nowMs)
                        ScheduleDispatchResult(ScheduleDispatchStatus.FAILED, msg)
                    }
                    ScriptStartOutcome.AlreadyRunning -> {
                        val msg = "并发冲突(RESTART) 重启失败：旧实例未能在超时内退出"
                        logStore.appendSystem(scriptId, "SCHEDULER", "ERROR $msg", nowMs)
                        ScheduleDispatchResult(ScheduleDispatchStatus.FAILED, msg)
                    }
                    is ScriptStartOutcome.Failed -> {
                        val msg = "并发冲突(RESTART) 重启失败：${retry.message}"
                        logStore.appendSystem(scriptId, "SCHEDULER", "ERROR $msg", nowMs)
                        ScheduleDispatchResult(ScheduleDispatchStatus.FAILED, msg)
                    }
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
                port.stopAndAwait(busy.scriptId)
                when (val retry = port.start(scriptId)) {
                    ScriptStartOutcome.Started -> {
                        val autoStop = computeAutoStop(schedule, nowMs)
                        val msg = "并发冲突(RESTART)：已释放显示器 ${busy.displayId} 并成功启动脚本"
                        logStore.appendSystem(scriptId, "SCHEDULER", msg, nowMs)
                        ScheduleDispatchResult(
                            status = ScheduleDispatchStatus.RESTARTED,
                            detail = msg,
                            autoStopAtMs = autoStop,
                        )
                    }
                    is ScriptStartOutcome.DisplayBusy -> {
                        val msg = "并发冲突(RESTART) 失败：显示器 ${retry.displayId} 仍被「${retry.scriptId}」占用"
                        logStore.appendSystem(scriptId, "SCHEDULER", "ERROR $msg", nowMs)
                        ScheduleDispatchResult(ScheduleDispatchStatus.FAILED, msg)
                    }
                    ScriptStartOutcome.AlreadyRunning -> {
                        val msg = "并发冲突(RESTART) 失败：脚本已在运行中"
                        logStore.appendSystem(scriptId, "SCHEDULER", "ERROR $msg", nowMs)
                        ScheduleDispatchResult(ScheduleDispatchStatus.FAILED, msg)
                    }
                    is ScriptStartOutcome.Failed -> {
                        val msg = "并发冲突(RESTART) 失败：${retry.message}"
                        logStore.appendSystem(scriptId, "SCHEDULER", "ERROR $msg", nowMs)
                        ScheduleDispatchResult(ScheduleDispatchStatus.FAILED, msg)
                    }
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

    private fun computeAutoStop(schedule: ScriptSchedule, nowMs: Long): Long =
        if (schedule.maxDurationMinutes > 0) nowMs + schedule.maxDurationMinutes * 60_000L else 0L
}
