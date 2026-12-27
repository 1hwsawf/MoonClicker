package com.xaxaxax.moonclicker.script

import com.xaxaxax.moonclicker.overlay.FloatingHudMetrics
import com.xaxaxax.moonclicker.overlay.FloatingHudSnapshot
import com.xaxaxax.moonclicker.ui.displaydetail.Viewport
import com.xaxaxax.moonclicker.ui.displaydetail.computeThumbnailTargetSize
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ScriptStorePreflightDisplayHudHardeningTest {

    @Test
    fun `SafePath resolve rejects NUL and control characters without throwing IOException`() {
        val root = Files.createTempDirectory("safepath_hardening").toFile()
        try {
            assertNull(SafePath.resolve(root, "a\u0000b.lua"))
            assertNull(SafePath.resolve(root, "a\nb.lua"))
            assertNull(SafePath.resolve(root, "a\rb.lua"))
            assertNull(SafePath.resolve(root, "../escape.lua"))
            val ok = SafePath.resolve(root, "sub/main.lua")
            assertTrue(ok != null && SafePath.isStrictlyInside(root, ok))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `ScriptStore bounds oversized files and cleans up orphan tmp files symmetrically`() {
        val root = Files.createTempDirectory("script_store_hardening").toFile()
        try {
            val scriptDir = File(root, "demo").apply { mkdirs() }
            File(scriptDir, Script.MAIN_FILE).writeText("print('ok')\n", Charsets.UTF_8)

            // Oversized script.json (> MAX_META_BYTES) is skipped gracefully during scan
            val metaFile = File(scriptDir, Script.META_FILE)
            metaFile.outputStream().use { out ->
                val chunk = ByteArray(64 * 1024) { ' '.code.toByte() }
                var remaining = ScriptStore.MAX_META_BYTES + 1024
                while (remaining > 0) {
                    val toWrite = minOf(remaining, chunk.size.toLong()).toInt()
                    out.write(chunk, 0, toWrite)
                    remaining -= toWrite
                }
            }
            val scanned = ScriptStore.scan(root)
            assertEquals(1, scanned.size)
            assertEquals("demo", scanned.first().id)

            // Bounded read rejects non-positive limits and oversized files
            assertNull(ScriptStore.readUtf8Bounded(metaFile, 0L))
            assertNull(ScriptStore.readUtf8Bounded(metaFile, ScriptStore.MAX_META_BYTES))

            // Symmetric orphan tmp cleanup
            File(scriptDir, "main.lua.tmp").writeText("leftover", Charsets.UTF_8)
            File(scriptDir, "other.tmp").writeText("leftover2", Charsets.UTF_8)
            val removed = ScriptStore.cleanupOrphanTemps(scriptDir)
            assertEquals(2, removed)
            assertEquals(0, ScriptStore.cleanupOrphanTemps(scriptDir))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `DisplayPreflightChecker isolates releaseMirror exception when surface not ready`() = runBlocking {
        var releaseCalled = false
        val port = object : DisplayPreflightPort {
            override fun isDisplayKnown(displayId: Int): Boolean = true
            override fun getSurfaceSize(displayId: Int): Pair<Int, Int> = 0 to 0
            override fun isMirrorActive(displayId: Int): Boolean = false
            override fun acquireMirror(displayId: Int): Boolean = true
            override fun releaseMirror(displayId: Int) {
                releaseCalled = true
                throw IllegalStateException("remote binder died during release")
            }
        }
        val checker = DisplayPreflightChecker(port = port, pollAttempts = 2, pollDelayMs = 0L)
        val result = checker.checkAndPrepare(displayId = 0, requireVision = true)

        assertTrue(releaseCalled)
        assertFalse(result.ready)
        assertEquals(PreflightFailureCode.SURFACE_NOT_READY, result.failureCode)
        assertFalse(result.acquiredNewMirror)
    }

    @Test
    fun `computeThumbnailTargetSize and Viewport reject invalid zero and non-finite inputs`() {
        assertEquals(0 to 0, computeThumbnailTargetSize(0, 100, 400))
        assertEquals(0 to 0, computeThumbnailTargetSize(100, -5, 400))
        assertEquals(0 to 0, computeThumbnailTargetSize(100, 100, 0))
        assertEquals(200 to 400, computeThumbnailTargetSize(1000, 2000, 400))

        val nanViewport = Viewport(
            contentLeft = 0f,
            contentTop = 0f,
            contentWidth = Float.NaN,
            contentHeight = 100f,
            scale = Float.NaN,
            d = 0,
        )
        assertTrue(nanViewport.isEmpty)
        assertEquals(0f, nanViewport.displayPerViewPixel, 1e-6f)
        assertFalse(nanViewport.isInside(10f, 10f))

        val infScaleViewport = Viewport(0f, 0f, 100f, 100f, Float.POSITIVE_INFINITY, 0)
        assertTrue(infScaleViewport.isEmpty)
        assertEquals(0f, infScaleViewport.displayPerViewPixel, 1e-6f)
    }

    @Test
    fun `FloatingHudMetrics handles wall clock rollback and huge or overflow log lines safely`() {
        val metrics = FloatingHudMetrics()
        metrics.recordFrameCapture(10L, nowMs = 10_000L)
        metrics.recordFrameCapture(10L, nowMs = 10_100L)
        // Wall clock rolls backwards by 5 seconds (NTP sync): must clear stale future timestamps instead of reporting bogus FPS
        metrics.recordFrameCapture(10L, nowMs = 5_000L)
        val snapAfterRollback = metrics.snapshot(nowMs = 5_000L)
        assertEquals(0.0, snapAfterRollback.fps, 1e-6)

        // Huge numeric token that overflows Double to Infinity must not throw in roundToLong()
        val hugeNumLine = "ocr ${"9".repeat(400)}ms"
        assertNull(FloatingHudMetrics.parseTimingFromLogLine(hugeNumLine))

        // Valid timing within first 512 chars still parses cleanly
        assertEquals("OCR" to 42L, FloatingHudMetrics.parseTimingFromLogLine("ocr 42ms"))

        // Non-finite FPS in snapshot formats safely
        val nanSnap = FloatingHudSnapshot(fps = Double.NaN)
        assertEquals("HUD", nanSnap.formatCompactCapsuleText())
        assertTrue(nanSnap.formatExpandedHudLine().startsWith("FPS --"))
    }
}
