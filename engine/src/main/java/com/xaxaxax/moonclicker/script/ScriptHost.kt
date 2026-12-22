package com.xaxaxax.moonclicker.script

import android.content.Context
import android.view.Surface
import androidx.annotation.Keep
import com.xaxaxax.moonclicker.DisplaySink
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.MoonClickerAppTask
import com.xaxaxax.moonclicker.uci.UciEngineManager
import timber.log.Timber
import java.io.File

/**
 * 原生引擎唯一的 upcall 對象：`input.*` / `app.*` / `ui.*` / `device.*` / `data.*` 與 `screen` 的鏡像控制
 * 的實作全在這裡。本腳本 `screen.start_mirror()` 取得的鏡像引用也由它持有，[close] 時歸還。
 *
 * 這樣切的原因是觸控注入的幾何與狀態機已經在 [IMoonClickerService.multiTouchSwipe] 裡了
 * （每個 pointer 一條協程、插值、ACTION_POINTER_DOWN/UP 的 index 計算）。在 C++ 再寫一份
 * 只會有兩份會走樣的實作，所以 native 只留排程、取影格與 OpenCV。
 *
 * 所有方法都在原生的腳本執行緒上被呼叫，而且都是同步的。
 *
 * 失敗分兩類（ADR-0021）：基礎設施失敗（Binder 斷線、服務端拋例外）讓例外穿出去，由 native 轉成
 * Lua error；操作本身沒成功（服務回 false）就回 false。所以這裡不 catch。
 */
