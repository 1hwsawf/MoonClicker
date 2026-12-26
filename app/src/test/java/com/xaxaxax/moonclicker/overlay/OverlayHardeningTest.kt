package com.xaxaxax.moonclicker.overlay

import com.xaxaxax.moonclicker.workbench.DisplayScreenshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class OverlayHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `ScreenOffAfkManager DoubleTapDetector handles monotonic window and backward clock jump`() {
        var nowNs = 10_000_000_000L
        val detector = ScreenOffAfkManager.DoubleTapDetector(
            windowMs = 450L,
            nowNs = { nowNs },
        )

        assertFalse(detector.onTap())
        // 300ms 后第二次点击应触发双击退出
        nowNs += 300_000_000L
        assertTrue(detector.onTap())
        // 触发后状态应已清空，立即再点一次不能再次触发
        nowNs += 100_000_000L
        assertFalse(detector.onTap())

        // 模拟时钟倒退（负间隔）：不得误判为双击
        nowNs -= 200_000_000L
        assertFalse(detector.onTap())

        // 超过窗口后应重置起点
        nowNs += 600_000_000L
        assertFalse(detector.onTap())
        detector.reset()
        nowNs += 100_000_000L
        assertFalse(detector.onTap())
    }

    @Test
    fun `ScreenOffAfkManager resolveRestoreBrightness clamps safely into visible range`() {
        assertEquals(128, ScreenOffAfkManager.resolveRestoreBrightness(null))
        assertEquals(1, ScreenOffAfkManager.resolveRestoreBrightness(0))
        assertEquals(1, ScreenOffAfkManager.resolveRestoreBrightness(-50))
        assertEquals(80, ScreenOffAfkManager.resolveRestoreBrightness(80))
        assertEquals(255, ScreenOffAfkManager.resolveRestoreBrightness(512))
    }

    @Test
    fun `StaticFrameDetector diffPercent stays bounded and handles empty or mismatched arrays`() {
        assertEquals(100f, StaticFrameDetector.diffPercent(intArrayOf(), intArrayOf()), 0.0001f)
        assertEquals(100f, StaticFrameDetector.diffPercent(intArrayOf(0), intArrayOf(0, 1)), 0.0001f)

        val black = IntArray(64) { 0xFF000000.toInt() }
        val white = IntArray(64) { 0xFFFFFFFF.toInt() }
        assertEquals(0f, StaticFrameDetector.diffPercent(black, black), 0.0001f)
        val fullDiff = StaticFrameDetector.diffPercent(black, white)
        assertTrue("expected near-100% diff, got $fullDiff", fullDiff in 99f..100f)
    }

    @Test
    fun `FloatingPositionStore guards NaN Infinity fractions and cleans orphan tmp on resetAll`() {
        val bounds = FloatingPositionStore.computeBounds(
            position = FloatingDockPosition(
                edge = DockEdge.RIGHT,
                yFraction = Float.NaN,
                expandedXFraction = Float.POSITIVE_INFINITY,
                expandedYFraction = Float.NEGATIVE_INFINITY,
            ),
            expanded = true,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            viewWidthPx = 120,
            viewHeightPx = 120,
            edgeMarginPx = 16,
            topInsetPx = 80,
            bottomInsetPx = 60,
        )
        assertTrue(bounds.x in 16..(1080 - 120 - 16))
        assertTrue(bounds.y in 80..(2400 - 120 - 60))

        val storageFile = File(tempFolder.root, FloatingPositionStore.FILE_NAME)
        val orphanTmp = File(tempFolder.root, "${FloatingPositionStore.FILE_NAME}.tmp")
        val store = FloatingPositionStore.forFile(storageFile)
        store.saveCollapsedPosition(
            orientation = ScreenOrientationBucket.PORTRAIT,
            xPx = 1000,
            yPx = 500,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            viewWidthPx = 120,
            viewHeightPx = 120,
            edgeMarginPx = 16,
            topInsetPx = 80,
            bottomInsetPx = 60,
        )
        orphanTmp.writeText("stale-tmp", Charsets.UTF_8)
        assertTrue(storageFile.exists())
        assertTrue(orphanTmp.exists())

        store.resetAll()
        assertFalse(storageFile.exists())
        assertFalse(orphanTmp.exists())
        assertNull(store.getPosition(ScreenOrientationBucket.PORTRAIT))
    }

    @Test
    fun `FloatingSkinStore resetToDefault removes both json and orphan tmp`() {
        val storageFile = File(tempFolder.root, FloatingSkinStore.FILE_NAME)
        val orphanTmp = File(tempFolder.root, "${FloatingSkinStore.FILE_NAME}.tmp")
        val store = FloatingSkinStore.forFile(storageFile)
        store.setTheme(FloatingThemePreset.CYBER_NEON)
        orphanTmp.writeText("stale-skin-tmp", Charsets.UTF_8)
        assertTrue(storageFile.exists())
        assertTrue(orphanTmp.exists())

        store.resetToDefault()
        assertFalse(storageFile.exists())
        assertFalse(orphanTmp.exists())
        assertEquals(FloatingThemePreset.OBSIDIAN, store.config.value.theme)
    }

    @Test
    fun `FloatingScreenshotStore allocates unique ids in same-millisecond bursts and skips oversized files on reload`() {
        val dir = tempFolder.newFolder("shots")
        val store = FloatingScreenshotStore.forDirectory(dir)
        val shot = DisplayScreenshot(
            width = 100,
            height = 200,
            imageWidth = 100,
            imageHeight = 200,
            png = byteArrayOf(1, 2, 3, 4),
        )

        val entries = (1..5).map { store.record(displayId = 0, shot = shot) }
        val uniqueIds = entries.map { it.id }.toSet()
        val uniquePaths = entries.map { it.filePath }.toSet()
        assertEquals(5, uniqueIds.size)
        assertEquals(5, uniquePaths.size)
        assertNotEquals(entries[0].id, entries[1].id)

        // 模拟一个超过单文件上限的损坏 PNG，验证 reloadFromDisk 安全跳过而非 OOM
        val validFile = File(dir, "shot_20261226_120000_001_d0.png")
        validFile.writeBytes(byteArrayOf(9, 8, 7, 6))
        val oversizedFile = File(dir, "shot_20261226_120000_002_d0.png")
        oversizedFile.writeBytes(ByteArray(2048) { 0x5A })

        val reloadedStore = FloatingScreenshotStore.forDirectory(dir)
        reloadedStore.maxSingleFileBytes = 1024L
        val loadedCount = reloadedStore.reloadFromDisk()
        assertTrue(loadedCount >= 1)
        assertNull(reloadedStore.getById("20261226_120000_002"))
        assertEquals(4, reloadedStore.getById("20261226_120000_001")?.png?.size)
    }
}
