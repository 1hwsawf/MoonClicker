package com.xaxaxax.moonclicker.workbench

import android.content.Context
import android.content.SharedPreferences
import com.xaxaxax.moonclicker.security.KeystoreSecretCipher
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import javax.crypto.KeyGenerator

class WorkbenchAuthEncryptionTest {
    private val context: Context = mockk(relaxed = true)
    private val prefs: SharedPreferences = mockk(relaxed = true)
    private val editor: SharedPreferences.Editor = mockk(relaxed = true)

    private val stringSetSlot = slot<Set<String>>()
    private var storedTokens = mutableSetOf<String>()

    @Before
    fun setup() {
        storedTokens = mutableSetOf()
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { prefs.edit() } returns editor
        every { editor.putBoolean(any(), any()) } returns editor
        every { editor.putStringSet(any(), capture(stringSetSlot)) } answers {
            storedTokens = stringSetSlot.captured.toMutableSet()
            editor
        }
        every { prefs.getStringSet(any(), any()) } answers { storedTokens.toSet() }
        every { prefs.getBoolean(any(), true) } returns true
    }

    private fun newTestCipher() = KeyGenerator.getInstance("AES").run {
        init(256)
        KeystoreSecretCipher.forSecretKey(generateKey())
    }

    @Test
    fun `authorized tokens are stored encrypted and reloaded transparently`() {
        val cipher = newTestCipher()
        val store = WorkbenchAuthStore(context, cipher)
        val pin = store.startPairingMode()
        val res = store.pairWithPin(pin) as PairResult.Success

        // Raw persisted SharedPreferences set must contain only encrypted entries
        assertEquals(1, storedTokens.size)
        val rawStored = storedTokens.first()
        assertTrue(rawStored.startsWith(KeystoreSecretCipher.PREFIX_V1))
        assertFalse(rawStored.contains(res.token))

        // Reload in a fresh WorkbenchAuthStore instance with the same Keystore key
        val reloaded = WorkbenchAuthStore(context, cipher)
        assertTrue(reloaded.isValidToken(res.token))
        assertEquals(1, reloaded.authorizedTokens.value.size)

        // Revoke symmetrically clears persisted storage
        reloaded.revokeToken(res.token)
        assertFalse(reloaded.isValidToken(res.token))
        assertTrue(storedTokens.isEmpty())
    }

    @Test
    fun `legacy plaintext tokens auto-migrate to encrypted form and corrupt entries are skipped`() {
        val cipher = newTestCipher()
        storedTokens = mutableSetOf("legacy-token-abc", "${KeystoreSecretCipher.PREFIX_V1}corrupt_payload!!!")

        val store = WorkbenchAuthStore(context, cipher)
        assertTrue(store.isValidToken("legacy-token-abc"))
        assertEquals(1, store.authorizedTokens.value.size)

        // Auto-migration rewrites storage with encrypted ciphertext and drops corrupt entry
        assertEquals(1, storedTokens.size)
        assertTrue(storedTokens.first().startsWith(KeystoreSecretCipher.PREFIX_V1))
        assertFalse(storedTokens.first().contains("legacy-token-abc"))
    }

    @Test
    fun `backup and data extraction rules explicitly isolate sensitive stores`() {
        val dataExtractionFile = resolveXml("app/src/main/res/xml/data_extraction_rules.xml")
        val backupRulesFile = resolveXml("app/src/main/res/xml/backup_rules.xml")

        val extractionXml = dataExtractionFile.readText(Charsets.UTF_8)
        val backupXml = backupRulesFile.readText(Charsets.UTF_8)

        assertFalse("data_extraction_rules.xml must not contain TODO", extractionXml.contains("TODO"))
        assertTrue(extractionXml.contains("<cloud-backup>"))
        assertTrue(extractionXml.contains("<device-transfer>"))
        for (requiredPath in listOf("workbench_auth.xml", "path=\"kv\"", "mcp_audit.jsonl", "crash_logs")) {
            assertTrue("data_extraction_rules.xml missing $requiredPath", extractionXml.contains(requiredPath))
            assertTrue("backup_rules.xml missing $requiredPath", backupXml.contains(requiredPath))
        }
    }

    private fun resolveXml(relativePath: String): File {
        val direct = File(relativePath)
        if (direct.isFile) return direct
        val parent = File("..", relativePath)
        if (parent.isFile) return parent
        return File(relativePath.removePrefix("app/"))
    }
}
