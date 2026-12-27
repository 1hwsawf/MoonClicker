package com.xaxaxax.moonclicker.backend

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.Rect
import android.os.Build
import android.os.Bundle
import com.xaxaxax.moonclicker.script.UnicodeTextInputHelper
import android.view.Display
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import com.xaxaxax.moonclicker.script.AppControlBridge
import com.xaxaxax.moonclicker.script.ForegroundAppInfo
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * MoonClicker 無障礙（輔助功能）服務：
 * 免 Root、免 Shizuku，直接在本機螢幕上執行點擊/滑動手勢、按鍵動作、擷取視窗樹與截圖（Android 11+）。
 */
class MoonClickerAccessibilityService : AccessibilityService() {

    // 专用后台单线程执行截屏回调，避免在主线程拷贝 HardwareBuffer 引发卡顿/ANR
    private val screenshotExecutor: ExecutorService = Executors.newSingleThreadExecutor { r ->
        Thread(r, "A11yScreenshotWorker").apply { isDaemon = true }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        wasEverConnected = true
        wasInterrupted = false
        _instanceFlow.value = this
        _lifecycleEventFlow.value = AccessibilityLifecycleEvent.Connected
        AppControlBridge.foregroundAppProvider = {
            val pkg = lastForegroundPackage
                ?: runCatching { rootInActiveWindow?.packageName?.toString() }.getOrNull().orEmpty()
            if (pkg.isBlank()) null else ForegroundAppInfo(
                packageName = pkg,
                activityName = lastForegroundActivity.orEmpty(),
                displayId = 0,
                source = "accessibility",
            )
        }
        Timber.i("MoonClickerAccessibilityService connected")
    }

    @Volatile
    private var lastForegroundPackage: String? = null

