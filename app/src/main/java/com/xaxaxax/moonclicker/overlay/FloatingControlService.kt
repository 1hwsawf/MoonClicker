package com.xaxaxax.moonclicker.overlay

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.workbench.captureScreenshot
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import kotlin.math.abs

/**
 * 腳本執行時的浮動控制條（悬浮控件）：
 * - 可拖曳、可折疊/展開
 * - 支援：啟動/暫停（恢復）、停止、截圖（同步存到 [FloatingScreenshotStore] 供電腦端 MCP 呼叫）、熄屏掛機
 */
@AndroidEntryPoint
class FloatingControlService : Service() {

    @Inject lateinit var scriptSession: ScriptSession
    @Inject lateinit var shizukuManager: ShizukuManager
    @Inject lateinit var screenshotStore: FloatingScreenshotStore
    @Inject lateinit var screenOffAfkManager: ScreenOffAfkManager

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private var rootView: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var playPauseBtn: TextView? = null
    private var stopBtn: TextView? = null
    private var screenshotBtn: TextView? = null
    private var afkBtn: TextView? = null
    private var buttonsContainer: LinearLayout? = null
    private var expanded = true
    private var isCapturing = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        ensureChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
        if (!Settings.canDrawOverlays(this)) {
            Timber.w("FloatingControlService started without overlay permission")
            stopSelf()
            return
        }
        createOverlay()
        observeSession()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HIDE) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        removeOverlay()
        scope.cancel()
        super.onDestroy()
    }

    private fun observeSession() {
        scope.launch {
            combine(
                scriptSession.isAnyRunning,
                scriptSession.isAnyPaused,
                screenOffAfkManager.isActive,
            ) { running, paused, afk -> Triple(running, paused, afk) }.collect { (running, paused, afk) ->
                playPauseBtn?.text = when {
                    !running -> "▶"
                    paused -> "▶"
                    else -> "⏸"
                }
                playPauseBtn?.setTextColor(
                    when {
                        !running -> Color.WHITE
                        paused -> 0xFF69F0AE.toInt()
                        else -> 0xFFFFD54F.toInt()
                    }
                )
                stopBtn?.visibility = if (running) View.VISIBLE else View.GONE
                afkBtn?.setTextColor(if (afk) 0xFF80D8FF.toInt() else Color.WHITE)
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createOverlay() {
        if (rootView != null) return

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(0xDD1E222B.toInt())
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0x55FFFFFF)
            }
        }

        // 拖曳/折疊手把
        val handle = makeButton("🌙") {
            expanded = !expanded
            buttonsContainer?.visibility = if (expanded) View.VISIBLE else View.GONE
        }

        val controls = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val playPause = makeButton("⏸") {
            if (scriptSession.isAnyRunning.value) {
                scriptSession.togglePauseAll()
            } else {
                scriptSession.restartLastScript()
            }
        }
        val stop = makeButton("⏹") {
            scriptSession.stopAll()
        }
        val shot = makeButton("📷") {
            captureForMcp()
        }
        val afk = makeButton("🌑") {
            val active = screenOffAfkManager.toggle()
            if (!active && !Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            }
        }

        playPauseBtn = playPause
        stopBtn = stop
        screenshotBtn = shot
        afkBtn = afk
        buttonsContainer = controls

        controls.addView(playPause)
        controls.addView(stop)
        controls.addView(shot)
        controls.addView(afk)
        container.addView(handle)
        container.addView(controls)

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = dp(16)
            y = dp(180)
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        handle.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    initialX = params.x
                    initialY = params.y
                    initialTouchX = event.rawX
                    initialTouchY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - initialTouchX).toInt()
                    val dy = (event.rawY - initialTouchY).toInt()
                    if (abs(dx) > 6 || abs(dy) > 6) moved = true
                    params.x = initialX + dx
                    params.y = initialY + dy
                    runCatching { windowManager.updateViewLayout(container, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        expanded = !expanded
                        controls.visibility = if (expanded) View.VISIBLE else View.GONE
                    }
                    true
                }
                else -> false
            }
        }

        runCatching {
            windowManager.addView(container, params)
            rootView = container
            layoutParams = params
        }.onFailure {
            Timber.e(it, "Failed to add FloatingControlService view")
            stopSelf()
        }
    }

    private fun makeButton(label: String, onClick: () -> Unit): TextView {
        return TextView(this).apply {
            text = label
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(6), dp(10), dp(6))
            setOnClickListener { onClick() }
        }
    }

    private fun captureForMcp() {
        // 防连点重入，避免并发截屏互相覆盖悬浮窗可见状态
        if (isCapturing) return
        isCapturing = true
        scope.launch {
            val view = rootView
            val displayId = scriptSession.activeDisplayId() ?: 0
            val result = try {
                // 截圖瞬間隱藏浮動列，避免遮擋目標畫面；finally 确保异常/取消时必定恢复可见
                view?.visibility = View.INVISIBLE
                delay(120L)
                withContext(Dispatchers.IO) {
                    shizukuManager.withService { svc ->
                        captureScreenshot(svc, displayId, maxEdge = 1920)
                    }.mapCatching { it.getOrThrow() }
                }
            } finally {
                view?.visibility = View.VISIBLE
                isCapturing = false
            }

            result.onSuccess { shot ->
                // 将 PNG 写盘与旧文件清理移至 IO 线程，防止阻塞主线程引发卡顿/ANR
                val saved = withContext(Dispatchers.IO) {
                    screenshotStore.record(displayId, shot)
                }
                Toast.makeText(
                    this@FloatingControlService,
                    "截图已保存 (${saved.width}x${saved.height})，可供电脑 MCP 调用",
                    Toast.LENGTH_SHORT,
                ).show()
            }.onFailure { err ->
                Timber.w(err, "Floating screenshot failed")
                Toast.makeText(
                    this@FloatingControlService,
                    "截图失败: ${err.message ?: "服务未连接"}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun removeOverlay() {
        val v = rootView ?: return
        rootView = null
        // 已在主线程时同步移除悬浮窗，避免 onDestroy 后异步 post 触发 WindowLeaked 异常
        if (Looper.myLooper() == Looper.getMainLooper()) {
            runCatching { windowManager.removeViewImmediate(v) }
        } else {
            mainHandler.post {
                runCatching { windowManager.removeViewImmediate(v) }
            }
        }
    }

    private fun dp(value: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics).toInt()

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL_ID) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        CHANNEL_ID,
                        "悬浮控制条",
                        NotificationManager.IMPORTANCE_LOW,
                    )
                )
            }
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("MoonClicker 悬浮控制已开启")
            .setContentText("支持启动/暂停、截图（供 MCP 调用）与熄屏挂机")
            .setOngoing(true)
            .build()

    companion object {
        private const val CHANNEL_ID = "moonclicker_floating_control"
        private const val NOTIFICATION_ID = 4102
        private const val ACTION_HIDE = "com.xq.moonclicker.action.HIDE_FLOATING_CONTROL"

        fun show(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            val intent = Intent(context, FloatingControlService::class.java)
            runCatching { ContextCompat.startForegroundService(context, intent) }
                .onFailure { Timber.w(it, "Could not start FloatingControlService") }
        }

        fun hide(context: Context) {
            runCatching { context.stopService(Intent(context, FloatingControlService::class.java)) }
        }
    }
}
