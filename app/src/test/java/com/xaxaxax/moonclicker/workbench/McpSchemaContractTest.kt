package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.backend.ChannelHealthSnapshot
import com.xaxaxax.moonclicker.backend.ChannelRecoveryResult
import com.xaxaxax.moonclicker.shizuku.OrphanDisplayReport
import com.xaxaxax.moonclicker.shizuku.DisplayReclaimResult
import com.xaxaxax.moonclicker.permission.SystemHealthSnapshot
import com.xaxaxax.moonclicker.core.CrashLogEntry
import com.xaxaxax.moonclicker.core.CrashReportKind
import com.xaxaxax.moonclicker.engine.ReplResult
import com.xaxaxax.moonclicker.engine.ReplStatus
import com.xaxaxax.moonclicker.overlay.OverlayMirrorState
import com.xaxaxax.moonclicker.script.BootAutoStartPhase
import com.xaxaxax.moonclicker.script.DisplayPreflightResult
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.ReplChunk
import com.xaxaxax.moonclicker.script.ReplInfo
import com.xaxaxax.moonclicker.script.ReplLogLine
import com.xaxaxax.moonclicker.script.ReplState
import com.xaxaxax.moonclicker.script.RunExitReason
import com.xaxaxax.moonclicker.script.ScheduleController
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptLogLine
import com.xaxaxax.moonclicker.script.ScriptRunRecord
import com.xaxaxax.moonclicker.script.ScriptRunStats
import com.xaxaxax.moonclicker.script.ScriptSchedule
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import com.xaxaxax.moonclicker.script.ScriptSubscription
import com.xaxaxax.moonclicker.script.TransactionRecoveryRecord
import com.xaxaxax.moonclicker.script.UrlImportSummary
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
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * MCP 全量工具 Schema 契约快照与门禁校验（AUD-D4）：
 * 1. 验证全部 MCP 工具名称唯一、合法 snake_case、描述非空、inputSchema 字段类型合法且 required 均存在；
 * 2. 验证全生命周期成对工具对称性（启/停、暂停/恢复、增/删、查/清）；
 * 3. 验证 [McpAuditStore.AUDITED_WRITE_TOOLS] 与真实注册工具名 100% 对齐，杜绝漂移；
 * 4. 对比 `docs/mcp-schema-snapshot.json` 快照，拦截意外破坏性协议变更。
 */
class McpSchemaContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val prettyJson = Json { prettyPrint = true }

    @Test
    fun allMcpTools_passSchemaIntegritySymmetryAuditParityAndSnapshot() = runTest {
        val scriptsRoot = tempFolder.newFolder("schema_scripts")
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("schema_logs"))
        val auditStore = McpAuditStore.forDirectory(tempFolder.newFolder("schema_audit"))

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
        }
        val repl = object : ReplRunner {
            override val state = MutableStateFlow<List<ReplState>>(emptyList())
            override val logLines = MutableSharedFlow<ReplLogLine>(extraBufferCapacity = 4)
            override val chunks = MutableSharedFlow<ReplChunk>(extraBufferCapacity = 4)
            override val sharedData: Flow<Map<String, Map<String, Any>>> = flowOf(emptyMap())
            override suspend fun open(displayId: Int, scriptId: String?) = Result.success(ReplInfo("1", displayId, scriptId))
            override suspend fun reset(id: String) = Result.success(ReplInfo(id, 0, null))
            override suspend fun close(id: String) = true
            override suspend fun eval(id: String, code: String, client: String) = ReplResult(ReplStatus.OK, "")
            override fun interrupt(id: String) = true
        }
        val scheduleController = object : ScheduleController {
            override fun getSchedule(scriptId: String): ScriptSchedule? = null
            override fun listSchedules(): List<ScriptSchedule> = emptyList()
            override fun upsert(raw: ScriptSchedule) = Unit
            override fun remove(scriptId: String) = Unit
        }
        val channelHealthController = object : ChannelHealthController {
            override fun snapshot(): ChannelHealthSnapshot = error("not invoked in tools/list")
            override suspend fun recover(allowFailover: Boolean): ChannelRecoveryResult = error("not invoked")
        }
        val displayReclaimController = object : DisplayReclaimController {
            override suspend fun inspectOrphans(includeAllIdle: Boolean): OrphanDisplayReport = error("not invoked")
            override suspend fun reclaimOrphans(includeAllIdle: Boolean): DisplayReclaimResult = error("not invoked")
        }
        val subscriptionController = object : SubscriptionController {
            override fun listSubscriptions(): List<ScriptSubscription> = emptyList()
            override suspend fun syncSubscription(id: String?): UrlImportSummary = error("not invoked")
            override fun recoverInterrupted(): List<TransactionRecoveryRecord> = emptyList()
        }
        val overlayStateController = object : OverlayStateController {
            override fun state(): OverlayMirrorState = error("not invoked")
            override fun clearBlackOverlay(reason: String): OverlayMirrorState = error("not invoked")
        }
        val systemHealthController = object : SystemHealthController {
            override suspend fun inspect(refresh: Boolean): SystemHealthSnapshot = error("not invoked")
        }
        val runHistoryController = object : ScriptRunHistoryController {
            override fun listRuns(scriptId: String, limit: Int, exitReason: RunExitReason?): List<ScriptRunRecord> = emptyList()
            override fun computeStats(scriptId: String): ScriptRunStats = error("not invoked")
            override fun clear(scriptId: String): Boolean = true
        }
        val crashReportController = object : CrashReportController {
            override fun listReports(kind: CrashReportKind?, scriptId: String?, limit: Int): List<CrashLogEntry> = emptyList()
            override fun readReport(fileName: String): String? = null
            override fun deleteReport(fileName: String): Boolean = true
            override fun clearAll(): Int = 0
        }

        testApplication {
            application {
                workbenchModule(
                    scriptsRoot = scriptsRoot,
                    scriptRunner = runner,
                    scriptStream = runner,
                    displaySource = displays,
                    repl = repl,
                    logStore = logStore,
                    scheduleController = scheduleController,
                    channelHealthController = channelHealthController,
                    displayReclaimController = displayReclaimController,
                    subscriptionController = subscriptionController,
                    overlayStateController = overlayStateController,
                    systemHealthController = systemHealthController,
                    runHistoryController = runHistoryController,
                    crashReportController = crashReportController,
                    displayPreflightController = object : DisplayPreflightController {
                    override suspend fun preflightDisplay(displayId: Int, requireVision: Boolean) =
                        DisplayPreflightResult(
                            ready = true,
                            displayId = displayId,
                            hasVision = requireVision,
                            surfaceWidth = 1080,
                            surfaceHeight = 2400,
                            mirrorActive = true,
                            message = "ready",
                        )
                },
                auditStore = auditStore,
                extensionsController = object : ExtensionsController {
                    override fun snapshot(): ExtensionsSnapshot = ExtensionsSnapshot(
                        ocrState = "not_installed",
                        ocrThreads = 4,
                        pikafishState = "not_installed",
                        pikafishSizeBytes = 0L,
                        pikafishVerified = false,
                        pikafishPartialBytes = 0L,
                        customComponents = emptyList(),
                    )
                    override fun deleteCustomComponent(componentId: String): Boolean = false
                },
                bootAutoStartController = object : BootAutoStartController {
                    private val snap = BootAutoStartSnapshot(
                        enabled = false,
                        requireNetwork = true,
                        targetScriptId = "",
                        phase = BootAutoStartPhase.IDLE,
                        detail = "",
                        scriptName = null,
                        updatedAtMs = 0L,
                        isActive = false,
                    )
                    override fun snapshot(): BootAutoStartSnapshot = snap
                    override fun updateConfig(enabled: Boolean?, requireNetwork: Boolean?, targetScriptId: String?): BootAutoStartSnapshot = snap
                    override fun cancel(reason: String): BootAutoStartSnapshot = snap
                },
                )
            }

            val resp = client.post("/mcp") {
                contentType(ContentType.Application.Json)
                setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""")
            }
            assertEquals(HttpStatusCode.OK, resp.status)
            val tools = Json.parseToJsonElement(resp.bodyAsText())
                .jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray

            assertTrue("Expected >= 35 registered MCP tools, got ${tools.size}", tools.size >= 35)

            val validTypes = setOf("string", "integer", "number", "boolean", "array", "object")
            val snakeRegex = Regex("^[a-z][a-z0-9_]*$")
            val seenNames = mutableSetOf<String>()

            // 1. JSON Schema 结构完整性校验
            val canonicalTools = mutableListOf<JsonObject>()
            for (elem in tools) {
                val tool = elem.jsonObject
                val name = tool["name"]!!.jsonPrimitive.content
                val desc = tool["description"]!!.jsonPrimitive.content
                assertTrue("Invalid snake_case tool name: $name", snakeRegex.matches(name))
                assertTrue("Duplicate MCP tool name: $name", seenNames.add(name))
                assertTrue("Empty description for tool: $name", desc.isNotBlank())

                val schema = tool["inputSchema"]!!.jsonObject
                assertEquals("object", schema["type"]!!.jsonPrimitive.content)
                val props = schema["properties"]?.jsonObject ?: JsonObject(emptyMap())
                val required = schema["required"]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()

                for (req in required) {
                    assertTrue("Tool $name lists required='$req' not in properties", req in props)
                }
                for ((propName, propElem) in props) {
                    val propObj = propElem.jsonObject
                    val propType = propObj["type"]?.jsonPrimitive?.content
                    assertNotNull("Tool $name property '$propName' missing type", propType)
                    assertTrue("Tool $name property '$propName' has invalid type '$propType'", propType in validTypes)
                    val propDesc = propObj["description"]?.jsonPrimitive?.content.orEmpty()
                    assertTrue("Tool $name property '$propName' missing description", propDesc.isNotBlank())
                }

                canonicalTools += buildJsonObject {
                    put("name", name)
                    putJsonObject("properties") {
                        props.keys.sorted().forEach { k ->
                            put(k, props[k]!!.jsonObject["type"]!!.jsonPrimitive.content)
                        }
                    }
                    putJsonArray("required") {
                        required.sorted().forEach { add(JsonPrimitive(it)) }
                    }
                }
            }

            // 2. 全生命周期成对对称性门禁
            val requiredPairs = listOf(
                "start_script" to "stop_script",
                "read_script_source" to "push_and_run_script",
                "pause_script" to "resume_script",
                "set_script_schedule" to "remove_script_schedule",
                "set_script_variable" to "remove_script_variable",
                "save_script_template" to "delete_script_template",
                "get_script_run_history" to "clear_script_run_history",
                "list_crash_reports" to "clear_crash_reports",
                "get_mcp_audit_logs" to "clear_mcp_audit_logs",
                "set_boot_autostart" to "cancel_boot_autostart",
                "add_subscription" to "remove_subscription",
                "sync_subscription" to "rollback_subscription_script",
                "list_components" to "delete_component",
            )
            for ((a, b) in requiredPairs) {
                assertTrue("Symmetry violation: missing '$a'", a in seenNames)
                assertTrue("Symmetry violation: missing '$b'", b in seenNames)
            }

            // 3. 审计白名单与真实注册工具名 100% 对齐
            val unknownAudited = McpAuditStore.AUDITED_WRITE_TOOLS - seenNames
            assertTrue(
                "McpAuditStore.AUDITED_WRITE_TOOLS contains unregistered tools: $unknownAudited",
                unknownAudited.isEmpty(),
            )

            // 4. Schema 快照比对（docs/mcp-schema-snapshot.json）
            val snapshotObj = buildJsonObject {
                put("schemaVersion", 1)
                put("toolCount", canonicalTools.size)
                put("tools", JsonArray(canonicalTools.sortedBy { it["name"]!!.jsonPrimitive.content }))
            }
            val renderedSnapshot = prettyJson.encodeToString(snapshotObj) + "\n"
            val snapshotFile = locateSnapshotFile()
            if (System.getenv("UPDATE_MCP_SNAPSHOT") == "true" || System.getProperty("updateMcpSnapshot") == "true") {
                snapshotFile.parentFile?.mkdirs()
                snapshotFile.writeText(renderedSnapshot, Charsets.UTF_8)
            } else {
                assertTrue(
                    "Missing MCP schema snapshot at ${snapshotFile.absolutePath}. Run with UPDATE_MCP_SNAPSHOT=true to generate.",
                    snapshotFile.isFile,
                )
                val expected = snapshotFile.readText(Charsets.UTF_8).replace("\r\n", "\n")
                assertFalse("Snapshot file is empty", expected.isBlank())
                assertEquals(
                    "MCP Schema snapshot drift detected! If intentional, update docs/mcp-schema-snapshot.json via UPDATE_MCP_SNAPSHOT=true.",
                    expected,
                    renderedSnapshot,
                )
            }
        }
    }

    private fun locateSnapshotFile(): File {
        val candidates = listOf(
            File("docs/mcp-schema-snapshot.json"),
            File("../docs/mcp-schema-snapshot.json"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: candidates.firstOrNull { it.parentFile?.isDirectory == true }
            ?: File("../docs/mcp-schema-snapshot.json")
    }
}
