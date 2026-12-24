package com.xaxaxax.moonclicker.security

import com.xaxaxax.moonclicker.script.ScriptKvStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import javax.crypto.KeyGenerator

class KeystoreSecretCipherTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun newTestCipher(): SecretCipher {
        val kg = KeyGenerator.getInstance("AES")
        kg.init(256)
        return KeystoreSecretCipher.forSecretKey(kg.generateKey())
    }

    @Test
    fun `aes gcm encrypt and decrypt roundtrip with randomized iv and tamper rejection`() {
        val cipher = newTestCipher()
        val secret = "sk-live-super-secret-token-12345"

        val enc1 = cipher.encrypt(secret)
        val enc2 = cipher.encrypt(secret)

        assertTrue(cipher.isEncrypted(enc1))
        assertTrue(enc1.startsWith(KeystoreSecretCipher.PREFIX_V1))
        assertNotEquals(enc1, enc2) // randomized IV
        assertFalse(enc1.contains(secret))

        assertEquals(secret, cipher.decrypt(enc1))
        assertEquals(secret, cipher.decrypt(enc2))

        // Legacy plaintext passthrough
        assertEquals("legacy-plain-token", cipher.decrypt("legacy-plain-token"))

        // Tampered ciphertext returns null safely
        val tampered = enc1.dropLast(4) + "AAAA"
        assertNull(cipher.decrypt(tampered))
    }

    @Test
    fun `sensitive key detector matches credential keys and ignores normal keys`() {
        assertTrue(SensitiveKeyDetector.isSensitiveKey("api_token"))
        assertTrue(SensitiveKeyDetector.isSensitiveKey("userPassword"))
        assertTrue(SensitiveKeyDetector.isSensitiveKey("session_cookie"))
        assertTrue(SensitiveKeyDetector.isSensitiveKey("secret:my_key"))
        assertTrue(SensitiveKeyDetector.isSensitiveKey("webhookUrl"))

        assertFalse(SensitiveKeyDetector.isSensitiveKey("counter"))
        assertFalse(SensitiveKeyDetector.isSensitiveKey("last_run_at"))
        assertFalse(SensitiveKeyDetector.isSensitiveKey("theme_name"))
    }

    @Test
    fun `script kv store encrypts sensitive keys on disk while keeping lua api transparent`() {
        val cipher = newTestCipher()
        val scriptDir = tempFolder.newFolder("demo_script")
        val store = ScriptKvStore(scriptDir = scriptDir, globalBaseDir = null, secretCipher = cipher)

        store.setRaw(null, "api_token", "\"sk-99887766\"")
        store.setRaw(null, "counter", "42")

        // Verify disk content hides plaintext secret while keeping non-sensitive key readable
        val kvFile = File(scriptDir, ".moonclicker_kv.json")
        assertTrue(kvFile.isFile)
        val diskText = kvFile.readText(Charsets.UTF_8)
        assertFalse("Plaintext secret must not appear on disk", diskText.contains("sk-99887766"))
        assertTrue("Encrypted prefix must appear on disk", diskText.contains(KeystoreSecretCipher.PREFIX_V1))
        assertTrue("Non-sensitive key should remain readable", diskText.contains("\"counter\":42"))

        // Reload in a fresh ScriptKvStore instance with the same key
        val reloaded = ScriptKvStore(scriptDir = scriptDir, globalBaseDir = null, secretCipher = cipher)
        assertEquals("\"sk-99887766\"", reloaded.getRaw(null, "api_token"))
        assertEquals("42", reloaded.getRaw(null, "counter"))

        val all = reloaded.allRaw(null)
        assertEquals("\"sk-99887766\"", all["api_token"])
        assertEquals("42", all["counter"])
    }
}
