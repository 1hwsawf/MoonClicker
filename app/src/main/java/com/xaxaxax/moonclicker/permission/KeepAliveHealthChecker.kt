package com.xaxaxax.moonclicker.permission

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import com.xaxaxax.moonclicker.adb.WirelessAdbConnectionStatus
import com.xaxaxax.moonclicker.adb.WirelessAdbStatusSnapshot
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import timber.log.Timber

enum class HealthStatus {
    OK,
    WARNING,
    MISSING,
}

enum class HealthFixAction {
    OPEN_SHIZUKU_GUIDE,
    CONNECT_SHIZUKU,
    OPEN_WIRELESS_ADB_GUIDE,
    CONNECT_WIRELESS_ADB,
    REQUEST_ROOT,
    OPEN_ACCESSIBILITY_SETTINGS,
    OPEN_OVERLAY_SETTINGS,
    OPEN_NOTIFICATION_SETTINGS,
    REQUEST_BATTERY_WHITELIST,
    OPEN_OEM_AUTOSTART,
    OPEN_APP_DETAILS,
}

data class HealthCheckItem(
    val id: String,
    val title: String,
    val subtitle: String,
    val status: HealthStatus,
    val required: Boolean,
    val actionLabel: String? = null,
    val fixAction: HealthFixAction? = null,
)

data class HealthSnapshot(
    val workMode: WorkMode,
    val shizukuStatus: ShizukuConnectionStatus,
    val rootAvailable: Boolean,
    val accessibilityConnected: Boolean,
    val hasOverlayPermission: Boolean,
    val hasNotificationPermission: Boolean,
    val isIgnoringBatteryOptimizations: Boolean,
    val manufacturer: String = "",
    val wirelessAdbStatus: WirelessAdbStatusSnapshot = WirelessAdbStatusSnapshot(),
)

data class HealthReport(
    val items: List<HealthCheckItem>,
    val scorePercent: Int,
    val readyForBackgroundRun: Boolean,
    val summaryText: String,
    val oemTitle: String,
    val oemHint: String,
)

/**
 * 权限体检与后台保活诊断器。
 * 纯评估逻辑与 Android Framework 隔离，便于单元测试与实时刷新。
 */
object KeepAliveHealthChecker {

    fun collectSnapshot(
        context: Context,
        workMode: WorkMode,
        shizukuStatus: ShizukuConnectionStatus,
        rootAvailable: Boolean,
        accessibilityConnected: Boolean,
        hasNotificationPermission: Boolean,
        wirelessAdbStatus: WirelessAdbStatusSnapshot = WirelessAdbStatusSnapshot(),
    ): HealthSnapshot {
        val ignoringBattery = runCatching {
            val powerManager = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            powerManager?.isIgnoringBatteryOptimizations(context.packageName) == true
        }.onFailure { err ->
            Timber.w(err, "Failed to query battery optimization whitelist status")
        }.getOrDefault(false)

        val notifEnabled = hasNotificationPermission && runCatching {
            NotificationManagerCompat.from(context).areNotificationsEnabled()
        }.onFailure { err ->
            Timber.w(err, "Failed to query NotificationManagerCompat.areNotificationsEnabled")
        }.getOrDefault(false)

        val overlayGranted = runCatching {
            Settings.canDrawOverlays(context)
        }.onFailure { err ->
            Timber.w(err, "Failed to query Settings.canDrawOverlays")
        }.getOrDefault(false)

        return HealthSnapshot(
            workMode = workMode,
            shizukuStatus = shizukuStatus,
            rootAvailable = rootAvailable,
            accessibilityConnected = accessibilityConnected,
            hasOverlayPermission = overlayGranted,
            hasNotificationPermission = notifEnabled,
            isIgnoringBatteryOptimizations = ignoringBattery,
            manufacturer = Build.MANUFACTURER.orEmpty(),
            wirelessAdbStatus = wirelessAdbStatus,
        )
    }

