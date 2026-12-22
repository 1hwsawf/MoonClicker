package com.xaxaxax.moonclicker.script

import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScheduleConflictCoordinatorTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private class FakeExecutionPort : ScheduleExecutionPort {
        val running = linkedSetOf<String>()
        var displayHolder: Pair<Int, String>? = null
        val startedHistory = mutableListOf<String>()
        val stoppedHistory = mutableListOf<String>()

        override fun isRunning(scriptId: String): Boolean = scriptId in running

        override suspend fun start(scriptId: String): ScriptStartOutcome {
            if (scriptId in running) return ScriptStartOutcome.AlreadyRunning
            val holder = displayHolder
            if (holder != null && holder.second != scriptId) {
                return ScriptStartOutcome.DisplayBusy(holder.first, holder.second)
            }
            running += scriptId
            startedHistory += scriptId
            return ScriptStartOutcome.Started
        }

        override suspend fun stopAndAwait(scriptId: String) {
            stoppedHistory += scriptId
            running -= scriptId
            if (displayHolder?.second == scriptId) {
                displayHolder = null
            }
        }
    }

    @Test
    fun `SKIP policy skips AlreadyRunning and DisplayBusy with persisted WARN logs`() = runTest {
        val logs = PersistentLogStore.forDirectory(tmp.newFolder("logs_skip"))
        val port = FakeExecutionPort()
        val coordinator = ScheduleConflictCoordinator(port, logs)
        val now = 1_700_000_000_000L

        // 1. 脚本已在运行
        port.running += "farm"
        val r1 = coordinator.dispatchScheduledStart(
            ScriptSchedule(scriptId = "farm", conflictPolicy = ScheduleConflictPolicy.SKIP),
            nowMs = now,
        )
        assertEquals(ScheduleDispatchStatus.SKIPPED_ALREADY_RUNNING, r1.status)
        assertEquals(0L, r1.queuedAtMs)

        // 2. 显示器被其他脚本占用
        port.running.clear()
        port.displayHolder = 0 to "other_bot"
        val r2 = coordinator.dispatchScheduledStart(
            ScriptSchedule(scriptId = "farm", conflictPolicy = ScheduleConflictPolicy.SKIP),
            nowMs = now + 1000L,
        )
        assertEquals(ScheduleDispatchStatus.SKIPPED_DISPLAY_BUSY, r2.status)
        assertTrue(port.startedHistory.isEmpty())

        val persisted = logs.readLines("farm", limit = 20).joinToString("\n")
        assertTrue(persisted.contains("WARN 并发冲突(SKIP)"))
        assertTrue(persisted.contains("other_bot"))
    }

    @Test
    fun `RESTART policy stops occupying script or self and restarts with autoStopAtMs`() = runTest {
        val logs = PersistentLogStore.forDirectory(tmp.newFolder("logs_restart"))
        val port = FakeExecutionPort()
        val coordinator = ScheduleConflictCoordinator(port, logs)
        val now = 1_700_000_000_000L

        // 1. 显示器被其他脚本占用 -> 停止占用者后启动
        port.displayHolder = 0 to "blocker"
        val sched = ScriptSchedule(
            scriptId = "daily",
            conflictPolicy = ScheduleConflictPolicy.RESTART,
            maxDurationMinutes = 45,
        )
        val r1 = coordinator.dispatchScheduledStart(sched, nowMs = now)
        assertEquals(ScheduleDispatchStatus.RESTARTED, r1.status)
        assertEquals(listOf("blocker"), port.stoppedHistory)
        assertEquals(listOf("daily"), port.startedHistory)
        assertEquals(now + 45 * 60_000L, r1.autoStopAtMs)

        // 2. 自身已在运行 -> 停止自身并重启
        val r2 = coordinator.dispatchScheduledStart(sched, nowMs = now + 5_000L)
        assertEquals(ScheduleDispatchStatus.RESTARTED, r2.status)
        assertEquals(listOf("blocker", "daily"), port.stoppedHistory)
        assertEquals(listOf("daily", "daily"), port.startedHistory)

        val persisted = logs.readLines("daily", limit = 20).joinToString("\n")
        assertTrue(persisted.contains("并发冲突(RESTART)"))
    }

    @Test
    fun `QUEUE policy defers when display is busy then starts once free`() = runTest {
        val logs = PersistentLogStore.forDirectory(tmp.newFolder("logs_queue"))
        val port = FakeExecutionPort().apply {
            displayHolder = 2 to "holder"
        }
        val coordinator = ScheduleConflictCoordinator(port, logs)
        val t0 = 1_700_000_000_000L

        val base = ScriptSchedule(
            scriptId = "queued_job",
            conflictPolicy = ScheduleConflictPolicy.QUEUE,
            queueTimeoutMinutes = 15,
            maxDurationMinutes = 20,
        )

        // 1. 首次触发冲突 -> 入队
        val r1 = coordinator.dispatchScheduledStart(base, nowMs = t0)
        assertEquals(ScheduleDispatchStatus.QUEUED, r1.status)
        assertEquals(t0, r1.queuedAtMs)
        assertEquals(0L, r1.autoStopAtMs)

        // 2. 仍在占用中 -> 保持排队且不重复刷入队告警
        val queuedSchedule = base.copy(queuedAtMs = r1.queuedAtMs)
        val r2 = coordinator.processQueuedRetry(queuedSchedule, nowMs = t0 + 60_000L)
        assertEquals(ScheduleDispatchStatus.QUEUED, r2.status)
        assertEquals(t0, r2.queuedAtMs)

        // 3. 目标显示器释放 -> 排队重试成功启动并设置 autoStopAtMs
        port.displayHolder = null
        val tReady = t0 + 120_000L
        val r3 = coordinator.processQueuedRetry(queuedSchedule, nowMs = tReady)
        assertEquals(ScheduleDispatchStatus.STARTED, r3.status)
        assertEquals(0L, r3.queuedAtMs)
        assertEquals(tReady + 20 * 60_000L, r3.autoStopAtMs)

        val persisted = logs.readLines("queued_job", limit = 20).joinToString("\n")
        assertTrue(persisted.contains("并发冲突(QUEUE)"))
        assertTrue(persisted.contains("排队等待结束，已成功启动脚本"))
    }

    @Test
    fun `QUEUE policy expires after queueTimeoutMinutes and logs warning`() = runTest {
        val logs = PersistentLogStore.forDirectory(tmp.newFolder("logs_queue_timeout"))
        val port = FakeExecutionPort().apply { displayHolder = 0 to "stuck" }
        val coordinator = ScheduleConflictCoordinator(port, logs)
        val t0 = 1_700_000_000_000L

        val queued = ScriptSchedule(
            scriptId = "timeout_job",
            conflictPolicy = ScheduleConflictPolicy.QUEUE,
            queueTimeoutMinutes = 10,
            queuedAtMs = t0,
        )
        val res = coordinator.processQueuedRetry(queued, nowMs = t0 + 10 * 60_000L)
        assertEquals(ScheduleDispatchStatus.QUEUE_EXPIRED, res.status)
        assertEquals(0L, res.queuedAtMs)
        assertTrue(logs.readLines("timeout_job", limit = 10).any { it.contains("排队超时 (10 分钟)") })
    }

    @Test
    fun `normalizeSchedule clamps queueTimeoutMinutes and clears queuedAtMs when switching off QUEUE`() {
        val now = 1_700_000_000_000L
        val raw = ScriptSchedule(
            scriptId = "norm",
            enabled = true,
            conflictPolicy = ScheduleConflictPolicy.SKIP,
            queuedAtMs = now - 5_000L,
            queueTimeoutMinutes = 99999,
        )
        val normalized = ScriptScheduler.normalizeSchedule(raw, now)
        assertEquals(0L, normalized.queuedAtMs)
        assertEquals(ScriptSchedule.MAX_DURATION_LIMIT_MINUTES, normalized.queueTimeoutMinutes)
    }
}
