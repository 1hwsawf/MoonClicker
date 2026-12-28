package com.xaxaxax.moonclicker.ui.setting

import android.Manifest
import android.content.res.Configuration
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AdminPanelSettings
import androidx.compose.material.icons.filled.DeveloperMode
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.HealthAndSafety
import androidx.compose.material.icons.filled.Layers
import androidx.compose.material.icons.filled.SystemUpdate
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumTopAppBar
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.TopLevelDestination
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.overlay.FloatingSkinConfig
import com.xaxaxax.moonclicker.overlay.FloatingThemePreset
import com.xaxaxax.moonclicker.overlay.VolumeKeyShortcutAction
import com.xaxaxax.moonclicker.script.BootAutoStartPhase
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import com.xaxaxax.moonclicker.ui.component.PermissionRationaleDialog
import com.xaxaxax.moonclicker.ui.component.PermissionRow
import com.xaxaxax.moonclicker.ui.component.Section
import com.xaxaxax.moonclicker.ui.component.ShizukuSetupDialog
import com.xaxaxax.moonclicker.ui.component.WirelessAdbSetupDialog
import com.xaxaxax.moonclicker.ui.component.SingleChoiceDialog
import com.xaxaxax.moonclicker.ui.component.ToggleSettingItem
import com.xaxaxax.moonclicker.ui.component.shizukuStatusAppearance
import com.xaxaxax.moonclicker.ui.theme.MoonClickerTheme
import com.xaxaxax.moonclicker.ui.theme.SuccessColor
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.milliseconds

enum class RationaleDialogType {
    NOTIFICATION,
    LOCAL_NETWORK,
}

/** 设置二级菜单分类定义。 */
enum class SettingsCategory(val title: String) {
    EXECUTION_AND_PERMISSIONS("运行模式与权限"),
    OVERLAY_AND_AFK("悬浮窗与静止截图"),
    COMPONENTS_AND_ENGINES("扩展组件与引擎"),
    GENERAL_AND_DISPLAY("通用与显示");

    companion object {
        fun fromRouteName(name: String): SettingsCategory =
            entries.firstOrNull { it.name == name } ?: GENERAL_AND_DISPLAY
    }
}

