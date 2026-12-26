package com.xaxaxax.moonclicker.permission

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import com.xaxaxax.moonclicker.backend.AccessibilityHealthMonitor
import com.xaxaxax.moonclicker.backend.AccessibilityHealthState
import com.xaxaxax.moonclicker.backend.ChannelHealthSnapshot
import com.xaxaxax.moonclicker.backend.MoonClickerAccessibilityService
import com.xaxaxax.moonclicker.backend.RootMoonClickerService
import com.xaxaxax.moonclicker.adb.WirelessAdbConnectionStatus
import com.xaxaxax.moonclicker.adb.WirelessAdbStatusSnapshot
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.notification.BatteryThermalGuard
import com.xaxaxax.moonclicker.notification.BatteryThermalSample
import com.xaxaxax.moonclicker.notification.BatteryThermalSnapshot
import com.xaxaxax.moonclicker.notification.GuardConfig
import com.xaxaxax.moonclicker.notification.ProtectionReason
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.workbench.SystemHealthController
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import java.util.Locale
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 设备电量与温控保护汇总状态（纯数据，便于跨 UI / MCP / 单测共用）。
 */
data class DevicePowerThermalStatus(
    val batteryPercent: Int,
    val isCharging: Boolean,
    val temperatureC: Double?,
    val protectionEnabled: Boolean,
    val lowBatteryThresholdPercent: Int,
    val overheatThresholdC: Int,
    val autoPausedReason: ProtectionReason?,
    val lastUpdatedAtMs: Long,
    val lastDecisionSummary: String? = null,
)

/**
 * 纯评估输入对象，将 Android 系统采集与健康评估逻辑完全解耦。
 */
data class SystemHealthInput(
    val permissionSnapshot: HealthSnapshot,
    val channelHealth: ChannelHealthSnapshot,
    val accessibilityState: AccessibilityHealthState,
    val powerThermal: DevicePowerThermalStatus,
    val collectedAtMs: Long = System.currentTimeMillis(),
)

/**
 * 全局注入通道、权限与电量温控健康快照（供 UI、Service 与 MCP `get_health_status` 统一复用）。
 */
data class SystemHealthSnapshot(
    val workMode: WorkMode,
    val activeMode: WorkMode,
    val isDegraded: Boolean,
    val channelHealth: ChannelHealthSnapshot,
    val shizukuStatus: ShizukuConnectionStatus,
    val wirelessAdbStatus: WirelessAdbStatusSnapshot = WirelessAdbStatusSnapshot(),
    val rootAvailable: Boolean,
    val accessibilityState: AccessibilityHealthState,
    val accessibilityConnected: Boolean,
    val permissionReport: HealthReport,
    val hasOverlayPermission: Boolean,
    val hasNotificationPermission: Boolean,
    val isIgnoringBatteryOptimizations: Boolean,
    val powerThermal: DevicePowerThermalStatus,
    val canExecuteScripts: Boolean,
    val blockingIssues: List<String>,
    val collectedAtMs: Long,
)

/**
 * 纯 Kotlin 健康评估器：综合注入通道、权限体检分与电量温控保护输出可执行性结论与阻塞原因。
 */
object SystemHealthEvaluator {

