package com.xaxaxax.moonclicker.notification

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 低电量与过热自动保护状态机（带回差滞后，避免阈值附近频繁抖动）。
 *
 * - 触发条件：
 *   1. 未充电且电量 <= [GuardConfig.lowBatteryPercent]；
 *   2. 电池温度 >= [GuardConfig.overheatTempC] * 10（单位：0.1°C，与 Android `EXTRA_TEMPERATURE` 一致）。
 * - 自动恢复条件（仅当脚本确实由本保护机制自动暂停时触发，不干扰用户手动暂停）：
 *   1. 已接通充电，或电量回升至 `lowBatteryPercent + 5%` 及以上；
 *   2. 温度回落至 `overheatTempC - 3.0°C` 及以下。
 */
enum class ProtectionReason(val label: String) {
    LOW_BATTERY("低电量保护"),
    OVERHEAT("过热保护"),
    LOW_BATTERY_AND_OVERHEAT("低电量与过热保护"),
}

data class GuardConfig(
    val enabled: Boolean = true,
    val lowBatteryPercent: Int = DEFAULT_LOW_BATTERY_PERCENT,
    val overheatTempC: Int = DEFAULT_OVERHEAT_TEMP_C,
) {
    val safeBatteryPercent: Int
        get() = lowBatteryPercent.coerceIn(MIN_BATTERY_PERCENT, MAX_BATTERY_PERCENT)

    val safeOverheatTempC: Int
        get() = overheatTempC.coerceIn(MIN_OVERHEAT_TEMP_C, MAX_OVERHEAT_TEMP_C)

    val safeOverheatTenthsC: Int
        get() = safeOverheatTempC * 10

    companion object {
        const val DEFAULT_LOW_BATTERY_PERCENT = 15
        const val DEFAULT_OVERHEAT_TEMP_C = 45
        const val MIN_BATTERY_PERCENT = 5
        const val MAX_BATTERY_PERCENT = 50
        const val MIN_OVERHEAT_TEMP_C = 38
        const val MAX_OVERHEAT_TEMP_C = 55
        const val BATTERY_RECOVERY_HYSTERESIS = 5
        const val TEMP_RECOVERY_HYSTERESIS_TENTHS = 30
    }
}

data class BatteryThermalSample(
    val batteryPercent: Int,
    val isCharging: Boolean,
    /** Android BatteryManager.EXTRA_TEMPERATURE，单位 0.1°C（例如 450 = 45.0°C），<0 表示未知。 */
    val tempTenthsC: Int,
) {
    val temperatureC: Double?
        get() = if (tempTenthsC >= 0) tempTenthsC / 10.0 else null

    companion object {
        /** 从 Android 电池广播原始字段安全构造采样（越界电量钳制至 0..100，未知值统一为 -1）。 */
        fun fromRawExtras(
            level: Int,
            scale: Int,
            isCharging: Boolean,
            tempTenthsC: Int,
        ): BatteryThermalSample {
            val pct = if (level >= 0 && scale > 0) ((level * 100) / scale).coerceIn(0, 100) else -1
            val safeTemp = if (tempTenthsC >= 0) tempTenthsC else -1
            return BatteryThermalSample(pct, isCharging, safeTemp)
        }
    }
}

/**
 * 最近一次电量与温控保护评估快照（供 UI、Service 与 MCP 统一读取）。
 */
data class BatteryThermalSnapshot(
    val sample: BatteryThermalSample = BatteryThermalSample(-1, false, -1),
    val config: GuardConfig = GuardConfig(),
    val autoPausedReason: ProtectionReason? = null,
    val lastUpdatedAtMs: Long = 0L,
    val lastDecisionSummary: String? = null,
)

sealed interface GuardDecision {
    data object None : GuardDecision
    data class AutoPause(val reason: ProtectionReason, val summary: String) : GuardDecision
    data class AutoResume(val summary: String) : GuardDecision
}

@Singleton
class BatteryThermalGuard @Inject constructor() {
    @Volatile
    var autoPausedReason: ProtectionReason? = null
        private set

    private val _stateFlow = MutableStateFlow(BatteryThermalSnapshot())
    val stateFlow: StateFlow<BatteryThermalSnapshot> = _stateFlow.asStateFlow()

    val latestSnapshot: BatteryThermalSnapshot
        get() = _stateFlow.value

    val isAutoPaused: Boolean
        get() = autoPausedReason != null

    @Synchronized
    fun clear(nowMs: Long = System.currentTimeMillis()) {
        autoPausedReason = null
        _stateFlow.value = _stateFlow.value.copy(
            autoPausedReason = null,
            lastUpdatedAtMs = nowMs,
        )
    }

