package com.xaxaxax.moonclicker.script

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import com.xaxaxax.moonclicker.notification.ScriptStatusNotifier
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import timber.log.Timber
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Singleton

enum class ScheduleSystemEvent(val label: String) {
    WIFI_CONNECTED("连接 WiFi"),
    BLUETOOTH_CONNECTED("连接蓝牙"),
    POWER_CONNECTED("开始充电"),
}

enum class ScheduleMode {
    /** 标准 5 段 Cronjob 表达式：分 时 日 月 周 */
    CRON,

    /** 兼容旧版：每天固定时间触发（小时:分钟） */
    DAILY_TIME,

    /** 兼容旧版：按固定间隔分钟循环触发 */
    INTERVAL,
}

data class ScriptSchedule(
    val scriptId: String,
    val enabled: Boolean = true,
    val mode: ScheduleMode = ScheduleMode.CRON,
    val cronExpression: String = DEFAULT_CRON,
    val hour: Int = 8,
    val minute: Int = 0,
    val intervalMinutes: Int = 30,
    val repeat: Boolean = true,
    val nextTriggerAtMs: Long = 0L,
    /** 是否开启定时自动停止（对称生命周期闭环）。 */
    val stopEnabled: Boolean = false,
    /** 定时停止的 5 段 Cron 表达式（仅在 [stopEnabled] 为 true 时生效）。 */
    val stopCronExpression: String = "",
    /** 下一次定时停止时间戳（毫秒）。 */
    val nextStopAtMs: Long = 0L,
    /** 单次定时启动后的最长运行时长（分钟），0 表示不限制。 */
    val maxDurationMinutes: Int = 0,
    /** 由 [maxDurationMinutes] 计算出的本次自动停止截止时间戳（毫秒），0 表示无待触发超时停止。 */
    val autoStopAtMs: Long = 0L,
    /** 并发冲突策略（目标显示器被占用或本脚本已在运行）：SKIP / RESTART / QUEUE。 */
    val conflictPolicy: ScheduleConflictPolicy = ScheduleConflictPolicy.SKIP,
    /** 处于 QUEUE 排队等待状态时的入队时间戳（毫秒），0 表示无待排队任务。 */
    val queuedAtMs: Long = 0L,
    /** QUEUE 策略最大排队等待时长（分钟），超时后自动取消等待并落盘告警。 */
    val queueTimeoutMinutes: Int = DEFAULT_QUEUE_TIMEOUT_MINUTES,
    /** 系统事件自启动：连接 WiFi 时自动启动脚本。 */
    val triggerOnWifiConnected: Boolean = false,
    /** 系统事件自启动：连接蓝牙设备时自动启动脚本。 */
    val triggerOnBluetoothConnected: Boolean = false,
    /** 系统事件自启动：接入电源开始充电时自动启动脚本。 */
    val triggerOnPowerConnected: Boolean = false,
    /** 条件约束：仅在充电状态下允许定时触发。 */
    val requireCharging: Boolean = false,
    /** 条件约束：仅在连接 Wi-Fi 状态下允许定时触发。 */
    val requireWifi: Boolean = false,
    /** 定时启动失败后最大自动重试次数（0 表示不重试，上限 5 次）。 */
    val maxRetryCount: Int = 0,
    /** 失败自动重试间隔（秒，默认 60 秒，范围 10..1800）。 */
    val retryDelaySeconds: Int = DEFAULT_RETRY_DELAY_SECONDS,
    /** 是否通过系统通知汇报定时任务执行结果（启动成功/失败/重试耗尽/条件跳过/定时停止）。 */
    val notifyOnResult: Boolean = false,
    /** 当前已安排的失败重试计数（1..maxRetryCount），0 表示无待重试。 */
    val pendingRetryCount: Int = 0,
    /** 下一次失败自动重试的毫秒时间戳，0 表示无待重试。 */
    val nextRetryAtMs: Long = 0L,
) {
    val hasEventTriggers: Boolean
        get() = triggerOnWifiConnected || triggerOnBluetoothConnected || triggerOnPowerConnected

    fun matchesEvent(event: ScheduleSystemEvent): Boolean = when (event) {
        ScheduleSystemEvent.WIFI_CONNECTED -> triggerOnWifiConnected
        ScheduleSystemEvent.BLUETOOTH_CONNECTED -> triggerOnBluetoothConnected
        ScheduleSystemEvent.POWER_CONNECTED -> triggerOnPowerConnected
    }
    /** 返回当前调度对应的有效启动 Cron 表达式（兼容旧模式自动转换）。 */
    fun effectiveCron(): String = when (mode) {
        ScheduleMode.CRON -> cronExpression.trim().ifBlank { DEFAULT_CRON }
        ScheduleMode.DAILY_TIME -> "${minute.coerceIn(0, 59)} ${hour.coerceIn(0, 23)} * * *"
        ScheduleMode.INTERVAL -> {
            val m = intervalMinutes.coerceIn(1, 1440)
            when {
                m < 60 -> "*/$m * * * *"
                m % 60 == 0 && m / 60 < 24 -> "0 */${m / 60} * * *"
                else -> "0 8 * * *"
            }
        }
    }

    /** 返回当前配置中最早待唤醒的闹钟时间戳（覆盖启动、定时停止、最长运行时长停止）。 */
    fun earliestPendingAlarmMs(): Long? {
        val candidates = buildList {
            if (enabled && nextTriggerAtMs > 0L) add(nextTriggerAtMs)
            if (stopEnabled && nextStopAtMs > 0L) add(nextStopAtMs)
            if (autoStopAtMs > 0L) add(autoStopAtMs)
            if (nextRetryAtMs > 0L) add(nextRetryAtMs)
        }
        return candidates.minOrNull()
    }

    companion object {
        const val DEFAULT_CRON = "0 8 * * *"
        const val MAX_DURATION_LIMIT_MINUTES = 24 * 60
        const val DEFAULT_QUEUE_TIMEOUT_MINUTES = 30
        const val MAX_RETRY_COUNT = 5
        const val DEFAULT_RETRY_DELAY_SECONDS = 60
        const val MIN_RETRY_DELAY_SECONDS = 10
        const val MAX_RETRY_DELAY_SECONDS = 1800
    }
}

