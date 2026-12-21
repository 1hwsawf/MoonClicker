package com.xaxaxax.moonclicker.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.script.ScriptStore
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.workbench.captureScreenshot
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
 * 脚本精灵风格悬浮控制球：
 * - 自定义矢量精灵球图标，支持自由拖动与松手自动贴边吸附、闲置半透明贴边
 * - 展开面板支持：启动/暂停、停止、一键切换脚本、熄屏挂机（不包含截屏按钮）
 * - 支持音量减快捷键快速停止正在运行的脚本（同时兼容 Shizuku / Root / 无障碍模式）
 * - 后台仍静默遵循设置页中的「自动定时截图」开关
 */
@AndroidEntryPoint
class FloatingControlService : Service() {

    @Inject lateinit var scriptSession: ScriptSession
    @Inject lateinit var scriptStore: ScriptStore
    @Inject lateinit var shizukuManager: ShizukuManager
    @Inject lateinit var screenshotStore: FloatingScreenshotStore
    @Inject lateinit var screenOffAfkManager: ScreenOffAfkManager
    @Inject lateinit var appSettings: AppSettings

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private var rootView: LinearLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null
    private var spriteOrb: SpriteOrbView? = null
    private var panelContainer: LinearLayout? = null
    private var scriptNameLabel: TextView? = null
    private var playPauseBtn: SpriteActionButton? = null
    private var stopBtn: SpriteActionButton? = null
    private var switchBtn: SpriteActionButton? = null
    private var afkBtn: SpriteActionButton? = null
    private var scriptListScroll: ScrollView? = null
    private var scriptListContainer: LinearLayout? = null

