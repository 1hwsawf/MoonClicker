package com.xaxaxax.moonclicker.backend

import com.xaxaxax.moonclicker.script.PersistentLogStore
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RootRawScreencapDecoderTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun buildRawBytes(
        width: Int,
        height: Int,
        formatCode: Int,
        pixels: ByteArray,
        headerVersion: Int = 2,
        colorSpace: Int = 0,
    ): ByteArray {
        val headerSize = if (headerVersion == 2) 16 else 12
        val buf = ByteBuffer.allocate(headerSize + pixels.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(width)
        buf.putInt(height)
        buf.putInt(formatCode)
        if (headerVersion == 2) {
            buf.putInt(colorSpace)
        }
        buf.put(pixels)
        return buf.array()
    }

    @Test
    fun `decodes Android 8+ 16-byte RGBA_8888 raw frame with zero pixel distortion`() {
        val pixels = byteArrayOf(
            0x11, 0x22, 0x33, 0xFF.toByte(),
            0x44, 0x55, 0x66, 0x80.toByte(),
        )
        val raw = buildRawBytes(width = 2, height = 1, formatCode = 1, pixels = pixels, headerVersion = 2, colorSpace = 1)
        val frame = RootRawScreencapDecoder.decodeToRgba(raw)

        assertNotNull(frame)
        assertEquals(2, frame!!.header.width)
        assertEquals(1, frame.header.height)
        assertEquals(RawPixelFormat.RGBA_8888, frame.header.format)
        assertEquals(16, frame.header.headerSizeBytes)
        assertEquals(1, frame.header.colorSpace)

        val out = ByteArray(8)
        frame.rgbaBuffer.get(out)
        assertTrue(pixels.contentEquals(out))
    }

    @Test
    fun `decodes Android 5-7 12-byte header and normalizes RGBX_8888, BGRA_8888, and RGB_565`() {
        // 1. 12-byte RGBX_8888 -> alpha forced to 0xFF
        val rgbxRaw = buildRawBytes(
            width = 1,
            height = 1,
            formatCode = 2,
            pixels = byteArrayOf(0x10, 0x20, 0x30, 0x00),
            headerVersion = 1,
        )
        val rgbxFrame = RootRawScreencapDecoder.decodeToRgba(rgbxRaw)!!
        assertEquals(12, rgbxFrame.header.headerSizeBytes)
        val rgbxOut = ByteArray(4).also { rgbxFrame.rgbaBuffer.get(it) }
        assertTrue(byteArrayOf(0x10, 0x20, 0x30, 0xFF.toByte()).contentEquals(rgbxOut))

        // 2. BGRA_8888 -> R and B swapped
        val bgraRaw = buildRawBytes(
            width = 1,
            height = 1,
            formatCode = 5,
            pixels = byteArrayOf(0x30, 0x20, 0x10, 0xCC.toByte()),
            headerVersion = 2,
        )
        val bgraFrame = RootRawScreencapDecoder.decodeToRgba(bgraRaw)!!
        val bgraOut = ByteArray(4).also { bgraFrame.rgbaBuffer.get(it) }
        assertTrue(byteArrayOf(0x10, 0x20, 0x30, 0xCC.toByte()).contentEquals(bgraOut))

        // 3. RGB_565 pure red (0xF800) -> (255, 0, 0, 255)
        val rgb565Raw = buildRawBytes(
            width = 1,
            height = 1,
            formatCode = 4,
            pixels = byteArrayOf(0x00, 0xF8.toByte()),
            headerVersion = 2,
        )
        val rgb565Frame = RootRawScreencapDecoder.decodeToRgba(rgb565Raw)!!
        val rgb565Out = ByteArray(4).also { rgb565Frame.rgbaBuffer.get(it) }
        assertTrue(byteArrayOf(0xFF.toByte(), 0x00, 0x00, 0xFF.toByte()).contentEquals(rgb565Out))
    }

    @Test
    fun `rejects truncated, invalid dimensions, or unsupported pixel format safely`() {
        assertNull(RootRawScreencapDecoder.decodeToRgba(ByteArray(4)))
        // Truncated payload
        val truncated = buildRawBytes(2, 2, 1, ByteArray(10), headerVersion = 2)
        assertNull(RootRawScreencapDecoder.decodeToRgba(truncated))
        // Unsupported format code 99
        val badFormat = buildRawBytes(1, 1, 99, ByteArray(4), headerVersion = 2)
        assertNull(RootRawScreencapDecoder.decodeToRgba(badFormat))
        // Zero width
        val badDim = buildRawBytes(0, 1, 1, ByteArray(0), headerVersion = 2)
        assertNull(RootRawScreencapDecoder.decodeToRgba(badDim))
    }

    @Test
    fun `dual-path engine falls back to PNG, opens circuit breaker, probes recovery, and logs to PersistentLogStore`() {
        val logStore = PersistentLogStore.forDirectory(tmp.newFolder("logs"))
        var rawAvailable = true
        var rawCalls = 0
        var pngCalls = 0
        var fakeTime = 1_000L

        val engine = RootScreencapEngine<String>(
            captureRawFrame = {
                rawCalls++
                fakeTime += 35L
                if (rawAvailable) "raw-frame-$rawCalls" else null
            },
            capturePngFrame = {
                pngCalls++
                fakeTime += 280L
                "png-frame-$pngCalls"
            },
            maxConsecutiveRawFailures = 3,
            probeIntervalFrames = 2,
            clockMs = { fakeTime },
            onModeTransition = { from, to, reason ->
                logStore.append("_system_channel", "[SCREENCAP] $from -> $to: $reason")
            },
        )

        // 1. 正常走原始帧直读
        assertEquals("raw-frame-1", engine.capture())
        assertEquals(ScreencapMode.RAW, engine.stats().lastMode)
        assertEquals(35L, engine.stats().avgRawMs)

        // 2. 原始帧连续失败 3 次：每次当帧无缝降级 PNG，第 3 次触发熔断
        rawAvailable = false
        assertEquals("png-frame-1", engine.capture())
        assertEquals("png-frame-2", engine.capture())
        assertFalse(engine.stats().circuitOpen)
        assertEquals("png-frame-3", engine.capture())
        assertTrue(engine.stats().circuitOpen)
        assertEquals(4, rawCalls)

        // 3. 熔断期内（probeIntervalFrames=2）跳过原始帧直走 PNG，不浪费重试耗时
        assertEquals("png-frame-4", engine.capture())
        assertEquals("png-frame-5", engine.capture())
        assertEquals(4, rawCalls) // 熔断期内未调用 raw

        // 4. 冷却到期自动探活并恢复 RAW
        rawAvailable = true
        assertEquals("raw-frame-5", engine.capture())
        assertFalse(engine.stats().circuitOpen)
        assertEquals(ScreencapMode.RAW, engine.stats().lastMode)
        assertEquals(5, rawCalls)

        // 5. 状态切换日志已持久化落盘
        val logs = logStore.readLines("_system_channel")
        assertTrue(logs.any { it.contains("RAW -> PNG") })
        assertTrue(logs.any { it.contains("PNG -> RAW") })

        // 6. 对称 reset 清空运行态与熔断器
        engine.reset()
        assertEquals(0L, engine.stats().rawAttempts)
        assertEquals(ScreencapMode.NONE, engine.stats().lastMode)
        assertFalse(engine.stats().circuitOpen)
    }
}
