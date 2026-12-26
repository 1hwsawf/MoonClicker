package com.xaxaxax.moonclicker.workbench

import android.content.Context
import android.content.SharedPreferences
import com.xaxaxax.moonclicker.security.KeystoreSecretCipher
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class WorkbenchSecurityAndLifecycleHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `WorkbenchAuthStore uses monotonic clock for pairing expiry and lockout and rejects malformed pairing address`() {
        val context: Context = mockk(relaxed = true)
        val prefs: SharedPreferences = mockk(relaxed = true)
        val editor: SharedPreferences.Editor = mockk(relaxed = true)
        val stringSetSlot = slot<Set<String>>()
        var storedTokens = mutableSetOf<String>()

        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { prefs.edit() } returns editor
        every { editor.putBoolean(any(), any()) } returns editor
        every { editor.putStringSet(any(), capture(stringSetSlot)) } answers {
            storedTokens = stringSetSlot.captured.toMutableSet()
            editor
        }
        every { prefs.getStringSet(any(), any()) } answers { storedTokens }
        every { prefs.getBoolean(any(), true) } returns true

        var wallMs = 1_700_000_000_000L
        var monoNs = 10_000_000_000L
        val store = WorkbenchAuthStore(
            context = context,
            secretCipher = KeystoreSecretCipher.defaultCipher(),
            nowMs = { wallMs },
            nowNs = { monoNs },
        )

        val pin = store.startPairingMode()
        assertNotNull(store.buildPairingUrl("192.168.1.10:8787"))
        assertNull(store.buildPairingUrl("192.168.1.10:8787/evil"))
        assertNull(store.buildPairingUrl("user@192.168.1.10:8787"))
        assertNull(store.buildPairingUrl("192.168.1.10:8787\r\nX-Inject: 1"))

        // 壁钟倒退 1 小时不应延长配对窗口；单调时钟推进超过 5 分钟后必须失效
        wallMs -= 3_600_000L
        monoNs += 5 * 60 * 1_000_000_000L + 1_000_000L
        assertFalse(store.checkAndExpirePairingMode())
        assertEquals(PairResult.PairingModeInactive, store.pairWithPin(pin))

        // 连续 3 次错误触发锁定，壁钟倒退不影响 60 秒后正常解锁
        store.startPairingMode()
        assertEquals(PairResult.InvalidPin, store.pairWithPin("000000"))
        assertEquals(PairResult.InvalidPin, store.pairWithPin("000001"))
        val locked = store.pairWithPin("000002")
        assertTrue(locked is PairResult.LockedOut)

        wallMs -= 10_000_000L
        monoNs += 61 * 1_000_000_000L
        val nextPin = store.startPairingMode()
        val ok = store.pairWithPin(nextPin)
        assertTrue(ok is PairResult.Success)
    }

    @Test
    fun `WorkbenchTlsCertificateStore strictly validates IPv4 literals without DNS lookup`() {
        assertNotNull(WorkbenchTlsCertificateStore.parseIpv4Bytes("192.168.1.1"))
        assertNotNull(WorkbenchTlsCertificateStore.parseIpv4Bytes("127.0.0.1"))
        assertNull(WorkbenchTlsCertificateStore.parseIpv4Bytes("256.0.0.1"))
        assertNull(WorkbenchTlsCertificateStore.parseIpv4Bytes("evil.example.com"))
        assertNull(WorkbenchTlsCertificateStore.parseIpv4Bytes("192.168.1"))
        assertNull(WorkbenchTlsCertificateStore.parseIpv4Bytes("192.168.1.1:8788"))

        val ksFile = File(tempFolder.root, WorkbenchTlsCertificateStore.FILE_NAME)
        val store = WorkbenchTlsCertificateStore(ksFile)
        val material = store.getOrCreate(lanIpv4 = "not-an-ip.example.invalid")
        assertEquals(setOf("127.0.0.1"), material.sanIps)
    }

    @Test
    fun `WorkbenchTlsProxy rejects invalid port bounds before binding`() {
        val ksFile = File(tempFolder.root, "proxy_tls.p12")
        val material = WorkbenchTlsCertificateStore(ksFile).getOrCreate()
        val badProxy = WorkbenchTlsProxy(
            bindHost = "127.0.0.1",
            httpsPort = 0,
            upstreamPort = 0,
            tlsMaterial = material,
        )
        var threw = false
        try {
            badProxy.start()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue(threw)
        assertFalse(badProxy.isRunning())
    }

    @Test
    fun `McpAuditStore clamps non-positive limits and redacts composite sensitive keys`() {
        val dir = tempFolder.newFolder("audit")
        val store = McpAuditStore.forDirectory(dir, maxEntries = 0, maxBytes = 0L)
        store.record(
            tool = "set_script_variable",
            args = buildJsonObject {
                put("scriptId", "demo")
                put("authToken", "super-secret-value")
                put("webhookSecret", "whsec_12345")
                put("clientPassword", "p@ssw0rd")
            },
            success = true,
            durationMs = 12L,
        )
        val recent = store.readRecent(limit = 10)
        assertEquals(1, recent.size)
        val summary = recent.first().argsSummary
        assertTrue(summary.contains("scriptId=demo"))
        assertFalse(summary.contains("super-secret-value"))
        assertFalse(summary.contains("whsec_12345"))
        assertFalse(summary.contains("p@ssw0rd"))
        assertTrue(summary.contains("authToken=<redacted:"))
        assertTrue(summary.contains("webhookSecret=<redacted:"))
        assertTrue(summary.contains("clientPassword=<redacted:"))
    }
}
