package com.xaxaxax.moonclicker.service

import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.view.MotionEvent
import com.xaxaxax.moonclicker.engine.streaming.ParameterSetPrepender
import java.io.FileDescriptor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class EngineServiceHardeningTest {

    // ─── TouchPointers ───

    private data class RecordedTouch(
        val displayId: Int,
        val action: Int,
        val coords: List<Pair<Float, Float>>,
    )

    @Test
    fun touchPointers_ignoresOddTrailingCoordAndLandsOnExactEndpoint() {
        val scope = TestScope()
        val events = mutableListOf<RecordedTouch>()
        val touch = TouchPointers(
            scope = scope,
            uptimeMillis = { scope.testScheduler.currentTime },
            send = { action, _, displayId, pointers ->
                events += RecordedTouch(displayId, action, pointers.map { it.x to it.y })
            },
        )

        // 奇数长度 [10, 20, 999] -> 只应识别一对坐标 (10, 20)，不得把 20 当 X、999 当 Y
        touch.swipe(pointerId = 1, displayId = 1, points = intArrayOf(10, 20, 999), duration = 0, keep = false)
        scope.advanceUntilIdle()
        val moveEvent = events.first { it.action == MotionEvent.ACTION_MOVE }
        assertEquals(listOf(10f to 20f), moveEvent.coords)
        assertEquals(0, touch.activePointerCount(1))

        // 零距离多段路径插值仍应精确落点于终点
        events.clear()
        touch.swipe(pointerId = 2, displayId = 1, points = intArrayOf(50, 60, 50, 60), duration = 80, keep = false)
        scope.advanceUntilIdle()
        val lastMove = events.last { it.action == MotionEvent.ACTION_MOVE }
        assertEquals(listOf(50f to 60f), lastMove.coords)
        assertEquals(0, touch.activePointerCount(1))
    }

    @Test
    fun touchPointers_rollsBackOnDownErrorAndStillCleansUpOnUpError() {
        val scope = TestScope()
        var failDown = true
        var failUp = false
        val actions = mutableListOf<Int>()
        val touch = TouchPointers(
            scope = scope,
            uptimeMillis = { scope.testScheduler.currentTime },
            send = { action, _, _, _ ->
                actions += action
                if (failDown && action == MotionEvent.ACTION_DOWN) {
                    throw IllegalStateException("inject down failed")
                }
                if (failUp && action == MotionEvent.ACTION_UP) {
                    throw IllegalStateException("inject up failed")
                }
            },
        )

        // DOWN 失败必须回滚，不能残留幽灵指针
        touch.swipe(pointerId = 1, displayId = 7, points = intArrayOf(10, 10), duration = 0, keep = false)
        scope.advanceUntilIdle()
        assertEquals(0, touch.activePointerCount(7))

        // UP 失败仍必须移除指针，避免永久占满物理槽位
        failDown = false
        failUp = true
        touch.swipe(pointerId = 1, displayId = 7, points = intArrayOf(10, 10), duration = 0, keep = false)
        scope.advanceUntilIdle()
        assertEquals(0, touch.activePointerCount(7))
        assertTrue(actions.contains(MotionEvent.ACTION_UP))
    }

    @Test
    fun touchPointers_cancelDisplayAndCancelAllEmitCancelAndFreePointers() {
        val scope = TestScope()
        val events = mutableListOf<RecordedTouch>()
        val touch = TouchPointers(
            scope = scope,
            uptimeMillis = { scope.testScheduler.currentTime },
            send = { action, _, displayId, pointers ->
                events += RecordedTouch(displayId, action, pointers.map { it.x to it.y })
            },
        )

        touch.swipe(pointerId = 1, displayId = 1, points = intArrayOf(0, 0, 100, 100), duration = 500, keep = true)
        touch.swipe(pointerId = 2, displayId = 2, points = intArrayOf(20, 20), duration = 0, keep = true)
        scope.runCurrent()
        scope.advanceTimeBy(32)
        assertEquals(1, touch.activePointerCount(1))
        assertEquals(1, touch.activePointerCount(2))

        // 仅取消 display 1，不影响 display 2
        val cancelled1 = touch.cancelDisplay(1)
        assertEquals(1, cancelled1)
        assertEquals(0, touch.activePointerCount(1))
        assertEquals(1, touch.activePointerCount(2))
        assertTrue(events.any { it.displayId == 1 && it.action == MotionEvent.ACTION_CANCEL })

        // cancelAll 清理剩余 display 2
        val cancelledAll = touch.cancelAll()
        assertEquals(1, cancelledAll)
        assertEquals(0, touch.activePointerCount(2))
        assertTrue(events.any { it.displayId == 2 && it.action == MotionEvent.ACTION_CANCEL })

        scope.advanceUntilIdle()
        assertEquals(0, touch.activePointerCount(1))
        assertEquals(0, touch.activePointerCount(2))
    }

    // ─── DisplaySinks ───

    private class FaultyToken(
        private val failLinkWithRuntime: Boolean = false,
        private val failUnlinkWithNoSuchElement: Boolean = false,
    ) : IBinder {
        val recipients = mutableListOf<IBinder.DeathRecipient>()

        override fun linkToDeath(recipient: IBinder.DeathRecipient, flags: Int) {
            if (failLinkWithRuntime) throw RuntimeException("binder link broken")
            recipients += recipient
        }

        override fun unlinkToDeath(recipient: IBinder.DeathRecipient, flags: Int): Boolean {
            if (failUnlinkWithNoSuchElement) throw NoSuchElementException("already unlinked")
            return recipients.remove(recipient)
        }

        override fun getInterfaceDescriptor(): String? = null
        override fun pingBinder(): Boolean = true
        override fun isBinderAlive(): Boolean = true
        override fun queryLocalInterface(descriptor: String): IInterface? = null
        override fun dump(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun dumpAsync(fd: FileDescriptor, args: Array<out String>?) = Unit
        override fun transact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = false
    }

    @Test
    fun displaySinks_rollsBackOnHoldAwakeOrLinkFailureAndIsolatesDetachErrors() {
        var nextHandle = 1
        val detachedHandles = mutableListOf<Int>()
        val releasedWakeLocks = mutableListOf<Int>()
        var failHoldAwake = true

        val sinks = DisplaySinks<String>(
            resolveDistributorId = { it },
            attachSurface = { _, _ -> nextHandle++ },
            detachSurface = { _, handle -> detachedHandles += handle },
            holdAwake = { displayId ->
                if (failHoldAwake) throw IllegalStateException("power service unavailable")
                val release: () -> Unit = { releasedWakeLocks += displayId }
                release
            },
        )

        // 1) holdAwake 抛异常 -> 必须回滚 detachSurface
        assertFalse(sinks.attach(10, "s1", FaultyToken()))
        assertEquals(listOf(1), detachedHandles)
        assertEquals(0, sinks.activeSinkCount())

        // 2) linkToDeath 抛 RuntimeException -> 必须同时回滚 detachSurface 与 releaseAwake
        failHoldAwake = false
        assertFalse(sinks.attach(10, "s2", FaultyToken(failLinkWithRuntime = true)))
        assertEquals(listOf(1, 2), detachedHandles)
        assertEquals(listOf(10), releasedWakeLocks)
        assertEquals(0, sinks.activeSinkCount())

        // 3) detach 时 unlinkToDeath 抛 NoSuchElementException -> 仍必须释放 surface 与 wakeLock
        val tokenA = FaultyToken(failUnlinkWithNoSuchElement = true)
        assertTrue(sinks.attach(11, "s3", tokenA))
        assertEquals(1, sinks.activeSinkCount())
        assertTrue(sinks.detach(tokenA))
        assertEquals(listOf(1, 2, 3), detachedHandles)
        assertEquals(listOf(10, 11), releasedWakeLocks)
        assertEquals(0, sinks.activeSinkCount())

        // 4) onDistributorUnregistered 单个 sink 清理异常不阻断同组其余 sink 释放
        val badToken = FaultyToken(failUnlinkWithNoSuchElement = true)
        val goodToken = FaultyToken()
        assertTrue(sinks.attach(20, "s4", badToken))
        assertTrue(sinks.attach(20, "s5", goodToken))
        assertEquals(2, sinks.activeSinkCount())
        sinks.onDistributorUnregistered(20)
        assertEquals(0, sinks.activeSinkCount())
        assertEquals(2, releasedWakeLocks.count { it == 20 })

        // 5) detachAll 对称释放所有活跃 sink
        assertTrue(sinks.attach(30, "s6", FaultyToken()))
        assertTrue(sinks.attach(31, "s7", FaultyToken()))
        assertEquals(2, sinks.detachAll())
        assertEquals(0, sinks.activeSinkCount())
        assertTrue(releasedWakeLocks.contains(30))
        assertTrue(releasedWakeLocks.contains(31))
    }

    // ─── GlesIdleSleepController ───

    @Test
    fun glesIdleSleepController_isolatesCallbackAndCancelFailuresAndSupportsClearAll() {
        var now = 1_000L
        var pendingTask: Runnable? = null
        var cancelInvoked = 0
        val controller = GlesIdleSleepController(
            idleGraceMs = 1_000L,
            nowMs = { now },
            scheduleDelayed = { _, task ->
                pendingTask = task
                {
                    cancelInvoked++
                    throw IllegalStateException("handler already quit")
                }
            },
            onEnterIdleSleep = { throw IllegalStateException("surface gone") },
            onEnterAfkLowPower = { throw IllegalStateException("afk callback failed") },
            onWakeFromIdle = { throw IllegalStateException("wake callback failed") },
        )

        controller.onDisplayRegistered(5)
        // 触发休眠回调抛异常不应破坏 SLEEPING 状态
        pendingTask?.run()
        assertEquals(GlesPowerState.SLEEPING, controller.stateOf(5))

        // 消费者接入唤醒（取消器与唤醒回调均抛异常）仍应正常转入 ACTIVE
        now += 2_000L
        controller.onConsumerAttached(5, handle = 1)
        assertEquals(GlesPowerState.ACTIVE, controller.stateOf(5))
        assertEquals(1L, controller.metricsOf(5)?.wakeups)

        // AFK 切换回调抛异常仍应完成状态切换
        assertTrue(controller.setAfkLowPower(5, true))
        assertEquals(GlesPowerState.AFK_LOW_POWER, controller.stateOf(5))

        // 对称 clearAll 清空所有条目并触发取消器
        controller.onDisplayRegistered(6)
        val cleared = controller.clearAll()
        assertEquals(2, cleared)
        assertEquals(emptyList<GlesPowerMetrics>(), controller.allMetrics())
        assertTrue(cancelInvoked >= 1)
    }

    // ─── ParameterSetPrepender ───

    @Test
    fun parameterSetPrepender_defensiveCopyDeduplicationBoundsAndReset() {
        val prepender = ParameterSetPrepender()
        val spsPps = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0x01)
        val idr = byteArrayOf(0, 0, 0, 1, 0x65, 0x09)

        assertFalse(prepender.hasParameterSets())
        prepender.onCodecConfig(spsPps)
        assertTrue(prepender.hasParameterSets())

        // 外部篡改原数组不影响内部防御性拷贝
        spsPps[5] = 0x7F
        val expectedConfig = byteArrayOf(0, 0, 0, 1, 0x67, 0x42, 0, 0, 0, 1, 0x68, 0x01)
        assertArrayEquals(expectedConfig + idr, prepender.frame(idr, isKeyFrame = true))

        // 空配置与超大配置 (> 64KB) 必须被忽略，不覆盖既有有效 SPS/PPS
        prepender.onCodecConfig(ByteArray(0))
        prepender.onCodecConfig(ByteArray(ParameterSetPrepender.MAX_CONFIG_BYTES + 1) { 1 })
        assertArrayEquals(expectedConfig + idr, prepender.frame(idr, isKeyFrame = true))

        // 已携带相同 SPS/PPS 前缀的关键帧不重复拼接
        val alreadyPrefixedIdr = expectedConfig + idr
        assertArrayEquals(alreadyPrefixedIdr, prepender.frame(alreadyPrefixedIdr, isKeyFrame = true))

        // 对称 reset 清空配置
        prepender.reset()
        assertFalse(prepender.hasParameterSets())
        assertArrayEquals(idr, prepender.frame(idr, isKeyFrame = true))
    }
}
