package com.xaxaxax.moonclicker.workbench

import android.content.Context
import android.content.SharedPreferences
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
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import java.io.File
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * AUD-D2 回归与契约测试：
 * 覆盖 Workbench 未配对 / Token 缺失 / Token 失效与吊销的友好降级，
 * 以及 `/scripts`、`/vision`、`/repl`、`/mcp` 路由在路径穿越、异常入参、空目录场景下的稳定性。
 */
class WorkbenchRouteResilienceContractTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private val json = Json { ignoreUnknownKeys = true }

    private fun newAuthStore(): WorkbenchAuthStore {
        val context: Context = mockk(relaxed = true)
        val prefs: SharedPreferences = mockk(relaxed = true)
        val editor: SharedPreferences.Editor = mockk(relaxed = true)
        val stringSetSlot = slot<Set<String>>()
        var storedTokens = mutableSetOf<String>()

        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { prefs.edit() } returns editor
        every { editor.putBoolean(any(), any()) } returns editor
        every { editor.putString(any(), any()) } returns editor
        every { editor.putStringSet(any(), capture(stringSetSlot)) } answers {
            storedTokens = stringSetSlot.captured.toMutableSet()
            editor
        }
        every { prefs.getStringSet(any(), any()) } answers { storedTokens }
        every { prefs.getBoolean(any(), true) } returns true
        every { prefs.getString(any(), any()) } returns null
        return WorkbenchAuthStore(context)
    }

    private fun newScriptRunner(): ScriptRunner = object : ScriptRunner {
        override suspend fun start(script: Script): ScriptStartOutcome = ScriptStartOutcome.Started
        override suspend fun startOnDisplay(script: Script, displayId: Int): ScriptStartOutcome = ScriptStartOutcome.Started
        override suspend fun stop(scriptId: String?) = Unit
        override fun isRunning(scriptId: String): Boolean = false
    }

    private fun newScriptStream(): ScriptStream = object : ScriptStream {
        override val sharedData: Flow<Map<String, Map<String, Any>>> = flowOf(emptyMap())
        override val logLines: Flow<ScriptLogLine> = emptyFlow()
        override val runningScriptIds: Flow<List<String>> = flowOf(emptyList())
    }

    private fun newReplRunner(): ReplRunner = object : ReplRunner {
        override val state = MutableStateFlow<List<ReplState>>(emptyList())
        override val logLines = MutableSharedFlow<ReplLogLine>(extraBufferCapacity = 4)
        override val chunks = MutableSharedFlow<ReplChunk>(replay = 4)
        override val sharedData: Flow<Map<String, Map<String, Any>>> = flowOf(emptyMap())
        private var nextId = 1

        override suspend fun open(displayId: Int, scriptId: String?): Result<ReplInfo> {
            val info = ReplInfo((nextId++).toString(), displayId, scriptId)
            state.value = state.value + ReplState(info)
            return Result.success(info)
        }

        override suspend fun reset(id: String): Result<ReplInfo>? =
            state.value.find { it.info.id == id }?.let { Result.success(it.info) }

        override suspend fun close(id: String): Boolean {
            val before = state.value
            state.value = before.filterNot { it.info.id == id }
            return before.size != state.value.size
        }

        override suspend fun eval(id: String, code: String, client: String): ReplResult =
            ReplResult(ReplStatus.OK, "ok")

        override fun interrupt(id: String): Boolean = false
    }

    private fun createSampleScript(root: File, id: String = "demo"): File {
        val dir = File(root, id).apply { mkdirs() }
        File(dir, Script.MAIN_FILE).writeText("log('hello')\n")
        File(dir, "button.png").writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47))
        return dir
    }

    @Test
    fun `unpaired and revoked token flows degrade with structured JSON hints and audit logs`() = testApplication {
        val scriptsRoot = tmp.newFolder("scripts_auth")
        createSampleScript(scriptsRoot)
        val authStore = newAuthStore()
        val logStore = PersistentLogStore.forDirectory(tmp.newFolder("logs_auth"))

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = newScriptRunner(),
                scriptStream = newScriptStream(),
                authStore = authStore,
                repl = newReplRunner(),
                logStore = logStore,
            )
        }

        // 1. /health 和 /auth/status 始终免鉴权可达
        val health = client.get("/health")
        assertEquals(HttpStatusCode.OK, health.status)
        assertEquals("OK", health.bodyAsText())

        val statusBefore = json.decodeFromString<WorkbenchAuthStatus>(client.get("/auth/status").bodyAsText())
        assertTrue(statusBefore.authRequired)
        assertFalse(statusBefore.paired)
        assertFalse(statusBefore.pairingActive)
        assertEquals(0, statusBefore.pairedClientCount)

        // 2. 未配对时访问受保护路由返回结构化 NOT_PAIRED 错误 + WWW-Authenticate 头
        val unpairedResp = client.get("/scripts")
        assertEquals(HttpStatusCode.Unauthorized, unpairedResp.status)
        assertNotNull(unpairedResp.headers[HttpHeaders.WWWAuthenticate])
        val unpairedErr = json.decodeFromString<WorkbenchAuthError>(unpairedResp.bodyAsText())
        assertEquals("NOT_PAIRED", unpairedErr.code)
        assertFalse(unpairedErr.paired)
        assertFalse(unpairedErr.pairingActive)
        assertTrue(unpairedErr.hint.isNotBlank())

        // MCP 路由未配对时同样友好降级
        val mcpUnpaired = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"ping"}""")
        }
        assertEquals(HttpStatusCode.Unauthorized, mcpUnpaired.status)
        assertEquals("NOT_PAIRED", json.decodeFromString<WorkbenchAuthError>(mcpUnpaired.bodyAsText()).code)

        // 未开启配对模式时调用 /pair 返回 403
        val pairInactive = client.post("/pair") {
            contentType(ContentType.Application.Json)
            setBody("""{"pin":"123456"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, pairInactive.status)

        // 3. 开启配对模式后，/auth/status 与 401 提示均反映 pairingActive=true
        val pin = authStore.startPairingMode()
        val statusPairing = json.decodeFromString<WorkbenchAuthStatus>(client.get("/auth/status").bodyAsText())
        assertTrue(statusPairing.pairingActive)
        assertFalse(statusPairing.paired)

        val pairOk = client.post("/pair") {
            contentType(ContentType.Application.Json)
            setBody("""{"pin":"$pin"}""")
        }
        assertEquals(HttpStatusCode.OK, pairOk.status)
        val token1 = json.decodeFromString<PairResponse>(pairOk.bodyAsText()).token
        assertTrue(token1.isNotBlank())

        // 4. 配对后：缺 Token -> TOKEN_MISSING，错误 Token -> TOKEN_INVALID
        val missingResp = client.get("/scripts")
        assertEquals(HttpStatusCode.Unauthorized, missingResp.status)
        val missingErr = json.decodeFromString<WorkbenchAuthError>(missingResp.bodyAsText())
        assertEquals("TOKEN_MISSING", missingErr.code)
        assertTrue(missingErr.paired)

        val invalidResp = client.get("/scripts") {
            header(HttpHeaders.Authorization, "Bearer wrong-token")
        }
        assertEquals(HttpStatusCode.Unauthorized, invalidResp.status)
        val invalidErr = json.decodeFromString<WorkbenchAuthError>(invalidResp.bodyAsText())
        assertEquals("TOKEN_INVALID", invalidErr.code)
        assertTrue(invalidErr.paired)

        // 5. 合法 Bearer Header 与 query token 均可访问受保护路由（含 /mcp）
        val okHeader = client.get("/scripts") {
            header(HttpHeaders.Authorization, "Bearer $token1")
        }
        assertEquals(HttpStatusCode.OK, okHeader.status)

        val okQuery = client.get("/device?token=$token1")
        assertEquals(HttpStatusCode.OK, okQuery.status)

        val mcpOk = client.post("/mcp") {
            header(HttpHeaders.Authorization, "Bearer $token1")
            contentType(ContentType.Application.Json)
            setBody("""{"jsonrpc":"2.0","id":1,"method":"ping"}""")
        }
        assertEquals(HttpStatusCode.OK, mcpOk.status)

        // 6. 吊销全部 Token 后旧 Token 降级为 NOT_PAIRED
        authStore.revokeAllTokens()
        val revokedResp = client.get("/scripts") {
            header(HttpHeaders.Authorization, "Bearer $token1")
        }
        assertEquals(HttpStatusCode.Unauthorized, revokedResp.status)
        val revokedErr = json.decodeFromString<WorkbenchAuthError>(revokedResp.bodyAsText())
        assertEquals("NOT_PAIRED", revokedErr.code)
        assertFalse(revokedErr.paired)

        // 7. 鉴权失败与配对事件均落盘到 PersistentLogStore
        val authLogs = logStore.readLines("_system_workbench", 20)
        assertTrue(authLogs.any { it.contains("[AUTH] 401 NOT_PAIRED") })
        assertTrue(authLogs.any { it.contains("[AUTH] 401 TOKEN_MISSING") })
        assertTrue(authLogs.any { it.contains("[AUTH] 401 TOKEN_INVALID") })
        assertTrue(authLogs.any { it.contains("[AUTH] Pairing succeeded") })
    }

    @Test
    fun `scripts vision repl and mcp routes reject path traversal malformed input and handle empty root`() = testApplication {
        val scriptsRoot = tmp.newFolder("scripts_routes")
        createSampleScript(scriptsRoot, "demo")
        val replRunner = newReplRunner()

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = newScriptRunner(),
                scriptStream = newScriptStream(),
                repl = replRunner,
                ocrAvailable = { false },
            )
        }

        // /scripts 路径穿越与异常请求
        assertEquals(HttpStatusCode.NotFound, client.get("/scripts/nonexistent").status)
        assertEquals(HttpStatusCode.NotFound, client.post("/scripts/nonexistent/run").status)
        assertEquals(
            HttpStatusCode.BadRequest,
            client.post("/scripts/demo/rename") {
                contentType(ContentType.Application.Json)
                setBody("{broken json")
            }.status,
        )
        assertEquals(
            HttpStatusCode.BadRequest,
            client.post("/scripts/demo/rename") {
                contentType(ContentType.Application.Json)
                setBody("""{"from":"main.lua","to":"../escape.lua"}""")
            }.status,
        )

        // /vision-test 路径穿越与非法 ROI 防护
        val vtTraversal = client.post("/scripts/demo/vision-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"displayId":1,"image":"../../etc/passwd","roi":{"x":0,"y":0,"w":10,"h":10},"threshold":0.8}""")
        }
        assertEquals(HttpStatusCode.BadRequest, vtTraversal.status)

        val vtAbsPath = client.post("/scripts/demo/vision-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"displayId":1,"image":"/etc/passwd","roi":{"x":0,"y":0,"w":10,"h":10},"threshold":0.8}""")
        }
        assertEquals(HttpStatusCode.BadRequest, vtAbsPath.status)

        val vtBadRoi = client.post("/scripts/demo/vision-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"displayId":1,"image":"button.png","roi":{"x":0,"y":0,"w":0,"h":10},"threshold":0.8}""")
        }
        assertEquals(HttpStatusCode.BadRequest, vtBadRoi.status)

        val vtOk = client.post("/scripts/demo/vision-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"displayId":1,"image":"button.png","roi":{"x":10,"y":20,"w":30,"h":40},"threshold":0.8}""")
        }
        assertEquals(HttpStatusCode.Accepted, vtOk.status)

        // /templates 路径穿越与非正 ROI 防护
        val tplBackslash = client.put("/scripts/demo/templates/..%5Cevil.png?x=0&y=0&w=10&h=10") {
            setBody(byteArrayOf(1, 2, 3))
        }
        assertEquals(HttpStatusCode.BadRequest, tplBackslash.status)

        val tplZeroRoi = client.put("/scripts/demo/templates/ok.png?x=0&y=0&w=0&h=10") {
            setBody(byteArrayOf(1, 2, 3))
        }
        assertEquals(HttpStatusCode.BadRequest, tplZeroRoi.status)

        val tplDelBackslash = client.delete("/scripts/demo/templates/..%5Cevil.png")
        assertEquals(HttpStatusCode.BadRequest, tplDelBackslash.status)

        // /ocr-test 缺 OCR 套件时返回 412
        val ocrUnavailable = client.post("/ocr-test") {
            contentType(ContentType.Application.Json)
            setBody("""{"displayId":1,"mode":"read_lines"}""")
        }
        assertEquals(HttpStatusCode.PreconditionFailed, ocrUnavailable.status)

        // /repl/open 非法 scriptId 防护与不存在 session 404
        val replTraversal = client.post("/repl/open") {
            contentType(ContentType.Application.Json)
            setBody("""{"displayId":1,"scriptId":"../escape"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, replTraversal.status)

        val replBackslash = client.post("/repl/open") {
            contentType(ContentType.Application.Json)
            setBody("""{"displayId":1,"scriptId":"a\\b"}""")
        }
        assertEquals(HttpStatusCode.BadRequest, replBackslash.status)

        val replMalformed = client.post("/repl/open") {
            contentType(ContentType.Application.Json)
            setBody("not-json")
        }
        assertEquals(HttpStatusCode.BadRequest, replMalformed.status)

        assertEquals(HttpStatusCode.NotFound, client.get("/repl/999").status)
        assertEquals(HttpStatusCode.NotFound, client.post("/repl/999/close").status)

        // /mcp 非法 JSON 遵循 JSON-RPC 2.0 优雅返回错误载荷（不崩溃 500）
        val mcpMalformed = client.post("/mcp") {
            contentType(ContentType.Application.Json)
            setBody("{not-valid-json")
        }
        assertEquals(HttpStatusCode.OK, mcpMalformed.status)
        assertTrue(mcpMalformed.bodyAsText().contains("\"error\""))
    }

    @Test
    fun `empty or nonexistent scriptsRoot degrades cleanly without 500`() = testApplication {
        val nonexistentRoot = File(tmp.root, "does_not_exist_yet")

        application {
            workbenchModule(
                scriptsRoot = nonexistentRoot,
                scriptRunner = newScriptRunner(),
                scriptStream = newScriptStream(),
            )
        }

        val listResp = client.get("/scripts")
        assertEquals(HttpStatusCode.OK, listResp.status)
        assertEquals("[]", listResp.bodyAsText().trim())

        assertEquals(HttpStatusCode.NotFound, client.get("/scripts/any").status)
        assertEquals(HttpStatusCode.NotFound, client.get("/scripts/any/templates").status)
    }
}
