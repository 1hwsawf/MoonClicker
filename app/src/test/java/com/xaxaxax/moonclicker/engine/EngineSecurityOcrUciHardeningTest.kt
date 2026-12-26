package com.xaxaxax.moonclicker.engine

import com.xaxaxax.moonclicker.ocr.OcrPack
import com.xaxaxax.moonclicker.ocr.OcrPackInstaller
import com.xaxaxax.moonclicker.ocr.OcrPackState
import com.xaxaxax.moonclicker.ocr.PackDownload
import com.xaxaxax.moonclicker.security.KeystoreSecretCipher
import com.xaxaxax.moonclicker.uci.UciMultiPvSupport
import com.xaxaxax.moonclicker.uci.UciThinkBudgetInput
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.Base64
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import javax.crypto.KeyGenerator

/**
 * AUD-B50 契约单测：
 * 1. KeystoreSecretCipher 空明文 AES-256-GCM 28 字节密文无损往返、截断/篡改拒绝与明文透传；
 * 2. OcrPackInstaller 解压防 Zip 炸弹上限、声明体积前置拦截、非正数上限钳制与失败暂存目录清理；
 * 3. UciMultiPvSupport 非有限 urgencyFactor 防崩溃、info string 过滤与控制字符路径拦截。
 */
class EngineSecurityOcrUciHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `KeystoreSecretCipher encrypts and decrypts empty string cleanly`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = KeystoreSecretCipher.forSecretKey(key)

        val encryptedEmpty = cipher.encrypt("")
        assertTrue(cipher.isEncrypted(encryptedEmpty))
        assertEquals("", cipher.decrypt(encryptedEmpty))

        val encryptedNormal = cipher.encrypt("moonclicker-secret-token")
        assertEquals("moonclicker-secret-token", cipher.decrypt(encryptedNormal))

        // 非加密历史明文原样透传
        assertEquals("legacy-plain-value", cipher.decrypt("legacy-plain-value"))
    }

    @Test
    fun `KeystoreSecretCipher rejects truncated or tampered ciphertext`() {
        val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
        val cipher = KeystoreSecretCipher.forSecretKey(key)

        // 27 字节 (< 12B IV + 16B tag) 必须拒绝
        val tooShort = KeystoreSecretCipher.PREFIX_V1 + Base64.getEncoder().encodeToString(ByteArray(27))
        assertNull(cipher.decrypt(tooShort))

        // 篡改密文认证标签必须返回 null
        val valid = cipher.encrypt("hello")
        val raw = Base64.getDecoder().decode(valid.removePrefix(KeystoreSecretCipher.PREFIX_V1))
        raw[raw.lastIndex] = (raw[raw.lastIndex].toInt() xor 0xFF).toByte()
        val tampered = KeystoreSecretCipher.PREFIX_V1 + Base64.getEncoder().encodeToString(raw)
        assertNull(cipher.decrypt(tampered))
    }

    @Test
    fun `OcrPackInstaller rejects zip bomb exceeding maxDownloadBytes and cleans staging`() = runBlocking {
        val root = tempFolder.newFolder("ocr_root")
        val dlDir = tempFolder.newFolder("ocr_dl")
        // 压缩后很小，解压后 4096 字节，远超 512 字节上限
        val bombPayload = ByteArray(4096) { 'A'.code.toByte() }
        val sha = sha256Hex(bombPayload)
        val pack = OcrPack(
            version = 1,
            abi = "arm64-v8a",
            url = "https://example.invalid/ocr.zip",
            files = mapOf("dict.txt" to sha),
        )
        val zipFile = File(dlDir, "bomb.zip")
        ZipOutputStream(zipFile.outputStream()).use { zos ->
            zos.putNextEntry(ZipEntry("dict.txt"))
            zos.write(bombPayload)
            zos.closeEntry()
        }

        val installer = OcrPackInstaller(
            root = root,
            downloadDir = dlDir,
            pack = pack,
            unsupportedAbi = "arm64-v8a",
            maxDownloadBytes = 512L,
        )

        installer.installFromZip(zipFile)

        val state = installer.state.value
        assertTrue("Expected Failed state, got $state", state is OcrPackState.Failed)
        assertTrue((state as OcrPackState.Failed).reason.contains("解压体积超过安全上限"))
        assertFalse("Staging temp dir must be cleaned", File(root, "v1.tmp").exists())
    }

    @Test
    fun `OcrPackInstaller rejects upfront oversized declared length and clamps non-positive maxBytes`() = runBlocking {
        val root = tempFolder.newFolder("ocr_root_dl")
        val dlDir = tempFolder.newFolder("ocr_dl_dl")
        val pack = OcrPack(
            version = 1,
            abi = "arm64-v8a",
            url = "https://example.invalid/ocr.zip",
            files = mapOf("dict.txt" to sha256Hex("x".toByteArray())),
        )
        var bytesReadFromStream = false
        val installer = OcrPackInstaller(
            root = root,
            downloadDir = dlDir,
            pack = pack,
            unsupportedAbi = "arm64-v8a",
            open = {
                PackDownload(
                    stream = object : ByteArrayInputStream(ByteArray(16)) {
                        override fun read(b: ByteArray, off: Int, len: Int): Int {
                            bytesReadFromStream = true
                            return super.read(b, off, len)
                        }
                    },
                    length = 1024L,
                )
            },
            maxDownloadBytes = 0L, // 应被安全钳制为 1L
        )

        installer.download(listOf("https://example.invalid/ocr.zip"))

        val state = installer.state.value
        assertTrue("Expected Failed state, got $state", state is OcrPackState.Failed)
        assertTrue((state as OcrPackState.Failed).reason.contains("声明体积超过安全上限"))
        assertFalse("Should reject before reading stream", bytesReadFromStream)
    }

    @Test
    fun `UciMultiPvSupport handles non-finite urgencyFactor and ignores info string lines`() {
        val nanBudget = UciMultiPvSupport.computeDynamicMoveTimeMs(
            UciThinkBudgetInput(remainingMs = 30_000L, urgencyFactor = Double.NaN),
        )
        val infBudget = UciMultiPvSupport.computeDynamicMoveTimeMs(
            UciThinkBudgetInput(remainingMs = 30_000L, urgencyFactor = Double.POSITIVE_INFINITY),
        )
        val normalBudget = UciMultiPvSupport.computeDynamicMoveTimeMs(
            UciThinkBudgetInput(remainingMs = 30_000L, urgencyFactor = 1.0),
        )
        assertEquals(normalBudget, nanBudget)
        assertEquals(normalBudget, infBudget)

        val candidates = UciMultiPvSupport.parseCandidates(
            listOf(
                "info string debug score cp 9999 pv h2e2",
                "info depth 12 multipv 1 score cp 45 pv b0c2 h9g7",
                "info depth 12 multipv 2 score mate 3 pv h2e2 b9c7",
            ),
        )
        assertEquals(2, candidates.size)
        assertEquals("b0c2", candidates[0].move)
        assertEquals(45, candidates[0].scoreCp)
        assertEquals("h2e2", candidates[1].move)
        assertEquals(3, candidates[1].scoreMate)
    }

    @Test
    fun `UciMultiPvSupport sanitizeOptionPath rejects ASCII control chars and traversal`() {
        assertNull(UciMultiPvSupport.sanitizeOptionPath("/data/book\t.bin"))
        assertNull(UciMultiPvSupport.sanitizeOptionPath("/data/book\u001B.bin"))
        assertNull(UciMultiPvSupport.sanitizeOptionPath("/data/book\nsetoption name Threads value 1"))
        assertNull(UciMultiPvSupport.sanitizeOptionPath("/data/../secret.bin"))
        assertEquals("", UciMultiPvSupport.sanitizeOptionPath("   "))
        assertNotNull(UciMultiPvSupport.sanitizeOptionPath("/data/local/tmp/openbook.bin"))
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
