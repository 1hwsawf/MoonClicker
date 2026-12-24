package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * AUD-B12 契约测试：覆盖 ScriptRunHistoryStore 与 ScriptOrganizationStore 的
 * 遗留临时文件清理、孤儿记录对称回收及损坏 JSON 容错降级。
 */
class ScriptLifecycleCleanupTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `runHistoryStore clear removes both json and leftover tmp file`() {
        val dir = tmp.newFolder("history_clear")
        val store = ScriptRunHistoryStore.forDirectory(dir)
        val rec = store.recordStart("demo_script", "Demo", 0, RunTriggerSource.MANUAL, startedAtMs = 1_000L)
        store.recordFinish("demo_script", rec.runId, RunExitReason.NORMAL, endedAtMs = 2_000L)

        val jsonFile = File(dir, "demo_script.json")
        val tmpFile = File(dir, "demo_script.json.tmp")
        tmpFile.writeText("partial-write")
        assertTrue(jsonFile.exists())
        assertTrue(tmpFile.exists())

        assertTrue(store.clear("demo_script"))
        assertFalse(jsonFile.exists())
        assertFalse(tmpFile.exists())
        assertTrue(store.listRuns("demo_script").isEmpty())
    }

    @Test
    fun `runHistoryStore cleanupOrphanTemps and recoverInterruptedRuns reclaim tmp files`() {
        val dir = tmp.newFolder("history_tmp")
        val store = ScriptRunHistoryStore.forDirectory(dir)
        store.recordStart("active_script", "Active", 1, RunTriggerSource.SCHEDULED, startedAtMs = 5_000L)

        val orphanTmp = File(dir, "interrupted.json.tmp").apply { writeText("corrupt") }
        assertTrue(orphanTmp.exists())

        val recovered = store.recoverInterruptedRuns(nowMs = 9_000L)
        assertEquals(1, recovered)
        assertFalse(orphanTmp.exists())

        val runs = store.listRuns("active_script")
        assertEquals(1, runs.size)
        assertEquals(RunExitReason.APP_INTERRUPTED, runs.first().exitReason)
    }

    @Test
    fun `runHistoryStore pruneOrphans removes deleted scripts and keeps active ones`() {
        val dir = tmp.newFolder("history_prune")
        val store = ScriptRunHistoryStore.forDirectory(dir)
        store.recordStartFailure("keep_me", "Keep", 0, RunTriggerSource.MANUAL, "err1", nowMs = 1_000L)
        store.recordStartFailure("deleted_one", "Old1", 0, RunTriggerSource.MANUAL, "err2", nowMs = 2_000L)
        File(dir, "deleted_two.json.tmp").writeText("leftover")

        val removed = store.pruneOrphans(setOf("keep_me"))
        assertEquals(2, removed)
        assertEquals(1, store.listRuns("keep_me").size)
        assertTrue(store.listRuns("deleted_one").isEmpty())
        assertFalse(File(dir, "deleted_one.json").exists())
        assertFalse(File(dir, "deleted_two.json.tmp").exists())
    }

    @Test
    fun `runHistoryStore gracefully degrades on corrupted json`() {
        val dir = tmp.newFolder("history_corrupt")
        File(dir, "broken.json").writeText("{not-valid-json")
        val store = ScriptRunHistoryStore.forDirectory(dir)

        assertTrue(store.listRuns("broken").isEmpty())
        assertEquals(0, store.computeStats("broken").totalRuns)
    }

    @Test
    fun `organizationStore pruneOrphans removes deleted script tags and pins persistently`() {
        val file = File(tmp.root, "script_organization.json")
        val store = ScriptOrganizationStore.forFile(file)
        store.setPinned("keep_a", true, nowMs = 100L)
        store.setTags("keep_a", listOf("日常", "象棋"))
        store.setPinned("gone_b", true, nowMs = 200L)
        store.setTags("gone_b", listOf("废弃"))
        store.setTags("gone_c", listOf("旧脚本"))

        val removed = store.pruneOrphans(setOf("keep_a"))
        assertEquals(2, removed)
        assertEquals(0, store.pruneOrphans(setOf("keep_a")))

        // 验证重新从磁盘加载后持久化一致
        val reloaded = ScriptOrganizationStore.forFile(file)
        assertTrue(reloaded.getEntry("keep_a").pinned)
        assertEquals(listOf("日常", "象棋"), reloaded.getEntry("keep_a").tags)
        assertFalse(reloaded.getEntry("gone_b").pinned)
        assertTrue(reloaded.getEntry("gone_b").tags.isEmpty())
        assertEquals(listOf("日常", "象棋").sortedWith(String.CASE_INSENSITIVE_ORDER), reloaded.allTags())
    }
}
