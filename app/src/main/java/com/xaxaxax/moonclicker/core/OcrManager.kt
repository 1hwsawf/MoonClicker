package com.xaxaxax.moonclicker.core

import com.xaxaxax.moonclicker.engine.ScriptEngine
import com.xaxaxax.moonclicker.portal.PortalRepository
import android.os.Build
import com.xaxaxax.moonclicker.ocr.DeviceHardwareProfile
import com.xaxaxax.moonclicker.ocr.OcrAcceleratorPlan
import com.xaxaxax.moonclicker.ocr.OcrAcceleratorPolicy
import com.xaxaxax.moonclicker.ocr.OcrCalibration
import com.xaxaxax.moonclicker.ocr.OcrCalibrator
import com.xaxaxax.moonclicker.ocr.OcrExecutionProvider
import com.xaxaxax.moonclicker.ocr.OcrPackInstaller
import com.xaxaxax.moonclicker.ocr.OcrPackState
import com.xaxaxax.moonclicker.ocr.OcrPreset
import com.xaxaxax.moonclicker.ocr.OcrPresetAvailability
import com.xaxaxax.moonclicker.ocr.OcrRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import timber.log.Timber
import java.io.File
import java.io.OutputStream
import javax.inject.Inject
import javax.inject.Singleton

/** 校準的狀態：進行中、上次的結果或失敗原因。 */
sealed interface OcrCalibrationState {
    data object Idle : OcrCalibrationState
    data object Running : OcrCalibrationState
    data class Done(val results: List<OcrCalibration>) : OcrCalibrationState
    data class Failed(val reason: String) : OcrCalibrationState
}

/**
 * OCR 套件的下載、離線 ZIP 導入/匯出與執行緒數校準（ADR-0018）。
 * 工作跑在自己的 scope：離開設定頁不會中斷下載。
 * 安裝完成後自動校準一次；之後由使用者在設定頁重新測試。
 */
