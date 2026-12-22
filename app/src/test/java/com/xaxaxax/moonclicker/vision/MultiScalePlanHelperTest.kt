package com.xaxaxax.moonclicker.vision

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MultiScalePlanHelperTest {

    @Test
    fun `cached scale is prioritized first when cache enabled`() {
        val scales = MultiScalePlanHelper.buildCandidateScales(
            MultiScalePlanHelper.PlanConfig(
                frameWidth = 1440,
                frameHeight = 3200,
                minScale = 0.5,
                maxScale = 1.5,
                steps = 5,
                cachedScale = 1.33,
                useScaleCache = true,
            )
        )
        assertTrue(scales.isNotEmpty())
        assertEquals(1.33, scales.first(), 1e-6)
    }

    @Test
    fun `base resolution anchors precede general sweep and include +-5 percent refinement`() {
        val scales = MultiScalePlanHelper.buildCandidateScales(
            MultiScalePlanHelper.PlanConfig(
                frameWidth = 720,
                frameHeight = 1600,
                baseWidth = 1080,
                baseHeight = 2400,
                minScale = 0.5,
                maxScale = 1.5,
                steps = 5,
            )
        )
        // 720/1080 = 0.6667
        assertEquals(720.0 / 1080.0, scales[0], 1e-4)
        assertEquals((720.0 / 1080.0) * 0.95, scales[1], 1e-4)
        assertEquals((720.0 / 1080.0) * 1.05, scales[2], 1e-4)
    }

    @Test
    fun `default centered sweep starts from nominal 1_0 outward`() {
        val scales = MultiScalePlanHelper.buildCandidateScales(
            MultiScalePlanHelper.PlanConfig(
                frameWidth = 1080,
                frameHeight = 2400,
                minScale = 0.5,
                maxScale = 1.5,
                steps = 5,
            )
        )
        assertEquals(5, scales.size)
        assertEquals(1.0, scales[0], 1e-6)
        assertTrue(scales.contains(0.5))
        assertTrue(scales.contains(1.5))
    }

    @Test
    fun `explicit scale list deduplicates near-identical scales and filters invalid values`() {
        val scales = MultiScalePlanHelper.buildCandidateScales(
            MultiScalePlanHelper.PlanConfig(
                frameWidth = 1080,
                frameHeight = 2400,
                explicitScales = listOf(-1.0, 0.05, 0.8, 0.802, 1.0, 5.5, 1.25),
            )
        )
        assertEquals(listOf(0.8, 1.0, 1.25), scales)
    }

    @Test
    fun `scaledTemplateSizeOrNull rejects undersized or oversized templates`() {
        assertNull(
            MultiScalePlanHelper.scaledTemplateSizeOrNull(
                templateWidth = 10,
                templateHeight = 10,
                targetWidth = 500,
                targetHeight = 500,
                scale = 0.2, // 2x2 < 4
            )
        )
        assertNull(
            MultiScalePlanHelper.scaledTemplateSizeOrNull(
                templateWidth = 200,
                templateHeight = 200,
                targetWidth = 250,
                targetHeight = 250,
                scale = 1.5, // 300x300 > 250
            )
        )
        val ok = MultiScalePlanHelper.scaledTemplateSizeOrNull(
            templateWidth = 100,
            templateHeight = 80,
            targetWidth = 500,
            targetHeight = 500,
            scale = 1.25,
        )
        assertNotNull(ok)
        assertEquals(125 to 100, ok)
    }
}
