package com.xaxaxax.moonclicker.ui.displaydetail

import android.os.SystemClock
import android.view.KeyEvent
import android.view.Surface
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.annotation.StringRes
import com.xaxaxax.moonclicker.DisplaySink
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.overlay.OverlayMirrorCoordinator
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import timber.log.Timber
import javax.inject.Inject

/** 扇形選單四顆按鈕的命令型別，[FullscreenDisplayViewModel.onAction] 的唯一入口分派這些。 */
sealed interface FullscreenAction {
    data object StartApp : FullscreenAction
    data object CloseDisplay : FullscreenAction
    data object PowerOff : FullscreenAction
    data object Exit : FullscreenAction
    data object Home : FullscreenAction
    data object Back : FullscreenAction
}

@HiltViewModel
class FullscreenDisplayViewModel @Inject constructor(
    savedStateHandle: SavedStateHandle,
    private val shizukuManager: ShizukuManager,
    private val thumbnailCache: DisplayThumbnailCache,
    private val appSettings: AppSettings,
    private val overlayCoordinator: OverlayMirrorCoordinator,
) : ViewModel() {
    private var activeMirrorDisplayId: Int? = null

    fun onMirrorEntered(displayId: Int) {
        activeMirrorDisplayId = displayId
        overlayCoordinator.onFullscreenMirrorEntered(displayId)
    }

    fun onMirrorExited(displayId: Int) {
        if (activeMirrorDisplayId == displayId) activeMirrorDisplayId = null
        overlayCoordinator.onFullscreenMirrorExited(displayId)
    }

    data class UiState(
        val showAppList: Boolean = false,
        val apps: List<AppEntry> = emptyList(),
        /** 本服務建立的虛擬螢幕才能關閉；實體螢幕與外部虛擬螢幕都不行。 */
        val isManaged: Boolean = false,
        /**
         * 能單獨關電源：VD 要實際擁有獨立 display group，且 API 34+。否則關的是主螢幕所在的
         * group，或根本做不到。
         */
        val canPowerOff: Boolean = false,
    )

    private val _uiState = MutableStateFlow(UiState())
    val uiState: StateFlow<UiState> = _uiState.asStateFlow()

    /** 退出全螢幕（[FullscreenAction.Exit]/[FullscreenAction.CloseDisplay]）的一次性事件；畫面收到就 `finish()`。 */
    private val _finishEvents = Channel<Unit>(Channel.BUFFERED)
    val finishEvents: Flow<Unit> = _finishEvents.receiveAsFlow()

    /** 啟動 app、送出按鍵失敗的一次性提示，值是字串資源 id；畫面收到就顯示 Toast。 */
    private val _errorMessages = Channel<Int>(Channel.BUFFERED)
    val errorMessages: Flow<Int> = _errorMessages.receiveAsFlow()

    /**
     * 綁好的服務，也是 UI 判斷「可以顯示鏡像了沒」的依據——服務在，鏡像才有東西可映。
     *
     * 直接轉發 [ShizukuManager] 的 flow，不另外存一份：多存一份就多一個會跟真實綁定狀態
     * 走樣的地方，而它表達的是同一件事。
     */
    val service: StateFlow<IMoonClickerService?> = shizukuManager.serviceFlow

    /** 長按釘選的 package name 集合，畫面用來把釘選的 app 排到清單最前面。 */
    val pinnedApps: StateFlow<Set<String>> = appSettings.pinnedApps

    fun togglePinned(packageName: String) {
        appSettings.setPinned(packageName, packageName !in appSettings.pinnedApps.value)
    }

    fun loadDisplayInfo(displayId: Int) {
        viewModelScope.launch {
            shizukuManager.withService { service -> service.getDisplayInfo(displayId) }
                .onSuccess { info ->
                    _uiState.value = _uiState.value.copy(
                        isManaged = info?.isManaged == true,
                        canPowerOff = info?.canSleep == true,
                    )
                }
                .onFailure { Timber.e(it) }
        }
    }

    fun onAction(action: FullscreenAction, targetDisplayId: Int) {
        when (action) {
            FullscreenAction.StartApp -> openAppList()
            FullscreenAction.CloseDisplay -> destroyDisplay(targetDisplayId, thenFinish = true)
            FullscreenAction.PowerOff -> sleepDisplay(targetDisplayId)
            FullscreenAction.Exit -> _finishEvents.trySend(Unit)
            FullscreenAction.Home -> injectKey(targetDisplayId, KeyEvent.KEYCODE_HOME)
            FullscreenAction.Back -> injectKey(targetDisplayId, KeyEvent.KEYCODE_BACK)
        }
    }

    private fun injectKey(displayId: Int, keyCode: Int) {
        viewModelScope.launch {
            shizukuManager.withService { service ->
                val downTime = SystemClock.uptimeMillis()
                // DOWN 被拒就不送 UP：服務端沒有按下的鍵，UP 只會是一個孤立的事件。
                service.injectKeyEvent(
                    KeyEvent(downTime, downTime, KeyEvent.ACTION_DOWN, keyCode, 0),
                    displayId,
                ) && service.injectKeyEvent(
                    KeyEvent(downTime, SystemClock.uptimeMillis(), KeyEvent.ACTION_UP, keyCode, 0),
                    displayId,
                )
            }.onSuccess { injected ->
                if (!injected) _errorMessages.trySend(R.string.fullscreen_key_failed)
            }.onFailure {
                Timber.e(it)
                _errorMessages.trySend(R.string.fullscreen_key_failed)
            }
        }
    }

    /**
     * issue #41：退出 fullscreen（不論哪條離開路徑，見呼叫端掛在 `onPause`）時留一張縮圖。
     * 縮放/轉正/寫檔都不是可以卡在 onPause 上的工作，丟到 IO dispatcher 做。
     */
    fun captureThumbnail(displayId: Int, bitmap: android.graphics.Bitmap) {
        viewModelScope.launch(Dispatchers.IO) {
            thumbnailCache.put(displayId, bitmap)
        }
    }

    private fun openAppList() {
        viewModelScope.launch {
            shizukuManager.withService { service -> service.launcherApps }
                .onSuccess { rawApps ->
                    _uiState.value = _uiState.value.copy(apps = parseAppEntries(rawApps), showAppList = true)
                }
                .onFailure {
                    Timber.e(it)
                }
        }
    }

    /** 標題列的手動刷新按鈕：強制 Shizuku 進程重掃一次 PackageManager，不是只讀暖快取。 */
    fun refreshAppList() {
        viewModelScope.launch {
            shizukuManager.withService { service -> service.refreshLauncherApps() }
                .onSuccess { rawApps ->
                    _uiState.value = _uiState.value.copy(apps = parseAppEntries(rawApps))
                }
                .onFailure {
                    Timber.e(it)
                }
        }
    }

    private fun parseAppEntries(rawApps: List<String>): List<AppEntry> = rawApps.map {
        val parts = it.split("|")
        AppEntry(parts[0], parts.getOrElse(1) { parts[0] })
    }.sortedBy { it.label }

    fun closeAppList() {
        _uiState.value = _uiState.value.copy(showAppList = false)
    }

    fun launchApp(packageName: String, displayId: Int) {
        viewModelScope.launch {
            shizukuManager.withService { service ->
                service.launchInDisplay(packageName, displayId, false)
            }.onSuccess { launched ->
                if (!launched) _errorMessages.trySend(R.string.fullscreen_launch_failed)
            }.onFailure {
                _errorMessages.trySend(launchErrorMessage(it))
            }
            closeAppList()
        }
    }

    /** 服務端以 UnsupportedOperationException 表示裝置不支援在次要顯示器上執行 app。 */
    @StringRes
    private fun launchErrorMessage(error: Throwable): Int =
        if (error is UnsupportedOperationException) R.string.fullscreen_launch_unsupported
        else R.string.fullscreen_launch_failed

    private fun destroyDisplay(displayId: Int, thenFinish: Boolean) {
        viewModelScope.launch {
            shizukuManager.withService { service ->
                service.destroyVirtualDisplay(displayId)
            }.onSuccess {
                thumbnailCache.remove(displayId)
                if (thenFinish) _finishEvents.trySend(Unit)
            }.onFailure {
                Timber.e(it)
            }
        }
    }

    private fun sleepDisplay(displayId: Int) {
        viewModelScope.launch {
            shizukuManager.withService { service ->
                service.sleepVirtualDisplay(displayId)
            }.onFailure {
                Timber.e(it)
            }
        }
    }

    /** 只在主執行緒上讀寫（SurfaceHolder 的回呼與 [onCleared]）。 */
    private val sinks = mutableMapOf<Surface, DisplaySink>()

    fun addSurface(displayId: Int, surface: Surface) {
        val sink = DisplaySink(displayId, surface)
        sinks[surface] = sink
        viewModelScope.launch {
            shizukuManager.withService { service -> sink.attach(service) }
        }
    }

    /** 可以在 attach 回來之前呼叫：[DisplaySink] 自己保證之後不會再掛上去。 */
    fun removeSurface(surface: Surface) {
        sinks.remove(surface)?.close()
    }

    override fun onCleared() {
        activeMirrorDisplayId?.let { overlayCoordinator.onFullscreenMirrorExited(it) }
        activeMirrorDisplayId = null
        sinks.values.forEach { it.close() }
        sinks.clear()
    }

}