@Keep
internal class ScriptHost(
    private val service: IMoonClickerService,
    private val displayId: Int,
    private val onNotify: (title: String, text: String) -> Unit,
    private val onOpenUri: (uri: String) -> Unit,
    private val onData: (key: String, value: Any?) -> Unit,
    private val onLog: (line: String) -> Unit,
    private val onEvent: (type: Int, payload: String) -> Unit,
    /** REPL 模式下一段程式碼的結果；腳本模式不會被呼叫。 */
    private val onReplResult: (id: Long, status: Int, output: String) -> Unit = { _, _, _ -> },
    nativeLibDir: String = "",
    externalFilesDir: File? = null,
    scriptDir: File? = null,
    appContext: Context? = null,
) : AutoCloseable {
    private val cancellationToken = ScriptCancellationToken()
    private val uciManager = UciEngineManager(nativeLibDir = nativeLibDir, externalFilesDir = externalFilesDir)
    private val kvStore = ScriptKvStore(scriptDir = scriptDir, globalBaseDir = externalFilesDir)
    private val deviceBridge = DeviceBridge(context = appContext)
    /** 記住每個 pointer 最後的位置，這樣 [pointerUp] 才知道要在哪裡放開。 */
    private val lastPoint = HashMap<Int, Pair<Int, Int>>()

    /** 這支腳本是否持有一份鏡像引用。只歸還自己拿的那一份，別人開的鏡像不碰。 */
    private var heldMirror = false

    /**
     * @param pointerId -1 代表「隨便給一個」，由服務端配一個內部 id。
     * @param points 攤平的 [x1, y1, x2, y2, ...]，native 端保證至少一個點。
     * @param keep true 表示結束後保持按住。
     */
    @Keep
    fun swipe(pointerId: Int, points: IntArray, durationMs: Long, keep: Boolean) {
        service.multiTouchSwipe(pointerId, displayId, points, durationMs, keep)
        if (keep && pointerId >= 0) {
            lastPoint[pointerId] = points[points.size - 2] to points[points.size - 1]
        }
    }

    /** 沒按下的 pointer 直接略過——那不是基礎設施失敗。 */
    @Keep
    fun pointerUp(pointerId: Int) {
        val (x, y) = lastPoint.remove(pointerId) ?: return
        // 同一個座標、duration 0、keep=false —— 服務端會補上 UP 並清掉 pointer 狀態。
        service.multiTouchSwipe(pointerId, displayId, intArrayOf(x, y), 0L, false)
    }

    /** DOWN 被拒就不送 UP。 */
    @Keep
    fun key(keyCode: Int): Boolean {
        val downTime = android.os.SystemClock.uptimeMillis()
        val down = android.view.KeyEvent(downTime, downTime, android.view.KeyEvent.ACTION_DOWN, keyCode, 0)
        if (!service.injectKeyEvent(down, displayId)) return false
        val up = android.view.KeyEvent(
            downTime, android.os.SystemClock.uptimeMillis(), android.view.KeyEvent.ACTION_UP, keyCode, 0
        )
        return service.injectKeyEvent(up, displayId)
    }

    /**
     * 字元已在 native 端檢查過（可印 ASCII、`\n`、`\t`），VIRTUAL_KEYBOARD 都對得到；`getEvents`
     * 還是回 null 就是環境出了問題。事件自帶 Shift 的 down/up。中途注入失敗時前面的字已經送出，無法回滾。
     */
    @Keep
    fun text(text: String): Boolean {
        val events = android.view.KeyCharacterMap.load(android.view.KeyCharacterMap.VIRTUAL_KEYBOARD)
            .getEvents(text.toCharArray())
            ?: throw IllegalStateException("no key events for \"$text\"")
        return events.all { service.injectKeyEvent(it, displayId) }
    }

    /**
     * 供 Lua `input.type` 呼叫：完整支援中文、Unicode 與 4-byte Emoji 輸入。
     * 優先走無障礙焦點直寫（不污染剪貼簿），否則依序降級至純 ASCII 硬體鍵或剪貼簿貼上。
     */
    @Keep
    fun typeText(
        utf8Bytes: ByteArray,
        clearFirst: Boolean,
        restoreClipboard: Boolean,
        submit: Boolean,
    ): Boolean {
        val decoded = utf8Bytes.decodeToString()
        val backend = object : UnicodeTextInputHelper.InputBackend {
            override fun tryAccessibilitySetText(text: String, clearFirst: Boolean): Boolean =
                runCatching { UnicodeTextInputHelper.accessibilityTextSetter?.invoke(text, clearFirst) == true }
                    .getOrDefault(false)

            override fun injectAsciiText(text: String): Boolean =
                runCatching { text(text) }.getOrDefault(false)

            override fun getClipboard(): String? = deviceBridge.getClipboardText()

            override fun setClipboard(text: String): Boolean = deviceBridge.setClipboardText(text)

            override fun sendSelectAllAndDelete(): Boolean {
                val selectAll = injectKeyWithMeta(
                    android.view.KeyEvent.KEYCODE_A,
                    android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_CTRL_LEFT_ON,
                )
                val del = key(android.view.KeyEvent.KEYCODE_DEL)
                return selectAll || del
            }

            override fun sendPaste(): Boolean {
                if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.N) {
                    if (key(android.view.KeyEvent.KEYCODE_PASTE)) return true
                }
                return injectKeyWithMeta(
                    android.view.KeyEvent.KEYCODE_V,
                    android.view.KeyEvent.META_CTRL_ON or android.view.KeyEvent.META_CTRL_LEFT_ON,
                )
            }

            override fun sendEnter(): Boolean = key(android.view.KeyEvent.KEYCODE_ENTER)

            override fun sleepMs(ms: Long) {
                if (ms > 0L && !cancellationToken.isCancelled) {
                    runCatching { Thread.sleep(ms) }
                }
            }
        }
        return UnicodeTextInputHelper.execute(
            text = decoded,
            displayId = displayId,
            clearFirst = clearFirst,
            restoreClipboard = restoreClipboard,
            submit = submit,
            backend = backend,
        )
    }

    private fun injectKeyWithMeta(keyCode: Int, metaState: Int): Boolean {
        val downTime = android.os.SystemClock.uptimeMillis()
        val down = android.view.KeyEvent(
            downTime,
            downTime,
            android.view.KeyEvent.ACTION_DOWN,
            keyCode,
            0,
            metaState,
        )
        if (!service.injectKeyEvent(down, displayId)) return false
        val up = android.view.KeyEvent(
            downTime,
            android.os.SystemClock.uptimeMillis(),
            android.view.KeyEvent.ACTION_UP,
            keyCode,
            0,
            metaState,
        )
        return service.injectKeyEvent(up, displayId)
    }

    @Keep
    fun launch(packageName: String, excludeFromRecents: Boolean): Boolean =
        service.launchInDisplay(packageName, displayId, excludeFromRecents)

    /** 空陣列是真的沒有 app。 */
    @Keep
    fun listApps(): Array<MoonClickerAppTask> = service.appTasks

    @Keep
    fun mute(packageName: String, muted: Boolean): Boolean = service.setAppMuted(packageName, muted)

    /** UTF-8 位元組而不是字串：JNI 的 modified UTF-8 會弄壞 emoji 這類 BMP 以外的字。 */
    @Keep
    fun viewTree(): ByteArray = service.getViewTree(displayId).toByteArray()

    @Keep
    fun notify(title: String, text: String) = onNotify(title, text)

    @Keep
    fun openUri(uri: String) = onOpenUri(uri)

    @Keep
    fun setData(key: String, value: Any?) = onData(key, value)

    @Keep
    fun log(line: String) = onLog(line)

    /**
     * vision 取影格用的 sink；掛不上回 null，由 native 端關掉 vision。這裡照舊吞例外：
     * 腳本啟動時是在呼叫端的執行緒上呼叫，還沒有 Lua 堆疊可以拋錯。
     */
    @Keep
    fun attachSink(surface: Surface): DisplaySink? = try {
        DisplaySink(displayId, surface).takeIf { it.attach(service) }
    } catch (t: Throwable) {
        Timber.e(t, "attachSink failed")
        null
    }

    /** 已持有時直接回 true，不重複取引用。 */
    @Keep
    fun acquireMirror(): Boolean {
        if (!heldMirror) heldMirror = service.acquireDisplayMirror(displayId)
        return heldMirror
    }

    /** 沒持有回 false。先清旗標再歸還：服務端失敗時引用也不能留在這裡等下次再試。 */
    @Keep
    fun releaseMirror(): Boolean {
        if (!heldMirror) return false
        heldMirror = false
        service.releaseDisplayMirror(displayId)
        return true
    }

    /** 持有時不必走 Binder：`input.*` 在實體螢幕上每次都會問。 */
    @Keep
    fun isMirrorActive(): Boolean = heldMirror || service.isDisplayMirrorActive(displayId)

    /** 由 C++ 的 pushEvent 呼叫，型別對應 [com.xaxaxax.moonclicker.engine.state.EngineEventType]。 */
    @Keep
    fun onEngineEvent(type: Int, payload: String) {
        onEvent(type, payload)
    }

    /** [output] 是 UTF-8 bytes，見 native 的 reportReplResult。 */
    @Keep
    fun replResult(id: Long, status: Int, output: ByteArray) {
        onReplResult(id, status, output.decodeToString())
    }

    /**
     * 供 Lua `http.get` / `http.post` / `http.request` 使用的原生 HTTP 客戶端。
     * 區域網路 IP（192.168.x.x / 10.x.x.x / 172.16-31.x.x / 127.x.x.x / localhost）
     * 強制走 Proxy.NO_PROXY 直連，避免模擬器或系統代理攔截本機/區網請求。
     */
    @Keep
    fun httpRequest(
        method: String,
        url: String,
        body: ByteArray?,
        headersJson: String?,
        timeoutMs: Int,
    ): ByteArray {
        val result = org.json.JSONObject()
        if (cancellationToken.isCancelled) {
            result.put("ok", false)
            result.put("status", 0)
            result.put("body", "")
            result.put("error", "script stopped")
            result.put("cancelled", true)
            return result.toString().toByteArray(Charsets.UTF_8)
        }
        var conn: java.net.HttpURLConnection? = null
        var cancelReg: AutoCloseable? = null
        try {
            val parsed = java.net.URL(url)
            val host = parsed.host.orEmpty().lowercase()
            val isLan = host == "localhost" ||
                host == "::1" ||
                host.startsWith("127.") ||
                host.startsWith("10.") ||
                host.startsWith("192.168.") ||
                Regex("""^172\.(1[6-9]|2[0-9]|3[0-1])\.""").containsMatchIn(host)
            val opened = if (isLan) {
                parsed.openConnection(java.net.Proxy.NO_PROXY)
            } else {
                parsed.openConnection()
            }
            conn = (opened as java.net.HttpURLConnection).apply {
                requestMethod = method.ifBlank { "GET" }.uppercase()
                val tm = timeoutMs.coerceIn(1000, 120_000)
                connectTimeout = tm
                readTimeout = tm
                instanceFollowRedirects = true
                doInput = true
            }
            val activeConn = conn
            cancelReg = cancellationToken.register { runCatching { activeConn.disconnect() } }
            if (cancellationToken.isCancelled) {
                throw java.io.InterruptedIOException("script stopped")
            }
            if (!headersJson.isNullOrBlank()) {
                val headers = org.json.JSONObject(headersJson)
                val keys = headers.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    conn.setRequestProperty(k, headers.optString(k, ""))
                }
            }
            if (body != null && (conn.requestMethod == "POST" || conn.requestMethod == "PUT" || conn.requestMethod == "PATCH")) {
                conn.doOutput = true
                if (conn.getRequestProperty("Content-Type") == null) {
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                conn.outputStream.use { it.write(body) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            val respBody = stream?.use { it.readBytes().decodeToString() } ?: ""
            result.put("ok", code in 200..399)
            result.put("status", code)
            result.put("body", respBody)
        } catch (t: Throwable) {
            Timber.w(t, "ScriptHost httpRequest failed: %s %s", method, url)
            result.put("ok", false)
            result.put("status", 0)
            result.put("body", "")
            result.put("error", t.message ?: t.javaClass.simpleName)
        } finally {
            runCatching { cancelReg?.close() }
            conn?.disconnect()
        }
        return result.toString().toByteArray(Charsets.UTF_8)
    }

    /**
     * 腳本結束時放開還按著的 pointer、歸還鏡像，不把觸控卡在按下狀態，也不讓鏡像一直開著。
     * 這時已經沒有 Lua 堆疊可以拋錯，每一項各自吞掉失敗，不擋住後面的清理。
     */
    /** 供 Lua `uci.*` 呼叫原生皮卡鱼等 UCI 引擎。 */
    @Keep
    fun uciRequest(action: String, arg1: String?, arg2: String?, arg3: String?): ByteArray {
        if (cancellationToken.isCancelled) {
            return org.json.JSONObject()
                .put("ok", false)
                .put("error", "script stopped")
                .put("cancelled", true)
                .toString()
                .toByteArray(Charsets.UTF_8)
        }
        return uciManager.dispatch(action, arg1, arg2, arg3)
    }

    /** 立即取消所有在途阻塞调用（HTTP/UCI），在 nativeStop join Lua 线程前触发以实现毫秒级强停。 */
    fun cancelActiveCalls() {
        cancellationToken.cancel()
        runCatching { uciManager.close() }.onFailure { Timber.w(it, "cancelActiveCalls uciManager.close failed") }
    }

    /** 供 Lua `data.*` 读写本地持久化 KV 存储（UTF-8 JSON 协议）。 */
    @Keep
    fun kvRequest(action: String, namespace: String?, key: String?, valueJson: ByteArray?): ByteArray =
        kvStore.dispatch(
            action = action,
            namespace = namespace,
            key = key,
            valueJson = valueJson,
            onDefaultRemoved = { removedKey -> onData(removedKey, null) },
        )

    /** 供 Lua `device.*` 扩展 API 读取剪贴板、电量、屏幕尺寸、震动与设备信息。 */
    @Keep
    fun deviceRequest(action: String, arg1: String?, arg2: String?): ByteArray =
        deviceBridge.dispatch(action, arg1, arg2)

    override fun close() {
        runCatching { uciManager.close() }.onFailure { Timber.e(it, "uciManager.close failed") }
        lastPoint.keys.toList().forEach { pointerId ->
            runCatching { pointerUp(pointerId) }.onFailure { Timber.e(it, "pointerUp($pointerId) failed") }
        }
        runCatching { releaseMirror() }.onFailure { Timber.e(it, "releaseMirror failed") }
    }
}
