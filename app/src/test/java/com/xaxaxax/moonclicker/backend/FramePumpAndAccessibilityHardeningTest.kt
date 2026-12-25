package com.xaxaxax.moonclicker.backend

import android.content.Context
import android.os.DeadObjectException
import android.os.IBinder
import android.view.Surface
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class FramePumpAndAccessibilityHardeningTest {

    // ── LocalDisplayFramePump 加固契约 ─────────────────────────────────

    @Test
    fun framePump_nonFiniteAndNonPositiveFpsResetToClampedDefaultInterval() {
        val pump = LocalDisplayFramePump(intervalMs = 5L) { null }
        // 过小默认间隔应被钳制到 30ms
        assertEquals(30L, pump.currentIntervalMs())

        val pump2 = LocalDisplayFramePump(intervalMs = 200L) { null }
        pump2.setTargetFps(10f)
        assertEquals(10f, pump2.currentTargetFps(), 0.001f)
        assertEquals(100L, pump2.currentIntervalMs())

        // NaN / Infinity / 0 / 负数均安全重置为默认间隔
        listOf(Float.NaN, Float.POSITIVE_INFINITY, Float.NEGATIVE_INFINITY, 0f, -5f).forEach { badFps ->
            pump2.setTargetFps(10f)
            pump2.setTargetFps(badFps)
            assertEquals(0f, pump2.currentTargetFps(), 0.001f)
            assertEquals(200L, pump2.currentIntervalMs())
        }
    }

    @Test
    fun framePump_rejectsDeadBinderWithoutLeakingSinkOrStartingWorker() {
        val captures = AtomicInteger(0)
        val pump = LocalDisplayFramePump(intervalMs = 50L) {
            captures.incrementAndGet()
            null
        }
        val surface = mockk<Surface>(relaxed = true) {
            every { isValid } returns true
        }
        val deadToken = mockk<IBinder>(relaxed = true) {
            every { linkToDeath(any(), any()) } throws DeadObjectException()
        }

        assertFalse(pump.attach(surface, deadToken))
        assertEquals(0, pump.activeSinkCount())
        assertEquals(0, captures.get())
        pump.shutdown()
    }

    @Test
    fun framePump_rejectsDuplicateTokenAndCleansUpOnShutdown() {
        val pump = LocalDisplayFramePump(intervalMs = 500L) { null }
        val surface = mockk<Surface>(relaxed = true) {
            every { isValid } returns true
        }
        val token = mockk<IBinder>(relaxed = true)

        assertTrue(pump.attach(surface, token))
        assertFalse(pump.attach(surface, token))
        assertEquals(1, pump.activeSinkCount())

        pump.shutdown()
        assertEquals(0, pump.activeSinkCount())
        verify(exactly = 1) { token.linkToDeath(any(), 0) }
        verify(exactly = 1) { token.unlinkToDeath(any(), 0) }
    }

    // ── BoundedFramePool 加固契约 ─────────────────────────────────────

    private data class VolatileFrame(
        val w: Int,
        val h: Int,
        var recycled: Boolean = false,
    ) {
        /** 模拟 Android Bitmap 外部回收后 allocationByteCount 返回 0 的行为。 */
        val currentBytes: Long get() = if (recycled) 0L else w.toLong() * h.toLong() * 4L
    }

    @Test
    fun boundedFramePool_reclaimsBudgetEvenWhenPooledItemRecycledExternally() {
        val pool = BoundedFramePool<VolatileFrame>(
            maxEntries = 2,
            maxBytes = 500L,
            byteSizeOf = { it.currentBytes },
            canReuseFor = { item, w, h -> !item.recycled && item.w == w && item.h == h },
            isReusable = { !it.recycled },
            disposeItem = { it.recycled = true },
        )

        val f1 = VolatileFrame(10, 10) // 400 bytes
        pool.release(f1)
        assertEquals(1, pool.stats().pooledCount)
        assertEquals(400L, pool.stats().pooledBytes)

        // 外部提前回收 f1 后，currentBytes 变为 0；borrow 必须按入池记录的 400B 精确扣减预算
        f1.recycled = true
        assertNull(pool.borrow(10, 10))
        assertEquals(0, pool.stats().pooledCount)
        assertEquals(0L, pool.stats().pooledBytes)

        // 预算未泄漏：新帧 400B 可正常入池复用
        val f2 = VolatileFrame(10, 10)
        pool.release(f2)
        assertEquals(1, pool.stats().pooledCount)
        assertEquals(400L, pool.stats().pooledBytes)
    }

    @Test
    fun boundedFramePool_isolatesDisposeExceptionsAndClampsNegativeLimits() {
        val disposed = mutableListOf<Int>()
        val pool = BoundedFramePool<Int>(
            maxEntries = 2,
            maxBytes = 100L,
            byteSizeOf = { 40L },
            canReuseFor = { _, _, _ -> true },
            isReusable = { true },
            disposeItem = { id ->
                disposed += id
                if (id == 1) throw IllegalStateException("dispose boom")
            },
        )
        pool.release(1)
        pool.release(2)
        pool.clear()
        assertEquals(listOf(1, 2), disposed)
        assertEquals(0, pool.stats().pooledCount)
        assertEquals(0L, pool.stats().pooledBytes)

        val clamped = BoundedFramePool<Int>(
            maxEntries = -5,
            maxBytes = -100L,
            byteSizeOf = { 10L },
            canReuseFor = { _, _, _ -> true },
            isReusable = { true },
            disposeItem = {},
        )
        clamped.release(1)
        assertEquals(0, clamped.stats().pooledCount)
    }

    // ── AccessibilityHealthMonitor 加固契约 ──────────────────────────

    @Test
    fun accessibilityMonitor_packagePrefixBoundaryDoesNotFalseMatchSimilarPackage() {
        val pkg = "com.foo"
        val cls = "com.foobar.MyService"
        // 非同包前缀不得生成错误简写 "com.foo/bar.MyService"
        assertFalse(
            AccessibilityHealthMonitor.isComponentEnabledInSettingString(
                enabledServicesSetting = "com.foo/bar.MyService",
                packageName = pkg,
                serviceClassName = cls,
            ),
        )
        assertTrue(
            AccessibilityHealthMonitor.isComponentEnabledInSettingString(
                enabledServicesSetting = "com.foo/com.foobar.MyService",
                packageName = pkg,
                serviceClassName = cls,
            ),
        )
    }

    @Test
    fun accessibilityMonitor_isolatesSettingsReadAndOpenExceptions() {
        val context = mockk<Context>(relaxed = true) {
            every { contentResolver } throws SecurityException("no settings access")
            every { startActivity(any()) } throws SecurityException("blocked")
        }
        assertFalse(AccessibilityHealthMonitor.isServiceEnabledInSettings(context))
        AccessibilityHealthMonitor.openAccessibilitySettings(context)
    }
}