/**
 * 一级设置首页：按功能模块进行分类导航，避免单页堆叠过多选项。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SettingsScreen(
    onNavigateToCategory: (SettingsCategory) -> Unit = {},
    onNavigateToHealthCheck: () -> Unit = {},
    onNavigateToAbout: () -> Unit = {},
    onNavigateToDeveloperOptions: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        viewModel.consumeMessage()
    }

    val updateViewModel: UpdateSettingsViewModel = hiltViewModel()
    val updateState by updateViewModel.uiState.collectAsState()
    UpdateSettingsHost(updateViewModel)

    SettingsOverviewContent(
        uiState = uiState,
        onRefresh = { viewModel.refreshPermissions(true) },
        onNavigateToCategory = onNavigateToCategory,
        onNavigateToHealthCheck = onNavigateToHealthCheck,
        updateSection = {
            UpdateRow(updateViewModel)
            HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
            ToggleSettingItem(
                name = "自动更新",
                description = "自动检测 hwsawf.asia 最新版本并在发现更高版本时自动下载",
                checked = updateState.autoCheck && updateState.autoDownload,
                onCheckedChange = { enabled ->
                    updateViewModel.setAutoCheckUpdates(enabled)
                    updateViewModel.setAutoDownloadUpdates(enabled)
                },
            )
        },
        onNavigateToAbout = onNavigateToAbout,
        onNavigateToDeveloperOptions = onNavigateToDeveloperOptions,
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SettingsOverviewContent(
    uiState: SettingsUiState,
    onRefresh: () -> Unit,
    onNavigateToCategory: (SettingsCategory) -> Unit,
    onNavigateToHealthCheck: () -> Unit = {},
    updateSection: @Composable () -> Unit = {},
    onNavigateToAbout: () -> Unit,
    onNavigateToDeveloperOptions: () -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val pullRefreshState = rememberPullToRefreshState()

    val workModeLabel = when (uiState.workMode) {
        WorkMode.SHIZUKU -> stringResource(R.string.settings_work_mode_shizuku)
        WorkMode.WIRELESS_ADB -> stringResource(R.string.settings_work_mode_wireless_adb)
        WorkMode.ROOT -> stringResource(R.string.settings_work_mode_root)
        WorkMode.ACCESSIBILITY -> stringResource(R.string.settings_work_mode_accessibility)
    }
    val (shizukuLabel, _) = shizukuStatusAppearance(uiState.shizukuStatus)
    val permissionSummary = buildString {
        append(workModeLabel)
        append(" · ")
        append(
            if (uiState.workMode == WorkMode.SHIZUKU) shizukuLabel
            else if (uiState.shizukuStatus.isConnected) stringResource(R.string.permission_granted)
            else stringResource(R.string.permission_not_granted)
        )
        if (!uiState.hasNotificationPermission) {
            append(" · 通知未授权")
        }
    }
    val overlaySummary = buildString {
        append(if (uiState.floatingControlEnabled) "磨砂胶囊悬浮窗已开启" else "悬浮窗已关闭")
        append(" · ")
        append(
            if (uiState.autoScreenshotEnabled) {
                "静止截图(${uiState.autoScreenshotIntervalSec}s / 阈值${uiState.autoScreenshotStaticThresholdPercent}%)"
            } else {
                "静止截图关闭"
            }
        )
    }

    Scaffold(
        topBar = {
            MediumTopAppBar(
                title = { Text(stringResource(R.string.nav_settings)) },
                scrollBehavior = scrollBehavior,
            )
        }
    ) { innerPadding ->
        PullToRefreshBox(
            state = pullRefreshState,
            isRefreshing = uiState.isRefreshing,
            onRefresh = onRefresh,
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            indicator = {
                PullToRefreshDefaults.Indicator(
                    state = pullRefreshState,
                    isRefreshing = uiState.isRefreshing,
                    modifier = Modifier.align(Alignment.TopCenter),
                )
            },
        ) {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
            ) {
                item {
                    Section(name = "功能分类") {
                        SettingsMenuRow(
                            icon = Icons.Default.AdminPanelSettings,
                            title = SettingsCategory.EXECUTION_AND_PERMISSIONS.title,
                            subtitle = permissionSummary,
                            onClick = { onNavigateToCategory(SettingsCategory.EXECUTION_AND_PERMISSIONS) },
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                        SettingsMenuRow(
                            icon = Icons.Default.HealthAndSafety,
                            title = "一键权限获取与保活引导",
                            subtitle = "集中获取执行通道、悬浮窗、通知、电池白名单与机型保活权限",
                            onClick = onNavigateToHealthCheck,
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                        SettingsMenuRow(
                            icon = Icons.Default.Layers,
                            title = SettingsCategory.OVERLAY_AND_AFK.title,
                            subtitle = overlaySummary,
                            onClick = { onNavigateToCategory(SettingsCategory.OVERLAY_AND_AFK) },
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                        SettingsMenuRow(
                            icon = Icons.Default.Extension,
                            title = SettingsCategory.COMPONENTS_AND_ENGINES.title,
                            subtitle = "国内加速/第三方下载源、OCR、皮卡鱼引擎、自定义插件与组件",
                            onClick = { onNavigateToCategory(SettingsCategory.COMPONENTS_AND_ENGINES) },
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                        SettingsMenuRow(
                            icon = Icons.Default.Tune,
                            title = SettingsCategory.GENERAL_AND_DISPLAY.title,
                            subtitle = if (uiState.bootAutoStartEnabled) {
                                "开机自启已开启 · 语言、默认启动页、模拟器适配"
                            } else {
                                "开机自启、语言、默认启动页、模拟器适配"
                            },
                            onClick = { onNavigateToCategory(SettingsCategory.GENERAL_AND_DISPLAY) },
                        )
                    }
                }

                item {
                    Section(name = "系统与关于") {
                        updateSection()
                        HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                        SettingsMenuRow(
                            icon = Icons.Default.Info,
                            title = stringResource(R.string.settings_about),
                            subtitle = "官方网站 (hwsawf.asia)、版本信息、交流 Q 群与开源协议",
                            onClick = onNavigateToAbout,
                        )
                        if (uiState.isDeveloperOptionsUnlocked) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                            SettingsMenuRow(
                                icon = Icons.Default.DeveloperMode,
                                title = stringResource(R.string.about_developer_options),
                                subtitle = "Workbench 调试服务与高级选项",
                                onClick = onNavigateToDeveloperOptions,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsMenuRow(
    icon: ImageVector,
    title: String,
    subtitle: String,
    showArrow: Boolean = true,
    onClick: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(24.dp),
        )
        Spacer(modifier = Modifier.width(16.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(text = title, style = MaterialTheme.typography.bodyLarge)
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (showArrow) {
            Icon(
                imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/**
 * 二级设置子菜单页面：按分类展示对应配置项，保留原有全部交互与权限引导能力。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsCategoryScreen(
    category: SettingsCategory,
    onNavigateBack: () -> Unit,
    onNavigateToHealthCheck: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        viewModel.consumeMessage()
    }

    val activityResultLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.StartActivityForResult()
    ) {
        viewModel.refreshPermissions()
    }
    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshPermissions()
    }
    val localNetworkPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshPermissions()
    }

    var activeRationale by remember { mutableStateOf<RationaleDialogType?>(null) }
    var showShizukuSetup by rememberSaveable { mutableStateOf(false) }
    var showWirelessAdbSetup by rememberSaveable { mutableStateOf(false) }

    if (showShizukuSetup) {
        ShizukuSetupDialog(onDismiss = { showShizukuSetup = false })
    }

    if (showWirelessAdbSetup) {
        WirelessAdbSetupDialog(onDismiss = {
            showWirelessAdbSetup = false
            viewModel.refreshPermissions()
        })
    }

    when (activeRationale) {
        RationaleDialogType.NOTIFICATION -> {
            PermissionRationaleDialog(
                title = stringResource(R.string.permission_notification_rationale_title),
                description = stringResource(R.string.permission_notification_rationale_desc),
                icon = painterResource(R.drawable.ic_launcher_foreground),
                confirmText = stringResource(R.string.permission_action_proceed),
                dismissText = stringResource(R.string.permission_action_cancel),
                shizukuActionLabel = stringResource(R.string.permission_action_via_shizuku)
                    .takeIf { uiState.shizukuStatus.isAuthorized },
                onShizukuAction = viewModel::grantNotificationPermissionViaShizuku
                    .takeIf { uiState.shizukuStatus.isAuthorized },
                onConfirm = {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        activityResultLauncher.launch(viewModel.getNotificationSettingsIntent())
                    }
                },
                onDismiss = { activeRationale = null },
            )
        }
        RationaleDialogType.LOCAL_NETWORK -> {
            PermissionRationaleDialog(
                title = stringResource(R.string.permission_local_network_rationale_title),
                description = stringResource(R.string.permission_local_network_rationale_desc),
                icon = painterResource(R.drawable.ic_launcher_foreground),
                confirmText = stringResource(R.string.permission_action_proceed),
                dismissText = stringResource(R.string.permission_action_cancel),
                onConfirm = {
                    localNetworkPermissionLauncher.launch("android.permission.ACCESS_LOCAL_NETWORK")
                },
                onDismiss = { activeRationale = null },
            )
        }
        null -> {}
    }

    if (category == SettingsCategory.COMPONENTS_AND_ENGINES) {
        ComponentsAndEnginesHubScreen(onNavigateBack = onNavigateBack)
        return
    }

    SettingsCategoryContent(
        category = category,
        uiState = uiState,
        onNavigateBack = onNavigateBack,
        onNavigateToHealthCheck = onNavigateToHealthCheck,
        onShizukuSetup = { showShizukuSetup = true },
        onRequestNotificationPermission = {
            if (uiState.hasNotificationPermission) {
                activityResultLauncher.launch(viewModel.getNotificationSettingsIntent())
            } else {
                activeRationale = RationaleDialogType.NOTIFICATION
            }
        },
        onRequestLocalNetworkPermission = {
            if (!uiState.hasLocalNetworkPermission) {
                activeRationale = RationaleDialogType.LOCAL_NETWORK
            }
        },
        onRefresh = { viewModel.refreshPermissions(true) },
        onAutoOpenFullscreenChange = viewModel::setAutoOpenFullscreen,
        onDefaultStartPageChange = viewModel::setDefaultStartPage,
        onAppLanguageChange = viewModel::setAppLanguage,
        onVirtualDeviceChange = viewModel::setVirtualDeviceEnabled,
        onWorkModeChange = viewModel::setWorkMode,
        onRequestWorkModeAuth = {
            when (uiState.workMode) {
                WorkMode.SHIZUKU -> showShizukuSetup = true
                WorkMode.WIRELESS_ADB -> showWirelessAdbSetup = true
                WorkMode.ROOT -> viewModel.requestWorkModePermission()
                WorkMode.ACCESSIBILITY -> activityResultLauncher.launch(viewModel.getAccessibilitySettingsIntent())
            }
        },
        onRequestOverlayPermission = { activityResultLauncher.launch(viewModel.getOverlayPermissionIntent()) },
        onFloatingControlEnabledChange = viewModel::setFloatingControlEnabled,
        onResetFloatingPosition = viewModel::resetFloatingPosition,
        onFloatingThemeChange = viewModel::setFloatingTheme,
        onFloatingOpacityChange = viewModel::setFloatingOpacityPercent,
        onFloatingIdleOpacityChange = viewModel::setFloatingIdleOpacityPercent,
        onFloatingEdgePeekChange = viewModel::setFloatingEdgePeekEnabled,
        onFloatingBreathingChange = viewModel::setFloatingBreathingIndicatorEnabled,
        onFloatingHudEnabledChange = viewModel::setFloatingHudEnabled,
        onResetFloatingSkin = viewModel::resetFloatingSkin,
        onVolumeDownShortcutActionChange = viewModel::setVolumeDownShortcutAction,
        onDeviceProtectionChange = viewModel::setDeviceProtectionEnabled,
        onLowBatteryPausePercentChange = viewModel::setLowBatteryPausePercent,
        onOverheatPauseTempCChange = viewModel::setOverheatPauseTempC,
        onAutoScreenshotEnabledChange = viewModel::setAutoScreenshotEnabled,
        onAutoScreenshotIntervalSecChange = viewModel::setAutoScreenshotIntervalSec,
        onAutoScreenshotThresholdChange = viewModel::setAutoScreenshotStaticThresholdPercent,
        onShowFloatingNow = viewModel::showFloatingControlNow,
        onHideFloatingNow = viewModel::hideFloatingControlNow,
        onEmulatorAdaptModeChange = viewModel::setEmulatorAdaptMode,
        onBootAutoStartEnabledChange = viewModel::setBootAutoStartEnabled,
        onBootRequireNetworkChange = viewModel::setBootRequireNetwork,
        onBootAutoStartScriptIdChange = viewModel::setBootAutoStartScriptId,
        onTestBootAutoStart = viewModel::testBootAutoStartNow,
        onCancelBootAutoStart = viewModel::cancelBootAutoStart,
        mirrorSection = { ComponentMirrorSettingsSection() },
        ocrSection = { OcrSettingsSection() },
        pikafishSection = { PikafishSettingsSection() },
        customComponentSection = { CustomComponentSection() },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class, ExperimentalLayoutApi::class)
@Composable
private fun SettingsCategoryContent(
    category: SettingsCategory,
    uiState: SettingsUiState,
    onNavigateBack: () -> Unit,
    onNavigateToHealthCheck: () -> Unit = {},
    onShizukuSetup: () -> Unit,
    onRequestNotificationPermission: () -> Unit,
    onRequestLocalNetworkPermission: () -> Unit = {},
    onRefresh: () -> Unit,
    onAutoOpenFullscreenChange: (Boolean) -> Unit,
    onDefaultStartPageChange: (TopLevelDestination) -> Unit = {},
    onAppLanguageChange: (String) -> Unit = {},
    onVirtualDeviceChange: (Boolean) -> Unit = {},
    onWorkModeChange: (WorkMode) -> Unit = {},
    onRequestWorkModeAuth: () -> Unit = {},
    onRequestOverlayPermission: () -> Unit = {},
    onFloatingControlEnabledChange: (Boolean) -> Unit = {},
    onResetFloatingPosition: () -> Unit = {},
    onFloatingThemeChange: (FloatingThemePreset) -> Unit = {},
    onFloatingOpacityChange: (Int) -> Unit = {},
    onFloatingIdleOpacityChange: (Int) -> Unit = {},
    onFloatingEdgePeekChange: (Boolean) -> Unit = {},
    onFloatingBreathingChange: (Boolean) -> Unit = {},
    onFloatingHudEnabledChange: (Boolean) -> Unit = {},
    onResetFloatingSkin: () -> Unit = {},
    onVolumeDownShortcutActionChange: (VolumeKeyShortcutAction) -> Unit = {},
    onDeviceProtectionChange: (Boolean) -> Unit = {},
    onLowBatteryPausePercentChange: (Int) -> Unit = {},
    onOverheatPauseTempCChange: (Int) -> Unit = {},
    onAutoScreenshotEnabledChange: (Boolean) -> Unit = {},
    onAutoScreenshotIntervalSecChange: (Int) -> Unit = {},
    onAutoScreenshotThresholdChange: (Int) -> Unit = {},
    onShowFloatingNow: () -> Unit = {},
    onHideFloatingNow: () -> Unit = {},
    onEmulatorAdaptModeChange: (Boolean) -> Unit = {},
    onBootAutoStartEnabledChange: (Boolean) -> Unit = {},
    onBootRequireNetworkChange: (Boolean) -> Unit = {},
    onBootAutoStartScriptIdChange: (String) -> Unit = {},
    onTestBootAutoStart: () -> Unit = {},
    onCancelBootAutoStart: () -> Unit = {},
    mirrorSection: @Composable () -> Unit = {},
    ocrSection: @Composable () -> Unit = {},
    pikafishSection: @Composable () -> Unit = {},
    customComponentSection: @Composable () -> Unit = {},
) {
    val pullRefreshState = rememberPullToRefreshState()

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(category.title) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.common_back),
                        )
                    }
                },
            )
        }
    ) { innerPadding ->
        val body: @Composable () -> Unit = {
            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = 16.dp),
            ) {
                when (category) {
                    SettingsCategory.EXECUTION_AND_PERMISSIONS -> {
                        item {
                            Section(name = stringResource(R.string.settings_work_mode_section)) {
                                WorkModeSettingItem(
                                    value = uiState.workMode,
                                    onChange = onWorkModeChange,
                                )
                            }
                        }

                        item {
                            Section(name = "一键权限获取与保活引导") {
                                val (shizukuLabel, _) = shizukuStatusAppearance(uiState.shizukuStatus)
                                val channelSummary = when (uiState.workMode) {
                                    WorkMode.SHIZUKU -> "Shizuku：$shizukuLabel"
                                    WorkMode.WIRELESS_ADB -> "内置无线 ADB：${if (uiState.shizukuStatus.isConnected) "已连接" else "待配对/连接"}"
                                    WorkMode.ROOT -> "Root：${if (uiState.shizukuStatus.isConnected) "已就绪" else "未授权"}"
                                    WorkMode.ACCESSIBILITY -> "无障碍：${if (uiState.shizukuStatus.isConnected) "已开启" else "未开启"}"
                                }
                                val overlaySummary = if (uiState.hasOverlayPermission) "悬浮窗已授权" else "悬浮窗未授权"
                                val notifSummary = if (uiState.hasNotificationPermission) "通知已授权" else "通知未授权"
                                val displaySummary = if (uiState.osAllowSecondaryDisplays) "副屏可用" else "副屏受限"
                                Text(
                                    text = "已将执行通道（Shizuku / 内置无线 ADB / Root / 无障碍）、悬浮窗、通知权限与电池保活统一整合到「一键权限获取与保活引导」，方便一站式完成全部授权。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Text(
                                    text = "$channelSummary · $overlaySummary · $notifSummary · $displaySummary",
                                    style = MaterialTheme.typography.bodyMedium,
                                    modifier = Modifier.padding(top = 8.dp, bottom = 10.dp),
                                )
                                if (uiState.isShizukuUidWarning) {
                                    Text(
                                        text = stringResource(R.string.permission_shizuku_uid_warning),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.padding(bottom = 8.dp),
                                    )
                                }
                                Button(
                                    onClick = onNavigateToHealthCheck,
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    Text("一键获取权限")
                                }
                            }
                        }

                        if (uiState.isDeveloperOptionsUnlocked) {
                            item {
                                Section(name = "开发者附加权限") {
                                    PermissionRow(
                                        painter = painterResource(R.drawable.ic_launcher_foreground),
                                        title = stringResource(R.string.permission_local_network_title),
                                        description = stringResource(R.string.permission_local_network_desc),
                                        statusText = if (uiState.hasLocalNetworkPermission) {
                                            stringResource(R.string.permission_granted)
                                        } else {
                                            stringResource(R.string.permission_not_granted)
                                        },
                                        statusColor = if (uiState.hasLocalNetworkPermission) SuccessColor else MaterialTheme.colorScheme.error,
                                        isGranted = uiState.hasLocalNetworkPermission,
                                        actionLabel = if (uiState.hasLocalNetworkPermission) {
                                            null
                                        } else {
                                            stringResource(R.string.permission_action_grant)
                                        },
                                        onAction = onRequestLocalNetworkPermission,
                                    )
                                }
                            }
                        }
                    }

                    SettingsCategory.OVERLAY_AND_AFK -> {
                        item {
                            Section(name = "悬浮窗控制") {
                                ToggleSettingItem(
                                    name = stringResource(R.string.settings_floating_control_title),
                                    description = stringResource(R.string.settings_floating_control_desc),
                                    checked = uiState.floatingControlEnabled,
                                    onCheckedChange = onFloatingControlEnabledChange,
                                )
                                FlowRow(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (!uiState.hasOverlayPermission) {
                                        Button(onClick = onRequestOverlayPermission) {
                                            Text(stringResource(R.string.settings_overlay_permission_needed))
                                        }
                                    } else {
                                        OutlinedButton(onClick = onShowFloatingNow) {
                                            Text(stringResource(R.string.settings_floating_show_now))
                                        }
                                        OutlinedButton(onClick = onHideFloatingNow) {
                                            Text(stringResource(R.string.settings_floating_hide_now))
                                        }
                                        OutlinedButton(onClick = onResetFloatingPosition) {
                                            Text("重置停靠位置")
                                        }
                                    }
                                }
                            }
                        }
                        item {
                            Section(name = "悬浮窗样式皮肤") {
                                Text(
                                    text = "主题样式（实时生效，无需重启悬浮窗）",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    FloatingThemePreset.entries.forEach { preset ->
                                        FilterChip(
                                            selected = uiState.floatingSkin.theme == preset,
                                            onClick = { onFloatingThemeChange(preset) },
                                            label = { Text(preset.displayName) },
                                        )
                                    }
                                }

                                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                                Text(
                                    text = "工作态不透明度：${uiState.floatingSkin.opacityPercent}%",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Slider(
                                    value = uiState.floatingSkin.opacityPercent
                                        .coerceIn(FloatingSkinConfig.MIN_OPACITY_PERCENT, FloatingSkinConfig.MAX_OPACITY_PERCENT)
                                        .toFloat(),
                                    onValueChange = { onFloatingOpacityChange(it.toInt()) },
                                    valueRange = FloatingSkinConfig.MIN_OPACITY_PERCENT.toFloat()..FloatingSkinConfig.MAX_OPACITY_PERCENT.toFloat(),
                                )

                                Text(
                                    text = "空闲态不透明度：${uiState.floatingSkin.idleOpacityPercent}%",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Slider(
                                    value = uiState.floatingSkin.idleOpacityPercent
                                        .coerceIn(FloatingSkinConfig.MIN_IDLE_OPACITY_PERCENT, FloatingSkinConfig.MAX_IDLE_OPACITY_PERCENT)
                                        .toFloat(),
                                    onValueChange = { onFloatingIdleOpacityChange(it.toInt()) },
                                    valueRange = FloatingSkinConfig.MIN_IDLE_OPACITY_PERCENT.toFloat()..FloatingSkinConfig.MAX_IDLE_OPACITY_PERCENT.toFloat(),
                                )

                                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                                ToggleSettingItem(
                                    name = "贴边半隐藏",
                                    description = "悬浮球静止 3 秒后自动向停靠边缘收进半身，减少画面遮挡",
                                    checked = uiState.floatingSkin.edgePeekEnabled,
                                    onCheckedChange = onFloatingEdgePeekChange,
                                )
                                ToggleSettingItem(
                                    name = "运行态呼吸状态灯",
                                    description = "脚本运行期间在状态点上启用柔和呼吸动效，一眼辨识运行状态",
                                    checked = uiState.floatingSkin.breathingIndicatorEnabled,
                                    onCheckedChange = onFloatingBreathingChange,
                                )
                                ToggleSettingItem(
                                    name = "性能与耗时 HUD 浮标",
                                    description = "在悬浮胶囊与展开卡片实时显示预览帧率、单次找图/OCR 耗时与脚本运行计时",
                                    checked = uiState.floatingSkin.hudEnabled,
                                    onCheckedChange = onFloatingHudEnabledChange,
                                )
                                OutlinedButton(
                                    onClick = onResetFloatingSkin,
                                    modifier = Modifier.padding(top = 8.dp),
                                ) {
                                    Text("恢复默认皮肤")
                                }
                            }
                        }

                        item {
                            Section(name = "音量下键快捷控制") {
                                Text(
                                    text = "脚本运行期间按音量下键可立即触发保护动作，兼容 Shizuku / Root / 无障碍全模式，防止误触失控无法点停悬浮球。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                FlowRow(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    VolumeKeyShortcutAction.entries.forEach { option ->
                                        FilterChip(
                                            selected = uiState.volumeDownShortcutAction == option,
                                            onClick = { onVolumeDownShortcutActionChange(option) },
                                            label = { Text(option.displayLabel) },
                                        )
                                    }
                                }
                            }
                        }

                        item {
                            Section(name = "低电量与过热自动保护") {
                                ToggleSettingItem(
                                    name = "低电量与过热自动保护",
                                    description = "电量 ≤ ${uiState.lowBatteryPausePercent}%（未充电）或电池温度 ≥ ${uiState.overheatPauseTempC}°C 时自动暂停脚本，恢复安全范围后自动继续",
                                    checked = uiState.deviceProtectionEnabled,
                                    onCheckedChange = onDeviceProtectionChange,
                                )
                                if (uiState.deviceProtectionEnabled) {
                                    HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                                    Column(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        Text(
                                            text = "低电量保护阈值（当前 ${uiState.lowBatteryPausePercent}%）",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        FlowRow(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            listOf(10, 15, 20, 30).forEach { pct ->
                                                FilterChip(
                                                    selected = uiState.lowBatteryPausePercent == pct,
                                                    onClick = { onLowBatteryPausePercentChange(pct) },
                                                    label = { Text("${pct}%") },
                                                )
                                            }
                                        }
                                        Text(
                                            text = "过热保护阈值（当前 ${uiState.overheatPauseTempC}°C）",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(top = 4.dp),
                                        )
                                        FlowRow(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            listOf(42, 45, 48, 50).forEach { temp ->
                                                FilterChip(
                                                    selected = uiState.overheatPauseTempC == temp,
                                                    onClick = { onOverheatPauseTempCChange(temp) },
                                                    label = { Text("${temp}°C") },
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }

                        item {
                            Section(name = "画面静止自动截图") {
                                ToggleSettingItem(
                                    name = "画面静止自动截图",
                                    description = "当画面变化幅度低于检测阈值并持续静止达到设定时间时，自动静默截图保存到 floating_screenshots（同一静止画面仅截一次）",
                                    checked = uiState.autoScreenshotEnabled,
                                    onCheckedChange = onAutoScreenshotEnabledChange,
                                )
                                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                                Text(
                                    text = "静止触发时间：${uiState.autoScreenshotIntervalSec} 秒",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Slider(
                                    value = uiState.autoScreenshotIntervalSec.coerceIn(2, 60).toFloat(),
                                    onValueChange = { onAutoScreenshotIntervalSecChange(it.toInt().coerceIn(2, 60)) },
                                    valueRange = 2f..60f,
                                    steps = 57,
                                )
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    listOf(3, 5, 10, 20, 30).forEach { sec ->
                                        FilterChip(
                                            selected = uiState.autoScreenshotIntervalSec == sec,
                                            onClick = { onAutoScreenshotIntervalSecChange(sec) },
                                            label = { Text("${sec}s") },
                                        )
                                    }
                                }

                                HorizontalDivider(modifier = Modifier.padding(vertical = 10.dp))
                                Text(
                                    text = "画面静止检测阈值：${uiState.autoScreenshotStaticThresholdPercent}%",
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                                Text(
                                    text = "相邻画面变化 <= 该百分比判定为静止（数值越小越严格，调大可忽略轻微动态或噪点）",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                Slider(
                                    value = uiState.autoScreenshotStaticThresholdPercent.coerceIn(1, 50).toFloat(),
                                    onValueChange = { onAutoScreenshotThresholdChange(it.toInt().coerceIn(1, 50)) },
                                    valueRange = 1f..50f,
                                    steps = 48,
                                )
                                FlowRow(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                    verticalArrangement = Arrangement.spacedBy(4.dp),
                                ) {
                                    listOf(1, 3, 5, 10, 15, 20, 30, 50).forEach { pct ->
                                        FilterChip(
                                            selected = uiState.autoScreenshotStaticThresholdPercent == pct,
                                            onClick = { onAutoScreenshotThresholdChange(pct) },
                                            label = { Text("${pct}%") },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    SettingsCategory.COMPONENTS_AND_ENGINES -> {
                        item { mirrorSection() }
                        item { Spacer(modifier = Modifier.height(6.dp)) }
                        item { ocrSection() }
                        item { Spacer(modifier = Modifier.height(10.dp)) }
                        item { pikafishSection() }
                        item { Spacer(modifier = Modifier.height(10.dp)) }
                        item { customComponentSection() }
                    }

                    SettingsCategory.GENERAL_AND_DISPLAY -> {
                        item {
                            Section(name = "开机自动启动") {
                                ToggleSettingItem(
                                    name = "开机自动启动软件并运行脚本",
                                    description = "设备开机后先自动启动软件，并按下方网络检测条件自动运行脚本",
                                    checked = uiState.bootAutoStartEnabled,
                                    onCheckedChange = onBootAutoStartEnabledChange,
                                )
                                ToggleSettingItem(
                                    name = "检测到网络连接后再运行脚本",
                                    description = "开启后：开机立即启动软件，未联网时保持等待，检测到网络连接后自动运行脚本",
                                    checked = uiState.bootRequireNetwork,
                                    onCheckedChange = onBootRequireNetworkChange,
                                    enabled = uiState.bootAutoStartEnabled,
                                )
                                BootScriptSettingItem(
                                    selectedScriptId = uiState.bootAutoStartScriptId,
                                    scriptOptions = uiState.bootScriptOptions,
                                    onChange = onBootAutoStartScriptIdChange,
                                )
                                val bootStatus = uiState.bootAutoStartStatus
                                val isBootBusy = bootStatus.phase == BootAutoStartPhase.LAUNCHING_APP ||
                                    bootStatus.phase == BootAutoStartPhase.WAITING_FOR_NETWORK ||
                                    bootStatus.phase == BootAutoStartPhase.STARTING_SCRIPT
                                if (bootStatus.phase != BootAutoStartPhase.IDLE) {
                                    Text(
                                        text = "当前状态：${bootStatus.phase.label}${if (bootStatus.detail.isNotBlank()) "（${bootStatus.detail}）" else ""}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.padding(top = 4.dp, bottom = 8.dp),
                                    )
                                }
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 4.dp, bottom = 6.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Button(
                                        onClick = onTestBootAutoStart,
                                        enabled = !isBootBusy,
                                    ) {
                                        Text("立即模拟测试")
                                    }
                                    OutlinedButton(
                                        onClick = onCancelBootAutoStart,
                                        enabled = isBootBusy,
                                    ) {
                                        Text("取消等待")
                                    }
                                }
                                Text(
                                    text = "提示：部分国产 ROM 需在系统设置中允许本应用“自启动”和“后台弹出界面/悬浮窗”权限，以确保开机能直接拉起主界面。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(top = 2.dp),
                                )
                            }
                        }

                        item {
                            Section(name = stringResource(R.string.settings_general)) {
                                ToggleSettingItem(
                                    name = stringResource(R.string.settings_auto_fullscreen),
                                    description = stringResource(R.string.settings_auto_fullscreen_note),
                                    checked = uiState.autoOpenFullscreen,
                                    onCheckedChange = onAutoOpenFullscreenChange,
                                )
                                DefaultStartPageSettingItem(
                                    value = uiState.defaultStartPage,
                                    onChange = onDefaultStartPageChange,
                                )
                                AppLanguageSettingItem(
                                    value = uiState.appLanguage,
                                    onChange = onAppLanguageChange,
                                )
                            }
                        }

                        item {
                            Section(name = stringResource(R.string.settings_emulator_section)) {
                                ToggleSettingItem(
                                    name = stringResource(R.string.settings_emulator_adapt_title),
                                    description = stringResource(R.string.settings_emulator_adapt_desc),
                                    checked = uiState.emulatorAdaptMode,
                                    onCheckedChange = onEmulatorAdaptModeChange,
                                )
                            }
                        }

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            item {
                                Section(name = stringResource(R.string.settings_experimental)) {
                                    ToggleSettingItem(
                                        name = stringResource(R.string.settings_virtual_device),
                                        description = stringResource(R.string.settings_virtual_device_note),
                                        checked = uiState.virtualDeviceEnabled,
                                        onCheckedChange = onVirtualDeviceChange,
                                        enabled = uiState.shizukuStatus.isAuthorized && !uiState.virtualDeviceBusy,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        if (category == SettingsCategory.EXECUTION_AND_PERMISSIONS) {
            PullToRefreshBox(
                state = pullRefreshState,
                isRefreshing = uiState.isRefreshing,
                onRefresh = onRefresh,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
                indicator = {
                    PullToRefreshDefaults.Indicator(
                        state = pullRefreshState,
                        isRefreshing = uiState.isRefreshing,
                        modifier = Modifier.align(Alignment.TopCenter),
                    )
                },
            ) {
                body()
            }
        } else {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding),
            ) {
                body()
            }
        }
    }
}

@Composable
private fun BootScriptSettingItem(
    selectedScriptId: String,
    scriptOptions: List<Pair<String, String>>,
    onChange: (String) -> Unit,
) {
    val options = remember(scriptOptions) {
        listOf("" to "自动选择首个脚本") + scriptOptions
    }
    val labels = options.toMap()
    val effectiveValue = if (selectedScriptId in labels) selectedScriptId else ""
    var showDialog by remember { mutableStateOf(false) }

    if (showDialog) {
        SingleChoiceDialog(
            title = "开机自动运行的脚本",
            values = options.map { it.first },
            selected = effectiveValue,
            transform = { labels[it] ?: "自动选择首个脚本" },
            onSelect = {
                onChange(it)
                showDialog = false
            },
            onDismiss = { showDialog = false },
        )
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { showDialog = true }
            .padding(vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(text = "开机自动运行的脚本", style = MaterialTheme.typography.bodyLarge)
            Text(
                text = labels[effectiveValue] ?: "自动选择首个脚本",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun DefaultStartPageSettingItem(
    value: TopLevelDestination,
    onChange: (TopLevelDestination) -> Unit,
) {
    val labels = TopLevelDestination.entries.associateWith { stringResource(it.labelRes) }
    var showDialog by remember { mutableStateOf(false) }
    val title = stringResource(R.string.settings_default_start_page)

    if (showDialog) {
        SingleChoiceDialog(
            title = title,
            values = TopLevelDestination.entries,
            selected = value,
            transform = { labels.getValue(it) },
            onSelect = onChange,
            onDismiss = { showDialog = false },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { showDialog = true }
            .padding(vertical = 12.dp),
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge)
        Text(
            text = labels.getValue(value),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** 空字串代表跟隨系統語言；提供 en / zh-CN / zh-TW 選項，對應 app 現有的 values / values-zh-rCN / values-zh-rTW。 */
