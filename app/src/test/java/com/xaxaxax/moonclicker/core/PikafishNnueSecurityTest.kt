package com.xaxaxax.moonclicker.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * AUD-B11 契约测试：覆盖 PikafishNnueManager 解压路径穿越拦截、
 * ZIP 条目/体积上限、流式复制上限与异常清理对称性。
 */
class PikafishNnueSecurityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `extractNnueFromZip extracts valid nnue entry and returns name`() {
        val payload = ByteArray(1024) { i -> (i and 0xFF).toByte() }
        val zipFile = createZip("valid.zip") { zos ->
            zos.putNextEntry(ZipEntry("README.txt"))
            zos.write("info".toByteArray())
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("weights/pikafish.nnue"))
            zos.write(payload)
            zos.closeEntry()
        }
        val outFile = File(tmp.root, "extracted.part")

        val matched = PikafishNnueManager.extractNnueFromZip(zipFile, outFile)

        assertEquals("weights/pikafish.nnue", matched)
        assertTrue(outFile.exists())
        assertArrayEquals(payload, outFile.readBytes())
    }

    @Test
    fun `extractNnueFromZip rejects path traversal nnue entry and cleans output`() {
        val zipFile = createZip("zipslip.zip") { zos ->
            zos.putNextEntry(ZipEntry("../evil.nnue"))
            zos.write("bad".toByteArray())
            zos.closeEntry()
        }
        val outFile = File(tmp.root, "extracted.part")

        assertThrows(SecurityException::class.java) {
            PikafishNnueManager.extractNnueFromZip(zipFile, outFile)
        }
        assertFalse(outFile.exists())
    }

    @Test
    fun `extractNnueFromZip enforces maxEntries limit`() {
        val zipFile = createZip("many_entries.zip") { zos ->
            for (i in 0..4) {
                zos.putNextEntry(ZipEntry("dummy_$i.txt"))
                zos.write("x".toByteArray())
                zos.closeEntry()
            }
            zos.putNextEntry(ZipEntry("pikafish.nnue"))
            zos.write("nnue".toByteArray())
            zos.closeEntry()
        }
        val outFile = File(tmp.root, "extracted.part")

        assertThrows(SecurityException::class.java) {
            PikafishNnueManager.extractNnueFromZip(zipFile, outFile, maxEntries = 3)
        }
        assertFalse(outFile.exists())
    }

    @Test
    fun `extractNnueFromZip enforces maxBytes limit and deletes partial file`() {
        val payload = ByteArray(2048) { 1 }
        val zipFile = createZip("bomb.zip") { zos ->
            zos.putNextEntry(ZipEntry("pikafish.nnue"))
            zos.write(payload)
            zos.closeEntry()
        }
        val outFile = File(tmp.root, "extracted.part")

        assertThrows(SecurityException::class.java) {
            PikafishNnueManager.extractNnueFromZip(zipFile, outFile, maxBytes = 1024L)
        }
        assertFalse(outFile.exists())
    }

    @Test
    fun `extractNnueFromZip fails cleanly when no nnue entry present`() {
        val zipFile = createZip("no_nnue.zip") { zos ->
            zos.putNextEntry(ZipEntry("notes.txt"))
            zos.write("hello".toByteArray())
            zos.closeEntry()
        }
        val outFile = File(tmp.root, "extracted.part")

        assertThrows(IllegalStateException::class.java) {
            PikafishNnueManager.extractNnueFromZip(zipFile, outFile)
        }
        assertFalse(outFile.exists())
    }

    @Test
    fun `copyWithLimit allows exact size and rejects overflow`() {
        val data = ByteArray(100) { it.toByte() }
        val okOut = ByteArrayOutputStream()
        val copied = PikafishNnueManager.copyWithLimit(ByteArrayInputStream(data), okOut, 100L)
        assertEquals(100L, copied)
        assertArrayEquals(data, okOut.toByteArray())

        val failOut = ByteArrayOutputStream()
        assertThrows(SecurityException::class.java) {
            PikafishNnueManager.copyWithLimit(ByteArrayInputStream(data), failOut, 99L)
        }
    }

    private fun createZip(name: String, block: (ZipOutputStream) -> Unit): File {
        val file = File(tmp.root, name)
        ZipOutputStream(FileOutputStream(file)).use(block)
        return file
    }
}
