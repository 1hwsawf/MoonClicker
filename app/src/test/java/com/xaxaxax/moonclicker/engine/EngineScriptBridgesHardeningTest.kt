package com.xaxaxax.moonclicker.engine

import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.script.LuaErrorFormatter
import com.xaxaxax.moonclicker.script.MultiTouchGestureBridge
import com.xaxaxax.moonclicker.script.ScriptCancellationToken
import com.xaxaxax.moonclicker.script.ScriptCryptoBridge
import com.xaxaxax.moonclicker.script.UnicodeTextInputHelper
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.CopyOnWriteArrayList

class EngineScriptBridgesHardeningTest {

    data class RecordedSwipe(
        val pointerId: Int,
        val displayId: Int,
        val points: IntArray,
        val durationMs: Long,
        val keep: Boolean,
    )

    private fun fakeService(recorded: MutableList<RecordedSwipe>): IMoonClickerService =
        Proxy.newProxyInstance(
            IMoonClickerService::class.java.classLoader,
            arrayOf(IMoonClickerService::class.java),
        ) { _, method, args ->
            if (method.name == "multiTouchSwipe" && args != null) {
                recorded += RecordedSwipe(
                    pointerId = args[0] as Int,
                    displayId = args[1] as Int,
                    points = (args[2] as IntArray).copyOf(),
                    durationMs = args[3] as Long,
                    keep = args[4] as Boolean,
                )
            }
            when (method.returnType) {
                Boolean::class.javaPrimitiveType -> false
                Int::class.javaPrimitiveType -> 0
                Long::class.javaPrimitiveType -> 0L
                else -> null
            }
        } as IMoonClickerService