    /** 仅更新最新采样与阈值配置，不改变自动暂停状态（供健康查询即时补采）。 */
    @Synchronized
    fun recordObservation(
        config: GuardConfig,
        sample: BatteryThermalSample,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        _stateFlow.value = _stateFlow.value.copy(
            sample = sample,
            config = config,
            autoPausedReason = autoPausedReason,
            lastUpdatedAtMs = nowMs,
        )
    }

    @Synchronized
    fun evaluate(
        config: GuardConfig,
        sample: BatteryThermalSample,
        isAnyScriptRunning: Boolean,
        isAnyScriptPaused: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ): GuardDecision {
        if (!config.enabled || !isAnyScriptRunning) {
            autoPausedReason = null
            _stateFlow.value = _stateFlow.value.copy(
                sample = sample,
                config = config,
                autoPausedReason = null,
                lastUpdatedAtMs = nowMs,
            )
            return GuardDecision.None
        }

        val batteryKnown = sample.batteryPercent in 0..100
        val tempKnown = sample.tempTenthsC >= 0

        val isLowBattery = batteryKnown && !sample.isCharging && sample.batteryPercent <= config.safeBatteryPercent
        val isOverheat = tempKnown && sample.tempTenthsC >= config.safeOverheatTenthsC

        // 若此前由保护机制自动暂停，但用户已手动恢复运行，则清除自动暂停标记
        if (autoPausedReason != null && !isAnyScriptPaused) {
            autoPausedReason = null
        }

        if (isLowBattery || isOverheat) {
            val reason = when {
                isLowBattery && isOverheat -> ProtectionReason.LOW_BATTERY_AND_OVERHEAT
                isLowBattery -> ProtectionReason.LOW_BATTERY
                else -> ProtectionReason.OVERHEAT
            }
            if (autoPausedReason != null || isAnyScriptPaused) {
                // 已经暂停，不重复触发；若由本保护机制暂停，则同步更新最新风险原因（如低电量演变为过热）
                if (autoPausedReason != null) {
                    autoPausedReason = reason
                }
                _stateFlow.value = _stateFlow.value.copy(
                    sample = sample,
                    config = config,
                    autoPausedReason = autoPausedReason,
                    lastUpdatedAtMs = nowMs,
                )
                return GuardDecision.None
            }
            autoPausedReason = reason
            val details = buildList {
                if (isLowBattery) add("电量 ${sample.batteryPercent}%（≤${config.safeBatteryPercent}%）")
                if (isOverheat) add("温度 ${formatTemp(sample.tempTenthsC)}（≥${config.safeOverheatTempC}°C）")
            }.joinToString("，")
            val summary = "${reason.label}：$details，已自动暂停脚本"
            _stateFlow.value = BatteryThermalSnapshot(
                sample = sample,
                config = config,
                autoPausedReason = reason,
                lastUpdatedAtMs = nowMs,
                lastDecisionSummary = summary,
            )
            return GuardDecision.AutoPause(reason, summary)
        }

        // 检查滞后恢复条件（仅恢复由本保护机制触发的暂停）
        if (autoPausedReason != null && isAnyScriptPaused) {
            val batteryRecovered = !batteryKnown || sample.isCharging ||
                sample.batteryPercent >= (config.safeBatteryPercent + GuardConfig.BATTERY_RECOVERY_HYSTERESIS).coerceAtMost(100)
            val tempRecovered = !tempKnown ||
                sample.tempTenthsC <= (config.safeOverheatTenthsC - GuardConfig.TEMP_RECOVERY_HYSTERESIS_TENTHS)

            if (batteryRecovered && tempRecovered) {
                autoPausedReason = null
                val parts = buildList {
                    if (batteryKnown) add("电量 ${sample.batteryPercent}%${if (sample.isCharging) "(充电中)" else ""}")
                    if (tempKnown) add("温度 ${formatTemp(sample.tempTenthsC)}")
                }.joinToString("，")
                val summary = "设备已恢复安全范围（$parts），脚本自动继续运行"
                _stateFlow.value = BatteryThermalSnapshot(
                    sample = sample,
                    config = config,
                    autoPausedReason = null,
                    lastUpdatedAtMs = nowMs,
                    lastDecisionSummary = summary,
                )
                return GuardDecision.AutoResume(summary)
            }
        }

        _stateFlow.value = _stateFlow.value.copy(
            sample = sample,
            config = config,
            autoPausedReason = autoPausedReason,
            lastUpdatedAtMs = nowMs,
        )
        return GuardDecision.None
    }

    private fun formatTemp(tenthsC: Int): String = "${tenthsC / 10}.${kotlin.math.abs(tenthsC % 10)}°C"
}