    fun evaluate(input: SystemHealthInput): SystemHealthSnapshot {
        val perm = input.permissionSnapshot
        val ch = input.channelHealth
        val activeMode = ch.activeMode
        val report = KeepAliveHealthChecker.evaluate(perm)

        val activeChannelReady = isModeReady(
            mode = activeMode,
            shizukuStatus = perm.shizukuStatus,
            wirelessAdbStatus = perm.wirelessAdbStatus,
            rootAvailable = perm.rootAvailable,
            accessibilityState = input.accessibilityState,
            accessibilityConnected = perm.accessibilityConnected,
        )

        val blockers = mutableListOf<String>()
        if (!activeChannelReady) {
            blockers += when (activeMode) {
                WorkMode.SHIZUKU -> formatShizukuBlocker(perm.shizukuStatus)
                WorkMode.WIRELESS_ADB -> formatWirelessAdbBlocker(perm.wirelessAdbStatus)
                WorkMode.ROOT -> "Root (su) 通道未就绪或未授权"
                WorkMode.ACCESSIBILITY -> when (input.accessibilityState) {
                    AccessibilityHealthState.DISCONNECTED_ZOMBIE ->
                        "无障碍服务异常断连（DISCONNECTED_ZOMBIE），需在系统设置重新开关"
                    AccessibilityHealthState.INTERRUPTED ->
                        "无障碍服务被系统中断（INTERRUPTED），需重新启用"
                    else -> "无障碍服务尚未开启（${input.accessibilityState.name}）"
                }
            }
        }

        val thermal = input.powerThermal
        if (thermal.autoPausedReason != null) {
            blockers += "设备处于${thermal.autoPausedReason.label}自动暂停状态"
        }

        val canExecute = activeChannelReady && thermal.autoPausedReason == null

        return SystemHealthSnapshot(
            workMode = perm.workMode,
            activeMode = activeMode,
            isDegraded = ch.isDegraded,
            channelHealth = ch,
            shizukuStatus = perm.shizukuStatus,
            wirelessAdbStatus = perm.wirelessAdbStatus,
            rootAvailable = perm.rootAvailable,
            accessibilityState = input.accessibilityState,
            accessibilityConnected = perm.accessibilityConnected,
            permissionReport = report,
            hasOverlayPermission = perm.hasOverlayPermission,
            hasNotificationPermission = perm.hasNotificationPermission,
            isIgnoringBatteryOptimizations = perm.isIgnoringBatteryOptimizations,
            powerThermal = thermal,
            canExecuteScripts = canExecute,
            blockingIssues = blockers,
            collectedAtMs = input.collectedAtMs,
        )
    }

    private fun formatShizukuBlocker(status: ShizukuConnectionStatus): String = when (status) {
        ShizukuConnectionStatus.DISCONNECTED ->
            "Shizuku 已授权待命但后台服务尚未连接（status=DISCONNECTED，运行脚本或点击立即连接将自动拉起）"
        ShizukuConnectionStatus.CONNECTING ->
            "Shizuku 后台服务正在连接中（status=CONNECTING）"
        ShizukuConnectionStatus.NEED_PERMISSION ->
            "Shizuku 尚未对本应用授权（status=NEED_PERMISSION）"
        ShizukuConnectionStatus.NOT_RUNNING ->
            "Shizuku 服务尚未启动（status=NOT_RUNNING）"
        ShizukuConnectionStatus.NOT_INSTALLED ->
            "设备尚未安装 Shizuku（status=NOT_INSTALLED）"
        ShizukuConnectionStatus.CONNECTED ->
            "Shizuku 通道已连接（status=CONNECTED）"
    }

    private fun formatWirelessAdbBlocker(status: WirelessAdbStatusSnapshot): String = when (status.status) {
        WirelessAdbConnectionStatus.UNPAIRED ->
            "无线 ADB 尚未配对（status=UNPAIRED，请先在开发者选项完成无线调试配对）"
        WirelessAdbConnectionStatus.PAIRED_DISCONNECTED ->
            "无线 ADB 已配对但未连接（status=PAIRED_DISCONNECTED${status.lastError?.let { ", $it" }.orEmpty()}）"
        WirelessAdbConnectionStatus.CONNECTING ->
            "无线 ADB 后台服务正在连接中（status=CONNECTING）"
        WirelessAdbConnectionStatus.CONNECTED ->
            "无线 ADB 通道已连接（status=CONNECTED）"
    }

    private fun isModeReady(
        mode: WorkMode,
        shizukuStatus: ShizukuConnectionStatus,
        wirelessAdbStatus: WirelessAdbStatusSnapshot,
        rootAvailable: Boolean,
        accessibilityState: AccessibilityHealthState,
        accessibilityConnected: Boolean,
    ): Boolean = when (mode) {
        WorkMode.SHIZUKU -> shizukuStatus == ShizukuConnectionStatus.CONNECTED
        WorkMode.WIRELESS_ADB -> wirelessAdbStatus.connected && wirelessAdbStatus.status == WirelessAdbConnectionStatus.CONNECTED
        WorkMode.ROOT -> rootAvailable
        WorkMode.ACCESSIBILITY ->
            accessibilityConnected && accessibilityState == AccessibilityHealthState.CONNECTED
    }
}