    @Test
    fun luaErrorFormatterBlocksTraversalOutsideScriptDirAndHandlesBounds() {
        val root = Files.createTempDirectory("lua_err_guard").toFile()
        try {
            val scriptDir = File(root, "script_a").apply { mkdirs() }
            val outsideFile = File(root, "secret.lua").apply {
                writeText("local secret = 'top-secret'\nerror('boom')\n")
            }
            val insideFile = File(scriptDir, "main.lua").apply {
                writeText("local a = 1\nlocal b = 2\nerror('inside')\n")
            }

            // 绝对路径逃逸应被拦截，不泄露 scriptDir 外部源码
            val escapeAbs = LuaErrorFormatter.parse("${outsideFile.absolutePath}:1: boom", scriptDir = scriptDir)
            assertTrue("expected empty context for outside absolute path", escapeAbs.contextLines.isEmpty())

            // 相对 ../ 路径逃逸应被拦截
            val escapeRel = LuaErrorFormatter.parse("${scriptDir.absolutePath}/../secret.lua:1: boom", scriptDir = scriptDir)
            assertTrue("expected empty context for ../ traversal", escapeRel.contextLines.isEmpty())

            // scriptDir 内部文件正常读取，且负数 radius 应被钳制为 0（仅返回目标行）
            val validDiag = LuaErrorFormatter.parse("${insideFile.absolutePath}:2: inside", scriptDir = scriptDir, contextRadius = -5)
            assertEquals(1, validDiag.contextLines.size)
            assertEquals(2, validDiag.contextLines.first().lineNumber)
            assertTrue(validDiag.contextLines.first().isErrorLine)

            // 超大文件（>4MB）应跳过读取防 OOM
            val hugeFile = File(scriptDir, "huge.lua")
            hugeFile.writeBytes(ByteArray((LuaErrorFormatter.MAX_CONTEXT_FILE_BYTES + 128).toInt()) { 'a'.code.toByte() })
            assertTrue(LuaErrorFormatter.readSourceContext(hugeFile, 1, 2).isEmpty())
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun multiTouchRejectsNonFiniteParamsAndExcessivePoints() {
        val recorded = CopyOnWriteArrayList<RecordedSwipe>()
        val bridge = MultiTouchGestureBridge(fakeService(recorded), displayId = 0, sleepFn = { _, _ -> true })

        val nanPinch = String(
            bridge.dispatch("pinch", "{\"cx\":NaN,\"cy\":100,\"startRadius\":10,\"endRadius\":50}"),
            StandardCharsets.UTF_8,
        )
        assertTrue("expected NaN pinch rejected: $nanPinch", nanPinch.contains("\"ok\":false"))

        val infRotate = String(
            bridge.dispatch("rotate", "{\"cx\":100,\"cy\":100,\"radius\":Infinity,\"deltaAngleDeg\":90}"),
            StandardCharsets.UTF_8,
        )
        assertTrue("expected Infinity rotate rejected: $infRotate", infRotate.contains("\"ok\":false"))

        val nanAngle = String(
            bridge.dispatch("rotate", "{\"cx\":100,\"cy\":100,\"radius\":50,\"deltaAngleDeg\":NaN}"),
            StandardCharsets.UTF_8,
        )
        assertTrue("expected NaN angle rejected: $nanAngle", nanAngle.contains("\"ok\":false"))

        val tooManyCoords = (0 until (MultiTouchGestureBridge.MAX_POINTS_PER_STROKE + 1) * 2).joinToString(",")
        val oversizedStroke = String(
            bridge.dispatch("multi_touch", "[{\"id\":1,\"points\":[$tooManyCoords],\"durationMs\":100}]"),
            StandardCharsets.UTF_8,
        )
        assertTrue("expected oversized points rejected: $oversizedStroke", oversizedStroke.contains("\"ok\":false"))
        assertTrue("no swipe should be injected for invalid inputs", recorded.isEmpty())
    }

    @Test
    fun multiTouchStaggeredCancelReleasesEarlierTransientPointers() {
        val recorded = CopyOnWriteArrayList<RecordedSwipe>()
        val token = ScriptCancellationToken()
        val bridge = MultiTouchGestureBridge(
            service = fakeService(recorded),
            displayId = 1,
            sleepFn = { _, _ ->
                // 模拟在第二根手指的 delayMs 等待阶段被取消
                token.cancel()
                false
            },
        )

        val payload = "[" +
            "{\"id\":11,\"points\":[100,200,150,250],\"durationMs\":500,\"delayMs\":0,\"keep\":false}," +
            "{\"id\":12,\"points\":[300,400,350,450],\"durationMs\":500,\"delayMs\":200,\"keep\":false}" +
            "]"
        val resp = String(bridge.dispatch("multi_touch", payload, token), StandardCharsets.UTF_8)
        assertTrue("expected ok response with cancelled=true: $resp", resp.contains("\"ok\":true") && resp.contains("\"cancelled\":true"))

        // 第一根手指注入后，在第二根手指 delayMs 等待被取消时，必须补发第一根手指的 0ms 抬起释放
        assertEquals(2, recorded.size)
        assertEquals(11, recorded[0].pointerId)
        assertEquals(500L, recorded[0].durationMs)
        assertEquals(11, recorded[1].pointerId)
        assertEquals(0L, recorded[1].durationMs)
        assertFalse(recorded[1].keep)
        assertEquals(150, recorded[1].points[0])
        assertEquals(250, recorded[1].points[1])
    }

    @Test
    fun scriptCryptoBridgeClampsLimitEnforcesEqualsCapAndRejectsBadBase64Padding() {
        // 非正数 maxInputBytes 自动钳制为 1，单字节输入仍可正常工作
        val tinyBridge = ScriptCryptoBridge(maxInputBytes = 0)
        val okSingle = String(tinyBridge.dispatch("hex_encode", "A"), StandardCharsets.UTF_8)
        assertTrue("single byte should succeed when maxInputBytes clamped to 1: $okSingle", okSingle.contains("\"ok\":true"))

        // constant_time_equals 强制执行 maxInputBytes 上限
        val cappedBridge = ScriptCryptoBridge(maxInputBytes = 4)
        val eqTooLong = String(cappedBridge.dispatch("constant_time_equals", "12345", "12345"), StandardCharsets.UTF_8)
        assertTrue("constant_time_equals should reject >maxInputBytes: $eqTooLong", eqTooLong.contains("\"ok\":false"))

        // 非 4 字节对齐的异常 Base64 填充（如 "QQ="）应被拒绝
        val badPad = String(cappedBridge.dispatch("base64_decode", "QQ="), StandardCharsets.UTF_8)
        assertTrue("misaligned base64 padding should be rejected: $badPad", badPad.contains("\"ok\":false"))

        // 合法 4 字节对齐填充（"QQ==" -> "A"）保持兼容
        val goodPad = String(cappedBridge.dispatch("base64_decode", "QQ=="), StandardCharsets.UTF_8)
        assertTrue("valid base64 should decode cleanly: $goodPad", goodPad.contains("\"ok\":true") && goodPad.contains("\"A\""))
    }

    @Test
    fun unicodeTextInputFallsBackOnAccessibilityThrowAndSurvivesClipboardRestoreThrow() {
        val pastedTexts = mutableListOf<String>()
        var restoreAttempted = false

        val backend = object : UnicodeTextInputHelper.InputBackend {
            override fun tryAccessibilitySetText(text: String, clearFirst: Boolean): Boolean {
                throw SecurityException("OEM accessibility denied")
            }

            override fun injectAsciiText(text: String): Boolean = false

            override fun getClipboard(): String = "old-clip"

            override fun setClipboard(text: String): Boolean {
                if (text == "old-clip") {
                    restoreAttempted = true
                    throw IllegalStateException("clipboard service busy")
                }
                pastedTexts += text
                return true
            }

            override fun sendSelectAllAndDelete(): Boolean = true
            override fun sendPaste(): Boolean = true
            override fun sendEnter(): Boolean = true
            override fun sleepMs(ms: Long) = Unit
        }

        val ok = UnicodeTextInputHelper.execute(
            text = "你好🌙",
            displayId = 0,
            clearFirst = false,
            restoreClipboard = true,
            submit = false,
            backend = backend,
            hasAccessibilitySetter = true,
        )

        assertTrue("should fall back to clipboard paste and succeed even if restore throws", ok)
        assertEquals(listOf("你好🌙"), pastedTexts)
        assertTrue("clipboard restore should have been attempted", restoreAttempted)
    }
}
