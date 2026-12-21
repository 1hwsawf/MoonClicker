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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MediumTopAppBar
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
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
    // targetSdk 37（Android 17）起，接受區網的 inbound TCP 連線需要這個 runtime permission，
    // 不然 VS Code 端連得上 TCP 卻永遠讀不到回應。拒絕不影響 Workbench 開關本身——本機診斷用途
    // 還是能動，只是外部連不進來，不因為這個權限擋住整個功能。
    val localNetworkPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        viewModel.refreshPermissions()
    }

    val updateViewModel: UpdateSettingsViewModel = hiltViewModel()
    UpdateSettingsHost(updateViewModel)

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

    SettingsScreenContent(
        uiState = uiState,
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
        onAutoScreenshotEnabledChange = viewModel::setAutoScreenshotEnabled,
        onAutoScreenshotIntervalSecChange = viewModel::setAutoScreenshotIntervalSec,
        onShowFloatingNow = viewModel::showFloatingControlNow,
        onHideFloatingNow = viewModel::hideFloatingControlNow,
        onToggleAfk = viewModel::toggleScreenOffAfk,
        onScreenOffHardwareBacklightChange = viewModel::setScreenOffHardwareBacklight,
        onEmulatorAdaptModeChange = viewModel::setEmulatorAdaptMode,
        onApplyEmulatorResolution = viewModel::applyEmulatorResolution,
        onResetEmulatorResolution = viewModel::resetEmulatorResolution,
        onNavigateToAbout = onNavigateToAbout,
        onNavigateToDeveloperOptions = onNavigateToDeveloperOptions,
        ocrSection = { OcrSettingsSection() },
        pikafishSection = { PikafishSettingsSection() },
        updateRow = {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable {
                        Toast.makeText(context, "当前为二次开发版本，暂未发布正式版", Toast.LENGTH_SHORT).show()
                    }
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(text = "版本更新", style = MaterialTheme.typography.bodyLarge)
                    Text(
                        text = "暂未发布正式版",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        },
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SettingsScreenContent(
    uiState: SettingsUiState,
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
    onAutoScreenshotEnabledChange: (Boolean) -> Unit = {},
    onAutoScreenshotIntervalSecChange: (Int) -> Unit = {},
    onShowFloatingNow: () -> Unit = {},
    onHideFloatingNow: () -> Unit = {},
    onToggleAfk: () -> Unit = {},
    onScreenOffHardwareBacklightChange: (Boolean) -> Unit = {},
    onEmulatorAdaptModeChange: (Boolean) -> Unit = {},
    onApplyEmulatorResolution: (Int, Int, Int) -> Unit = { _, _, _ -> },
    onResetEmulatorResolution: () -> Unit = {},
    onNavigateToAbout: () -> Unit = {},
    onNavigateToDeveloperOptions: () -> Unit = {},
    /** 自帶 ViewModel 的區塊以 slot 傳入，預覽不需要 Hilt。 */
    ocrSection: @Composable () -> Unit = {},
    pikafishSection: @Composable () -> Unit = {},
    updateRow: @Composable () -> Unit = {},
) {
    val scrollBehavior = TopAppBarDefaults.exitUntilCollapsedScrollBehavior()
    val pullRefreshState = rememberPullToRefreshState()

    Scaffold(
        modifier = Modifier,
        topBar = {
            MediumTopAppBar(
                title = { Text(stringResource(R.string.nav_settings)) },
                scrollBehavior = scrollBehavior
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
                    Section(name = stringResource(R.string.settings_emulator_section)) {
                        ToggleSettingItem(
                            name = stringResource(R.string.settings_emulator_adapt_title),
                            description = stringResource(R.string.settings_emulator_adapt_desc),
                            checked = uiState.emulatorAdaptMode,
                            onCheckedChange = onEmulatorAdaptModeChange,
                        )

                    }
                }

                item {
                    Section(name = stringResource(R.string.settings_overlay_afk_section)) {
                        ToggleSettingItem(
                            name = stringResource(R.string.settings_floating_control_title),
                            description = stringResource(R.string.settings_floating_control_desc),
                            checked = uiState.floatingControlEnabled,
                            onCheckedChange = onFloatingControlEnabledChange,
                        )
                        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                        ToggleSettingItem(
                            name = "自动定时截图",
                            description = "开启后按间隔自动截屏保存到 floating_screenshots（后台静默保存，不占用悬浮按钮）",
                            checked = uiState.autoScreenshotEnabled,
                            onCheckedChange = onAutoScreenshotEnabledChange,
                        )
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = "间隔:",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            listOf(3, 5, 10, 30, 60).forEach { sec ->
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
                        HorizontalDivider(modifier = Modifier.padding(vertical = 12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                                Text(
                                    text = stringResource(R.string.settings_afk_title),
                                    style = MaterialTheme.typography.bodyLarge,
                                )
                                Text(
                                    text = stringResource(R.string.settings_afk_desc),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Button(onClick = if (uiState.hasOverlayPermission) onToggleAfk else onRequestOverlayPermission) {
                                Text(stringResource(R.string.settings_afk_title))
                            }
                        }
                        if (uiState.workMode == WorkMode.ROOT) {
                            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                            ToggleSettingItem(
                                name = stringResource(R.string.settings_afk_root_backlight_title),
                                description = stringResource(R.string.settings_afk_root_backlight_desc),
                                checked = uiState.screenOffHardwareBacklight,
                                onCheckedChange = onScreenOffHardwareBacklightChange,
                            )
                        }
                    }
                }

                item {
                    // 這是整個 App 能不能動的前提，排最前面。UserService 由 App 自動啟停，這裡只管授權。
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

                        // 只有開發人員選項解鎖時才顯示：這個權限只跟 Workbench（開發人員選項
                        // 裡的功能）對外連線有沒有用有關，一般使用者用不到 Workbench 也就不用看到它。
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

                item { ocrSection() }

                item { pikafishSection() }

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

                item { updateRow() }

                item {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable(onClick = onNavigateToAbout)
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(stringResource(R.string.settings_about), style = MaterialTheme.typography.bodyLarge)
                        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                    }
                }

                if (uiState.isDeveloperOptionsUnlocked) {
                    item {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(onClick = onNavigateToDeveloperOptions)
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(stringResource(R.string.about_developer_options), style = MaterialTheme.typography.bodyLarge)
                            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, contentDescription = null)
                        }
                    }
                }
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
            var uiState by remember { mutableStateOf(SettingsUiState()) }
            val coroutineScope = rememberCoroutineScope()

            SettingsScreenContent(
                uiState = uiState,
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
                }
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
