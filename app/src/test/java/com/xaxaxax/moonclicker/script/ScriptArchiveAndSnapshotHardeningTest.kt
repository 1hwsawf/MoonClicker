package com.xaxaxax.moonclicker.script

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
import java.io.IOException
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * AUD-B42 契约单测：验证 ScriptVersionSnapshotStore、FullBackupArchive、
 * ScriptArchive 与 AtomicScriptTransaction 的防符号链接越界、防 OOM 有界读取与异常隔离。
 */
class ScriptArchiveAndSnapshotHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `snapshot collectTrackedFiles and captureSnapshot block escaping symlinks`() {
        val outsideSecret = tempFolder.newFile("outside_secret.txt").apply {
            writeText("TOP_SECRET_CREDENTIAL")
        }
        val scriptDir = tempFolder.newFolder("demo_script")
        File(scriptDir, Script.MAIN_FILE).writeText("log('ok')\n")
        val linkPath = File(scriptDir, "leak.txt").toPath()
        Files.createSymbolicLink(linkPath, outsideSecret.toPath())

        val tracked = ScriptVersionSnapshotStore.collectTrackedFiles(scriptDir)
        assertEquals(listOf(Script.MAIN_FILE), tracked.map { it.first })

        val snapsRoot = tempFolder.newFolder("snaps")
        val store = ScriptVersionSnapshotStore(snapsRoot)
        val snap = store.captureSnapshot("demo_script", scriptDir)
        assertNotNull(snap)
        assertEquals(1, snap!!.fileCount)

        val zipFile = File(File(snapsRoot, "demo_script"), "${snap.snapshotId}.zip")
        val zipEntries = mutableListOf<String>()
        ZipInputStream(zipFile.inputStream()).use { zis ->
            while (true) {
                val entry = zis.nextEntry ?: break
                zipEntries.add(entry.name)
                zis.closeEntry()
            }
        }
        assertEquals(listOf(Script.MAIN_FILE), zipEntries)
    }

    @Test
    fun `filesContentEquals streams multi-chunk files accurately`() {
        val a = tempFolder.newFile("chunk_a.bin")
        val b = tempFolder.newFile("chunk_b.bin")
        val c = tempFolder.newFile("chunk_c.bin")

        val payload = ByteArray(32 * 1024) { (it % 251).toByte() }
        a.writeBytes(payload)
        b.writeBytes(payload.copyOf())
        val mutated = payload.copyOf().also { it[it.lastIndex - 3] = (it[it.lastIndex - 3].toInt() xor 0xFF).toByte() }
        c.writeBytes(mutated)

        assertTrue(ScriptVersionSnapshotStore.filesContentEquals(a, b))
        assertFalse(ScriptVersionSnapshotStore.filesContentEquals(a, c))
    }

    @Test
    fun `full backup import isolates schedule callback exceptions and keeps committed scripts`() {
        val srcScripts = tempFolder.newFolder("src_scripts")
        val demoDir = File(srcScripts, "demo").apply { mkdirs() }
        File(demoDir, Script.MAIN_FILE).writeText("local x = 1\nreturn x\n")

        val baos = ByteArrayOutputStream()
        val exportResult = FullBackupArchive.export(
            scriptsRoot = srcScripts,
            schedulesJson = """[{"scriptId":"demo","enabled":true}]""",
            output = baos,
        )
        assertTrue(exportResult.isSuccess)

        val dstScripts = tempFolder.newFolder("dst_scripts")
        val importResult = FullBackupArchive.import(
            input = ByteArrayInputStream(baos.toByteArray()),
            scriptsRoot = dstScripts,
            onImportSchedules = { _, _ -> throw IllegalStateException("scheduler unavailable") },
        )
        assertTrue(importResult is BackupImportResult.Success)
        val summary = (importResult as BackupImportResult.Success).summary
        assertEquals(listOf("demo"), summary.importedScripts)
        assertEquals(0, summary.restoredScheduleCount)
        assertTrue(summary.warnings.any { it.contains("恢复定时任务失败") })
        assertTrue(File(File(dstScripts, "demo"), Script.MAIN_FILE).isFile)
    }

    @Test
    fun `full backup rejects control chars in entry names and handles malformed subscription elements`() {
        assertFalse(FullBackupArchive.isSafeRelativeEntryName("scripts/demo/main.lua\n"))
        assertFalse(FullBackupArchive.isSafeRelativeEntryName("scripts/\u0000evil/main.lua"))
        assertTrue(FullBackupArchive.isSafeRelativeEntryName("scripts/demo/main.lua"))

        // 构造含非对象元素的订阅源备份，验证合并模式不崩溃
        val srcScripts = tempFolder.newFolder("src_sub_scripts")
        val subsSrc = tempFolder.newFile("subs_src.json").apply {
            writeText("""[{"url":"https://example.com/a.xml"}, "unexpected-string"]""")
        }
        val baos = ByteArrayOutputStream()
        assertTrue(
            FullBackupArchive.export(
                scriptsRoot = srcScripts,
                subscriptionsFile = subsSrc,
                output = baos,
            ).isSuccess,
        )

        val dstScripts = tempFolder.newFolder("dst_sub_scripts")
        val dstSubs = tempFolder.newFile("subs_dst.json").apply {
            writeText("""[{"url":"https://example.com/b.xml"}]""")
        }
        val result = FullBackupArchive.import(
            input = ByteArrayInputStream(baos.toByteArray()),
            scriptsRoot = dstScripts,
            subscriptionsFile = dstSubs,
            mode = BackupImportMode.MERGE_SKIP_EXISTING,
        )
        assertTrue(result is BackupImportResult.Success)
        assertTrue((result as BackupImportResult.Success).summary.restoredSubscriptions)
        val mergedText = dstSubs.readText()
        assertTrue(mergedText.contains("https://example.com/a.xml"))
        assertTrue(mergedText.contains("https://example.com/b.xml"))
    }

    @Test
    fun `script archive sanitizeId strips Windows and Unix paths with case-insensitive zip suffix`() {
        assertEquals("my_script", ScriptArchive.sanitizeId("""C:\Users\tester\Downloads\my_script.ZIP"""))
        assertEquals("demo-1", ScriptArchive.sanitizeId("/var/tmp/demo-1.zip"))
        assertEquals("script", ScriptArchive.sanitizeId("...zip"))
    }

    @Test
    fun `atomic script transaction rejects oversized script json and cleans oversized journal`() {
        val staging = tempFolder.newFolder("oversized_staging")
        File(staging, Script.MAIN_FILE).writeText("local a = 1\n")
        File(staging, Script.META_FILE).writeBytes(ByteArray((DownloadPayloadVerifier.MAX_META_JSON_BYTES + 16).toInt()) { ' '.code.toByte() })

        var threw = false
        try {
            DownloadPayloadVerifier.verifyStagingScriptDir(staging)
        } catch (e: IOException) {
            threw = e.message?.contains("安全上限") == true
        }
        assertTrue("Expected IOException for oversized script.json", threw)

        val root = tempFolder.newFolder("tx_root")
        val hugeJournal = File(root, "${AtomicScriptTransaction.JOURNAL_PREFIX}huge${AtomicScriptTransaction.JOURNAL_SUFFIX}")
        hugeJournal.writeBytes(ByteArray(300 * 1024) { 'x'.code.toByte() })

        val records = AtomicScriptTransaction.recoverInterruptedTransactions(root)
        assertFalse(hugeJournal.exists())
        assertTrue(records.any { it.detail.contains("清理损坏的事务日志") })
    }
}
