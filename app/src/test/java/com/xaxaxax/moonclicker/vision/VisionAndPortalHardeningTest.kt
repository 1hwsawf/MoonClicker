package com.xaxaxax.moonclicker.vision

import com.sun.net.httpserver.HttpServer
import com.xaxaxax.moonclicker.backend.AdaptiveFrameRateController
import com.xaxaxax.moonclicker.backend.FrameRateMode
import com.xaxaxax.moonclicker.ocr.OcrPreset
import com.xaxaxax.moonclicker.portal.PortalRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.nio.ByteBuffer

/**
 * AUD-B69 端到端契约单测：
 * 验证 SingleFrameBuffer/SingleFrameCache、OcrImagePreprocessor、PortalRepository 与 AdaptiveFrameRateController
 * 的溢出防护、负 ROI 裁剪、原子下载防覆盖损坏、有界错误流与日志清洗边界。
 */
class VisionAndPortalHardeningTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun singleFrameBuffer_guardsOverflowNegativeRoiSignedHexAndSymmetricClear() {
        // 1. FrameBuffer.isValid 阻断 Int 溢出与超 64MB 帧
        val overflowFrame = FrameBuffer(
            width = 65536,
            height = 65536,
            stride = 65536 * 4,
            frameId = 1L,
            timestampMs = 1L,
            buffer = ByteBuffer.allocate(16),
            locked = false,
            reused = false,
        )
        assertFalse(overflowFrame.isValid)

        // 2. RgbColor.parseHex 拒绝带正负号的 6 字符串
        for (bad in listOf("+12345", "-12345", "#+12345", "0x-abcde", "ZZZZZZ")) {
            val failed = runCatching { RgbColor.parseHex(bad) }.isFailure
            assertTrue("Expected parseHex to reject $bad", failed)
        }
        assertEquals(RgbColor(0x12, 0x34, 0x56), RgbColor.parseHex("#123456"))

        // 3. 负 ROI 正确裁剪：roiX=-10, roiW=15 仅扫描 [0, 5)，绝不越界扫描到 x=10
        val w = 20
        val h = 10
        val pixels = ByteArray(w * h * 4)
        // 在 x=3, y=2 和 x=10, y=2 放置纯红像素
        fun putRed(x: Int, y: Int) {
            val off = (y * w + x) * 4
            pixels[off] = 255.toByte()
            pixels[off + 1] = 0
            pixels[off + 2] = 0
            pixels[off + 3] = 255.toByte()
        }
        putRed(3, 2)
        putRed(10, 2)

        val cache = SingleFrameCache {
            RawRgbaFrame(width = w, height = h, stride = w * 4, pixels = pixels)
        }
        cache.keepFrame(true)
        assertTrue(cache.isLocked())

        val hits = cache.findAllColors(
            target = RgbColor(255, 0, 0),
            tolerance = 0,
            roiX = -10,
            roiY = 0,
            roiW = 15,
            roiH = 10,
        )
        assertEquals(listOf(PixelPoint(3, 2)), hits)

