package com.xaxaxax.moonclicker.overlay

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.graphics.Typeface
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.backend.AccessibilityHealthMonitor
import com.xaxaxax.moonclicker.backend.MoonClickerAccessibilityService
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.script.ScriptStore
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.workbench.captureFrame
import com.xaxaxax.moonclicker.workbench.captureScreenshot
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import javax.inject.Inject
import java.io.ByteArrayOutputStream
import kotlin.math.abs

/**
 * 01 极简磨砂折叠胶囊悬浮窗：
 * - 收起态：极简暗色磨砂小胶囊（状态点 + 屏幕预览图标），不占屏、不主动拉流预览；
 * - 展开态：点击胶囊后展开，顶部支持多虚拟屏切换（屏1 | 屏2 | 屏3），中部实时预览所选虚拟屏画面，
 *   底部提供极简四键（运行 / 暂停 / 停止 / 隐藏，长按隐藏可彻底关闭悬浮窗）；
 * - 后台支持「画面静止自动截图」：按设置页的静止时间与静止阈值自动检测并保存，避免重复截屏；
 * - 严格避让底部导航栏区域，防止干扰三大金刚按键触控响应。
 */
@AndroidEntryPoint
class FloatingControlService : Service() {

    @Inject lateinit var scriptSession: ScriptSession
    @Inject lateinit var scriptStore: ScriptStore
    @Inject lateinit var shizukuManager: ShizukuManager
    @Inject lateinit var screenshotStore: FloatingScreenshotStore
    @Inject lateinit var appSettings: AppSettings
    @Inject lateinit var overlayCoordinator: OverlayMirrorCoordinator
    @Inject lateinit var logStore: PersistentLogStore
    @Inject lateinit var positionStore: FloatingPositionStore
    @Inject lateinit var skinStore: FloatingSkinStore
    @Inject lateinit var hudMetrics: FloatingHudMetrics

    private lateinit var logController: FloatingLogConsoleController
    private lateinit var paramFormController: FloatingParamFormController
    private val colorPickerController = FloatingColorPickerController(maxSamples = 8)
    private val cropController = FloatingRegionCropController()
    private val nodePickerController = FloatingNodePickerController()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainHandler = Handler(Looper.getMainLooper())

    private lateinit var windowManager: WindowManager
    private var rootView: FrameLayout? = null
    private var layoutParams: WindowManager.LayoutParams? = null

    // 收起态：极简磨砂胶囊
    private var collapsedCapsule: LinearLayout? = null
    private var collapsedStatusDot: View? = null
    private var collapsedTriggerIcon: MinimalVectorIconView? = null
    private var collapsedHudText: TextView? = null
    private var breathingAnimator: ValueAnimator? = null
    private var lastScriptActiveRunning: Boolean = false
    private var currentDockedEdge: DockEdge = DockEdge.LEFT

    // 展开态：多屏预览 / 实时日志 / 实时取色 + 四键极简卡片
    private var expandedCard: LinearLayout? = null
    private var modeTabsRow: LinearLayout? = null
    private var screenTabsScroll: HorizontalScrollView? = null
    private var screenTabsRow: LinearLayout? = null
    private var previewContainer: FrameLayout? = null
    private var previewImageView: ImageView? = null
    private var previewPlaceholder: TextView? = null
    private var colorPickerBar: LinearLayout? = null
    private var colorSwatchDot: View? = null
    private var colorStatusText: TextView? = null
    private var cropOverlayView: CropSelectionOverlayView? = null
    private var cropActionBar: LinearLayout? = null
    private var cropStatusText: TextView? = null
    private var nodeOverlayView: NodeHighlightOverlayView? = null
    private var nodeActionBar: LinearLayout? = null
    private var nodeStatusText: TextView? = null
    private var logPanel: LinearLayout? = null
    private var paramsPanel: LinearLayout? = null
    private var paramsListContainer: LinearLayout? = null
    private var paramsStatusText: TextView? = null
    private var logFilterBtn: TextView? = null
    private var logPauseBtn: TextView? = null
    private var logScrollView: ScrollView? = null
    private var logTextView: TextView? = null
    private var playBtn: MinimalActionButton? = null
    private var pauseBtn: MinimalActionButton? = null
    private var stopBtn: MinimalActionButton? = null
    private var hideBtn: MinimalActionButton? = null
    private var a11yRecoveryBanner: TextView? = null
    private var expandedHudBar: TextView? = null

    private var expanded = false
    private var panelMode: FloatingPanelMode = FloatingPanelMode.PREVIEW
    private var availableDisplayIds: List<Int> = emptyList()
    private var selectedDisplayId: Int = 0
    private var currentPreviewBitmap: Bitmap? = null
    private var currentPreviewLogicalW: Int = 0
    private var currentPreviewLogicalH: Int = 0

    private var previewJob: Job? = null
    private var logStreamJob: Job? = null
    private var autoShotJob: Job? = null
    private var hudTickJob: Job? = null
    private var hudLogJob: Job? = null
    private var dimRunnable: Runnable? = null
    private var selectedScriptId: String? = null
    private var lastVolumeStopMs: Long = 0L