    @Volatile
    private var lastForegroundActivity: String? = null

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event?.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            val pkg = event.packageName?.toString()?.trim().orEmpty()
            val cls = event.className?.toString()?.trim().orEmpty()
            if (pkg.isNotEmpty() && AppControlBridge.isValidPackageName(pkg)) {
                lastForegroundPackage = pkg
                if (cls.isNotEmpty() && !cls.startsWith("android.widget.") && !cls.startsWith("android.view.")) {
                    lastForegroundActivity = if (cls.startsWith(".")) pkg + cls else cls
                }
            }
        }
    }

    override fun onKeyEvent(event: KeyEvent?): Boolean {
        if (event != null && event.keyCode == KeyEvent.KEYCODE_VOLUME_DOWN && event.action == KeyEvent.ACTION_DOWN) {
            val handled = runCatching { onVolumeDownStop?.invoke() == true }
                .onFailure { Timber.w(it, "MoonClickerAccessibilityService onVolumeDownStop callback failed") }
                .getOrDefault(false)
            if (handled) return true
        }
        return super.onKeyEvent(event)
    }

    override fun onInterrupt() {
        wasInterrupted = true
        _lifecycleEventFlow.value = AccessibilityLifecycleEvent.Interrupted
        Timber.w("MoonClickerAccessibilityService interrupted")
    }

    override fun onUnbind(intent: Intent?): Boolean {
        markDisconnected()
        Timber.w("MoonClickerAccessibilityService unbound by system")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        runCatching { markDisconnected() }
            .onFailure { Timber.w(it, "MoonClickerAccessibilityService markDisconnected failed on destroy") }
        // 服务销毁时立即关闭截屏线程池，防止后台线程泄漏
        runCatching { screenshotExecutor.shutdownNow() }
            .onFailure { Timber.w(it, "MoonClickerAccessibilityService screenshotExecutor shutdown failed") }
        Timber.i("MoonClickerAccessibilityService destroyed")
        super.onDestroy()
    }

    private fun markDisconnected() {
        if (_instanceFlow.value === this) {
            AppControlBridge.foregroundAppProvider = null
            lastForegroundPackage = null
            lastForegroundActivity = null
            _instanceFlow.value = null
            val now = System.currentTimeMillis()
            lastDisconnectedAtMs = now
            disconnectCount += 1
            _lifecycleEventFlow.value = AccessibilityLifecycleEvent.Disconnected(now)
            runCatching { onServiceDisconnected?.invoke() }
                .onFailure { Timber.w(it, "MoonClickerAccessibilityService onServiceDisconnected callback failed") }
        }
    }

    /** 依邏輯像素座標陣列 [x1, y1, x2, y2, ...] 執行點擊或滑動手勢。 */
    fun performGesturePath(points: IntArray, durationMs: Long): Boolean {
        if (points.size < 2) return false
        val safeDuration = durationMs.coerceIn(1L, 60_000L)
        val path = Path().apply {
            moveTo(points[0].toFloat(), points[1].toFloat())
            var i = 2
            while (i + 1 < points.size) {
                lineTo(points[i].toFloat(), points[i + 1].toFloat())
                i += 2
            }
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, safeDuration)
        val gesture = GestureDescription.Builder().addStroke(stroke).build()
        val latch = CountDownLatch(1)
        val ok = AtomicBoolean(false)
        val dispatched = dispatchGesture(
            gesture,
            object : GestureResultCallback() {
                override fun onCompleted(gestureDescription: GestureDescription?) {
                    ok.set(true)
                    latch.countDown()
                }

                override fun onCancelled(gestureDescription: GestureDescription?) {
                    ok.set(false)
                    latch.countDown()
                }
            },
            null,
        )
        if (!dispatched) return false
        latch.await((safeDuration + 1500L).coerceAtLeast(2000L), TimeUnit.MILLISECONDS)
        return ok.get()
    }

    fun performKeyAction(keyCode: Int): Boolean {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && keyCode == KeyEvent.KEYCODE_PASTE) {
            val focused = findFocusedEditableNode() ?: return false
            return runCatching { focused.performAction(AccessibilityNodeInfo.ACTION_PASTE) }.getOrDefault(false)
        }
        val action = when (keyCode) {
            KeyEvent.KEYCODE_BACK -> GLOBAL_ACTION_BACK
            KeyEvent.KEYCODE_HOME -> GLOBAL_ACTION_HOME
            KeyEvent.KEYCODE_APP_SWITCH -> GLOBAL_ACTION_RECENTS
            KeyEvent.KEYCODE_NOTIFICATION -> GLOBAL_ACTION_NOTIFICATIONS
            KeyEvent.KEYCODE_POWER -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                GLOBAL_ACTION_LOCK_SCREEN
            } else {
                GLOBAL_ACTION_POWER_DIALOG
            }
            else -> return false
        }
        return performGlobalAction(action)
    }

    /**
     * 透過無障礙 `ACTION_SET_TEXT` 向當前焦點輸入框直接寫入中文/Unicode/Emoji。
     * @return 成功寫入回傳 true；若當前無可編輯焦點節點回傳 false 讓上層降級剪貼簿貼上。
     */
    fun setFocusedInputText(text: String, clearFirst: Boolean): Boolean {
        val node = findFocusedEditableNode() ?: return false
        val isShowingHint = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            runCatching { node.isShowingHintText }.getOrDefault(false)
        } else {
            false
        }
        val finalText = UnicodeTextInputHelper.mergeTextForSetText(
            existingText = node.text?.toString(),
            isShowingHint = isShowingHint,
            incomingText = text,
            clearFirst = clearFirst,
        )
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, finalText)
        }
        return runCatching { node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args) }.getOrDefault(false)
    }

    private fun findFocusedEditableNode(): AccessibilityNodeInfo? {
        val direct = runCatching { findFocus(AccessibilityNodeInfo.FOCUS_INPUT) }.getOrNull()
        if (direct != null && direct.isEditable) return direct
        val root = rootInActiveWindow ?: return direct
        return findEditableFocusedRecursive(root, 0) ?: direct
    }

    private fun findEditableFocusedRecursive(node: AccessibilityNodeInfo, depth: Int): AccessibilityNodeInfo? {
        if (depth > 24) return null
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            val child = node.getChild(i) ?: continue
            val found = findEditableFocusedRecursive(child, depth + 1)
            if (found != null) return found
        }
        return null
    }

    /**
     * 透過 Android 11+ AccessibilityService.takeScreenshot 擷取本機實體螢幕。
     * 在后台线程完成 HardwareBuffer -> 软件 ARGB_8888 Bitmap 拷贝，并在超时/异常时安全回收，防止主线程 ANR 与 OOM。
     */
    fun captureScreenBitmap(): Bitmap? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return null
        if (screenshotExecutor.isShutdown) return null
        val latch = CountDownLatch(1)
        val ref = AtomicReference<Bitmap?>(null)
        val abandoned = AtomicBoolean(false)
        try {
            takeScreenshot(
                Display.DEFAULT_DISPLAY,
                screenshotExecutor,
                object : TakeScreenshotCallback {
                    override fun onSuccess(screenshot: ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        try {
                            // 若调用方已超时放弃，直接释放底层 buffer，不再分配软件 Bitmap
                            if (abandoned.get()) return
                            val hw = Bitmap.wrapHardwareBuffer(buffer, screenshot.colorSpace)
                            if (hw != null) {
                                val sw = try {
                                    hw.copy(Bitmap.Config.ARGB_8888, false)
                                } finally {
                                    if (!hw.isRecycled) hw.recycle()
                                }
                                if (sw != null) {
                                    ref.set(sw)
                                    // 二次检查：防止拷贝期间调用方超时导致 Bitmap 泄漏
                                    if (abandoned.get()) {
                                        ref.getAndSet(null)?.let { if (!it.isRecycled) it.recycle() }
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            Timber.w(t, "Failed to copy screenshot hardware buffer")
                        } finally {
                            buffer.close()
                            latch.countDown()
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Timber.w("Accessibility takeScreenshot failed with code=$errorCode")
                        latch.countDown()
                    }
                },
            )
            val completed = latch.await(2500L, TimeUnit.MILLISECONDS)
            if (!completed) {
                abandoned.set(true)
                ref.getAndSet(null)?.let { if (!it.isRecycled) it.recycle() }
                Timber.w("Accessibility takeScreenshot timed out")
                return null
            }
            return ref.getAndSet(null)
        } catch (t: Throwable) {
            abandoned.set(true)
            ref.getAndSet(null)?.let { if (!it.isRecycled) it.recycle() }
            if (t is InterruptedException) {
                Thread.currentThread().interrupt()
            }
            Timber.w(t, "Accessibility takeScreenshot threw")
            return null
        }
    }

    /** 輸出與 ViewTreeQuery 相容的 JSON 視窗樹，供 Lua ui.* 與 MCP view_tree 使用。 */
    fun dumpViewTreeJson(): String {
        val windowList = runCatching { windows }.getOrNull().orEmpty()
        if (windowList.isNotEmpty()) {
            val arr = JSONArray()
            for (w in windowList) {
                arr.put(serializeWindow(w))
            }
            return arr.toString()
        }
        val root = rootInActiveWindow ?: return "[]"
        val single = JSONObject().apply {
            put("type", "application")
            root.packageName?.let { put("package", it.toString()) }
            put("root", serializeNode(root, 0, intArrayOf(MAX_NODES)))
        }
        return JSONArray().put(single).toString()
    }

    private fun serializeWindow(window: AccessibilityWindowInfo): JSONObject {
        val root = window.root
        return JSONObject().apply {
            put("type", windowTypeName(window.type))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                window.title?.let { put("title", it.toString()) }
            }
            root?.packageName?.let { put("package", it.toString()) }
            root?.let { put("root", serializeNode(it, 0, intArrayOf(MAX_NODES))) }
        }
    }

    private fun serializeNode(node: AccessibilityNodeInfo, depth: Int, budget: IntArray): JSONObject {
        budget[0]--
        val bounds = Rect().also(node::getBoundsInScreen)
        val json = JSONObject().apply {
            node.className?.let { put("class", it.toString()) }
            node.text?.let { put("text", it.toString()) }
            node.viewIdResourceName?.let { put("id", it) }
            node.contentDescription?.let { put("desc", it.toString()) }
            put("x", bounds.left)
            put("y", bounds.top)
            put("w", bounds.width())
            put("h", bounds.height())
            put("cx", bounds.centerX())
            put("cy", bounds.centerY())
            put("clickable", node.isClickable)
            put("long_clickable", node.isLongClickable)
            put("checkable", node.isCheckable)
            put("checked", node.isChecked)
            put("enabled", node.isEnabled)
            put("focusable", node.isFocusable)
            put("focused", node.isFocused)
            put("selected", node.isSelected)
            put("scrollable", node.isScrollable)
            put("editable", node.isEditable)
            put("visible", node.isVisibleToUser)
        }
        val children = JSONArray()
        if (depth < MAX_DEPTH) {
            for (i in 0 until node.childCount) {
                if (budget[0] <= 0) break
                node.getChild(i)?.let { children.put(serializeNode(it, depth + 1, budget)) }
            }
        }
        json.put("children", children)
        return json
    }

    private fun windowTypeName(type: Int): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "input_method"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "accessibility_overlay"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "split_screen_divider"
        else -> "unknown"
    }

    companion object {
        private const val MAX_DEPTH = 48
        private const val MAX_NODES = 1500

        /** 按下音量减时的全局停止回调，返回 true 表示已拦截并停止脚本。 */
        @Volatile
        var onVolumeDownStop: (() -> Boolean)? = null

        /** 服务异常断连（onUnbind/onDestroy）时的全局回调，用于即时发送恢复提醒。 */
        @Volatile
        var onServiceDisconnected: (() -> Unit)? = null

        @Volatile
        var wasEverConnected: Boolean = false
            private set

        @Volatile
        var wasInterrupted: Boolean = false
            private set

        @Volatile
        var lastDisconnectedAtMs: Long? = null
            private set

        @Volatile
        var disconnectCount: Int = 0
            private set

        private val _lifecycleEventFlow =
            MutableStateFlow<AccessibilityLifecycleEvent>(AccessibilityLifecycleEvent.Idle)
        val lifecycleEventFlow: StateFlow<AccessibilityLifecycleEvent> = _lifecycleEventFlow.asStateFlow()

        private val _instanceFlow = MutableStateFlow<MoonClickerAccessibilityService?>(null)
        val instanceFlow: StateFlow<MoonClickerAccessibilityService?> = _instanceFlow.asStateFlow()
        val instance: MoonClickerAccessibilityService? get() = _instanceFlow.value
    }
}
