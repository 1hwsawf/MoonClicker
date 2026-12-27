package com.xaxaxax.moonclicker.workbench

import android.content.Context
import android.content.SharedPreferences
import com.xaxaxax.moonclicker.security.KeystoreSecretCipher
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptLogLine
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import com.xaxaxax.moonclicker.ui.editor.LuaAutoIndent
import com.xaxaxax.moonclicker.ui.editor.LuaSyntaxTokenizer
import com.xaxaxax.moonclicker.ui.editor.LuaTokenType
import com.xaxaxax.moonclicker.ui.editor.LuaUndoHistory
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WorkbenchServerAndEditorHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val noopRunner = object : ScriptRunner {
        override fun isRunning(scriptId: String): Boolean = false
        override suspend fun start(script: Script): ScriptStartOutcome = ScriptStartOutcome.Started
        override suspend fun startOnDisplay(script: Script, displayId: Int): ScriptStartOutcome = ScriptStartOutcome.Started
        override suspend fun stop(scriptId: String?) = Unit
    }

    private val noopStream = object : ScriptStream {
        override val logLines: Flow<ScriptLogLine> = emptyFlow()
        override val sharedData: Flow<Map<String, Map<String, Any>>> = emptyFlow()
        override val runningScriptIds: Flow<List<String>> = emptyFlow()
    }

    private fun createTestAuthStore(): WorkbenchAuthStore {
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

        return WorkbenchAuthStore(
            context = context,
            secretCipher = KeystoreSecretCipher.defaultCipher(),
        )
    }

    @Test
    fun pairEndpoints_rejectOversizedBodies_andWebPanelSetsSecurityHeaders() = testApplication {
        val scriptsRoot = tempFolder.newFolder("scripts")
        val authStore = createTestAuthStore()
        val pin = authStore.startPairingMode()

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = noopRunner,
                scriptStream = noopStream,
                authStore = authStore,
            )
        }

        val oversizedBody = "x".repeat(WorkbenchServer.MAX_PAIR_BODY_BYTES + 128)
        val pairResp = client.post("/pair") { setBody(oversizedBody) }
        assertEquals(HttpStatusCode.PayloadTooLarge, pairResp.status)

        val pairTokenResp = client.post("/pair/token") { setBody(oversizedBody) }
        assertEquals(HttpStatusCode.PayloadTooLarge, pairTokenResp.status)

        // Normal PIN pairing still works
        val okPair = client.post("/pair") { setBody("""{"pin":"$pin"}""") }
        assertEquals(HttpStatusCode.OK, okPair.status)

        // Web panel returns hardening headers
        val webResp = client.get("/web")
        assertEquals(HttpStatusCode.OK, webResp.status)
        assertEquals("no-store", webResp.headers[HttpHeaders.CacheControl])
        assertEquals("nosniff", webResp.headers["X-Content-Type-Options"])
        assertEquals("DENY", webResp.headers["X-Frame-Options"])
    }

    @Test
    fun mcpAuditEndpoint_clampsInvalidLimit_andIgnoresControlCharFilter() = testApplication {
        val scriptsRoot = tempFolder.newFolder("scripts_audit")
        val auditDir = tempFolder.newFolder("audit")
        val auditStore = McpAuditStore.forDirectory(auditDir)
        auditStore.record(
            tool = "start_script",
            args = buildJsonObject { put("id", "demo") },
            success = true,
            durationMs = 12L,
        )

        application {
            workbenchModule(
                scriptsRoot = scriptsRoot,
                scriptRunner = noopRunner,
                scriptStream = noopStream,
                auditStore = auditStore,
            )
        }

        val respNegative = client.get("/mcp/audit?limit=-10&tool=bad%0Atool")
        assertEquals(HttpStatusCode.OK, respNegative.status)
        val respHuge = client.get("/mcp/audit?limit=999999")
        assertEquals(HttpStatusCode.OK, respHuge.status)
    }

    @Test
    fun qrCodeEncoder_andQrMatrix_enforceBoundsUpfront() {
        try {
            QrCodeEncoder.encode("")
            fail("Expected empty payload to throw")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            QrCodeEncoder.encode("A".repeat(QrCodeEncoder.MAX_INPUT_BYTES + 1))
            fail("Expected oversized payload to throw")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        val valid = QrCodeEncoder.encode("http://192.168.1.20:8787/web?ot=abc123")
        assertTrue(valid.version in 1..10)
        assertEquals(17 + valid.version * 4, valid.size)

        try {
            QrMatrix(version = 0, size = 17, modules = BooleanArray(17 * 17))
            fail("Expected invalid version to throw")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        try {
            QrMatrix(version = 1, size = 21, modules = BooleanArray(10))
            fail("Expected mismatched modules length to throw")
        } catch (_: IllegalArgumentException) {
            // expected
        }
    }

    @Test
    fun luaEditorEngine_handlesBounds_stringAwareIndent_andNonPositiveUndoLimit() {
        // 1. Tokenizer respects maxLength and caps long-bracket equals
        assertTrue(LuaSyntaxTokenizer.tokenize("local x = 1", maxLength = 0).isEmpty())
        val cappedTokens = LuaSyntaxTokenizer.tokenize("local x = 1\nlocal y = 2", maxLength = 5)
        assertEquals(1, cappedTokens.size)
        assertEquals(LuaTokenType.KEYWORD, cappedTokens.first().type)

        val hugeBracket = "[" + "=".repeat(LuaSyntaxTokenizer.MAX_LONG_BRACKET_EQUALS + 20) + "[hello"
        val bracketTokens = LuaSyntaxTokenizer.tokenize(hugeBracket)
        assertTrue(bracketTokens.none { it.type == LuaTokenType.STRING })

        // 2. Auto-indent does NOT treat "--" inside string literal as trailing comment
        val lineWithDashesInString = """if msg == "--hello" then"""
        val indented = LuaAutoIndent.applyNewlineIndent(lineWithDashesInString, lineWithDashesInString.length)
        assertTrue(
            "Expected auto-indent after string containing --, got: ${indented.text}",
            indented.text.endsWith("\n${LuaAutoIndent.INDENT_UNIT}"),
        )

        // Real trailing comment is still stripped properly
        val lineWithComment = "local x = 1 -- then"
        val notIndented = LuaAutoIndent.applyNewlineIndent(lineWithComment, lineWithComment.length)
        assertTrue(notIndented.text.endsWith("\n"))
        assertFalse(notIndented.text.endsWith("\n${LuaAutoIndent.INDENT_UNIT}"))

        // 3. LuaUndoHistory clamps maxSnapshots <= 0 safely to 1
        val history = LuaUndoHistory(initialText = "v0", maxSnapshots = 0)
        assertEquals("v0", history.current.text)
        history.push("v1", 2)
        assertEquals("v1", history.current.text)
        assertFalse(history.canUndo)
        assertNull(history.undo())
    }
}
