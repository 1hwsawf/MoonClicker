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

    /** 單調遞增會話令牌，防止快速 start() -> stop() 期間延遲排隊的 addView 寫入殘留遮罩。 */
    private val sessionToken = AtomicLong(0L)

    private var overlayView: View? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var savedBrightness: Int? = null
    private var lastTapMs: Long = 0L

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
        _isActive.value = true
        acquireWakeLock()
        mainHandler.post { showBlackOverlay(token) }
        if (appSettings.workMode.value == WorkMode.ROOT && appSettings.screenOffHardwareBacklight.value) {
            Thread { applyRootBacklight(off = true) }.start()
        }
        return true
    }

    fun stop(reason: String = "user") {
        val wasActive = _isActive.value || overlayView != null
        sessionToken.incrementAndGet()
        _isActive.value = false
        mainHandler.removeCallbacksAndMessages(null)
        mainHandler.post { removeBlackOverlay() }
        releaseWakeLock()
        if (savedBrightness != null) {
            Thread { applyRootBacklight(off = false) }.start()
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
        mainHandler.postDelayed({ hint.visibility = View.GONE }, 3000L)

        container.setOnTouchListener { _, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                val now = System.currentTimeMillis()
                if (now - lastTapMs <= 450L) {
                    lastTapMs = 0L
                    stop(reason = "double_tap")
                } else {
                    lastTapMs = now
                    hint.visibility = View.VISIBLE
                    mainHandler.removeCallbacksAndMessages(hint)
                    mainHandler.postDelayed({ hint.visibility = View.GONE }, 1800L)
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
            _isActive.value = false
            releaseWakeLock()
            coordinator.onScreenOffAfkStopped("attach_failed")
        }
    }

    private fun removeBlackOverlay() {
        val v = overlayView ?: return
        overlayView = null
        runCatching { windowManager.removeView(v) }
    }

    private fun applyRootBacklight(off: Boolean) {
        if (off) {
            val (code, out) = RootMoonClickerService.runSu("settings get system screen_brightness")
            if (code == 0) {
                savedBrightness = out.trim().toIntOrNull()
            }
            RootMoonClickerService.runSu("settings put system screen_brightness 0")
        } else {
            val prev = savedBrightness ?: 128
            savedBrightness = null
            RootMoonClickerService.runSu("settings put system screen_brightness $prev")
        }
    }
}