/**
 * 格式化输出工具：支持紧凑文本（供 Agent 快速决策）与结构化 JSON（供程序化消费）。
 */
object SystemHealthFormatter {

    fun formatText(snapshot: SystemHealthSnapshot, recentLogs: List<String> = emptyList()): String = buildString {
        append("canExecuteScripts=").append(snapshot.canExecuteScripts)
        append(" preferredMode=").append(snapshot.workMode.name)
        append(" activeMode=").append(snapshot.activeMode.name)
        append(" degraded=").append(snapshot.isDegraded)
        append(" score=").append(snapshot.permissionReport.scorePercent).append("%")
        append(" readyForBackground=").append(snapshot.permissionReport.readyForBackgroundRun)

        append("\nchannels:")
        append("\n  shizuku=").append(snapshot.shizukuStatus.name)
        snapshot.channelHealth.channelStates[WorkMode.SHIZUKU]?.let {
            append(" (healthy=").append(it.healthy).append(", ").append(it.detail).append(")")
        }
        append("\n  wirelessAdb=").append(snapshot.wirelessAdbStatus.status.name)
        append(" (paired=").append(snapshot.wirelessAdbStatus.paired)
        append(", connected=").append(snapshot.wirelessAdbStatus.connected).append(")")
        snapshot.channelHealth.channelStates[WorkMode.WIRELESS_ADB]?.let {
            append(" [probe healthy=").append(it.healthy).append(", ").append(it.detail).append("]")
        }
        append("\n  root=").append(if (snapshot.rootAvailable) "AVAILABLE" else "UNAVAILABLE")
        snapshot.channelHealth.channelStates[WorkMode.ROOT]?.let {
            append(" (healthy=").append(it.healthy).append(", ").append(it.detail).append(")")
        }
        append("\n  accessibility=").append(snapshot.accessibilityState.name)
        append(" (connected=").append(snapshot.accessibilityConnected).append(")")
        append("\n  heartbeat=").append(snapshot.channelHealth.heartbeatRunning)
        append(" failovers=").append(snapshot.channelHealth.failoverCount)
        append(" recoveries=").append(snapshot.channelHealth.recoveryCount)
        append(" lastEvent=").append(snapshot.channelHealth.lastEvent)

        append("\npermissions:")
        append(" overlay=").append(snapshot.hasOverlayPermission)
        append(" notification=").append(snapshot.hasNotificationPermission)
        append(" batteryWhitelist=").append(snapshot.isIgnoringBatteryOptimizations)
        append(" summary=").append(snapshot.permissionReport.summaryText)

        val pt = snapshot.powerThermal
        val batteryStr = if (pt.batteryPercent in 0..100) "${pt.batteryPercent}%" else "unknown"
        val tempStr = pt.temperatureC?.let { String.format(Locale.US, "%.1fC", it) } ?: "unknown"
        append("\npowerThermal:")
        append(" battery=").append(batteryStr)
        append(" charging=").append(pt.isCharging)
        append(" temp=").append(tempStr)
        append(" protectionEnabled=").append(pt.protectionEnabled)
        append(" lowBatteryThreshold=").append(pt.lowBatteryThresholdPercent).append("%")
        append(" overheatThreshold=").append(pt.overheatThresholdC).append("C")
        append(" autoPausedReason=").append(pt.autoPausedReason?.name ?: "NONE")

        if (snapshot.blockingIssues.isNotEmpty()) {
            append("\nblockingIssues:")
            for (issue in snapshot.blockingIssues) {
                append("\n  - ").append(issue)
            }
        }
        if (recentLogs.isNotEmpty()) {
            append("\nrecentLogs:")
            for (line in recentLogs) {
                append("\n  ").append(line)
            }
        }
    }

