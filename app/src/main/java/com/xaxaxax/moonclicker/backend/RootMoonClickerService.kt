package com.xaxaxax.moonclicker.backend

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.os.IBinder
import android.util.DisplayMetrics
import android.view.Display
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.Surface
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.MoonClickerAppTask
import com.xaxaxax.moonclicker.MoonClickerDisplayInfo
import com.xaxaxax.moonclicker.script.PersistentLogStore
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.StringReader
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * 以 Root（`su`）實作 [IMoonClickerService]，直接在本機螢幕（display 0）上執行：
 * - 點擊/滑動/按鍵注入（`input tap` / `input swipe` / `input keyevent`）
 * - 實體螢幕截圖與即時影格推送（優先 `screencap` 原始幀直讀，異常自動降級 `screencap -p` -> [LocalDisplayFramePump]）
 * - UI 視窗樹擷取（`uiautomator dump` XML -> JSON）
 * - 靜默授權（`pm grant` / `appops set`）與熄屏背光控制
 */
class RootMoonClickerService(
    private val context: Context,
    private val logStore: PersistentLogStore? = null,
) : IMoonClickerService.Stub() {

    private val displayManager: DisplayManager? =
        runCatching { context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager }
            .onFailure { Timber.w(it, "RootMoonClickerService failed to acquire DisplayManager") }
            .getOrNull()
    @Volatile
    private var lastCaptureWidth: Int = 0
    @Volatile
    private var lastCaptureHeight: Int = 0
    private val framePool = BitmapFramePool(maxEntries = 3, maxBytes = 24L * 1024L * 1024L)

    private val screencapEngine = RootScreencapEngine<Bitmap>(
        captureRawFrame = { captureRawScreenBitmap() },
        capturePngFrame = { capturePngScreenBitmap() },
        onModeTransition = { from, to, reason ->
            Timber.i("Root screencap mode transition: %s -> %s (%s)", from, to, reason)
            runCatching {
                logStore?.append("_system_channel", "[SCREENCAP] $from -> $to: $reason")
            }.onFailure { Timber.w(it, "Root screencap mode transition log failed") }
        },
    )

    private val framePump = LocalDisplayFramePump(
        intervalMs = 100L,
        bitmapPool = framePool,
        captureFrame = { captureScreenBitmap() },
    )

    private fun readDisplayMetrics(): Triple<Int, Int, Int> {
        val display = runCatching { displayManager?.getDisplay(Display.DEFAULT_DISPLAY) }
            .onFailure { Timber.w(it, "RootMoonClickerService getDisplay(0) failed") }
            .getOrNull()
        val size = Point()
        val metrics = DisplayMetrics()
        if (display != null) {
            runCatching {
                @Suppress("DEPRECATION")
                display.getRealSize(size)
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
            }.onFailure { Timber.w(it, "RootMoonClickerService readDisplayMetrics failed") }
        }
        val w = when {
            lastCaptureWidth > 0 -> lastCaptureWidth
            size.x > 0 -> size.x
            else -> 1080
        }
        val h = when {
            lastCaptureHeight > 0 -> lastCaptureHeight
            size.y > 0 -> size.y
            else -> 1920
        }
        val dpi = if (metrics.densityDpi > 0) metrics.densityDpi else 420
        return Triple(w, h, dpi)
    }

    fun screencapStats(): RootScreencapStats = screencapEngine.stats()

    fun captureScreenBitmap(): Bitmap? = screencapEngine.capture()

    /**
     * 原始帧直读通道：执行 `screencap`（跳过 PNG 压缩/解压）并直接复用 [framePool] 写入像素，
     * 将单帧 Root 截屏耗时从 ~300ms 压低至 ~40ms。
     */
    private fun captureRawScreenBitmap(): Bitmap? {
        return runCatching {
            val proc = ProcessBuilder("su", "-c", "screencap")
                .redirectError(File("/dev/null"))
                .start()
            val (finished, bytes) = readProcessBytesWithTimeout(proc, 2_500L)
            if (!finished || bytes.isEmpty()) return@runCatching null
            val decoded = RootRawScreencapDecoder.decodeToRgba(bytes) ?: return@runCatching null
            val w = decoded.header.width
            val h = decoded.header.height
            val bmp = framePool.acquire(w, h)
            try {
                bmp.copyPixelsFromBuffer(decoded.rgbaBuffer)
                lastCaptureWidth = w
                lastCaptureHeight = h
                bmp
            } catch (t: Throwable) {
                framePool.release(bmp)
                throw t
            }
        }.onFailure { Timber.d(it, "Root raw screencap failed; will fallback to PNG") }.getOrNull()
    }

    /**
     * 兼容兜底通道：当设备 ROM 魔改原始帧头或暂不可用时，回退标准 `screencap -p` PNG 解码。
     */
    private fun capturePngScreenBitmap(): Bitmap? {
        return runCatching {
            // 将 stderr 重定向到 /dev/null，避免错误输出撑满管道阻塞子进程或污染 PNG 字节流
            val proc = ProcessBuilder("su", "-c", "screencap -p")
                .redirectError(File("/dev/null"))
                .start()
            val (finished, bytes) = readProcessBytesWithTimeout(proc, 3_000L)
            if (!finished || bytes.isEmpty()) return@runCatching null
            val reusable = if (lastCaptureWidth > 0 && lastCaptureHeight > 0) {
                framePool.acquireForDecode(lastCaptureWidth, lastCaptureHeight)
            } else {
                null
            }
            val opts = BitmapFactory.Options().apply {
                inMutable = true
                inPreferredConfig = Bitmap.Config.ARGB_8888
                inSampleSize = 1
                if (reusable != null) inBitmap = reusable
            }
            val bmp = try {
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            } catch (_: IllegalArgumentException) {
                // 屏幕旋转或分辨率变化导致 inBitmap 尺寸不匹配时自动回退全新解码
                framePool.release(reusable)
                opts.inBitmap = null
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
            }
            if (bmp != null && bmp.width > 0 && bmp.height > 0) {
                lastCaptureWidth = bmp.width
                lastCaptureHeight = bmp.height
            }
            bmp
        }.onFailure { Timber.w(it, "Root PNG screencap failed") }.getOrNull()
    }

    override fun setOverlayAllowed(packageName: String): Boolean {
        if (!isSafeShellArg(packageName)) return false
        return runSu("appops set ${shellEscape(packageName.trim())} SYSTEM_ALERT_WINDOW allow").first == 0
    }

    override fun grantRuntimePermission(packageName: String, permissionName: String): Boolean {
        if (!isSafeShellArg(packageName) || !isSafeShellArg(permissionName)) return false
        return runSu("pm grant ${shellEscape(packageName.trim())} ${shellEscape(permissionName.trim())}").first == 0
    }

    override fun createVirtualDisplay(name: String?, width: Int, height: Int, densityDpi: Int, flags: Int): Int = -1
    override fun ensureVirtualDeviceAssociation(): Boolean = false
    override fun removeVirtualDeviceAssociations() {}

    override fun attachDisplaySink(displayId: Int, surface: Surface, token: IBinder): Boolean {
        if (displayId != Display.DEFAULT_DISPLAY) return false
        return framePump.attach(surface, token)
    }

    override fun detachDisplaySink(token: IBinder): Boolean = framePump.detach(token)
    override fun destroyVirtualDisplay(displayId: Int): Boolean = false
    override fun getVirtualDisplays(): IntArray = IntArray(0)

    override fun acquireDisplayMirror(displayId: Int): Boolean = displayId == Display.DEFAULT_DISPLAY
    override fun releaseDisplayMirror(displayId: Int): Boolean = displayId == Display.DEFAULT_DISPLAY
    override fun isDisplayMirrorActive(displayId: Int): Boolean = displayId == Display.DEFAULT_DISPLAY

    override fun resizeVirtualDisplay(displayId: Int, width: Int, height: Int, densityDpi: Int): Boolean = false
    override fun sleepVirtualDisplay(displayId: Int): Boolean = false
    override fun setDisplayKeyboardEnabled(displayId: Int, enabled: Boolean): Boolean = false
    override fun setVirtualDisplayFrameRate(displayId: Int, fps: Float): Boolean {
        if (displayId != Display.DEFAULT_DISPLAY) return false
        framePump.setTargetFps(fps)
        return true
    }
    override fun getVirtualDisplayFrameRate(displayId: Int): Float =
        if (displayId == Display.DEFAULT_DISPLAY) framePump.currentTargetFps() else 0f
    override fun setDisplayRotation(displayId: Int, rotation: Int): Boolean = false

    override fun launchInDisplay(packageName: String, displayId: Int, excludeFromRecents: Boolean): Boolean {
        if (!isSafeShellArg(packageName)) return false
        val local = runCatching {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return@runCatching false
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (excludeFromRecents) intent.addFlags(Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
            context.startActivity(intent)
            true
        }.onFailure { Timber.w(it, "Root launchInDisplay(%s) local start failed, falling back to monkey", packageName) }
            .getOrDefault(false)
        if (local) return true
        return runSu("monkey -p ${shellEscape(packageName)} -c android.intent.category.LAUNCHER 1").first == 0
    }

    override fun getLauncherApps(): MutableList<String> = queryLauncherApps()
    override fun refreshLauncherApps(): MutableList<String> = queryLauncherApps()

    private fun queryLauncherApps(): MutableList<String> {
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        return runCatching {
            context.packageManager.queryIntentActivities(intent, PackageManager.MATCH_ALL)
                .mapNotNull { it.activityInfo?.packageName }
                .distinct()
                .sorted()
                .toMutableList()
        }.onFailure { Timber.w(it, "Root queryLauncherApps failed") }
            .getOrDefault(mutableListOf())
    }

    override fun getAppTasks(): Array<MoonClickerAppTask> {
        val (_, out) = runSu("dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity' | head -n 1")
        val match = Regex("""([a-zA-Z0-9_]+\.[a-zA-Z0-9_.]+)/""").find(out) ?: return emptyArray()
        return arrayOf(MoonClickerAppTask().apply {
            packageName = match.groupValues[1]
            displayId = Display.DEFAULT_DISPLAY
        })
    }

    override fun setAppMuted(packageName: String, muted: Boolean): Boolean {
        if (!isSafeShellArg(packageName)) return false
        val mode = if (muted) "deny" else "allow"
        return runSu("appops set ${shellEscape(packageName.trim())} PLAY_AUDIO $mode").first == 0
    }

    override fun getViewTree(displayId: Int): String {
        if (displayId != Display.DEFAULT_DISPLAY) return "[]"
        val (code, xml) = runSu("uiautomator dump /data/local/tmp/mc_uidump.xml >/dev/null 2>&1 && cat /data/local/tmp/mc_uidump.xml")
        if (code != 0 || xml.isBlank()) return "[]"
        return parseUiAutomatorXmlToJson(xml)
    }

    override fun multiTouchSwipe(pointerId: Int, displayId: Int, points: IntArray?, duration: Long, keep: Boolean) {
        if (displayId != Display.DEFAULT_DISPLAY || points == null || points.size < 2) return
        val x1 = points[0]
        val y1 = points[1]
        val x2 = points[points.size - 2]
        val y2 = points[points.size - 1]
        val dur = duration.coerceIn(1L, 60_000L)
        if (x1 == x2 && y1 == y2 && dur <= 120L) {
            runSu("input tap $x1 $y1")
        } else {
            runSu("input swipe $x1 $y1 $x2 $y2 $dur")
        }
    }

    override fun injectMotionEvent(event: MotionEvent?, displayId: Int): Boolean {
        if (displayId != Display.DEFAULT_DISPLAY || event == null) return false
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            val rawX = event.x
            val rawY = event.y
            if (!rawX.isFinite() || !rawY.isFinite()) return false
            return runSu("input tap ${rawX.toInt()} ${rawY.toInt()}").first == 0
        }
        return true
    }

    override fun injectKeyEvent(event: KeyEvent?, displayId: Int): Boolean {
        if (displayId != Display.DEFAULT_DISPLAY || event == null) return false
        if (event.action != KeyEvent.ACTION_DOWN) return true
        return runSu("input keyevent ${event.keyCode}").first == 0
    }

    override fun getDisplaySize(displayId: Int): IntArray {
        if (displayId != Display.DEFAULT_DISPLAY) return intArrayOf(0, 0)
        val (w, h, _) = readDisplayMetrics()
        return intArrayOf(w, h)
    }

    override fun getDisplaySurfaceSize(displayId: Int): IntArray = getDisplaySize(displayId)

    override fun getDisplayInfo(displayId: Int): MoonClickerDisplayInfo? {
        if (displayId != Display.DEFAULT_DISPLAY) return null
        val (w, h, dpi) = readDisplayMetrics()
        return MoonClickerDisplayInfo().apply {
            this.displayId = Display.DEFAULT_DISPLAY
            this.name = "Physical Display (Root)"
            this.width = w
            this.height = h
            this.densityDpi = dpi
            this.isPhysical = true
            this.isMirrorActive = true
            this.isManaged = false
            this.canSleep = false
            this.surfaceWidth = w
            this.surfaceHeight = h
        }
    }

    override fun getDisplayInfos(): Array<MoonClickerDisplayInfo> =
        listOfNotNull(getDisplayInfo(Display.DEFAULT_DISPLAY)).toTypedArray()

    override fun debug(input: String?): String {
        val st = screencapEngine.stats()
        return "root-mode(screencap=${st.lastMode},rawOk=${st.rawSuccesses}/${st.rawAttempts},avgRawMs=${st.avgRawMs},pngFb=${st.pngFallbacks},circuitOpen=${st.circuitOpen})"
    }

    override fun destroy() {
        runCatching { framePump.shutdown() }
            .onFailure { Timber.w(it, "RootMoonClickerService framePump.shutdown failed") }
        runCatching { screencapEngine.reset() }
            .onFailure { Timber.w(it, "RootMoonClickerService screencapEngine.reset failed") }
        closeSharedShell()
    }

    private fun parseUiAutomatorXmlToJson(xml: String): String = Companion.parseUiAutomatorXmlToJson(xml)

    companion object {
        private val BOUNDS_REGEX = Regex("""\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]""")
        internal const val MAX_XML_CHARS = 8 * 1024 * 1024
        internal const val MAX_XML_NODES = 10_000
        internal const val MAX_XML_DEPTH = 128

        internal fun isSafeShellArg(value: String?): Boolean {
            if (value == null) return false
            val trimmed = value.trim()
            return trimmed.isNotEmpty() && !value.any { it.code < 0x20 || it == '\u007f' }
        }

        internal fun parseUiAutomatorXmlToJson(xml: String): String {
            if (xml.isBlank() || xml.length > MAX_XML_CHARS) {
                if (xml.length > MAX_XML_CHARS) {
                    Timber.w("uiautomator XML exceeded %d chars (%d); rejecting", MAX_XML_CHARS, xml.length)
                }
                return "[]"
            }
            return runCatching {
                val factory = XmlPullParserFactory.newInstance()
                val parser = factory.newPullParser()
                parser.setInput(StringReader(xml))
                val stack = ArrayDeque<JSONObject>()
                var skippedDepth = 0
                var nodeCount = 0
                var rootNode: JSONObject? = null
                var rootPackage: String? = null
                var event = parser.eventType
                while (event != XmlPullParser.END_DOCUMENT) {
                    if (event == XmlPullParser.START_TAG && parser.name == "node") {
                        if (skippedDepth > 0 || nodeCount >= MAX_XML_NODES || stack.size >= MAX_XML_DEPTH) {
                            skippedDepth++
                        } else {
                            nodeCount++
                            val boundsStr = parser.getAttributeValue(null, "bounds").orEmpty()
                            val m = BOUNDS_REGEX.find(boundsStr)
                            val left = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
                            val top = m?.groupValues?.get(2)?.toIntOrNull() ?: 0
                            val right = m?.groupValues?.get(3)?.toIntOrNull() ?: 0
                            val bottom = m?.groupValues?.get(4)?.toIntOrNull() ?: 0
                            val width = (right.toLong() - left.toLong()).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                            val height = (bottom.toLong() - top.toLong()).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                            val cx = ((left.toLong() + right.toLong()) / 2L).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                            val cy = ((top.toLong() + bottom.toLong()) / 2L).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
                            val pkg = parser.getAttributeValue(null, "package")
                            if (rootPackage == null && !pkg.isNullOrBlank()) rootPackage = pkg
                            val obj = JSONObject().apply {
                                parser.getAttributeValue(null, "class")?.takeIf { it.isNotEmpty() }?.let { put("class", it) }
                                parser.getAttributeValue(null, "text")?.takeIf { it.isNotEmpty() }?.let { put("text", it) }
                                parser.getAttributeValue(null, "resource-id")?.takeIf { it.isNotEmpty() }?.let { put("id", it) }
                                parser.getAttributeValue(null, "content-desc")?.takeIf { it.isNotEmpty() }?.let { put("desc", it) }
                                put("x", left)
                                put("y", top)
                                put("w", width)
                                put("h", height)
                                put("cx", cx)
                                put("cy", cy)
                                put("clickable", parser.getAttributeValue(null, "clickable") == "true")
                                put("long_clickable", parser.getAttributeValue(null, "long-clickable") == "true")
                                put("checkable", parser.getAttributeValue(null, "checkable") == "true")
                                put("checked", parser.getAttributeValue(null, "checked") == "true")
                                put("enabled", parser.getAttributeValue(null, "enabled") != "false")
                                put("focusable", parser.getAttributeValue(null, "focusable") == "true")
                                put("focused", parser.getAttributeValue(null, "focused") == "true")
                                put("selected", parser.getAttributeValue(null, "selected") == "true")
                                put("scrollable", parser.getAttributeValue(null, "scrollable") == "true")
                                put("editable", false)
                                put("visible", true)
                                put("children", JSONArray())
                            }
                            if (stack.isNotEmpty()) {
                                stack.last().getJSONArray("children").put(obj)
                            } else {
                                rootNode = obj
                            }
                            stack.addLast(obj)
                        }
                    } else if (event == XmlPullParser.END_TAG && parser.name == "node") {
                        if (skippedDepth > 0) {
                            skippedDepth--
                        } else if (stack.isNotEmpty()) {
                            stack.removeLast()
                        }
                    }
                    event = parser.next()
                }
                if (rootNode == null) {
                    "[]"
                } else {
                    val window = JSONObject().apply {
                        put("type", "application")
                        rootPackage?.let { put("package", it) }
                        put("root", rootNode)
                    }
                    JSONArray().put(window).toString()
                }
            }.onFailure { Timber.w(it, "Failed to parse uiautomator XML view tree") }
                .getOrDefault("[]")
        }

        private const val MAX_READER_THREADS = 16
        internal const val DEFAULT_MAX_PROCESS_BYTES: Long = 64L * 1024L * 1024L

        // 有界守护线程池用于异步排空子进程 stdout，防止异常挂起导致线程无限增长
        private val processReaderExecutor: ExecutorService = ThreadPoolExecutor(
            0,
            MAX_READER_THREADS,
            60L,
            TimeUnit.SECONDS,
            SynchronousQueue(),
        ) { r ->
            Thread(r, "RootProcessReader").apply { isDaemon = true }
        }

        /**
         * 带真实超时与字节上限保护的子进程输出读取：先异步有界读取 stdout 防止管道写满死锁与 OOM，
         * 超限或超时立即强杀子进程并有限等待回收僵尸进程。
         */
        internal fun readProcessBytesWithTimeout(
            proc: Process,
            timeoutMs: Long,
            maxBytes: Long = DEFAULT_MAX_PROCESS_BYTES,
        ): Pair<Boolean, ByteArray> {
            val safeLimit = maxBytes.coerceAtLeast(1L)
            val overflowed = java.util.concurrent.atomic.AtomicBoolean(false)
            val readerFuture = try {
                processReaderExecutor.submit<ByteArray> {
                    proc.inputStream.use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var total = 0L
                        while (!Thread.currentThread().isInterrupted) {
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > safeLimit) {
                                overflowed.set(true)
                                proc.destroyForcibly()
                                return@submit ByteArray(0)
                            }
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                }
            } catch (e: RejectedExecutionException) {
                Timber.w(e, "RootProcessReader pool saturated, aborting child process")
                proc.destroyForcibly()
                runCatching { proc.waitFor(200L, TimeUnit.MILLISECONDS) }
                return false to ByteArray(0)
            }
            return try {
                val finished = proc.waitFor(timeoutMs.coerceAtLeast(1L), TimeUnit.MILLISECONDS)
                if (!finished || overflowed.get()) {
                    if (overflowed.get()) {
                        Timber.w("Root child process output exceeded %d bytes; aborted", safeLimit)
                    }
                    proc.destroyForcibly()
                    readerFuture.cancel(true)
                    runCatching { proc.waitFor(200L, TimeUnit.MILLISECONDS) }
                    false to ByteArray(0)
                } else {
                    val bytes = runCatching { readerFuture.get(1_000L, TimeUnit.MILLISECONDS) }
                        .onFailure { Timber.w(it, "Failed to collect root child process stdout") }
                        .getOrDefault(ByteArray(0))
                    if (overflowed.get()) false to ByteArray(0) else true to bytes
                }
            } catch (t: Throwable) {
                proc.destroyForcibly()
                readerFuture.cancel(true)
                runCatching { proc.waitFor(200L, TimeUnit.MILLISECONDS) }
                if (t is InterruptedException) {
                    Thread.currentThread().interrupt()
                }
                false to ByteArray(0)
            } finally {
                if (proc.isAlive) {
                    proc.destroyForcibly()
                    runCatching { proc.waitFor(200L, TimeUnit.MILLISECONDS) }
                }
            }
        }

        fun isRootAvailable(): Boolean {
            val (code, out) = runSu("id")
            return code == 0 && out.contains("uid=0")
        }

        // 常驻交互式 su 会话：复用底层进程避免高频点击/按键反复 fork su 的 50~150ms 延迟
        private val sharedRootShell = PersistentShellSession(
            shellCommand = listOf("su"),
            readerExecutor = processReaderExecutor,
        )

        fun closeSharedShell() {
            runCatching { sharedRootShell.close() }
                .onFailure { Timber.w(it, "Failed to close shared root shell") }
        }

        fun runSu(command: String, timeoutSeconds: Long = 5): Pair<Int, String> {
            if (command.indexOf(' ') >= 0) {
                return -1 to "invalid command (contains NUL)"
            }
            val timeoutMs = timeoutSeconds.coerceIn(1L, 300L) * 1_000L
            val persistent = sharedRootShell.exec(command, timeoutMs)
            if (persistent.first != -1 || persistent.second == "timeout") {
                return persistent
            }
            // 常驻通道异常退出时回退单次 su -c，保证兼容性
            return runCatching {
                val proc = ProcessBuilder("su", "-c", command)
                    .redirectErrorStream(true)
                    .start()
                val (finished, bytes) = readProcessBytesWithTimeout(proc, timeoutMs)
                if (!finished) {
                    -1 to "timeout"
                } else {
                    proc.exitValue() to bytes.toString(Charsets.UTF_8)
                }
            }.getOrElse { -1 to (it.message ?: "su failed") }
        }

        fun applyWmResolution(width: Int, height: Int, densityDpi: Int): Pair<Boolean, String> {
            if (width !in 1..16_384 || height !in 1..16_384 || densityDpi !in 72..2_400) {
                return false to "invalid resolution parameters: ${width}x${height} @ ${densityDpi}dpi"
            }
            val (code, out) = runSu("wm size ${width}x${height} && wm density $densityDpi")
            return (code == 0) to out.trim()
        }

        fun resetWmResolution(): Pair<Boolean, String> {
            val (code, out) = runSu("wm size reset && wm density reset")
            return (code == 0) to out.trim()
        }

        fun queryCurrentScreenSummary(context: Context): String {
            return runCatching {
                val dm = context.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
                    ?: return "1080×1920 (420 dpi)"
                val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return "1080×1920 (420 dpi)"
                val size = Point()
                val metrics = DisplayMetrics()
                @Suppress("DEPRECATION")
                display.getRealSize(size)
                @Suppress("DEPRECATION")
                display.getRealMetrics(metrics)
                "${size.x}×${size.y} (${metrics.densityDpi} dpi)"
            }.getOrDefault("unknown")
        }

        private fun shellEscape(s: String): String = "'" + s.replace("'", "'\\''") + "'"
    }
}
