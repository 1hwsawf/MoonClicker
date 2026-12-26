package com.xaxaxax.moonclicker.overlay

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.TextView
import com.xaxaxax.moonclicker.backend.RootMoonClickerService
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.core.AppSettings
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 熄屏掛機管理器：
 * 1. 持有 CPU PARTIAL_WAKE_LOCK，避免腳本在掛機期間被系統休眠中斷。
 * 2. 以全螢幕純黑 OLED 省電覆蓋層（最低亮度 + 防誤觸）覆蓋畫面，雙擊螢幕退出。
 * 3. Root 模式且啟用「硬體背光關閉」時，額外嘗試將系統背光降為 0 並在退出時還原。
 * 4. 與 [OverlayMirrorCoordinator] 雙向聯動並使用單調遞增 sessionToken 防競態，杜絕殘留黑屏遮罩。
 */
@Singleton
class ScreenOffAfkManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appSettings: AppSettings,
    private val coordinator: OverlayMirrorCoordinator,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager

    private val _isActive = MutableStateFlow(false)
    val isActive: StateFlow<Boolean> = _isActive.asStateFlow()

    /** 單調遞增會話令牌，防止快速 start() -> stop() 期間延遲排隊的 addView / 背光寫入造成殘留。 */
    private val sessionToken = AtomicLong(0L)
    private val backlightLock = Any()
    private val backlightExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "MoonClicker-Backlight").apply { isDaemon = true }
    }

    private val doubleTapDetector = DoubleTapDetector()

    private var overlayView: View? = null
    private var hideHintRunnable: Runnable? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var savedBrightness: Int? = null
    private var backlightTurnedOff: Boolean = false

    init {
        coordinator.registerScreenOffDismisser { reason ->
            stop(reason = reason)
        }
    }

    fun toggle(): Boolean {
        if (_isActive.value) {
            stop(reason = "toggle_off")
            return false
        }
        return start(trigger = "toggle_on")
    }

    @SuppressLint("WakelockTimeout")
    fun start(trigger: String = "user"): Boolean {
        if (_isActive.value) return true
        if (!Settings.canDrawOverlays(context)) {
            Timber.w("ScreenOffAfkManager: overlay permission not granted")
            return false
        }
        if (!coordinator.requestScreenOffAfkStart(trigger)) {
            Timber.i("ScreenOffAfkManager: start blocked by coordinator (trigger=%s)", trigger)
            return false
        }
        val token = sessionToken.incrementAndGet()
        doubleTapDetector.reset()
        _isActive.value = true
        acquireWakeLock()
        mainHandler.post { showBlackOverlay(token) }
        if (appSettings.workMode.value == WorkMode.ROOT && appSettings.screenOffHardwareBacklight.value) {
            runCatching {
                backlightExecutor.execute { applyRootBacklightOff(token) }
            }.onFailure { err ->
                Timber.w(err, "Failed to schedule root backlight turn-off")
            }
        }
        return true
    }

    fun stop(reason: String = "user") {
        val wasActive = _isActive.value || overlayView != null
        sessionToken.incrementAndGet()
        _isActive.value = false
        doubleTapDetector.reset()
        mainHandler.removeCallbacksAndMessages(null)
        hideHintRunnable = null
        mainHandler.post { removeBlackOverlay() }
        releaseWakeLock()
        val needsRestore = synchronized(backlightLock) { backlightTurnedOff || savedBrightness != null }
        if (needsRestore) {
            runCatching {
                backlightExecutor.execute { applyRootBacklightRestore() }
            }.onFailure { err ->
                Timber.w(err, "Failed to schedule root backlight restore")
            }
        }
        if (wasActive || coordinator.state.value.screenOffAfkActive) {
            coordinator.onScreenOffAfkStopped(reason)
        }
    }

    @SuppressLint("WakelockTimeout")
    private fun acquireWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) return
            wakeLock = powerManager.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "MoonClicker:ScreenOffAfk",
            ).apply {
                setReferenceCounted(false)
                acquire()
            }
        }.onFailure { Timber.w(it, "Failed to acquire PARTIAL_WAKE_LOCK") }
    }

    private fun releaseWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) wakeLock?.release()
            wakeLock = null
        }.onFailure { err ->
            Timber.w(err, "Failed to release PARTIAL_WAKE_LOCK")
        }
    }

    private fun showBlackOverlay(token: Long) {
        if (token != sessionToken.get() || !_isActive.value) return
        if (overlayView != null) return
        val container = FrameLayout(context).apply {
            setBackgroundColor(Color.BLACK)
            keepScreenOn = true
        }
        val hint = TextView(context).apply {
            text = "熄屏挂机中 · 双击屏幕退出"
            setTextColor(0x66FFFFFF)
            textSize = 14f
            gravity = Gravity.CENTER
        }
        container.addView(
            hint,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        // 3 秒後淡出文字，達到純黑省電效果
        scheduleHideHint(hint, INITIAL_HINT_HIDE_DELAY_MS)

        container.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                if (doubleTapDetector.onTap()) {
                    stop(reason = "double_tap")
                } else {
                    hint.visibility = View.VISIBLE
                    scheduleHideHint(hint, TAP_HINT_HIDE_DELAY_MS)
                }
            }
            true
        }

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            type,
            WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.OPAQUE,
        ).apply {
            screenBrightness = 0.01f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        runCatching {
            windowManager.addView(container, params)
            overlayView = container
        }.onFailure {
            Timber.e(it, "Failed to attach ScreenOffAfk overlay")
            hideHintRunnable?.let { r -> mainHandler.removeCallbacks(r) }
            hideHintRunnable = null
            _isActive.value = false
            releaseWakeLock()
            coordinator.onScreenOffAfkStopped("attach_failed")
        }
    }

    private fun scheduleHideHint(hint: View, delayMs: Long) {
        hideHintRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { hint.visibility = View.GONE }
        hideHintRunnable = r
        mainHandler.postDelayed(r, delayMs)
    }

    private fun removeBlackOverlay() {
        hideHintRunnable?.let { mainHandler.removeCallbacks(it) }
        hideHintRunnable = null
        val v = overlayView ?: return
        overlayView = null
        runCatching {
            windowManager.removeView(v)
        }.onFailure { err ->
            Timber.w(err, "Failed to remove ScreenOffAfk overlay")
        }
    }

    private fun applyRootBacklightOff(token: Long) {
        synchronized(backlightLock) {
            if (token != sessionToken.get() || !_isActive.value) return
            val (code, out) = RootMoonClickerService.runSu("settings get system screen_brightness")
            if (code == 0) {
                savedBrightness = out.trim().toIntOrNull()
            }
            if (token != sessionToken.get() || !_isActive.value) {
                savedBrightness = null
                return
            }
            val (putCode, _) = RootMoonClickerService.runSu("settings put system screen_brightness 0")
            if (putCode == 0) {
                backlightTurnedOff = true
            } else {
                Timber.w("ScreenOffAfkManager: failed to set screen_brightness=0 (exit=%d)", putCode)
            }
        }
    }

    private fun applyRootBacklightRestore() {
        synchronized(backlightLock) {
            if (!backlightTurnedOff && savedBrightness == null) return
            val prev = resolveRestoreBrightness(savedBrightness)
            savedBrightness = null
            backlightTurnedOff = false
            val (putCode, _) = RootMoonClickerService.runSu("settings put system screen_brightness $prev")
            if (putCode != 0) {
                Timber.w("ScreenOffAfkManager: failed to restore screen_brightness=%d (exit=%d)", prev, putCode)
            }
        }
    }

    /**
     * 基于单调时钟的双击检测器，防止 NTP/手动壁钟回拨导致单次点击误退出熄屏挂机。
     */
    internal class DoubleTapDetector(
        private val windowMs: Long = DOUBLE_TAP_WINDOW_MS,
        private val nowNs: () -> Long = System::nanoTime,
    ) {
        private val lock = Any()
        private var lastTapNs: Long = 0L
        private var hasLastTap: Boolean = false

        fun onTap(): Boolean = synchronized(lock) {
            val now = nowNs()
            val safeWindowMs = windowMs.coerceAtLeast(1L)
            if (hasLastTap) {
                val elapsedMs = (now - lastTapNs) / 1_000_000L
                if (elapsedMs in 0L..safeWindowMs) {
                    hasLastTap = false
                    lastTapNs = 0L
                    return true
                }
            }
            lastTapNs = now
            hasLastTap = true
            false
        }

        fun reset() = synchronized(lock) {
            hasLastTap = false
            lastTapNs = 0L
        }
    }

    companion object {
        private const val DOUBLE_TAP_WINDOW_MS = 450L
        private const val INITIAL_HINT_HIDE_DELAY_MS = 3000L
        private const val TAP_HINT_HIDE_DELAY_MS = 1800L
        private const val DEFAULT_RESTORE_BRIGHTNESS = 128

        internal fun resolveRestoreBrightness(saved: Int?): Int =
            (saved ?: DEFAULT_RESTORE_BRIGHTNESS).coerceIn(1, 255)
    }
}
