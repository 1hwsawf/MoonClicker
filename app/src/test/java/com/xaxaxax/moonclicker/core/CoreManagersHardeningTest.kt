package com.xaxaxax.moonclicker.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class CoreManagersHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `OcrManager resolveEffectiveThreads prioritizes manual and clamps into 1 to 16`() {
        assertEquals(4, OcrManager.resolveEffectiveThreads(manualThreads = 0, calibratedThreads = 0))
        assertEquals(6, OcrManager.resolveEffectiveThreads(manualThreads = 0, calibratedThreads = 6))
        assertEquals(8, OcrManager.resolveEffectiveThreads(manualThreads = 8, calibratedThreads = 2))
        assertEquals(16, OcrManager.resolveEffectiveThreads(manualThreads = 128, calibratedThreads = 4))
        assertEquals(16, OcrManager.resolveEffectiveThreads(manualThreads = -1, calibratedThreads = 64))
    }

    @Test
    fun `PikafishNnueManager readBoundedUtf8 enforces byte cap and replaceFileWithBackup preserves old file on error`() {
        val small = PikafishNnueManager.readBoundedUtf8(ByteArrayInputStream("hello".toByteArray()), 16L)
        assertEquals("hello", small)

        var threw = false
        try {
            PikafishNnueManager.readBoundedUtf8(ByteArrayInputStream(ByteArray(64) { 'a'.code.toByte() }), 32L)
        } catch (_: SecurityException) {
            threw = true
        }
        assertTrue("expected SecurityException on oversized API response", threw)

        // 正常替换：覆盖目标并清理 .bak
        val dir = tempFolder.newFolder("nnue_ok")
        val target = File(dir, "pikafish.nnue").apply { writeText("old-model") }
        val source = File(dir, "pikafish_new.part").apply { writeText("new-model") }
        PikafishNnueManager.replaceFileWithBackup(source, target)
        assertEquals("new-model", target.readText())
        assertFalse(File(dir, PikafishNnueManager.BACKUP_FILE_NAME).exists())

        // 异常替换：源文件不存在时回滚恢复旧文件
        val dirFail = tempFolder.newFolder("nnue_rollback")
        val targetFail = File(dirFail, "pikafish.nnue").apply { writeText("working-old-model") }
        val missingSource = File(dirFail, "does_not_exist.part")
        var replaceFailed = false
        try {
            PikafishNnueManager.replaceFileWithBackup(missingSource, targetFail)
        } catch (_: Throwable) {
            replaceFailed = true
        }
        assertTrue(replaceFailed)
        assertTrue(targetFail.exists())
        assertEquals("working-old-model", targetFail.readText())
    }

    @Test
    fun `CustomComponentManager skips oversized manifest and excludes tmp files from exportToZip`() = runBlocking {
        val root = tempFolder.newFolder("components")
        val manager = CustomComponentManager.forDirectory(root)

        // 构造包含超过 1MB 的 manifest.json 的 ZIP，不应 OOM 且可安全回退默认名导入
        val zipBytes = ByteArrayOutputStream().apply {
            ZipOutputStream(this).use { zos ->
                zos.putNextEntry(ZipEntry("manifest.json"))
                val bigManifest = ByteArray((CustomComponentManager.MAX_MANIFEST_BYTES + 1024L).toInt()) { ' '.code.toByte() }
                zos.write(bigManifest)
                zos.closeEntry()

                zos.putNextEntry(ZipEntry("plugin.lua"))
                zos.write("return 1".toByteArray())
                zos.closeEntry()
            }
        }.toByteArray()

        val imported = manager.importFromZip(ByteArrayInputStream(zipBytes), "demo_plugin.zip").getOrThrow()
        assertEquals("demo_plugin", imported.name)

        // 放置一个残余 .tmp 文件，验证 exportToZip 会自动过滤 .tmp
        val compDir = File(imported.dirPath)
        File(compDir, "leftover.tmp").writeText("orphan")

        val exportedOut = ByteArrayOutputStream()
        val exportedCount = manager.exportToZip(imported.id, exportedOut).getOrThrow()
        assertTrue(exportedCount >= 2)
        val entryNames = mutableListOf<String>()
        ZipInputStream(ByteArrayInputStream(exportedOut.toByteArray())).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                entryNames.add(e.name)
                zis.closeEntry()
            }
        }
        assertFalse("exportToZip should skip .tmp files", entryNames.any { it.endsWith(".tmp") })
        assertTrue(entryNames.contains("plugin.lua"))
    }

    @Test
    fun `CrashLogManager bounds readCrashLog and clamps non-positive maxFiles`() {
        val dir = tempFolder.newFolder("crashes")
        val manager = CrashLogManager(dir, maxFiles = 0)
        val first = manager.writeCrash("main", RuntimeException("boom1"), "1.1.126", 128, nowMs = 1000L)
        val second = manager.writeCrash("main", RuntimeException("boom2"), "1.1.126", 128, nowMs = 2000L)
        assertNotNull(first)
        assertNotNull(second)
        // maxFiles=0 被钳制为 1，不会抛 IllegalArgumentException 且仅保留最新 1 份
        assertEquals(1, manager.listCrashLogs().size)

        val hugeFile = File(dir, "crash_huge.log")
        hugeFile.writeText("A".repeat(2048), Charsets.UTF_8)
        val truncated = manager.readCrashLog("crash_huge.log", maxBytes = 128)
        assertNotNull(truncated)
        assertTrue(truncated!!.startsWith("A".repeat(128)))
        assertTrue(truncated.contains("[truncated after 128 bytes]"))
    }
}
