package com.xaxaxax.moonclicker.ui.displays

import android.content.res.Resources
import android.hardware.display.DisplayManager
import android.hardware.display.DisplayManagerHidden
import android.util.DisplayMetrics
import androidx.compose.ui.graphics.ImageBitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.DisplayConfig
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.shizuku.VirtualDisplayReclaimer
import com.xaxaxax.moonclicker.shizuku.createVirtualDisplay
import com.xaxaxax.moonclicker.shizuku.displayInfoList
import com.xaxaxax.moonclicker.shizuku.toggleDisplayMirror
import com.xaxaxax.moonclicker.ui.displaydetail.DisplayThumbnailCache
import com.xaxaxax.moonclicker.ui.displaydetail.THUMBNAIL_MAX_LONG_EDGE
import com.xaxaxax.moonclicker.workbench.captureFrame
import dagger.hilt.android.lifecycle.HiltViewModel
import com.xaxaxax.moonclicker.ui.common.resetRefreshingAfterDelay
import com.xaxaxax.moonclicker.ui.common.runCatchingNonCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import kotlin.time.Duration.Companion.milliseconds

data class DisplayCardInfo(
    val displayId: Int,
    val name: String = "Display $displayId",
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val isPhysical: Boolean = false,
    val isMirrorActive: Boolean = false,
    val isManaged: Boolean = false,
    val thumbnail: ImageBitmap? = null,
    val targetFps: Int = 0,
) {
    /** 外部 app 建立的虛擬螢幕；API 29 以下無法判斷類型，會被歸為實體螢幕。 */
    val isExternal: Boolean get() = !isPhysical && !isManaged

    /** 不是本服務建立的顯示器沒有 distributor，要先開鏡像才有畫面可看。 */
    val needsMirror: Boolean get() = !isManaged
}

data class DisplaysUiState(
    val displays: List<DisplayCardInfo> = emptyList(),
    val shizukuStatus: ShizukuConnectionStatus = ShizukuConnectionStatus.NOT_RUNNING,
    val isLoading: Boolean = false,
    val isRefreshing: Boolean = false,
    val defaultMaxFps: Int = 0,
)

private const val REFRESH_DELAY = 500


