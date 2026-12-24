package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.script.BootAutoStartCoordinator
import com.xaxaxax.moonclicker.script.BootAutoStartPhase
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
 * 开机自启 MCP 三端对齐契约测试（AUD-B7）：
 * 1. `get_boot_autostart` 返回配置、实时状态机阶段与持久化 `_system_boot` 日志；
 * 2. `set_boot_autostart` 校验参数与脚本路径（拦截路径穿越与不存在脚本）并写入审计日志；
 * 3. `cancel_boot_autostart` 对称取消活跃等待并落盘审计日志。
 */
class WorkbenchBootAutoStartMcpTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private class FakeBootAutoStartController(
        private val logStore: PersistentLogStore,
    ) : BootAutoStartController {
        var enabled: Boolean = false
        var requireNetwork: Boolean = true
        var targetScriptId: String = ""
        var phase: BootAutoStartPhase = BootAutoStartPhase.WAITING_FOR_NETWORK
        var detail: String = "等待网络连接"
        var scriptName: String? = "demo"
        var isActive: Boolean = true

        override fun snapshot(): BootAutoStartSnapshot = BootAutoStartSnapshot(
            enabled = enabled,
            requireNetwork = requireNetwork,
            targetScriptId = targetScriptId,
            phase = phase,
            detail = detail,
            scriptName = scriptName,
            updatedAtMs = 1_700_000_000_000L,
            isActive = isActive,
        )

        override fun updateConfig(
            enabled: Boolean?,
            requireNetwork: Boolean?,
            targetScriptId: String?,
        ): BootAutoStartSnapshot {
            if (enabled != null) this.enabled = enabled
            if (requireNetwork != null) this.requireNetwork = requireNetwork
            if (targetScriptId != null) this.targetScriptId = targetScriptId
            logStore.appendSystem(
                BootAutoStartCoordinator.BOOT_LOG_ID,
                "BOOT_AUTO_START",
                "config updated: enabled=${this.enabled} requireNetwork=${this.requireNetwork} target=${this.targetScriptId}",
            )
            return snapshot()
        }

        override fun cancel(reason: String): BootAutoStartSnapshot {
            phase = BootAutoStartPhase.CANCELLED
            detail = "已取消开机自启（$reason）"
            isActive = false
            logStore.appendSystem(
                BootAutoStartCoordinator.BOOT_LOG_ID,
                "BOOT_AUTO_START",
                "cancelled: $reason",
            )
            return snapshot()
        }
    }

    private fun stubRunner() = object : ScriptRunner, ScriptStream {
        override fun isRunning(scriptId: String) = false
        override suspend fun start(script: Script) = ScriptStartOutcome.Started
        override suspend fun startOnDisplay(script: Script, displayId: Int) = ScriptStartOutcome.Started
        override suspend fun stop(scriptId: String?) = Unit
        override val logLines: Flow<ScriptLogLine> = emptyFlow()
        override val sharedData: Flow<Map<String, Map<String, Any>>> = flowOf(emptyMap())
        override val runningScriptIds: Flow<List<String>> = flowOf(emptyList())
    }

    private suspend fun io.ktor.client.HttpClient.callTool(
        name: String,
        arguments: JsonObject = JsonObject(emptyMap()),
    ): JsonObject {
        val body = buildJsonObject {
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
            setBody(body.toString())
        }
        assertEquals(HttpStatusCode.OK, resp.status)
        return Json.parseToJsonElement(resp.bodyAsText()).jsonObject["result"]!!.jsonObject
    }

    private fun JsonObject.firstText(): String =
        this["content"]!!.jsonArray.first().jsonObject["text"]!!.jsonPrimitive.content

    @Test
    fun getSetCancelBootAutoStart_persistsLogsAndAuditTrail() = runTest {
        val scriptsRoot = tempFolder.newFolder("boot_scripts")
        val demoDir = File(scriptsRoot, "demo_script").apply { mkdirs() }
        File(demoDir, Script.MAIN_FILE).writeText("log('ok')\n")

        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("boot_logs"))
        val auditStore = McpAuditStore.forDirectory(tempFolder.newFolder("boot_audit"))
        logStore.appendSystem(BootAutoStartCoordinator.BOOT_LOG_ID, "BOOT_AUTO_START", "boot sequence started")
        val controller = FakeBootAutoStartController(logStore)
        val runner = stubRunner()

        testApplication {
            application {
                workbenchModule(
                    scriptsRoot = scriptsRoot,
                    scriptRunner = runner,
                    scriptStream = runner,
                    logStore = logStore,
                    auditStore = auditStore,
                    bootAutoStartController = controller,
                )
            }

            // 1. 初始读取：包含配置、活跃阶段与持久化日志
            val initial = client.callTool("get_boot_autostart")
            assertFalse(initial["isError"]?.jsonPrimitive?.booleanOrNull == true)
            val initialText = initial.firstText()
            assertTrue(initialText.contains("enabled=false"))
            assertTrue(initialText.contains("requireNetwork=true"))
            assertTrue(initialText.contains("phase=WAITING_FOR_NETWORK"))
            assertTrue(initialText.contains("boot sequence started"))

            // 2. 更新配置：绑定合法脚本并关闭网络门禁
            val updated = client.callTool(
                "set_boot_autostart",
                buildJsonObject {
                    put("enabled", true)
                    put("requireNetwork", false)
                    put("targetScriptId", "demo_script")
                },
            )
            assertFalse(updated["isError"]?.jsonPrimitive?.booleanOrNull == true)
            val updatedText = updated.firstText()
            assertTrue(updatedText.contains("enabled=true"))
            assertTrue(updatedText.contains("requireNetwork=false"))
            assertTrue(updatedText.contains("targetScriptId=demo_script"))

            // 3. 对称取消正在进行的开机等待
            val cancelled = client.callTool(
                "cancel_boot_autostart",
                buildJsonObject { put("reason", "remote_stop") },
            )
            assertFalse(cancelled["isError"]?.jsonPrimitive?.booleanOrNull == true)
            val cancelText = cancelled.firstText()
            assertTrue(cancelText.contains("phase=CANCELLED"))
            assertTrue(cancelText.contains("active=false"))

            // 4. 校验持久化审计日志覆盖了 set 与 cancel 两个写操作
            val audits = auditStore.readRecent(limit = 20)
            assertTrue(audits.any { it.tool == "set_boot_autostart" && it.success && it.category == "BOOT_AUTOSTART" })
            assertTrue(audits.any { it.tool == "cancel_boot_autostart" && it.success && it.category == "BOOT_AUTOSTART" })
        }
    }

    @Test
    fun setBootAutoStart_rejectsEmptyArgsPathTraversalAndMissingScript() = runTest {
        val scriptsRoot = tempFolder.newFolder("boot_scripts_err")
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("boot_logs_err"))
        val auditStore = McpAuditStore.forDirectory(tempFolder.newFolder("boot_audit_err"))
        val controller = FakeBootAutoStartController(logStore)
        val runner = stubRunner()

        testApplication {
            application {
                workbenchModule(
                    scriptsRoot = scriptsRoot,
                    scriptRunner = runner,
                    scriptStream = runner,
                    logStore = logStore,
                    auditStore = auditStore,
                    bootAutoStartController = controller,
                )
            }

            // 1. 空参数 -> INVALID_ARGUMENT
            val emptyRes = client.callTool("set_boot_autostart")
            assertTrue(emptyRes["isError"]?.jsonPrimitive?.booleanOrNull == true)
            assertEquals(McpErrorCode.INVALID_ARGUMENT.name, emptyRes["errorCode"]?.jsonPrimitive?.content)

            // 2. 路径穿越 -> SECURITY_VIOLATION
            val traversalRes = client.callTool(
                "set_boot_autostart",
                buildJsonObject { put("targetScriptId", "../etc") },
            )
            assertTrue(traversalRes["isError"]?.jsonPrimitive?.booleanOrNull == true)
            assertEquals(McpErrorCode.SECURITY_VIOLATION.name, traversalRes["errorCode"]?.jsonPrimitive?.content)

            // 3. 不存在的脚本 -> NOT_FOUND
            val missingRes = client.callTool(
                "set_boot_autostart",
                buildJsonObject { put("targetScriptId", "non_existent_script") },
            )
            assertTrue(missingRes["isError"]?.jsonPrimitive?.booleanOrNull == true)
            assertEquals(McpErrorCode.NOT_FOUND.name, missingRes["errorCode"]?.jsonPrimitive?.content)

            // 4. 失败调用均落盘审计
            val failedAudits = auditStore.readRecent(limit = 20, onlyErrors = true)
            assertEquals(3, failedAudits.size)
        }
    }
}
