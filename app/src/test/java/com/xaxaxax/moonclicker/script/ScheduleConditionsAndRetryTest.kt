package com.xaxaxax.moonclicker.script

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScheduleConditionsAndRetryTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private data class RecordedNotification(
        val scriptId: String,
        val title: String,
        val detail: String,
        val isSuccess: Boolean,
    )

    private class FakePort(
        private val outcomes: ArrayDeque<ScriptStartOutcome>,
    ) : ScheduleExecutionPort {
        var startCalls = 0
        override fun isRunning(scriptId: String): Boolean = false
        override suspend fun start(scriptId: String): ScriptStartOutcome {
            startCalls++
            return if (outcomes.isNotEmpty()) outcomes.removeFirst() else ScriptStartOutcome.Started
        }

        override suspend fun stopAndAwait(scriptId: String) = Unit
    }

    @Test
    fun `unmet charging and wifi conditions skip dispatch, log warning, and notify when enabled`() = runBlocking {
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs_cond"))
        val port = FakePort(ArrayDeque(listOf(ScriptStartOutcome.Started)))
        val notifications = mutableListOf<RecordedNotification>()
        var env = ScheduleEnvironmentSnapshot(isCharging = false, isWifiConnected = false)

        val coordinator = ScheduleConflictCoordinator(
            port = port,
            logStore = logStore,
            environmentProvider = { env },
            resultNotifier = { id, title, detail, ok ->
                notifications += RecordedNotification(id, title, detail, ok)
            },
        )

        val schedule = ScriptSchedule(
            scriptId = "daily_task",
            enabled = true,
            requireCharging = true,
            requireWifi = true,
            notifyOnResult = true,
        )

        val skipped = coordinator.dispatchScheduledStart(schedule, nowMs = 10_000L)
        assertEquals(ScheduleDispatchStatus.SKIPPED_CONDITION_UNMET, skipped.status)
        assertEquals(0, port.startCalls)
        assertEquals(0, skipped.pendingRetryCount)
        assertEquals(0L, skipped.nextRetryAtMs)
        assertTrue(skipped.detail.contains("充电中"))
        assertTrue(skipped.detail.contains("Wi-Fi"))
        assertEquals(1, notifications.size)
        assertFalse(notifications.first().isSuccess)
        assertTrue(logStore.readLines("daily_task", 10).any { it.contains("条件约束未满足") })

        // 当充电与 Wi-Fi 均满足时正常启动并发送成功通知
        env = ScheduleEnvironmentSnapshot(isCharging = true, isWifiConnected = true)
        val started = coordinator.dispatchScheduledStart(schedule, nowMs = 20_000L)
        assertEquals(ScheduleDispatchStatus.STARTED, started.status)
        assertEquals(1, port.startCalls)
        assertEquals(2, notifications.size)
        assertTrue(notifications.last().isSuccess)
    }

    @Test
    fun `failed dispatch schedules retries up to maxRetryCount and notifies only on exhaustion`() = runBlocking {
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs_retry_exhaust"))
        val port = FakePort(
            ArrayDeque(
                listOf(
                    ScriptStartOutcome.Failed("通道未就绪 #1"),
                    ScriptStartOutcome.Failed("通道未就绪 #2"),
                    ScriptStartOutcome.Failed("通道未就绪 #3"),
                )
            )
        )
        val notifications = mutableListOf<RecordedNotification>()
        val coordinator = ScheduleConflictCoordinator(
            port = port,
            logStore = logStore,
            resultNotifier = { id, title, detail, ok ->
                notifications += RecordedNotification(id, title, detail, ok)
            },
        )

        val base = ScriptSchedule(
            scriptId = "retry_job",
            enabled = true,
            maxRetryCount = 2,
            retryDelaySeconds = 30,
            notifyOnResult = true,
        )

        // 首次触发失败 -> 安排第 1/2 次重试，不提前发失败通知
        val first = coordinator.dispatchScheduledStart(base, nowMs = 100_000L)
        assertEquals(ScheduleDispatchStatus.FAILED, first.status)
        assertEquals(1, first.pendingRetryCount)
        assertEquals(130_000L, first.nextRetryAtMs)
        assertTrue(notifications.isEmpty())

        val afterFirst = base.copy(
            pendingRetryCount = first.pendingRetryCount,
            nextRetryAtMs = first.nextRetryAtMs,
        )
        assertEquals(130_000L, afterFirst.earliestPendingAlarmMs())

        // 到点由 evaluateTick 识别出 shouldRetry=true
        val tick1 = ScriptScheduler.evaluateTick(afterFirst, nowMs = 130_000L)
        assertTrue(tick1.shouldRetry)
        assertEquals(0L, tick1.updatedSchedule.nextRetryAtMs)
        assertEquals(1, tick1.updatedSchedule.pendingRetryCount)

        // 第 1 次重试失败 -> 安排第 2/2 次重试
        val second = coordinator.processFailureRetry(tick1.updatedSchedule, nowMs = 130_000L)
        assertEquals(ScheduleDispatchStatus.FAILED, second.status)
        assertEquals(2, second.pendingRetryCount)
        assertEquals(160_000L, second.nextRetryAtMs)
        assertTrue(notifications.isEmpty())

        // 第 2 次重试仍失败 -> 重试耗尽，清空待重试并发送最终失败通知
        val tick2 = ScriptScheduler.evaluateTick(
            afterFirst.copy(pendingRetryCount = second.pendingRetryCount, nextRetryAtMs = second.nextRetryAtMs),
            nowMs = 160_000L,
        )
        assertTrue(tick2.shouldRetry)
        val third = coordinator.processFailureRetry(tick2.updatedSchedule, nowMs = 160_000L)
        assertEquals(ScheduleDispatchStatus.FAILED, third.status)
        assertEquals(0, third.pendingRetryCount)
        assertEquals(0L, third.nextRetryAtMs)
        assertEquals(1, notifications.size)
        assertFalse(notifications.single().isSuccess)
        assertTrue(notifications.single().detail.contains("2/2"))
        assertTrue(logStore.readLines("retry_job", 20).any { it.contains("ERROR") && it.contains("放弃本次触发") })
    }

    @Test
    fun `retry succeeds on second attempt, clears retry state, and notifies success`() = runBlocking {
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs_retry_ok"))
        val port = FakePort(
            ArrayDeque(
                listOf(
                    ScriptStartOutcome.Failed("临时截屏超时"),
                    ScriptStartOutcome.Started,
                )
            )
        )
        val notifications = mutableListOf<RecordedNotification>()
        val coordinator = ScheduleConflictCoordinator(
            port = port,
            logStore = logStore,
            resultNotifier = { id, title, detail, ok ->
                notifications += RecordedNotification(id, title, detail, ok)
            },
        )

        val base = ScriptSchedule(
            scriptId = "flaky_job",
            enabled = true,
            maxRetryCount = 3,
            retryDelaySeconds = 45,
            notifyOnResult = true,
        )

        val first = coordinator.dispatchScheduledStart(base, nowMs = 10_000L)
        assertEquals(1, first.pendingRetryCount)
        assertEquals(55_000L, first.nextRetryAtMs)

        val retrySchedule = base.copy(pendingRetryCount = first.pendingRetryCount, nextRetryAtMs = 0L)
        val second = coordinator.processFailureRetry(retrySchedule, nowMs = 55_000L)
        assertEquals(ScheduleDispatchStatus.STARTED, second.status)
        assertEquals(0, second.pendingRetryCount)
        assertEquals(0L, second.nextRetryAtMs)
        assertTrue(second.detail.contains("第 1 次自动重试"))
        assertEquals(1, notifications.size)
        assertTrue(notifications.single().isSuccess)
    }

    @Test
    fun `normalizeSchedule clamps retry parameters and clears pending retry when disabled`() {
        val normalized = ScriptScheduler.normalizeSchedule(
            ScriptSchedule(
                scriptId = "clamp_test",
                enabled = true,
                maxRetryCount = 99,
                retryDelaySeconds = 1,
                pendingRetryCount = 2,
                nextRetryAtMs = 500_000L,
            ),
            nowMs = 100_000L,
        )
        assertEquals(ScriptSchedule.MAX_RETRY_COUNT, normalized.maxRetryCount)
        assertEquals(ScriptSchedule.MIN_RETRY_DELAY_SECONDS, normalized.retryDelaySeconds)
        assertEquals(2, normalized.pendingRetryCount)
        assertEquals(500_000L, normalized.nextRetryAtMs)

        val disabled = ScriptScheduler.normalizeSchedule(
            normalized.copy(enabled = false),
            nowMs = 100_000L,
        )
        assertEquals(0, disabled.pendingRetryCount)
        assertEquals(0L, disabled.nextRetryAtMs)
    }
}