        // 4. withActiveFrame 原子读取 + 对称 clear() 释放锁定与底层缓冲
        val seenId = cache.withActiveFrame(forceRefresh = false) { it.frameId }
        assertEquals(1L, seenId)
        cache.clear()
        assertFalse(cache.isLocked())
    }

    @Test
    fun singleFrameCache_rejectsOverflowingRawFrameWithoutCrash() {
        val cache = SingleFrameCache {
            RawRgbaFrame(
                width = 16384,
                height = 65536,
                stride = 65536,
                pixels = ByteArray(16),
            )
        }
        assertNull(cache.getActiveFrame(forceRefresh = true))
    }

    @Test
    fun ocrPreprocessor_sanitizesLogFieldsAndHandlesNonFiniteMetrics() {
        val w = 40
        val h = 16
        val cache = SingleFrameCache {
            RawRgbaFrame(width = w, height = h, stride = w * 4, pixels = ByteArray(w * h * 4))
        }
        val frame = cache.getActiveFrame(forceRefresh = true)
        assertNotNull(frame)
        val preproc = OcrImagePreprocessor.cropAndPreprocess(frame!!, 0, 0, w, h)
        assertNotNull(preproc)

        val log = OcrImagePreprocessor.formatStructuredLog(
            engine = "onnx\r\nFAKE_LINE",
            preset = OcrPreset.FAST,
            preproc = preproc!!,
            boxes = -5,
            timeMs = Double.NaN,
        )
        assertFalse("Log line must not contain newline", log.contains('\n') || log.contains('\r'))
        assertTrue(log.contains("engine=onnxFAKE_LINE"))
        assertTrue(log.contains("boxes=0"))
        assertTrue(log.contains("time=0.0ms"))
    }

    @Test
    fun portalRepository_atomicDownloadPreservesExistingFileOnErrorAndRejectsUnsafeUrls() = runBlocking {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            server.createContext("/bad-sha") { ex ->
                val payload = "tampered-payload".toByteArray()
                ex.sendResponseHeaders(200, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            server.createContext("/big-error") { ex ->
                val payload = ("E".repeat(32 * 1024)).toByteArray()
                ex.sendResponseHeaders(500, payload.size.toLong())
                ex.responseBody.use { it.write(payload) }
            }
            server.start()
            val base = "http://127.0.0.1:${server.address.port}"
            val repo = PortalRepository(baseUrlProvider = { base })

            // 1. resolveAbsoluteUrl 拦截危险协议与控制字符
            assertEquals(base, PortalRepository.resolveAbsoluteUrl(base, "javascript:alert(1)"))
            assertEquals(base, PortalRepository.resolveAbsoluteUrl(base, "file:///etc/passwd"))
            assertEquals(base, PortalRepository.resolveAbsoluteUrl(base, "/ok\r\nInjected: 1"))

            // 2. 控制字符下载链接被前置拒绝
            val target = File(tmp.root, "existing.zip").apply { writeText("ORIGINAL_GOOD_CONTENT") }
            val ctrlRes = repo.downloadVerifiedToFile("$base/bad-sha\r\nX: 1", target)
            assertTrue(ctrlRes.isFailure)
            assertEquals("ORIGINAL_GOOD_CONTENT", target.readText())

            // 3. SHA-256 校验失败不破坏既有目标文件且不残留 .tmp 文件
            val shaRes = repo.downloadVerifiedToFile(
                url = "$base/bad-sha",
                destFile = target,
                expectedSha256 = "0".repeat(64),
            )
            assertTrue(shaRes.isFailure)
            assertEquals("ORIGINAL_GOOD_CONTENT", target.readText())
            val leftovers = tmp.root.listFiles().orEmpty().filter { it.name.endsWith(".tmp") }
            assertTrue("Expected no leftover .tmp files, got $leftovers", leftovers.isEmpty())

            // 4. HTTP 500 大错误体有界读取不崩溃且不破坏既有目标文件
            val errRes = repo.downloadVerifiedToFile("$base/big-error", target)
            assertTrue(errRes.isFailure)
            assertEquals("ORIGINAL_GOOD_CONTENT", target.readText())
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun adaptiveFrameRateController_handlesLongStaticStreaksWithoutRegression() {
        val controller = AdaptiveFrameRateController(
            baseIntervalMs = 80L,
            idleIntervalMs = 300L,
            deepIdleIntervalMs = 600L,
            staticFramesBeforeIdle = 2,
            staticFramesBeforeDeepIdle = 4,
        )
        assertEquals(80L, controller.onFrameFingerprint(42L))
        assertEquals(80L, controller.onFrameFingerprint(42L))
        assertEquals(300L, controller.onFrameFingerprint(42L))
        assertEquals(300L, controller.onFrameFingerprint(42L))
        assertEquals(600L, controller.onFrameFingerprint(42L))
        assertEquals(FrameRateMode.DEEP_IDLE, controller.currentMode())

        // 画面突变瞬间恢复高频
        assertEquals(80L, controller.onFrameFingerprint(99L))
        assertEquals(FrameRateMode.ACTIVE, controller.currentMode())
    }
}