    fun toJson(snapshot: SystemHealthSnapshot, recentLogs: List<String> = emptyList()): JsonObject = buildJsonObject {
        put("canExecuteScripts", snapshot.canExecuteScripts)
        put("preferredMode", snapshot.workMode.name)
        put("activeMode", snapshot.activeMode.name)
        put("isDegraded", snapshot.isDegraded)
        put("collectedAtMs", snapshot.collectedAtMs)
        putJsonArray("blockingIssues") {
            snapshot.blockingIssues.forEach { add(it) }
        }
        putJsonObject("channels") {
            put("shizukuStatus", snapshot.shizukuStatus.name)
            putJsonObject("wirelessAdb") {
                put("status", snapshot.wirelessAdbStatus.status.name)
                put("paired", snapshot.wirelessAdbStatus.paired)
                put("connected", snapshot.wirelessAdbStatus.connected)
                snapshot.wirelessAdbStatus.lastHost?.let { put("lastHost", it) }
                if (snapshot.wirelessAdbStatus.lastPort > 0) put("lastPort", snapshot.wirelessAdbStatus.lastPort)
                snapshot.wirelessAdbStatus.lastError?.let { put("lastError", it) }
            }
            put("rootAvailable", snapshot.rootAvailable)
            put("accessibilityState", snapshot.accessibilityState.name)
            put("accessibilityConnected", snapshot.accessibilityConnected)
            put("heartbeatRunning", snapshot.channelHealth.heartbeatRunning)
            put("failoverCount", snapshot.channelHealth.failoverCount)
            put("recoveryCount", snapshot.channelHealth.recoveryCount)
            put("lastEvent", snapshot.channelHealth.lastEvent)
            putJsonObject("probes") {
                for ((mode, probe) in snapshot.channelHealth.channelStates) {
                    putJsonObject(mode.name) {
                        put("healthy", probe.healthy)
                        put("detail", probe.detail)
                        put("lastCheckedAtMs", probe.lastCheckedAtMs)
                    }
                }
            }
        }
        putJsonObject("permissions") {
            put("scorePercent", snapshot.permissionReport.scorePercent)
            put("readyForBackgroundRun", snapshot.permissionReport.readyForBackgroundRun)
            put("summary", snapshot.permissionReport.summaryText)
            put("overlay", snapshot.hasOverlayPermission)
            put("notification", snapshot.hasNotificationPermission)
            put("batteryWhitelist", snapshot.isIgnoringBatteryOptimizations)
            putJsonArray("items") {
                for (item in snapshot.permissionReport.items) {
                    add(
                        buildJsonObject {
                            put("id", item.id)
                            put("title", item.title)
                            put("status", item.status.name)
                            put("required", item.required)
                            put("subtitle", item.subtitle)
                        },
                    )
                }
            }
        }
        putJsonObject("powerThermal") {
            val pt = snapshot.powerThermal
            put("batteryPercent", pt.batteryPercent)
            put("isCharging", pt.isCharging)
            if (pt.temperatureC != null) put("temperatureC", pt.temperatureC)
            put("protectionEnabled", pt.protectionEnabled)
            put("lowBatteryThresholdPercent", pt.lowBatteryThresholdPercent)
            put("overheatThresholdC", pt.overheatThresholdC)
            put("autoPausedReason", pt.autoPausedReason?.name ?: "NONE")
            put("lastUpdatedAtMs", pt.lastUpdatedAtMs)
            pt.lastDecisionSummary?.let { put("lastDecisionSummary", it) }
        }
        if (recentLogs.isNotEmpty()) {
            putJsonArray("recentLogs") {
                recentLogs.forEach { add(it) }
            }
        }
    }
}

/**
 * 统一系统健康检查服务（AUD-B6）：聚合工作模式、Shizuku/Root/无障碍通道、权限体检与电量温控状态，
 * 供 App 与 MCP `get_health_status` 共用同一份事实源。
 */
