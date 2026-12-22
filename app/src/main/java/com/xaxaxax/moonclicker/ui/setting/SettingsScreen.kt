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
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import com.xaxaxax.moonclicker.overlay.VolumeKeyShortcutAction
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import com.xaxaxax.moonclicker.ui.component.PermissionRationaleDialog
import com.xaxaxax.moonclicker.ui.component.PermissionRow
import com.xaxaxax.moonclicker.ui.component.Section
import com.xaxaxax.moonclicker.ui.component.ShizukuSetupDialog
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
    UpdateSettingsHost(updateViewModel)

    SettingsOverviewContent(
        uiState = uiState,
        onRefresh = { viewModel.refreshPermissions(true) },
        onNavigateToCategory = onNavigateToCategory,
        onNavigateToHealthCheck = onNavigateToHealthCheck,
        onCheckUpdate = {
            Toast.makeText(context, "当前为二次开发版本，暂未发布正式版", Toast.LENGTH_SHORT).show()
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
    onCheckUpdate: () -> Unit,
    onNavigateToAbout: () -> Unit,
    onNavigateToDeveloperOptions: () -> Unit,
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val pullRefreshState = rememberPullToRefreshState()

    val workModeLabel = when (uiState.workMode) {
        WorkMode.SHIZUKU -> stringResource(R.string.settings_work_mode_shizuku)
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
                            title = "一键权限体检与保活引导",
                            subtitle = "检测执行通道、悬浮窗、通知、电池白名单与机型保活策略",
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
                            subtitle = "文字识别 (OCR)、皮卡鱼 NNUE 权重",
                            onClick = { onNavigateToCategory(SettingsCategory.COMPONENTS_AND_ENGINES) },
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                        SettingsMenuRow(
                            icon = Icons.Default.Tune,
                            title = SettingsCategory.GENERAL_AND_DISPLAY.title,
                            subtitle = "语言、默认启动页、自动全屏、模拟器适配",
                            onClick = { onNavigateToCategory(SettingsCategory.GENERAL_AND_DISPLAY) },
                        )
                    }
                }

                item {
                    Section(name = "系统与关于") {
                        SettingsMenuRow(
                            icon = Icons.Default.SystemUpdate,
                            title = "版本更新",
                            subtitle = "暂未发布正式版",
                            showArrow = false,
                            onClick = onCheckUpdate,
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
                        SettingsMenuRow(
                            icon = Icons.Default.Info,
                            title = stringResource(R.string.settings_about),
                            subtitle = "版本信息、交流 Q 群与开源协议",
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

    if (showShizukuSetup) {
        ShizukuSetupDialog(onDismiss = { showShizukuSetup = false })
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

    SettingsCategoryContent(
        category = category,
        uiState = uiState,
        onNavigateBack = onNavigateBack,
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
                WorkMode.ROOT -> viewModel.requestWorkModePermission()
                WorkMode.ACCESSIBILITY -> activityResultLauncher.launch(viewModel.getAccessibilitySettingsIntent())
            }
        },
        onRequestOverlayPermission = { activityResultLauncher.launch(viewModel.getOverlayPermissionIntent()) },
        onFloatingControlEnabledChange = viewModel::setFloatingControlEnabled,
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
        ocrSection = { OcrSettingsSection() },
        pikafishSection = { PikafishSettingsSection() },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SettingsCategoryContent(
    category: SettingsCategory,
    uiState: SettingsUiState,
    onNavigateBack: () -> Unit,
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
    ocrSection: @Composable () -> Unit = {},
    pikafishSection: @Composable () -> Unit = {},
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
                                if (uiState.workMode != WorkMode.SHIZUKU) {
                                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                                    val connected = uiState.shizukuStatus.isConnected
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = if (connected) stringResource(R.string.permission_granted) else stringResource(R.string.permission_not_granted),
                                            color = if (connected) SuccessColor else MaterialTheme.colorScheme.error,
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        OutlinedButton(onClick = onRequestWorkModeAuth) {
                                            Text(
                                                stringResource(
                                                    if (uiState.workMode == WorkMode.ROOT) R.string.settings_work_mode_action_root
                                                    else R.string.settings_work_mode_action_a11y
                                                )
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        item {
                            Section(name = stringResource(R.string.settings_shizuku)) {
                                val (shizukuLabel, shizukuTint) = shizukuStatusAppearance(uiState.shizukuStatus)
                                PermissionRow(
                                    painter = painterResource(R.drawable.ic_shizuku_icon),
                                    title = stringResource(R.string.permission_shizuku_title),
                                    description = stringResource(R.string.permission_shizuku_desc),
                                    statusText = shizukuLabel,
                                    statusColor = shizukuTint,
                                    isGranted = uiState.shizukuStatus.isAuthorized,
                                    actionLabel = stringResource(R.string.shizuku_setup_title)
                                        .takeUnless { uiState.shizukuStatus.isAuthorized },
                                    onAction = onShizukuSetup,
                                    warningText = if (uiState.isShizukuUidWarning) {
                                        stringResource(R.string.permission_shizuku_uid_warning)
                                    } else {
                                        null
                                    },
                                )
                            }
                        }

                        item {
                            Section(name = stringResource(R.string.settings_permissions_title)) {
                                PermissionRow(
                                    painter = painterResource(R.drawable.ic_launcher_foreground),
                                    title = stringResource(R.string.permission_notification_title),
                                    description = stringResource(R.string.permission_notification_desc),
                                    statusText = if (uiState.hasNotificationPermission) {
                                        stringResource(R.string.permission_granted)
                                    } else {
                                        stringResource(R.string.permission_not_granted)
                                    },
                                    statusColor = if (uiState.hasNotificationPermission) SuccessColor else MaterialTheme.colorScheme.error,
                                    isGranted = uiState.hasNotificationPermission,
                                    actionLabel = if (uiState.hasNotificationPermission) {
                                        stringResource(R.string.permission_action_settings)
                                    } else {
                                        stringResource(R.string.permission_action_grant)
                                    },
                                    onAction = onRequestNotificationPermission,
                                )

                                HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

                                PermissionRow(
                                    painter = painterResource(R.drawable.ic_picture_in_picture_off),
                                    title = stringResource(R.string.permission_secondary_displays_title),
                                    description = stringResource(R.string.permission_secondary_displays_desc),
                                    statusText = if (uiState.osAllowSecondaryDisplays) {
                                        stringResource(R.string.permission_secondary_displays_enabled)
                                    } else {
                                        stringResource(R.string.permission_secondary_displays_disabled)
                                    },
                                    statusColor = if (uiState.osAllowSecondaryDisplays) SuccessColor else MaterialTheme.colorScheme.error,
                                    isGranted = uiState.osAllowSecondaryDisplays,
                                    actionLabel = null,
                                    onAction = null,
                                )

                                if (uiState.isDeveloperOptionsUnlocked) {
                                    HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))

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
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 8.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                                    }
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
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(top = 10.dp),
                                    horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                            ToggleSettingItem(
                                name = "低电量与过热自动保护",
                                description = "电量 ≤ ${uiState.lowBatteryPausePercent}%（未充电）或电池温度 ≥ ${uiState.overheatPauseTempC}°C 时自动暂停脚本，恢复安全范围后自动继续",
                                checked = uiState.deviceProtectionEnabled,
                                onCheckedChange = onDeviceProtectionChange,
                            )
                            if (uiState.deviceProtectionEnabled) {
                                Column(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 6.dp),
                                ) {
                                    Text(
                                        text = "低电量保护阈值",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 6.dp, bottom = 10.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                                        text = "过热保护阈值",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(top = 6.dp),
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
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
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(3, 5, 10, 20, 30).forEach { sec ->
                                        val selected = uiState.autoScreenshotIntervalSec == sec
                                        if (selected) {
                                            Button(onClick = { onAutoScreenshotIntervalSecChange(sec) }) {
                                                Text("${sec}s")
                                            }
                                        } else {
                                            OutlinedButton(onClick = { onAutoScreenshotIntervalSecChange(sec) }) {
                                                Text("${sec}s")
                                            }
                                        }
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
                                    value = uiState.autoScreenshotStaticThresholdPercent.coerceIn(1, 20).toFloat(),
                                    onValueChange = { onAutoScreenshotThresholdChange(it.toInt().coerceIn(1, 20)) },
                                    valueRange = 1f..20f,
                                    steps = 18,
                                )
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    listOf(1, 3, 5, 10, 15).forEach { pct ->
                                        val selected = uiState.autoScreenshotStaticThresholdPercent == pct
                                        if (selected) {
                                            Button(onClick = { onAutoScreenshotThresholdChange(pct) }) {
                                                Text("${pct}%")
                                            }
                                        } else {
                                            OutlinedButton(onClick = { onAutoScreenshotThresholdChange(pct) }) {
                                                Text("${pct}%")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    SettingsCategory.COMPONENTS_AND_ENGINES -> {
                        item { ocrSection() }
                        item { HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) }
                        item { pikafishSection() }
                    }

                    SettingsCategory.GENERAL_AND_DISPLAY -> {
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
                onCheckUpdate = {},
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
