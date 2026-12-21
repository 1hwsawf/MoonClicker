package com.xaxaxax.moonclicker.script

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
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
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.util.Calendar
import javax.inject.Inject
import javax.inject.Singleton

enum class ScheduleMode {
    /** 每天固定时间触发（小时:分钟） */
    DAILY_TIME,

    /** 按固定间隔分钟循环触发 */
    INTERVAL,
}

data class ScriptSchedule(
    val scriptId: String,
    val enabled: Boolean = true,
    val mode: ScheduleMode = ScheduleMode.DAILY_TIME,
    val hour: Int = 8,
    val minute: Int = 0,
    val intervalMinutes: Int = 30,
    val repeat: Boolean = true,
    val nextTriggerAtMs: Long = 0L,
)

/**
 * 脚本定时调度器：支持「每日固定时间」与「固定间隔循环」两种模式。
 * 同时结合应用内协程轮询（15s）与系统 [AlarmManager] 兜底，确保定时触发稳定可靠。
 */
@Singleton
class ScriptScheduler @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val scriptStore: ScriptStore,
    private val scriptSession: ScriptSession,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val _schedules = MutableStateFlow<Map<String, ScriptSchedule>>(loadAll())
    val schedules: StateFlow<Map<String, ScriptSchedule>> = _schedules.asStateFlow()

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

    fun upsert(raw: ScriptSchedule) {
        val now = System.currentTimeMillis()
        val normalized = raw.copy(
            hour = raw.hour.coerceIn(0, 23),
            minute = raw.minute.coerceIn(0, 59),
            intervalMinutes = raw.intervalMinutes.coerceIn(1, 1440),
            nextTriggerAtMs = if (raw.enabled) computeNextTriggerAtMs(raw, now) else 0L,
        )
        val updated = _schedules.value.toMutableMap()
        updated[normalized.scriptId] = normalized
        persist(updated)
    }

    fun remove(scriptId: String) {
        if (!_schedules.value.containsKey(scriptId)) return
        val updated = _schedules.value.toMutableMap()
        updated.remove(scriptId)
        persist(updated)
    }

    fun setEnabled(scriptId: String, enabled: Boolean) {
        val current = _schedules.value[scriptId] ?: return
        upsert(current.copy(enabled = enabled))
    }

    fun checkDueSchedules(nowMs: Long = System.currentTimeMillis()) {
        val current = _schedules.value
        if (current.isEmpty()) return

        var changed = false
        val updated = current.toMutableMap()
        for ((scriptId, schedule) in current) {
            if (!schedule.enabled || schedule.nextTriggerAtMs <= 0L) continue
            if (nowMs >= schedule.nextTriggerAtMs) {
                triggerScript(scriptId)
                updated[scriptId] = if (schedule.repeat) {
                    schedule.copy(nextTriggerAtMs = computeNextTriggerAtMs(schedule, nowMs + 1000L))
                } else {
                    schedule.copy(enabled = false, nextTriggerAtMs = 0L)
                }
                changed = true
            }
        }
        if (changed) {
            persist(updated)
        }
    }

    private fun triggerScript(scriptId: String) {
        scriptStore.refresh()
        val script = scriptStore.find(scriptId)
        if (script == null) {
            Timber.w("Scheduled script not found: %s", scriptId)
            return
        }
        if (scriptSession.isRunning(scriptId)) {
            Timber.i("Scheduled script already running, skipping: %s", scriptId)
            return
        }
        Timber.i("Starting scheduled script: %s", script.name)
        scriptSession.start(script, scriptSession.defaultTargetFor(script))
    }

    private fun persist(map: Map<String, ScriptSchedule>) {
        _schedules.value = map
        val arr = JSONArray()
        map.values.forEach { s ->
            arr.put(
                JSONObject().apply {
                    put("scriptId", s.scriptId)
                    put("enabled", s.enabled)
                    put("mode", s.mode.name)
                    put("hour", s.hour)
                    put("minute", s.minute)
                    put("intervalMinutes", s.intervalMinutes)
                    put("repeat", s.repeat)
                    put("nextTriggerAtMs", s.nextTriggerAtMs)
                }
            )
        }
        prefs.edit { putString(KEY_SCHEDULES_JSON, arr.toString()) }
        rescheduleNextAlarm()
    }

    private fun loadAll(): Map<String, ScriptSchedule> {
        val raw = prefs.getString(KEY_SCHEDULES_JSON, null) ?: return emptyMap()
        val out = LinkedHashMap<String, ScriptSchedule>()
        runCatching {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val scriptId = o.optString("scriptId", "")
                if (scriptId.isBlank()) continue
                val mode = runCatching { ScheduleMode.valueOf(o.optString("mode", "DAILY_TIME")) }
                    .getOrDefault(ScheduleMode.DAILY_TIME)
                val s = ScriptSchedule(
                    scriptId = scriptId,
                    enabled = o.optBoolean("enabled", false),
                    mode = mode,
                    hour = o.optInt("hour", 8).coerceIn(0, 23),
                    minute = o.optInt("minute", 0).coerceIn(0, 59),
                    intervalMinutes = o.optInt("intervalMinutes", 30).coerceIn(1, 1440),
                    repeat = o.optBoolean("repeat", true),
                    nextTriggerAtMs = o.optLong("nextTriggerAtMs", 0L),
                )
                out[scriptId] = s
            }
        }.onFailure { Timber.w(it, "Failed to parse saved script schedules") }
        return out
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
            .filter { it.enabled && it.nextTriggerAtMs > 0L }
            .minOfOrNull { it.nextTriggerAtMs }
        if (nextAt == null) {
            runCatching { alarmManager.cancel(pi) }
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

        /** 纯函数计算下一次触发时间戳（毫秒），便于单元测试验证。 */
        fun computeNextTriggerAtMs(schedule: ScriptSchedule, nowMs: Long): Long {
            return when (schedule.mode) {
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