/** 供 Workbench MCP 与测试复用的最小定时任务控制接口。 */
interface ScheduleController {
    fun getSchedule(scriptId: String): ScriptSchedule?
    fun listSchedules(): List<ScriptSchedule>
    fun upsert(raw: ScriptSchedule)
    fun remove(scriptId: String)
}

/** 单次调度心跳评估结果（纯函数输出，便于单元测试完整覆盖启停对称与超时自停）。 */
data class ScheduleTickDecision(
    val shouldStart: Boolean = false,
    val shouldRetry: Boolean = false,
    val shouldStop: Boolean = false,
    val stopReason: String? = null,
    val updatedSchedule: ScriptSchedule,
    val changed: Boolean = false,
)

/**
 * 标准 5 段 Unix Cron 表达式解析器与下一次触发时间计算器。
 * 格式：`分(0-59) 时(0-23) 日(1-31) 月(1-12) 周(0-6，0/7均为周日)`
 * 支持通配符 `*`、步长（每 n 单位）、范围 `a-b`、带步长范围 `a-b/n` 及逗号列表 `a,b,c`。
 */
class CronExpression private constructor(
    val raw: String,
    private val minutes: BooleanArray,
    private val hours: BooleanArray,
    private val daysOfMonth: BooleanArray,
    private val months: BooleanArray,
    private val daysOfWeek: BooleanArray,
    private val domWildcard: Boolean,
    private val dowWildcard: Boolean,
) {
    /** 计算严格晚于 [afterMs] 的下一次触发毫秒时间戳，若 4 年内无匹配则返回 null。 */
    fun nextTriggerAfter(afterMs: Long): Long? {
        val cal = Calendar.getInstance().apply {
            timeInMillis = afterMs
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
            add(Calendar.MINUTE, 1)
        }
        val maxYear = cal.get(Calendar.YEAR) + 4
        while (cal.get(Calendar.YEAR) <= maxYear) {
            val month = cal.get(Calendar.MONTH) + 1 // 1..12
            if (!months[month]) {
                cal.add(Calendar.MONTH, 1)
                cal.set(Calendar.DAY_OF_MONTH, 1)
                cal.set(Calendar.HOUR_OF_DAY, 0)
                cal.set(Calendar.MINUTE, 0)
                continue
            }
            val dom = cal.get(Calendar.DAY_OF_MONTH)
            val dow = cal.get(Calendar.DAY_OF_WEEK) - 1 // Calendar.SUNDAY(1) -> 0
            val dayMatched = when {
                domWildcard && dowWildcard -> true
                domWildcard -> daysOfWeek[dow]
                dowWildcard -> daysOfMonth[dom]
                else -> daysOfMonth[dom] || daysOfWeek[dow]
            }
            if (!dayMatched) {
                cal.add(Calendar.DAY_OF_MONTH, 1)
                cal.set(Calendar.HOUR_OF_DAY, 0)
                cal.set(Calendar.MINUTE, 0)
                continue
            }
            val hour = cal.get(Calendar.HOUR_OF_DAY)
            if (!hours[hour]) {
                cal.add(Calendar.HOUR_OF_DAY, 1)
                cal.set(Calendar.MINUTE, 0)
                continue
            }
            val minute = cal.get(Calendar.MINUTE)
            if (!minutes[minute]) {
                cal.add(Calendar.MINUTE, 1)
                continue
            }
            return cal.timeInMillis
        }
        return null
    }

    companion object {
        fun parse(expression: String): Result<CronExpression> {
            val trimmed = expression.trim()
            val parts = trimmed.split(Regex("\\s+"))
            if (parts.size != 5) {
                return Result.failure(
                    IllegalArgumentException("Cron 表达式必须包含 5 段（分 时 日 月 周），当前为 ${parts.size} 段")
                )
            }
            return runCatching {
                val minutes = parseField(parts[0], 0, 59, "分钟")
                val hours = parseField(parts[1], 0, 23, "小时")
                val dom = parseField(parts[2], 1, 31, "日期")
                val months = parseField(parts[3], 1, 12, "月份")
                val dow = parseField(parts[4], 0, 7, "星期", wrapSevenToZero = true)
                CronExpression(
                    raw = trimmed,
                    minutes = minutes,
                    hours = hours,
                    daysOfMonth = dom,
                    months = months,
                    daysOfWeek = dow,
                    domWildcard = parts[2] == "*",
                    dowWildcard = parts[4] == "*",
                )
            }
        }

        private fun parseField(
            field: String,
            min: Int,
            max: Int,
            label: String,
            wrapSevenToZero: Boolean = false,
        ): BooleanArray {
            val size = if (wrapSevenToZero) 7 else max + 1
            val bits = BooleanArray(size)
            val segments = field.split(',')
            if (segments.isEmpty()) throw IllegalArgumentException("${label}字段不能为空")

            for (seg in segments) {
                if (seg.isBlank()) throw IllegalArgumentException("${label}字段存在空项")
                val slashParts = seg.split('/')
                if (slashParts.size > 2) throw IllegalArgumentException("${label}字段步长语法错误：$seg")
                val step = if (slashParts.size == 2) {
                    slashParts[1].toIntOrNull()?.takeIf { it > 0 }
                        ?: throw IllegalArgumentException("${label}步长必须为正整数：$seg")
                } else {
                    1
                }
                val base = slashParts[0]
                val (start, end) = when {
                    base == "*" -> min to max
                    '-' in base -> {
                        val range = base.split('-')
                        if (range.size != 2) throw IllegalArgumentException("${label}范围语法错误：$seg")
                        val a = range[0].toIntOrNull() ?: throw IllegalArgumentException("${label}数值无效：$seg")
                        val b = range[1].toIntOrNull() ?: throw IllegalArgumentException("${label}数值无效：$seg")
                        if (a < min || b > max || a > b) {
                            throw IllegalArgumentException("${label}范围超出允许值 ($min-$max)：$seg")
                        }
                        a to b
                    }
                    else -> {
                        val v = base.toIntOrNull() ?: throw IllegalArgumentException("${label}数值无效：$seg")
                        if (v < min || v > max) {
                            throw IllegalArgumentException("${label}数值超出允许值 ($min-$max)：$seg")
                        }
                        if (slashParts.size == 2) v to max else v to v
                    }
                }
                var cur = start
                while (cur <= end) {
                    val idx = if (wrapSevenToZero && cur == 7) 0 else cur
                    if (idx in bits.indices) bits[idx] = true
                    cur += step
                }
            }
            if (bits.none { it }) throw IllegalArgumentException("${label}字段未匹配任何有效值")
            return bits
        }
    }
}