@Composable
private fun AppLanguageSettingItem(
    value: String,
    onChange: (String) -> Unit,
) {
    val options = listOf(
        "" to stringResource(R.string.settings_language_system_default),
        "en" to stringResource(R.string.settings_language_english),
        "zh-CN" to stringResource(R.string.settings_language_chinese_cn),
        "zh-TW" to stringResource(R.string.settings_language_chinese_tw),
    )
    val labels = options.toMap()
    val normalizedValue = when {
        value in labels -> value
        value.startsWith("zh-Hans", ignoreCase = true) || value.startsWith("zh-CN", ignoreCase = true) -> "zh-CN"
        value.startsWith("zh-Hant", ignoreCase = true) || value.startsWith("zh-TW", ignoreCase = true) -> "zh-TW"
        value.startsWith("en", ignoreCase = true) -> "en"
        else -> ""
    }
    var showDialog by remember { mutableStateOf(false) }
    val title = stringResource(R.string.settings_language)

    if (showDialog) {
        SingleChoiceDialog(
            title = title,
            values = options.map { it.first },
            selected = normalizedValue,
            transform = { labels.getValue(it) },
            onSelect = onChange,
            onDismiss = { showDialog = false },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { showDialog = true }
            .padding(vertical = 12.dp),
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge)
        Text(
            text = labels[normalizedValue] ?: labels.getValue(""),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Preview(uiMode = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL)
@Composable
private fun SettingsScreenPreview() {
    MoonClickerTheme {
        Surface {
            val uiState by remember { mutableStateOf(SettingsUiState()) }
            SettingsOverviewContent(
                uiState = uiState,
                onRefresh = {},
                onNavigateToCategory = {},
                onNavigateToAbout = {},
                onNavigateToDeveloperOptions = {},
            )
        }
    }
}

@Preview(uiMode = Configuration.UI_MODE_NIGHT_YES or Configuration.UI_MODE_TYPE_NORMAL)
@Composable
private fun SettingsCategoryPreview() {
    MoonClickerTheme {
        Surface {
            var uiState by remember { mutableStateOf(SettingsUiState()) }
            val coroutineScope = rememberCoroutineScope()

            SettingsCategoryContent(
                category = SettingsCategory.EXECUTION_AND_PERMISSIONS,
                uiState = uiState,
                onNavigateBack = {},
                onShizukuSetup = {
                    when (uiState.shizukuStatus) {
                        ShizukuConnectionStatus.NOT_INSTALLED ->
                            uiState = uiState.copy(shizukuStatus = ShizukuConnectionStatus.NOT_RUNNING)
                        ShizukuConnectionStatus.NOT_RUNNING ->
                            uiState = uiState.copy(shizukuStatus = ShizukuConnectionStatus.NEED_PERMISSION)
                        ShizukuConnectionStatus.NEED_PERMISSION ->
                            uiState = uiState.copy(shizukuStatus = ShizukuConnectionStatus.DISCONNECTED)
                        ShizukuConnectionStatus.DISCONNECTED -> coroutineScope.launch {
                            uiState = uiState.copy(shizukuStatus = ShizukuConnectionStatus.CONNECTING)
                            delay(5000.milliseconds)
                            uiState = uiState.copy(shizukuStatus = ShizukuConnectionStatus.CONNECTED)
                        }
                        else -> {}
                    }
                },
                onRequestNotificationPermission = {
                    uiState = uiState.copy(hasNotificationPermission = true)
                },
                onRefresh = { uiState = SettingsUiState() },
                onAutoOpenFullscreenChange = { isChecked ->
                    uiState = uiState.copy(autoOpenFullscreen = isChecked)
                },
            )
        }
    }
}

@Composable
private fun WorkModeSettingItem(
    value: WorkMode,
    onChange: (WorkMode) -> Unit,
) {
    var dialogOpen by remember { mutableStateOf(false) }
    val options = listOf(
        WorkMode.SHIZUKU to stringResource(R.string.settings_work_mode_shizuku),
        WorkMode.WIRELESS_ADB to stringResource(R.string.settings_work_mode_wireless_adb),
        WorkMode.ROOT to stringResource(R.string.settings_work_mode_root),
        WorkMode.ACCESSIBILITY to stringResource(R.string.settings_work_mode_accessibility),
    )
    val currentLabel = options.firstOrNull { it.first == value }?.second ?: value.name

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { dialogOpen = true }
            .padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = stringResource(R.string.settings_work_mode_title),
                style = MaterialTheme.typography.bodyLarge,
            )
            Text(
                text = currentLabel,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    if (dialogOpen) {
        val labels = options.toMap()
        SingleChoiceDialog(
            title = stringResource(R.string.settings_work_mode_title),
            values = options.map { it.first },
            selected = value,
            transform = { labels.getValue(it) },
            onSelect = { selectedMode ->
                onChange(selectedMode)
                dialogOpen = false
            },
            onDismiss = { dialogOpen = false },
        )
    }
}
