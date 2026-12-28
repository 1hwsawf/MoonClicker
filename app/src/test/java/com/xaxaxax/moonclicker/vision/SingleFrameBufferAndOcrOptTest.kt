package com.xaxaxax.moonclicker.vision

import com.xaxaxax.moonclicker.ocr.OcrPreset
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SingleFrameBufferAndOcrOptTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun makeRgbaFrame(
        width: Int,
        height: Int,
        rotation: Int = 0,
        fill: (x: Int, y: Int) -> RgbColor,
    ): RawRgbaFrame {
        val stride = width * 4
        val pixels = ByteArray(height * stride)
        for (y in 0 until height) {
            for (x in 0 until width) {
                val c = fill(x, y)
                val off = y * stride + x * 4
                pixels[off] = c.r.toByte()
                pixels[off + 1] = c.g.toByte()
                pixels[off + 2] = c.b.toByte()
                pixels[off + 3] = 255.toByte()
            }
        }
        return RawRgbaFrame(width = width, height = height, stride = stride, rotation = rotation, pixels = pixels)
    }

    @Test
    fun keepFrameReusesSameFrameIdAcrossColorAndThreeOcrRois() {
        var acquireCount = 0
        val cache = SingleFrameCache {
            acquireCount++
            makeRgbaFrame(width = 200, height = 100) { x, y ->
                when {
                    x in 10 until 30 && y in 10 until 26 -> RgbColor(255, 0, 0)     // ROI 1: Red
                    x in 60 until 90 && y in 10 until 26 -> RgbColor(0, 255, 0)     // ROI 2: Green
                    x in 120 until 160 && y in 10 until 26 -> RgbColor(0, 0, 255)   // ROI 3: Blue
                    else -> RgbColor(20, 20, 20)
                }
            }
        }

        // 1. screen.keep_frame(true): 强制抓取 1 帧并锁定
        val kept = cache.keepFrame(true)
        assertNotNull(kept)
        assertEquals(1, acquireCount)
        assertTrue(cache.isLocked())
        val lockedFrameId = kept!!.frameId

        // 2. 找色与取色直接复用同一帧，不重新抓帧
        assertEquals(RgbColor(255, 0, 0), cache.getColor(15, 15))
        val greenHit = cache.findColor(RgbColor(0, 255, 0), tolerance = 2)
        assertEquals(PixelPoint(60, 10), greenHit)
        assertEquals(1, acquireCount)

        // 3. 连续 3 次不同小框 OCR 裁剪预处理，必须共享同一个 frame_id 且 reused=true，互不串行
        val f1 = cache.getActiveFrame(false)!!
        val f2 = cache.getActiveFrame(false)!!
        val f3 = cache.getActiveFrame(false)!!
        assertEquals(1, acquireCount)
        assertEquals(lockedFrameId, f1.frameId)
        assertEquals(lockedFrameId, f2.frameId)
        assertEquals(lockedFrameId, f3.frameId)
        assertTrue(f1.reused && f2.reused && f3.reused)

        val p1 = OcrImagePreprocessor.cropAndPreprocess(f1, 10, 10, 20, 16)!!
        val p2 = OcrImagePreprocessor.cropAndPreprocess(f2, 60, 10, 30, 16)!!
        val p3 = OcrImagePreprocessor.cropAndPreprocess(f3, 120, 10, 40, 16)!!

        // 验证三块裁剪图高度 < 32px 时均跳过 det 并自动 3x 放大（16 < 18 -> 3.0x）+ 8px padding
        assertTrue(p1.skipDet && p2.skipDet && p3.skipDet)
        assertEquals(3.0f, p1.appliedScale, 0.01f)
        assertEquals(8, p1.appliedPad)

        // 验证三块裁剪图像素彼此独立不串行（取各自中心像素）
        assertEquals(255, p1.rgbaPixels[0].toInt() and 0xFF) // Red R=255
        assertEquals(0, p1.rgbaPixels[1].toInt() and 0xFF)
        assertEquals(0, p2.rgbaPixels[0].toInt() and 0xFF)
        assertEquals(255, p2.rgbaPixels[1].toInt() and 0xFF) // Green G=255
        assertEquals(0, p3.rgbaPixels[0].toInt() and 0xFF)
        assertEquals(255, p3.rgbaPixels[2].toInt() and 0xFF) // Blue B=255

        // 验证结构化日志格式完全符合规范
        val logLine = OcrImagePreprocessor.formatStructuredLog(
            engine = "onnxruntime",
            preset = OcrPreset.FAST,
            preproc = p1,
            boxes = 1,
            timeMs = 12.4,
        )
        assertTrue(logLine.startsWith("[OCR] engine=onnxruntime preset=fast src=200x100 crop=(10,10,20x16)"))
        assertTrue(logLine.contains("frame_id=$lockedFrameId reused=true boxes=1 time=12.4ms"))

        // 4. screen.keep_frame(false): 解除锁定后恢复实时抓帧
        cache.keepFrame(false)
        assertFalse(cache.isLocked())
        val fresh = cache.getActiveFrame(false)!!
        assertEquals(2, acquireCount)
        assertEquals(lockedFrameId + 1, fresh.frameId)
        assertFalse(fresh.reused)
    }

    @Test
    fun resolutionChangeResetsLockAndCaptureForcesRefresh() {
        var step = 0
        val cache = SingleFrameCache {
            step++
            if (step <= 2) {
                makeRgbaFrame(100, 60, rotation = 0) { _, _ -> RgbColor(10, 20, 30) }
            } else {
                makeRgbaFrame(60, 100, rotation = 1) { _, _ -> RgbColor(40, 50, 60) }
            }
        }

        cache.keepFrame(true)
        assertTrue(cache.isLocked())

        val cap = cache.capture()!!
        assertEquals(100, cap.width)
        assertEquals(60, cap.height)
        assertEquals(2L, cap.frameId)

        // 强制刷新遇到旋转/分辨率变化 -> 自动重分配并重置 locked=false
        val rotated = cache.getActiveFrame(forceRefresh = true)!!
        assertEquals(60, rotated.width)
        assertEquals(100, rotated.height)
        assertFalse(cache.isLocked())
        assertFalse(rotated.locked)
        assertEquals(3L, rotated.frameId)
    }

    @Test
    fun multiLineRegionRunsDetAndRestoresAbsoluteCoordinates() {
        val cache = SingleFrameCache {
            makeRgbaFrame(300, 200) { _, _ -> RgbColor(255, 255, 255) }
        }
        val frame = cache.getActiveFrame(true)!!
        val preproc = OcrImagePreprocessor.cropAndPreprocess(
            frame = frame,
            x = 50,
            y = 40,
            w = 120,
            h = 80,
        )!!
        assertFalse(preproc.skipDet)
        assertEquals(1.0f, preproc.appliedScale, 0.01f)
        assertEquals(0, preproc.appliedPad)
        assertEquals(PixelPoint(65, 52), OcrImagePreprocessor.restoreAbsoluteBox(15, 12, preproc.cropX, preproc.cropY))
    }

    @Test
    fun colorOutlineFilterAndBinarizeIsolateTextPixels() {
        val cache = SingleFrameCache {
            makeRgbaFrame(20, 20) { x, y ->
                when {
                    x == 10 && y == 10 -> RgbColor(255, 255, 255) // 白色文字像素（周围有黑色描边）
                    x in 9..11 && y in 9..11 -> RgbColor(0, 0, 0) // 黑色描边
                    x == 2 && y == 2 -> RgbColor(255, 255, 255)   // 孤立白点（无黑色描边，应被滤除）
                    else -> RgbColor(80, 120, 60)                 // 花草背景干扰
                }
            }
        }
        val frame = cache.getActiveFrame(true)!!
        val res = OcrImagePreprocessor.cropAndPreprocess(
            frame = frame,
            x = 0,
            y = 0,
            w = 20,
            h = 20,
            opts = OcrRecognizeOptions(
                scale = 1.0f,
                colors = listOf(RgbColor.parseHex("#FFFFFF")),
                tolerance = 5,
                outlineColor = RgbColor.parseHex("#000000"),
                binarize = true,
            ),
        )!!
        // 因为 h=20 < 32 会自动加 8px padding
        val pad = res.appliedPad
        val w = res.preprocWidth
        val keptOff = ((10 + pad) * w + (10 + pad)) * 4
        val droppedOff = ((2 + pad) * w + (2 + pad)) * 4
        assertEquals(0, res.rgbaPixels[keptOff].toInt() and 0xFF)      // 保留为纯黑文字
        assertEquals(255, res.rgbaPixels[droppedOff].toInt() and 0xFF) // 孤立噪点滤除为纯白背景
    }

    @Test
    fun ocrPresetReportsExactMissingModelFilesWithoutSilentFallback() {
        val dir = tempFolder.newFolder("ocr_pack")
        File(dir, "libonnxruntime.so").writeText("ort")
        File(dir, "det.onnx").writeText("det")
        File(dir, "rec.onnx").writeText("rec_fast")
        File(dir, "dict.txt").writeText("a\nb\n")

        val fastStatus = OcrPreset.inspectAvailability(OcrPreset.FAST, dir)
        assertTrue(fastStatus.ready)
        assertTrue(fastStatus.missingFiles.isEmpty())

        val accurateStatus = OcrPreset.inspectAvailability(OcrPreset.ACCURATE, dir)
        assertFalse(accurateStatus.ready)
        assertEquals(listOf("rec_accurate.onnx"), accurateStatus.missingFiles)
        assertTrue(accurateStatus.missingSummary().contains("rec_accurate.onnx"))

        // 补齐 rec_accurate.onnx 后立即就绪
        File(dir, "rec_accurate.onnx").writeText("rec_server")
        val accurateReady = OcrPreset.inspectAvailability(OcrPreset.ACCURATE, dir)
        assertTrue(accurateReady.ready)
        assertNull(accurateReady.missingFiles.firstOrNull())
    }
}
