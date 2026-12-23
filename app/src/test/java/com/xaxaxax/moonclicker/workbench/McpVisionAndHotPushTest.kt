package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.engine.ReplResult
import com.xaxaxax.moonclicker.engine.ReplStatus
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.ReplChunk
import com.xaxaxax.moonclicker.script.ReplInfo
import com.xaxaxax.moonclicker.script.ReplLogLine
import com.xaxaxax.moonclicker.script.ReplState
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptLogLine
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import com.xaxaxax.moonclicker.script.TemplateRoi
import com.xaxaxax.moonclicker.vision.MultiColorVerifier
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import javax.imageio.ImageIO

class McpVisionAndHotPushTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    private fun makePatternPng(width: Int = 40, height: Int = 40): ByteArray {
        val img = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        for (y in 0 until height) {
            for (x in 0 until width) {
                img.setRGB(x, y, Color(20, 20, 20).rgb)
            }
        }
        // 放置 3 点特征：基准点 (12, 16) = #FF2200, (+4, 0) = #00CC44, (+2, +5) = #1166EE
        img.setRGB(12, 16, Color(0xFF, 0x22, 0x00).rgb)
        img.setRGB(16, 16, Color(0x00, 0xCC, 0x44).rgb)
        img.setRGB(14, 21, Color(0x11, 0x66, 0xEE).rgb)
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    @Test
    fun `MultiColorVerifier matches multi-point pattern with ROI and bias support`() {
        val png = makePatternPng(40, 40)

        val exact = MultiColorVerifier.verifyPng(
            pngBytes = png,
            firstColorRaw = "0xFF2200",
            offsetsRaw = "4|0|0x00CC44,2|5|#1166EE",
            tolerance = 5,
        ).getOrThrow()
        assertTrue(exact.found)
        assertEquals(12, exact.matchedX)
        assertEquals(16, exact.matchedY)
        assertEquals(0, exact.maxChannelDelta)
        assertEquals(3, exact.samples.size)

        // 偏色与容差匹配
        val biasMatch = MultiColorVerifier.verifyPng(
            pngBytes = png,
            firstColorRaw = "#FA2505-#0A0A0A",
            offsetsRaw = "4|0|0x05CA40|8,2|5|0x1166EE",
            tolerance = 4,
            roi = TemplateRoi(10, 10, 20, 20),
        ).getOrThrow()
        assertTrue(biasMatch.found)
        assertEquals(12, biasMatch.matchedX)
        assertEquals(16, biasMatch.matchedY)

        // ROI 外不应命中
        val missRoi = MultiColorVerifier.verifyPng(
            pngBytes = png,
            firstColorRaw = "0xFF2200",
            offsetsRaw = "4|0|0x00CC44",
            tolerance = 5,
            roi = TemplateRoi(0, 0, 10, 10),
        ).getOrThrow()
        assertFalse(missRoi.found)
    }

