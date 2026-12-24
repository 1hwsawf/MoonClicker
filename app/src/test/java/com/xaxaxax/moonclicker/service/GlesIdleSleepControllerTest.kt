package com.xaxaxax.moonclicker.service

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GlesIdleSleepControllerTest {

    private class FakeScheduler {
        private var currentTimeMs = 1_000L
        private val tasks = mutableListOf<ScheduledTask>()

        private data class ScheduledTask(
            val runAtMs: Long,
            val runnable: Runnable,
            var cancelled: Boolean = false,
        )

        fun now(): Long = currentTimeMs

        fun schedule(delayMs: Long, task: Runnable): () -> Unit {
            val item = ScheduledTask(currentTimeMs + delayMs, task)
            tasks += item
            return { item.cancelled = true }
        }

        fun advanceBy(ms: Long) {
            currentTimeMs += ms
            val ready = tasks.filter { !it.cancelled && it.runAtMs <= currentTimeMs }.sortedBy { it.runAtMs }
            ready.forEach {
                if (!it.cancelled) {
                    it.cancelled = true
                    it.runnable.run()
                }
            }
            tasks.removeAll { it.cancelled }
        }
    }

    @Test
    fun entersSleepAfterIdleGraceAndWakesSynchronouslyOnConsumerAttach() {
        val scheduler = FakeScheduler()
        val events = mutableListOf<String>()
        val controller = GlesIdleSleepController(
            idleGraceMs = 3_000L,
            nowMs = scheduler::now,
            scheduleDelayed = scheduler::schedule,
            onEnterIdleSleep = { events += "sleep:$it" },
            onEnterAfkLowPower = { events += "afk:$it" },
            onWakeFromIdle = { events += "wake:$it" },
        )

        controller.onDisplayRegistered(10)
        assertEquals(GlesPowerState.IDLE_PENDING, controller.stateOf(10))

        scheduler.advanceBy(2_999L)
        assertEquals(GlesPowerState.IDLE_PENDING, controller.stateOf(10))
        assertTrue(events.isEmpty())

        scheduler.advanceBy(1L)
        assertEquals(GlesPowerState.SLEEPING, controller.stateOf(10))
        assertTrue(controller.isSleeping(10))
        assertEquals(listOf("sleep:10"), events)

        scheduler.advanceBy(5_000L)
        controller.onConsumerAttached(10, handle = 1)
        assertEquals(GlesPowerState.ACTIVE, controller.stateOf(10))
        assertFalse(controller.isSleeping(10))
        assertEquals(listOf("sleep:10", "wake:10"), events)

        val metrics = controller.metricsOf(10)!!
        assertEquals(1, metrics.activeConsumers)
        assertEquals(1L, metrics.sleepEntries)
        assertEquals(1L, metrics.wakeups)
        assertEquals(5_000L, metrics.totalSleepDurationMs)
    }

    @Test
    fun briefReconnectWithinGracePeriodDoesNotThrashIntoSleep() {
        val scheduler = FakeScheduler()
        val events = mutableListOf<String>()
        val controller = GlesIdleSleepController(
            idleGraceMs = 3_000L,
            nowMs = scheduler::now,
            scheduleDelayed = scheduler::schedule,
            onEnterIdleSleep = { events += "sleep:$it" },
            onWakeFromIdle = { events += "wake:$it" },
        )

        controller.onDisplayRegistered(20)
        controller.onConsumerAttached(20, handle = 1)
        controller.onConsumerAttached(20, handle = 2)
        assertEquals(2, controller.activeConsumerCount(20))

        controller.onConsumerDetached(20, handle = 1)
        assertEquals(GlesPowerState.ACTIVE, controller.stateOf(20))

        controller.onConsumerDetached(20, handle = 2)
        // 重复 detach 幂等
        controller.onConsumerDetached(20, handle = 2)
        assertEquals(GlesPowerState.IDLE_PENDING, controller.stateOf(20))

        scheduler.advanceBy(1_500L)
        controller.onConsumerAttached(20, handle = 3)
        assertEquals(GlesPowerState.ACTIVE, controller.stateOf(20))

        scheduler.advanceBy(10_000L)
        assertEquals(GlesPowerState.ACTIVE, controller.stateOf(20))
        assertTrue("宽限期内重连不应触发休眠回调", events.isEmpty())
    }

    @Test
    fun afkLowPowerIsSymmetricAndCoordinatesWithIdleSleep() {
        val scheduler = FakeScheduler()
        val events = mutableListOf<String>()
        val controller = GlesIdleSleepController(
            idleGraceMs = 2_000L,
            nowMs = scheduler::now,
            scheduleDelayed = scheduler::schedule,
            onEnterIdleSleep = { events += "sleep:$it" },
            onEnterAfkLowPower = { events += "afk:$it" },
            onWakeFromIdle = { events += "wake:$it" },
        )

        controller.onDisplayRegistered(30)
        controller.onConsumerAttached(30, handle = 1)

        assertTrue(controller.setAfkLowPower(30, true))
        assertEquals(GlesPowerState.AFK_LOW_POWER, controller.stateOf(30))
        assertEquals(listOf("afk:30"), events)

        // 消费者断开后仍可进入彻底休眠
        controller.onConsumerDetached(30, handle = 1)
        scheduler.advanceBy(2_000L)
        assertEquals(GlesPowerState.SLEEPING, controller.stateOf(30))

        // 重新接入时若仍处于 AFK 态，恢复至 AFK_LOW_POWER
        controller.onConsumerAttached(30, handle = 2)
        assertEquals(GlesPowerState.AFK_LOW_POWER, controller.stateOf(30))

        // 对称关闭 AFK，恢复至 ACTIVE
        assertTrue(controller.setAfkLowPower(30, false))
        assertEquals(GlesPowerState.ACTIVE, controller.stateOf(30))
        assertEquals(listOf("afk:30", "sleep:30", "afk:30", "wake:30"), events)
    }

    @Test
    fun unregisterCancelsPendingTimersAndCleansState() {
        val scheduler = FakeScheduler()
        val events = mutableListOf<String>()
        val controller = GlesIdleSleepController(
            idleGraceMs = 1_000L,
            nowMs = scheduler::now,
            scheduleDelayed = scheduler::schedule,
            onEnterIdleSleep = { events += "sleep:$it" },
        )

        controller.onDisplayRegistered(40)
        controller.onDisplayUnregistered(40)
        scheduler.advanceBy(5_000L)

        assertNull(controller.stateOf(40))
        assertNull(controller.metricsOf(40))
        assertTrue("注销后不得触发过期休眠回调", events.isEmpty())
    }
}
