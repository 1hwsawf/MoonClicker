package com.xaxaxax.moonclicker.backend

import android.content.Context
import android.content.Intent
import android.provider.Settings
import timber.log.Timber

/**
 * 无障碍服务健康状态枚举：区分「未开启」与最常见的「假开启/被系统强杀断连（Zombie）」。
 */
enum class AccessibilityHealthState {
    /** 服务实例存活且未中断。 */
    CONNECTED,

    /** 系统设置里未启用，且进程中无活跃实例。 */
    NOT_ENABLED,

    /** 系统设置仍显示开启，或此前正常连接后被系统回收/强杀断连。 */
    DISCONNECTED_ZOMBIE,

    /** 服务收到系统 onInterrupt() 回调，运行可能受限。 */
    INTERRUPTED,
}

sealed interface AccessibilityLifecycleEvent {
    data object Idle : AccessibilityLifecycleEvent
    data object Connected : AccessibilityLifecycleEvent
    data object Interrupted : AccessibilityLifecycleEvent
    data class Disconnected(val timestampMs: Long) : AccessibilityLifecycleEvent
}

/**
 * 无障碍服务健康评估与恢复引导工具（纯逻辑与系统设置检测分离，便于单测验证）。
 */
object AccessibilityHealthMonitor {

    fun evaluateHealth(
        isEnabledInSystemSettings: Boolean,
        isServiceInstanceAlive: Boolean,
        wasInterrupted: Boolean,
        wasEverConnected: Boolean,
    ): AccessibilityHealthState {
        return when {
            isServiceInstanceAlive && wasInterrupted -> AccessibilityHealthState.INTERRUPTED
            isServiceInstanceAlive -> AccessibilityHealthState.CONNECTED
            isEnabledInSystemSettings || wasEverConnected -> AccessibilityHealthState.DISCONNECTED_ZOMBIE
            else -> AccessibilityHealthState.NOT_ENABLED
        }
    }

    /**
     * 判断是否应在主页或悬浮窗展示无障碍恢复引导：
     * 仅在当前工作模式为无障碍模式且服务未正常连接时提示，避免干扰 Shizuku/Root 模式用户。
     */
    fun shouldShowRecoveryBanner(
        workMode: WorkMode,
        state: AccessibilityHealthState,
    ): Boolean = workMode == WorkMode.ACCESSIBILITY && state != AccessibilityHealthState.CONNECTED

    /**
     * 解析 Android `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES` 冒号分隔字符串，
     * 判断指定包名/服务类是否处于开启列表。
     */
    fun isComponentEnabledInSettingString(
        enabledServicesSetting: String?,
        packageName: String,
        serviceClassName: String,
    ): Boolean {
        if (enabledServicesSetting.isNullOrBlank() || packageName.isBlank() || serviceClassName.isBlank()) return false
        val shortName = if (serviceClassName.startsWith("$packageName.")) {
            serviceClassName.removePrefix(packageName)
        } else {
            serviceClassName
        }
        val expectedFull = "$packageName/$serviceClassName"
        val expectedShort = "$packageName/$shortName"
        return enabledServicesSetting
            .split(':')
            .any { entry ->
                val trimmed = entry.trim()
                trimmed.equals(expectedFull, ignoreCase = true) ||
                    trimmed.equals(expectedShort, ignoreCase = true)
            }
    }

    fun isServiceEnabledInSettings(context: Context): Boolean {
        val setting = runCatching {
            Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
        }.onFailure { Timber.w(it, "Failed to read ENABLED_ACCESSIBILITY_SERVICES setting") }
            .getOrNull()
        return isComponentEnabledInSettingString(
            enabledServicesSetting = setting,
            packageName = context.packageName,
            serviceClassName = MoonClickerAccessibilityService::class.java.name,
        )
    }

    fun inspectCurrentHealth(context: Context): AccessibilityHealthState {
        return evaluateHealth(
            isEnabledInSystemSettings = isServiceEnabledInSettings(context),
            isServiceInstanceAlive = MoonClickerAccessibilityService.instance != null,
            wasInterrupted = MoonClickerAccessibilityService.wasInterrupted,
            wasEverConnected = MoonClickerAccessibilityService.wasEverConnected,
        )
    }

    fun openAccessibilitySettings(context: Context) {
        runCatching {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            context.startActivity(intent)
        }.onFailure { Timber.w(it, "Failed to open Android accessibility settings") }
    }

    fun bannerTitle(state: AccessibilityHealthState): String = when (state) {
        AccessibilityHealthState.DISCONNECTED_ZOMBIE -> "无障碍服务异常断连"
        AccessibilityHealthState.INTERRUPTED -> "无障碍服务被系统中断"
        AccessibilityHealthState.NOT_ENABLED -> "无障碍服务尚未开启"
        AccessibilityHealthState.CONNECTED -> "无障碍服务运行正常"
    }

    fun bannerDescription(state: AccessibilityHealthState): String = when (state) {
        AccessibilityHealthState.DISCONNECTED_ZOMBIE ->
            "检测到系统已回收无障碍服务（开关可能仍显示开启）。请进入系统无障碍设置，先关闭再重新开启 MoonClicker，并将本应用加入电池优化白名单。"
        AccessibilityHealthState.INTERRUPTED ->
            "无障碍服务刚刚收到系统中断信号，可能导致点击或截屏失效。建议前往设置重新开关一次服务。"
        AccessibilityHealthState.NOT_ENABLED ->
            "当前处于无障碍模式，需要开启 MoonClicker 无障碍服务才能执行自动化操作与免 Root 截屏。"
        AccessibilityHealthState.CONNECTED -> ""
    }

    fun bannerActionLabel(state: AccessibilityHealthState): String = when (state) {
        AccessibilityHealthState.DISCONNECTED_ZOMBIE -> "一键恢复"
        AccessibilityHealthState.INTERRUPTED -> "重新开启"
        AccessibilityHealthState.NOT_ENABLED -> "前往开启"
        AccessibilityHealthState.CONNECTED -> ""
    }
}
