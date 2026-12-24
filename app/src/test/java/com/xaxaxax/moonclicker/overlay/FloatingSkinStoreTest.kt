package com.xaxaxax.moonclicker.overlay

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FloatingSkinStoreTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `default config and persistence roundtrip`() {
        val file = File(tempFolder.root, FloatingSkinStore.FILE_NAME)
        val store = FloatingSkinStore.forFile(file)
        assertEquals(FloatingThemePreset.OBSIDIAN, store.config.value.theme)
        assertEquals(FloatingSkinConfig.DEFAULT_OPACITY_PERCENT, store.config.value.opacityPercent)
        assertEquals(FloatingSkinConfig.DEFAULT_IDLE_OPACITY_PERCENT, store.config.value.idleOpacityPercent)
        assertTrue(store.config.value.edgePeekEnabled)
        assertTrue(store.config.value.breathingIndicatorEnabled)
        assertFalse(store.config.value.hudEnabled)

        store.setTheme(FloatingThemePreset.CYBER_NEON)
        store.setOpacityPercent(82)
        store.setIdleOpacityPercent(40)
        store.setEdgePeekEnabled(false)
        store.setBreathingIndicatorEnabled(false)
        store.setHudEnabled(true)

        val reloaded = FloatingSkinStore.forFile(file)
        assertEquals(FloatingThemePreset.CYBER_NEON, reloaded.config.value.theme)
        assertEquals(82, reloaded.config.value.opacityPercent)
        assertEquals(40, reloaded.config.value.idleOpacityPercent)
        assertFalse(reloaded.config.value.edgePeekEnabled)
        assertFalse(reloaded.config.value.breathingIndicatorEnabled)
        assertTrue(reloaded.config.value.hudEnabled)
    }

    @Test
    fun `opacity values are clamped and idle alpha never exceeds active alpha`() {
        val file = File(tempFolder.root, FloatingSkinStore.FILE_NAME)
        val store = FloatingSkinStore.forFile(file)

        store.setOpacityPercent(10)
        assertEquals(FloatingSkinConfig.MIN_OPACITY_PERCENT, store.config.value.opacityPercent)

        store.setOpacityPercent(150)
        assertEquals(FloatingSkinConfig.MAX_OPACITY_PERCENT, store.config.value.opacityPercent)

        store.setOpacityPercent(50)
        store.setIdleOpacityPercent(95)
        assertEquals(FloatingSkinConfig.MAX_IDLE_OPACITY_PERCENT, store.config.value.idleOpacityPercent)

        val activeAlpha = FloatingSkinStore.computeActiveAlpha(store.config.value)
        val idleAlpha = FloatingSkinStore.computeIdleAlpha(store.config.value)
        assertEquals(0.50f, activeAlpha, 0.001f)
        assertEquals(0.50f, idleAlpha, 0.001f)
        assertTrue(idleAlpha <= activeAlpha)
    }

    @Test
    fun `edge peek translation sign follows dock edge and disables cleanly`() {
        val enabledCfg = FloatingSkinConfig(edgePeekEnabled = true)
        val leftShift = FloatingSkinStore.computeEdgePeekTranslationX(enabledCfg, DockEdge.LEFT, 100)
        val rightShift = FloatingSkinStore.computeEdgePeekTranslationX(enabledCfg, DockEdge.RIGHT, 100)
        assertEquals(-42f, leftShift, 0.01f)
        assertEquals(42f, rightShift, 0.01f)

        val disabledCfg = FloatingSkinConfig(edgePeekEnabled = false)
        assertEquals(0f, FloatingSkinStore.computeEdgePeekTranslationX(disabledCfg, DockEdge.LEFT, 100), 0.001f)
        assertEquals(0f, FloatingSkinStore.computeEdgePeekTranslationX(disabledCfg, DockEdge.RIGHT, 100), 0.001f)
        assertEquals(0f, FloatingSkinStore.computeEdgePeekTranslationX(enabledCfg, DockEdge.LEFT, 0), 0.001f)
    }

    @Test
    fun `resetToDefault restores defaults and deletes storage file`() {
        val file = File(tempFolder.root, FloatingSkinStore.FILE_NAME)
        val store = FloatingSkinStore.forFile(file)
        store.setTheme(FloatingThemePreset.AMBER_MINIMAL)
        store.setOpacityPercent(70)
        assertTrue(file.exists())

        store.resetToDefault()
        assertFalse(file.exists())
        assertEquals(FloatingSkinConfig(), store.config.value)
    }

    @Test
    fun `corrupt json falls back to default config cleanly`() {
        val file = File(tempFolder.root, FloatingSkinStore.FILE_NAME)
        file.writeText("{not valid json", Charsets.UTF_8)

        val store = FloatingSkinStore.forFile(file)
        assertEquals(FloatingSkinConfig(), store.config.value)
    }
}
