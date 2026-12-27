package com.xaxaxax.moonclicker.ui.setting

import android.Manifest
import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.LocaleList
import android.net.Uri
import android.provider.Settings
import android.widget.Toast
import androidx.core.content.ContextCompat
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.TopLevelDestination
import com.xaxaxax.moonclicker.backend.RootMoonClickerService
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.core.AppLocale
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.overlay.FloatingControlService
import com.xaxaxax.moonclicker.overlay.FloatingPositionStore
import com.xaxaxax.moonclicker.overlay.FloatingSkinConfig
import com.xaxaxax.moonclicker.overlay.FloatingSkinStore
import com.xaxaxax.moonclicker.overlay.FloatingThemePreset
import com.xaxaxax.moonclicker.overlay.OverlayMirrorCoordinator
import com.xaxaxax.moonclicker.overlay.ScreenOffAfkManager
import com.xaxaxax.moonclicker.overlay.VolumeKeyShortcutAction
import com.xaxaxax.moonclicker.permission.PermissionManager
import com.xaxaxax.moonclicker.script.BootAutoStartCoordinator
import com.xaxaxax.moonclicker.script.BootAutoStartService
import com.xaxaxax.moonclicker.script.BootAutoStartStatus
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.script.ScriptStore
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.workbench.WorkbenchAuthStore
import com.xaxaxax.moonclicker.workbench.WorkbenchServer
import com.xaxaxax.moonclicker.workbench.WorkbenchService
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import kotlinx.coroutines.Dispatchers
import com.xaxaxax.moonclicker.ui.common.resetRefreshingAfterDelay
import com.xaxaxax.moonclicker.ui.common.runCatchingNonCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import kotlin.time.Duration.Companion.milliseconds

data class SettingsUiState(
    val shizukuStatus: ShizukuConnectionStatus = ShizukuConnectionStatus.NOT_RUNNING,
    val hasNotificationPermission: Boolean = false,
    val osAllowSecondaryDisplays: Boolean = false,
    val hasLocalNetworkPermission: Boolean = false,
    val isRefreshing: Boolean = false,
    val autoOpenFullscreen: Boolean = false,
    val defaultStartPage: TopLevelDestination = TopLevelDestination.SCRIPTS,
    /** 空字串代表跟隨系統語言。 */
    val appLanguage: String = "",
    val workbenchEnabled: Boolean = false,
    /** Server 目前監聽的 HTTP "ip:port"，供 QR code 配對與 MCP 顯示；未啟動或還沒 bind 完成時是 null。 */
    val workbenchAddress: String? = null,
    /** Server 目前監聽的 HTTPS "ip:port"（預設 8788）；未啟動或 TLS 代理未啟用時是 null。 */
    val workbenchHttpsAddress: String? = null,
    /** 目前生效的自簽名 TLS 憑證 SHA-256 指紋。 */
    val workbenchTlsFingerprint: String? = null,
    /** 腳本跑在 UserService 上，停掉服務會把它一起帶走。 */
    val isScriptRunning: Boolean = false,
    val isPairingActive: Boolean = false,
    val pairingPin: String? = null,
    val pairingUrl: String? = null,
    val webPanelUrl: String? = null,
    val pairingExpiryMs: Long = 0L,
    val bruteForceProtectionEnabled: Boolean = true,
    val authorizedTokensCount: Int = 0,
    /** Shizuku 遠端服務跑在非 uid=2000（adb shell）身分，多半代表使用者用 root 啟動了它。 */
    val isShizukuUidWarning: Boolean = false,
    val isDeveloperOptionsUnlocked: Boolean = true,
    val showExternalDisplays: Boolean = false,
    val virtualDeviceEnabled: Boolean = false,
    /** 正在建立或移除 association，開關暫時不能再按。 */
    val virtualDeviceBusy: Boolean = false,
    val workMode: WorkMode = WorkMode.SHIZUKU,
    val floatingControlEnabled: Boolean = true,
    val floatingSkin: FloatingSkinConfig = FloatingSkinConfig(),
    val volumeDownShortcutAction: VolumeKeyShortcutAction = VolumeKeyShortcutAction.STOP,
    val deviceProtectionEnabled: Boolean = true,
    val lowBatteryPausePercent: Int = 15,
    val overheatPauseTempC: Int = 45,
    val autoScreenshotEnabled: Boolean = false,
    val autoScreenshotIntervalSec: Int = 5,
    val autoScreenshotStaticThresholdPercent: Int = 3,
    val screenOffHardwareBacklight: Boolean = false,
    val hasOverlayPermission: Boolean = false,
    val isAfkActive: Boolean = false,
    val emulatorAdaptMode: Boolean = false,
    val currentScreenSummary: String = "",
    val bootAutoStartEnabled: Boolean = false,
    val bootRequireNetwork: Boolean = true,
    val bootAutoStartScriptId: String = "",
    val bootScriptOptions: List<Pair<String, String>> = emptyList(),
    val bootAutoStartStatus: BootAutoStartStatus = BootAutoStartStatus(),
) {
    /** 停止會銷毀所有虛擬顯示，執行中的腳本更是直接陪葬。 */
    val canStopUserService: Boolean
        get() = shizukuStatus == ShizukuConnectionStatus.CONNECTED && !isScriptRunning
}

