package com.xaxaxax.moonclicker.core

import com.xaxaxax.moonclicker.backend.LocalDisplayFramePump
import com.xaxaxax.moonclicker.script.Script
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class VirtualDisplayFrameRateTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun displayConfigNormalizesAndFormatsFpsPresets() {
        assertEquals(0, DisplayConfig.normalizeFps(-10))
        assertEquals(0, DisplayConfig.normalizeFps(0))
        assertEquals(10, DisplayConfig.normalizeFps(10))
        assertEquals(120, DisplayConfig.normalizeFps(240))

        assertEquals("不限", DisplayConfig.formatFpsLabel(0))
        assertEquals("5fps 极省电", DisplayConfig.formatFpsLabel(5))
        assertEquals("10fps 省电", DisplayConfig.formatFpsLabel(10))
        assertEquals("15fps 均衡", DisplayConfig.formatFpsLabel(15))
        assertEquals("30fps 流畅", DisplayConfig.formatFpsLabel(30))
        assertEquals("60fps", DisplayConfig.formatFpsLabel(60))
    }

    @Test
    fun scriptMetaParsesDisplayMaxFpsAndDefaultsToZero() {
        val dir = tempFolder.newFolder("fps_script")
        val withFps = Script.from(
            dir,
            """{"name":"Demo","uniqueId":"demo.fps","display":{"width":540,"height":1200,"densityDpi":240,"maxFps":10}}""",
        )
        assertNotNull(withFps.display)
        assertEquals(10, withFps.display!!.maxFps)

        val withoutFps = Script.from(
            dir,
            """{"name":"Legacy","uniqueId":"demo.legacy","display":{"width":540,"height":1200}}""",
        )
        assertNotNull(withoutFps.display)
        assertEquals(0, withoutFps.display!!.maxFps)
    }

    @Test
    fun localDisplayFramePumpThrottlesAndSymmetricallyResetsInterval() {
        val pump = LocalDisplayFramePump(intervalMs = 80L) { null }
        assertEquals(0f, pump.currentTargetFps(), 0.001f)
        assertEquals(80L, pump.currentIntervalMs())

        pump.setTargetFps(10f)
        assertEquals(10f, pump.currentTargetFps(), 0.001f)
        assertEquals(100L, pump.currentIntervalMs())

        pump.setTargetFps(5f)
        assertEquals(5f, pump.currentTargetFps(), 0.001f)
        assertEquals(200L, pump.currentIntervalMs())

        // 对称恢复默认间隔
        pump.setTargetFps(0f)
        assertEquals(0f, pump.currentTargetFps(), 0.001f)
        assertEquals(80L, pump.currentIntervalMs())
    }
}