@Singleton
class SystemHealthService @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appSettings: AppSettings,
    private val shizukuManager: ShizukuManager,
    private val permissionManager: PermissionManager,
    private val batteryThermalGuard: BatteryThermalGuard,
    private val logStore: PersistentLogStore,
) : SystemHealthController {

    @Volatile
    private var lastRootAvailable: Boolean? = null

    override suspend fun inspect(refresh: Boolean): SystemHealthSnapshot {
        if (refresh) {
            permissionManager.refreshPermissions()
            shizukuManager.refreshAccess()
        }

        val rootOk = if (refresh || lastRootAvailable == null) {
            withContext(Dispatchers.IO) {
                runCatching { RootMoonClickerService.isRootAvailable() }.getOrElse { err ->
                    if (err is CancellationException) throw err
                    Timber.w(err, "Failed to probe root availability")
                    false
                }
            }.also { lastRootAvailable = it }
        } else {
            lastRootAvailable ?: false
        }

        val accessibilityState = AccessibilityHealthMonitor.inspectCurrentHealth(context)
        val accessibilityConnected = MoonClickerAccessibilityService.instance != null
        val workMode = appSettings.workMode.value
        val shizukuStatus = shizukuManager.statusFlow.value

        val wirelessAdbStatus = shizukuManager.wirelessAdbStatusFlow.value
        val permissionSnapshot = KeepAliveHealthChecker.collectSnapshot(
            context = context,
            workMode = workMode,
            shizukuStatus = shizukuStatus,
            rootAvailable = rootOk,
            accessibilityConnected = accessibilityConnected,
            hasNotificationPermission = permissionManager.hasNotificationPermission.value,
            wirelessAdbStatus = wirelessAdbStatus,
        )

        val powerThermal = collectPowerThermalStatus(refresh)
        val snapshot = SystemHealthEvaluator.evaluate(
            SystemHealthInput(
                permissionSnapshot = permissionSnapshot,
                channelHealth = shizukuManager.channelHealthFlow.value,
                accessibilityState = accessibilityState,
                powerThermal = powerThermal,
            ),
        )

        if (refresh || snapshot.blockingIssues.isNotEmpty()) {
            val statusSummary = if (snapshot.canExecuteScripts) {
                "体检通过：mode=${snapshot.activeMode.name} score=${snapshot.permissionReport.scorePercent}% battery=${snapshot.powerThermal.batteryPercent}%"
            } else {
                "体检发现阻塞项：${snapshot.blockingIssues.joinToString("; ")}"
            }
            logStore.appendSystem(HEALTH_LOG_ID, "HEALTH", statusSummary)
        }
        return snapshot
    }

    private fun collectPowerThermalStatus(refresh: Boolean): DevicePowerThermalStatus {
        val currentConfig = GuardConfig(
            enabled = appSettings.deviceProtectionEnabled.value,
            lowBatteryPercent = appSettings.lowBatteryPausePercent.value,
            overheatTempC = appSettings.overheatPauseTempC.value,
        )
        var guardSnapshot: BatteryThermalSnapshot = batteryThermalGuard.latestSnapshot
        if (refresh || guardSnapshot.lastUpdatedAtMs == 0L) {
            readStickyBatterySample()?.let { liveSample ->
                batteryThermalGuard.recordObservation(currentConfig, liveSample)
                guardSnapshot = batteryThermalGuard.latestSnapshot
            }
        }
        return DevicePowerThermalStatus(
            batteryPercent = guardSnapshot.sample.batteryPercent,
            isCharging = guardSnapshot.sample.isCharging,
            temperatureC = guardSnapshot.sample.temperatureC,
            protectionEnabled = currentConfig.enabled,
            lowBatteryThresholdPercent = currentConfig.safeBatteryPercent,
            overheatThresholdC = currentConfig.safeOverheatTempC,
            autoPausedReason = guardSnapshot.autoPausedReason,
            lastUpdatedAtMs = guardSnapshot.lastUpdatedAtMs,
            lastDecisionSummary = guardSnapshot.lastDecisionSummary,
        )
    }

    private fun readStickyBatterySample(): BatteryThermalSample? = runCatching {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return@runCatching null
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL
        val tempTenths = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
        BatteryThermalSample.fromRawExtras(level, scale, charging, tempTenths)
    }.onFailure { err ->
        Timber.w(err, "Failed to read sticky battery broadcast")
    }.getOrNull()

    companion object {
        const val HEALTH_LOG_ID = "_system_health"
    }
}
