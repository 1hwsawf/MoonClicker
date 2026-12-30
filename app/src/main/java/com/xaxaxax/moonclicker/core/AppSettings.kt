package com.xaxaxax.moonclicker.core

import android.content.Context
import androidx.core.content.edit
import com.xaxaxax.moonclicker.TopLevelDestination
import com.xaxaxax.moonclicker.ocr.OcrExecutionProvider
import com.xaxaxax.moonclicker.ocr.OcrPreset
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.notification.GuardConfig
import com.xaxaxax.moonclicker.overlay.VolumeKeyShortcutAction
import com.xaxaxax.moonclicker.portal.PortalRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import timber.log.Timber
import javax.inject.Inject
import javax.inject.Singleton

/** 使用者偏好。都得是可觀察的，設定頁與執行路徑要看到同一個值。 */
@Singleton
class AppSettings @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _autoOpenFullscreen =
        MutableStateFlow(prefs.getBoolean(KEY_AUTO_FULLSCREEN, false))

    /**
     * 腳本跑在虛擬顯示上時，要不要自動打開鏡像畫面。
     *
     * 做成選項而不是寫死的行為：headless 執行才是常態，但調腳本的時候會想看到畫面。
     */
    val autoOpenFullscreen: StateFlow<Boolean> = _autoOpenFullscreen.asStateFlow()

    fun setAutoOpenFullscreen(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_AUTO_FULLSCREEN, enabled) }
        _autoOpenFullscreen.value = enabled
    }

    private val _defaultStartPage = MutableStateFlow(
        prefs.getString(KEY_DEFAULT_START_PAGE, null)
            ?.let { name -> runCatching { TopLevelDestination.valueOf(name) }.getOrNull() }
            ?: TopLevelDestination.SCRIPTS
    )

    /** App 啟動時第一個顯示的頂層頁面，目前固定為 Scripts；這裡讓使用者可以自己選。 */
    val defaultStartPage: StateFlow<TopLevelDestination> = _defaultStartPage.asStateFlow()

    fun setDefaultStartPage(destination: TopLevelDestination) {
        prefs.edit { putString(KEY_DEFAULT_START_PAGE, destination.name) }
        _defaultStartPage.value = destination
    }

    private val _workbenchEnabled =
        MutableStateFlow(prefs.getBoolean(KEY_WORKBENCH_ENABLED, false))

    /** Script Workbench 內嵌 server 的開關，與腳本執行狀態、畫面前後景無關。 */
    val workbenchEnabled: StateFlow<Boolean> = _workbenchEnabled.asStateFlow()

    fun setWorkbenchEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_WORKBENCH_ENABLED, enabled) }
        _workbenchEnabled.value = enabled
    }

    private val _appLanguage = MutableStateFlow(
        sanitizeSingleLineSetting(prefs.getString(KEY_APP_LANGUAGE, "") ?: ""),
    )

    /**
     * Android 13 以下的語言偏好；空字串代表跟隨系統。Android 13+ 直接問系統的 LocaleManager，
     * 不經過這裡（見 [com.xaxaxax.moonclicker.ui.setting.SettingsViewModel]）。
     */
    val appLanguage: StateFlow<String> = _appLanguage.asStateFlow()

    fun setAppLanguage(tag: String) {
        val clean = sanitizeSingleLineSetting(tag)
        prefs.edit { putString(KEY_APP_LANGUAGE, clean) }
        _appLanguage.value = clean
    }

    private val _developerOptionsUnlocked =
        MutableStateFlow(prefs.getBoolean(KEY_DEVELOPER_OPTIONS_UNLOCKED, true))

    /** 預設開啟開發人員選項；關閉後可在「關於」頁面連點版本號重新解鎖。 */
    val developerOptionsUnlocked: StateFlow<Boolean> = _developerOptionsUnlocked.asStateFlow()

    fun setDeveloperOptionsUnlocked(unlocked: Boolean) {
        prefs.edit { putBoolean(KEY_DEVELOPER_OPTIONS_UNLOCKED, unlocked) }
        _developerOptionsUnlocked.value = unlocked
    }

    private val _showExternalDisplays =
        MutableStateFlow(prefs.getBoolean(KEY_SHOW_EXTERNAL_DISPLAYS, false))

    /**
     * 開發人員選項：列出並允許鏡像外部 app 建立的虛擬螢幕。Android Studio 等工具會自動建立
     * 虛擬螢幕，一般使用者不需要看到。這是開關本身的值；實際是否生效看 [externalDisplaysVisible]。
     */
    val showExternalDisplays: StateFlow<Boolean> = _showExternalDisplays.asStateFlow()

    fun setShowExternalDisplays(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_SHOW_EXTERNAL_DISPLAYS, enabled) }
        _showExternalDisplays.value = enabled
    }

    /** 開發人員選項整體關閉時，底下的開關一律不生效。 */
    val externalDisplaysVisible: Flow<Boolean> =
        combine(_developerOptionsUnlocked, _showExternalDisplays) { unlocked, show -> unlocked && show }

    val isExternalDisplaysVisible: Boolean
        get() = _developerOptionsUnlocked.value && _showExternalDisplays.value

    private val _pinnedApps = MutableStateFlow(
        (prefs.getStringSet(KEY_PINNED_APPS, emptySet()) ?: emptySet())
            .mapNotNull { sanitizePackageName(it) }
            .toSet(),
    )

    /** 長按釘選的 app package name 集合，fullscreen 的 app 選擇清單用來把常用的排前面。 */
    val pinnedApps: StateFlow<Set<String>> = _pinnedApps.asStateFlow()

    fun setPinned(packageName: String, pinned: Boolean) {
        val clean = sanitizePackageName(packageName) ?: return
        val next = if (pinned) _pinnedApps.value + clean else _pinnedApps.value - clean
        prefs.edit { putStringSet(KEY_PINNED_APPS, next) }
        _pinnedApps.value = next
    }

    private val _ocrPreset = MutableStateFlow(OcrPreset.fromId(prefs.getString(KEY_OCR_PRESET, OcrPreset.FAST.id)))

    /** 离线 OCR 模型预设：fast（默认推荐轻量）或 accurate（高精度中文）。 */
    val ocrPreset: StateFlow<OcrPreset> = _ocrPreset.asStateFlow()

    fun setOcrPreset(preset: OcrPreset) {
        prefs.edit { putString(KEY_OCR_PRESET, preset.id) }
        _ocrPreset.value = preset
    }

    private val _ocrExecutionProvider = MutableStateFlow(
        OcrExecutionProvider.fromId(prefs.getString(KEY_OCR_EXECUTION_PROVIDER, OcrExecutionProvider.AUTO.id))
    )

    /** 离线 OCR / ONNX Runtime 硬件加速后端：auto / nnapi / xnnpack / cpu。 */
    val ocrExecutionProvider: StateFlow<OcrExecutionProvider> = _ocrExecutionProvider.asStateFlow()

    fun setOcrExecutionProvider(provider: OcrExecutionProvider) {
        prefs.edit { putString(KEY_OCR_EXECUTION_PROVIDER, provider.id) }
        _ocrExecutionProvider.value = provider
    }

    private val _ocrThreads = MutableStateFlow(normalizeOcrThreads(prefs.getInt(KEY_OCR_THREADS, 0)))

    /** OCR 的執行緒數；0 表示自動，採用 [ocrCalibratedThreads]。 */
    val ocrThreads: StateFlow<Int> = _ocrThreads.asStateFlow()

    fun setOcrThreads(threads: Int) {
        val normalized = normalizeOcrThreads(threads)
        prefs.edit { putInt(KEY_OCR_THREADS, normalized) }
        _ocrThreads.value = normalized
    }

    private val _ocrCalibratedThreads =
        MutableStateFlow(normalizeOcrThreads(prefs.getInt(KEY_OCR_CALIBRATED_THREADS, 0)))

    /** 最近一次校準量出最快的執行緒數；0 表示還沒校準過。 */
    val ocrCalibratedThreads: StateFlow<Int> = _ocrCalibratedThreads.asStateFlow()

    fun setOcrCalibratedThreads(threads: Int) {
        val normalized = normalizeOcrThreads(threads)
        prefs.edit { putInt(KEY_OCR_CALIBRATED_THREADS, normalized) }
        _ocrCalibratedThreads.value = normalized
    }

    private val _virtualDeviceEnabled =
        MutableStateFlow(prefs.getBoolean(KEY_VIRTUAL_DEVICE_ENABLED, false))

    /**
     * 實驗性功能：新的虛擬顯示經 VirtualDevice 建立（issue #124，Android 13+）。開著的期間 shell
     * 持有一個 companion association，見 docs/virtual-display-pitfalls.md。
     */
    val virtualDeviceEnabled: StateFlow<Boolean> = _virtualDeviceEnabled.asStateFlow()

    fun setVirtualDeviceEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_VIRTUAL_DEVICE_ENABLED, enabled) }
        _virtualDeviceEnabled.value = enabled
    }

    private val _autoCheckUpdates = MutableStateFlow(prefs.getBoolean(KEY_AUTO_CHECK_UPDATES, true))

    /** App 進前景時自動檢查新版（一天最多一次，見 [com.xaxaxax.moonclicker.update.UpdateChecker]）。 */
    val autoCheckUpdates: StateFlow<Boolean> = _autoCheckUpdates.asStateFlow()

    fun setAutoCheckUpdates(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_AUTO_CHECK_UPDATES, enabled) }
        _autoCheckUpdates.value = enabled
    }

    private val _autoDownloadUpdates = MutableStateFlow(prefs.getBoolean(KEY_AUTO_DOWNLOAD_UPDATES, false))

    /** 检测到高于当前版本的新版 APK 时自动在后台下载并通知安装。 */
    val autoDownloadUpdates: StateFlow<Boolean> = _autoDownloadUpdates.asStateFlow()

    fun setAutoDownloadUpdates(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_AUTO_DOWNLOAD_UPDATES, enabled) }
        _autoDownloadUpdates.value = enabled
    }

    private val _includePrereleases = MutableStateFlow(prefs.getBoolean(KEY_INCLUDE_PRERELEASES, false))

    /** 檢查更新時也算 GitHub 上標為 prerelease 的版本。 */
    val includePrereleases: StateFlow<Boolean> = _includePrereleases.asStateFlow()

    fun setIncludePrereleases(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_INCLUDE_PRERELEASES, enabled) }
        _includePrereleases.value = enabled
    }

    private val _workMode = MutableStateFlow(
        prefs.getString(KEY_WORK_MODE, null)
            ?.let { name -> runCatching { WorkMode.valueOf(name) }.getOrNull() }
            ?: WorkMode.SHIZUKU
    )

    /** 執行模式：Shizuku / Root / 無障礙（輔助功能）。 */
    val workMode: StateFlow<WorkMode> = _workMode.asStateFlow()

    fun setWorkMode(mode: WorkMode) {
        prefs.edit { putString(KEY_WORK_MODE, mode.name) }
        _workMode.value = mode
    }

    private val _floatingControlEnabled =
        MutableStateFlow(prefs.getBoolean(KEY_FLOATING_CONTROL_ENABLED, true))

    /** 執行腳本時自動顯示浮動控制條（啟動/暫停/截圖/熄屏）。 */
    val floatingControlEnabled: StateFlow<Boolean> = _floatingControlEnabled.asStateFlow()

    fun setFloatingControlEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_FLOATING_CONTROL_ENABLED, enabled) }
        _floatingControlEnabled.value = enabled
    }

    private val _screenOffHardwareBacklight =
        MutableStateFlow(prefs.getBoolean(KEY_SCREEN_OFF_HARDWARE_BACKLIGHT, false))

    /** 熄屏掛機時（Root 模式）嘗試關閉螢幕背光以進一步省電。 */
    val screenOffHardwareBacklight: StateFlow<Boolean> = _screenOffHardwareBacklight.asStateFlow()

    fun setScreenOffHardwareBacklight(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_SCREEN_OFF_HARDWARE_BACKLIGHT, enabled) }
        _screenOffHardwareBacklight.value = enabled
    }

    private val _emulatorAdaptMode =
        MutableStateFlow(prefs.getBoolean(KEY_EMULATOR_ADAPT_MODE, false))

    /** 模擬器本機適配模式：強制所有腳本在本機實體螢幕（Display 0）運行，不建立虛擬顯示。 */
    val emulatorAdaptMode: StateFlow<Boolean> = _emulatorAdaptMode.asStateFlow()

    fun setEmulatorAdaptMode(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_EMULATOR_ADAPT_MODE, enabled) }
        _emulatorAdaptMode.value = enabled
    }

    private val _autoScreenshotEnabled =
        MutableStateFlow(prefs.getBoolean(KEY_AUTO_SCREENSHOT_ENABLED, false))

    /** 是否开启自动定时截图（悬浮控制条运行时按间隔自动截图保存）。 */
    val autoScreenshotEnabled: StateFlow<Boolean> = _autoScreenshotEnabled.asStateFlow()

    fun setAutoScreenshotEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_AUTO_SCREENSHOT_ENABLED, enabled) }
        _autoScreenshotEnabled.value = enabled
    }

    private val _autoScreenshotIntervalSec =
        MutableStateFlow(prefs.getInt(KEY_AUTO_SCREENSHOT_INTERVAL_SEC, 5).coerceIn(1, 3600))

    /** 自动截图间隔（秒）。 */
    val autoScreenshotIntervalSec: StateFlow<Int> = _autoScreenshotIntervalSec.asStateFlow()

    fun setAutoScreenshotIntervalSec(seconds: Int) {
        val clamped = seconds.coerceIn(1, 3600)
        prefs.edit { putInt(KEY_AUTO_SCREENSHOT_INTERVAL_SEC, clamped) }
        _autoScreenshotIntervalSec.value = clamped
    }

    private val _autoScreenshotStaticThresholdPercent =
        MutableStateFlow(prefs.getInt(KEY_AUTO_SCREENSHOT_STATIC_THRESHOLD_PERCENT, 3).coerceIn(1, 50))

    /** 画面静止检测阈值（1~50%，相邻两帧平均差异 <= 该阈值视为静止）。 */
    val autoScreenshotStaticThresholdPercent: StateFlow<Int> = _autoScreenshotStaticThresholdPercent.asStateFlow()

    fun setAutoScreenshotStaticThresholdPercent(percent: Int) {
        val clamped = percent.coerceIn(1, 50)
        prefs.edit { putInt(KEY_AUTO_SCREENSHOT_STATIC_THRESHOLD_PERCENT, clamped) }
        _autoScreenshotStaticThresholdPercent.value = clamped
    }

    private val _volumeDownShortcutAction = MutableStateFlow(
        VolumeKeyShortcutAction.fromStorageId(prefs.getString(KEY_VOLUME_DOWN_SHORTCUT_ACTION, VolumeKeyShortcutAction.STOP.storageId)),
    )
    /** 音量下键快捷操作（急停 / 暂停继续 / 关闭）。 */
    val volumeDownShortcutAction: StateFlow<VolumeKeyShortcutAction> = _volumeDownShortcutAction.asStateFlow()

    fun setVolumeDownShortcutAction(action: VolumeKeyShortcutAction) {
        prefs.edit { putString(KEY_VOLUME_DOWN_SHORTCUT_ACTION, action.storageId) }
        _volumeDownShortcutAction.value = action
    }

    private val _deviceProtectionEnabled =
        MutableStateFlow(prefs.getBoolean(KEY_DEVICE_PROTECTION_ENABLED, true))
    /** 低电量或过热自动保护暂停开关（恢复安全范围后自动继续）。 */
    val deviceProtectionEnabled: StateFlow<Boolean> = _deviceProtectionEnabled.asStateFlow()

    fun setDeviceProtectionEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_DEVICE_PROTECTION_ENABLED, enabled) }
        _deviceProtectionEnabled.value = enabled
    }

    private val _lowBatteryPausePercent = MutableStateFlow(
        prefs.getInt(KEY_LOW_BATTERY_PAUSE_PERCENT, GuardConfig.DEFAULT_LOW_BATTERY_PERCENT)
            .coerceIn(GuardConfig.MIN_BATTERY_PERCENT, GuardConfig.MAX_BATTERY_PERCENT)
    )
    /** 未充电时触发低电量自动暂停的电量阈值（%）。 */
    val lowBatteryPausePercent: StateFlow<Int> = _lowBatteryPausePercent.asStateFlow()

    fun setLowBatteryPausePercent(percent: Int) {
        val clamped = percent.coerceIn(GuardConfig.MIN_BATTERY_PERCENT, GuardConfig.MAX_BATTERY_PERCENT)
        prefs.edit { putInt(KEY_LOW_BATTERY_PAUSE_PERCENT, clamped) }
        _lowBatteryPausePercent.value = clamped
    }

    private val _overheatPauseTempC = MutableStateFlow(
        prefs.getInt(KEY_OVERHEAT_PAUSE_TEMP_C, GuardConfig.DEFAULT_OVERHEAT_TEMP_C)
            .coerceIn(GuardConfig.MIN_OVERHEAT_TEMP_C, GuardConfig.MAX_OVERHEAT_TEMP_C)
    )
    /** 触发过热自动暂停的电池温度阈值（°C）。 */
    val overheatPauseTempC: StateFlow<Int> = _overheatPauseTempC.asStateFlow()

    fun setOverheatPauseTempC(tempC: Int) {
        val clamped = tempC.coerceIn(GuardConfig.MIN_OVERHEAT_TEMP_C, GuardConfig.MAX_OVERHEAT_TEMP_C)
        prefs.edit { putInt(KEY_OVERHEAT_PAUSE_TEMP_C, clamped) }
        _overheatPauseTempC.value = clamped
    }

    private val _componentMirrorMode = MutableStateFlow(
        DownloadMirrorMode.fromStorageId(
            prefs.getString(KEY_COMPONENT_MIRROR_MODE, DownloadMirrorMode.AUTO_MIRROR.storageId),
        ),
    )
    /** 扩展组件与引擎的下载源模式（默认国内加速镜像自动回退）。 */
    val componentMirrorMode: StateFlow<DownloadMirrorMode> = _componentMirrorMode.asStateFlow()

    fun setComponentMirrorMode(mode: DownloadMirrorMode) {
        prefs.edit { putString(KEY_COMPONENT_MIRROR_MODE, mode.storageId) }
        _componentMirrorMode.value = mode
    }

    private val _ocrCustomDownloadUrl =
        MutableStateFlow(sanitizeSingleLineSetting(prefs.getString(KEY_OCR_CUSTOM_DOWNLOAD_URL, "") ?: ""))
    /** OCR 套件的第三方自定义下载地址（直链 ZIP）。 */
    val ocrCustomDownloadUrl: StateFlow<String> = _ocrCustomDownloadUrl.asStateFlow()

    fun setOcrCustomDownloadUrl(url: String) {
        val clean = sanitizeSingleLineSetting(url)
        prefs.edit { putString(KEY_OCR_CUSTOM_DOWNLOAD_URL, clean) }
        _ocrCustomDownloadUrl.value = clean
    }

    private val _pikafishCustomDownloadUrl =
        MutableStateFlow(sanitizeSingleLineSetting(prefs.getString(KEY_PIKAFISH_CUSTOM_DOWNLOAD_URL, "") ?: ""))
    /** 皮卡鱼 NNUE 权重的第三方自定义下载地址（.nnue 或 .zip）。 */
    val pikafishCustomDownloadUrl: StateFlow<String> = _pikafishCustomDownloadUrl.asStateFlow()

    fun setPikafishCustomDownloadUrl(url: String) {
        val clean = sanitizeSingleLineSetting(url)
        prefs.edit { putString(KEY_PIKAFISH_CUSTOM_DOWNLOAD_URL, clean) }
        _pikafishCustomDownloadUrl.value = clean
    }

    private val _pikafishExpectedSha256 =
        MutableStateFlow(sanitizeSingleLineSetting(prefs.getString(KEY_PIKAFISH_EXPECTED_SHA256, "") ?: ""))
    /** 皮卡鱼 NNUE 权重的可选期望 SHA-256 校验值（留空表示不强制匹配，仅记录摘要）。 */
    val pikafishExpectedSha256: StateFlow<String> = _pikafishExpectedSha256.asStateFlow()

    fun setPikafishExpectedSha256(sha256: String) {
        val clean = ResumableMirrorDownloader.normalizeSha256(sha256)
            ?: sanitizeSingleLineSetting(sha256).lowercase()
        prefs.edit { putString(KEY_PIKAFISH_EXPECTED_SHA256, clean) }
        _pikafishExpectedSha256.value = clean
    }

    private val _virtualDisplayMaxFps =
        MutableStateFlow(DisplayConfig.normalizeFps(prefs.getInt(KEY_VIRTUAL_DISPLAY_MAX_FPS, 0)))

    /** 預設虛擬屏幀率上限（0 表示不限，低幀率如 5/10/15fps 可大幅降低掛機耗電）。 */
    val virtualDisplayMaxFps: StateFlow<Int> = _virtualDisplayMaxFps.asStateFlow()

    fun setVirtualDisplayMaxFps(fps: Int) {
        val normalized = DisplayConfig.normalizeFps(fps)
        prefs.edit { putInt(KEY_VIRTUAL_DISPLAY_MAX_FPS, normalized) }
        _virtualDisplayMaxFps.value = normalized
    }

    private val _bootAutoStartEnabled =
        MutableStateFlow(prefs.getBoolean(KEY_BOOT_AUTO_START_ENABLED, false))

    /** 开机自动启动软件并运行脚本总开关。 */
    val bootAutoStartEnabled: StateFlow<Boolean> = _bootAutoStartEnabled.asStateFlow()

    fun setBootAutoStartEnabled(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_BOOT_AUTO_START_ENABLED, enabled) }
        _bootAutoStartEnabled.value = enabled
    }

    private val _bootRequireNetwork =
        MutableStateFlow(prefs.getBoolean(KEY_BOOT_REQUIRE_NETWORK, true))

    /** 开机自启时是否必须先检测到网络连接才运行脚本（开启后仍会先启动软件，再等待联网）。 */
    val bootRequireNetwork: StateFlow<Boolean> = _bootRequireNetwork.asStateFlow()

    fun setBootRequireNetwork(enabled: Boolean) {
        prefs.edit { putBoolean(KEY_BOOT_REQUIRE_NETWORK, enabled) }
        _bootRequireNetwork.value = enabled
    }

    private val _bootAutoStartScriptId =
        MutableStateFlow(sanitizeBootScriptId(prefs.getString(KEY_BOOT_AUTO_START_SCRIPT_ID, "") ?: ""))

    /** 开机自启目标脚本 ID；留空表示自动选择脚本列表中的首个脚本。 */
    val bootAutoStartScriptId: StateFlow<String> = _bootAutoStartScriptId.asStateFlow()

    fun setBootAutoStartScriptId(scriptId: String) {
        val clean = sanitizeBootScriptId(scriptId)
        prefs.edit { putString(KEY_BOOT_AUTO_START_SCRIPT_ID, clean) }
        _bootAutoStartScriptId.value = clean
    }

    private val _portalBaseUrl = MutableStateFlow(
        PortalRepository.normalizeBaseUrl(
            prefs.getString(KEY_PORTAL_BASE_URL, PortalRepository.DEFAULT_PORTAL_BASE_URL),
        ),
    )

    /** MoonClicker 自建资源站地址（默认 https://hwsawf.asia，用于在线脚本/插件下载与分享码解析）。 */
    val portalBaseUrl: StateFlow<String> = _portalBaseUrl.asStateFlow()

    fun setPortalBaseUrl(url: String) {
        val normalized = PortalRepository.normalizeBaseUrl(url)
        prefs.edit { putString(KEY_PORTAL_BASE_URL, normalized) }
        _portalBaseUrl.value = normalized
    }

    companion object {
        private const val PREFS_NAME = "moonclicker_settings"
        private const val KEY_AUTO_FULLSCREEN = "auto_open_fullscreen"
        private const val KEY_WORKBENCH_ENABLED = "workbench_enabled"
        private const val KEY_DEFAULT_START_PAGE = "default_start_page"
        private const val KEY_APP_LANGUAGE = "app_language"
        private const val KEY_DEVELOPER_OPTIONS_UNLOCKED = "developer_options_unlocked"
        private const val KEY_PINNED_APPS = "pinned_apps"
        private const val KEY_SHOW_EXTERNAL_DISPLAYS = "show_external_displays"
        private const val KEY_OCR_PRESET = "ocr_preset"
        private const val KEY_OCR_EXECUTION_PROVIDER = "ocr_execution_provider"
        private const val KEY_OCR_THREADS = "ocr_threads"
        private const val KEY_OCR_CALIBRATED_THREADS = "ocr_calibrated_threads"
        private const val KEY_VIRTUAL_DEVICE_ENABLED = "virtual_device_enabled"
        private const val KEY_AUTO_CHECK_UPDATES = "auto_check_updates"
        private const val KEY_AUTO_DOWNLOAD_UPDATES = "auto_download_updates"
        private const val KEY_INCLUDE_PRERELEASES = "include_prereleases"
        private const val KEY_WORK_MODE = "work_mode"
        private const val KEY_FLOATING_CONTROL_ENABLED = "floating_control_enabled"
        private const val KEY_VOLUME_DOWN_SHORTCUT_ACTION = "volume_down_shortcut_action"
        private const val KEY_DEVICE_PROTECTION_ENABLED = "device_protection_enabled"
        private const val KEY_LOW_BATTERY_PAUSE_PERCENT = "low_battery_pause_percent"
        private const val KEY_OVERHEAT_PAUSE_TEMP_C = "overheat_pause_temp_c"
        private const val KEY_SCREEN_OFF_HARDWARE_BACKLIGHT = "screen_off_hardware_backlight"
        private const val KEY_EMULATOR_ADAPT_MODE = "emulator_adapt_mode"
        private const val KEY_AUTO_SCREENSHOT_ENABLED = "auto_screenshot_enabled"
        private const val KEY_AUTO_SCREENSHOT_INTERVAL_SEC = "auto_screenshot_interval_sec"
        private const val KEY_AUTO_SCREENSHOT_STATIC_THRESHOLD_PERCENT = "auto_screenshot_static_threshold_percent"
        private const val KEY_COMPONENT_MIRROR_MODE = "component_mirror_mode"
        private const val KEY_OCR_CUSTOM_DOWNLOAD_URL = "ocr_custom_download_url"
        private const val KEY_PIKAFISH_CUSTOM_DOWNLOAD_URL = "pikafish_custom_download_url"
        private const val KEY_PIKAFISH_EXPECTED_SHA256 = "pikafish_expected_sha256"
        private const val KEY_VIRTUAL_DISPLAY_MAX_FPS = "virtual_display_max_fps"
        private const val KEY_BOOT_AUTO_START_ENABLED = "boot_auto_start_enabled"
        private const val KEY_BOOT_REQUIRE_NETWORK = "boot_require_network"
        private const val KEY_BOOT_AUTO_START_SCRIPT_ID = "boot_auto_start_script_id"
        private const val KEY_PORTAL_BASE_URL = "portal_base_url"

        internal fun normalizeOcrThreads(threads: Int): Int =
            if (threads <= 0) 0 else threads.coerceIn(1, 16)

        internal fun sanitizeSingleLineSetting(raw: String): String =
            raw.filterNot { it.code < 0x20 || it.code == 0x7F }.trim()

        internal fun sanitizePackageName(raw: String): String? {
            val clean = sanitizeSingleLineSetting(raw)
            if (clean.isEmpty() || clean.any { it.isWhitespace() }) return null
            return clean
        }

        internal fun sanitizeBootScriptId(raw: String): String {
            val clean = sanitizeSingleLineSetting(raw)
            if (clean.isEmpty()) return ""
            if (clean == "." || clean == ".." || clean.contains('/') || clean.contains('\\') || clean.contains("..")) {
                return ""
            }
            return clean
        }

        /**
         * [Activity.attachBaseContext] 跑在 Hilt 欄位注入完成之前，讀不到 [AppSettings] 實例，
         * 只能直接開同一份 SharedPreferences 讀。
         */
        fun readAppLanguageTag(context: Context): String {
            return runCatching {
                sanitizeSingleLineSetting(
                    context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                        .getString(KEY_APP_LANGUAGE, "") ?: "",
                )
            }.onFailure {
                Timber.w(it, "Failed to read app language tag from SharedPreferences")
            }.getOrDefault("")
        }
    }
}
