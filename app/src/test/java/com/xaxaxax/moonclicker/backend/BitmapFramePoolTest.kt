package com.xaxaxax.moonclicker.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class BitmapFramePoolTest {

    private data class FakeFrame(
        val w: Int,
        val h: Int,
        val mutable: Boolean = true,
        var recycled: Boolean = false,
    ) {
        val bytes: Long get() = w.toLong() * h.toLong() * 4L
    }

    private fun newPool(maxEntries: Int = 3, maxBytes: Long = 1024L) = BoundedFramePool<FakeFrame>(
        maxEntries = maxEntries,
        maxBytes = maxBytes,
        byteSizeOf = { it.bytes },
        canReuseFor = { item, w, h -> !item.recycled && item.mutable && item.w == w && item.h == h },
        isReusable = { !it.recycled && it.mutable },
        disposeItem = { it.recycled = true },
    )

    @Test
    fun borrowAndRelease_reusesExactDimensionsAndTracksStats() {
        val pool = newPool(maxEntries = 2, maxBytes = 4096L)
        assertNull(pool.borrow(10, 10))
        val f1 = FakeFrame(10, 10)
        pool.release(f1)

        val borrowed = pool.borrow(10, 10)
        assertSame(f1, borrowed)
        val stats = pool.stats()
        assertEquals(1L, stats.hits)
        assertEquals(1L, stats.misses)
        assertEquals(0, stats.pooledCount)
        assertEquals(0L, stats.pooledBytes)
    }

    @Test
    fun release_evictsOldestWhenByteBudgetOrSlotLimitExceeded() {
        val pool = newPool(maxEntries = 4, maxBytes = 900L)
        val f1 = FakeFrame(10, 10)
        val f2 = FakeFrame(10, 10)
        val f3 = FakeFrame(10, 10)
        pool.release(f1)
        pool.release(f2)
        pool.release(f3)

        assertTrue(f1.recycled)
        assertEquals(2, pool.stats().pooledCount)
        assertEquals(800L, pool.stats().pooledBytes)
        assertEquals(1L, pool.stats().evictions)

        pool.clear()
        assertTrue(f2.recycled)
        assertTrue(f3.recycled)
        assertEquals(0, pool.stats().pooledCount)
    }

    @Test
    fun release_disposesImmutableOrOversizedItemsImmediately() {
        val pool = newPool(maxEntries = 2, maxBytes = 500L)
        val immutable = FakeFrame(5, 5, mutable = false)
        val oversized = FakeFrame(20, 20, mutable = true)
        pool.release(immutable)
        pool.release(oversized)

        assertTrue(immutable.recycled)
        assertTrue(oversized.recycled)
        assertEquals(0, pool.stats().pooledCount)
        assertNotNull(pool.stats())
    }
}