    fun evaluate(snapshot: HealthSnapshot): HealthReport {
        val items = mutableListOf<HealthCheckItem>()

        // 1. 当前工作模式对应的核心执行通道（必选，权重最高）
        when (snapshot.workMode) {
            WorkMode.SHIZUKU -> {
                items += evaluateShizukuChannel(snapshot.shizukuStatus)
            }
            WorkMode.WIRELESS_ADB -> {
                items += evaluateWirelessAdbChannel(snapshot.wirelessAdbStatus)
            }
            WorkMode.ROOT -> {
                val ok = snapshot.rootAvailable
                items += HealthCheckItem(
                    id = "channel_root",
                    title = "Root (su) 核心通道",
                    subtitle = if (ok) {
                        "Root 权限已就绪，可直接注入事件与截屏"
                    } else {
                        "当前模式为 Root，未检测到可用 su 权限"
                    },
                    status = if (ok) HealthStatus.OK else HealthStatus.MISSING,
                    required = true,
                    actionLabel = if (ok) null else "重新检测",
                    fixAction = if (ok) null else HealthFixAction.REQUEST_ROOT,
                )
            }
            WorkMode.ACCESSIBILITY -> {
                val ok = snapshot.accessibilityConnected
                items += HealthCheckItem(
                    id = "channel_accessibility",
                    title = "无障碍核心服务",
                    subtitle = if (ok) {
                        "无障碍服务运行中，可执行触控与节点查询"
                    } else {
                        "当前模式为无障碍，请先在系统设置中开启服务"
                    },
                    status = if (ok) HealthStatus.OK else HealthStatus.MISSING,
                    required = true,
                    actionLabel = if (ok) null else "去开启",
                    fixAction = if (ok) null else HealthFixAction.OPEN_ACCESSIBILITY_SETTINGS,
                )
            }
        }

        // 2. 悬浮窗权限（磨砂胶囊控制条与虚拟屏预览必需）
        items += HealthCheckItem(
            id = "overlay",
            title = "悬浮窗权限",
            subtitle = if (snapshot.hasOverlayPermission) {
                "已授权，可正常显示磨砂胶囊控制与虚拟屏预览"
            } else {
                "未授权，无法在游戏/应用上方显示悬浮控制条"
            },
            status = if (snapshot.hasOverlayPermission) HealthStatus.OK else HealthStatus.MISSING,
            required = true,
            actionLabel = if (snapshot.hasOverlayPermission) null else "去授权",
            fixAction = if (snapshot.hasOverlayPermission) null else HealthFixAction.OPEN_OVERLAY_SETTINGS,
        )

        // 3. 通知权限（前台保活服务与脚本状态通知）
        items += HealthCheckItem(
            id = "notification",
            title = "通知与前台保活权限",
            subtitle = if (snapshot.hasNotificationPermission) {
                "已允许通知，前台保活服务可正常驻留"
            } else {
                "未允许通知，后台切出后更容易被系统回收"
            },
            status = if (snapshot.hasNotificationPermission) HealthStatus.OK else HealthStatus.WARNING,
            required = false,
            actionLabel = if (snapshot.hasNotificationPermission) null else "去开启",
            fixAction = if (snapshot.hasNotificationPermission) null else HealthFixAction.OPEN_NOTIFICATION_SETTINGS,
        )

        // 4. 电池优化白名单（长时间挂机防杀核心）
        items += HealthCheckItem(
            id = "battery_whitelist",
            title = "电池优化白名单",
            subtitle = if (snapshot.isIgnoringBatteryOptimizations) {
                "已加入无限制白名单，熄屏/后台不易被冻结"
            } else {
                "受系统省电策略限制，长时运行脚本可能被杀后台"
            },
            status = if (snapshot.isIgnoringBatteryOptimizations) HealthStatus.OK else HealthStatus.WARNING,
            required = false,
            actionLabel = if (snapshot.isIgnoringBatteryOptimizations) null else "一键加白",
            fixAction = if (snapshot.isIgnoringBatteryOptimizations) null else HealthFixAction.REQUEST_BATTERY_WHITELIST,
        )

        // 5. 非无障碍模式下补充无障碍辅助通道状态（可选）
        if (snapshot.workMode != WorkMode.ACCESSIBILITY) {
            items += HealthCheckItem(
                id = "aux_accessibility",
                title = "无障碍辅助服务（可选）",
                subtitle = if (snapshot.accessibilityConnected) {
                    "已连接，可配合音量键停脚本与节点读取"
                } else {
                    "未开启（Shizuku/Root 模式下不影响核心挂机）"
                },
                status = if (snapshot.accessibilityConnected) HealthStatus.OK else HealthStatus.WARNING,
                required = false,
                actionLabel = if (snapshot.accessibilityConnected) null else "去查看",
                fixAction = if (snapshot.accessibilityConnected) null else HealthFixAction.OPEN_ACCESSIBILITY_SETTINGS,
            )
        }

        // 计算加权健康分：必选项共占 60 分，可选项按剩余 40 分均分
        val requiredItems = items.filter { it.required }
        val optionalItems = items.filterNot { it.required }
        val requiredWeight = 60.0
        val optionalWeight = 40.0
        val reqScore = if (requiredItems.isEmpty()) {
            requiredWeight
        } else {
            requiredItems.count { it.status == HealthStatus.OK } * (requiredWeight / requiredItems.size)
        }
        val optScore = if (optionalItems.isEmpty()) {
            optionalWeight
        } else {
            optionalItems.count { it.status == HealthStatus.OK } * (optionalWeight / optionalItems.size)
        }
        val score = (reqScore + optScore).toInt().coerceIn(0, 100)
        val ready = requiredItems.all { it.status == HealthStatus.OK }
        val missingCount = items.count { it.status != HealthStatus.OK }

        val summary = when {
            missingCount == 0 -> "所有权限与保活配置已就绪，可稳定长时挂机"
            ready -> "核心运行通道已就绪，建议补齐 $missingCount 项保活优化"
            else -> "存在 ${requiredItems.count { it.status != HealthStatus.OK }} 项关键权限未就绪，请先修复"
        }

        val (oemTitle, oemHint) = resolveOemKeepAliveGuide(snapshot.manufacturer)
        return HealthReport(
            items = items,
            scorePercent = score,
            readyForBackgroundRun = ready,
            summaryText = summary,
            oemTitle = oemTitle,
            oemHint = oemHint,
        )
    }

