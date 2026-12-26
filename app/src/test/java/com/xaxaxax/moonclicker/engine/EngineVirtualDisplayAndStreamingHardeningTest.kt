package com.xaxaxax.moonclicker.engine

import com.xaxaxax.moonclicker.engine.streaming.H264EncoderConfig
import com.xaxaxax.moonclicker.service.DisplayGroupWakeLockRegistry
import com.xaxaxax.moonclicker.service.VirtualDevicePayloadBuilder
import com.xaxaxax.moonclicker.service.VirtualDisplayPolicy
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger

class EngineVirtualDisplayAndStreamingHardeningTest {

    @Test
    fun virtualDisplayPolicy_validatesDimensionsAndNormalizesNonFiniteFps() {
        assertTrue(VirtualDisplayPolicy.isValidDimensions(1080, 2400, 420))
        assertTrue(VirtualDisplayPolicy.isValidDimensions(1, 1, 72))
        assertTrue(VirtualDisplayPolicy.isValidDimensions(8192, 8192, 1200))

        assertFalse(VirtualDisplayPolicy.isValidDimensions(0, 1080, 320))
        assertFalse(VirtualDisplayPolicy.isValidDimensions(1080, -1, 320))
        assertFalse(VirtualDisplayPolicy.isValidDimensions(8193, 1080, 320))
        assertFalse(VirtualDisplayPolicy.isValidDimensions(1080, 2400, 71))
        assertFalse(VirtualDisplayPolicy.isValidDimensions(1080, 2400, 1201))

        assertEquals(0f, VirtualDisplayPolicy.normalizeFrameRate(Float.NaN), 0f)
        assertEquals(0f, VirtualDisplayPolicy.normalizeFrameRate(Float.POSITIVE_INFINITY), 0f)
        assertEquals(0f, VirtualDisplayPolicy.normalizeFrameRate(Float.NEGATIVE_INFINITY), 0f)
        assertEquals(0f, VirtualDisplayPolicy.normalizeFrameRate(0f), 0f)
        assertEquals(0f, VirtualDisplayPolicy.normalizeFrameRate(-10f), 0f)
        assertEquals(1f, VirtualDisplayPolicy.normalizeFrameRate(0.25f), 0f)
        assertEquals(30f, VirtualDisplayPolicy.normalizeFrameRate(30f), 0f)
        assertEquals(120f, VirtualDisplayPolicy.normalizeFrameRate(240f), 0f)
    }

    @Test
    fun displayGroupWakeLockRegistry_idempotentReleaseAndIsolatedReleaseAll() {
        val idSeq = AtomicInteger(0)
        val releasedTokens = mutableListOf<String>()
        var failAcquire = false

        val registry = DisplayGroupWakeLockRegistry(
            acquireBackend = { _, _, _ ->
                if (failAcquire) throw IllegalStateException("power service unavailable")
                true
            },
            releaseBackend = { token ->
                if (token == "tok-2") throw RuntimeException("binder dead")
                releasedTokens += token
            },
            tokenFactory = { "tok-${idSeq.incrementAndGet()}" },
        )

        val t1 = registry.acquire(10)
        val t2 = registry.acquire(11)
        val t3 = registry.acquire(12)
        assertNotNull(t1)
        assertNotNull(t2)
        assertNotNull(t3)
        assertEquals(3, registry.activeCount())

        // Idempotent release: second call does not invoke backend again
        assertTrue(registry.release(t1!!))
        assertFalse(registry.release(t1))
        assertEquals(listOf("tok-1"), releasedTokens)
        assertEquals(2, registry.activeCount())

        // Pulse acquires and immediately releases without leaving active count
        assertTrue(registry.pulse(10))
        assertEquals(2, registry.activeCount())
        assertEquals(listOf("tok-1", "tok-4"), releasedTokens)

        // Acquire failure is isolated and returns null
        failAcquire = true
        assertNull(registry.acquire(13))
        assertFalse(registry.pulse(13))
        assertEquals(2, registry.activeCount())

        // releaseAll isolates failure on tok-2 and still releases tok-3
        val okReleased = registry.releaseAll()
        assertEquals(1, okReleased)
        assertEquals(0, registry.activeCount())
        assertTrue(releasedTokens.contains("tok-3"))
    }

