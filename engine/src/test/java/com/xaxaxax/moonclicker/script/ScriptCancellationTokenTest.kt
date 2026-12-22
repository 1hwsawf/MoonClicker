package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicInteger

class ScriptCancellationTokenTest {

    @Test
    fun cancel_invokesRegisteredCallbacksOnceAndIsolatesExceptions() {
        val token = ScriptCancellationToken()
        assertFalse(token.isCancelled)

        val called = AtomicInteger(0)
        token.register { throw IllegalStateException("boom") }
        token.register { called.incrementAndGet() }
        val unregistered = token.register { called.addAndGet(100) }
        unregistered.close()

        token.cancel()
        token.cancel() // 幂等验证

        assertTrue(token.isCancelled)
        assertEquals(1, called.get())
    }

    @Test
    fun registerAfterCancel_invokesCallbackImmediately() {
        val token = ScriptCancellationToken()
        token.cancel()

        val called = AtomicInteger(0)
        val handle = token.register { called.incrementAndGet() }
        handle.close()

        assertEquals(1, called.get())
    }
}