    @Test
    fun `MCP verify_multi_color, push_and_run_script, and read_script_source work end-to-end with audit`() =
        testApplication {
            val scriptsRoot = tmp.newFolder("scripts")
            val logStore = PersistentLogStore.forDirectory(tmp.newFolder("logs"))
            val auditStore = McpAuditStore.forDirectory(tmp.newFolder("audit"))
            val livePng = makePatternPng(40, 40)

            // 预置一个带图片资产的脚本，验证 script:// 离线多点找色
            val assetScriptDir = File(scriptsRoot, "asset_demo").apply { mkdirs() }
            File(assetScriptDir, "script.json").writeText("""{"uniqueId":"u-asset","name":"Asset Demo"}""")
            File(assetScriptDir, "main.lua").writeText("log('init')\n")
            File(assetScriptDir, "sample.png").writeBytes(livePng)

            val runningIds = mutableSetOf<String>()
            val startedLog = mutableListOf<String>()
            val stoppedLog = mutableListOf<String>()

            val runner = object : ScriptRunner {
                override fun isRunning(scriptId: String): Boolean = scriptId in runningIds
                override suspend fun start(script: Script): ScriptStartOutcome {
                    if (script.id in runningIds) return ScriptStartOutcome.AlreadyRunning
                    runningIds.add(script.id)
                    startedLog.add(script.id)
                    return ScriptStartOutcome.Started
                }
                override suspend fun startOnDisplay(script: Script, displayId: Int): ScriptStartOutcome = start(script)

                override suspend fun stop(scriptId: String?) {
                    if (scriptId == null) {
                        stoppedLog.addAll(runningIds)
                        runningIds.clear()
                    } else if (runningIds.remove(scriptId)) {
                        stoppedLog.add(scriptId)
                    }
                }
            }

            val stream = object : ScriptStream {
                override val logLines: Flow<ScriptLogLine> = emptyFlow()
                override val sharedData: Flow<Map<String, Map<String, Any>>> = emptyFlow()
                override val runningScriptIds: Flow<List<String>> = emptyFlow()
            }

            val displaySource = object : DisplaySource {
                override suspend fun getDisplays(): List<WorkbenchDisplaySummary> =
                    listOf(WorkbenchDisplaySummary(0, "Physical", 40, 40, isVirtual = false))
                override suspend fun screenshot(displayId: Int, maxEdge: Int): Result<DisplayScreenshot> =
                    Result.success(DisplayScreenshot(livePng, 40, 40, 40, 40))
            }

            val repl: ReplRunner? = null

            application {
                workbenchModule(
                    scriptsRoot = scriptsRoot,
                    scriptRunner = runner,
                    scriptStream = stream,
                    displaySource = displaySource,
                    repl = repl,
                    logStore = logStore,
                    auditStore = auditStore,
                )
            }

            // 1. 在线实时截屏多点找色
            val liveResp = callMcpTool(
                "verify_multi_color",
                """{"displayId":0,"firstColor":"0xFF2200","offsets":"4|0|0x00CC44,2|5|0x1166EE","tolerance":4}""",
            )
            val liveText = extractToolText(liveResp)
            assertTrue("Expected live match: $liveText", liveText.contains("found=true"))
            assertTrue(liveText.contains("matched=(12,16)"))
            assertTrue(liveText.contains("color.find("))

            // 2. 离线 script:// 资产多点找色
            val assetResp = callMcpTool(
                "verify_multi_color",
                """{"uri":"script://asset_demo/sample.png","firstColor":"#FF2200","offsets":"4|0|#00CC44"}""",
            )
            val assetText = extractToolText(assetResp)
            assertTrue("Expected asset match: $assetText", assetText.contains("found=true"))
            assertTrue(assetText.contains("source=script://asset_demo/sample.png"))

            // 3. 热推新建脚本并自动启动
            val pushResp = callMcpTool(
                "push_and_run_script",
                """{"scriptId":"hot_job","name":"Hot Job","code":"log('v1')","run":true}""",
            )
            val pushText = extractToolText(pushResp)
            assertTrue("Expected push & start: $pushText", pushText.contains("Pushed and started hot_job"))
            assertTrue(pushText.contains("createdNew=true"))
            assertEquals(listOf("hot_job"), startedLog)
            assertTrue(File(scriptsRoot, "hot_job/script.json").isFile)

            // 4. 对称读取源码
            val readResp = callMcpTool("read_script_source", """{"scriptId":"hot_job"}""")
            assertEquals("log('v1')", extractToolText(readResp))

            // 5. 运行中热推更新（自动停旧启新）
            val push2Resp = callMcpTool(
                "push_and_run_script",
                """{"scriptId":"hot_job","code":"log('v2')","run":true,"restartIfRunning":true}""",
            )
            val push2Text = extractToolText(push2Resp)
            assertTrue("Expected restart: $push2Text", push2Text.contains("restarted=true"))
            assertEquals(listOf("hot_job"), stoppedLog)
            assertEquals(2, startedLog.size)
            assertEquals("log('v2')", File(scriptsRoot, "hot_job/main.lua").readText())

            // 6. 路径穿越拦截
            val evilResp = callMcpTool(
                "push_and_run_script",
                """{"scriptId":"../evil","code":"log('bad')"}""",
            )
            assertTrue(evilResp["result"]!!.jsonObject["isError"]!!.jsonPrimitive.boolean)

            // 7. 审计日志记录了 push_and_run_script 且落盘了 HOT_PUSH 日志
            val audits = auditStore.readRecent(limit = 20, toolFilter = "push_and_run_script")
            assertTrue(audits.size >= 2)
            assertTrue(logStore.readLines("hot_job", limit = 10).any { it.contains("HOT_PUSH") })
        }

    private suspend fun ApplicationTestBuilder.callMcpTool(name: String, argsJson: String): JsonObject {
        val resp = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, "application/json")
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":$argsJson}}""")
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        return json.parseToJsonElement(resp.bodyAsText()).jsonObject
    }

    private fun extractToolText(rpc: JsonObject): String =
        rpc["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
}