    private var expanded = false
    private var pickerVisible = false
    private var isCapturing = false
    private var autoShotJob: Job? = null
    private var dimRunnable: Runnable? = null
    private var selectedScriptId: String? = null
    private var lastVolumeStopMs: Long = 0L

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != VOLUME_CHANGED_ACTION) return
            val prev = intent.getIntExtra(EXTRA_PREV_VOLUME_STREAM_VALUE, -1)
            val curr = intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)
            if (prev >= 0 && curr >= 0 && curr < prev && scriptSession.isAnyRunning.value) {
                val now = System.currentTimeMillis()
                if (now - lastVolumeStopMs > 600L) {
                    lastVolumeStopMs = now
                    scriptSession.stopAll()
                    Toast.makeText(
                        this@FloatingControlService,
                        "音量减快捷键：已停止脚本",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
        }
    }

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
        registerVolumeReceiver()
        createOverlay()
        observeSession()
        observeAutoScreenshot()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_HIDE) {
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        cancelIdleDim()
        runCatching { unregisterReceiver(volumeReceiver) }
        removeOverlay()
        scope.cancel()
        super.onDestroy()
    }

    private fun registerVolumeReceiver() {
        val filter = IntentFilter(VOLUME_CHANGED_ACTION)
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                registerReceiver(volumeReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(volumeReceiver, filter)
            }
        }.onFailure { Timber.w(it, "Failed to register volume hotkey receiver") }
    }

    private fun observeSession() {
        scope.launch {
            combine(
                scriptSession.isAnyRunning,
                scriptSession.isAnyPaused,
                screenOffAfkManager.isActive,
                scriptStore.scripts,
            ) { running, paused, afk, scripts ->
                QuadState(running, paused, afk, scripts)
            }.collect { (running, paused, afk, scripts) ->
                // 默认选中第一个脚本或正在运行的脚本
                val runningScript = scriptSession.states.value.values.firstOrNull { it.isRunning }?.script
                if (runningScript != null) {
                    selectedScriptId = runningScript.id
                } else if (selectedScriptId == null || scripts.none { it.id == selectedScriptId }) {
                    selectedScriptId = scripts.firstOrNull()?.id
                }

                val activeName = runningScript?.name
                    ?: scripts.firstOrNull { it.id == selectedScriptId }?.name
                    ?: "未选择脚本"
                scriptNameLabel?.text = activeName

                spriteOrb?.setStatus(running = running, paused = paused)
                playPauseBtn?.setIconKind(
                    when {
                        !running -> ActionIcon.PLAY
                        paused -> ActionIcon.PLAY
                        else -> ActionIcon.PAUSE
                    },
                    tint = when {
                        !running -> Color.WHITE
                        paused -> 0xFF69F0AE.toInt()
                        else -> 0xFFFFD54F.toInt()
                    },
                )
                stopBtn?.visibility = if (running) View.VISIBLE else View.GONE
                afkBtn?.setIconKind(
                    ActionIcon.MOON,
                    tint = if (afk) 0xFF80D8FF.toInt() else Color.WHITE,
                )

                if (pickerVisible) {
                    rebuildScriptList(scripts)
                }
            }
        }
    }

    private fun observeAutoScreenshot() {
        scope.launch {
            combine(
                appSettings.autoScreenshotEnabled,
                appSettings.autoScreenshotIntervalSec,
            ) { enabled, sec -> enabled to sec }.collect { (enabled, sec) ->
                autoShotJob?.cancel()
                autoShotJob = null
                if (enabled) {
                    autoShotJob = scope.launch {
                        while (true) {
                            delay(sec * 1000L)
                            captureSilently()
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createOverlay() {
        if (rootView != null) return

        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.START
        }

        val topRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val orb = SpriteOrbView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(46), dp(46))
        }

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = GradientDrawable().apply {
                setColor(0xE8161C24.toInt())
                cornerRadius = dp(24).toFloat()
                setStroke(dp(1), 0x6600E5C3)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(6)
            }
        }

        val nameLabel = TextView(this).apply {
            text = "未选择脚本"
            setTextColor(0xFFCCFBF1.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            maxLines = 1
            ellipsize = TextUtils.TruncateAt.END
            maxWidth = dp(86)
            setPadding(dp(4), 0, dp(6), 0)
            setOnClickListener { toggleScriptPicker() }
        }

        val playPause = SpriteActionButton(this, ActionIcon.PLAY, Color.WHITE) {
            wakeOrb()
            if (scriptSession.isAnyRunning.value) {
                scriptSession.togglePauseAll()
            } else {
                startSelectedOrLast()
            }
        }
        val stop = SpriteActionButton(this, ActionIcon.STOP, 0xFFFF6E6E.toInt()) {
            wakeOrb()
            scriptSession.stopAll()
            Toast.makeText(this, "已停止脚本", Toast.LENGTH_SHORT).show()
        }
        val switcher = SpriteActionButton(this, ActionIcon.SWITCH_SCRIPT, 0xFF80F2D8.toInt()) {
            wakeOrb()
            toggleScriptPicker()
        }
        val afk = SpriteActionButton(this, ActionIcon.MOON, Color.WHITE) {
            wakeOrb()
            val active = screenOffAfkManager.toggle()
            if (!active && !Settings.canDrawOverlays(this)) {
                Toast.makeText(this, "请先授予悬浮窗权限", Toast.LENGTH_SHORT).show()
            }
        }

        panel.addView(nameLabel)
        panel.addView(playPause)
        panel.addView(stop)
        panel.addView(switcher)
        panel.addView(afk)

        topRow.addView(orb)
        topRow.addView(panel)

        // 可折叠的脚本切换列表
        val listContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }
        val listScroll = ScrollView(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(0xF0161C24.toInt())
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), 0x5500E5C3)
            }
            layoutParams = LinearLayout.LayoutParams(dp(200), LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(6)
            }
            addView(listContainer)
        }

        outer.addView(topRow)
        outer.addView(listScroll)

        spriteOrb = orb
        panelContainer = panel
        scriptNameLabel = nameLabel
        playPauseBtn = playPause
        stopBtn = stop
        switchBtn = switcher
        afkBtn = afk
        scriptListScroll = listScroll
        scriptListContainer = listContainer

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
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = 0
            y = dp(200)
        }

        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        orb.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    wakeOrb()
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
                    val maxY = (resources.displayMetrics.heightPixels - dp(80)).coerceAtLeast(0)
                    params.x = initialX + dx
                    params.y = (initialY + dy).coerceIn(dp(24), maxY)
                    runCatching { windowManager.updateViewLayout(outer, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        expanded = !expanded
                        panel.visibility = if (expanded) View.VISIBLE else View.GONE
                        if (!expanded) {
                            pickerVisible = false
                            listScroll.visibility = View.GONE
                        }
                        snapToEdge(outer, params)
                    } else {
                        snapToEdge(outer, params)
                    }
                    scheduleIdleDim()
                    true
                }
                else -> false
            }
        }

        runCatching {
            windowManager.addView(outer, params)
            rootView = outer
            layoutParams = params
            scheduleIdleDim()
        }.onFailure {
            Timber.e(it, "Failed to add FloatingControlService view")
            stopSelf()
        }
    }

    private fun snapToEdge(container: View, params: WindowManager.LayoutParams) {
        val screenWidth = resources.displayMetrics.widthPixels
        val viewWidth = container.width.takeIf { it > 0 } ?: dp(46)
        val centerX = params.x + viewWidth / 2
        val targetX = if (centerX < screenWidth / 2) 0 else (screenWidth - viewWidth).coerceAtLeast(0)
        val startX = params.x
        if (startX == targetX) return

        ValueAnimator.ofInt(startX, targetX).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (rootView !== container) return@addUpdateListener
                params.x = anim.animatedValue as Int
                runCatching { windowManager.updateViewLayout(container, params) }
            }
            start()
        }
    }

    private fun wakeOrb() {
        cancelIdleDim()
        rootView?.alpha = 1.0f
    }

    private fun scheduleIdleDim() {
        cancelIdleDim()
        if (expanded || pickerVisible) return
        val r = Runnable {
            if (!expanded && !pickerVisible) {
                rootView?.animate()?.alpha(0.62f)?.setDuration(300L)?.start()
            }
        }
        dimRunnable = r
        mainHandler.postDelayed(r, 2500L)
    }

    private fun cancelIdleDim() {
        dimRunnable?.let(mainHandler::removeCallbacks)
        dimRunnable = null
    }

    private fun toggleScriptPicker() {
        scriptStore.refresh()
        pickerVisible = !pickerVisible
        if (pickerVisible) {
            rebuildScriptList(scriptStore.scripts.value)
            scriptListScroll?.visibility = View.VISIBLE
            cancelIdleDim()
        } else {
            scriptListScroll?.visibility = View.GONE
            scheduleIdleDim()
        }
    }

    private fun rebuildScriptList(scripts: List<Script>) {
        val container = scriptListContainer ?: return
        container.removeAllViews()
        if (scripts.isEmpty()) {
            container.addView(
                TextView(this).apply {
                    text = "暂无可用脚本"
                    setTextColor(0xAAFFFFFF.toInt())
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(8), dp(8), dp(8), dp(8))
                }
            )
            return
        }
        scripts.forEach { script ->
            val isSelected = script.id == selectedScriptId
            val row = TextView(this).apply {
                text = if (isSelected) "● ${script.name}" else "○ ${script.name}"
                setTextColor(if (isSelected) 0xFF69F0AE.toInt() else Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
                maxLines = 1
                ellipsize = TextUtils.TruncateAt.END
                setPadding(dp(10), dp(8), dp(10), dp(8))
                setOnClickListener {
                    selectedScriptId = script.id
                    scriptNameLabel?.text = script.name
                    pickerVisible = false
                    scriptListScroll?.visibility = View.GONE
                    val wasRunning = scriptSession.isAnyRunning.value
                    if (wasRunning) {
                        scriptSession.stopAll()
                    }
                    scriptSession.start(script, scriptSession.defaultTargetFor(script))
                    Toast.makeText(
                        this@FloatingControlService,
                        "已切换并启动：${script.name}",
                        Toast.LENGTH_SHORT,
                    ).show()
                }
            }
            container.addView(row)
        }
    }

    private fun startSelectedOrLast() {
        scriptStore.refresh()
        val chosen = scriptStore.scripts.value.firstOrNull { it.id == selectedScriptId }
            ?: scriptStore.scripts.value.firstOrNull()
        if (chosen != null) {
            selectedScriptId = chosen.id
            scriptSession.start(chosen, scriptSession.defaultTargetFor(chosen))
        } else {
            scriptSession.restartLastScript()
        }
    }

    private fun captureSilently() {
        if (isCapturing) return
        isCapturing = true
        scope.launch {
            val displayId = scriptSession.activeDisplayId() ?: 0
            val result = try {
                withContext(Dispatchers.IO) {
                    shizukuManager.withService { svc ->
                        captureScreenshot(svc, displayId, maxEdge = 1920)
                    }.mapCatching { it.getOrThrow() }
                }
            } finally {
                isCapturing = false
            }
            result.onSuccess { shot ->
                withContext(Dispatchers.IO) {
                    screenshotStore.record(displayId, shot)
                }
            }.onFailure { err ->
                Timber.w(err, "Background auto-screenshot failed")
            }
        }
    }

    private fun removeOverlay() {
        val v = rootView ?: return
        rootView = null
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
                        "脚本精灵悬浮球",
                        NotificationManager.IMPORTANCE_LOW,
                    )
                )
            }
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("MoonClicker 悬浮球运行中")
            .setContentText("支持切换脚本、暂停停止、贴边吸附及音量减停止")
            .setOngoing(true)
            .build()

    private data class QuadState(
        val running: Boolean,
        val paused: Boolean,
        val afk: Boolean,
        val scripts: List<Script>,
    )

    private enum class ActionIcon { PLAY, PAUSE, STOP, SWITCH_SCRIPT, MOON }

    /** 脚本精灵风格渐变悬浮球（自定义矢量闪电星芒徽章，区分待机/运行/暂停状态）。 */
    private class SpriteOrbView(context: Context) : View(context) {
        private var isRunning = false
        private var isPaused = false

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            color = 0xCCFFFFFF.toInt()
        }
        private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
        }
        private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        fun setStatus(running: Boolean, paused: Boolean) {
            if (isRunning == running && isPaused == paused) return
            isRunning = running
            isPaused = paused
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val cx = w / 2f
            val cy = h / 2f
            val r = minOf(w, h) / 2f - 3f

            val (cStart, cEnd) = when {
                isRunning && isPaused -> 0xFF26A69A.toInt() to 0xFF00796B.toInt()
                isRunning -> 0xFFFFB300.toInt() to 0xFFE65100.toInt()
                else -> 0xFF00E5C3.toInt() to 0xFF00838F.toInt()
            }
            bgPaint.shader = LinearGradient(0f, 0f, w, h, cStart, cEnd, Shader.TileMode.CLAMP)
            canvas.drawCircle(cx, cy, r, bgPaint)

            ringPaint.strokeWidth = r * 0.11f
            canvas.drawCircle(cx, cy, r - ringPaint.strokeWidth / 2f, ringPaint)

            // 绘制精灵闪电+星芒徽章（脚本精灵风格）
            val s = r * 0.56f
            val bolt = Path().apply {
                moveTo(cx + s * 0.12f, cy - s)
                lineTo(cx - s * 0.58f, cy + s * 0.08f)
                lineTo(cx - s * 0.04f, cy + s * 0.08f)
                lineTo(cx - s * 0.18f, cy + s)
                lineTo(cx + s * 0.58f, cy - s * 0.12f)
                lineTo(cx + s * 0.04f, cy - s * 0.12f)
                close()
            }
            canvas.drawPath(bolt, glyphPaint)

            // 右上角状态微光点
            dotPaint.color = when {
                isRunning && !isPaused -> 0xFF76FF03.toInt()
                isRunning && isPaused -> 0xFFFFFF00.toInt()
                else -> 0xFFE0F7FA.toInt()
            }
            canvas.drawCircle(cx + r * 0.42f, cy - r * 0.42f, r * 0.15f, dotPaint)
        }
    }

    /** 展开控制条上的矢量图标按钮。 */
    private class SpriteActionButton(
        context: Context,
        private var kind: ActionIcon,
        private var tint: Int,
        onClick: () -> Unit,
    ) : View(context) {
        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = tint
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

        init {
            val size = TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, 34f, context.resources.displayMetrics
            ).toInt()
            layoutParams = LinearLayout.LayoutParams(size, size)
            setOnClickListener { onClick() }
        }

        fun setIconKind(newKind: ActionIcon, tint: Int) {
            this.kind = newKind
            this.tint = tint
            paint.color = tint
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) * 0.27f
            paint.color = tint
            when (kind) {
                ActionIcon.PLAY -> {
                    paint.style = Paint.Style.FILL
                    val p = Path().apply {
                        moveTo(cx - r * 0.65f, cy - r)
                        lineTo(cx + r * 0.95f, cy)
                        lineTo(cx - r * 0.65f, cy + r)
                        close()
                    }
                    canvas.drawPath(p, paint)
                }
                ActionIcon.PAUSE -> {
                    paint.style = Paint.Style.FILL
                    canvas.drawRoundRect(cx - r * 0.8f, cy - r, cx - r * 0.2f, cy + r, 3f, 3f, paint)
                    canvas.drawRoundRect(cx + r * 0.2f, cy - r, cx + r * 0.8f, cy + r, 3f, 3f, paint)
                }
                ActionIcon.STOP -> {
                    paint.style = Paint.Style.FILL
                    canvas.drawRoundRect(cx - r * 0.8f, cy - r * 0.8f, cx + r * 0.8f, cy + r * 0.8f, 4f, 4f, paint)
                }
                ActionIcon.SWITCH_SCRIPT -> {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = r * 0.28f
                    // 三条横线列表切换图标
                    canvas.drawLine(cx - r, cy - r * 0.65f, cx + r, cy - r * 0.65f, paint)
                    canvas.drawLine(cx - r, cy, cx + r * 0.6f, cy, paint)
                    canvas.drawLine(cx - r, cy + r * 0.65f, cx + r, cy + r * 0.65f, paint)
                }
                ActionIcon.MOON -> {
                    paint.style = Paint.Style.STROKE
                    paint.strokeWidth = r * 0.26f
                    canvas.drawCircle(cx, cy, r * 0.85f, paint)
                    paint.style = Paint.Style.FILL
                    canvas.drawCircle(cx + r * 0.25f, cy - r * 0.1f, r * 0.35f, paint)
                }
            }
        }
    }

    companion object {
        private const val CHANNEL_ID = "moonclicker_floating_control"
        private const val NOTIFICATION_ID = 4102
        private const val ACTION_HIDE = "com.xq.moonclicker.action.HIDE_FLOATING_CONTROL"
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"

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
