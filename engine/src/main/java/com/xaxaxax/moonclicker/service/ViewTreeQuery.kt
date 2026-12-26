package com.xaxaxax.moonclicker.service

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.UiAutomation
import android.app.UiAutomationConnection
import android.app.UiAutomationHidden
import android.graphics.Rect
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import androidx.annotation.RequiresApi
import dev.rikka.tools.refine.Refine
import org.json.JSONArray
import org.json.JSONObject
import timber.log.Timber

/**
 * 顯示器上的視窗與節點樹（#199），以這個行程（shell）自建的 UiAutomation 取得，見
 * `docs/research/view-tree-on-virtual-display.md`。
 *
 * 系統同時只允許一個 UiAutomation，所以只在有人查詢時註冊，閒置 [IDLE_RELEASE_MS] 後釋放，
 * 把位置讓給 instrumentation 測試或 `uiautomator`。註冊帶 `FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES`，
 * 不停用使用者的無障礙服務。
 */
class ViewTreeQuery {
    private var handlerThread: HandlerThread? = null
    private var handlerInstance: Handler? = null
    private var automation: UiAutomation? = null
    private val release = Runnable { close() }

    private fun ensureHandler(): Handler {
        handlerInstance?.let { return it }
        val thread = HandlerThread("ViewTreeQuery").apply { start() }
        handlerThread = thread
        return Handler(thread.looper).also { handlerInstance = it }
    }

