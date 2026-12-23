package com.xaxaxax.moonclicker.script

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DisplayPreflightCheckerTest {

    private class FakePreflightPort(
        private val knownDisplays: Set<Int> = setOf(0, 2),
        private val surfaceSequence: ArrayDeque<Pair<Int, Int>> = ArrayDeque(),
        var mirrorActive: Boolean = false,
        var acquireSucceeds: Boolean = true,
    ) : DisplayPreflightPort {
        var acquireCalls = 0
        var releaseCalls = 0
        var surfaceCalls = 0

        override fun isDisplayKnown(displayId: Int): Boolean = displayId in knownDisplays

        override fun getSurfaceSize(displayId: Int): Pair<Int, Int> {
            surfaceCalls++
            return when {
                surfaceSequence.size > 1 -> surfaceSequence.removeFirst()
                surfaceSequence.size == 1 -> surfaceSequence.first()
                else -> 0 to 0
            }
        }

        override fun isMirrorActive(displayId: Int): Boolean = mirrorActive

        override fun acquireMirror(displayId: Int): Boolean {
            acquireCalls++
            if (acquireSucceeds) mirrorActive = true
            return acquireSucceeds
        }

        override fun releaseMirror(displayId: Int) {
            releaseCalls++
            mirrorActive = false
        }
    }

    @Test
    fun `missing virtual display fails fast with DISPLAY_NOT_FOUND`() = runBlocking {
        val port = FakePreflightPort(knownDisplays = setOf(0))
        val checker = DisplayPreflightChecker(port, pollAttempts = 3, pollDelayMs = 0L)

        val result = checker.checkAndPrepare(displayId = 99, requireVision = true)
        assertFalse(result.ready)
        assertEquals(PreflightFailureCode.DISPLAY_NOT_FOUND, result.failureCode)
        assertEquals(0, port.acquireCalls)
        assertEquals(0, port.surfaceCalls)
    }

    @Test
    fun `physical display fails fast with MIRROR_UNAVAILABLE when vision required and mirror cannot be acquired`() =
        runBlocking {
            val port = FakePreflightPort(
                knownDisplays = setOf(0),
                mirrorActive = false,
                acquireSucceeds = false,
            )
            val checker = DisplayPreflightChecker(port, pollAttempts = 3, pollDelayMs = 0L)

            val result = checker.checkAndPrepare(displayId = 0, requireVision = true)
            assertFalse(result.ready)
            assertEquals(PreflightFailureCode.MIRROR_UNAVAILABLE, result.failureCode)
            assertEquals(1, port.acquireCalls)
            assertEquals(0, port.releaseCalls)
        }

    @Test
    fun `non-vision script on physical display succeeds even when mirror is unavailable`() = runBlocking {
        val port = FakePreflightPort(
            knownDisplays = setOf(0),
            mirrorActive = false,
            acquireSucceeds = false,
            surfaceSequence = ArrayDeque(listOf(0 to 0)),
        )
        val checker = DisplayPreflightChecker(port, pollAttempts = 3, pollDelayMs = 0L)

        val result = checker.checkAndPrepare(displayId = 0, requireVision = false)
        assertTrue(result.ready)
        assertFalse(result.hasVision)
        assertFalse(result.acquiredNewMirror)
        assertNull(result.failureCode)
    }

    @Test
    fun `polls surface until valid frame size appears and marks acquiredNewMirror`() = runBlocking {
        val port = FakePreflightPort(
            knownDisplays = setOf(0),
            mirrorActive = false,
            acquireSucceeds = true,
            surfaceSequence = ArrayDeque(listOf(0 to 0, 0 to 0, 1080 to 2400)),
        )
        val checker = DisplayPreflightChecker(port, pollAttempts = 5, pollDelayMs = 0L)

        val result = checker.checkAndPrepare(displayId = 0, requireVision = true)
        assertTrue(result.ready)
        assertTrue(result.hasVision)
        assertTrue(result.mirrorActive)
        assertTrue(result.acquiredNewMirror)
        assertEquals(1080, result.surfaceWidth)
        assertEquals(2400, result.surfaceHeight)
        assertEquals(3, port.surfaceCalls)
        assertEquals(0, port.releaseCalls)
    }

    @Test
    fun `surface stuck at 0x0 fails with SURFACE_NOT_READY and symmetrically releases newly acquired mirror`() =
        runBlocking {
            val port = FakePreflightPort(
                knownDisplays = setOf(0),
                mirrorActive = false,
                acquireSucceeds = true,
                surfaceSequence = ArrayDeque(listOf(0 to 0)),
            )
            val checker = DisplayPreflightChecker(port, pollAttempts = 3, pollDelayMs = 0L)

            val result = checker.checkAndPrepare(displayId = 0, requireVision = true)
            assertFalse(result.ready)
            assertEquals(PreflightFailureCode.SURFACE_NOT_READY, result.failureCode)
            assertFalse(result.acquiredNewMirror)
            assertEquals(1, port.acquireCalls)
            assertEquals(1, port.releaseCalls)
            assertFalse(port.mirrorActive)
        }

    @Test
    fun `read-only inspect never acquires or releases mirror`() {
        val port = FakePreflightPort(
            knownDisplays = setOf(0, 2),
            mirrorActive = false,
            surfaceSequence = ArrayDeque(listOf(1080 to 1920)),
        )
        val checker = DisplayPreflightChecker(port)

        val virtualOk = checker.inspect(displayId = 2, requireVision = true)
        assertTrue(virtualOk.ready)
        assertEquals(1080, virtualOk.surfaceWidth)
        assertEquals(1920, virtualOk.surfaceHeight)
        assertEquals(0, port.acquireCalls)
        assertEquals(0, port.releaseCalls)

        val missing = checker.inspect(displayId = 77, requireVision = true)
        assertFalse(missing.ready)
        assertEquals(PreflightFailureCode.DISPLAY_NOT_FOUND, missing.failureCode)
    }
}
