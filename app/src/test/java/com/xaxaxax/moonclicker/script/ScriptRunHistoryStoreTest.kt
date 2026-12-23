package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScriptRunHistoryStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `records lifecycle persists across reload and computes aggregate stats`() {
        val dir = temp.newFolder("history")
        val store = ScriptRunHistoryStore.forDirectory(dir)

        val r1 = store.recordStart("demo", "Demo", 0, RunTriggerSource.MANUAL, startedAtMs = 1_000L)
        store.recordFinish("demo", r1.runId, RunExitReason.NORMAL, endedAtMs = 11_000L)

        val r2 = store.recordStart("demo", "Demo", 1, RunTriggerSource.SCHEDULED, startedAtMs = 20_000L)
        store.recordFinish("demo", r2.runId, RunExitReason.TIMEOUT, endedAtMs = 50_000L)

        val r3 = store.recordStart("demo", "Demo", 0, RunTriggerSource.MCP, startedAtMs = 60_000L)
        store.recordFinish("demo", r3.runId, RunExitReason.CRASH, endedAtMs = 65_000L, errorSummary = "main.lua:12 attempt to index nil")

        // 重新构造独立实例验证跨重启落盘恢复
        val reloaded = ScriptRunHistoryStore.forDirectory(dir)
        val runs = reloaded.listRuns("demo")
        assertEquals(3, runs.size)
        // 默认倒序（最新在前）
        assertEquals(RunExitReason.CRASH, runs[0].exitReason)
        assertEquals(RunTriggerSource.MCP, runs[0].triggerSource)
        assertEquals(5_000L, runs[0].durationMs)
        assertTrue(runs[0].errorSummary!!.contains("main.lua:12"))
        assertEquals(RunExitReason.TIMEOUT, runs[1].exitReason)
        assertEquals(RunExitReason.NORMAL, runs[2].exitReason)

        val stats = reloaded.computeStats("demo")
        assertEquals(3, stats.totalRuns)
        assertEquals(3, stats.completedRuns)
        assertEquals(1, stats.successCount)
        assertEquals(1, stats.crashCount)
        assertEquals(1, stats.stoppedCount)
        assertEquals(33, stats.successRatePercent)
        assertEquals(45_000L, stats.totalDurationMs)
        assertEquals(15_000L, stats.averageDurationMs)
        assertNotNull(stats.lastRun)

        // 退出原因过滤
        val onlyCrashes = reloaded.listRuns("demo", exitReasonFilter = RunExitReason.CRASH)
        assertEquals(1, onlyCrashes.size)
        assertEquals(r3.runId, onlyCrashes.first().runId)
    }

    @Test
    fun `recoverInterruptedRuns closes orphaned RUNNING records after app crash`() {
        val dir = temp.newFolder("history_recover")
        val store = ScriptRunHistoryStore.forDirectory(dir)
        store.recordStart("farm", "Farm", 0, RunTriggerSource.SCHEDULED, startedAtMs = 10_000L)

        val fresh = ScriptRunHistoryStore.forDirectory(dir)
        val recoveredCount = fresh.recoverInterruptedRuns(nowMs = 25_000L)
        assertEquals(1, recoveredCount)

        val runs = fresh.listRuns("farm")
        assertEquals(1, runs.size)
        assertEquals(RunExitReason.APP_INTERRUPTED, runs[0].exitReason)
        assertEquals(15_000L, runs[0].durationMs)
        assertEquals(25_000L, runs[0].endedAtMs)

        // 二次调用幂等
        assertEquals(0, fresh.recoverInterruptedRuns(nowMs = 30_000L))
    }

    @Test
    fun `enforces maxRecordsPerScript cap and supports symmetric clear`() {
        val dir = temp.newFolder("history_cap")
        val store = ScriptRunHistoryStore.forDirectory(dir, maxRecordsPerScript = 3)
        repeat(5) { idx ->
            val rec = store.recordStart("loop", "Loop", 0, RunTriggerSource.MANUAL, startedAtMs = (idx + 1) * 1000L)
            store.recordFinish("loop", rec.runId, RunExitReason.NORMAL, endedAtMs = (idx + 1) * 1000L + 500L)
        }

        val runs = store.listRuns("loop")
        assertEquals(3, runs.size)
        assertEquals(5_000L, runs[0].startedAtMs)
        assertEquals(3_000L, runs[2].startedAtMs)

        assertTrue(store.clear("loop"))
        assertFalse(store.clear("loop"))
        assertTrue(store.listRuns("loop").isEmpty())
        assertEquals(0, store.computeStats("loop").totalRuns)
    }
}