    /**
     * [displayId] 上的視窗，最上層的在前，JSON 陣列。欄位見 `docs/lua-api.md` 的 `ui`。
     *
     * @throws UnsupportedOperationException API 30 以下：`getWindowsOnAllDisplays` 是 API 30。
     * @throws IllegalStateException 已有別的 UiAutomation（instrumentation、`uiautomator`）註冊，或查詢失敗。
     */
    @Synchronized
    fun dump(displayId: Int): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) {
            throw UnsupportedOperationException("view tree requires Android 11 (API 30)")
        }
        val h = ensureHandler()
        h.removeCallbacks(release)
        try {
            return JSONArray(windows(displayId).map(::window)).toString()
        } catch (t: Throwable) {
            Timber.w(t, "getViewTree($displayId) failed")
            // 連線可能已經壞了，下次重新註冊。
            close()
            throw t.toBinderException("getViewTree")
        } finally {
            if (automation != null) {
                h.postDelayed(release, IDLE_RELEASE_MS)
            }
        }
    }

    @Synchronized
    fun close() {
        handlerInstance?.removeCallbacks(release)
        val current = automation ?: return
        automation = null
        runCatching { asSelf { Refine.unsafeCast<UiAutomationHidden>(current).disconnect() } }
            .onFailure { Timber.w(it, "UiAutomation.disconnect failed") }
    }

    /** 服務銷毀時對稱斷開 UiAutomation 並退出背景 HandlerThread，杜絕執行緒洩漏。 */
    @Synchronized
    fun shutdown() {
        close()
        handlerInstance = null
        val thread = handlerThread
        handlerThread = null
        if (thread != null) {
            runCatching { thread.quitSafely() }
                .onFailure { Timber.w(it, "ViewTreeQuery: HandlerThread.quitSafely failed") }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun windows(displayId: Int): List<AccessibilityWindowInfo> {
        automation?.let { return it.windowsOnAllDisplays.get(displayId).orEmpty() }

        val connected = connect()
        automation = connected
        // 剛註冊時系統還沒開始追蹤視窗，前幾次會拿到空的。
        val deadline = SystemClock.uptimeMillis() + FIRST_WINDOWS_TIMEOUT_MS
        while (true) {
            val windows = connected.windowsOnAllDisplays.get(displayId).orEmpty()
            if (windows.isNotEmpty() || SystemClock.uptimeMillis() >= deadline) return windows
            SystemClock.sleep(FIRST_WINDOWS_POLL_MS)
        }
    }

    private fun connect(): UiAutomation = asSelf {
        val hidden = UiAutomationHidden(ensureHandler().looper, UiAutomationConnection())
        hidden.connect(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val connected = Refine.unsafeCast<UiAutomation>(hidden)
        try {
            connected.serviceInfo = connected.serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            }
        } catch (t: Throwable) {
            runCatching { hidden.disconnect() }
            throw t
        }
        connected
    }

    /**
     * 以這個行程（shell）的身分執行。`UiAutomationConnection` 記下 connect 時的呼叫者 UID，
     * disconnect 必須同一個 UID：在 binder 呼叫裡註冊會記成 App 的 UID，之後閒置釋放
     * 從自己的執行緒 disconnect 就被拒，系統端的註冊留著，下次 connect 一律 already registered。
     */
    private inline fun <T> asSelf(block: () -> T): T {
        val identity = Binder.clearCallingIdentity()
        try {
            return block()
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
    }

    private fun window(window: AccessibilityWindowInfo): JSONObject {
        val root = runCatching { window.root }
            .onFailure { Timber.w(it, "ViewTreeQuery: window.root failed") }
            .getOrNull()
        return JSONObject().apply {
            put("type", windowType(window.type))
            window.title?.let { put("title", truncateAccessibilityText(it)) }
            root?.packageName?.let { put("package", truncateAccessibilityText(it)) }
            root?.let { put("root", node(it, depth = 0, budget = intArrayOf(MAX_NODES))) }
        }
    }

    /** [budget] 是整個視窗剩下可走的節點數，超過就不再往下走。 */
    private fun node(node: AccessibilityNodeInfo, depth: Int, budget: IntArray): JSONObject {
        budget[0]--
        val bounds = Rect().also { rect ->
            runCatching { node.getBoundsInScreen(rect) }
                .onFailure { Timber.w(it, "ViewTreeQuery: getBoundsInScreen failed at depth=%d", depth) }
        }
        val json = JSONObject().apply {
            node.className?.let { put("class", truncateAccessibilityText(it)) }
            node.text?.let { put("text", truncateAccessibilityText(it)) }
            node.viewIdResourceName?.let { put("id", truncateAccessibilityText(it)) }
            node.contentDescription?.let { put("desc", truncateAccessibilityText(it)) }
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
            val childCount = runCatching { node.childCount }.getOrDefault(0).coerceAtLeast(0)
            for (i in 0 until childCount) {
                if (budget[0] <= 0) {
                    Timber.w("view tree truncated at $MAX_NODES nodes")
                    break
                }
                val child = runCatching { node.getChild(i) }
                    .onFailure { Timber.w(it, "ViewTreeQuery: getChild(%d) failed at depth=%d", i, depth) }
                    .getOrNull()
                child?.let { children.put(node(it, depth + 1, budget)) }
            }
        }
        json.put("children", children)
        return json
    }

    private fun windowType(type: Int): String = when (type) {
        AccessibilityWindowInfo.TYPE_APPLICATION -> "application"
        AccessibilityWindowInfo.TYPE_INPUT_METHOD -> "input_method"
        AccessibilityWindowInfo.TYPE_SYSTEM -> "system"
        AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY -> "accessibility_overlay"
        AccessibilityWindowInfo.TYPE_SPLIT_SCREEN_DIVIDER -> "split_screen_divider"
        else -> "unknown"
    }

    companion object {
        private const val IDLE_RELEASE_MS = 30_000L
        private const val FIRST_WINDOWS_TIMEOUT_MS = 1_000L
        private const val FIRST_WINDOWS_POLL_MS = 50L
        private const val MAX_NODES = 5_000
        private const val MAX_DEPTH = 64
        const val MAX_TEXT_CHARS = 4_096

        fun truncateAccessibilityText(text: CharSequence, maxChars: Int = MAX_TEXT_CHARS): String {
            val limit = maxChars.coerceAtLeast(1)
            val s = text.toString()
            return if (s.length <= limit) s else s.substring(0, limit)
        }
    }
}
