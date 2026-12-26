package com.xaxaxax.moonclicker.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VisionHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    // ── ColorSyntaxHelper 加固契约 ─────────────────────────────────────

    @Test
    fun parseHexRgb_rejectsSignedHexTokensAndClampsSnippetTolerance() {
        // 含前导 +/- 号的 6 字符字串不得被 toIntOrNull(16) 误解析为颜色
        assertNull(ColorSyntaxHelper.parseHexRgb("+12345"))
        assertNull(ColorSyntaxHelper.parseHexRgb("-12345"))
        assertNull(ColorSyntaxHelper.parseHexRgb("#-12345"))
        assertNull(ColorSyntaxHelper.parseHexRgb("0x+12345"))
        assertNull(ColorSyntaxHelper.parseColorSpec("+12345"))

        val clampedLow = ColorSyntaxHelper.formatMultiColorLuaSnippet(
            listOf(Triple(10, 20, ParsedRgb(0xFF, 0x00, 0x00))),
            tolerance = -50,
        )
        assertTrue(clampedLow.contains("tolerance = 0"))

        val clampedHigh = ColorSyntaxHelper.formatMultiColorLuaSnippet(
            listOf(Triple(10, 20, ParsedRgb(0xFF, 0x00, 0x00))),
            tolerance = 999,
        )
        assertTrue(clampedHigh.contains("tolerance = 255"))
    }

    // ── MultiScalePlanHelper 加固契约 ──────────────────────────────────

    @Test
    fun multiScalePlan_handlesNaNAndInfiniteScaleBoundsWithoutThrowing() {
        val scales = MultiScalePlanHelper.buildCandidateScales(
            MultiScalePlanHelper.PlanConfig(
                frameWidth = 1080,
                frameHeight = 1920,
                minScale = Double.NaN,
                maxScale = Double.POSITIVE_INFINITY,
                steps = 5,
            ),
        )
        assertTrue(scales.isNotEmpty())
        assertTrue(scales.all { it.isFinite() && it in MultiScalePlanHelper.MIN_VALID_SCALE..MultiScalePlanHelper.MAX_VALID_SCALE })

        // 非法模板/目标尺寸或溢出缩放返回 null
        assertNull(MultiScalePlanHelper.scaledTemplateSizeOrNull(0, 50, 1080, 1920, 1.0))
        assertNull(MultiScalePlanHelper.scaledTemplateSizeOrNull(50, 50, 0, 1920, 1.0))
        assertNull(MultiScalePlanHelper.scaledTemplateSizeOrNull(Int.MAX_VALUE, 50, 1080, 1920, 2.0))
    }

    // ── MultiColorVerifier 像素预算与尺寸安全契约 ───────────────────────

    @Test
    fun multiColorVerifier_rejectsOversizedDimensionsAndEmptyInput() {
        assertTrue(MultiColorVerifier.decodePng(ByteArray(0)).isFailure)

        var threwOversized = false
        try {
            // 5000 * 5000 = 25,000,000 > MAX_DECODED_PIXELS (16,777,216)
            MultiColorVerifier.validateDecodedDimensions(5000, 5000)
        } catch (_: IllegalArgumentException) {
            threwOversized = true
        }
        assertTrue("Pixel bomb dimensions must be rejected", threwOversized)

        var threwZero = false
        try {
            MultiColorVerifier.validateDecodedDimensions(0, 100)
        } catch (_: IllegalArgumentException) {
            threwZero = true
        }
        assertTrue(threwZero)

        // 合法 4K 画面 (3840 * 2160 = 8,294,400 <= 16,777,216) 正常通过
        MultiColorVerifier.validateDecodedDimensions(3840, 2160)
    }

    // ── DisplayCalibrationCoordinator 原子写盘与孤儿临时清理契约 ────────

    @Test
    fun calibrationCoordinator_atomicPersistLeavesNoTmpAndCleansOrphans() {
        val dir = tempFolder.newFolder("calib_atomic")
        val coord = DisplayCalibrationCoordinator.forDirectory(dir)
        val tmpFile = File(dir, "display_calibration_events.jsonl.tmp")
        tmpFile.writeText("stale orphan")

        assertEquals(1, coord.cleanupOrphanTemps())
        assertFalse(tmpFile.exists())

        coord.registerDisplay(2, DisplayGeometrySnapshot(1080, 2400, rotation = 0))
        coord.onDisplayChanged(2, DisplayGeometrySnapshot(1080, 2400, rotation = 1))

        assertFalse("Atomic persist must not leave .tmp behind", tmpFile.exists())
        assertEquals(1, coord.readHistory().size)

        // clearHistory 同步清理遗留 .tmp
        tmpFile.writeText("another orphan")
        assertTrue(coord.clearHistory())
        assertFalse(tmpFile.exists())
        assertTrue(coord.readHistory().isEmpty())
    }
}