    private val volumeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != VOLUME_CHANGED_ACTION) return
            val prev = intent.getIntExtra(EXTRA_PREV_VOLUME_STREAM_VALUE, -1)
            val curr = intent.getIntExtra(EXTRA_PREV_VOLUME_STREAM_VALUE, -1).let {
                intent.getIntExtra(EXTRA_VOLUME_STREAM_VALUE, -1)
            }
            if (prev >= 0 && curr >= 0 && curr < prev && scriptSession.isAnyRunning.value) {
                val now = System.currentTimeMillis()
                if (now - lastVolumeStopMs > 600L) {
                    lastVolumeStopMs = now
                    scriptSession.stopAll()
                    overlayCoordinator.onScriptPausedOrStopped("volume_hotkey_stop")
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
        logController = FloatingLogConsoleController(logStore)
        paramFormController = FloatingParamFormController(scriptStore.root, logStore)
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
        overlayCoordinator.onFloatingServiceStateChanged(running = true, expanded = false)
        observeSession()
        observeSkinConfig()
        observeCoordinatorState()
        observeStaticAutoScreenshot()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> {
                stopSelf()
                return START_NOT_STICKY
            }
            ACTION_RESET_POSITION -> {
                positionStore.resetAll()
                applyRememberedPosition(animate = false)
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 横竖屏切换或分屏尺寸变更时，按新方向独立恢复停靠坐标并贴边防遮挡
        mainHandler.post { applyRememberedPosition(animate = false) }
    }

    override fun onDestroy() {
        cancelIdleDim()
        stopBreathingIndicator()
        stopPreviewLoop()
        stopLogStreamLoop()
        autoShotJob?.cancel()
        stopHudLoop()
        runCatching { unregisterReceiver(volumeReceiver) }
        removeOverlay()
        overlayCoordinator.onFloatingServiceStateChanged(running = false, expanded = false)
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
            val a11yAlertFlow = combine(
                appSettings.workMode,
                MoonClickerAccessibilityService.instanceFlow,
            ) { mode, instance ->
                mode == WorkMode.ACCESSIBILITY && instance == null
            }
            combine(
                scriptSession.isAnyRunning,
                scriptSession.isAnyPaused,
                scriptStore.scripts,
                a11yAlertFlow,
            ) { running, paused, scripts, a11yDisconnected ->
                arrayOf<Any>(running, paused, scripts, a11yDisconnected)
            }.collect { arr ->
                val running = arr[0] as Boolean
                val paused = arr[1] as Boolean
                @Suppress("UNCHECKED_CAST")
                val scripts = arr[2] as List<com.xaxaxax.moonclicker.script.Script>
                val a11yDisconnected = arr[3] as Boolean

                val prevScriptId = selectedScriptId
                val runningScript = scriptSession.states.value.values.firstOrNull { it.isRunning }?.script
                if (runningScript != null) {
                    selectedScriptId = runningScript.id
                } else if (selectedScriptId == null || scripts.none { it.id == selectedScriptId }) {
                    selectedScriptId = scripts.firstOrNull()?.id
                }
                if (prevScriptId != selectedScriptId && expanded) {
                    if (panelMode == FloatingPanelMode.LOGS) refreshLogConsole()
                    if (panelMode == FloatingPanelMode.PARAMS) refreshParamsPanelView(reloadFromDisk = true)
                }

                hudMetrics.onScriptRunStateChanged(
                    running = running,
                    paused = paused,
                    runningScriptName = runningScript?.name,
                )
                if (skinStore.config.value.hudEnabled) {
                    refreshHudViews()
                }
                val activeRunning = running && !paused && !a11yDisconnected
                lastScriptActiveRunning = activeRunning
                val dotColor = when {
                    a11yDisconnected -> 0xFFEF4444.toInt()    // 无障碍断连：警示红
                    running && !paused -> skinStore.config.value.theme.runningDotColor
                    running && paused -> 0xFFFBBF24.toInt()   // 已暂停：琥珀黄
                    else -> 0xFF94A3B8.toInt()                // 空闲：柔和灰
                }
                (collapsedStatusDot?.background as? GradientDrawable)?.setColor(dotColor)
                updateBreathingIndicator(activeRunning)
                a11yRecoveryBanner?.visibility = if (a11yDisconnected) View.VISIBLE else View.GONE

                playBtn?.setActiveTint(if (!running || paused) 0xFF6EE7B7.toInt() else 0x88FFFFFF.toInt())
                pauseBtn?.setActiveTint(if (running && !paused) 0xFFFDE68A.toInt() else 0x88FFFFFF.toInt())
                stopBtn?.setActiveTint(if (running) 0xFFFCA5A5.toInt() else 0x66FFFFFF.toInt())
            }
        }
    }

    /**
     * 画面静止自动截图：按每秒采样一次缩略图，计算与上一帧的差异百分比。
     * 当差异 <= 设定阈值且连续静止达到设定秒数时，自动保存一次高清截图；
     * 画面重新变化后才会再次进入下一次静止计时，避免同一静止画面反复刷屏截图。
     */
    private fun observeSkinConfig() {
        scope.launch {
            skinStore.config.collect { cfg ->
                applySkinConfig(cfg)
            }
        }
    }

    private fun applySkinConfig(cfg: FloatingSkinConfig) {
        val theme = cfg.theme
        collapsedCapsule?.background = GradientDrawable().apply {
            setColor(theme.capsuleColor)
            cornerRadius = dp(theme.cornerRadiusDp).toFloat()
            setStroke(dp(1), theme.strokeColor)
        }
        collapsedTriggerIcon?.setTint(theme.iconTint)
        collapsedHudText?.setTextColor(theme.iconTint)
        expandedHudBar?.setTextColor(theme.iconTint)
        updateHudVisibility(cfg.hudEnabled)
        expandedCard?.background = GradientDrawable().apply {
            setColor(theme.cardColor)
            cornerRadius = dp((theme.cornerRadiusDp - 4).coerceAtLeast(12)).toFloat()
            setStroke(dp(1), theme.strokeColor)
        }
        if (lastScriptActiveRunning) {
            (collapsedStatusDot?.background as? GradientDrawable)?.setColor(theme.runningDotColor)
        }
        updateBreathingIndicator(lastScriptActiveRunning)
        if (expanded) {
            rootView?.alpha = FloatingSkinStore.computeActiveAlpha(cfg)
            rootView?.translationX = 0f
        } else {
            wakeCapsule()
            scheduleIdleDim()
        }
    }

    private fun updateBreathingIndicator(activeRunning: Boolean) {
        val dot = collapsedStatusDot ?: return
        val shouldBreathe = activeRunning && skinStore.config.value.breathingIndicatorEnabled
        if (!shouldBreathe) {
            stopBreathingIndicator()
            return
        }
        if (breathingAnimator?.isRunning == true) return
        stopBreathingIndicator()
        breathingAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 900L
            repeatMode = ValueAnimator.REVERSE
            repeatCount = ValueAnimator.INFINITE
            addUpdateListener { anim ->
                val v = anim.animatedValue as Float
                dot.alpha = 0.35f + 0.65f * v
                val scale = 0.92f + 0.32f * v
                dot.scaleX = scale
                dot.scaleY = scale
            }
            start()
        }
    }

    private fun stopBreathingIndicator() {
        breathingAnimator?.cancel()
        breathingAnimator = null
        collapsedStatusDot?.apply {
            alpha = 1f
            scaleX = 1f
            scaleY = 1f
        }
    }

    private fun updateHudVisibility(enabled: Boolean) {
        val vis = if (enabled) View.VISIBLE else View.GONE
        collapsedHudText?.visibility = vis
        expandedHudBar?.visibility = vis
        if (enabled) {
            startHudLoop()
            refreshHudViews()
        } else {
            stopHudLoop()
        }
    }

    private fun startHudLoop() {
        if (hudTickJob?.isActive != true) {
            hudTickJob = scope.launch {
                while (isActive) {
                    refreshHudViews()
                    delay(1_000L)
                }
            }
        }
        if (hudLogJob?.isActive != true) {
            hudLogJob = scope.launch {
                scriptSession.logLines.collect { logLine ->
                    if (hudMetrics.ingestLogLine(logLine.line)) {
                        refreshHudViews()
                    }
                }
            }
        }
    }

    private fun stopHudLoop() {
        hudTickJob?.cancel()
        hudTickJob = null
        hudLogJob?.cancel()
        hudLogJob = null
    }

    private fun refreshHudViews() {
        if (!skinStore.config.value.hudEnabled) return
        val snap = hudMetrics.snapshot()
        collapsedHudText?.text = snap.formatCompactCapsuleText()
        expandedHudBar?.text = snap.formatExpandedHudLine()
    }

    private fun observeCoordinatorState() {
        scope.launch {
            overlayCoordinator.state.collect { state ->
                if (state.floatingHiddenForFullscreen || state.screenOffAfkActive) {
                    if (expanded) setExpandedState(false)
                }
                rootView?.visibility = if (state.floatingHiddenForFullscreen) View.GONE else View.VISIBLE
            }
        }
    }

    private fun observeStaticAutoScreenshot() {
        scope.launch {
            combine(
                appSettings.autoScreenshotEnabled,
                appSettings.autoScreenshotIntervalSec,
                appSettings.autoScreenshotStaticThresholdPercent,
            ) { enabled, staticSec, thresholdPct ->
                Triple(enabled, staticSec, thresholdPct)
            }.collect { (enabled, staticSec, thresholdPct) ->
                autoShotJob?.cancel()
                autoShotJob = null
                if (!enabled) return@collect

                autoShotJob = scope.launch(Dispatchers.IO) {
                    var prevThumb: Bitmap? = null
                    var staticSinceMs = System.currentTimeMillis()
                    var capturedForCurrentStatic = false

                    try {
                        while (isActive) {
                            delay(STATIC_POLL_INTERVAL_MS)
                            val targetDisplay = resolvePreferredCaptureDisplayId()
                            val thumbRes = shizukuManager.withService { svc ->
                                captureFrame(svc, targetDisplay, maxEdge = 160)
                            }.getOrNull()
                            val currFrame = thumbRes?.getOrNull()
                            if (currFrame == null) {
                                continue
                            }
                            val currThumb = currFrame.bitmap
                            val now = System.currentTimeMillis()
                            val prev = prevThumb
                            if (prev == null) {
                                prevThumb = currThumb
                                staticSinceMs = now
                                capturedForCurrentStatic = false
                                continue
                            }

                            val diffPct = StaticFrameDetector.diffPercent(prev, currThumb)
                            if (diffPct <= thresholdPct.toFloat()) {
                                // 画面静止：累计静止时长
                                if (!capturedForCurrentStatic && (now - staticSinceMs) >= staticSec * 1000L) {
                                    capturedForCurrentStatic = true
                                    captureAndSaveFullShot(targetDisplay)
                                }
                                currThumb.recycle()
                            } else {
                                // 画面发生变化：重置静止计时器与参考帧
                                prev.recycle()
                                prevThumb = currThumb
                                staticSinceMs = now
                                capturedForCurrentStatic = false
                            }
                        }
                    } finally {
                        prevThumb?.recycle()
                    }
                }
            }
        }
    }

    private suspend fun resolvePreferredCaptureDisplayId(): Int {
        if (expanded && selectedDisplayId > 0) return selectedDisplayId
        val vds = shizukuManager.withService { svc ->
            svc.virtualDisplays?.toList().orEmpty()
        }.getOrNull().orEmpty()
        return vds.firstOrNull() ?: 0
    }

    private suspend fun captureAndSaveFullShot(displayId: Int) {
        val result = shizukuManager.withService { svc ->
            captureScreenshot(svc, displayId, maxEdge = 1280)
        }.getOrNull()
        val shot = result?.getOrNull() ?: return
        runCatching {
            screenshotStore.record(displayId, shot)
            Timber.i("Static auto-screenshot saved from display#%d (%dx%d)", displayId, shot.imageWidth, shot.imageHeight)
        }.onFailure {
            Timber.w(it, "Failed to save static auto-screenshot")
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun createOverlay() {
        if (rootView != null) return

        val container = FrameLayout(this)

        // ─── (A) 收起态：01 极简磨砂折叠胶囊 ───
        val capsule = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(8))
            background = GradientDrawable().apply {
                setColor(0xDC161D28.toInt())
                cornerRadius = dp(22).toFloat()
                setStroke(dp(1), 0x44E2E8F0)
            }
            elevation = dp(6).toFloat()
        }

        val statusDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(8)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF94A3B8.toInt())
            }
        }
        val previewTriggerIcon = MinimalVectorIconView(this, MinimalIcon.PREVIEW_SCREEN, 0xFFE2E8F0.toInt()).apply {
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18))
        }
        val capsuleHud = TextView(this).apply {
            text = "HUD"
            setTextColor(0xFFE2E8F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                marginStart = dp(6)
            }
        }
        capsule.addView(statusDot)
        capsule.addView(previewTriggerIcon)
        capsule.addView(capsuleHud)

        // ─── (B) 展开态：极简磨砂多屏预览卡片 ───
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            background = GradientDrawable().apply {
                setColor(0xE8141A24.toInt())
                cornerRadius = dp(18).toFloat()
                setStroke(dp(1), 0x4CE2E8F0)
            }
            elevation = dp(10).toFloat()
            layoutParams = FrameLayout.LayoutParams(dp(EXPANDED_CARD_WIDTH_DP), FrameLayout.LayoutParams.WRAP_CONTENT)
        }

        // 顶部：多虚拟屏切换标签（屏1 | 屏2 | 屏3）
        val tabsRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val tabsScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(8)
            }
            addView(tabsRow)
        }

        // 中部：虚拟屏幕实时画面预览区（圆角裁剪）
        val previewBox = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(210),
            ).apply {
                bottomMargin = dp(8)
            }
            background = GradientDrawable().apply {
                setColor(0xFF0B0F17.toInt())
                cornerRadius = dp(12).toFloat()
                setStroke(dp(1), 0x26FFFFFF)
            }
            clipToOutline = true
            outlineProvider = object : ViewOutlineProvider() {
                override fun getOutline(view: View, outline: Outline) {
                    outline.setRoundRect(0, 0, view.width, view.height, dp(12).toFloat())
                }
            }
        }
        val previewImg = ImageView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            scaleType = ImageView.ScaleType.FIT_CENTER
        }
        val placeholder = TextView(this).apply {
            text = "正在连接虚拟屏..."
            setTextColor(0xFF94A3B8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
        }
        val cropOverlay = CropSelectionOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }
        val nodeOverlay = NodeHighlightOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            )
            visibility = View.GONE
        }
        previewBox.addView(previewImg)
        previewBox.addView(cropOverlay)
        previewBox.addView(nodeOverlay)
        previewBox.addView(placeholder)

        // 底部：极简四键控制栏（运行 / 暂停 / 停止 / 隐藏）
        val controlBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(dp(4), dp(4), dp(4), dp(2))
            background = GradientDrawable().apply {
                setColor(0x33FFFFFF)
                cornerRadius = dp(14).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }

        val btnPlay = MinimalActionButton(this, MinimalIcon.PLAY, 0xFF6EE7B7.toInt()) {
            wakeCapsule()
            if (scriptSession.isAnyRunning.value) {
                if (scriptSession.isAnyPaused.value) {
                    scriptSession.togglePauseAll()
                }
            } else {
                startSelectedOrLast()
            }
        }
        val btnPause = MinimalActionButton(this, MinimalIcon.PAUSE, 0xFFFDE68A.toInt()) {
            wakeCapsule()
            if (scriptSession.isAnyRunning.value && !scriptSession.isAnyPaused.value) {
                scriptSession.togglePauseAll()
                overlayCoordinator.onScriptPausedOrStopped("floating_pause")
            } else if (!scriptSession.isAnyRunning.value) {
                Toast.makeText(this, "当前没有运行中的脚本", Toast.LENGTH_SHORT).show()
            }
        }
        val btnStop = MinimalActionButton(this, MinimalIcon.STOP, 0xFFFCA5A5.toInt()) {
            wakeCapsule()
            if (scriptSession.isAnyRunning.value) {
                scriptSession.stopAll()
                overlayCoordinator.onScriptPausedOrStopped("floating_stop")
                Toast.makeText(this, "已停止脚本", Toast.LENGTH_SHORT).show()
            }
        }
        val btnHide = MinimalActionButton(this, MinimalIcon.HIDE, 0xFFE2E8F0.toInt()) {
            // 单击收起预览回归极简胶囊
            setExpandedState(false)
        }.apply {
            setOnLongClickListener {
                // 长按彻底关闭悬浮窗
                Toast.makeText(this@FloatingControlService, "已隐藏悬浮窗（可在设置页重新开启）", Toast.LENGTH_SHORT).show()
                stopSelf()
                true
            }
        }

        val btnLp = LinearLayout.LayoutParams(0, dp(34), 1f)
        controlBar.addView(btnPlay, btnLp)
        controlBar.addView(btnPause, btnLp)
        controlBar.addView(btnStop, btnLp)
        controlBar.addView(btnHide, btnLp)

        // 模式切换栏（画面 / 日志 / 取色）
        val modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(6)
            }
        }
        modeTabsRow = modeRow
        card.addView(modeRow)
        card.addView(tabsScroll)
        val recoveryBanner = TextView(this).apply {
            text = "⚠ 无障碍已断连 · 点此恢复"
            setTextColor(0xFFFEF2F2.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            gravity = Gravity.CENTER
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(0xCCDC2626.toInt())
                cornerRadius = dp(10).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply {
                bottomMargin = dp(6)
            }
            visibility = View.GONE
            setOnClickListener {
                wakeCapsule()
                AccessibilityHealthMonitor.openAccessibilitySettings(this@FloatingControlService)
                Toast.makeText(
                    this@FloatingControlService,
                    "请先关闭再重新开启 MoonClicker 无障碍开关",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
        a11yRecoveryBanner = recoveryBanner

        // 取色器状态与操作栏（仅在取色模式显示）
        val swatchDot = View(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(14), dp(14)).apply {
                marginEnd = dp(6)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xFF334155.toInt())
                setStroke(dp(1), 0x88FFFFFF.toInt())
            }
        }
        val colorStatus = TextView(this).apply {
            text = "点画面取色 · 0点"
            setTextColor(0xFFE2E8F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val colorInfoRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4) }
            addView(swatchDot)
            addView(colorStatus)
        }
        val colorActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(buildMiniPill("复制Lua", 0xFF0EA5E9.toInt()) {
                wakeCapsule()
                val snippet = colorPickerController.buildLuaSnippet()
                if (snippet == null) {
                    Toast.makeText(this@FloatingControlService, "请先点击画面取色", Toast.LENGTH_SHORT).show()
                } else {
                    copyToClipboard("MoonClicker Color Lua", snippet)
                    Toast.makeText(this@FloatingControlService, "已复制 color.find 代码（${colorPickerController.samples.size}点）", Toast.LENGTH_SHORT).show()
                }
            })
            addView(buildMiniPill("撤销", 0x33FFFFFF) {
                wakeCapsule()
                colorPickerController.undoLast()
                updateColorPickerUi()
            })
            addView(buildMiniPill("清空", 0x33FFFFFF) {
                wakeCapsule()
                colorPickerController.clear()
                updateColorPickerUi()
            })
        }
        val colorBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(0xFF0F172A.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0x26FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            addView(colorInfoRow)
            addView(colorActionRow)
        }

        // 区域框选截图与模板裁剪操作栏（仅在框选模式显示）
        val cropStatus = TextView(this).apply {
            text = "在画面拖动框选区域 · 保存模板 PNG 与 ROI"
            setTextColor(0xFFE2E8F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4) }
        }
        val cropBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(buildMiniPill("保存模板", 0xFF10B981.toInt()) {
                wakeCapsule()
                saveCroppedTemplateFromPreview()
            })
            addView(buildMiniPill("复制ROI", 0xFF0EA5E9.toInt()) {
                wakeCapsule()
                val roiLua = cropController.formatRoiLuaTable()
                if (roiLua == null) {
                    Toast.makeText(this@FloatingControlService, "请先在画面拖动框选区域", Toast.LENGTH_SHORT).show()
                } else {
                    copyToClipboard("MoonClicker ROI", roiLua)
                    Toast.makeText(this@FloatingControlService, "已复制 ROI 表：$roiLua", Toast.LENGTH_SHORT).show()
                }
            })
            addView(buildMiniPill("复制Lua", 0x33FFFFFF) {
                wakeCapsule()
                val snippet = cropController.formatFindTemplateLuaSnippet()
                if (snippet == null) {
                    Toast.makeText(this@FloatingControlService, "请先在画面拖动框选区域", Toast.LENGTH_SHORT).show()
                } else {
                    copyToClipboard("MoonClicker Vision Lua", snippet)
                    Toast.makeText(this@FloatingControlService, "已复制 vision.find 代码", Toast.LENGTH_SHORT).show()
                }
            })
            addView(buildMiniPill("清空", 0x33FFFFFF) {
                wakeCapsule()
                cropController.clear()
                updateRegionCropUi()
            })
        }
        val cropBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(0xFF0F172A.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0x26FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            addView(cropStatus)
            addView(cropBtnRow)
        }

        // 无障碍节点树实时拾取器操作栏（仅在节点模式显示）
        val nodeStatus = TextView(this).apply {
            text = "点画面拾取节点 · 自动拉取无障碍树"
            setTextColor(0xFFE2E8F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            typeface = Typeface.MONOSPACE
            maxLines = 2
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(4) }
        }
        val nodeBtnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            addView(buildMiniPill("刷新树", 0x33FFFFFF) {
                wakeCapsule()
                refreshNodeTreeFromActiveSource(notifyUser = true)
            })
            addView(buildMiniPill("父节点", 0x33FFFFFF) {
                wakeCapsule()
                val parent = nodePickerController.selectParent()
                if (parent == null) {
                    Toast.makeText(this@FloatingControlService, "请先点击画面选中节点", Toast.LENGTH_SHORT).show()
                } else {
                    updateNodePickerUi()
                }
            })
            addView(buildMiniPill("复制node", 0xFF0EA5E9.toInt()) {
                wakeCapsule()
                val snippet = nodePickerController.buildNodeLuaSnippet(withClick = true)
                if (snippet == null) {
                    Toast.makeText(this@FloatingControlService, "请先点击画面选中节点", Toast.LENGTH_SHORT).show()
                } else {
                    copyToClipboard("MoonClicker Node Lua", snippet)
                    selectedScriptId?.let { sid ->
                        logStore.appendSystem(sid, "NODE_PICKER", "复制节点代码：${nodePickerController.selectedNode?.boundsText.orEmpty()}")
                    }
                    Toast.makeText(this@FloatingControlService, "已复制 node.* 链式代码", Toast.LENGTH_SHORT).show()
                }
            })
            addView(buildMiniPill("清空", 0x33FFFFFF) {
                wakeCapsule()
                nodePickerController.clear()
                updateNodePickerUi()
            })
        }
        val nodeBar = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(0xFF0F172A.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0x26FFFFFF)
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            addView(nodeStatus)
            addView(nodeBtnRow)
        }

        // 实时日志控制台面板（仅在日志模式显示）
        val filterBtn = buildMiniPill(logController.filter.label, 0x33FFFFFF) {
            wakeCapsule()
            val allFilters = FloatingLogFilter.entries
            val next = allFilters[(logController.filter.ordinal + 1) % allFilters.size]
            logController.setFilter(next)
            logFilterBtn?.text = next.label
            refreshLogConsole()
        }
        val pauseLogBtn = buildMiniPill("暂停", 0x33FFFFFF) {
            wakeCapsule()
            val paused = logController.toggleScrollPaused()
            logPauseBtn?.text = if (paused) "继续" else "暂停"
            refreshLogConsole()
        }
        val copyLogBtn = buildMiniPill("复制", 0x33FFFFFF) {
            wakeCapsule()
            val id = selectedScriptId
            if (id.isNullOrBlank()) {
                Toast.makeText(this@FloatingControlService, "暂无选中脚本", Toast.LENGTH_SHORT).show()
            } else {
                val scriptName = scriptStore.scripts.value.firstOrNull { it.id == id }?.name ?: id
                val text = logController.formatCopyText(scriptName, id)
                copyToClipboard("MoonClicker Script Logs", text)
                Toast.makeText(this@FloatingControlService, "已复制脚本日志", Toast.LENGTH_SHORT).show()
            }
        }
        val clearLogBtn = buildMiniPill("清空", 0x44EF4444) {
            wakeCapsule()
            val id = selectedScriptId
            if (!id.isNullOrBlank()) {
                scriptSession.clearLogs(id)
            }
            logController.clear(id)
            refreshLogConsole()
            Toast.makeText(this@FloatingControlService, "已清空持久日志", Toast.LENGTH_SHORT).show()
        }
        val logActionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }
            addView(filterBtn)
            addView(pauseLogBtn)
            addView(copyLogBtn)
            addView(clearLogBtn)
        }
        val logTv = TextView(this).apply {
            text = "暂无运行日志"
            setTextColor(0xFFE2E8F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(2).toFloat(), 1.0f)
        }
        val logScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(182),
            )
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(0xFF0B0F17.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0x26FFFFFF)
            }
            addView(logTv)
        }
        val logBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            addView(logActionRow)
            addView(logScroll)
        }

        val hudBar = TextView(this).apply {
            text = "FPS -- · 帧 -- · 识别 -- · 待机"
            setTextColor(0xFFE2E8F0.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            visibility = View.GONE
            setPadding(dp(8), dp(4), dp(8), dp(4))
            background = GradientDrawable().apply {
                setColor(0x330F172A)
                cornerRadius = dp(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }
        }
        card.addView(recoveryBanner)
        card.addView(hudBar)
        card.addView(previewBox)
        card.addView(colorBar)
        card.addView(cropBar)
        card.addView(nodeBar)
        val paramsStatus = TextView(this).apply {
            text = "即时调参（开关/数值/下拉）"
            setTextColor(0xFF94A3B8.toInt())
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }
        val paramsResetBtn = makeParamChip("重置") {
            wakeCapsule()
            val reverted = paramFormController.resetDraft()
            rebuildParamsFormRows()
            Toast.makeText(this, if (reverted > 0) "已重置 $reverted 项修改" else "无未保存修改", Toast.LENGTH_SHORT).show()
        }
        val paramsSaveBtn = makeParamChip("保存生效") {
            wakeCapsule()
            paramFormController.saveAll()
                .onSuccess { count ->
                    rebuildParamsFormRows()
                    val msg = if (count > 0) "已保存 $count 项参数并同步 KV" else "参数无变化"
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
                .onFailure { err ->
                    Toast.makeText(this, "保存失败: ${err.message}", Toast.LENGTH_SHORT).show()
                }
        }
        val paramsHeader = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(6) }
            addView(paramsStatus)
            addView(paramsResetBtn)
            addView(paramsSaveBtn)
        }
        val paramsRows = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        }
        val paramsScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(182),
            )
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(0xFF0B0F17.toInt())
                cornerRadius = dp(10).toFloat()
                setStroke(dp(1), 0x26FFFFFF)
            }
            addView(paramsRows)
        }
        val paramsBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { bottomMargin = dp(8) }
            addView(paramsHeader)
            addView(paramsScroll)
        }
        paramsPanel = paramsBox
        paramsListContainer = paramsRows
        paramsStatusText = paramsStatus

        card.addView(logBox)
        card.addView(paramsBox)
        card.addView(controlBar)

        container.addView(capsule)
        container.addView(card)

        collapsedCapsule = capsule
        collapsedStatusDot = statusDot
        collapsedTriggerIcon = previewTriggerIcon
        collapsedHudText = capsuleHud
        expandedHudBar = hudBar
        expandedCard = card
        screenTabsScroll = tabsScroll
        screenTabsRow = tabsRow
        previewContainer = previewBox
        previewImageView = previewImg
        previewPlaceholder = placeholder
        colorPickerBar = colorBar
        colorSwatchDot = swatchDot
        colorStatusText = colorStatus
        cropOverlayView = cropOverlay
        cropActionBar = cropBar
        cropStatusText = cropStatus
        nodeOverlayView = nodeOverlay
        nodeActionBar = nodeBar
        nodeStatusText = nodeStatus
        logPanel = logBox
        logFilterBtn = filterBtn
        logPauseBtn = pauseLogBtn
        logScrollView = logScroll
        logTextView = logTv
        playBtn = btnPlay
        pauseBtn = btnPause
        stopBtn = btnStop
        hideBtn = btnHide
        rebuildModeTabs()

        val type = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }
        // 不使用 FLAG_LAYOUT_IN_SCREEN，严格避让底部三大金刚导航栏，确保不拦截系统导航键触控
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            type,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            val orientation = currentOrientation()
            val (screenW, screenH) = currentScreenBounds()
            val resolved = positionStore.resolveTargetBounds(
                orientation = orientation,
                expanded = false,
                screenWidthPx = screenW,
                screenHeightPx = screenH,
                viewWidthPx = dp(56),
                viewHeightPx = dp(44),
                edgeMarginPx = dp(6),
                topInsetPx = dp(24),
                bottomInsetPx = dp(96),
            )
            currentDockedEdge = resolved.edge
            x = resolved.x
            y = resolved.y
        }

        attachDragAndTapHandler(capsule, container, params, toggleOnTap = true)
        attachPreviewInteractionHandler(previewBox, container, params)

        runCatching {
            windowManager.addView(container, params)
            rootView = container
            layoutParams = params
            applySkinConfig(skinStore.config.value)
            scheduleIdleDim()
        }.onFailure {
            Timber.e(it, "Failed to add FloatingControlService view")
            stopSelf()
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachDragAndTapHandler(
        target: View,
        container: View,
        params: WindowManager.LayoutParams,
        toggleOnTap: Boolean,
        onTap: ((Float, Float) -> Unit)? = null,
    ) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var moved = false

        target.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    wakeCapsule()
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
                    val maxX = (resources.displayMetrics.widthPixels - container.width.coerceAtLeast(dp(56))).coerceAtLeast(0)
                    val navSafeBottom = dp(96)
                    val maxY = (resources.displayMetrics.heightPixels - container.height.coerceAtLeast(dp(44)) - navSafeBottom)
                        .coerceAtLeast(dp(24))
                    params.x = (initialX + dx).coerceIn(0, maxX)
                    params.y = (initialY + dy).coerceIn(dp(24), maxY)
                    runCatching { windowManager.updateViewLayout(container, params) }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) {
                        if (toggleOnTap) {
                            setExpandedState(true)
                        } else {
                            onTap?.invoke(event.x, event.y)
                        }
                    } else if (!expanded) {
                        snapToEdge(container, params)
                    } else {
                        persistCurrentExpandedPosition(container, params)
                    }
                    scheduleIdleDim()
                    true
                }
                else -> false
            }
        }
    }

    private fun setExpandedState(expand: Boolean) {
        if (expanded == expand) return
        expanded = expand
        overlayCoordinator.onFloatingServiceStateChanged(running = true, expanded = expand)
        collapsedCapsule?.visibility = if (expand) View.GONE else View.VISIBLE
        expandedCard?.visibility = if (expand) View.VISIBLE else View.GONE

        val container = rootView
        val params = layoutParams
        if (container != null && params != null) {
            if (expand) {
                val (screenW, screenH) = currentScreenBounds()
                val cardW = dp(EXPANDED_CARD_WIDTH_DP)
                val cardH = container.height.takeIf { it > dp(120) } ?: dp(260)
                val resolved = positionStore.resolveTargetBounds(
                    orientation = currentOrientation(),
                    expanded = true,
                    screenWidthPx = screenW,
                    screenHeightPx = screenH,
                    viewWidthPx = cardW,
                    viewHeightPx = cardH,
                    edgeMarginPx = dp(8),
                    topInsetPx = dp(24),
                    bottomInsetPx = dp(96),
                )
                params.x = resolved.x
                params.y = resolved.y
                runCatching { windowManager.updateViewLayout(container, params) }
                wakeCapsule()
                applyPanelModeState()
            } else {
                stopPreviewLoop()
                stopLogStreamLoop()
                container.post { applyRememberedPosition(animate = true) }
                scheduleIdleDim()
            }
        }
    }

    /** 仅在展开态启动虚拟屏枚举与实时画面预览；收起后立刻停掉，零后台耗电。 */
    private fun startPreviewLoop() {
        stopPreviewLoop()
        previewPlaceholder?.visibility = View.VISIBLE
        previewPlaceholder?.text = "正在加载虚拟屏画面..."

        previewJob = scope.launch {
            while (isActive && expanded) {
                val ids = withContext(Dispatchers.IO) {
                    shizukuManager.withService { svc ->
                        svc.virtualDisplays?.toList().orEmpty()
                    }.getOrNull().orEmpty()
                }
                val displayList = if (ids.isNotEmpty()) ids else listOf(0)
                if (displayList != availableDisplayIds) {
                    availableDisplayIds = displayList
                    if (selectedDisplayId !in availableDisplayIds) {
                        selectedDisplayId = availableDisplayIds.first()
                    }
                    rebuildScreenTabs(ids.isNotEmpty())
                }

                val targetId = selectedDisplayId
                val captureStartMs = SystemClock.elapsedRealtime()
                val frame = withContext(Dispatchers.IO) {
                    shizukuManager.withService { svc ->
                        captureFrame(svc, targetId, maxEdge = 480)
                    }.getOrNull()?.getOrNull()
                }
                if (frame != null) {
                    val latencyMs = (SystemClock.elapsedRealtime() - captureStartMs).coerceAtLeast(0L)
                    hudMetrics.recordFrameCapture(latencyMs)
                    if (skinStore.config.value.hudEnabled) {
                        refreshHudViews()
                    }
                }
                if (!isActive || !expanded) {
                    frame?.bitmap?.recycle()
                    break
                }
                if (frame != null) {
                    val old = currentPreviewBitmap
                    currentPreviewBitmap = frame.bitmap
                    currentPreviewLogicalW = frame.width
                    currentPreviewLogicalH = frame.height
                    previewImageView?.setImageBitmap(frame.bitmap)
                    previewPlaceholder?.visibility = View.GONE
                    old?.recycle()
                } else if (currentPreviewBitmap == null) {
                    previewPlaceholder?.visibility = View.VISIBLE
                    previewPlaceholder?.text = if (ids.isEmpty()) "暂无虚拟屏（需开启主屏镜像）" else "等待屏#${availableDisplayIds.indexOf(targetId) + 1} 画面..."
                }
                delay(PREVIEW_REFRESH_MS)
            }
        }
    }

    private fun stopPreviewLoop() {
        previewJob?.cancel()
        previewJob = null
        previewImageView?.setImageBitmap(null)
        currentPreviewBitmap?.recycle()
        currentPreviewBitmap = null
        currentPreviewLogicalW = 0
        currentPreviewLogicalH = 0
    }

    private fun startLogStreamLoop() {
        stopLogStreamLoop()
        refreshLogConsole()
        logStreamJob = scope.launch {
            logStore.logUpdates.collect { updatedId ->
                if (!expanded || panelMode != FloatingPanelMode.LOGS) return@collect
                if (selectedScriptId == null || updatedId == selectedScriptId) {
                    refreshLogConsole()
                }
            }
        }
    }

    private fun stopLogStreamLoop() {
        logStreamJob?.cancel()
        logStreamJob = null
    }

    private fun refreshLogConsole() {
        val tv = logTextView ?: return
        val lines = logController.loadVisibleLines(selectedScriptId)
        tv.text = if (lines.isEmpty()) {
            val suffix = if (logController.filter == FloatingLogFilter.ALL) "" else "（${logController.filter.label}）"
            "暂无运行日志$suffix"
        } else {
            lines.joinToString("\n")
        }
        if (!logController.scrollPaused) {
            logScrollView?.post { logScrollView?.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun makeParamChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        setTextColor(0xFFE2E8F0.toInt())
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
        setPadding(dp(8), dp(4), dp(8), dp(4))
        background = GradientDrawable().apply {
            setColor(0x3338BDF8)
            cornerRadius = dp(8).toFloat()
        }
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT,
            LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginStart = dp(4) }
        setOnClickListener { onClick() }
    }

    private fun refreshParamsPanelView(reloadFromDisk: Boolean) {
        val sid = selectedScriptId ?: scriptStore.scripts.value.firstOrNull()?.id
        if (sid.isNullOrBlank()) {
            paramsStatusText?.text = "未选择脚本"
            paramsListContainer?.removeAllViews()
            return
        }
        if (reloadFromDisk || paramFormController.currentScriptId != sid) {
            paramFormController.load(sid)
        }
        rebuildParamsFormRows()
    }

    private fun rebuildParamsFormRows() {
        val container = paramsListContainer ?: return
        container.removeAllViews()
        val items = paramFormController.items
        val dirty = paramFormController.dirtyCount()
        paramsStatusText?.text = when {
            items.isEmpty() -> "当前脚本未声明 @var / ui.form 参数"
            dirty > 0 -> "共 ${items.size} 项 · 待保存 $dirty 项"
            else -> "共 ${items.size} 项 · 已同步"
        }
        if (items.isEmpty()) {
            val emptyTv = TextView(this).apply {
                text = "在 main.lua 中添加 -- @var 或 ui.form({...}) 后即可在此即时调参"
                setTextColor(0xFF64748B.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                setPadding(dp(4), dp(8), dp(4), dp(8))
            }
            container.addView(emptyTv)
            return
        }
        items.forEach { v ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(4), dp(4), dp(4), dp(4))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { bottomMargin = dp(4) }
            }
            val title = TextView(this).apply {
                text = v.label.ifBlank { v.name }
                setTextColor(0xFFE2E8F0.toInt())
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }
            row.addView(title)
            when (v.type) {
                com.xaxaxax.moonclicker.script.VarRuleType.BOOLEAN -> {
                    val on = v.value.equals("true", ignoreCase = true)
                    row.addView(makeParamChip(if (on) "开启" else "关闭") {
                        wakeCapsule()
                        paramFormController.toggleBoolean(v.name)
                        rebuildParamsFormRows()
                    })
                }
                com.xaxaxax.moonclicker.script.VarRuleType.NUMBER -> {
                    row.addView(makeParamChip("-") {
                        wakeCapsule()
                        paramFormController.stepNumber(v.name, -1)
                        rebuildParamsFormRows()
                    })
                    val valTv = TextView(this).apply {
                        text = v.value
                        setTextColor(0xFF38BDF8.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                        typeface = Typeface.MONOSPACE
                        setPadding(dp(6), 0, dp(6), 0)
                    }
                    row.addView(valTv)
                    row.addView(makeParamChip("+") {
                        wakeCapsule()
                        paramFormController.stepNumber(v.name, +1)
                        rebuildParamsFormRows()
                    })
                }
                com.xaxaxax.moonclicker.script.VarRuleType.SELECT -> {
                    row.addView(makeParamChip("${v.value} ▾") {
                        wakeCapsule()
                        paramFormController.cycleSelect(v.name)
                        rebuildParamsFormRows()
                    })
                }
                com.xaxaxax.moonclicker.script.VarRuleType.STRING -> {
                    val valTv = TextView(this).apply {
                        text = v.value.take(18)
                        setTextColor(0xFF94A3B8.toInt())
                        setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f)
                        maxLines = 1
                    }
                    row.addView(valTv)
                }
            }
            container.addView(row)
        }
    }

    private fun rebuildModeTabs() {
        val row = modeTabsRow ?: return
        row.removeAllViews()
        FloatingPanelMode.entries.forEach { mode ->
            val selected = mode == panelMode
            val tab = TextView(this).apply {
                text = mode.label
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(if (selected) 0xFF0F172A.toInt() else 0xFFCBD5E1.toInt())
                setPadding(dp(8), dp(4), dp(8), dp(4))
                background = GradientDrawable().apply {
                    setColor(if (selected) 0xFF38BDF8.toInt() else 0x26FFFFFF)
                    cornerRadius = dp(10).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (mode != FloatingPanelMode.entries.last()) marginEnd = dp(4)
                }
                setOnClickListener {
                    wakeCapsule()
                    if (panelMode != mode) {
                        panelMode = mode
                        rebuildModeTabs()
                        applyPanelModeState()
                    }
                }
            }
            row.addView(tab)
        }
    }

    private fun applyPanelModeState() {
        val showPreview = panelMode == FloatingPanelMode.PREVIEW ||
            panelMode == FloatingPanelMode.COLOR_PICKER ||
            panelMode == FloatingPanelMode.REGION_CROP ||
            panelMode == FloatingPanelMode.NODE_PICKER
        screenTabsScroll?.visibility = if (showPreview) View.VISIBLE else View.GONE
        previewContainer?.visibility = if (showPreview) View.VISIBLE else View.GONE
        colorPickerBar?.visibility = if (panelMode == FloatingPanelMode.COLOR_PICKER) View.VISIBLE else View.GONE
        cropOverlayView?.visibility = if (panelMode == FloatingPanelMode.REGION_CROP) View.VISIBLE else View.GONE
        cropActionBar?.visibility = if (panelMode == FloatingPanelMode.REGION_CROP) View.VISIBLE else View.GONE
        nodeOverlayView?.visibility = if (panelMode == FloatingPanelMode.NODE_PICKER) View.VISIBLE else View.GONE
        nodeActionBar?.visibility = if (panelMode == FloatingPanelMode.NODE_PICKER) View.VISIBLE else View.GONE
        logPanel?.visibility = if (panelMode == FloatingPanelMode.LOGS) View.VISIBLE else View.GONE
        paramsPanel?.visibility = if (panelMode == FloatingPanelMode.PARAMS) View.VISIBLE else View.GONE

        if (!expanded) return
        if (showPreview) {
            stopLogStreamLoop()
            if (previewJob == null) startPreviewLoop()
            if (panelMode == FloatingPanelMode.COLOR_PICKER) updateColorPickerUi()
            if (panelMode == FloatingPanelMode.REGION_CROP) updateRegionCropUi()
            if (panelMode == FloatingPanelMode.NODE_PICKER) {
                updateNodePickerUi()
                if (nodePickerController.nodeCount == 0) {
                    refreshNodeTreeFromActiveSource(notifyUser = false)
                }
            }
        } else if (panelMode == FloatingPanelMode.LOGS) {
            stopPreviewLoop()
            startLogStreamLoop()
        } else if (panelMode == FloatingPanelMode.PARAMS) {
            stopPreviewLoop()
            stopLogStreamLoop()
            refreshParamsPanelView(reloadFromDisk = true)
        }
    }

    private fun sampleColorAtPreviewPoint(touchX: Float, touchY: Float) {
        val bmp = currentPreviewBitmap
        val imgView = previewImageView
        if (bmp == null || bmp.isRecycled || imgView == null) {
            Toast.makeText(this, "等待画面加载后再取色", Toast.LENGTH_SHORT).show()
            return
        }
        val mapped = FloatingColorPickerController.mapFitCenterTouchToPixel(
            touchX = touchX,
            touchY = touchY,
            viewWidth = imgView.width,
            viewHeight = imgView.height,
            bitmapWidth = bmp.width,
            bitmapHeight = bmp.height,
            logicalFrameWidth = currentPreviewLogicalW.takeIf { it > 0 } ?: bmp.width,
            logicalFrameHeight = currentPreviewLogicalH.takeIf { it > 0 } ?: bmp.height,
        ) ?: return
        val (bmpCoord, frameCoord) = mapped
        val pixel = bmp.getPixel(bmpCoord.first, bmpCoord.second)
        val sample = colorPickerController.addSample(frameCoord.first, frameCoord.second, pixel)
        updateColorPickerUi()
        Toast.makeText(
            this,
            "已采点 (${sample.x},${sample.y}) ${sample.rgb.hex}",
            Toast.LENGTH_SHORT,
        ).show()
    }

    private fun updateColorPickerUi() {
        val last = colorPickerController.lastSample
        val count = colorPickerController.samples.size
        if (last == null) {
            (colorSwatchDot?.background as? GradientDrawable)?.setColor(0xFF334155.toInt())
            colorStatusText?.text = "点画面取色 · 0点"
        } else {
            val rgbColor = Color.rgb(last.rgb.r, last.rgb.g, last.rgb.b)
            (colorSwatchDot?.background as? GradientDrawable)?.setColor(rgbColor)
            colorStatusText?.text = "(${last.x},${last.y}) ${last.rgb.hex} · ${count}点"
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun attachPreviewInteractionHandler(
        target: View,
        container: View,
        params: WindowManager.LayoutParams,
    ) {
        var initialX = 0
        var initialY = 0
        var initialTouchX = 0f
        var initialTouchY = 0f
        var cropStartX = 0f
        var cropStartY = 0f
        var moved = false

        target.setOnTouchListener { _, event ->
            if (panelMode == FloatingPanelMode.REGION_CROP) {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        wakeCapsule()
                        cropStartX = event.x
                        cropStartY = event.y
                        true
                    }
                    MotionEvent.ACTION_MOVE, MotionEvent.ACTION_UP -> {
                        updateCropSelectionFromDrag(cropStartX, cropStartY, event.x, event.y)
                        if (event.action == MotionEvent.ACTION_UP) {
                            scheduleIdleDim()
                        }
                        true
                    }
                    else -> false
                }
            } else {
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        wakeCapsule()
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
                        val maxX = (resources.displayMetrics.widthPixels - container.width.coerceAtLeast(dp(56))).coerceAtLeast(0)
                        val navSafeBottom = dp(96)
                        val maxY = (resources.displayMetrics.heightPixels - container.height.coerceAtLeast(dp(44)) - navSafeBottom)
                            .coerceAtLeast(dp(24))
                        params.x = (initialX + dx).coerceIn(0, maxX)
                        params.y = (initialY + dy).coerceIn(dp(24), maxY)
                        runCatching { windowManager.updateViewLayout(container, params) }
                        true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            when (panelMode) {
                                FloatingPanelMode.COLOR_PICKER -> sampleColorAtPreviewPoint(event.x, event.y)
                                FloatingPanelMode.NODE_PICKER -> pickNodeAtPreviewPoint(event.x, event.y)
                                else -> Unit
                            }
                        } else {
                            persistCurrentExpandedPosition(container, params)
                        }
                        scheduleIdleDim()
                        true
                    }
                    else -> false
                }
            }
        }
    }

    private fun updateCropSelectionFromDrag(startX: Float, startY: Float, endX: Float, endY: Float) {
        val bmp = currentPreviewBitmap
        val imgView = previewImageView
        if (bmp == null || bmp.isRecycled || imgView == null) return
        val logicalW = currentPreviewLogicalW.takeIf { it > 0 } ?: bmp.width
        val logicalH = currentPreviewLogicalH.takeIf { it > 0 } ?: bmp.height
        cropController.updateDragSelection(
            startX = startX,
            startY = startY,
            endX = endX,
            endY = endY,
            viewWidth = imgView.width,
            viewHeight = imgView.height,
            bitmapWidth = bmp.width,
            bitmapHeight = bmp.height,
            logicalFrameWidth = logicalW,
            logicalFrameHeight = logicalH,
        )
        updateRegionCropUi()
    }

    private fun updateRegionCropUi() {
        val sel = cropController.selection
        cropOverlayView?.updateSelection(sel)
        cropStatusText?.text = if (sel == null) {
            "拖动画面框选模板区域 · 保存 PNG + ROI"
        } else {
            val savedSuffix = cropController.lastSavedTemplateName?.let { " · $it" }.orEmpty()
            "ROI (${sel.roi.x},${sel.roi.y}) ${sel.roi.w}×${sel.roi.h}$savedSuffix"
        }
    }

    private fun saveCroppedTemplateFromPreview() {
        val sel = cropController.selection
        if (sel == null) {
            Toast.makeText(this, "请先在画面拖动框选区域", Toast.LENGTH_SHORT).show()
            return
        }
        val scriptId = selectedScriptId ?: scriptStore.scripts.value.firstOrNull()?.id
        if (scriptId.isNullOrBlank()) {
            Toast.makeText(this, "请先创建或选中一个脚本后再保存模板", Toast.LENGTH_SHORT).show()
            return
        }
        val targetDisplay = selectedDisplayId
        val logicalW = currentPreviewLogicalW.takeIf { it > 0 } ?: currentPreviewBitmap?.width ?: 0
        val logicalH = currentPreviewLogicalH.takeIf { it > 0 } ?: currentPreviewBitmap?.height ?: 0
        val fallbackCopy = currentPreviewBitmap?.takeIf { !it.isRecycled }?.let { bmp ->
            runCatching { bmp.copy(Bitmap.Config.ARGB_8888, false) }.getOrNull()
        }

        scope.launch {
            val result = withContext(Dispatchers.IO) {
                val fullFrame = shizukuManager.withService { svc ->
                    captureFrame(svc, targetDisplay, maxEdge = 0)
                }.getOrNull()?.getOrNull()
                val sourceBmp = fullFrame?.bitmap ?: fallbackCopy
                val srcLogicalW = fullFrame?.width?.takeIf { it > 0 } ?: logicalW
                val srcLogicalH = fullFrame?.height?.takeIf { it > 0 } ?: logicalH
                try {
                    if (sourceBmp == null || sourceBmp.isRecycled) {
                        return@withContext Result.failure(IllegalStateException("当前画面尚未就绪，无法裁剪模板"))
                    }
                    val cropRect = FloatingRegionCropController.computeBitmapCropForLogicalRoi(
                        roi = sel.roi,
                        logicalFrameWidth = srcLogicalW.coerceAtLeast(1),
                        logicalFrameHeight = srcLogicalH.coerceAtLeast(1),
                        sourceBitmapWidth = sourceBmp.width,
                        sourceBitmapHeight = sourceBmp.height,
                    ) ?: return@withContext Result.failure(IllegalStateException("选区尺寸无效"))

                    val cropped = Bitmap.createBitmap(sourceBmp, cropRect.x, cropRect.y, cropRect.w, cropRect.h)
                    val pngBytes = try {
                        ByteArrayOutputStream().use { out ->
                            cropped.compress(Bitmap.CompressFormat.PNG, 100, out)
                            out.toByteArray()
                        }
                    } finally {
                        cropped.recycle()
                    }
                    val name = FloatingRegionCropController.nextTemplateFileName()
                    cropController.saveCroppedTemplate(
                        scriptsRoot = scriptStore.root,
                        scriptId = scriptId,
                        templateName = name,
                        pngBytes = pngBytes,
                        overwrite = false,
                    )
                } finally {
                    fullFrame?.bitmap?.recycle()
                    if (fallbackCopy != null && fallbackCopy !== fullFrame?.bitmap) {
                        fallbackCopy.recycle()
                    }
                }
            }
            result.onSuccess { info ->
                logStore.appendSystem(
                    scriptId,
                    "CROP_TEMPLATE",
                    "悬浮窗框选保存模板 ${info.relativePath}（ROI=${sel.roi.x},${sel.roi.y},${sel.roi.w},${sel.roi.h}，${info.sizeBytes}B）",
                )
                updateRegionCropUi()
                Toast.makeText(
                    this@FloatingControlService,
                    "已保存模板 ${info.relativePath}（含 ROI）",
                    Toast.LENGTH_SHORT,
                ).show()
            }.onFailure { err ->
                Toast.makeText(
                    this@FloatingControlService,
                    "保存模板失败：${err.message ?: "未知错误"}",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
    }

    private fun refreshNodeTreeFromActiveSource(
        notifyUser: Boolean,
        onLoaded: (() -> Unit)? = null,
    ) {
        val targetDisplay = selectedDisplayId
        scope.launch {
            val treeJson = withContext(Dispatchers.IO) {
                val a11y = MoonClickerAccessibilityService.instanceFlow.value
                if (targetDisplay == 0 && a11y != null) {
                    runCatching { a11y.dumpViewTreeJson() }.getOrNull()
                } else {
                    shizukuManager.withService { svc ->
                        svc.getViewTree(targetDisplay)
                    }.getOrNull() ?: a11y?.let { runCatching { it.dumpViewTreeJson() }.getOrNull() }
                }
            }
            if (treeJson.isNullOrBlank()) {
                nodeStatusText?.text = "无法读取节点树（请开启无障碍或 Shizuku）"
                if (notifyUser) {
                    Toast.makeText(this@FloatingControlService, "未获取到节点树，请检查无障碍服务或 Shizuku", Toast.LENGTH_SHORT).show()
                }
                return@launch
            }
            val count = nodePickerController.loadFromViewTreeJson(treeJson)
            updateNodePickerUi()
            if (notifyUser) {
                Toast.makeText(this@FloatingControlService, "已刷新无障碍节点树（共 $count 节点）", Toast.LENGTH_SHORT).show()
            }
            onLoaded?.invoke()
        }
    }

    private fun pickNodeAtPreviewPoint(touchX: Float, touchY: Float) {
        val bmp = currentPreviewBitmap
        val imgView = previewImageView
        if (bmp == null || bmp.isRecycled || imgView == null) {
            Toast.makeText(this, "等待画面加载后再拾取节点", Toast.LENGTH_SHORT).show()
            return
        }
        val logicalW = currentPreviewLogicalW.takeIf { it > 0 } ?: bmp.width
        val logicalH = currentPreviewLogicalH.takeIf { it > 0 } ?: bmp.height
        val mapped = FloatingColorPickerController.mapFitCenterTouchToPixel(
            touchX = touchX,
            touchY = touchY,
            viewWidth = imgView.width,
            viewHeight = imgView.height,
            bitmapWidth = bmp.width,
            bitmapHeight = bmp.height,
            logicalFrameWidth = logicalW,
            logicalFrameHeight = logicalH,
        ) ?: return
        val (_, frameCoord) = mapped
        val performPick = {
            val hit = nodePickerController.pickAt(frameCoord.first, frameCoord.second)
            updateNodePickerUi()
            if (hit == null) {
                Toast.makeText(this, "该坐标 (${frameCoord.first},${frameCoord.second}) 未命中节点，可点刷新树", Toast.LENGTH_SHORT).show()
            }
        }
        if (nodePickerController.nodeCount == 0) {
            refreshNodeTreeFromActiveSource(notifyUser = false, onLoaded = performPick)
        } else {
            performPick()
        }
    }

    private fun updateNodePickerUi() {
        val node = nodePickerController.selectedNode
        nodeStatusText?.text = nodePickerController.formatInspectSummary()
        val bmp = currentPreviewBitmap
        val imgView = previewImageView
        if (node == null || bmp == null || bmp.isRecycled || imgView == null) {
            nodeOverlayView?.updateHighlight(null, null)
            return
        }
        val logicalW = currentPreviewLogicalW.takeIf { it > 0 } ?: bmp.width
        val logicalH = currentPreviewLogicalH.takeIf { it > 0 } ?: bmp.height
        val rect = FloatingNodePickerController.mapNodeToViewRect(
            node = node,
            viewWidth = imgView.width,
            viewHeight = imgView.height,
            bitmapWidth = bmp.width,
            bitmapHeight = bmp.height,
            logicalFrameWidth = logicalW,
            logicalFrameHeight = logicalH,
        )
        nodeOverlayView?.updateHighlight(rect, node.shortClassName)
    }

    private fun buildMiniPill(label: String, bgColor: Int, onClick: () -> Unit): TextView =
        TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(0xFFF8FAFC.toInt())
            setPadding(dp(6), dp(4), dp(6), dp(4))
            background = GradientDrawable().apply {
                setColor(bgColor)
                cornerRadius = dp(8).toFloat()
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                marginEnd = dp(4)
            }
            setOnClickListener { onClick() }
        }

    private fun copyToClipboard(label: String, text: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
    }

    private fun rebuildScreenTabs(hasVirtualDisplays: Boolean) {
        val row = screenTabsRow ?: return
        row.removeAllViews()
        availableDisplayIds.forEachIndexed { index, displayId ->
            val selected = displayId == selectedDisplayId
            val label = if (hasVirtualDisplays) "屏${index + 1}" else "主屏"
            val tab = TextView(this).apply {
                text = label
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(if (selected) 0xFF0F172A.toInt() else 0xFFCBD5E1.toInt())
                setPadding(dp(10), dp(4), dp(10), dp(4))
                background = GradientDrawable().apply {
                    setColor(if (selected) 0xFFE2E8F0.toInt() else 0x26FFFFFF)
                    cornerRadius = dp(10).toFloat()
                }
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply {
                    marginEnd = dp(6)
                }
                setOnClickListener {
                    if (selectedDisplayId != displayId) {
                        selectedDisplayId = displayId
                        currentPreviewBitmap?.let {
                            previewImageView?.setImageBitmap(null)
                            it.recycle()
                            currentPreviewBitmap = null
                        }
                        previewPlaceholder?.visibility = View.VISIBLE
                        previewPlaceholder?.text = "切换至 ${label}..."
                        rebuildScreenTabs(hasVirtualDisplays)
                    }
                }
            }
            row.addView(tab)
        }
    }

    private fun currentScreenBounds(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels.coerceAtLeast(1) to dm.heightPixels.coerceAtLeast(1)
    }

    private fun currentOrientation(): ScreenOrientationBucket {
        val (w, h) = currentScreenBounds()
        return FloatingPositionStore.orientationFor(w, h)
    }

    private fun persistCurrentExpandedPosition(container: View, params: WindowManager.LayoutParams) {
        val (screenW, screenH) = currentScreenBounds()
        val viewW = container.width.takeIf { it > 0 } ?: dp(EXPANDED_CARD_WIDTH_DP)
        val viewH = container.height.takeIf { it > 0 } ?: dp(240)
        positionStore.saveExpandedPosition(
            orientation = currentOrientation(),
            xPx = params.x,
            yPx = params.y,
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            viewWidthPx = viewW,
            viewHeightPx = viewH,
            edgeMarginPx = dp(8),
            topInsetPx = dp(24),
            bottomInsetPx = dp(96),
        )
    }

    private fun applyRememberedPosition(animate: Boolean) {
        val container = rootView ?: return
        val params = layoutParams ?: return
        val (screenW, screenH) = currentScreenBounds()
        val viewW = container.width.takeIf { it > 0 } ?: if (expanded) dp(EXPANDED_CARD_WIDTH_DP) else dp(56)
        val viewH = container.height.takeIf { it > 0 } ?: if (expanded) dp(240) else dp(44)
        val resolved = positionStore.resolveTargetBounds(
            orientation = currentOrientation(),
            expanded = expanded,
            screenWidthPx = screenW,
            screenHeightPx = screenH,
            viewWidthPx = viewW,
            viewHeightPx = viewH,
            edgeMarginPx = if (expanded) dp(8) else dp(6),
            topInsetPx = dp(24),
            bottomInsetPx = dp(96),
        )
        currentDockedEdge = resolved.edge
        params.y = resolved.y
        if (!animate || params.x == resolved.x) {
            params.x = resolved.x
            runCatching { windowManager.updateViewLayout(container, params) }
            return
        }
        val startX = params.x
        ValueAnimator.ofInt(startX, resolved.x).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (rootView !== container) return@addUpdateListener
                params.x = anim.animatedValue as Int
                runCatching { windowManager.updateViewLayout(container, params) }
            }
            start()
        }
    }

    private fun snapToEdge(container: View, params: WindowManager.LayoutParams) {
        val (screenWidth, screenHeight) = currentScreenBounds()
        val viewWidth = container.width.takeIf { it > 0 } ?: dp(56)
        val viewHeight = container.height.takeIf { it > 0 } ?: dp(44)
        val edgeMargin = dp(6)
        val topInset = dp(24)
        val bottomInset = dp(96)
        val saved = positionStore.saveCollapsedPosition(
            orientation = currentOrientation(),
            xPx = params.x,
            yPx = params.y,
            screenWidthPx = screenWidth,
            screenHeightPx = screenHeight,
            viewWidthPx = viewWidth,
            viewHeightPx = viewHeight,
            edgeMarginPx = edgeMargin,
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
        )
        val resolved = FloatingPositionStore.computeBounds(
            position = saved,
            expanded = false,
            screenWidthPx = screenWidth,
            screenHeightPx = screenHeight,
            viewWidthPx = viewWidth,
            viewHeightPx = viewHeight,
            edgeMarginPx = edgeMargin,
            topInsetPx = topInset,
            bottomInsetPx = bottomInset,
        )
        currentDockedEdge = resolved.edge
        params.y = resolved.y
        val startX = params.x
        if (startX == resolved.x) {
            runCatching { windowManager.updateViewLayout(container, params) }
            return
        }

        ValueAnimator.ofInt(startX, resolved.x).apply {
            duration = 200L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                if (rootView !== container) return@addUpdateListener
                params.x = anim.animatedValue as Int
                runCatching { windowManager.updateViewLayout(container, params) }
            }
            start()
        }
    }

    private fun wakeCapsule() {
        cancelIdleDim()
        val activeAlpha = FloatingSkinStore.computeActiveAlpha(skinStore.config.value)
        rootView?.apply {
            alpha = activeAlpha
            animate().translationX(0f).setDuration(180L).start()
        }
    }

    private fun scheduleIdleDim() {
        cancelIdleDim()
        if (expanded) return
        val task = Runnable {
            if (!expanded) {
                val cfg = skinStore.config.value
                val targetAlpha = FloatingSkinStore.computeIdleAlpha(cfg)
                val targetTx = FloatingSkinStore.computeEdgePeekTranslationX(
                    config = cfg,
                    edge = currentDockedEdge,
                    viewWidthPx = rootView?.width?.takeIf { it > 0 } ?: dp(56),
                )
                rootView?.animate()
                    ?.alpha(targetAlpha)
                    ?.translationX(targetTx)
                    ?.setDuration(280L)
                    ?.start()
            }
        }
        dimRunnable = task
        mainHandler.postDelayed(task, 3500L)
    }

    private fun cancelIdleDim() {
        dimRunnable?.let { mainHandler.removeCallbacks(it) }
        dimRunnable = null
        rootView?.animate()?.cancel()
    }

    private fun startSelectedOrLast() {
        val scripts = scriptStore.scripts.value
        val target = scripts.firstOrNull { it.id == selectedScriptId } ?: scripts.firstOrNull()
        if (target == null) {
            Toast.makeText(this, "暂无可运行的脚本", Toast.LENGTH_SHORT).show()
            return
        }
        scriptSession.start(target, scriptSession.defaultTargetFor(target), triggerSource = com.xaxaxax.moonclicker.script.RunTriggerSource.FLOATING)
        Toast.makeText(this, "已启动：${target.name}", Toast.LENGTH_SHORT).show()
    }

    private fun removeOverlay() {
        rootView?.let { runCatching { windowManager.removeView(it) } }
        rootView = null
        layoutParams = null
    }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        val manager = getSystemService(NotificationManager::class.java)
        val channel = NotificationChannel(
            CHANNEL_ID,
            "悬浮控制胶囊",
            NotificationManager.IMPORTANCE_MIN,
        ).apply { setShowBadge(false) }
        manager.createNotificationChannel(channel)
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_foreground)
            .setContentTitle("MoonClicker 悬浮胶囊运行中")
            .setContentText("点击胶囊展开多虚拟屏预览与快捷控制")
            .setOngoing(true)
            .setSilent(true)
            .build()

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private enum class MinimalIcon {
        PREVIEW_SCREEN,
        PLAY,
        PAUSE,
        STOP,
        HIDE,
    }

    /** 极简矢量图标视图：无依赖外部资源，高分屏清晰锐利。 */
    private class MinimalVectorIconView(
        context: Context,
        private var kind: MinimalIcon,
        private var tint: Int,
    ) : View(context) {
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }

        fun setTint(color: Int) {
            tint = color
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            val s = minOf(w, h)
            val cx = w / 2f
            val cy = h / 2f
            val r = s * 0.34f
            strokePaint.color = tint
            strokePaint.strokeWidth = (s * 0.10f).coerceAtLeast(2f)
            fillPaint.color = tint

            when (kind) {
                MinimalIcon.PREVIEW_SCREEN -> {
                    val rect = RectF(cx - r * 1.15f, cy - r * 0.85f, cx + r * 1.15f, cy + r * 0.65f)
                    canvas.drawRoundRect(rect, s * 0.12f, s * 0.12f, strokePaint)
                    canvas.drawLine(cx - r * 0.55f, cy + r * 1.05f, cx + r * 0.55f, cy + r * 1.05f, strokePaint)
                }
                MinimalIcon.PLAY -> {
                    val path = Path().apply {
                        moveTo(cx - r * 0.65f, cy - r * 0.85f)
                        lineTo(cx + r * 0.90f, cy)
                        lineTo(cx - r * 0.65f, cy + r * 0.85f)
                        close()
                    }
                    canvas.drawPath(path, fillPaint)
                }
                MinimalIcon.PAUSE -> {
                    val barW = r * 0.42f
                    canvas.drawRoundRect(cx - r * 0.72f, cy - r * 0.82f, cx - r * 0.72f + barW, cy + r * 0.82f, 2f, 2f, fillPaint)
                    canvas.drawRoundRect(cx + r * 0.72f - barW, cy - r * 0.82f, cx + r * 0.72f, cy + r * 0.82f, 2f, 2f, fillPaint)
                }
                MinimalIcon.STOP -> {
                    canvas.drawRoundRect(cx - r * 0.72f, cy - r * 0.72f, cx + r * 0.72f, cy + r * 0.72f, 3f, 3f, fillPaint)
                }
                MinimalIcon.HIDE -> {
                    val eye = RectF(cx - r * 1.15f, cy - r * 0.65f, cx + r * 1.15f, cy + r * 0.65f)
                    canvas.drawArc(eye, 0f, 360f, false, strokePaint)
                    canvas.drawCircle(cx, cy, r * 0.28f, fillPaint)
                    canvas.drawLine(cx - r * 1.05f, cy + r * 0.85f, cx + r * 1.05f, cy - r * 0.85f, strokePaint)
                }
            }
        }
    }

    private class MinimalActionButton(
        context: Context,
        kind: MinimalIcon,
        tint: Int,
        onClick: () -> Unit,
    ) : FrameLayout(context) {
        private val iconView = MinimalVectorIconView(context, kind, tint)

        init {
            val d = context.resources.displayMetrics.density
            addView(
                iconView,
                LayoutParams((20 * d).toInt(), (20 * d).toInt(), Gravity.CENTER),
            )
            setOnClickListener { onClick() }
        }

        fun setActiveTint(color: Int) {
            iconView.setTint(color)
        }
    }

    /** 悬浮窗预览区上的区域框选遮罩视图（暗化选区外区域 + 青色高亮边框）。 */
    private class CropSelectionOverlayView(context: Context) : View(context) {
        private var selection: FloatingCropSelection? = null
        private val scrimPaint = Paint().apply {
            color = 0x77000000
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF38BDF8.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2f * context.resources.displayMetrics.density
        }
        private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF7DD3FC.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 3f * context.resources.displayMetrics.density
            strokeCap = Paint.Cap.ROUND
        }

        fun updateSelection(next: FloatingCropSelection?) {
            selection = next
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val sel = selection ?: return
            val l = sel.viewLeft.coerceIn(0f, width.toFloat())
            val t = sel.viewTop.coerceIn(0f, height.toFloat())
            val r = sel.viewRight.coerceIn(l, width.toFloat())
            val b = sel.viewBottom.coerceIn(t, height.toFloat())

            // 四周暗化遮罩
            canvas.drawRect(0f, 0f, width.toFloat(), t, scrimPaint)
            canvas.drawRect(0f, b, width.toFloat(), height.toFloat(), scrimPaint)
            canvas.drawRect(0f, t, l, b, scrimPaint)
            canvas.drawRect(r, t, width.toFloat(), b, scrimPaint)

            // 选区青色边框与四角标线
            canvas.drawRect(l, t, r, b, borderPaint)
            val tick = minOf(12f * resources.displayMetrics.density, (r - l) / 3f, (b - t) / 3f)
            if (tick > 2f) {
                canvas.drawLine(l, t, l + tick, t, cornerPaint)
                canvas.drawLine(l, t, l, t + tick, cornerPaint)
                canvas.drawLine(r, t, r - tick, t, cornerPaint)
                canvas.drawLine(r, t, r, t + tick, cornerPaint)
                canvas.drawLine(l, b, l + tick, b, cornerPaint)
                canvas.drawLine(l, b, l, b - tick, cornerPaint)
                canvas.drawLine(r, b, r - tick, b, cornerPaint)
                canvas.drawLine(r, b, r, b - tick, cornerPaint)
            }
        }
    }

    /** 悬浮窗预览区上的无障碍节点高亮视图（高亮命中元素边框与类名徽标）。 */
    private class NodeHighlightOverlayView(context: Context) : View(context) {
        private var rect: FloatArray? = null
        private var label: String? = null
        private val density = context.resources.displayMetrics.density
        private val fillPaint = Paint().apply {
            color = 0x33F59E0B
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF59E0B.toInt()
            style = Paint.Style.STROKE
            strokeWidth = 2f * density
        }
        private val tagBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xDDF59E0B.toInt()
            style = Paint.Style.FILL
        }
        private val tagTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFF0F172A.toInt()
            textSize = 9f * density
            typeface = Typeface.MONOSPACE
        }

        fun updateHighlight(nextRect: FloatArray?, nextLabel: String?) {
            rect = nextRect
            label = nextLabel
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val r = rect ?: return
            if (r.size < 4) return
            canvas.drawRect(r[0], r[1], r[2], r[3], fillPaint)
            canvas.drawRect(r[0], r[1], r[2], r[3], borderPaint)
            val tag = label?.takeIf { it.isNotBlank() } ?: return
            val tw = tagTextPaint.measureText(tag)
            val th = 12f * density
            val pad = 3f * density
            val tagTop = (r[1] - th - pad).coerceAtLeast(0f)
            val tagLeft = r[0].coerceIn(0f, (width - tw - pad * 2).coerceAtLeast(0f))
            canvas.drawRoundRect(
                tagLeft,
                tagTop,
                tagLeft + tw + pad * 2,
                tagTop + th + pad,
                3f * density,
                3f * density,
                tagBgPaint,
            )
            canvas.drawText(tag, tagLeft + pad, tagTop + th - 1f * density, tagTextPaint)
        }
    }

    companion object {
        private const val CHANNEL_ID = "floating_control_channel"
        private const val NOTIFICATION_ID = 2008
        private const val ACTION_SHOW = "com.xq.moonclicker.action.SHOW_FLOATING"
        private const val ACTION_HIDE = "com.xq.moonclicker.action.HIDE_FLOATING"
        private const val ACTION_RESET_POSITION = "com.xq.moonclicker.action.RESET_FLOATING_POSITION"
        private const val VOLUME_CHANGED_ACTION = "android.media.VOLUME_CHANGED_ACTION"
        private const val EXTRA_VOLUME_STREAM_VALUE = "android.media.EXTRA_VOLUME_STREAM_VALUE"
        private const val EXTRA_PREV_VOLUME_STREAM_VALUE = "android.media.EXTRA_PREV_VOLUME_STREAM_VALUE"
        private const val EXPANDED_CARD_WIDTH_DP = 236
        private const val PREVIEW_REFRESH_MS = 750L
        private const val STATIC_POLL_INTERVAL_MS = 1000L

        fun show(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            val intent = Intent(context, FloatingControlService::class.java).setAction(ACTION_SHOW)
            ContextCompat.startForegroundService(context, intent)
        }

        fun hide(context: Context) {
            context.stopService(Intent(context, FloatingControlService::class.java))
        }

        fun resetPosition(context: Context) {
            if (!Settings.canDrawOverlays(context)) return
            val intent = Intent(context, FloatingControlService::class.java).setAction(ACTION_RESET_POSITION)
            runCatching { context.startService(intent) }
        }
    }
}