    @Test
    fun h264EncoderConfig_normalizesBoundsAndPreservesBufferPosition() {
        assertNull(H264EncoderConfig.normalize(0, 1080, 2_000_000, 30))
        assertNull(H264EncoderConfig.normalize(1, 1080, 2_000_000, 30))
        assertNull(H264EncoderConfig.normalize(1080, -4, 2_000_000, 30))

        val cfg = H264EncoderConfig.normalize(1081, 2401, 50, 999)
        assertNotNull(cfg)
        assertEquals(1080, cfg!!.width)
        assertEquals(2400, cfg.height)
        assertEquals(H264EncoderConfig.MIN_BITRATE, cfg.bitrate)
        assertEquals(H264EncoderConfig.MAX_FRAME_RATE, cfg.frameRate)

        val huge = H264EncoderConfig.normalize(9999, 5001, 900_000_000, 0)
        assertNotNull(huge)
        assertEquals(H264EncoderConfig.MAX_DIMENSION, huge!!.width)
        assertEquals(H264EncoderConfig.MAX_DIMENSION, huge.height)
        assertEquals(H264EncoderConfig.MAX_BITRATE, huge.bitrate)
        assertEquals(H264EncoderConfig.MIN_FRAME_RATE, huge.frameRate)

        val raw = byteArrayOf(0x00, 0x00, 0x00, 0x01, 0x67, 0x42)
        val buf = ByteBuffer.wrap(raw)
        buf.position(2)
        val copied = H264EncoderConfig.copyRemainingBytes(buf)
        assertArrayEquals(byteArrayOf(0x00, 0x01, 0x67, 0x42), copied)
        assertEquals(2, buf.position())
    }

    @Test
    fun virtualDevicePayloadBuilder_escapesXmlAndBoundsSubprocess() {
        val escaped = VirtualDevicePayloadBuilder.escapeXmlAttr("pkg\"<&>'\n\r\u0000ok")
        assertEquals("pkg&quot;&lt;&amp;&gt;&apos;ok", escaped)

        val payload = VirtualDevicePayloadBuilder.buildRestorePayload(
            callerPackage = "com.example\"bad",
            mac = "02:6d:63:00:00:01",
        )
        val bb = ByteBuffer.wrap(payload)
        assertEquals(VirtualDevicePayloadBuilder.RESTORE_PAYLOAD_VERSION, bb.int)
        val assocLen = bb.int
        val assocBytes = ByteArray(assocLen)
        bb.get(assocBytes)
        val assocXml = String(assocBytes, Charsets.UTF_8)
        assertTrue(assocXml.contains("package=\"com.example&quot;bad\""))
        assertTrue(assocXml.contains("mac_address=\"02:6d:63:00:00:01\""))

        val reqLen = bb.int
        val reqBytes = ByteArray(reqLen)
        bb.get(reqBytes)
        assertEquals("<requests />", String(reqBytes, Charsets.UTF_8))

        // Bounded output truncation
        val truncRes = VirtualDevicePayloadBuilder.runBoundedCommand(
            command = listOf("sh", "-c", "head -c 2048 /dev/zero | tr '\\0' 'A'"),
            timeoutMs = 3_000L,
            maxOutputBytes = 512,
        )
        assertFalse(truncRes.timedOut)
        assertTrue(truncRes.truncated)
        assertEquals(512, truncRes.output.length)

        // Timeout forced termination
        val timeoutRes = VirtualDevicePayloadBuilder.runBoundedCommand(
            command = listOf("sh", "-c", "sleep 5"),
            timeoutMs = 200L,
            maxOutputBytes = 512,
        )
        assertTrue(timeoutRes.timedOut)
        assertEquals(-1, timeoutRes.exitCode)
    }

    @Test
    fun displayLaunchGeometry_normalizesRotation() {
        assertEquals(0, DisplayLaunchGeometry.normalizeRotation(0))
        assertEquals(1, DisplayLaunchGeometry.normalizeRotation(1))
        assertEquals(2, DisplayLaunchGeometry.normalizeRotation(2))
        assertEquals(3, DisplayLaunchGeometry.normalizeRotation(3))
        assertEquals(0, DisplayLaunchGeometry.normalizeRotation(-1))
        assertEquals(0, DisplayLaunchGeometry.normalizeRotation(4))
    }
}
