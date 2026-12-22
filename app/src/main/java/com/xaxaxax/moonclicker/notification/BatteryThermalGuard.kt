package com.xaxaxax.moonclicker.notification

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

    val safeOverheatTenthsC: Int
        get() = overheatTempC.coerceIn(MIN_OVERHEAT_TEMP_C, MAX_OVERHEAT_TEMP_C) * 10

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
)

sealed interface GuardDecision {
    data object None : GuardDecision
    data class AutoPause(val reason: ProtectionReason, val summary: String) : GuardDecision
    data class AutoResume(val summary: String) : GuardDecision
}

class BatteryThermalGuard {
    @Volatile
    var autoPausedReason: ProtectionReason? = null
        private set

    val isAutoPaused: Boolean
        get() = autoPausedReason != null

    @Synchronized
    fun clear() {
        autoPausedReason = null
    }

    @Synchronized
    fun evaluate(
        config: GuardConfig,
        sample: BatteryThermalSample,
        isAnyScriptRunning: Boolean,
        isAnyScriptPaused: Boolean,
    ): GuardDecision {
        if (!config.enabled || !isAnyScriptRunning) {
            autoPausedReason = null
            return GuardDecision.None
        }

        val batteryKnown = sample.batteryPercent in 0..100
        val tempKnown = sample.tempTenthsC > 0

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
                // 已经暂停，不重复触发
                return GuardDecision.None
            }
            autoPausedReason = reason
            val details = buildList {
                if (isLowBattery) add("电量 ${sample.batteryPercent}%（≤${config.safeBatteryPercent}%）")
                if (isOverheat) add("温度 ${formatTemp(sample.tempTenthsC)}（≥${config.overheatTempC}°C）")
            }.joinToString("，")
            return GuardDecision.AutoPause(reason, "${reason.label}：$details，已自动暂停脚本")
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
                return GuardDecision.AutoResume("设备已恢复安全范围（$parts），脚本自动继续运行")
            }
        }

        return GuardDecision.None
    }

    private fun formatTemp(tenthsC: Int): String = "${tenthsC / 10}.${tenthsC % 10}°C"
}
