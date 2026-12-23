package com.xaxaxax.moonclicker.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FloatingPositionStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `portrait and landscape positions persist independently and survive reload`() {
        val file = File(tempFolder.newFolder("pos"), FloatingPositionStore.FILE_NAME)
        val store = FloatingPositionStore.forFile(file)

        // Portrait: dock on RIGHT near bottom (1080x2400)
        val portraitSaved = store.saveCollapsedPosition(
            orientation = ScreenOrientationBucket.PORTRAIT,
            xPx = 980,
            yPx = 1800,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            viewWidthPx = 120,
            viewHeightPx = 100,
            edgeMarginPx = 12,
            topInsetPx = 48,
            bottomInsetPx = 192,
        )
        assertEquals(DockEdge.RIGHT, portraitSaved.edge)
        assertTrue(portraitSaved.yFraction > 0.7f)

        // Landscape: dock on LEFT near top (2400x1080)
        val landscapeSaved = store.saveCollapsedPosition(
            orientation = ScreenOrientationBucket.LANDSCAPE,
            xPx = 30,
            yPx = 100,
            screenWidthPx = 2400,
            screenHeightPx = 1080,
            viewWidthPx = 120,
            viewHeightPx = 100,
            edgeMarginPx = 12,
            topInsetPx = 48,
            bottomInsetPx = 192,
        )
        assertEquals(DockEdge.LEFT, landscapeSaved.edge)
        assertTrue(landscapeSaved.yFraction < 0.2f)

        // Reload from disk and verify both orientations stayed independent
        val reloaded = FloatingPositionStore.forFile(file)
        val pBounds = reloaded.resolveTargetBounds(
            orientation = ScreenOrientationBucket.PORTRAIT,
            expanded = false,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            viewWidthPx = 120,
            viewHeightPx = 100,
            edgeMarginPx = 12,
            topInsetPx = 48,
            bottomInsetPx = 192,
        )
        assertEquals(DockEdge.RIGHT, pBounds.edge)
        assertEquals(1080 - 120 - 12, pBounds.x)
        assertTrue(pBounds.y in 1790..1810)

        val lBounds = reloaded.resolveTargetBounds(
            orientation = ScreenOrientationBucket.LANDSCAPE,
            expanded = false,
            screenWidthPx = 2400,
            screenHeightPx = 1080,
            viewWidthPx = 120,
            viewHeightPx = 100,
            edgeMarginPx = 12,
            topInsetPx = 48,
            bottomInsetPx = 192,
        )
        assertEquals(DockEdge.LEFT, lBounds.edge)
        assertEquals(12, lBounds.x)
        assertTrue(lBounds.y in 90..110)
    }

    @Test
    fun `first rotation to landscape inherits edge and clamps strictly inside safe area`() {
        val file = File(tempFolder.newFolder("rotate"), FloatingPositionStore.FILE_NAME)
        val store = FloatingPositionStore.forFile(file)

        // Save portrait position near bottom-right
        store.saveCollapsedPosition(
            orientation = ScreenOrientationBucket.PORTRAIT,
            xPx = 1000,
            yPx = 2300, // beyond safe maxY, should clamp to 1.0f
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            viewWidthPx = 120,
            viewHeightPx = 100,
            edgeMarginPx = 12,
            topInsetPx = 48,
            bottomInsetPx = 192,
        )

        // Rotate to landscape (2400x1080) without prior landscape save
        assertNull(store.getPosition(ScreenOrientationBucket.LANDSCAPE))
        val landscape = store.resolveTargetBounds(
            orientation = ScreenOrientationBucket.LANDSCAPE,
            expanded = false,
            screenWidthPx = 2400,
            screenHeightPx = 1080,
            viewWidthPx = 120,
            viewHeightPx = 100,
            edgeMarginPx = 12,
            topInsetPx = 48,
            bottomInsetPx = 192,
        )
        assertEquals(DockEdge.RIGHT, landscape.edge)
        assertEquals(2400 - 120 - 12, landscape.x)
        assertEquals(1080 - 100 - 192, landscape.y)
    }

    @Test
    fun `expanded position saves independently and never overflows screen edges`() {
        val file = File(tempFolder.newFolder("expanded"), FloatingPositionStore.FILE_NAME)
        val store = FloatingPositionStore.forFile(file)

        store.saveCollapsedPosition(
            orientation = ScreenOrientationBucket.PORTRAIT,
            xPx = 1000,
            yPx = 500,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            viewWidthPx = 120,
            viewHeightPx = 100,
            edgeMarginPx = 12,
            topInsetPx = 48,
            bottomInsetPx = 192,
        )

        // Before saving expanded position, expanding docks cleanly inside right edge (no overflow)
        val autoExpanded = store.resolveTargetBounds(
            orientation = ScreenOrientationBucket.PORTRAIT,
            expanded = true,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            viewWidthPx = 700,
            viewHeightPx = 600,
            edgeMarginPx = 16,
            topInsetPx = 48,
            bottomInsetPx = 192,
        )
        assertEquals(1080 - 700 - 16, autoExpanded.x)

        // Save custom expanded position near center-left
        store.saveExpandedPosition(
            orientation = ScreenOrientationBucket.PORTRAIT,
            xPx = 120,
            yPx = 700,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            viewWidthPx = 700,
            viewHeightPx = 600,
            edgeMarginPx = 16,
            topInsetPx = 48,
            bottomInsetPx = 192,
        )
        val restoredExpanded = store.resolveTargetBounds(
            orientation = ScreenOrientationBucket.PORTRAIT,
            expanded = true,
            screenWidthPx = 1080,
            screenHeightPx = 2400,
            viewWidthPx = 700,
            viewHeightPx = 600,
            edgeMarginPx = 16,
            topInsetPx = 48,
            bottomInsetPx = 192,
        )
        assertTrue(restoredExpanded.x in 115..125)
        assertTrue(restoredExpanded.y in 695..705)
        // Collapsed dock edge remains untouched on RIGHT
        assertEquals(DockEdge.RIGHT, store.getPosition(ScreenOrientationBucket.PORTRAIT)?.edge)
    }

    @Test
    fun `resetAll clears persisted file and corrupt json recovers cleanly`() {
        val file = File(tempFolder.newFolder("reset"), FloatingPositionStore.FILE_NAME)
        file.writeText("{corrupt json!!!", Charsets.UTF_8)

        val store = FloatingPositionStore.forFile(file)
        assertNull(store.getPosition(ScreenOrientationBucket.PORTRAIT))

        store.saveCollapsedPosition(
            orientation = ScreenOrientationBucket.LANDSCAPE,
            xPx = 2200,
            yPx = 400,
            screenWidthPx = 2400,
            screenHeightPx = 1080,
            viewWidthPx = 120,
            viewHeightPx = 100,
            edgeMarginPx = 12,
            topInsetPx = 48,
            bottomInsetPx = 192,
        )
        assertTrue(file.isFile)
        assertEquals(DockEdge.RIGHT, store.getPosition(ScreenOrientationBucket.LANDSCAPE)?.edge)

        store.resetAll()
        assertFalse(file.exists())
        assertNull(store.getPosition(ScreenOrientationBucket.LANDSCAPE))
        assertEquals(ScreenOrientationBucket.LANDSCAPE, FloatingPositionStore.orientationFor(2400, 1080))
        assertEquals(ScreenOrientationBucket.PORTRAIT, FloatingPositionStore.orientationFor(1080, 2400))
    }
}
