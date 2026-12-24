package com.xaxaxax.moonclicker.script

import android.os.IBinder
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.MoonClickerAppTask
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 一個在測試進程裡的 [IMoonClickerService]：把 Lua API 要求它做的事**記下來**，而不是真的做。
 *
 * 這是整套 Lua 測試的支點。`IMoonClickerService` 本來就是 Shizuku 的邊界，所以只要換掉它，
 * 從 `main.lua` 一路到 `ScriptHost` 的每一段——native 的參數解析、座標攤平、pointer
 * 狀態機、錯誤傳遞——都能在**沒有 Shizuku、沒有虛擬顯示、沒有實體裝置權限**的情況下跑，
 * 在任何模擬器上都是幾百毫秒的事。
 *
 * 這一層刻意**不**模擬真實服務的非同步注入：`multiTouchSwipe` 在真實服務裡是 `oneway`
 * 且會依 duration 插值，這裡直接回來。所以能驗的是「引擎送出了什麼」，不是「螢幕上發生
 * 了什麼」。後者要真的顯示器與一個被操作的 app（見 `docs/lua-api-testing.md` 的 Tier 1）。
 *
 * 用不到的方法一律丟例外，而不是回傳 0/false——測試走到沒設想過的路徑時要當場炸掉，
 * 別讓它靜靜地通過。
 */