/**
 * 脚本定时调度器：全面支持标准 5 段 Cronjob 定时启动、定时停止与最长运行时长自动停止，
 * 并向下兼容旧版定时配置。结合应用内协程轮询（15s）、系统 [AlarmManager] 与开机恢复。
 */
@Singleton
class ScriptScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val scriptStore: ScriptStore,
    private val scriptSession: ScriptSession,
    private val logStore: PersistentLogStore,
    private val statusNotifier: ScriptStatusNotifier,
) : ScheduleController {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _schedules = MutableStateFlow<Map<String, ScriptSchedule>>(loadAll())
    val schedules: StateFlow<Map<String, ScriptSchedule>> = _schedules.asStateFlow()
    private val stateLock = Any()
    private val inFlightLock = Any()
    private val inFlightDispatches = HashSet<String>()
    private val conflictCoordinator = ScheduleConflictCoordinator(
        port = object : ScheduleExecutionPort {
            override fun isRunning(scriptId: String): Boolean = scriptSession.isRunning(scriptId)

            override suspend fun start(scriptId: String): ScriptStartOutcome {
                scriptStore.refresh()
                val script = scriptStore.find(scriptId)
                    ?: return ScriptStartOutcome.Failed("脚本不存在: $scriptId")
                return scriptSession.run(script, scriptSession.defaultTargetFor(script), triggerSource = RunTriggerSource.SCHEDULED)
            }

            override suspend fun stopAndAwait(scriptId: String) {
                scriptSession.stopAndAwait(scriptId, reason = RunExitReason.SCHEDULED_STOP)
            }
        },
        logStore = logStore,
        environmentProvider = ScheduleEnvironmentProvider { readEnvironmentSnapshot(context) },
        resultNotifier = ScheduleResultNotifier { scriptId, title, detail, isSuccess ->
            statusNotifier.showScheduleResult(scriptId, title, detail, isSuccess)
        },
    )

    init {
        rescheduleNextAlarm()
        scope.launch {
            while (true) {
                runCatching { checkDueSchedules() }
                    .onFailure { Timber.w(it, "ScriptScheduler tick error") }
                delay(TICK_INTERVAL_MS)
            }
        }
    }

    fun scheduleOf(scriptId: String): Flow<ScriptSchedule?> =
        schedules.map { it[scriptId] }

    override fun getSchedule(scriptId: String): ScriptSchedule? = _schedules.value[scriptId]

    override fun listSchedules(): List<ScriptSchedule> = _schedules.value.values.toList()

    override fun upsert(raw: ScriptSchedule) {
        if (!isValidScriptId(raw.scriptId)) {
            Timber.w("Refusing to upsert schedule with invalid scriptId: %s", raw.scriptId)
            return
        }
        val now = System.currentTimeMillis()
        val normalized = normalizeSchedule(raw, now)
        synchronized(stateLock) {
            val updated = _schedules.value.toMutableMap()
            updated[normalized.scriptId] = normalized
            persistLocked(updated)
        }
        logStore.appendSystem(
            normalized.scriptId,
            "SCHEDULER",
            "更新定时规则: start=${normalized.enabled}(${normalized.effectiveCron()}), " +
                "stop=${normalized.stopEnabled}(${normalized.stopCronExpression.ifBlank { "-" }}), " +
                "maxDurationMin=${normalized.maxDurationMinutes}, " +
                "conflict=${normalized.conflictPolicy.name}, queueTimeoutMin=${normalized.queueTimeoutMinutes}, " +
                "cond(charging=${normalized.requireCharging},wifi=${normalized.requireWifi}), " +
                "retry=${normalized.maxRetryCount}@${normalized.retryDelaySeconds}s, notify=${normalized.notifyOnResult}",
            now,
        )
    }

    override fun remove(scriptId: String) {
        val removed = synchronized(stateLock) {
            if (!_schedules.value.containsKey(scriptId)) return@synchronized false
            val updated = _schedules.value.toMutableMap()
            updated.remove(scriptId)
            persistLocked(updated)
            true
        }
        if (removed) {
            logStore.appendSystem(scriptId, "SCHEDULER", "已清除定时任务配置")
        }
    }

    /** 清理磁盘上已不存在脚本对应的孤儿定时规则，返回被清理的 scriptId 列表。 */
    fun pruneOrphans(existingScriptIds: Set<String>): List<String> {
        val removed = synchronized(stateLock) {
            val (kept, pruned) = pruneOrphanSchedules(_schedules.value, existingScriptIds)
            if (pruned.isNotEmpty()) {
                persistLocked(kept)
            }
            pruned
        }
        removed.forEach { scriptId ->
            logStore.appendSystem(scriptId, "SCHEDULER", "脚本目录已不存在，自动清理孤儿定时规则")
        }
        return removed
    }

    fun setEnabled(scriptId: String, enabled: Boolean) {
        val current = synchronized(stateLock) { _schedules.value[scriptId] } ?: return
        upsert(current.copy(enabled = enabled))
    }

    /** 设备重启或应用升级后重算过期闹钟并重新注册 AlarmManager。 */
    fun rescheduleOnBoot(nowMs: Long = System.currentTimeMillis()) {
        synchronized(stateLock) {
            val current = _schedules.value
            if (current.isEmpty()) return
            val updated = current.mapValues { (_, s) ->
                s.copy(
                    nextTriggerAtMs = if (s.enabled) computeNextTriggerAtMs(s, nowMs) else 0L,
                    nextStopAtMs = if (s.stopEnabled) computeNextStopAtMs(s.stopCronExpression, nowMs) else 0L,
                    autoStopAtMs = 0L,
                    queuedAtMs = 0L,
                    pendingRetryCount = 0,
                    nextRetryAtMs = 0L,
                )
            }
            persistLocked(updated)
        }
    }

    fun checkDueSchedules(nowMs: Long = System.currentTimeMillis()) {
        val toStop = mutableListOf<Pair<String, String>>()
        val toStart = mutableListOf<ScriptSchedule>()
        val toRetry = mutableListOf<ScriptSchedule>()
        val toQueue = mutableListOf<ScriptSchedule>()

        synchronized(stateLock) {
            val current = _schedules.value
            if (current.isEmpty()) return

            var changed = false
            val updated = current.toMutableMap()
            for ((scriptId, schedule) in current) {
                val decision = evaluateTick(schedule, nowMs)
                if (decision.shouldStop) {
                    toStop.add(scriptId to (decision.stopReason ?: "定时停止"))
                }
                if (decision.shouldStart) {
                    toStart.add(decision.updatedSchedule)
                } else if (decision.shouldRetry) {
                    toRetry.add(decision.updatedSchedule)
                } else if (decision.updatedSchedule.queuedAtMs > 0L) {
                    toQueue.add(decision.updatedSchedule)
                }
                if (decision.changed) {
                    updated[scriptId] = decision.updatedSchedule
                    changed = true
                }
            }
            if (changed) {
                persistLocked(updated)
            }
        }

        toStop.forEach { (scriptId, reason) -> stopScheduledScript(scriptId, reason, nowMs) }
        toStart.forEach { dispatchScheduledStartAsync(it, nowMs, fromQueue = false, fromFailureRetry = false) }
        toRetry.forEach { dispatchScheduledStartAsync(it, nowMs, fromQueue = false, fromFailureRetry = true) }
        toQueue.forEach { dispatchScheduledStartAsync(it, nowMs, fromQueue = true, fromFailureRetry = false) }
    }

    /** 响应系统事件（WiFi / 蓝牙 / 充电）触发对应已开启事件自启动的脚本。 */
    fun onSystemEvent(event: ScheduleSystemEvent, nowMs: Long = System.currentTimeMillis()) {
        val matched = _schedules.value.values.filter { it.matchesEvent(event) }
        if (matched.isEmpty()) return
        matched.forEach { schedule ->
            Timber.i("System event [%s] triggering script %s", event.name, schedule.scriptId)
            logStore.appendSystem(
                schedule.scriptId,
                "EVENT",
                "检测到${event.label}，自动触发启动脚本",
                nowMs,
            )
            dispatchScheduledStartAsync(schedule, nowMs, fromQueue = false)
        }
    }

    private fun dispatchScheduledStartAsync(
        schedule: ScriptSchedule,
        nowMs: Long,
        fromQueue: Boolean,
        fromFailureRetry: Boolean = false,
    ) {
        val scriptId = schedule.scriptId
        synchronized(inFlightLock) {
            if (!inFlightDispatches.add(scriptId)) return
        }
        scope.launch {
            try {
                val result = when {
                    fromFailureRetry -> conflictCoordinator.processFailureRetry(schedule, nowMs)
                    fromQueue -> conflictCoordinator.processQueuedRetry(schedule, nowMs)
                    else -> conflictCoordinator.dispatchScheduledStart(schedule, nowMs)
                }
                Timber.i("Schedule dispatch [%s] status=%s detail=%s", scriptId, result.status, result.detail)
                synchronized(stateLock) {
                    val latestMap = _schedules.value
                    val latest = latestMap[scriptId] ?: return@synchronized
                    val nextAutoStop = when (result.status) {
                        ScheduleDispatchStatus.STARTED, ScheduleDispatchStatus.RESTARTED ->
                            if (result.autoStopAtMs > 0L) result.autoStopAtMs else latest.autoStopAtMs
                        ScheduleDispatchStatus.QUEUED,
                        ScheduleDispatchStatus.SKIPPED_ALREADY_RUNNING,
                        ScheduleDispatchStatus.SKIPPED_DISPLAY_BUSY,
                        ScheduleDispatchStatus.SKIPPED_CONDITION_UNMET,
                        ScheduleDispatchStatus.QUEUE_EXPIRED,
                        ScheduleDispatchStatus.FAILED -> 0L
                    }
                    val patched = latest.copy(
                        queuedAtMs = result.queuedAtMs,
                        autoStopAtMs = nextAutoStop,
                        pendingRetryCount = result.pendingRetryCount,
                        nextRetryAtMs = result.nextRetryAtMs,
                    )
                    if (patched != latest) {
                        val mutable = latestMap.toMutableMap()
                        mutable[scriptId] = patched
                        persistLocked(mutable)
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "Scheduled dispatch failed for %s", scriptId)
                logStore.appendSystem(scriptId, "SCHEDULER", "ERROR 定时调度执行异常: ${t.message}", nowMs)
            } finally {
                synchronized(inFlightLock) { inFlightDispatches.remove(scriptId) }
            }
        }
    }

    private fun stopScheduledScript(scriptId: String, reason: String, nowMs: Long) {
        if (!scriptSession.isRunning(scriptId)) {
            logStore.appendSystem(scriptId, "SCHEDULER", "$reason：脚本当前未运行，无需停止", nowMs)
            return
        }
        Timber.i("Stopping scheduled script %s (%s)", scriptId, reason)
        logStore.appendSystem(scriptId, "SCHEDULER", "$reason：已发送停止指令", nowMs)
        val exitReason = if (reason.contains("超时") || reason.contains("最长运行")) {
            RunExitReason.TIMEOUT
        } else {
            RunExitReason.SCHEDULED_STOP
        }
        scriptSession.stop(scriptId, reason = exitReason)
        if (_schedules.value[scriptId]?.notifyOnResult == true) {
            statusNotifier.showScheduleResult(
                scriptId = scriptId,
                title = "定时任务已停止：$scriptId",
                detail = reason,
                isSuccess = true,
            )
        }
    }

    private fun persistLocked(map: Map<String, ScriptSchedule>) {
        _schedules.value = map
        val encoded = encodeSchedulesJson(map.values)
        prefs.edit { putString(KEY_SCHEDULES_JSON, encoded) }
        rescheduleNextAlarm()
    }

    /** 导出全部定时任务 JSON 数组，供 `.mcbackup` 整机备份打包。 */
    fun exportSchedulesJson(): String = synchronized(stateLock) {
        encodeSchedulesJson(_schedules.value.values)
    }

    /**
     * 导入定时任务 JSON 数组；按 [overwrite] 决定覆盖或合并跳过已有规则，
     * 并重新归一化触发时间与系统 AlarmManager 唤醒。
     */
    fun importSchedulesJson(rawJson: String, overwrite: Boolean): Int = synchronized(stateLock) {
        val (merged, applied) = mergeImportedSchedules(
            existing = _schedules.value,
            rawJson = rawJson,
            overwrite = overwrite,
            nowMs = System.currentTimeMillis(),
        )
        if (applied > 0) {
            persistLocked(merged)
        }
        applied
    }

    private fun loadAll(): Map<String, ScriptSchedule> {
        val raw = prefs.getString(KEY_SCHEDULES_JSON, null) ?: return emptyMap()
        return parseSchedulesJson(raw)
    }

    private fun rescheduleNextAlarm() {
        val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val intent = Intent(context, ScriptScheduleReceiver::class.java).apply {
            action = ACTION_TRIGGER_SCHEDULE
        }
        val pi = PendingIntent.getBroadcast(
            context,
            ALARM_REQUEST_CODE,
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val nextAt = _schedules.value.values
            .mapNotNull { it.earliestPendingAlarmMs() }
            .minOrNull()
        if (nextAt == null) {
            runCatching { alarmManager.cancel(pi) }
                .onFailure { Timber.w(it, "Failed to cancel AlarmManager wakeup") }
            return
        }
        val triggerAt = maxOf(nextAt, System.currentTimeMillis() + 1000L)
        runCatching {
            alarmManager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, triggerAt, pi)
        }.onFailure { Timber.w(it, "Failed to schedule AlarmManager wakeup") }
    }

    companion object {
        private const val PREFS_NAME = "moonclicker_schedules"
        private const val KEY_SCHEDULES_JSON = "schedules_json"
        private const val TICK_INTERVAL_MS = 15_000L
        private const val ALARM_REQUEST_CODE = 4201
        const val ACTION_TRIGGER_SCHEDULE = "com.xq.moonclicker.action.TRIGGER_SCHEDULE"

        private val json = Json { ignoreUnknownKeys = true }

        /** 校验定时规则引用的 scriptId，阻止空值或路径穿越字符进入调度与日志存储。 */
        fun isValidScriptId(scriptId: String): Boolean {
            val trimmed = scriptId.trim()
            return trimmed.isNotEmpty() &&
                '/' !in trimmed &&
                '\\' !in trimmed &&
                !trimmed.contains("..")
        }

        /** 将定时规则集合编码为向后兼容的 JSON 数组字符串（纯函数，支持 JVM 单测）。 */
        fun encodeSchedulesJson(schedules: Collection<ScriptSchedule>): String {
            val arr = buildJsonArray {
                schedules.forEach { s ->
                    add(
                        buildJsonObject {
                            put("scriptId", s.scriptId)
                            put("enabled", s.enabled)
                            put("mode", s.mode.name)
                            put("cronExpression", s.effectiveCron())
                            put("hour", s.hour)
                            put("minute", s.minute)
                            put("intervalMinutes", s.intervalMinutes)
                            put("repeat", s.repeat)
                            put("nextTriggerAtMs", s.nextTriggerAtMs)
                            put("stopEnabled", s.stopEnabled)
                            put("stopCronExpression", s.stopCronExpression.trim())
                            put("nextStopAtMs", s.nextStopAtMs)
                            put("maxDurationMinutes", s.maxDurationMinutes)
                            put("autoStopAtMs", s.autoStopAtMs)
                            put("conflictPolicy", s.conflictPolicy.name)
                            put("queuedAtMs", s.queuedAtMs)
                            put("queueTimeoutMinutes", s.queueTimeoutMinutes)
                            put("triggerOnWifiConnected", s.triggerOnWifiConnected)
                            put("triggerOnBluetoothConnected", s.triggerOnBluetoothConnected)
                            put("triggerOnPowerConnected", s.triggerOnPowerConnected)
                            put("requireCharging", s.requireCharging)
                            put("requireWifi", s.requireWifi)
                            put("maxRetryCount", s.maxRetryCount)
                            put("retryDelaySeconds", s.retryDelaySeconds)
                            put("notifyOnResult", s.notifyOnResult)
                            put("pendingRetryCount", s.pendingRetryCount)
                            put("nextRetryAtMs", s.nextRetryAtMs)
                        },
                    )
                }
            }
            return arr.toString()
        }

        /** 解析持久化的定时任务 JSON 数组，跳过非法条目并安全降级损坏输入（纯函数）。 */
        fun parseSchedulesJson(raw: String): Map<String, ScriptSchedule> {
            val out = LinkedHashMap<String, ScriptSchedule>()
            if (raw.isBlank()) return out
            runCatching {
                val arr = json.parseToJsonElement(raw).jsonArray
                for (element in arr) {
                    val o = element as? JsonObject ?: continue
                    val scriptId = o.optString("scriptId", "").trim()
                    if (!isValidScriptId(scriptId)) continue
                    val mode = runCatching { ScheduleMode.valueOf(o.optString("mode", "CRON")) }
                        .getOrDefault(ScheduleMode.CRON)
                    val hour = o.optInt("hour", 8).coerceIn(0, 23)
                    val minute = o.optInt("minute", 0).coerceIn(0, 59)
                    val interval = o.optInt("intervalMinutes", 30).coerceIn(1, 1440)
                    val savedCron = o.optString("cronExpression", "").trim()
                    val base = ScriptSchedule(
                        scriptId = scriptId,
                        enabled = o.optBoolean("enabled", false),
                        mode = mode,
                        cronExpression = savedCron.ifBlank {
                            ScriptSchedule(
                                scriptId = scriptId,
                                mode = mode,
                                hour = hour,
                                minute = minute,
                                intervalMinutes = interval,
                            ).effectiveCron()
                        },
                        hour = hour,
                        minute = minute,
                        intervalMinutes = interval,
                        repeat = o.optBoolean("repeat", true),
                        nextTriggerAtMs = o.optLong("nextTriggerAtMs", 0L),
                        stopEnabled = o.optBoolean("stopEnabled", false),
                        stopCronExpression = o.optString("stopCronExpression", "").trim(),
                        nextStopAtMs = o.optLong("nextStopAtMs", 0L),
                        maxDurationMinutes = o.optInt("maxDurationMinutes", 0)
                            .coerceIn(0, ScriptSchedule.MAX_DURATION_LIMIT_MINUTES),
                        autoStopAtMs = o.optLong("autoStopAtMs", 0L),
                        conflictPolicy = ScheduleConflictPolicy.parseOrDefault(o.optString("conflictPolicy", "")),
                        queuedAtMs = o.optLong("queuedAtMs", 0L).coerceAtLeast(0L),
                        queueTimeoutMinutes = o.optInt(
                            "queueTimeoutMinutes",
                            ScriptSchedule.DEFAULT_QUEUE_TIMEOUT_MINUTES,
                        ).coerceIn(1, ScriptSchedule.MAX_DURATION_LIMIT_MINUTES),
                        triggerOnWifiConnected = o.optBoolean("triggerOnWifiConnected", false),
                        triggerOnBluetoothConnected = o.optBoolean("triggerOnBluetoothConnected", false),
                        triggerOnPowerConnected = o.optBoolean("triggerOnPowerConnected", false),
                        requireCharging = o.optBoolean("requireCharging", false),
                        requireWifi = o.optBoolean("requireWifi", false),
                        maxRetryCount = o.optInt("maxRetryCount", 0).coerceIn(0, ScriptSchedule.MAX_RETRY_COUNT),
                        retryDelaySeconds = o.optInt("retryDelaySeconds", ScriptSchedule.DEFAULT_RETRY_DELAY_SECONDS)
                            .coerceIn(ScriptSchedule.MIN_RETRY_DELAY_SECONDS, ScriptSchedule.MAX_RETRY_DELAY_SECONDS),
                        notifyOnResult = o.optBoolean("notifyOnResult", false),
                        pendingRetryCount = o.optInt("pendingRetryCount", 0).coerceIn(0, ScriptSchedule.MAX_RETRY_COUNT),
                        nextRetryAtMs = o.optLong("nextRetryAtMs", 0L).coerceAtLeast(0L),
                    )
                    out[scriptId] = base
                }
            }.onFailure { Timber.w(it, "Failed to parse saved script schedules") }
            return out
        }

        /** 按 [overwrite] 合并导入的定时规则并重置运行时瞬态（排队/重试/自动停止），返回新映射与应用条数。 */
        fun mergeImportedSchedules(
            existing: Map<String, ScriptSchedule>,
            rawJson: String,
            overwrite: Boolean,
            nowMs: Long,
        ): Pair<Map<String, ScriptSchedule>, Int> {
            val incoming = parseSchedulesJson(rawJson)
            if (incoming.isEmpty()) return existing to 0
            val target = if (overwrite) LinkedHashMap() else LinkedHashMap(existing)
            var applied = 0
            for ((scriptId, schedule) in incoming) {
                if (!overwrite && target.containsKey(scriptId)) continue
                target[scriptId] = normalizeSchedule(
                    schedule.copy(
                        queuedAtMs = 0L,
                        pendingRetryCount = 0,
                        nextRetryAtMs = 0L,
                        autoStopAtMs = 0L,
                    ),
                    nowMs,
                )
                applied++
            }
            return target to applied
        }

        /** 过滤掉不在 [existingScriptIds] 中的孤儿定时规则，返回保留映射与被清理 ID 列表。 */
        fun pruneOrphanSchedules(
            existing: Map<String, ScriptSchedule>,
            existingScriptIds: Set<String>,
        ): Pair<Map<String, ScriptSchedule>, List<String>> {
            if (existing.isEmpty()) return existing to emptyList()
            val kept = LinkedHashMap<String, ScriptSchedule>()
            val removed = ArrayList<String>()
            for ((scriptId, schedule) in existing) {
                if (scriptId in existingScriptIds) {
                    kept[scriptId] = schedule
                } else {
                    removed.add(scriptId)
                }
            }
            return kept to removed
        }

        private fun JsonObject.optString(key: String, default: String): String =
            runCatching { this[key]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: default

        private fun JsonObject.optBoolean(key: String, default: Boolean): Boolean =
            runCatching { this[key]?.jsonPrimitive?.booleanOrNull }.getOrNull() ?: default

        private fun JsonObject.optInt(key: String, default: Int): Int =
            runCatching { this[key]?.jsonPrimitive?.intOrNull }.getOrNull() ?: default

        private fun JsonObject.optLong(key: String, default: Long): Long =
            runCatching { this[key]?.jsonPrimitive?.longOrNull }.getOrNull() ?: default

        /** 归一化定时配置并重算启动/停止下一次触发时间（纯函数，便于测试）。 */
        fun normalizeSchedule(raw: ScriptSchedule, nowMs: Long): ScriptSchedule {
            val stopCron = raw.stopCronExpression.trim()
            val validStop = raw.stopEnabled && stopCron.isNotBlank() && CronExpression.parse(stopCron).isSuccess
            val maxDuration = raw.maxDurationMinutes.coerceIn(0, ScriptSchedule.MAX_DURATION_LIMIT_MINUTES)
            val queueTimeout = raw.queueTimeoutMinutes.coerceIn(1, ScriptSchedule.MAX_DURATION_LIMIT_MINUTES)
            val maxRetries = raw.maxRetryCount.coerceIn(0, ScriptSchedule.MAX_RETRY_COUNT)
            val retryDelay = raw.retryDelaySeconds.coerceIn(
                ScriptSchedule.MIN_RETRY_DELAY_SECONDS,
                ScriptSchedule.MAX_RETRY_DELAY_SECONDS,
            )
            val keptQueuedAt = if (raw.enabled && raw.conflictPolicy == ScheduleConflictPolicy.QUEUE) {
                raw.queuedAtMs.coerceAtLeast(0L)
            } else {
                0L
            }
            val keepRetry = (raw.enabled || raw.hasEventTriggers) && maxRetries > 0
            return raw.copy(
                cronExpression = raw.effectiveCron(),
                hour = raw.hour.coerceIn(0, 23),
                minute = raw.minute.coerceIn(0, 59),
                intervalMinutes = raw.intervalMinutes.coerceIn(1, 1440),
                nextTriggerAtMs = if (raw.enabled) computeNextTriggerAtMs(raw, nowMs) else 0L,
                stopEnabled = validStop,
                stopCronExpression = stopCron,
                nextStopAtMs = if (validStop) computeNextStopAtMs(stopCron, nowMs) else 0L,
                maxDurationMinutes = maxDuration,
                autoStopAtMs = if (maxDuration > 0) raw.autoStopAtMs else 0L,
                conflictPolicy = raw.conflictPolicy,
                queuedAtMs = keptQueuedAt,
                queueTimeoutMinutes = queueTimeout,
                maxRetryCount = maxRetries,
                retryDelaySeconds = retryDelay,
                pendingRetryCount = if (keepRetry) raw.pendingRetryCount.coerceIn(0, maxRetries) else 0,
                nextRetryAtMs = if (keepRetry) raw.nextRetryAtMs.coerceAtLeast(0L) else 0L,
            )
        }

        /**
         * 纯函数评估单条定时规则在 [nowMs] 时刻的启停动作：
         * - 定时停止（Cron）或最长运行时长到期时触发停止并清理 `autoStopAtMs`。
         * - 定时启动到期时触发启动，并在配置了 [ScriptSchedule.maxDurationMinutes] 时自动安排 `autoStopAtMs`。
         */
        fun evaluateTick(schedule: ScriptSchedule, nowMs: Long): ScheduleTickDecision {
            var next = schedule
            var shouldStart = false
            var shouldRetry = false
            var shouldStop = false
            var stopReason: String? = null
            var changed = false

            if (next.autoStopAtMs in 1L..nowMs) {
                shouldStop = true
                stopReason = "已达最长运行时长 (${next.maxDurationMinutes} 分钟)，自动停止"
                next = next.copy(autoStopAtMs = 0L)
                changed = true
            }

            if (next.stopEnabled && next.nextStopAtMs in 1L..nowMs) {
                shouldStop = true
                stopReason = "命中定时停止 Cron (${next.stopCronExpression})"
                next = if (next.repeat) {
                    next.copy(
                        nextStopAtMs = computeNextStopAtMs(next.stopCronExpression, nowMs + 1000L),
                        autoStopAtMs = 0L,
                    )
                } else {
                    next.copy(
                        stopEnabled = false,
                        nextStopAtMs = 0L,
                        autoStopAtMs = 0L,
                    )
                }
                changed = true
            }

            if (next.enabled && next.nextTriggerAtMs in 1L..nowMs) {
                shouldStart = true
                val computedAutoStop = if (next.maxDurationMinutes > 0) {
                    nowMs + next.maxDurationMinutes * 60_000L
                } else {
                    0L
                }
                next = if (next.repeat) {
                    next.copy(
                        nextTriggerAtMs = computeNextTriggerAtMs(next, nowMs + 1000L),
                        autoStopAtMs = computedAutoStop,
                    )
                } else {
                    next.copy(
                        enabled = false,
                        nextTriggerAtMs = 0L,
                        autoStopAtMs = computedAutoStop,
                    )
                }
                changed = true
            }

            if (!shouldStart && next.nextRetryAtMs in 1L..nowMs) {
                shouldRetry = true
                next = next.copy(nextRetryAtMs = 0L)
                changed = true
            }

            return ScheduleTickDecision(
                shouldStart = shouldStart,
                shouldRetry = shouldRetry,
                shouldStop = shouldStop,
                stopReason = stopReason,
                updatedSchedule = next,
                changed = changed,
            )
        }

        fun computeNextStopAtMs(stopCronExpression: String, nowMs: Long): Long {
            val trimmed = stopCronExpression.trim()
            if (trimmed.isEmpty()) return 0L
            return CronExpression.parse(trimmed).getOrNull()?.nextTriggerAfter(nowMs) ?: 0L
        }

        /** 读取当前设备充电与 Wi-Fi 连接状态，用于定时任务条件约束校验。 */
        fun readEnvironmentSnapshot(context: Context): ScheduleEnvironmentSnapshot {
            val isCharging = runCatching {
                val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
                val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
                val plugged = batteryIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
                status == BatteryManager.BATTERY_STATUS_CHARGING ||
                    status == BatteryManager.BATTERY_STATUS_FULL ||
                    plugged != 0
            }.onFailure { Timber.w(it, "Failed to read battery charging state") }.getOrDefault(false)

            val isWifiConnected = runCatching {
                val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val network = cm?.activeNetwork
                val caps = if (network != null) cm.getNetworkCapabilities(network) else null
                caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            }.onFailure { Timber.w(it, "Failed to read Wi-Fi transport state") }.getOrDefault(false)

            return ScheduleEnvironmentSnapshot(
                isCharging = isCharging,
                isWifiConnected = isWifiConnected,
            )
        }

        /** 纯函数计算下一次启动触发时间戳（毫秒），便于单元测试验证。 */
        fun computeNextTriggerAtMs(schedule: ScriptSchedule, nowMs: Long): Long {
            return when (schedule.mode) {
                ScheduleMode.CRON -> {
                    CronExpression.parse(schedule.effectiveCron())
                        .getOrNull()
                        ?.nextTriggerAfter(nowMs)
                        ?: 0L
                }
                ScheduleMode.INTERVAL -> {
                    val mins = schedule.intervalMinutes.coerceIn(1, 1440)
                    nowMs + mins * 60_000L
                }
                ScheduleMode.DAILY_TIME -> {
                    val cal = Calendar.getInstance().apply {
                        timeInMillis = nowMs
                        set(Calendar.HOUR_OF_DAY, schedule.hour.coerceIn(0, 23))
                        set(Calendar.MINUTE, schedule.minute.coerceIn(0, 59))
                        set(Calendar.SECOND, 0)
                        set(Calendar.MILLISECOND, 0)
                    }
                    if (cal.timeInMillis <= nowMs) {
                        cal.add(Calendar.DAY_OF_YEAR, 1)
                    }
                    cal.timeInMillis
                }
            }
        }
    }
}