@Singleton
class OcrManager @Inject constructor(
    private val installer: OcrPackInstaller,
    private val appSettings: AppSettings,
    private val portalRepository: PortalRepository,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val jobLock = Any()
    private var download: Job? = null
    private var calibrationJob: Job? = null

    val packState: StateFlow<OcrPackState> = installer.state

    val storageDirPath: String
        get() = (installer.installedDir ?: installer.storageRoot).absolutePath

    val officialDownloadUrl: String?
        get() = installer.officialUrl

    private val _calibration = MutableStateFlow<OcrCalibrationState>(OcrCalibrationState.Idle)
    val calibration: StateFlow<OcrCalibrationState> = _calibration.asStateFlow()

    private val _presetAvailability = MutableStateFlow(
        OcrPreset.inspectAvailability(appSettings.ocrPreset.value, installer.installedDir)
    )
    val presetAvailability: StateFlow<OcrPresetAvailability> = _presetAvailability.asStateFlow()

    private val _reloadGeneration = MutableStateFlow(0L)
    val reloadGeneration: StateFlow<Long> = _reloadGeneration.asStateFlow()

    /** 實際使用的執行緒數：手動設定優先，其次是校準結果；兩者都沒有時由硬體加速自適應策略決定。 */
    val effectiveThreads: Int
        get() = resolveAcceleratorPlan().recommendedThreads

    val activePreset: OcrPreset
        get() = appSettings.ocrPreset.value

    val activeExecutionProvider: OcrExecutionProvider
        get() = appSettings.ocrExecutionProvider.value

    fun currentHardwareProfile(isThermalThrottled: Boolean = false): DeviceHardwareProfile =
        DeviceHardwareProfile(
            cpuCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1),
            sdkInt = Build.VERSION.SDK_INT,
            isLowRamDevice = Runtime.getRuntime().maxMemory() in 1L..(256L * 1024L * 1024L),
            isThermalThrottled = isThermalThrottled,
        )

    fun resolveAcceleratorPlan(isThermalThrottled: Boolean = false): OcrAcceleratorPlan =
        OcrAcceleratorPolicy.resolve(
            requested = activeExecutionProvider,
            profile = currentHardwareProfile(isThermalThrottled = isThermalThrottled),
            manualThreads = appSettings.ocrThreads.value,
            calibratedThreads = appSettings.ocrCalibratedThreads.value,
        )

    fun switchExecutionProvider(provider: OcrExecutionProvider): OcrAcceleratorPlan {
        appSettings.setOcrExecutionProvider(provider)
        val plan = resolveAcceleratorPlan()
        _reloadGeneration.update { it + 1L }
        Timber.i(
            "[OCR] accelerator updated: requested=%s resolved=%s threads=%d chain=%s reason=%s",
            plan.requestedProvider.id,
            plan.resolvedProvider.id,
            plan.recommendedThreads,
            plan.fallbackChain.joinToString("->") { it.id },
            plan.reason,
        )
        return plan
    }

    fun inspectPreset(preset: OcrPreset = activePreset): OcrPresetAvailability {
        val status = OcrPreset.inspectAvailability(preset, installer.installedDir)
        if (preset == activePreset) {
            _presetAvailability.value = status
        }
        return status
    }

    /**
     * 切换 OCR 预设并立即热重载配置（无需重启 App）。
     * 若目标档位模型文件缺失，明确在日志与返回结果中指出缺失文件名，绝不静默回退。
     */
    fun switchPreset(preset: OcrPreset): OcrPresetAvailability {
        appSettings.setOcrPreset(preset)
        val availability = OcrPreset.inspectAvailability(preset, installer.installedDir)
        _presetAvailability.value = availability
        _reloadGeneration.update { it + 1L }
        if (availability.ready) {
            Timber.i(
                "[OCR] preset hot-reloaded: preset=%s models=%s threads=%d dir=%s",
                preset.id,
                availability.modelSummary,
                effectiveThreads,
                storageDirPath,
            )
        } else {
            Timber.w(
                "[OCR] preset=%s missing required model file(s): %s (no silent fallback)",
                preset.id,
                availability.missingFiles.joinToString(", "),
            )
        }
        return availability
    }

    /** 給腳本執行用的設定；未安裝或當前檔位模型缺失時回傳 `null`（不靜默回退）。 */
    fun runtime(): OcrRuntime? {
        val dir = installer.installedDir ?: return null
        val preset = activePreset
        val status = OcrPreset.inspectAvailability(preset, dir)
        _presetAvailability.value = status
        if (!status.ready) {
            Timber.w(
                "[OCR] runtime unavailable for preset=%s: missing %s",
                preset.id,
                status.missingFiles.joinToString(", "),
            )
            return null
        }
        val plan = resolveAcceleratorPlan()
        return OcrRuntime(dir, plan.recommendedThreads, preset, plan.resolvedProvider)
    }

    fun download(overrideUrl: String? = null) {
        synchronized(jobLock) {
            if (download?.isActive == true) return
            val official = installer.officialUrl ?: return
            download = scope.launch {
                try {
                    val mode = appSettings.componentMirrorMode.value
                    val urls = if (!overrideUrl.isNullOrBlank()) {
                        DownloadMirrorResolver.expandSingleUrl(
                            url = overrideUrl,
                            useMirrorForGitHub = mode != DownloadMirrorMode.DIRECT,
                        )
                    } else {
                        val portalExtra = buildList {
                            if (mode != DownloadMirrorMode.DIRECT && mode != DownloadMirrorMode.CUSTOM) {
                                val dynamicUrls = runCatching {
                                    portalRepository.findMatchingExtensions(listOf("ocr", "paddleocr"))
                                        .map { it.downloadUrl }
                                }.getOrDefault(emptyList())
                                addAll(dynamicUrls)
                                addAll(DownloadMirrorResolver.portalOcrMirrorUrls(appSettings.portalBaseUrl.value))
                            }
                        }
                        DownloadMirrorResolver.resolveCandidateUrls(
                            officialUrl = official,
                            mode = mode,
                            customUrl = appSettings.ocrCustomDownloadUrl.value,
                            extraMirrorUrls = portalExtra,
                        )
                    }
                    if (urls.isEmpty()) {
                        Timber.w("OcrManager: no valid candidate URLs for download (override=%s)", overrideUrl)
                        return@launch
                    }
                    installer.download(urls)
                    inspectPreset(activePreset)
                    if (installer.state.value is OcrPackState.Installed) calibrate()
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    Timber.w(t, "OcrManager: unexpected error during OCR pack download")
                }
            }
        }
    }

    /** 從本機 ZIP 檔側載安裝 OCR 套件，驗證雜湊通過後自動校準。 */
    suspend fun importFromZip(zipFile: File): Result<Unit> {
        installer.installFromZip(zipFile)
        inspectPreset(activePreset)
        return when (val st = installer.state.value) {
            is OcrPackState.Installed -> {
                recalibrate()
                Result.success(Unit)
            }
            is OcrPackState.Failed -> Result.failure(IllegalStateException(st.reason))
            else -> Result.failure(IllegalStateException("OCR 套件导入未完成"))
        }
    }

    /** 將已安裝的 OCR 套件匯出為 ZIP 檔。 */
    suspend fun exportToZip(output: OutputStream): Boolean = installer.exportToZip(output)

    fun cancelDownload() {
        synchronized(jobLock) {
            download?.cancel()
            download = null
        }
    }

    fun uninstall() {
        val activeDownload: Job?
        val activeCalibration: Job?
        synchronized(jobLock) {
            activeDownload = download
            download = null
            activeCalibration = calibrationJob
            calibrationJob = null
        }
        activeDownload?.cancel()
        activeCalibration?.cancel()
        scope.launch {
            runCatching {
                installer.uninstall()
                appSettings.setOcrCalibratedThreads(0)
                _calibration.value = OcrCalibrationState.Idle
                inspectPreset(activePreset)
            }.onFailure { err ->
                Timber.w(err, "OcrManager: failed to uninstall OCR pack")
            }
        }
    }

    fun recalibrate() {
        synchronized(jobLock) {
            if (calibrationJob?.isActive == true) return
            calibrationJob = scope.launch { calibrate() }
        }
    }

    /** 腳本執行中不校準：同時推論會互相拖慢，量到的數字沒有意義。設定頁也會停用按鈕。 */
    private suspend fun calibrate() {
        val dir = installer.installedDir ?: return
        if (_calibration.value == OcrCalibrationState.Running || ScriptEngine.isAnyRunning) return
        _calibration.value = OcrCalibrationState.Running
        _calibration.value = try {
            val candidates = OcrAcceleratorPolicy.selectCandidateThreads(currentHardwareProfile())
            val results = OcrCalibrator.measure(dir, candidates)
            OcrCalibrator.fastest(results)?.let(appSettings::setOcrCalibratedThreads)
            OcrCalibrationState.Done(results)
        } catch (e: CancellationException) {
            _calibration.value = OcrCalibrationState.Idle
            throw e
        } catch (t: Throwable) {
            Timber.e(t, "OCR calibration failed")
            OcrCalibrationState.Failed(t.message ?: t.javaClass.simpleName)
        }
    }

    internal companion object {
        const val DEFAULT_THREADS = 4
        const val MAX_THREADS = 16

        internal fun resolveEffectiveThreads(manualThreads: Int, calibratedThreads: Int): Int {
            val chosen = manualThreads.takeIf { it > 0 }
                ?: calibratedThreads.takeIf { it > 0 }
                ?: DEFAULT_THREADS
            return chosen.coerceIn(1, MAX_THREADS)
        }
    }
}