@HiltViewModel
class DisplaysViewModel @Inject constructor(
    private val shizukuManager: ShizukuManager,
    private val thumbnailCache: DisplayThumbnailCache,
    private val appSettings: AppSettings,
    private val displayReclaimer: VirtualDisplayReclaimer,
) : ViewModel() {
    private val displays = MutableStateFlow<List<DisplayCardInfo>>(emptyList())
    private val isLoading = MutableStateFlow(false)
    private val isRefreshing = MutableStateFlow(false)
    private var refreshJob: Job? = null
    private var thumbnailCaptureJob: Job? = null

    val defaultConfig by lazy {
        val width = Resources.getSystem().displayMetrics.widthPixels
        val height = Resources.getSystem().displayMetrics.heightPixels
        val density = Resources.getSystem().displayMetrics.densityDpi
        DisplayConfig(
            name = "MoonClicker",
            width = width,
            height = height,
            densityDpi = density,
            // 沒有這個 flag，WMS 把顯示器當「沒有系統裝飾」的陽春顯示器處理：App 第一次
            // 被建立、算初始 Configuration 時讀到的還是轉向前的直向尺寸，套上 App 橫向的
            // 長寬比後算出一個不上不下的怪尺寸，被判定「App 不支援目前尺寸」凍結進
            // SIZE_COMPAT_MODE，letterbox 再也不會跟著 VD 之後真正的轉向重算。見
            // docs/research/vd-fullscreen-letterbox-root-cause.md 的真機 dumpsys 佐證。
            flags = DisplayManagerHidden.VIRTUAL_DISPLAY_FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS,
        ).sanitized()
    }

    private val baseUiState = combine(
        displays,
        shizukuManager.statusFlow,
        isLoading,
        isRefreshing,
        appSettings.externalDisplaysVisible,
    ) { displays, shizukuStatus, loading, refreshing, showExternal ->
        DisplaysUiState(
            displays = visibleDisplays(displays, showExternal),
            shizukuStatus = shizukuStatus,
            isLoading = loading,
            isRefreshing = refreshing
        )
    }

    val uiState: StateFlow<DisplaysUiState> = combine(
        baseUiState,
        appSettings.virtualDisplayMaxFps,
    ) { state, defaultFps ->
        state.copy(defaultMaxFps = defaultFps)
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = DisplaysUiState()
    )

    init {
        // 連上就自動載入一次。自動連線讓「進畫面時服務還沒接上」變成常態，
        // 若只在 init 載入一次，使用者會看到一份永遠是空的清單。
        viewModelScope.launch {
            shizukuManager.statusFlow
                .map { it.isConnected }
                .distinctUntilChanged()
                .collect { connected -> if (connected) refreshDisplays() }
        }

        // 縮圖擷取（PixelCopy）是非同步的，常常晚於本畫面 ON_RESUME 那次 refreshDisplays()
        // 讀到的時間點；改成收到寫入完成通知才換掉對應卡片，不必整份重新整理。
        viewModelScope.launch {
            thumbnailCache.updates.collect { displayId ->
                displays.value = displays.value.map { card ->
                    if (card.displayId == displayId) card.copy(thumbnail = thumbnailCache.get(displayId)) else card
                }
            }
        }
    }

    fun refreshDisplays(fromPullToRefresh: Boolean = false) {
        if (!shizukuManager.status.isConnected && !fromPullToRefresh) {
            return
        }
        refreshJob?.cancel()
        isLoading.value = true
        refreshJob = viewModelScope.launch {
            try {
                if (fromPullToRefresh) {
                    isRefreshing.value = true
                    // 下拉只重查與連線；授權一律走 Shizuku 設定引導，不在這裡彈授權框。
                    if (shizukuManager.status.isAuthorized) {
                        if (!shizukuManager.status.isConnected) shizukuManager.startUserService()
                    } else {
                        shizukuManager.refreshAccess()
                    }
                }
                shizukuManager.withService { service ->
                    val displayInfos = service.displayInfoList()
                    val ids = displayInfos.map { it.displayId }
                    computeRemovedDisplayIds(displays.value.map { it.displayId }, ids)
                        .forEach { thumbnailCache.remove(it) }
                    displays.value = withContext(Dispatchers.Default) {
                        displayInfos.map { info ->
                            DisplayCardInfo(
                                displayId = info.displayId,
                                name = info.name ?: "Display ${info.displayId}",
                                width = info.width,
                                height = info.height,
                                densityDpi = info.densityDpi,
                                isPhysical = info.isPhysical,
                                isMirrorActive = info.isMirrorActive,
                                isManaged = info.isManaged,
                                thumbnail = if (!info.isManaged && !info.isMirrorActive) null else thumbnailCache.get(info.displayId),
                                targetFps = if (info.isManaged) {
                                    runCatchingNonCancellation { service.getVirtualDisplayFrameRate(info.displayId).toInt() }
                                        .onFailure { Timber.w(it, "Failed to query frame rate for display %d", info.displayId) }
                                        .getOrDefault(0)
                                } else 0,
                            )
                        }
                    }
                }.onFailure { err ->
                    Timber.w(err, "refreshDisplays withService failed")
                }
                captureThumbnails(displays.value.filter { it.isManaged || it.isMirrorActive }.map { it.displayId })
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.e(t, "refreshDisplays failed")
            } finally {
                isLoading.value = false
                if (fromPullToRefresh) {
                    resetRefreshingAfterDelay(REFRESH_DELAY.toLong()) {
                        isRefreshing.value = false
                    }
                }
            }
        }
    }

    /**
     * 每次 refresh 都從 distributor 重抓目前影格，卡片才會跟著 VD 上跑的東西更新；結果經
     * [DisplayThumbnailCache.updates] 換進卡片。新一輪 refresh 取消上一輪還沒抓完的。
     */
    private fun captureThumbnails(displayIds: List<Int>) {
        thumbnailCaptureJob?.cancel()
        thumbnailCaptureJob = viewModelScope.launch {
            displayIds.forEach { displayId ->
                launch {
                    shizukuManager.withService { service -> captureFrame(service, displayId, THUMBNAIL_MAX_LONG_EDGE) }
                        .mapCatching { it.getOrThrow() }
                        .onSuccess { frame -> thumbnailCache.put(displayId, frame.bitmap) }
                        .onFailure { Timber.w(it, "Thumbnail capture failed for display $displayId") }
                }
            }
        }
    }

    fun toggleMirror(displayId: Int, enable: Boolean) {
        if (displayId < 0) {
            Timber.w("toggleMirror ignored invalid displayId=%d", displayId)
            return
        }
        viewModelScope.launch {
            shizukuManager.withService { service -> service.toggleDisplayMirror(displayId, enable) }
                .onFailure { Timber.w(it, "toggleMirror(%d, %s) failed", displayId, enable) }
            // 鏡像期間留下的縮圖在關閉後就過期了，不清掉的話下次開啟鏡像會先顯示舊畫面。
            // 先取消還在抓的縮圖，免得它在 remove 之後才寫回來。
            if (!enable) {
                thumbnailCaptureJob?.cancel()
                thumbnailCache.remove(displayId)
            }
            refreshDisplays()
        }
    }

    fun createDisplay(config: DisplayConfig = defaultConfig) {
        val safeConfig = config.sanitized()
        viewModelScope.launch {
            val normalizedFps = DisplayConfig.normalizeFps(safeConfig.maxFps)
            appSettings.setVirtualDisplayMaxFps(normalizedFps)
            shizukuManager.withService { service ->
                service.createVirtualDisplay(safeConfig, appSettings.virtualDeviceEnabled.value, normalizedFps)
            }.onFailure { Timber.w(it, "createDisplay failed") }
            refreshDisplays()
        }
    }

    fun setDisplayFrameRate(displayId: Int, fps: Int, onResult: (Boolean) -> Unit = {}) {
        if (displayId < 0) {
            Timber.w("setDisplayFrameRate ignored invalid displayId=%d", displayId)
            onResult(false)
            return
        }
        val normalized = DisplayConfig.normalizeFps(fps)
        viewModelScope.launch {
            val applied = shizukuManager.withService { service ->
                service.setVirtualDisplayFrameRate(displayId, normalized.toFloat())
            }.onFailure {
                Timber.w(it, "setDisplayFrameRate(%d, %d) failed", displayId, normalized)
            }.getOrDefault(false)
            if (applied) {
                displays.value = displays.value.map { card ->
                    if (card.displayId == displayId) card.copy(targetFps = normalized) else card
                }
            }
            onResult(applied)
        }
    }

    fun setDefaultMaxFps(fps: Int) {
        appSettings.setVirtualDisplayMaxFps(fps)
    }

    fun destroyDisplay(displayId: Int) {
        if (displayId < 0) {
            Timber.w("destroyDisplay ignored invalid displayId=%d", displayId)
            return
        }
        viewModelScope.launch {
            shizukuManager.withService { service -> service.destroyVirtualDisplay(displayId) }
                .onFailure { Timber.w(it, "destroyDisplay(%d) failed", displayId) }
            runCatchingNonCancellation { displayReclaimer.releaseVirtualDisplayLease(displayId) }
                .onFailure { Timber.w(it, "releaseVirtualDisplayLease(%d) failed", displayId) }
            thumbnailCaptureJob?.cancel()
            thumbnailCache.remove(displayId)
            refreshDisplays()
        }
    }

    fun reclaimOrphanDisplays(onResult: (Int) -> Unit = {}) {
        viewModelScope.launch {
            val reclaimedCount = runCatchingNonCancellation {
                displayReclaimer.reclaimOrphans(trigger = "ui_manual", includeAllIdleManaged = true).reclaimedCount
            }.onFailure { err ->
                Timber.w(err, "reclaimOrphanDisplays failed")
            }.getOrDefault(0)
            thumbnailCaptureJob?.cancel()
            refreshDisplays()
            onResult(reclaimedCount)
        }
    }
}

/** 上一輪清單裡有、這一輪沒了的 displayId——縮圖快取該一併清掉的對象。 */
internal fun computeRemovedDisplayIds(previousIds: List<Int>, currentIds: List<Int>): Set<Int> =
    previousIds.toSet() - currentIds.toSet()

/** 外部虛擬螢幕只在開發人員選項開啟時列出。 */
internal fun visibleDisplays(displays: List<DisplayCardInfo>, showExternal: Boolean): List<DisplayCardInfo> =
    if (showExternal) displays else displays.filterNot { it.isExternal }
