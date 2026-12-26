package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.backend.ChannelFailoverController
import com.xaxaxax.moonclicker.backend.ChannelHealthSnapshot
import com.xaxaxax.moonclicker.backend.ChannelProbePort
import com.xaxaxax.moonclicker.backend.ChannelRecoveryResult
import com.xaxaxax.moonclicker.backend.AccessibilityHealthState
import com.xaxaxax.moonclicker.backend.ChannelProbeState
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.core.CrashLogEntry
import com.xaxaxax.moonclicker.core.CrashLogManager
import com.xaxaxax.moonclicker.core.CrashReportKind
import com.xaxaxax.moonclicker.notification.ProtectionReason
import com.xaxaxax.moonclicker.permission.DevicePowerThermalStatus
import com.xaxaxax.moonclicker.permission.HealthSnapshot
import com.xaxaxax.moonclicker.permission.SystemHealthEvaluator
import com.xaxaxax.moonclicker.permission.SystemHealthInput
import com.xaxaxax.moonclicker.permission.SystemHealthService
import com.xaxaxax.moonclicker.permission.SystemHealthSnapshot
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import com.xaxaxax.moonclicker.overlay.OverlayMirrorCoordinator
import com.xaxaxax.moonclicker.overlay.OverlayMirrorState
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.RunExitReason
import com.xaxaxax.moonclicker.script.RunTriggerSource
import com.xaxaxax.moonclicker.script.ScriptRunHistoryStore
import com.xaxaxax.moonclicker.script.ScriptRunRecord
import com.xaxaxax.moonclicker.script.ScriptRunStats
import com.xaxaxax.moonclicker.shizuku.DisplayReclaimPort
import com.xaxaxax.moonclicker.shizuku.DisplayReclaimResult
import com.xaxaxax.moonclicker.shizuku.FileDisplayLeaseStore
import com.xaxaxax.moonclicker.shizuku.ManagedDisplayDescriptor
import com.xaxaxax.moonclicker.shizuku.OrphanDisplayReport
import com.xaxaxax.moonclicker.shizuku.VirtualDisplayReclaimer
import com.xaxaxax.moonclicker.script.ScheduleController
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptLogLine
import com.xaxaxax.moonclicker.script.RemoteFetchResponse
import com.xaxaxax.moonclicker.script.RemoteFetcher
import com.xaxaxax.moonclicker.script.ScriptSchedule
import com.xaxaxax.moonclicker.script.ScriptSubscription
import com.xaxaxax.moonclicker.script.ScriptSubscriptionManager
import com.xaxaxax.moonclicker.script.TransactionRecoveryRecord
import com.xaxaxax.moonclicker.script.UrlImportSummary
import com.xaxaxax.moonclicker.script.ScriptScheduler
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import com.xaxaxax.moonclicker.script.TemplateRoi
import com.xaxaxax.moonclicker.script.TemplateStore
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Base64

private class FakeScheduleController : ScheduleController {
    private val map = LinkedHashMap<String, ScriptSchedule>()
    override fun getSchedule(scriptId: String): ScriptSchedule? = map[scriptId]
    override fun listSchedules(): List<ScriptSchedule> = map.values.toList()
    override fun upsert(raw: ScriptSchedule) {
        map[raw.scriptId] = ScriptScheduler.normalizeSchedule(raw, nowMs = 1_700_000_000_000L)
    }
    override fun remove(scriptId: String) {
        map.remove(scriptId)
    }
}

private object NoopScriptRunner : ScriptRunner, ScriptStream {
    override fun isRunning(scriptId: String) = false
    override suspend fun start(script: Script) = ScriptStartOutcome.Started
    override suspend fun startOnDisplay(script: Script, displayId: Int) = ScriptStartOutcome.Started
    override suspend fun stop(scriptId: String?) = Unit
    override val logLines: Flow<ScriptLogLine> = emptyFlow()
    override val sharedData: Flow<Map<String, Map<String, Any>>> = flowOf(emptyMap())
    override val runningScriptIds: Flow<List<String>> = flowOf(emptyList())
}

/**
 * 端到端契约测试：验证 MCP 路由与脚本图片资源、持久化日志、对称定时启停的完整接线。
 */
class WorkbenchMcpParityContractTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun seedScript(root: File, id: String): File {
        val dir = File(root, id).apply { mkdirs() }
        File(dir, "script.json").writeText("""{"name":"$id","uniqueId":"$id-uid"}""")
        File(dir, "main.lua").writeText("log('hello')")
        return dir
    }

    @Test
    fun `mcp exposes script internal images via list_script_assets and get_script_asset`() = testApplication {
        val scriptsRoot = temp.newFolder("scripts")
        val scriptDir = seedScript(scriptsRoot, "demo")
        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 10, 20, 30)
        TemplateStore.write(scriptDir, "start.png", TemplateRoi(1, 2, 30, 40), pngBytes)

        application {
            workbenchModule(scriptsRoot, NoopScriptRunner, NoopScriptRunner)
        }

        val listResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":1,"method":"tools/call","params":{"name":"list_script_assets","arguments":{"scriptId":"demo"}}}""")
        }
        assertEquals(HttpStatusCode.OK, listResp.status)
        val listJson = Json.parseToJsonElement(listResp.bodyAsText()).jsonObject
        val listText = listJson["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(listText.contains("script://demo/start.png"))
        assertTrue(listText.contains("roi=(1,2,30x40)"))

        val getResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"get_script_asset","arguments":{"uri":"script://demo/start.png"}}}""")
        }
        assertEquals(HttpStatusCode.OK, getResp.status)
        val contentArr = Json.parseToJsonElement(getResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray
        assertEquals(2, contentArr.size)
        val imgBlock: JsonObject = contentArr[1].jsonObject
        assertEquals("image", imgBlock["type"]!!.jsonPrimitive.content)
        assertEquals("image/png", imgBlock["mimeType"]!!.jsonPrimitive.content)
        assertEquals(Base64.getEncoder().encodeToString(pngBytes), imgBlock["data"]!!.jsonPrimitive.content)
    }

    @Test
    fun `mcp script_logs reads persisted logs with keyword filter and manages symmetric schedules`() = testApplication {
        val scriptsRoot = temp.newFolder("scripts_logs")
        seedScript(scriptsRoot, "auto")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("persisted_logs"))
        logStore.append("auto", "boot ok")
        logStore.append("auto", "WARN low battery")
        val schedules = FakeScheduleController()

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = NoopScriptRunner,
                scriptStream = NoopScriptRunner,
                logStore = logStore,
                scheduleController = schedules,
            )
        }

        // 1. 持久化日志 + 关键词过滤
        val logResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":10,"method":"tools/call","params":{"name":"script_logs","arguments":{"scriptId":"auto","keyword":"WARN"}}}""")
        }
        val logText = Json.parseToJsonElement(logResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(logText.contains("WARN low battery"))
        assertTrue(!logText.contains("boot ok"))

        // 2. 设置定时启停 + 最长运行时长 + 并发冲突策略 (QUEUE)
        val setResp = client.post("/mcp") {
            setBody(
                """{"jsonrpc":"2.0","id":11,"method":"tools/call","params":{"name":"set_script_schedule","arguments":{"scriptId":"auto","enabled":true,"cronExpression":"0 8 * * *","stopEnabled":true,"stopCronExpression":"0 22 * * *","maxDurationMinutes":120,"conflictPolicy":"QUEUE","queueTimeoutMinutes":45}}}"""
            )
        }
        val setText = Json.parseToJsonElement(setResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(setText.contains("stop=true(0 22 * * *)"))
        assertTrue(setText.contains("maxDurationMin=120"))
        assertTrue(setText.contains("conflict=QUEUE"))
        assertTrue(setText.contains("queueTimeoutMin=45"))

        // 2b. 非法并发策略返回 isError=true
        val badPolicyResp = client.post("/mcp") {
            setBody(
                """{"jsonrpc":"2.0","id":111,"method":"tools/call","params":{"name":"set_script_schedule","arguments":{"scriptId":"auto","enabled":true,"cronExpression":"0 8 * * *","conflictPolicy":"UNKNOWN_POLICY"}}}"""
            )
        }
        val badPolicyRes = Json.parseToJsonElement(badPolicyResp.bodyAsText()).jsonObject["result"]!!.jsonObject
        assertEquals("true", badPolicyRes["isError"]!!.jsonPrimitive.content)

        // 3. 查询与删除对称验证
        val getResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":12,"method":"tools/call","params":{"name":"get_script_schedule","arguments":{"scriptId":"auto"}}}""")
        }
        val getText = Json.parseToJsonElement(getResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(getText.contains("start=true(0 8 * * *)"))

        val rmResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":13,"method":"tools/call","params":{"name":"remove_script_schedule","arguments":{"scriptId":"auto"}}}""")
        }
        val rmText = Json.parseToJsonElement(rmResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(rmText.contains("Removed schedule for auto"))
    }

    @Test
    fun `mcp get_script_variables set_script_variable and remove_script_variable round-trip with audit logs`() = testApplication {
        val scriptsRoot = temp.newFolder("scripts_vars")
        val scriptDir = seedScript(scriptsRoot, "game")
        File(scriptDir, "main.lua").writeText(
            """
            -- @var delay_ms number min=50 max=3000 step=50 label="点击延迟"
            local delay_ms = 200
            -- @var mode select options="fast,safe" label="模式"
            local mode = "safe"
            log("ready")
            """.trimIndent()
        )
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("var_logs"))
        val changedIds = mutableListOf<String>()

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = NoopScriptRunner,
                scriptStream = NoopScriptRunner,
                logStore = logStore,
                onScriptSourceChanged = { changedIds += it },
            )
        }

        // 1. 读取变量列表
        val listResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":20,"method":"tools/call","params":{"name":"get_script_variables","arguments":{"scriptId":"game"}}}""")
        }
        assertEquals(HttpStatusCode.OK, listResp.status)
        val listText = Json.parseToJsonElement(listResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(listText.contains("delay_ms=200"))
        assertTrue(listText.contains("mode=safe"))

        // 2. 合法修改已有变量（保留原 min/max）
        val setResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":21,"method":"tools/call","params":{"name":"set_script_variable","arguments":{"scriptId":"game","name":"delay_ms","value":"500"}}}""")
        }
        val setResult = Json.parseToJsonElement(setResp.bodyAsText()).jsonObject["result"]!!.jsonObject
        assertTrue(setResult["isError"] == null)
        assertTrue(setResult["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("delay_ms=500"))

        // 3. 越界值返回 isError=true
        val badResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":22,"method":"tools/call","params":{"name":"set_script_variable","arguments":{"scriptId":"game","name":"delay_ms","value":"9000"}}}""")
        }
        val badResult = Json.parseToJsonElement(badResp.bodyAsText()).jsonObject["result"]!!.jsonObject
        assertEquals("true", badResult["isError"]!!.jsonPrimitive.content)

        // 4. 新增变量并对称删除
        val addResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":23,"method":"tools/call","params":{"name":"set_script_variable","arguments":{"scriptId":"game","name":"debug_on","value":"true","type":"boolean","label":"调试"}}}""")
        }
        assertTrue(Json.parseToJsonElement(addResp.bodyAsText()).jsonObject["result"]!!.jsonObject["isError"] == null)

        val rmResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":24,"method":"tools/call","params":{"name":"remove_script_variable","arguments":{"scriptId":"game","name":"debug_on"}}}""")
        }
        val rmText = Json.parseToJsonElement(rmResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(rmText.contains("Removed variable debug_on from game"))

        // 5. 验证通知回调与持久化审计日志
        assertEquals(3, changedIds.size)
        val logsResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":25,"method":"tools/call","params":{"name":"script_logs","arguments":{"scriptId":"game","keyword":"variable"}}}""")
        }
        val logsText = Json.parseToJsonElement(logsResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(logsText.contains("variable updated: delay_ms=500"))
        assertTrue(logsText.contains("variable removed: debug_on"))
    }

    @Test
    fun `mcp get_channel_health and recover_channel support failover failback and persisted logs`() = testApplication {
        val scriptsRoot = temp.newFolder("scripts_channel")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("channel_logs"))
        var shizukuAlive = false
        var rootAlive = true
        var activeMode = WorkMode.SHIZUKU
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)

        val failover = ChannelFailoverController(
            scope = scope,
            port = object : ChannelProbePort {
                override fun currentPreferredMode(): WorkMode = WorkMode.SHIZUKU
                override suspend fun isChannelHealthy(mode: WorkMode): Boolean = when (mode) {
                    WorkMode.SHIZUKU -> shizukuAlive
                    WorkMode.WIRELESS_ADB -> false
                    WorkMode.ROOT -> rootAlive
                    WorkMode.ACCESSIBILITY -> true
                }
                override suspend fun reconnectChannel(mode: WorkMode): Boolean = isChannelHealthy(mode)
                override suspend fun activateChannel(mode: WorkMode) {
                    activeMode = mode
                }
            },
            logStore = logStore,
        )
        val channelCtrl = object : ChannelHealthController {
            override fun snapshot(): ChannelHealthSnapshot = failover.stateFlow.value
            override suspend fun recover(allowFailover: Boolean): ChannelRecoveryResult =
                failover.probeAndRecover(trigger = "mcp", allowFailover = allowFailover)
        }

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = NoopScriptRunner,
                scriptStream = NoopScriptRunner,
                logStore = logStore,
                channelHealthController = channelCtrl,
            )
        }

        // 1. tools/list 暴露通道健康与恢复工具
        val toolsResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":30,"method":"tools/list","params":{}}""")
        }
        assertEquals(HttpStatusCode.OK, toolsResp.status)
        val toolsBody = toolsResp.bodyAsText()
        assertTrue(toolsBody.contains("get_channel_health"))
        assertTrue(toolsBody.contains("recover_channel"))

        // 2. Shizuku 不可用时触发自动降级至 ROOT
        val failResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":31,"method":"tools/call","params":{"name":"recover_channel","arguments":{"allowFailover":true}}}""")
        }
        val failResult = Json.parseToJsonElement(failResp.bodyAsText()).jsonObject["result"]!!.jsonObject
        assertTrue(failResult["isError"] == null)
        val failText = failResult["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(failText.contains("action=DEGRADED_FAILOVER"))
        assertTrue(failText.contains("active=ROOT"))
        assertEquals(WorkMode.ROOT, activeMode)

        // 3. get_channel_health 返回降级状态与持久化通道日志
        val healthResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":32,"method":"tools/call","params":{"name":"get_channel_health","arguments":{}}}""")
        }
        val healthText = Json.parseToJsonElement(healthResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(healthText.contains("SHIZUKU"))
        assertTrue(healthText.contains("ROOT"))
        assertTrue(healthText.contains("degraded=true"))

        // 4. Shizuku 恢复后触发无感回切
        shizukuAlive = true
        val backResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":33,"method":"tools/call","params":{"name":"recover_channel","arguments":{}}}""")
        }
        val backText = Json.parseToJsonElement(backResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(backText.contains("action=FAILBACK_RESTORED"))
        assertTrue(backText.contains("active=SHIZUKU"))
        assertEquals(WorkMode.SHIZUKU, activeMode)
    }

    @Test
    fun `mcp inspect_orphan_displays and reclaim_orphan_displays protect active displays and log cleanup`() = testApplication {
        val scriptsRoot = temp.newFolder("scripts_reclaim")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("reclaim_logs"))
        val leaseFile = File(temp.newFolder("reclaim_leases"), "display_leases.json")
        val displays = mutableListOf(
            ManagedDisplayDescriptor(0, "Physical", isPhysical = true, isManaged = false, isMirrorActive = true),
            ManagedDisplayDescriptor(10, "ActiveVD", isPhysical = false, isManaged = true, isMirrorActive = true),
            ManagedDisplayDescriptor(11, "OrphanVD", isPhysical = false, isManaged = true, isMirrorActive = true),
        )
        val reclaimer = VirtualDisplayReclaimer(
            port = object : DisplayReclaimPort {
                override suspend fun listDisplays(): List<ManagedDisplayDescriptor> = displays.toList()
                override suspend fun activeDisplayIds(): Set<Int> = setOf(10)
                override suspend fun destroyVirtualDisplay(displayId: Int): Boolean =
                    displays.removeIf { it.displayId == displayId && it.isManaged }
                override suspend fun releaseDisplayMirror(displayId: Int): Boolean {
                    val idx = displays.indexOfFirst { it.displayId == displayId }
                    if (idx < 0) return false
                    displays[idx] = displays[idx].copy(isMirrorActive = false)
                    return true
                }
            },
            leaseStore = FileDisplayLeaseStore(leaseFile),
            logStore = logStore,
        )
        val ctrl = object : DisplayReclaimController {
            override suspend fun inspectOrphans(includeAllIdle: Boolean): OrphanDisplayReport =
                reclaimer.inspectOrphans(includeAllIdleManaged = includeAllIdle)
            override suspend fun reclaimOrphans(includeAllIdle: Boolean): DisplayReclaimResult =
                reclaimer.reclaimOrphans(trigger = "mcp", includeAllIdleManaged = includeAllIdle)
        }

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = NoopScriptRunner,
                scriptStream = NoopScriptRunner,
                logStore = logStore,
                displayReclaimController = ctrl,
            )
        }

        // 1. 检测孤儿屏（11 与镜像 0 应被识别，10 受保护）
        val inspectResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":40,"method":"tools/call","params":{"name":"inspect_orphan_displays","arguments":{"includeAllIdle":true}}}""")
        }
        val inspectText = Json.parseToJsonElement(inspectResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(inspectText.contains("orphanVirtualDisplays=[11]"))
        assertTrue(inspectText.contains("orphanMirrors=[0]"))
        assertTrue(inspectText.contains("activeDisplays=[10]"))

        // 2. 执行回收并校验日志落盘
        val reclaimResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":41,"method":"tools/call","params":{"name":"reclaim_orphan_displays","arguments":{"includeAllIdle":true}}}""")
        }
        val reclaimText = Json.parseToJsonElement(reclaimResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(reclaimText.contains("reclaimed=2"))
        assertTrue(reclaimText.contains("destroyedVirtualDisplays=[11]"))
        assertTrue(reclaimText.contains("releasedMirrors=[0]"))
        assertTrue(displays.any { it.displayId == 10 })
    }

    @Test
    fun `mcp list_subscriptions and sync_subscription report rollback and persisted logs`() = testApplication {
        val scriptsRoot = temp.newFolder("scripts_sub_mcp")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("sub_mcp_logs"))
        val storageFile = File(temp.newFolder("sub_mcp_store"), "script_subscriptions.json")
        val existingDir = File(scriptsRoot, "demo")
        existingDir.mkdirs()
        File(existingDir, "main.lua").writeText("log('stable_v1')")

        val subManager = ScriptSubscriptionManager(
            storageFile = storageFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = {},
            logStore = logStore,
            fetcher = RemoteFetcher { _, _ ->
                RemoteFetchResponse("log('broken_v2')".toByteArray())
            },
            beforeCommitHook = { throw java.io.IOException("disk full") },
        )
        subManager.addSubscription("demo-sub", "https://example.com/demo.lua")
        val targetSubId = subManager.subscriptions.value.first { it.name == "demo-sub" }.id

        val subCtrl = object : SubscriptionController {
            override fun listSubscriptions(): List<ScriptSubscription> = subManager.subscriptions.value
            override suspend fun syncSubscription(id: String?): UrlImportSummary =
                if (id.isNullOrBlank()) subManager.syncAllSubscriptions() else subManager.syncSubscription(id)
            override fun recoverInterrupted(): List<TransactionRecoveryRecord> = subManager.recoverInterruptedUpdates()
        }

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = NoopScriptRunner,
                scriptStream = NoopScriptRunner,
                logStore = logStore,
                subscriptionController = subCtrl,
            )
        }

        val listResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":50,"method":"tools/call","params":{"name":"list_subscriptions","arguments":{}}}""")
        }
        val listText = Json.parseToJsonElement(listResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(listText.contains("demo-sub"))
        assertTrue(listText.contains("rollbacks=1"))
        assertTrue(listText.contains("ROLLBACK"))

        val syncResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":51,"method":"tools/call","params":{"name":"sync_subscription","arguments":{"id":"$targetSubId"}}}""")
        }
        val syncText = Json.parseToJsonElement(syncResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(syncText.contains("rolledBack=[demo]"))
        assertEquals("log('stable_v1')", File(existingDir, "main.lua").readText())
    }

    @Test
    fun `mcp get_overlay_state and clear_black_overlay expose synchronized state and emergency dismiss`() = testApplication {
        val scriptsRoot = temp.newFolder("scripts_overlay_mcp")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("overlay_mcp_logs"))
        val coordinator = OverlayMirrorCoordinator(logStore)
        var dismissedByMcp = false
        coordinator.registerScreenOffDismisser { if (it == "mcp_recover") dismissedByMcp = true }
        coordinator.onFloatingServiceStateChanged(running = true, expanded = false)
        assertTrue(coordinator.requestScreenOffAfkStart("user"))

        val overlayCtrl = object : OverlayStateController {
            override fun state(): OverlayMirrorState = coordinator.state.value
            override fun clearBlackOverlay(reason: String): OverlayMirrorState =
                coordinator.forceClearBlackOverlay(reason)
        }

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = NoopScriptRunner,
                scriptStream = NoopScriptRunner,
                logStore = logStore,
                overlayStateController = overlayCtrl,
            )
        }

        val stateResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":60,"method":"tools/call","params":{"name":"get_overlay_state","arguments":{}}}""")
        }
        val stateText = Json.parseToJsonElement(stateResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(stateText.contains("floatingRunning=true"))
        assertTrue(stateText.contains("screenOffAfkActive=true"))
        assertTrue(stateText.contains("AFK_START"))

        val clearResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":61,"method":"tools/call","params":{"name":"clear_black_overlay","arguments":{"reason":"mcp_recover"}}}""")
        }
        val clearText = Json.parseToJsonElement(clearResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(clearText.contains("screenOffAfkActive=false"))
        assertTrue(dismissedByMcp)
    }

    @Test
    fun `mcp crop_script_template save_script_template and delete_script_template align with TemplateStore`() = testApplication {
        val scriptsRoot = temp.newFolder("scripts_tpl_mcp")
        val scriptDir = File(scriptsRoot, "boss").apply { mkdirs() }
        File(scriptDir, "main.lua").writeText("log('boss')")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("tpl_mcp_logs"))

        val img = java.awt.image.BufferedImage(200, 100, java.awt.image.BufferedImage.TYPE_INT_ARGB)
        val fullPng = java.io.ByteArrayOutputStream().also { javax.imageio.ImageIO.write(img, "png", it) }.toByteArray()
        val fakeDisplaySource = object : DisplaySource {
            override suspend fun getDisplays(): List<WorkbenchDisplaySummary> =
                listOf(WorkbenchDisplaySummary(0, "Physical", 400, 200, isVirtual = false))
            override suspend fun screenshot(displayId: Int, maxEdge: Int): Result<DisplayScreenshot> =
                Result.success(DisplayScreenshot(fullPng, 400, 200, 200, 100))
        }

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = NoopScriptRunner,
                scriptStream = NoopScriptRunner,
                displaySource = fakeDisplaySource,
                logStore = logStore,
            )
        }

        // 1. 从实时截图裁切并写入模板
        val cropResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":70,"method":"tools/call","params":{"name":"crop_script_template","arguments":{"scriptId":"boss","name":"attack.png","displayId":0,"x":40,"y":20,"w":80,"h":40}}}""")
        }
        val cropResult = Json.parseToJsonElement(cropResp.bodyAsText()).jsonObject["result"]!!.jsonObject
        val cropContent = cropResult["content"]!!.jsonArray
        assertTrue(cropContent[0].jsonObject["text"]!!.jsonPrimitive.content.contains("script://boss/attack.png"))
        assertEquals("image", cropContent[1].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals(TemplateRoi(40, 20, 80, 40), TemplateStore.list(scriptDir)["attack.png"]?.roi)

        // 2. 同名不传 overwrite 应返回错误；传 overwrite=true 应成功更新
        val b64 = java.util.Base64.getEncoder().encodeToString(fullPng)
        val conflictResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":71,"method":"tools/call","params":{"name":"save_script_template","arguments":{"scriptId":"boss","name":"attack.png","x":1,"y":2,"w":10,"h":10,"pngBase64":"$b64"}}}""")
        }
        assertEquals(true, Json.parseToJsonElement(conflictResp.bodyAsText()).jsonObject["result"]!!.jsonObject["isError"]?.jsonPrimitive?.content?.toBoolean())

        val overwriteResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":72,"method":"tools/call","params":{"name":"save_script_template","arguments":{"scriptId":"boss","name":"attack.png","x":1,"y":2,"w":10,"h":10,"pngBase64":"$b64","overwrite":true}}}""")
        }
        assertTrue(Json.parseToJsonElement(overwriteResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("Saved template script://boss/attack.png"))
        assertEquals(TemplateRoi(1, 2, 10, 10), TemplateStore.list(scriptDir)["attack.png"]?.roi)

        // 3. 通过 script:// URI 删除模板并验证日志落盘
        val delResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":73,"method":"tools/call","params":{"name":"delete_script_template","arguments":{"uri":"script://boss/attack.png"}}}""")
        }
        assertTrue(Json.parseToJsonElement(delResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("Deleted template script://boss/attack.png"))
        assertTrue(TemplateStore.list(scriptDir).isEmpty())
        assertTrue(!File(scriptDir, "attack.png").exists())
        val logs = logStore.readLines("boss")
        assertTrue(logs.any { it.contains("TEMPLATE_CROP") })
        assertTrue(logs.any { it.contains("TEMPLATE_DELETE") })
    }

    @Test
    fun `mcp get_health_status returns work mode channels permissions thermal telemetry and persisted logs`() = testApplication {
        val scriptsRoot = temp.newFolder("scripts_health_mcp")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("health_mcp_logs"))
        logStore.appendSystem(SystemHealthService.HEALTH_LOG_ID, "THERMAL", "过热保护：温度 46.0°C，已自动暂停脚本")

        var refreshCalls = 0
        val controller = object : SystemHealthController {
            override suspend fun inspect(refresh: Boolean): SystemHealthSnapshot {
                if (refresh) refreshCalls++
                return SystemHealthEvaluator.evaluate(
                    SystemHealthInput(
                        permissionSnapshot = HealthSnapshot(
                            workMode = WorkMode.SHIZUKU,
                            shizukuStatus = ShizukuConnectionStatus.CONNECTED,
                            rootAvailable = true,
                            accessibilityConnected = true,
                            hasOverlayPermission = true,
                            hasNotificationPermission = true,
                            isIgnoringBatteryOptimizations = false,
                        ),
                        channelHealth = ChannelHealthSnapshot(
                            preferredMode = WorkMode.SHIZUKU,
                            activeMode = WorkMode.SHIZUKU,
                            isDegraded = false,
                            heartbeatRunning = true,
                            consecutiveFailures = 0,
                            failoverCount = 0,
                            recoveryCount = 1,
                            lastProbeAtMs = 1_700_000_000_000L,
                            lastEvent = "healthy:SHIZUKU",
                            channelStates = mapOf(
                                WorkMode.SHIZUKU to ChannelProbeState(WorkMode.SHIZUKU, true, "ok", 1_700_000_000_000L),
                                WorkMode.ROOT to ChannelProbeState(WorkMode.ROOT, true, "ok", 1_700_000_000_000L),
                                WorkMode.ACCESSIBILITY to ChannelProbeState(WorkMode.ACCESSIBILITY, true, "ok", 1_700_000_000_000L),
                            ),
                        ),
                        accessibilityState = AccessibilityHealthState.CONNECTED,
                        powerThermal = DevicePowerThermalStatus(
                            batteryPercent = 58,
                            isCharging = false,
                            temperatureC = 46.0,
                            protectionEnabled = true,
                            lowBatteryThresholdPercent = 15,
                            overheatThresholdC = 45,
                            autoPausedReason = ProtectionReason.OVERHEAT,
                            lastUpdatedAtMs = 1_700_000_000_000L,
                        ),
                        collectedAtMs = 1_700_000_000_000L,
                    ),
                )
            }
        }

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = NoopScriptRunner,
                scriptStream = NoopScriptRunner,
                logStore = logStore,
                systemHealthController = controller,
            )
        }

        // 1. tools/list 暴露 get_health_status
        val listResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":80,"method":"tools/list","params":{}}""")
        }
        val toolNames = Json.parseToJsonElement(listResp.bodyAsText()).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
            .map { it.jsonObject["name"]!!.jsonPrimitive.content }
        assertTrue("get_health_status" in toolNames)

        // 2. 文本格式 + refresh=true
        val textResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":81,"method":"tools/call","params":{"name":"get_health_status","arguments":{"refresh":true,"format":"text"}}}""")
        }
        val textBody = Json.parseToJsonElement(textResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertEquals(1, refreshCalls)
        assertTrue(textBody.contains("canExecuteScripts=false"))
        assertTrue(textBody.contains("preferredMode=SHIZUKU"))
        assertTrue(textBody.contains("shizuku=CONNECTED"))
        assertTrue(textBody.contains("root=AVAILABLE"))
        assertTrue(textBody.contains("accessibility=CONNECTED"))
        assertTrue(textBody.contains("battery=58%"))
        assertTrue(textBody.contains("temp=46.0C"))
        assertTrue(textBody.contains("autoPausedReason=OVERHEAT"))
        assertTrue(textBody.contains("过热保护"))

        // 3. 结构化 JSON 格式
        val jsonResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":82,"method":"tools/call","params":{"name":"get_health_status","arguments":{"format":"json"}}}""")
        }
        val jsonText = Json.parseToJsonElement(jsonResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        val parsed = Json.parseToJsonElement(jsonText).jsonObject
        assertEquals("false", parsed["canExecuteScripts"]!!.jsonPrimitive.content)
        assertEquals("SHIZUKU", parsed["activeMode"]!!.jsonPrimitive.content)
        assertEquals("OVERHEAT", parsed["powerThermal"]!!.jsonObject["autoPausedReason"]!!.jsonPrimitive.content)
        assertTrue(parsed["recentLogs"]!!.jsonArray.isNotEmpty())

        // 4. 非法 format 返回工具级 isError
        val errResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":83,"method":"tools/call","params":{"name":"get_health_status","arguments":{"format":"xml"}}}""")
        }
        assertEquals("true", Json.parseToJsonElement(errResp.bodyAsText()).jsonObject["result"]!!.jsonObject["isError"]!!.jsonPrimitive.content)
    }

    @Test
    fun `mcp get_script_run_history and clear_script_run_history expose persisted stats and symmetric deletion`() = testApplication {
        val scriptsRoot = temp.newFolder("scripts_hist_mcp")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("hist_mcp_logs"))
        val historyStore = ScriptRunHistoryStore.forDirectory(temp.newFolder("hist_mcp_store"))

        val r1 = historyStore.recordStart("daily", "Daily", 0, RunTriggerSource.SCHEDULED, startedAtMs = 1_000L)
        historyStore.recordFinish("daily", r1.runId, RunExitReason.NORMAL, endedAtMs = 21_000L)
        val r2 = historyStore.recordStart("daily", "Daily", 0, RunTriggerSource.MCP, startedAtMs = 30_000L)
        historyStore.recordFinish("daily", r2.runId, RunExitReason.TIMEOUT, endedAtMs = 90_000L)

        val historyCtrl = object : ScriptRunHistoryController {
            override fun listRuns(scriptId: String, limit: Int, exitReason: RunExitReason?): List<ScriptRunRecord> =
                historyStore.listRuns(scriptId, limit, exitReason)
            override fun computeStats(scriptId: String): ScriptRunStats =
                historyStore.computeStats(scriptId)
            override fun clear(scriptId: String): Boolean =
                historyStore.clear(scriptId)
        }

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = NoopScriptRunner,
                scriptStream = NoopScriptRunner,
                logStore = logStore,
                runHistoryController = historyCtrl,
            )
        }

        // 1. 文本格式查询历史与统计
        val textResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":90,"method":"tools/call","params":{"name":"get_script_run_history","arguments":{"scriptId":"daily"}}}""")
        }
        val textBody = Json.parseToJsonElement(textResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(textBody.contains("totalRuns=2"))
        assertTrue(textBody.contains("successRate=50%"))
        assertTrue(textBody.contains("TIMEOUT"))
        assertTrue(textBody.contains("SCHEDULED"))

        // 2. JSON 格式 + exitReason 过滤
        val jsonResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":91,"method":"tools/call","params":{"name":"get_script_run_history","arguments":{"scriptId":"daily","exitReason":"TIMEOUT","format":"json"}}}""")
        }
        val jsonText = Json.parseToJsonElement(jsonResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        val parsed = Json.parseToJsonElement(jsonText).jsonObject
        assertEquals("2", parsed["stats"]!!.jsonObject["totalRuns"]!!.jsonPrimitive.content)
        assertEquals(1, parsed["runs"]!!.jsonArray.size)
        assertEquals("TIMEOUT", parsed["runs"]!!.jsonArray[0].jsonObject["exitReason"]!!.jsonPrimitive.content)

        // 3. 非法 exitReason 返回工具级错误
        val badResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":92,"method":"tools/call","params":{"name":"get_script_run_history","arguments":{"scriptId":"daily","exitReason":"BOGUS"}}}""")
        }
        assertEquals("true", Json.parseToJsonElement(badResp.bodyAsText()).jsonObject["result"]!!.jsonObject["isError"]!!.jsonPrimitive.content)

        // 4. 对称清空历史并验证落盘日志
        val clearResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":93,"method":"tools/call","params":{"name":"clear_script_run_history","arguments":{"scriptId":"daily"}}}""")
        }
        val clearText = Json.parseToJsonElement(clearResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(clearText.contains("deleted=true"))
        assertTrue(historyStore.listRuns("daily").isEmpty())
        assertTrue(logStore.readLines("daily").any { it.contains("HISTORY") })
    }

    @Test
    fun `mcp list_crash_reports get_crash_report and clear_crash_reports unify JVM crashes and Lua diagnostics`() = testApplication {
        val scriptsRoot = temp.newFolder("scripts_crash_mcp")
        val scriptDir = File(scriptsRoot, "chess").apply { mkdirs() }
        File(scriptDir, "main.lua").writeText("local x = nil\nlog(x.foo)\n")
        val crashMgr = CrashLogManager(temp.newFolder("crash_mcp_dir"), maxFiles = 10)
        crashMgr.writeCrash(
            threadName = "main",
            throwable = IllegalStateException("fatal boom"),
            appVersionName = "1.1.47",
            appVersionCode = 49,
            deviceSummary = "TestDev",
            nowMs = 1_700_000_001_000L,
        )
        val luaReport = crashMgr.writeLuaError(
            scriptId = "chess",
            scriptName = "Chess",
            rawError = "main.lua:2: attempt to index local 'x' (a nil value)",
            scriptDir = scriptDir,
            displayId = 0,
            appVersionName = "1.1.47",
            appVersionCode = 49,
            deviceSummary = "TestDev",
            nowMs = 1_700_000_002_000L,
        )!!

        val crashCtrl = object : CrashReportController {
            override fun listReports(kind: CrashReportKind?, scriptId: String?, limit: Int): List<CrashLogEntry> =
                crashMgr.listCrashLogs(kind = kind, scriptId = scriptId, limit = limit)
            override fun readReport(fileName: String): String? = crashMgr.readCrashLog(fileName)
            override fun deleteReport(fileName: String): Boolean = crashMgr.deleteCrashLog(fileName)
            override fun clearAll(): Int = crashMgr.clearAll()
        }

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = NoopScriptRunner,
                scriptStream = NoopScriptRunner,
                crashReportController = crashCtrl,
            )
        }

        // 1. JSON 列表过滤 LUA_ERROR
        val listResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":100,"method":"tools/call","params":{"name":"list_crash_reports","arguments":{"kind":"LUA_ERROR","scriptId":"chess","format":"json"}}}""")
        }
        val listText = Json.parseToJsonElement(listResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        val listJson = Json.parseToJsonElement(listText).jsonObject
        assertEquals("1", listJson["count"]!!.jsonPrimitive.content)
        assertEquals(luaReport.name, listJson["reports"]!!.jsonArray[0].jsonObject["fileName"]!!.jsonPrimitive.content)

        // 2. 不传 fileName 自动读取最新报告，包含 Lua 源码上下文
        val latestResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":101,"method":"tools/call","params":{"name":"get_crash_report","arguments":{}}}""")
        }
        val latestText = Json.parseToJsonElement(latestResp.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(latestText.contains("fileName=${luaReport.name}"))
        assertTrue(latestText.contains("[定位] main.lua:2"))
        assertTrue(latestText.contains("log(x.foo)"))

        // 3. 路径穿越应返回 isError=true
        val travResp = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":102,"method":"tools/call","params":{"name":"get_crash_report","arguments":{"fileName":"../secret.log"}}}""")
        }
        assertEquals("true", Json.parseToJsonElement(travResp.bodyAsText()).jsonObject["result"]!!.jsonObject["isError"]!!.jsonPrimitive.content)

        // 4. 对称删除单份报告后清空剩余报告
        val delOne = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":103,"method":"tools/call","params":{"name":"clear_crash_reports","arguments":{"fileName":"${luaReport.name}"}}}""")
        }
        assertTrue(Json.parseToJsonElement(delOne.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("Deleted crash report"))
        assertEquals(1, crashMgr.listCrashLogs().size)

        val delAll = client.post("/mcp") {
            setBody("""{"jsonrpc":"2.0","id":104,"method":"tools/call","params":{"name":"clear_crash_reports","arguments":{}}}""")
        }
        assertTrue(Json.parseToJsonElement(delAll.bodyAsText()).jsonObject["result"]!!.jsonObject["content"]!!.jsonArray[0].jsonObject["text"]!!.jsonPrimitive.content.contains("Cleared 1"))
        assertTrue(crashMgr.listCrashLogs().isEmpty())
    }
}