    private fun evaluateWirelessAdbChannel(snapshot: WirelessAdbStatusSnapshot): HealthCheckItem =
        when (snapshot.status) {
            WirelessAdbConnectionStatus.CONNECTED -> HealthCheckItem(
                id = "channel_wireless_adb",
                title = "无线 ADB 核心通道",
                subtitle = "无线 ADB 常驻服务已连接，支持虚拟屏与本机免 Root 注入",
                status = HealthStatus.OK,
                required = true,
            )
            WirelessAdbConnectionStatus.CONNECTING -> HealthCheckItem(
                id = "channel_wireless_adb",
                title = "无线 ADB 核心通道",
                subtitle = "正在通过无线调试自举连接后台服务，请稍候",
                status = HealthStatus.WARNING,
                required = true,
            )
            WirelessAdbConnectionStatus.PAIRED_DISCONNECTED -> HealthCheckItem(
                id = "channel_wireless_adb",
                title = "无线 ADB 核心通道",
                subtitle = snapshot.lastError?.let { "已完成密钥配对，当前未连接（$it）" }
                    ?: "已完成无线调试配对，点击立即连接可免重配自举服务",
                status = HealthStatus.WARNING,
                required = true,
                actionLabel = "立即连接",
                fixAction = HealthFixAction.CONNECT_WIRELESS_ADB,
            )
            WirelessAdbConnectionStatus.UNPAIRED -> HealthCheckItem(
                id = "channel_wireless_adb",
                title = "无线 ADB 核心通道",
                subtitle = "尚未配对本机无线调试，请前往开发者选项完成 6 位配对码配对",
                status = HealthStatus.MISSING,
                required = true,
                actionLabel = "无线配对",
                fixAction = HealthFixAction.OPEN_WIRELESS_ADB_GUIDE,
            )
        }

    private fun evaluateShizukuChannel(status: ShizukuConnectionStatus): HealthCheckItem =
        when (status) {
            ShizukuConnectionStatus.CONNECTED -> HealthCheckItem(
                id = "channel_shizuku",
                title = "Shizuku 核心通道",
                subtitle = "Shizuku 已连接，支持虚拟屏与静默触控注入",
                status = HealthStatus.OK,
                required = true,
                actionLabel = null,
                fixAction = null,
            )
            ShizukuConnectionStatus.CONNECTING -> HealthCheckItem(
                id = "channel_shizuku",
                title = "Shizuku 核心通道",
                subtitle = "正在拉起并连接 Shizuku 后台服务，请稍候...",
                status = HealthStatus.WARNING,
                required = true,
                actionLabel = null,
                fixAction = null,
            )
            ShizukuConnectionStatus.DISCONNECTED -> HealthCheckItem(
                id = "channel_shizuku",
                title = "Shizuku 核心通道",
                subtitle = "Shizuku 已授权待命（按需启动），可点此立即拉起后台服务",
                status = HealthStatus.WARNING,
                required = true,
                actionLabel = "立即连接",
                fixAction = HealthFixAction.CONNECT_SHIZUKU,
            )
            ShizukuConnectionStatus.NEED_PERMISSION -> HealthCheckItem(
                id = "channel_shizuku",
                title = "Shizuku 核心通道",
                subtitle = "Shizuku 运行中但尚未对本应用授权",
                status = HealthStatus.MISSING,
                required = true,
                actionLabel = "去授权",
                fixAction = HealthFixAction.OPEN_SHIZUKU_GUIDE,
            )
            ShizukuConnectionStatus.NOT_RUNNING -> HealthCheckItem(
                id = "channel_shizuku",
                title = "Shizuku 核心通道",
                subtitle = "已安装 Shizuku，但服务尚未启动（请通过无线调试或 ADB 启动）",
                status = HealthStatus.MISSING,
                required = true,
                actionLabel = "去启动",
                fixAction = HealthFixAction.OPEN_SHIZUKU_GUIDE,
            )
            ShizukuConnectionStatus.NOT_INSTALLED -> HealthCheckItem(
                id = "channel_shizuku",
                title = "Shizuku 核心通道",
                subtitle = "当前模式为 Shizuku，但设备尚未安装 Shizuku",
                status = HealthStatus.MISSING,
                required = true,
                actionLabel = "去配置",
                fixAction = HealthFixAction.OPEN_SHIZUKU_GUIDE,
            )
        }

