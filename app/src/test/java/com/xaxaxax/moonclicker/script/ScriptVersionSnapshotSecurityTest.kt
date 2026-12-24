package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.FileOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * AUD-B13 契约测试：覆盖 ScriptVersionSnapshotStore 快照路径穿越拦截、
 * 回滚解压条目/体积上限、单条快照对称删除与孤儿临时文件/目录回收。
 */
class ScriptVersionSnapshotSecurityTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `rollbackToSnapshot rejects tampered traversal snapshotId in history`() {
        val snapRoot = tmp.newFolder("snaps_traversal")
        val scriptsRoot = tmp.newFolder("scripts_traversal")
        val scriptSnapDir = File(snapRoot, "demo").apply { mkdirs() }
        // 伪造 history.json 指向越界路径
        File(scriptSnapDir, "history.json").writeText(
            """[{"snapshotId":"../evil","scriptId":"demo","createdAtMs":1000,"contentDigest":"abc","fileCount":1}]""",
            Charsets.UTF_8,
        )
        // 在父目录放置一个恶意 zip
        ZipOutputStream(FileOutputStream(File(snapRoot, "evil.zip"))).use { zos ->
            zos.putNextEntry(ZipEntry("main.lua"))
            zos.write("print('evil')".toByteArray())
            zos.closeEntry()
        }

        val store = ScriptVersionSnapshotStore(snapRoot)
        assertTrue(store.listSnapshots("demo").isEmpty())

        val result = store.rollbackToSnapshot("demo", "../evil", scriptsRoot)
        assertTrue(result.isFailure)
        assertTrue(result.exceptionOrNull() is SecurityException)
        assertFalse(File(scriptsRoot, "demo/main.lua").exists())
    }

    @Test
    fun `rollbackToSnapshot enforces maxEntries and maxExtractBytes limits`() {
        val snapRoot = tmp.newFolder("snaps_limits")
        val scriptsRoot = tmp.newFolder("scripts_limits")
        val sourceDir = File(scriptsRoot, "demo").apply { mkdirs() }
        File(sourceDir, "main.lua").writeText("print('v1')" + "a".repeat(512))
        File(sourceDir, "helper.lua").writeText("return 1")
        File(sourceDir, "extra.txt").writeText("extra")

        val store = ScriptVersionSnapshotStore(snapRoot)
        val snap = store.captureSnapshot("demo", sourceDir, nowMs = 1_000L)
        assertNotNull(snap)

        val tooMany = store.rollbackToSnapshot(
            scriptId = "demo",
            snapshotId = snap!!.snapshotId,
            scriptsRoot = scriptsRoot,
            maxEntries = 2,
        )
        assertTrue(tooMany.isFailure)
        assertTrue(tooMany.exceptionOrNull() is SecurityException)

        val tooLarge = store.rollbackToSnapshot(
            scriptId = "demo",
            snapshotId = snap.snapshotId,
            scriptsRoot = scriptsRoot,
            maxExtractBytes = 128L,
        )
        assertTrue(tooLarge.isFailure)
        assertTrue(tooLarge.exceptionOrNull() is SecurityException)

        // 验证失败后未残留 staging 目录
        val leftoverStaging = scriptsRoot.listFiles { f -> f.name.startsWith(AtomicScriptTransaction.STAGING_PREFIX) }.orEmpty()
        assertTrue(leftoverStaging.isEmpty())
    }

    @Test
    fun `deleteSnapshot removes only target snapshot and updates history`() {
        val snapRoot = tmp.newFolder("snaps_single_delete")
        val scriptsRoot = tmp.newFolder("scripts_single_delete")
        val sourceDir = File(scriptsRoot, "demo").apply { mkdirs() }
        File(sourceDir, "main.lua").writeText("print('v1')")

        val store = ScriptVersionSnapshotStore(snapRoot)
        val s1 = store.captureSnapshot("demo", sourceDir, nowMs = 1_000L)!!
        File(sourceDir, "main.lua").writeText("print('v2')")
        val s2 = store.captureSnapshot("demo", sourceDir, nowMs = 2_000L)!!

        assertEquals(2, store.listSnapshots("demo").size)
        assertTrue(store.deleteSnapshot("demo", s1.snapshotId))
        assertFalse(store.deleteSnapshot("demo", s1.snapshotId))
        assertFalse(store.deleteSnapshot("demo", "../escape"))

        val remaining = store.listSnapshots("demo")
        assertEquals(1, remaining.size)
        assertEquals(s2.snapshotId, remaining.first().snapshotId)
        assertFalse(File(snapRoot, "demo/${s1.snapshotId}.zip").exists())
        assertTrue(File(snapRoot, "demo/${s2.snapshotId}.zip").exists())
    }

    @Test
    fun `cleanupOrphanTemps and pruneOrphans reclaim stale artifacts safely`() {
        val snapRoot = tmp.newFolder("snaps_cleanup")
        val scriptsRoot = tmp.newFolder("scripts_cleanup")
        val keepDir = File(scriptsRoot, "keep_script").apply { mkdirs() }
        File(keepDir, "main.lua").writeText("print('keep')")
        val goneDir = File(scriptsRoot, "gone_script").apply { mkdirs() }
        File(goneDir, "main.lua").writeText("print('gone')")

        val store = ScriptVersionSnapshotStore(snapRoot)
        store.captureSnapshot("keep_script", keepDir, nowMs = 1_000L)
        store.captureSnapshot("gone_script", goneDir, nowMs = 2_000L)

        val tmp1 = File(snapRoot, "keep_script/snap-1.zip.tmp").apply { writeText("partial") }
        val tmp2 = File(snapRoot, "keep_script/history.json.tmp").apply { writeText("partial") }
        assertEquals(2, store.cleanupOrphanTemps())
        assertFalse(tmp1.exists())
        assertFalse(tmp2.exists())
        assertEquals(1, store.listSnapshots("keep_script").size)

        val pruned = store.pruneOrphans(setOf("keep_script"))
        assertEquals(1, pruned)
        assertEquals(1, store.listSnapshots("keep_script").size)
        assertTrue(store.listSnapshots("gone_script").isEmpty())
        assertFalse(File(snapRoot, "gone_script").exists())
    }
}