private const val REFRESH_DELAY = 500

/** adb shell 的 uid，Shizuku 官方建議的執行身分；跑在別的 uid（多半是 0=root）值得提醒使用者。 */
private const val SHIZUKU_EXPECTED_UID = 2000

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @param:ApplicationContext
    private val context: Context,
    private val permissionManager: PermissionManager,
    private val shizukuManager: ShizukuManager,
    private val appSettings: AppSettings,
    private val scriptStore: ScriptStore,
    private val scriptSession: ScriptSession,
    private val bootAutoStartCoordinator: BootAutoStartCoordinator,
    private val workbenchServer: WorkbenchServer,
    private val screenOffAfkManager: ScreenOffAfkManager,
    private val floatingPositionStore: FloatingPositionStore,
    private val floatingSkinStore: FloatingSkinStore,
    private val overlayCoordinator: OverlayMirrorCoordinator,
    val authStore: WorkbenchAuthStore,
) : ViewModel() {
    private val isRefreshing = MutableStateFlow(false)
    private val virtualDeviceBusy = MutableStateFlow(false)
    private val hasOverlayPermission = MutableStateFlow(safeCanDrawOverlays())
    private val currentScreenSummary = MutableStateFlow(safeQueryScreenSummary())
    private var refreshJob: Job? = null

    /**
     * "" 代表跟隨系統語言。Android 13+ 直接讀寫系統的 LocaleManager；13 以下沒有這套機制，
     * 存進 [AppSettings]，靠 Activity 的 attachBaseContext 在下次啟動時套用（見
     * [com.xaxaxax.moonclicker.core.AppLocale]），選完當下不會立即生效。
     */
    private val _appLanguage = MutableStateFlow(currentAppLanguageTag())

    /** 一次性提示（例如透過 Shizuku 取得權限失敗），畫面消費後呼叫 [consumeMessage] 清空。 */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    /** 先併成一份，是為了讓外層 combine 停在小於等於 5 個具名參數上。 */
    private val userServiceState = combine(
        shizukuManager.statusFlow,
        scriptSession.isAnyRunning,
    ) { status, running -> status to running }

    private val permissionCombinedState = combine(
        permissionManager.hasNotificationPermission,
        permissionManager.osAllowSecondaryDisplays,
        permissionManager.hasLocalNetworkPermission,
    ) { notification, secondary, localNetwork ->
        PermissionsStateHolder(notification, secondary, localNetwork)
    }

    private val pairingCredentials = combine(
        authStore.pairingPin,
        authStore.oneTimePairingToken,
    ) { pin, oneTime -> pin to oneTime }

    private val authState = combine(
        authStore.isPairingActive,
        pairingCredentials,
        authStore.pairingExpiryMs,
        authStore.bruteForceProtectionEnabled,
        authStore.authorizedTokens,
    ) { active, (pin, oneTime), expiry, bruteForce, tokens ->
        PairingStateHolder(active, pin, oneTime, expiry, bruteForce, tokens.size)
    }

    private val workbenchCombinedState = combine(
        appSettings.workbenchEnabled,
        workbenchServer.address,
        workbenchServer.httpsAddress,
        workbenchServer.tlsFingerprint,
        authState,
    ) { enabled, address, httpsAddress, tlsFingerprint, auth ->
        WorkbenchCombinedHolder(enabled, address, httpsAddress, tlsFingerprint, auth)
    }

    private val bootAutoStartState = combine(
        appSettings.bootAutoStartEnabled,
        appSettings.bootRequireNetwork,
        appSettings.bootAutoStartScriptId,
        scriptStore.scripts,
        bootAutoStartCoordinator.status,
    ) { enabled, requireNetwork, scriptId, scripts, status ->
        BootAutoStartStateHolder(
            enabled = enabled,
            requireNetwork = requireNetwork,
            scriptId = scriptId,
            scriptOptions = scripts.map { it.id to it.name },
            status = status,
        )
    }

    private val generalCoreState = combine(
        appSettings.autoOpenFullscreen,
        appSettings.defaultStartPage,
        _appLanguage,
        appSettings.developerOptionsUnlocked,
        appSettings.showExternalDisplays,
    ) { autoOpenFullscreen, defaultStartPage, appLanguage, developerOptionsUnlocked, showExternalDisplays ->
        GeneralCoreStateHolder(autoOpenFullscreen, defaultStartPage, appLanguage, developerOptionsUnlocked, showExternalDisplays)
    }

    private val generalSettingsState = combine(
        generalCoreState,
        bootAutoStartState,
    ) { core, boot ->
        GeneralSettingsStateHolder(
            autoOpenFullscreen = core.autoOpenFullscreen,
            defaultStartPage = core.defaultStartPage,
            appLanguage = core.appLanguage,
            developerOptionsUnlocked = core.developerOptionsUnlocked,
            showExternalDisplays = core.showExternalDisplays,
            boot = boot,
        )
    }

    private val protectionAndSkinState = combine(
        appSettings.deviceProtectionEnabled,
        appSettings.lowBatteryPausePercent,
        appSettings.overheatPauseTempC,
        floatingSkinStore.config,
    ) { enabled, batteryPct, tempC, skin ->
        ProtectionAndSkinHolder(enabled, batteryPct, tempC, skin)
    }

    private val extraModeState = combine(
        appSettings.workMode,
        appSettings.floatingControlEnabled,
        appSettings.screenOffHardwareBacklight,
        hasOverlayPermission,
        combine(screenOffAfkManager.isActive, appSettings.volumeDownShortcutAction, protectionAndSkinState) { afk, vol, prot ->
            Triple(afk, vol, prot)
        },
    ) { mode, floating, backlight, overlayPerm, (afk, vol, prot) ->
        ExtraModeStateHolder(
            workMode = mode,
            floatingControlEnabled = floating,
            screenOffHardwareBacklight = backlight,
            hasOverlayPermission = overlayPerm,
            isAfkActive = afk,
            volumeDownShortcutAction = vol,
            deviceProtectionEnabled = prot.deviceProtectionEnabled,
            lowBatteryPausePercent = prot.lowBatteryPausePercent,
            overheatPauseTempC = prot.overheatPauseTempC,
            floatingSkin = prot.floatingSkin,
        )
    }

    private val emulatorState = combine(
        appSettings.emulatorAdaptMode,
        currentScreenSummary,
        appSettings.autoScreenshotEnabled,
        appSettings.autoScreenshotIntervalSec,
        appSettings.autoScreenshotStaticThresholdPercent,
    ) { adapt, screenSummary, autoShot, autoShotSec, staticThreshold ->
        AutoShotAndEmulatorHolder(adapt, screenSummary, autoShot, autoShotSec, staticThreshold)
    }

    private val localState = combine(
        isRefreshing,
        appSettings.virtualDeviceEnabled,
        virtualDeviceBusy,
        extraModeState,
        emulatorState,
    ) { refreshing, virtualDevice, busy, extra, emu ->
        LocalStateHolder(
            refreshing,
            virtualDevice,
            busy,
            extra,
            emu.emulatorAdaptMode,
            emu.currentScreenSummary,
            emu.autoScreenshotEnabled,
            emu.autoScreenshotIntervalSec,
            emu.autoScreenshotStaticThresholdPercent,
        )
    }

    val uiState: StateFlow<SettingsUiState> = combine(
        userServiceState,
        permissionCombinedState,
        localState,
        generalSettingsState,
        workbenchCombinedState,
    ) { (status, scriptRunning), permissions, local, general, wb ->
        val workbenchEnabled = wb.enabled
        val workbenchAddress = wb.address
        val auth = wb.auth
        SettingsUiState(
            shizukuStatus = status,
            hasNotificationPermission = permissions.hasNotification,
            osAllowSecondaryDisplays = permissions.allowSecondaryDisplays,
            hasLocalNetworkPermission = permissions.hasLocalNetwork,
            isRefreshing = local.refreshing,
            autoOpenFullscreen = general.autoOpenFullscreen,
            defaultStartPage = general.defaultStartPage,
            appLanguage = general.appLanguage,
            isDeveloperOptionsUnlocked = general.developerOptionsUnlocked,
            showExternalDisplays = general.showExternalDisplays,
            virtualDeviceEnabled = local.virtualDevice,
            virtualDeviceBusy = local.busy,
            workMode = local.extra.workMode,
            floatingControlEnabled = local.extra.floatingControlEnabled,
            floatingSkin = local.extra.floatingSkin,
            volumeDownShortcutAction = local.extra.volumeDownShortcutAction,
            deviceProtectionEnabled = local.extra.deviceProtectionEnabled,
            lowBatteryPausePercent = local.extra.lowBatteryPausePercent,
            overheatPauseTempC = local.extra.overheatPauseTempC,
            autoScreenshotEnabled = local.autoScreenshotEnabled,
            autoScreenshotIntervalSec = local.autoScreenshotIntervalSec,
            autoScreenshotStaticThresholdPercent = local.autoScreenshotStaticThresholdPercent,
            screenOffHardwareBacklight = local.extra.screenOffHardwareBacklight,
            hasOverlayPermission = local.extra.hasOverlayPermission,
            isAfkActive = local.extra.isAfkActive,
            emulatorAdaptMode = local.emulatorAdaptMode,
            currentScreenSummary = local.currentScreenSummary,
            bootAutoStartEnabled = general.boot.enabled,
            bootRequireNetwork = general.boot.requireNetwork,
            bootAutoStartScriptId = general.boot.scriptId,
            bootScriptOptions = general.boot.scriptOptions,
            bootAutoStartStatus = general.boot.status,
            isScriptRunning = scriptRunning,
            workbenchEnabled = workbenchEnabled,
            workbenchAddress = workbenchAddress,
            workbenchHttpsAddress = wb.httpsAddress,
            workbenchTlsFingerprint = wb.tlsFingerprint,
            isPairingActive = auth.active,
            pairingPin = auth.pin,
            pairingUrl = if (auth.active && workbenchAddress != null && auth.oneTimeToken != null) {
                "http://$workbenchAddress/web?ot=${auth.oneTimeToken}"
            } else {
                null
            },
            webPanelUrl = workbenchAddress?.let { "http://$it/web" },
            pairingExpiryMs = auth.expiry,
            bruteForceProtectionEnabled = auth.bruteForce,
            authorizedTokensCount = auth.tokensCount,
            isShizukuUidWarning = status == ShizukuConnectionStatus.CONNECTED &&
                shizukuManager.currentUid()?.let { it != SHIZUKU_EXPECTED_UID } == true,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = SettingsUiState()
    )

    init {
        refreshPermissions()
    }

    fun refreshPermissions(fromPullToRefresh: Boolean = false) {
        refreshJob?.cancel()
        refreshJob = viewModelScope.launch {
            try {
                if (fromPullToRefresh) {
                    Timber.d("fromPullToRefresh : $uiState")
                    isRefreshing.value = true
                    // 下拉重整只該重新檢查狀態，不該彈授權對話框；要授權請按按鈕。
                    shizukuManager.refreshAccess()
                }
                permissionManager.refreshPermissions()
                hasOverlayPermission.value = safeCanDrawOverlays()
                currentScreenSummary.value = safeQueryScreenSummary()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.e(t, "refreshPermissions failed")
            } finally {
                if (fromPullToRefresh) {
                    resetRefreshingAfterDelay(REFRESH_DELAY.toLong()) {
                        Timber.d("fromPullToRefresh Done")
                        isRefreshing.value = false
                    }
                }
            }
        }
    }

    private fun safeCanDrawOverlays(): Boolean =
        runCatching { Settings.canDrawOverlays(context) }
            .onFailure { Timber.w(it, "Settings.canDrawOverlays failed") }
            .getOrDefault(false)

    private fun safeQueryScreenSummary(): String =
        runCatching { RootMoonClickerService.queryCurrentScreenSummary(context) }
            .onFailure { Timber.w(it, "queryCurrentScreenSummary failed") }
            .getOrDefault("")

    fun setAutoOpenFullscreen(enabled: Boolean) = appSettings.setAutoOpenFullscreen(enabled)

    fun setDefaultStartPage(destination: TopLevelDestination) = appSettings.setDefaultStartPage(destination)

    /** tag 為空字串代表跟隨系統語言；Android 13 以下要重開 App 才會套用，畫面上已經有提示文字。 */
    fun setAppLanguage(tag: String) {
        val normalizedTag = tag.trim()
        if (normalizedTag.isNotEmpty() && AppLocale.resolveLocaleOrNull(normalizedTag) == null) {
            Timber.w("Ignored invalid language tag in SettingsViewModel: %s", normalizedTag.take(35))
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val applied = runCatching {
                val locales = if (normalizedTag.isEmpty()) LocaleList.getEmptyLocaleList() else LocaleList.forLanguageTags(normalizedTag)
                context.getSystemService(LocaleManager::class.java)?.applicationLocales = locales
            }.onFailure {
                Timber.w(it, "Failed to update applicationLocales for tag=%s", normalizedTag)
            }.isSuccess
            if (!applied) return
        } else {
            appSettings.setAppLanguage(normalizedTag)
            _message.value = context.getString(R.string.settings_language_restart_required)
        }
        _appLanguage.value = normalizedTag
    }

    private fun currentAppLanguageTag(): String {
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                context.getSystemService(LocaleManager::class.java)?.applicationLocales?.toLanguageTags().orEmpty()
            } else {
                appSettings.appLanguage.value
            }
        }.onFailure {
            Timber.w(it, "Failed to read current app language tag")
        }.getOrDefault("")
    }

    fun setWorkbenchEnabled(enabled: Boolean) {
        val intent = Intent(context, WorkbenchService::class.java)
        if(enabled && !permissionManager.hasLocalNetworkPermission.value) {
            Toast.makeText(
                context,
                R.string.settings_workbench_need_network_permission,
                Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (enabled) {
            val started = runCatching {
                ContextCompat.startForegroundService(context, intent)
            }.onFailure { err ->
                Timber.w(err, "Failed to start WorkbenchService foreground service")
                _message.value = "启动工作台服务失败：${err.message ?: err.javaClass.simpleName}"
            }.isSuccess
            if (!started) return
        } else {
            runCatching { context.stopService(intent) }
                .onFailure { Timber.w(it, "Failed to stop WorkbenchService") }
        }
        appSettings.setWorkbenchEnabled(enabled)
    }

    /**
     * 開關與 association 的存廢保持一致：開時先建 association、關時先移除，成功才改設定值。
     * 關閉會一併銷毀經 VirtualDevice 建立的虛擬顯示。
     */
    fun setVirtualDeviceEnabled(enabled: Boolean) {
        if (virtualDeviceBusy.value) return
        virtualDeviceBusy.value = true
        viewModelScope.launch {
            try {
                val done = runCatchingNonCancellation {
                    shizukuManager.withService { service ->
                        withContext(Dispatchers.IO) {
                            if (enabled) {
                                service.ensureVirtualDeviceAssociation()
                            } else {
                                service.removeVirtualDeviceAssociations()
                                true
                            }
                        }
                    }.getOrDefault(false)
                }.onFailure {
                    Timber.w(it, "setVirtualDeviceEnabled(%s) failed", enabled)
                }.getOrDefault(false)
                if (done) {
                    appSettings.setVirtualDeviceEnabled(enabled)
                } else {
                    _message.value = context.getString(
                        if (enabled) R.string.settings_virtual_device_enable_failed else R.string.settings_virtual_device_disable_failed
                    )
                }
            } finally {
                virtualDeviceBusy.value = false
            }
        }
    }

    /** 開發人員選項用：載入重新建置的服務。 */
    fun restartUserService() = shizukuManager.restartUserService()

    /** 通知權限說明畫面的「透過 Shizuku 取得權限」動作，失敗時提示改走系統設定。 */
    fun grantNotificationPermissionViaShizuku() {
        viewModelScope.launch {
            val granted = shizukuManager.grantRuntimePermission(Manifest.permission.POST_NOTIFICATIONS)
            if (granted) {
                permissionManager.refreshPermissions()
            } else {
                _message.value = context.getString(R.string.shizuku_grant_permission_failed)
            }
        }
    }

    fun consumeMessage() {
        _message.value = null
    }

    fun getNotificationSettingsIntent() = permissionManager.getNotificationSettingsIntent()
    fun getAppSettingsIntent() = permissionManager.getAppSettingsIntent()

    fun startPairingMode() = authStore.startPairingMode()
    fun stopPairingMode() = authStore.stopPairingMode()
    fun setBruteForceProtectionEnabled(enabled: Boolean) = authStore.setBruteForceProtectionEnabled(enabled)
    fun revokeAllTokens() = authStore.revokeAllTokens()

    fun disableDeveloperOptions() = appSettings.setDeveloperOptionsUnlocked(false)
    fun setShowExternalDisplays(enabled: Boolean) = appSettings.setShowExternalDisplays(enabled)

    fun setWorkMode(mode: WorkMode) {
        appSettings.setWorkMode(mode)
        shizukuManager.refreshAccess()
    }

    fun requestWorkModePermission() = shizukuManager.requestPermission()

    fun getAccessibilitySettingsIntent(): Intent = shizukuManager.getAccessibilitySettingsIntent()

    fun getOverlayPermissionIntent(): Intent =
        Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${context.packageName}"))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun setFloatingControlEnabled(enabled: Boolean) = appSettings.setFloatingControlEnabled(enabled)

    fun resetFloatingPosition() {
        floatingPositionStore.resetAll()
        if (overlayCoordinator.state.value.floatingServiceRunning) {
            FloatingControlService.resetPosition(context)
        }
        Toast.makeText(context, "已重置悬浮窗横竖屏停靠位置", Toast.LENGTH_SHORT).show()
    }

    fun setFloatingTheme(theme: FloatingThemePreset) = floatingSkinStore.setTheme(theme)

    fun setFloatingOpacityPercent(percent: Int) = floatingSkinStore.setOpacityPercent(percent)

    fun setFloatingIdleOpacityPercent(percent: Int) = floatingSkinStore.setIdleOpacityPercent(percent)

    fun setFloatingEdgePeekEnabled(enabled: Boolean) = floatingSkinStore.setEdgePeekEnabled(enabled)

    fun setFloatingBreathingIndicatorEnabled(enabled: Boolean) =
        floatingSkinStore.setBreathingIndicatorEnabled(enabled)

    fun setFloatingHudEnabled(enabled: Boolean) = floatingSkinStore.setHudEnabled(enabled)

    fun resetFloatingSkin() {
        floatingSkinStore.resetToDefault()
        Toast.makeText(context, "已恢复默认悬浮窗皮肤", Toast.LENGTH_SHORT).show()
    }

    fun setVolumeDownShortcutAction(action: VolumeKeyShortcutAction) {
        appSettings.setVolumeDownShortcutAction(action)
    }

    fun setDeviceProtectionEnabled(enabled: Boolean) {
        appSettings.setDeviceProtectionEnabled(enabled)
    }

    fun setLowBatteryPausePercent(percent: Int) {
        appSettings.setLowBatteryPausePercent(percent)
    }

    fun setOverheatPauseTempC(tempC: Int) {
        appSettings.setOverheatPauseTempC(tempC)
    }

    fun setAutoScreenshotEnabled(enabled: Boolean) = appSettings.setAutoScreenshotEnabled(enabled)

    fun setAutoScreenshotIntervalSec(seconds: Int) = appSettings.setAutoScreenshotIntervalSec(seconds)

    fun setAutoScreenshotStaticThresholdPercent(percent: Int) = appSettings.setAutoScreenshotStaticThresholdPercent(percent)

    fun showFloatingControlNow() {
        if (!safeCanDrawOverlays()) {
            _message.value = context.getString(R.string.settings_overlay_permission_needed)
            return
        }
        runCatching { FloatingControlService.show(context) }
            .onFailure { Timber.w(it, "Failed to show FloatingControlService") }
    }

    fun hideFloatingControlNow() {
        runCatching { FloatingControlService.hide(context) }
            .onFailure { Timber.w(it, "Failed to hide FloatingControlService") }
    }

    fun toggleScreenOffAfk() {
        if (!safeCanDrawOverlays()) {
            _message.value = context.getString(R.string.settings_overlay_permission_needed)
            return
        }
        runCatching { screenOffAfkManager.toggle() }
            .onFailure { Timber.w(it, "Failed to toggle screen-off AFK mode") }
    }

    fun setScreenOffHardwareBacklight(enabled: Boolean) = appSettings.setScreenOffHardwareBacklight(enabled)

    fun setEmulatorAdaptMode(enabled: Boolean) = appSettings.setEmulatorAdaptMode(enabled)

    fun setBootAutoStartEnabled(enabled: Boolean) = appSettings.setBootAutoStartEnabled(enabled)

    fun setBootRequireNetwork(enabled: Boolean) = appSettings.setBootRequireNetwork(enabled)

    fun setBootAutoStartScriptId(scriptId: String) = appSettings.setBootAutoStartScriptId(scriptId)

    fun testBootAutoStartNow() {
        BootAutoStartService.startManualTest(context)
    }

    fun cancelBootAutoStart() {
        bootAutoStartCoordinator.cancel("settings_cancel")
        BootAutoStartService.cancel(context)
    }

    fun applyEmulatorResolution(width: Int, height: Int, densityDpi: Int) {
        if (!isValidEmulatorResolution(width, height, densityDpi)) {
            Timber.w("Ignored invalid emulator resolution: %dx%d@%ddpi", width, height, densityDpi)
            _message.value = context.getString(R.string.settings_emulator_res_failed, "invalid resolution")
            return
        }
        viewModelScope.launch {
            val (ok, detail) = runCatchingNonCancellation {
                withContext(Dispatchers.IO) {
                    RootMoonClickerService.applyWmResolution(width, height, densityDpi)
                }
            }.onFailure {
                Timber.w(it, "applyEmulatorResolution(%dx%d@%d) failed", width, height, densityDpi)
            }.getOrElse { false to (it.message ?: it.javaClass.simpleName) }
            delay(300.milliseconds)
            currentScreenSummary.value = safeQueryScreenSummary()
            _message.value = if (ok) {
                context.getString(R.string.settings_emulator_res_applied, width, height, densityDpi)
            } else {
                context.getString(R.string.settings_emulator_res_failed, detail.ifBlank { "need root" })
            }
        }
    }

    fun resetEmulatorResolution() {
        viewModelScope.launch {
            val (ok, detail) = runCatchingNonCancellation {
                withContext(Dispatchers.IO) {
                    RootMoonClickerService.resetWmResolution()
                }
            }.onFailure {
                Timber.w(it, "resetEmulatorResolution failed")
            }.getOrElse { false to (it.message ?: it.javaClass.simpleName) }
            delay(300.milliseconds)
            currentScreenSummary.value = safeQueryScreenSummary()
            _message.value = if (ok) {
                context.getString(R.string.settings_emulator_res_reset_ok)
            } else {
                context.getString(R.string.settings_emulator_res_failed, detail.ifBlank { "need root" })
            }
        }
    }
}

internal fun isValidEmulatorResolution(width: Int, height: Int, densityDpi: Int): Boolean =
    width in 240..8192 && height in 240..8192 && densityDpi in 72..1200

private data class ProtectionAndSkinHolder(
    val deviceProtectionEnabled: Boolean,
    val lowBatteryPausePercent: Int,
    val overheatPauseTempC: Int,
    val floatingSkin: FloatingSkinConfig,
)

private data class ExtraModeStateHolder(
    val workMode: WorkMode,
    val floatingControlEnabled: Boolean,
    val screenOffHardwareBacklight: Boolean,
    val hasOverlayPermission: Boolean,
    val isAfkActive: Boolean,
    val volumeDownShortcutAction: VolumeKeyShortcutAction,
    val deviceProtectionEnabled: Boolean,
    val lowBatteryPausePercent: Int,
    val overheatPauseTempC: Int,
    val floatingSkin: FloatingSkinConfig,
)

private data class AutoShotAndEmulatorHolder(
    val emulatorAdaptMode: Boolean,
    val currentScreenSummary: String,
    val autoScreenshotEnabled: Boolean,
    val autoScreenshotIntervalSec: Int,
    val autoScreenshotStaticThresholdPercent: Int,
)

private data class LocalStateHolder(
    val refreshing: Boolean,
    val virtualDevice: Boolean,
    val busy: Boolean,
    val extra: ExtraModeStateHolder,
    val emulatorAdaptMode: Boolean,
    val currentScreenSummary: String,
    val autoScreenshotEnabled: Boolean,
    val autoScreenshotIntervalSec: Int,
    val autoScreenshotStaticThresholdPercent: Int,
)

private data class PermissionsStateHolder(
    val hasNotification: Boolean,
    val allowSecondaryDisplays: Boolean,
    val hasLocalNetwork: Boolean,
)

private data class BootAutoStartStateHolder(
    val enabled: Boolean,
    val requireNetwork: Boolean,
    val scriptId: String,
    val scriptOptions: List<Pair<String, String>>,
    val status: BootAutoStartStatus,
)

private data class GeneralCoreStateHolder(
    val autoOpenFullscreen: Boolean,
    val defaultStartPage: TopLevelDestination,
    val appLanguage: String,
    val developerOptionsUnlocked: Boolean,
    val showExternalDisplays: Boolean,
)

private data class GeneralSettingsStateHolder(
    val autoOpenFullscreen: Boolean,
    val defaultStartPage: TopLevelDestination,
    val appLanguage: String,
    val developerOptionsUnlocked: Boolean,
    val showExternalDisplays: Boolean,
    val boot: BootAutoStartStateHolder,
)

private data class PairingStateHolder(
    val active: Boolean,
    val pin: String?,
    val oneTimeToken: String?,
    val expiry: Long,
    val bruteForce: Boolean,
    val tokensCount: Int,
)

private data class WorkbenchCombinedHolder(
    val enabled: Boolean,
    val address: String?,
    val httpsAddress: String?,
    val tlsFingerprint: String?,
    val auth: PairingStateHolder,
)