    fun resolveOemKeepAliveGuide(manufacturer: String): Pair<String, String> {
        val brand = manufacturer.trim().lowercase()
        return when {
            brand.contains("xiaomi") || brand.contains("redmi") || brand.contains("poco") ->
                "小米 / HyperOS 保活建议" to
                    "1. 开发者选项开启「USB 调试（安全设置）」；2. 本应用与 Shizuku 省电策略均设为「无限制」并开启「自启动」；3. 最近任务界面下拉锁定卡片。"
            brand.contains("huawei") || brand.contains("honor") ->
                "华为 / 荣耀 保活建议" to
                    "1. 应用启动管理中关闭「自动管理」，手动开启允许自启动、关联启动与后台活动；2. 电池优化设为不允许。"
            brand.contains("oppo") || brand.contains("realme") || brand.contains("oneplus") ->
                "OPPO / 一加 / 真我 保活建议" to
                    "1. 耗电管理中开启「允许完全后台行为」与「允许自启动」；2. 多任务页面点击右上角锁定后台。"
            brand.contains("vivo") || brand.contains("iqoo") ->
                "vivo / iQOO 保活建议" to
                    "1. 电池 -> 后台耗电管理设为「允许后台高耗电」；2. 权限管理开启自启动与悬浮窗；3. 最近任务下拉加锁。"
            brand.contains("samsung") ->
                "三星 One UI 保活建议" to
                    "1. 应用信息 -> 电池设为「不受限制」；2. 在设备维护 -> 电池 -> 后台使用限制中添加到「永不休眠的应用」。"
            else ->
                "通用 Android 保活建议" to
                    "建议将本应用加入系统电池优化白名单、保持常驻通知开启，并在系统多任务界面锁定应用以防后台清理。"
        }
    }

    /**
     * 安全拉起对应系统设置页面，主 Intent 不可用时自动降级到通用设置或应用详情页。
     */
    fun launchFixAction(context: Context, action: HealthFixAction): Boolean {
        val pkg = context.packageName
        val candidates: List<Intent> = when (action) {
            HealthFixAction.OPEN_ACCESSIBILITY_SETTINGS -> listOf(
                Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS),
            )
            HealthFixAction.OPEN_OVERLAY_SETTINGS -> listOf(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$pkg")),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
            )
            HealthFixAction.OPEN_NOTIFICATION_SETTINGS -> listOf(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, pkg),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
            )
            HealthFixAction.REQUEST_BATTERY_WHITELIST -> listOf(
                Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg")),
                Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS),
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
            )
            HealthFixAction.OPEN_OEM_AUTOSTART -> buildOemAutostartIntents() + listOf(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
            )
            HealthFixAction.OPEN_APP_DETAILS -> listOf(
                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")),
            )
            HealthFixAction.OPEN_WIRELESS_ADB_GUIDE -> listOf(
                Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
                Intent(Settings.ACTION_SETTINGS),
            )
            HealthFixAction.OPEN_SHIZUKU_GUIDE,
            HealthFixAction.CONNECT_SHIZUKU,
            HealthFixAction.CONNECT_WIRELESS_ADB,
            HealthFixAction.REQUEST_ROOT -> emptyList()
        }

        for (intent in candidates) {
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            val ok = runCatching { context.startActivity(intent) }
                .onFailure { err -> Timber.d(err, "Candidate fix intent failed for %s", action.name) }
                .isSuccess
            if (ok) return true
        }
        if (candidates.isNotEmpty()) {
            Timber.w("All %d candidate intents failed for HealthFixAction.%s", candidates.size, action.name)
        }
        return false
    }

    private fun buildOemAutostartIntents(): List<Intent> {
        val components = listOf(
            ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            ComponentName("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            ComponentName("com.coloros.safecenter", "com.coloros.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.oplus.safecenter", "com.oplus.safecenter.permission.startup.StartupAppListActivity"),
            ComponentName("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.AddWhiteListActivity"),
            ComponentName("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
        )
        return components.map { Intent().setComponent(it) }
    }
}
