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
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.Json
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkbenchWebPanelContractTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val context: Context = mockk(relaxed = true)
    private val prefs: SharedPreferences = mockk(relaxed = true)
    private val editor: SharedPreferences.Editor = mockk(relaxed = true)
    private val stringSetSlot = slot<Set<String>>()
    private var storedTokens = mutableSetOf<String>()

    private val fakeScriptRunner = object : ScriptRunner {
        override fun isRunning(scriptId: String) = false
        override suspend fun start(script: Script) = ScriptStartOutcome.Started
        override suspend fun startOnDisplay(script: Script, displayId: Int) = ScriptStartOutcome.Started
        override suspend fun stop(scriptId: String?) = Unit
    }

    private val fakeScriptStream = object : ScriptStream {
        override val logLines: Flow<ScriptLogLine> = emptyFlow()
        override val sharedData: Flow<Map<String, Map<String, Any>>> = emptyFlow()
        override val runningScriptIds: Flow<List<String>> = emptyFlow()
    }

    private val samplePng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)

    private val fakeDisplaySource = object : DisplaySource {
        override suspend fun getDisplays(): List<WorkbenchDisplaySummary> = listOf(
            WorkbenchDisplaySummary(id = 0, name = "Physical", width = 1080, height = 2400, isVirtual = false),
        )

        override suspend fun screenshot(displayId: Int, maxEdge: Int): Result<DisplayScreenshot> {
            if (displayId != 0) return Result.failure(IllegalArgumentException("Display $displayId not found"))
            return Result.success(
                DisplayScreenshot(
                    png = samplePng,
                    width = 1080,
                    height = 2400,
                    imageWidth = 432,
                    imageHeight = 960,
                ),
            )
        }
    }

    private class FakeReplRunner : ReplRunner {
        private val _state = MutableStateFlow<List<ReplState>>(emptyList())
        override val state: StateFlow<List<ReplState>> = _state
        override val logLines: Flow<ReplLogLine> = emptyFlow()
        override val chunks: Flow<ReplChunk> = emptyFlow()
        override val sharedData: Flow<Map<String, Map<String, Any>>> = emptyFlow()

        override suspend fun open(displayId: Int, scriptId: String?): Result<ReplInfo> {
            val info = ReplInfo(id = "repl-1", displayId = displayId, scriptId = scriptId)
            _state.value = listOf(ReplState(info = info, busy = false))
            return Result.success(info)
        }

        override suspend fun reset(id: String): Result<ReplInfo>? =
            _state.value.find { it.info.id == id }?.let { Result.success(it.info) }

        override suspend fun close(id: String): Boolean {
            val existed = _state.value.any { it.info.id == id }
            _state.value = _state.value.filterNot { it.info.id == id }
            return existed
        }

        override suspend fun eval(id: String, code: String, client: String): ReplResult =
            ReplResult(ReplStatus.OK, "eval:$code")

        override fun interrupt(id: String): Boolean = _state.value.any { it.info.id == id }
    }

    @Before
    fun setup() {
        storedTokens = mutableSetOf()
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
        every { prefs.getString(any(), any()) } returns "test-instance-id"
    }

    @Test
    fun `QrCodeEncoder generates spec-compliant finder, timing, dark module and handles long URLs`() {
        val url = "http://192.168.1.20:8787/web?ot=0123456789abcdef01234567"
        val qr = QrCodeEncoder.encode(url)
        assertTrue(qr.version in 3..5)
        assertEquals(17 + qr.version * 4, qr.size)
        // Determinism
        assertEquals(qr, QrCodeEncoder.encode(url))

        // Verify 3 finder centers are dark and surrounded by dark outer 7x7 rings
        val centers = listOf(3 to 3, (qr.size - 4) to 3, 3 to (qr.size - 4))
        for ((cx, cy) in centers) {
            assertTrue("center ($cx,$cy) must be dark", qr[cx, cy])
            assertFalse("ring-2 must be light", qr[cx - 2, cy])
            assertTrue("ring-3 must be dark", qr[cx - 3, cy])
        }
        // Dark module at (8, size - 8)
        assertTrue(qr[8, qr.size - 8])
        // Timing pattern at row 6 / col 6 between finders
        for (i in 8 until qr.size - 8) {
            assertEquals(i % 2 == 0, qr[i, 6])
            assertEquals(i % 2 == 0, qr[6, i])
        }

        // Long payload triggering Version 7+ (version info bits)
        val longUrl = "http://192.168.100.200:8787/web?ot=" + "a".repeat(95)
        val longQr = QrCodeEncoder.encode(longUrl)
        assertTrue(longQr.version >= 7)
        assertEquals(17 + longQr.version * 4, longQr.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `QrCodeEncoder rejects empty payload`() {
        QrCodeEncoder.encode("")
    }

    @Test(expected = IllegalArgumentException::class)
    fun `QrCodeEncoder rejects oversized payload`() {
        QrCodeEncoder.encode("x".repeat(300))
    }

    @Test
    fun `QR one-time token pairing lifecycle, log persistence, screenshot and REPL end-to-end`() = testApplication {
        val authStore = WorkbenchAuthStore(context)
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs"))
        val replRunner = FakeReplRunner()
        val scriptsRoot = tempFolder.newFolder("scripts")

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = fakeScriptRunner,
                scriptStream = fakeScriptStream,
                displaySource = fakeDisplaySource,
                authStore = authStore,
                repl = replRunner,
                logStore = logStore,
            )
        }

        // 1. Web panel shell is accessible without auth; protected endpoints reject unauthenticated access
        val webResp = client.get("/web")
        assertEquals(HttpStatusCode.OK, webResp.status)
        val html = webResp.bodyAsText()
        assertTrue(html.contains("MoonClicker Web 调试面板"))
        assertTrue(html.contains("/pair/token"))
        assertTrue(html.contains("vision.find_multi_color"))

        val unauthShot = client.get("/displays/0/screenshot")
        assertEquals(HttpStatusCode.Unauthorized, unauthShot.status)

        // 2. Start & stop symmetry for pairing mode
        authStore.startPairingMode()
        val ot1 = authStore.oneTimePairingToken.value
        assertNotNull(ot1)
        assertEquals(24, ot1!!.length)
        assertEquals("http://192.168.1.20:8787/web?ot=$ot1", authStore.buildPairingUrl("192.168.1.20:8787"))

        authStore.stopPairingMode()
        assertNull(authStore.oneTimePairingToken.value)
        assertNull(authStore.buildPairingUrl("192.168.1.20:8787"))

        // 3. Exchange one-time token for persistent Bearer token
        authStore.startPairingMode()
        val ot2 = authStore.oneTimePairingToken.value!!
        val pairResp = client.post("/pair/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"token":"$ot2"}""")
        }
        assertEquals(HttpStatusCode.OK, pairResp.status)
        val bearerToken = Json.decodeFromString<PairResponse>(pairResp.bodyAsText()).token
        assertTrue(authStore.isValidToken(bearerToken))
        assertFalse(authStore.isPairingActive.value)
        assertNull(authStore.oneTimePairingToken.value)

        // 4. Replaying the same one-time token must fail (single-use)
        val replayResp = client.post("/pair/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"token":"$ot2"}""")
        }
        assertEquals(HttpStatusCode.Forbidden, replayResp.status)

        // 5. PersistentLogStore recorded pairing success
        val sysLogs = logStore.readLines("_system_workbench", 20)
        assertTrue(sysLogs.any { it.contains("QR one-time token pairing succeeded") })

        // 6. Authenticated live screenshot returns PNG + logical dimension headers
        val shotResp = client.get("/displays/0/screenshot?maxEdge=960") {
            header(HttpHeaders.Authorization, "Bearer $bearerToken")
        }
        assertEquals(HttpStatusCode.OK, shotResp.status)
        assertEquals("1080", shotResp.headers["X-Display-Width"])
        assertEquals("2400", shotResp.headers["X-Display-Height"])
        assertEquals("432", shotResp.headers["X-Image-Width"])
        assertEquals("960", shotResp.headers["X-Image-Height"])
        assertArrayEquals(samplePng, shotResp.bodyAsBytes())

        // 7. Authenticated REPL open -> eval -> close full lifecycle
        val openResp = client.post("/repl/open") {
            header(HttpHeaders.Authorization, "Bearer $bearerToken")
            contentType(ContentType.Application.Json)
            setBody("""{"displayId":0}""")
        }
        assertEquals(HttpStatusCode.OK, openResp.status)
        val replId = Json.decodeFromString<ReplStatusResponse>(openResp.bodyAsText()).id

        val evalResp = client.post("/repl/$replId/eval") {
            header(HttpHeaders.Authorization, "Bearer $bearerToken")
            contentType(ContentType.Application.Json)
            setBody("""{"code":"return 1+1","client":"web-panel"}""")
        }
        assertEquals(HttpStatusCode.OK, evalResp.status)
        assertTrue(evalResp.bodyAsText().contains("eval:return 1+1"))

        val closeResp = client.post("/repl/$replId/close") {
            header(HttpHeaders.Authorization, "Bearer $bearerToken")
        }
        assertEquals(HttpStatusCode.OK, closeResp.status)
    }

    @Test
    fun `QR one-time token pairing enforces brute-force lockout and logs it`() = testApplication {
        val authStore = WorkbenchAuthStore(context)
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs_lockout"))
        val scriptsRoot = tempFolder.newFolder("scripts_lockout")

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = fakeScriptRunner,
                scriptStream = fakeScriptStream,
                authStore = authStore,
                logStore = logStore,
            )
        }

        authStore.startPairingMode()
        repeat(2) {
            val resp = client.post("/pair/token") {
                contentType(ContentType.Application.Json)
                setBody("""{"token":"wrong-token-$it"}""")
            }
            assertEquals(HttpStatusCode.Unauthorized, resp.status)
        }
        val lockoutResp = client.post("/pair/token") {
            contentType(ContentType.Application.Json)
            setBody("""{"token":"wrong-token-3"}""")
        }
        assertEquals(HttpStatusCode.TooManyRequests, lockoutResp.status)
        assertFalse(authStore.isPairingActive.value)
        assertTrue(logStore.readLines("_system_workbench", 20).any { it.contains("QR pairing locked out") })
    }
}
