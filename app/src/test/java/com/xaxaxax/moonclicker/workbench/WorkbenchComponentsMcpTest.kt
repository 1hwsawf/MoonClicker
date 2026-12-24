package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.core.CustomComponentManager
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptLogLine
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 扩展组件与内置引擎 MCP 三端对齐契约测试（AUD-B9）：
 * 1. `CustomComponentManager` 严格拦截 `../` 路径穿越、空 ID 与不存在删除（返回 false），删除成功落盘 `_system_components` 日志；
 * 2. `list_components` 返回 OCR / 皮卡鱼 NNUE / 自定义组件与持久化组件日志；
 * 3. `delete_component` 对称删除自定义组件并记入 `McpAuditStore` 的 `COMPONENT` 审计分类。
 */
class WorkbenchComponentsMcpTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun stubRunner() = object : ScriptRunner, ScriptStream {
        override fun isRunning(scriptId: String) = false
        override suspend fun start(script: Script) = ScriptStartOutcome.Started
        override suspend fun startOnDisplay(script: Script, displayId: Int) = ScriptStartOutcome.Started
        override suspend fun stop(scriptId: String?) = Unit
        override val logLines: Flow<ScriptLogLine> = emptyFlow()
        override val sharedData: Flow<Map<String, Map<String, Any>>> = flowOf(emptyMap())
        override val runningScriptIds: Flow<List<String>> = flowOf(emptyList())
    }

    private suspend fun io.ktor.client.HttpClient.callMcpTool(
        name: String,
        arguments: JsonObject = buildJsonObject {},
    ): Pair<Boolean, String> {
        val payload = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", "tools/call")
            putJsonObject("params") {
                put("name", name)
                put("arguments", arguments)
            }
        }
        val resp = post("/mcp") {
            contentType(ContentType.Application.Json)
            setBody(payload.toString())
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        val result = Json.parseToJsonElement(resp.bodyAsText()).jsonObject["result"]!!.jsonObject
        val isError = result["isError"]?.jsonPrimitive?.booleanOrNull == true
        val text = result["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content
        return isError to text
    }

    @Test
    fun listAndDeleteComponent_persistsLogsAndAuditsAndBlocksPathTraversal() = runTest {
        val scriptsRoot = tempFolder.newFolder("scripts")
        val componentsRoot = tempFolder.newFolder("components")
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs"))
        val auditStore = McpAuditStore.forDirectory(tempFolder.newFolder("audit"))

        // 预置一个自定义组件目录
        val compDir = File(componentsRoot, "demo_plugin").apply { mkdirs() }
        File(compDir, "plugin.lua").writeText("return { ok = true }\n", Charsets.UTF_8)

        val manager = CustomComponentManager.forDirectory(componentsRoot, logStore = logStore)
        assertFalse("Traversal delete must be rejected", manager.delete("../escape"))
        assertFalse("Blank delete must be rejected", manager.delete("  "))
        assertFalse("Missing delete must return false", manager.delete("does_not_exist"))

        val controller = object : ExtensionsController {
            override fun snapshot(): ExtensionsSnapshot = ExtensionsSnapshot(
                ocrState = "installed",
                ocrThreads = 4,
                pikafishState = "installed",
                pikafishSizeBytes = 50_308_806L,
                pikafishVerified = true,
                pikafishPartialBytes = 0L,
                customComponents = manager.components.value,
            )

            override fun deleteCustomComponent(componentId: String): Boolean = manager.delete(componentId)
        }
        val runner = stubRunner()

        testApplication {
            application {
                workbenchModule(
                    scriptsRoot = scriptsRoot,
                    scriptRunner = runner,
                    scriptStream = runner,
                    logStore = logStore,
                    auditStore = auditStore,
                    extensionsController = controller,
                )
            }

            // 1. 查询扩展组件与引擎状态
            val (listErr, listText) = client.callMcpTool("list_components")
            assertFalse("list_components should succeed: $listText", listErr)
            assertTrue(listText.contains("ocr: state=installed threads=4"))
            assertTrue(listText.contains("pikafish_nnue: state=installed sizeBytes=50308806 verified=true"))
            assertTrue(listText.contains("demo_plugin:"))

            // 2. 路径穿越拦截
            val (travErr, _) = client.callMcpTool(
                "delete_component",
                buildJsonObject { put("id", "../escape") },
            )
            assertTrue("Path traversal must fail", travErr)

            // 3. 正常删除并记录持久化日志
            val (delErr, delText) = client.callMcpTool(
                "delete_component",
                buildJsonObject { put("id", "demo_plugin") },
            )
            assertFalse("delete_component should succeed: $delText", delErr)
            assertTrue(delText.contains("deleted=demo_plugin"))
            assertTrue(delText.contains("COMPONENT_DELETE"))
            assertFalse(compDir.exists())

            // 4. 重复删除返回错误
            val (delAgainErr, _) = client.callMcpTool(
                "delete_component",
                buildJsonObject { put("id", "demo_plugin") },
            )
            assertTrue("Deleting removed component must fail", delAgainErr)

            // 5. 审计日志校验
            val audits = auditStore.readRecent(limit = 20)
            assertTrue(audits.any { it.tool == "delete_component" && it.category == "COMPONENT" && it.success })
            assertTrue(audits.any { it.tool == "delete_component" && it.category == "COMPONENT" && !it.success })
        }
    }
}
