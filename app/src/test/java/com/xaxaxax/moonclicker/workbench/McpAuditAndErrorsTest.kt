package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.engine.ReplResult
import com.xaxaxax.moonclicker.engine.ReplStatus
import com.xaxaxax.moonclicker.script.ReplChunk
import com.xaxaxax.moonclicker.script.ReplInfo
import com.xaxaxax.moonclicker.script.ReplLogLine
import com.xaxaxax.moonclicker.script.ReplState
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptLogLine
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class McpAuditAndErrorsTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun auditStore_persistsRedactsFiltersTrimsAndClearsSymmetrically() {
        val dir = tempFolder.newFolder("audit_store")
        val store = McpAuditStore.forDirectory(dir, maxEntries = 3, maxBytes = 64 * 1024)

        val sensitiveArgs = buildJsonObject {
            put("scriptId", "s1")
            put("pngBase64", "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwC")
            put("token", "super-secret-token")
            put("code", "a".repeat(120))
        }
        val rec1 = store.record("save_script_template", sensitiveArgs, success = true, durationMs = 12)
        assertTrue(rec1.argsSummary.contains("pngBase64=<redacted:"))
        assertTrue(rec1.argsSummary.contains("token=<redacted:"))
        assertFalse(rec1.argsSummary.contains("super-secret-token"))
        assertTrue(rec1.argsSummary.contains("…(120c)"))

        store.record("start_script", buildJsonObject { put("scriptId", "s1") }, success = true, durationMs = 5)
        store.record("tap", buildJsonObject { put("displayId", 0) }, success = false, durationMs = 2, errorCode = McpErrorCode.INVALID_ARGUMENT, detail = "Missing integer argument: x")
        // 超出 maxEntries=3，最旧一条被滚动裁剪
        store.record("stop_script", buildJsonObject { put("scriptId", "s1") }, success = true, durationMs = 4)

        // 重建实例验证跨重启持久化可读
        val reloaded = McpAuditStore.forDirectory(dir, maxEntries = 3, maxBytes = 64 * 1024)
        val recent = reloaded.readRecent(limit = 10)
        assertEquals(3, recent.size)
        assertEquals("stop_script", recent[0].tool)
        assertEquals("tap", recent[1].tool)
        assertEquals("start_script", recent[2].tool)

        val errorsOnly = reloaded.readRecent(onlyErrors = true)
        assertEquals(1, errorsOnly.size)
        assertEquals(McpErrorCode.INVALID_ARGUMENT.name, errorsOnly[0].errorCode)

        val byTool = reloaded.readRecent(toolFilter = "start_script")
        assertEquals(1, byTool.size)

        assertTrue(reloaded.clear())
        assertTrue(reloaded.readRecent().isEmpty())
    }

    @Test
    fun mcpRoutes_returnsStandardizedErrorCodesAndPersistsAuditTrail() = runTest {
        val scriptsRoot = tempFolder.newFolder("mcp_scripts")
        val demoDir = File(scriptsRoot, "demo").apply { mkdirs() }
        File(demoDir, "script.json").writeText("""{"name":"Demo"}""")
        File(demoDir, "main.lua").writeText("log('hi')")

        val auditDir = tempFolder.newFolder("mcp_audit")
        val auditStore = McpAuditStore.forDirectory(auditDir)

        val runner = object : ScriptRunner, ScriptStream {
            override fun isRunning(scriptId: String) = false
            override suspend fun start(script: Script) = ScriptStartOutcome.Started
            override suspend fun startOnDisplay(script: Script, displayId: Int) = ScriptStartOutcome.Started
            override suspend fun stop(scriptId: String?) = Unit
            override val logLines: Flow<ScriptLogLine> = emptyFlow()
            override val sharedData: Flow<Map<String, Map<String, Any>>> = flowOf(emptyMap())
            override val runningScriptIds: Flow<List<String>> = flowOf(emptyList())
        }
        val displays = object : DisplaySource {
            override suspend fun getDisplays() = listOf(WorkbenchDisplaySummary(0, "Main", 1080, 2400, isVirtual = false))
            override suspend fun touch(displayId: Int, points: IntArray, durationMs: Long) = Result.success(Unit)
        }
        val repl = object : ReplRunner {
            override val state = MutableStateFlow<List<ReplState>>(emptyList())
            override val logLines = MutableSharedFlow<ReplLogLine>(extraBufferCapacity = 8)
            override val chunks = MutableSharedFlow<ReplChunk>(extraBufferCapacity = 8)
            override val sharedData: Flow<Map<String, Map<String, Any>>> = flowOf(emptyMap())
            override suspend fun open(displayId: Int, scriptId: String?): Result<ReplInfo> {
                val info = ReplInfo("r1", displayId, scriptId)
                state.value = listOf(ReplState(info))
                return Result.success(info)
            }
            override suspend fun reset(id: String): Result<ReplInfo>? = state.value.firstOrNull { it.info.id == id }?.let { Result.success(it.info) }
            override suspend fun close(id: String): Boolean = true
            override suspend fun eval(id: String, code: String, client: String) =
                if (code.contains("boom")) ReplResult(ReplStatus.ERROR, "lua boom") else ReplResult(ReplStatus.OK, "42")
            override fun interrupt(id: String): Boolean = true
        }

        testApplication {
            application {
                workbenchModule(
                    scriptsRoot = scriptsRoot,
                    scriptRunner = runner,
                    scriptStream = runner,
                    displaySource = displays,
                    repl = repl,
                    auditStore = auditStore,
                )
            }

            suspend fun callTool(name: String, argsJson: String): JsonObject {
                val resp = client.post("/mcp") {
                    contentType(ContentType.Application.Json)
                    setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"$name","arguments":$argsJson}}""")
                }
                assertEquals(HttpStatusCode.OK, resp.status)
                return Json.parseToJsonElement(resp.bodyAsText()).jsonObject["result"]!!.jsonObject
            }

            // 1. 关键写操作成功调用 -> 自动落盘审计
            val startRes = callTool("start_script", """{"scriptId":"demo"}""")
            assertTrue(startRes["isError"] == null)

            // 2. 缺参错误 -> 返回标准化 INVALID_ARGUMENT 并落盘审计
            val missingArgRes = callTool("tap", """{"displayId":0}""")
            assertEquals("true", missingArgRes["isError"]!!.jsonPrimitive.content)
            assertEquals(McpErrorCode.INVALID_ARGUMENT.name, missingArgRes["errorCode"]!!.jsonPrimitive.content)
            assertEquals(
                McpErrorCode.INVALID_ARGUMENT.name,
                missingArgRes["error"]!!.jsonObject["code"]!!.jsonPrimitive.content,
            )

            // 3. 路径穿越安全违规 -> 返回标准化 SECURITY_VIOLATION
            val secRes = callTool("get_script_asset", """{"scriptId":"demo","path":"../secret.png"}""")
            assertEquals("true", secRes["isError"]!!.jsonPrimitive.content)
            assertEquals(McpErrorCode.SECURITY_VIOLATION.name, secRes["errorCode"]!!.jsonPrimitive.content)

            // 4. REPL 执行失败 -> 返回标准化 EXECUTION_FAILED 并落盘
            val replErr = callTool("repl_eval", """{"code":"boom()"}""")
            assertEquals("true", replErr["isError"]!!.jsonPrimitive.content)
            assertEquals(McpErrorCode.EXECUTION_FAILED.name, replErr["errorCode"]!!.jsonPrimitive.content)

            // 5. 通过 MCP get_mcp_audit_logs 与 HTTP GET /mcp/audit 读取审计轨迹
            val mcpAudit = callTool("get_mcp_audit_logs", """{"limit":10}""")
            val auditText = mcpAudit["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
            assertTrue(auditText.contains("start_script"))
            assertTrue(auditText.contains("INVALID_ARGUMENT"))
            assertTrue(auditText.contains("SECURITY_VIOLATION"))
            assertTrue(auditText.contains("EXECUTION_FAILED"))

            val httpAuditResp = client.get("/mcp/audit?onlyErrors=true")
            assertEquals(HttpStatusCode.OK, httpAuditResp.status)
            val errArray = Json.parseToJsonElement(httpAuditResp.bodyAsText()).jsonArray
            assertEquals(3, errArray.size)

            // 6. 对称清空（HTTP DELETE /mcp/audit）
            assertEquals(HttpStatusCode.OK, client.delete("/mcp/audit").status)
            assertTrue(auditStore.readRecent().isEmpty())
        }
    }
}