internal class RecordingMoonClickerService(
    /** 顯示器尺寸。這裡沒有旋轉，所以 surface 尺寸與邏輯尺寸相同。 */
    private val size: IntArray = intArrayOf(1080, 1920),
) : IMoonClickerService.Stub() {

    sealed interface Call

    /** `input.tap` / `swipe` / `multi_swipe` / `down` / `move` / `up` 最終都變成這個。 */
    data class Swipe(
        val pointerId: Int,
        val displayId: Int,
        val points: List<Int>,
        val durationMs: Long,
        val keep: Boolean,
    ) : Call

    data class Key(val keyCode: Int, val action: Int, val displayId: Int, val metaState: Int) : Call

    data class Launch(val packageName: String, val displayId: Int, val excludeFromRecents: Boolean = false) : Call

    data class Mute(val packageName: String, val muted: Boolean) : Call

    data class SinkAttach(val displayId: Int, val token: IBinder) : Call

    data class SinkDetach(val token: IBinder) : Call

    val calls = CopyOnWriteArrayList<Call>()

    /**
     * 非 null 時，Lua API 會碰到的服務方法都先拋出它，模擬基礎設施失敗（Binder 斷線、服務端例外）。
     * 呼叫照樣記錄下來。
     */
    var failWith: Throwable? = null

    private fun failIfAsked() {
        failWith?.let { throw it }
    }

    val swipes: List<Swipe> get() = calls.filterIsInstance<Swipe>()
    val launches: List<Launch> get() = calls.filterIsInstance<Launch>()
    val mutes: List<Mute> get() = calls.filterIsInstance<Mute>()

    val keys: List<Key> get() = calls.filterIsInstance<Key>()

    /** 只看 ACTION_DOWN——`ScriptHost.key` 每個按鍵都送 down + up 一對。 */
    val keyDowns: List<Key>
        get() = calls.filterIsInstance<Key>().filter { it.action == KeyEvent.ACTION_DOWN }

    override fun multiTouchSwipe(
        pointerId: Int,
        displayId: Int,
        points: IntArray,
        duration: Long,
        keep: Boolean,
    ) {
        calls += Swipe(pointerId, displayId, points.toList(), duration, keep)
        failIfAsked()
    }

    /** `injectKeyEvent` 的回傳值；false 模擬注入被拒。 */
    var injectKeyResult: Boolean = true

    override fun injectKeyEvent(event: KeyEvent, displayId: Int): Boolean {
        calls += Key(event.keyCode, event.action, displayId, event.metaState)
        failIfAsked()
        return injectKeyResult
    }

    /** `app.launch` 的回傳值；false 模擬找不到 launch intent。 */
    var launchResult: Boolean = true

    override fun launchInDisplay(packageName: String, displayId: Int, excludeFromRecents: Boolean): Boolean {
        calls += Launch(packageName, displayId, excludeFromRecents)
        failIfAsked()
        return launchResult
    }

    /** `app.mute` 的回傳值。 */
    var muteResult: Boolean = true

    override fun setAppMuted(packageName: String, muted: Boolean): Boolean {
        calls += Mute(packageName, muted)
        failIfAsked()
        return muteResult
    }

    /** `app.list()` 的來源。 */
    var appTasks: List<Pair<String, Int>> = emptyList()

    override fun getAppTasks(): Array<MoonClickerAppTask> {
        failIfAsked()
        return appTasks.map { (packageName, displayId) ->
            MoonClickerAppTask().apply {
                this.packageName = packageName
                this.displayId = displayId
            }
        }.toTypedArray()
    }

    /** `ui.*` 的來源，格式同 `MoonClickerService.getViewTree`。 */
    var viewTree: String = "[]"

    val viewTreeDisplays = CopyOnWriteArrayList<Int>()

    override fun getViewTree(displayId: Int): String {
        viewTreeDisplays += displayId
        failIfAsked()
        return viewTree
    }

    override fun getDisplaySurfaceSize(displayId: Int): IntArray = size

    override fun getDisplaySize(displayId: Int): IntArray = size

    override fun attachDisplaySink(displayId: Int, surface: Surface, token: IBinder): Boolean {
        if (!mirrorActive) return false
        calls.add(SinkAttach(displayId, token))
        return true
    }

    override fun detachDisplaySink(token: IBinder): Boolean {
        calls.add(SinkDetach(token))
        return true
    }

    // --- 這一層用不到的 ------------------------------------------------------

    override fun setOverlayAllowed(packageName: String): Boolean = unused("setOverlayAllowed")

    override fun grantRuntimePermission(packageName: String, permissionName: String): Boolean =
        unused("grantRuntimePermission")

    override fun createVirtualDisplay(
        name: String,
        width: Int,
        height: Int,
        densityDpi: Int,
        flags: Int,
    ): Int = unused("createVirtualDisplay")

    override fun destroyVirtualDisplay(displayId: Int): Boolean = unused("destroyVirtualDisplay")

    override fun ensureVirtualDeviceAssociation(): Boolean = unused("ensureVirtualDeviceAssociation")

    override fun removeVirtualDeviceAssociations() = unused("removeVirtualDeviceAssociations")

    override fun sleepVirtualDisplay(displayId: Int): Boolean = unused("sleepVirtualDisplay")

    override fun setDisplayKeyboardEnabled(displayId: Int, enabled: Boolean): Boolean =
        unused("setDisplayKeyboardEnabled")

    override fun setVirtualDisplayFrameRate(displayId: Int, fps: Float): Boolean = false

    override fun getVirtualDisplayFrameRate(displayId: Int): Float = 0f

    override fun resizeVirtualDisplay(displayId: Int, width: Int, height: Int, densityDpi: Int): Boolean =
        unused("resizeVirtualDisplay")

    override fun getVirtualDisplays(): IntArray = unused("getVirtualDisplays")

    override fun setDisplayRotation(displayId: Int, rotation: Int): Boolean =
        unused("setDisplayRotation")

    override fun getLauncherApps(): MutableList<String> = unused("getLauncherApps")

    override fun refreshLauncherApps(): MutableList<String> = unused("refreshLauncherApps")

    override fun injectMotionEvent(event: MotionEvent, displayId: Int): Boolean =
        unused("injectMotionEvent")

    override fun debug(input: String): String = unused("debug")

    var mirrorActive: Boolean = true

    var releaseMirrorCalls = 0
        private set

    /** `acquireDisplayMirror` 的回傳值；false 模擬取不到鏡像。 */
    var acquireMirrorResult: Boolean = true

    override fun acquireDisplayMirror(displayId: Int): Boolean {
        failIfAsked()
        if (!acquireMirrorResult) return false
        mirrorActive = true
        return true
    }

    override fun releaseDisplayMirror(displayId: Int): Boolean {
        releaseMirrorCalls++
        failIfAsked()
        mirrorActive = false
        return true
    }

    override fun isDisplayMirrorActive(displayId: Int): Boolean {
        failIfAsked()
        return mirrorActive
    }

    override fun getDisplayInfo(displayId: Int): com.xaxaxax.moonclicker.MoonClickerDisplayInfo =
        com.xaxaxax.moonclicker.MoonClickerDisplayInfo().apply {
            this.displayId = displayId
            this.name = "Recording Display $displayId"
            this.width = size[0]
            this.height = size[1]
            this.densityDpi = 420
            this.isPhysical = (displayId == 0)
            this.isMirrorActive = mirrorActive
            this.isManaged = (displayId != 0)
        }

    override fun getDisplayInfos(): Array<com.xaxaxax.moonclicker.MoonClickerDisplayInfo> =
        arrayOf(getDisplayInfo(0))

    override fun destroy() {
        unused("destroy")
    }

    private fun unused(name: String): Nothing =
        throw UnsupportedOperationException("RecordingMoonClickerService.$name is not part of this tier")
}
