package com.xaxaxax.moonclicker.workbench

import android.content.Context
import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.engine.ReplSession
import com.xaxaxax.moonclicker.engine.ReplTarget
import com.xaxaxax.moonclicker.engine.ScriptEngine
import com.xaxaxax.moonclicker.engine.ScriptRun
import com.xaxaxax.moonclicker.engine.ScriptStartResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * AUD-B51 契约单测：
 * 1. McpViewTree 畸形 JSON/非原始类型字段容错、迭代 DFS 输出一致性与深嵌套/节点数防栈溢出预算；
 * 2. DisplayScreenshot 异常路径对称释放物理屏镜像；
 * 3. ScriptEngine.start / ReplSession.open 启动异常后对称注销与清理，不遗留 DisplayBusy 死锁。
 */
class EngineAndWorkbenchHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `compactViewTree formats standard hierarchy in exact pre-order`() {
        val json = """
            [
              {
                "type": "application",
                "package": "com.example",
                "title": "Example",
                "root": {
                  "class": "android.widget.FrameLayout",
                  "visible": true,
                  "children": [
                    {
                      "class": "android.widget.Button",
                      "text": "OK",
                      "id": "com.example:id/ok",
                      "cx": 540,
                      "cy": 1200,
                      "clickable": true,
                      "visible": true
                    },
                    {
                      "class": "android.widget.TextView",
                      "text": "Hidden",
                      "visible": false
                    },
                    {
                      "class": "android.widget.TextView",
                      "text": "Disabled",
                      "cx": 100,
                      "cy": 200,
                      "enabled": false,
                      "visible": true
                    }
                  ]
                }
              }
            ]
        """.trimIndent()

        val output = compactViewTree(json)
        val expected = """
            [application] com.example "Example"
              Button "OK" id=ok @540,1200 clickable
              TextView "Disabled" @100,200 disabled
        """.trimIndent() + "\n"
        assertEquals(expected, output)
    }

    @Test
    fun `compactViewTree tolerates malformed JSON and non-primitive fields`() {
        assertEquals("", compactViewTree(""))
        assertEquals("", compactViewTree("   "))
        assertEquals("", compactViewTree("{not-json"))
        assertEquals("", compactViewTree("""{"not":"an array"}"""))

        val weirdFields = """
            [
              "not-an-object",
              {
                "type": {"bad": true},
                "package": "com.test",
                "root": {
                  "class": "android.widget.Button",
                  "text": {"nested": 1},
                  "cx": [1, 2],
                  "cy": 88,
                  "clickable": true,
                  "visible": true
                }
              }
            ]
        """.trimIndent()
        val out = compactViewTree(weirdFields)
        assertTrue(out.contains("[window] com.test"))
        assertTrue(out.contains("Button @0,88 clickable"))
    }

    @Test
    fun `compactViewTree handles deep tree iteratively and enforces node budget`() {
        // 构造 160 层深嵌套节点，验证不触发 StackOverflowError 且受 maxDepth/maxNodes 约束
        val sb = StringBuilder()
        sb.append("""[{"type":"application","root":""")
        val depth = 160
        repeat(depth) { i ->
            sb.append("""{"class":"android.view.View","text":"n$i","cx":1,"cy":2,"visible":true,"children":[""")
        }
        sb.append("""{"class":"android.view.View","text":"leaf","cx":1,"cy":2,"visible":true}""")
        repeat(depth) { sb.append("]}") }
        sb.append("}]")

        val truncated = compactViewTree(sb.toString(), maxDepth = 50, maxNodes = 10)
        assertTrue(truncated.contains("n0"))
        assertTrue(truncated.contains("... (truncated)"))
        assertFalse(truncated.contains("leaf"))
    }

    @Test
    fun `captureFrame releases acquired physical mirror when getDisplaySurfaceSize throws`() = runBlocking {
        val service = mockk<IMoonClickerService>(relaxed = true)
        every { service.isDisplayMirrorActive(0) } returns false
        every { service.acquireDisplayMirror(0) } returns true
        every { service.getDisplaySurfaceSize(0) } throws RuntimeException("binder died")

        val failure = runCatching { captureFrame(service, displayId = 0, maxEdge = 720) }.exceptionOrNull()
        assertTrue(failure is RuntimeException)
        verify(exactly = 1) { service.releaseDisplayMirror(0) }
    }

    @Test
    fun `ScriptEngine start unregisters instance when launch throws`() {
        val context = mockk<Context>(relaxed = true)
        val service = mockk<IMoonClickerService>(relaxed = true)
        val displayId = 987654
        every { service.getDisplaySurfaceSize(displayId) } throws RuntimeException("service unavailable")

        val result = ScriptEngine.start(
            context = context,
            service = service,
            run = ScriptRun(
                scriptId = "test-launch-throw",
                scriptDir = tempFolder.newFolder("script_throw"),
                displayId = displayId,
                hasVision = false,
            ),
            onNotify = { _, _ -> },
            onOpenUri = {},
        )

        assertTrue("Expected Failed, got $result", result is ScriptStartResult.Failed)
        assertTrue(
            "Failed engine must be unregistered to avoid DisplayBusy leak",
            ScriptEngine.instances.value.none { it.run.displayId == displayId },
        )
    }

    @Test
    fun `ReplSession open returns failure cleanly when launch throws`() {
        val context = mockk<Context>(relaxed = true)
        val service = mockk<IMoonClickerService>(relaxed = true)
        val displayId = 987655
        every { service.getDisplaySurfaceSize(displayId) } throws RuntimeException("service unavailable")

        val result = ReplSession.open(
            context = context,
            service = service,
            target = ReplTarget(
                displayId = displayId,
                baseDir = tempFolder.newFolder("repl_throw"),
                hasVision = false,
            ),
            onNotify = { _, _ -> },
            onOpenUri = {},
        )

        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is RuntimeException)
    }
}
