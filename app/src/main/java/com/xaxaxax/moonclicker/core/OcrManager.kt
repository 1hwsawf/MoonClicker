package com.xaxaxax.moonclicker.core

import com.xaxaxax.moonclicker.engine.ScriptEngine
import com.xaxaxax.moonclicker.portal.PortalRepository
import com.xaxaxax.moonclicker.ocr.OcrCalibration
import com.xaxaxax.moonclicker.ocr.OcrCalibrator
import com.xaxaxax.moonclicker.ocr.OcrPackInstaller
import com.xaxaxax.moonclicker.ocr.OcrPackState
import com.xaxaxax.moonclicker.ocr.OcrRuntime
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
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

    /** 實際使用的執行緒數：手動設定優先，其次是校準結果；兩者都沒有時取 4（研究中多數機型的最佳值）。 */
    val effectiveThreads: Int
        get() = resolveEffectiveThreads(
            manualThreads = appSettings.ocrThreads.value,
            calibratedThreads = appSettings.ocrCalibratedThreads.value,
        )

    /** 給腳本執行用的設定；未安裝回傳 `null`。 */
    fun runtime(): OcrRuntime? = installer.installedDir?.let { OcrRuntime(it, effectiveThreads) }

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
            val results = OcrCalibrator.measure(dir)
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
