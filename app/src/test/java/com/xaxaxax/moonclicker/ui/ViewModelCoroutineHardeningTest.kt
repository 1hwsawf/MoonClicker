package com.xaxaxax.moonclicker.ui

import com.xaxaxax.moonclicker.ui.common.copyStreamWithLimit
import com.xaxaxax.moonclicker.ui.common.resetRefreshingAfterDelay
import com.xaxaxax.moonclicker.ui.common.runCatchingNonCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException

/**
 * AUD-B46 契约单测：
 * 1. runCatchingNonCancellation 严格透传 CancellationException，同时捕获业务异常；
 * 2. resetRefreshingAfterDelay 在延迟期间被取消时仍必然复位 isRefreshing；
 * 3. copyStreamWithLimit 精确放行上限边界并阻断超限大文件暂存。
 */
class ViewModelCoroutineHardeningTest {

    @Test
    fun runCatchingNonCancellation_rethrowsCancellationAndCapturesRegularFailures() {
        val ok = runCatchingNonCancellation { 42 }
        assertEquals(42, ok.getOrThrow())

        val failed = runCatchingNonCancellation { throw IOException("disk full") }
        assertTrue(failed.isFailure)
        assertTrue(failed.exceptionOrNull() is IOException)

        var rethrown = false
        try {
            runCatchingNonCancellation { throw CancellationException("scope cancelled") }
        } catch (_: CancellationException) {
            rethrown = true
        }
        assertTrue("CancellationException must be rethrown", rethrown)
    }

    @Test
    fun resetRefreshingAfterDelay_resetsStateEvenWhenCancelledMidDelay() = runBlocking {
        var isRefreshing = true
        val job = launch {
            resetRefreshingAfterDelay(delayMs = 60_000L) {
                isRefreshing = false
            }
        }
        // 让协程挂起在 delay 上后立即取消
        kotlinx.coroutines.yield()
        job.cancel()
        job.join()
        assertFalse("isRefreshing must be reset even when cancelled during delay", isRefreshing)
    }

    @Test
    fun copyStreamWithLimit_allowsExactBoundaryAndRejectsOversizedPayload() {
        val exact = ByteArray(1024) { (it % 127).toByte() }
        val out = ByteArrayOutputStream()
        val copied = copyStreamWithLimit(ByteArrayInputStream(exact), out, maxBytes = 1024L)
        assertEquals(1024L, copied)
        assertArrayEquals(exact, out.toByteArray())

        val oversized = ByteArray(1025) { 7 }
        var rejected = false
        try {
            copyStreamWithLimit(ByteArrayInputStream(oversized), ByteArrayOutputStream(), maxBytes = 1024L)
        } catch (e: IllegalArgumentException) {
            rejected = e.message?.contains("安全上限") == true
        }
        assertTrue("Oversized stream must be rejected with clear limit message", rejected)
    }
}
