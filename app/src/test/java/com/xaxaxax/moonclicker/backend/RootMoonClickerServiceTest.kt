package com.xaxaxax.moonclicker.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RootMoonClickerServiceTest {

    @Test
    fun `readProcessBytesWithTimeout returns stdout when process finishes in time`() {
        val proc = ProcessBuilder("sh", "-c", "printf 'hello-root'").start()
        val (finished, bytes) = RootMoonClickerService.readProcessBytesWithTimeout(proc, 2_000L)
        assertTrue(finished)
        assertEquals("hello-root", bytes.toString(Charsets.UTF_8))
    }

    @Test
    fun `readProcessBytesWithTimeout aborts hanging process instead of blocking indefinitely`() {
        val start = System.currentTimeMillis()
        val proc = ProcessBuilder("sh", "-c", "sleep 10").start()
        val (finished, bytes) = RootMoonClickerService.readProcessBytesWithTimeout(proc, 250L)
        val elapsed = System.currentTimeMillis() - start

        assertFalse(finished)
        assertTrue(bytes.isEmpty())
        assertTrue("Expected timeout within 2s, took ${elapsed}ms", elapsed < 2_000L)
        proc.waitFor(500L, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertFalse("Timed-out child process should be destroyed", proc.isAlive)
    }
}
