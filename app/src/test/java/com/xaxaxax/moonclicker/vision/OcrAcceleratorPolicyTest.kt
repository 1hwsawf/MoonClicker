package com.xaxaxax.moonclicker.vision

import com.xaxaxax.moonclicker.ocr.DeviceHardwareProfile
import com.xaxaxax.moonclicker.ocr.OcrAcceleratorPolicy
import com.xaxaxax.moonclicker.ocr.OcrExecutionProvider
import com.xaxaxax.moonclicker.ocr.OcrRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class OcrAcceleratorPolicyTest {

    @Test
    fun `auto selects NNAPI on flagship Android 10+ when NNAPI EP is probed`() {
        val profile = DeviceHardwareProfile(
            cpuCores = 8,
            sdkInt = 34,
            isLowRamDevice = false,
            isThermalThrottled = false,
            availableProviders = setOf(
                OcrAcceleratorPolicy.ORT_NNAPI,
                OcrAcceleratorPolicy.ORT_XNNPACK,
                OcrAcceleratorPolicy.ORT_CPU,
            ),
        )
        val plan = OcrAcceleratorPolicy.resolve(OcrExecutionProvider.AUTO, profile)
        assertEquals(OcrExecutionProvider.NNAPI, plan.resolvedProvider)
        assertEquals(
            listOf(OcrExecutionProvider.NNAPI, OcrExecutionProvider.XNNPACK, OcrExecutionProvider.CPU),
            plan.fallbackChain,
        )
        assertEquals(2, plan.recommendedThreads)
    }

    @Test
    fun `auto avoids NNAPI on low-RAM or thermal-throttled devices and caps threads`() {
        val lowRamProfile = DeviceHardwareProfile(
            cpuCores = 4,
            sdkInt = 33,
            isLowRamDevice = true,
            availableProviders = setOf(
                OcrAcceleratorPolicy.ORT_NNAPI,
                OcrAcceleratorPolicy.ORT_XNNPACK,
                OcrAcceleratorPolicy.ORT_CPU,
            ),
        )
        val lowRamPlan = OcrAcceleratorPolicy.resolve(OcrExecutionProvider.AUTO, lowRamProfile)
        assertEquals(OcrExecutionProvider.XNNPACK, lowRamPlan.resolvedProvider)
        assertEquals(2, lowRamPlan.recommendedThreads)
        assertEquals(listOf(1, 2), OcrAcceleratorPolicy.selectCandidateThreads(lowRamProfile))

        val thermalProfile = DeviceHardwareProfile(
            cpuCores = 8,
            sdkInt = 34,
            isThermalThrottled = true,
            availableProviders = setOf(
                OcrAcceleratorPolicy.ORT_NNAPI,
                OcrAcceleratorPolicy.ORT_XNNPACK,
                OcrAcceleratorPolicy.ORT_CPU,
            ),
        )
        val thermalPlan = OcrAcceleratorPolicy.resolve(
            requested = OcrExecutionProvider.AUTO,
            profile = thermalProfile,
            calibratedThreads = 4,
        )
        assertEquals(OcrExecutionProvider.XNNPACK, thermalPlan.resolvedProvider)
        assertEquals(2, thermalPlan.recommendedThreads)
    }

    @Test
    fun `explicit NNAPI degrades cleanly when SDK below 29 or EP absent`() {
        val legacyAndroid = DeviceHardwareProfile(cpuCores = 8, sdkInt = 28)
        val legacyPlan = OcrAcceleratorPolicy.resolve(OcrExecutionProvider.NNAPI, legacyAndroid)
        assertEquals(OcrExecutionProvider.XNNPACK, legacyPlan.resolvedProvider)
        assertEquals(OcrExecutionProvider.CPU, legacyPlan.fallbackChain.last())

        val cpuOnlyOrt = DeviceHardwareProfile(
            cpuCores = 6,
            sdkInt = 34,
            availableProviders = setOf(OcrAcceleratorPolicy.ORT_CPU),
        )
        val degradedPlan = OcrAcceleratorPolicy.resolve(OcrExecutionProvider.NNAPI, cpuOnlyOrt)
        assertEquals(OcrExecutionProvider.CPU, degradedPlan.resolvedProvider)
        assertEquals(listOf(OcrExecutionProvider.CPU), degradedPlan.fallbackChain)
        assertEquals(3, degradedPlan.recommendedThreads)
    }

    @Test
    fun `thread precedence respects manual over calibrated over heuristic and clamps bounds`() {
        val profile = DeviceHardwareProfile(cpuCores = 8, sdkInt = 34)
        val manualPlan = OcrAcceleratorPolicy.resolve(
            requested = OcrExecutionProvider.CPU,
            profile = profile,
            manualThreads = 99,
            calibratedThreads = 2,
        )
        assertEquals(16, manualPlan.recommendedThreads)

        val calibratedPlan = OcrAcceleratorPolicy.resolve(
            requested = OcrExecutionProvider.XNNPACK,
            profile = profile,
            manualThreads = 0,
            calibratedThreads = 3,
        )
        assertEquals(3, calibratedPlan.recommendedThreads)

        val runtime = OcrRuntime(packDir = File("/tmp/ocr"), threads = -5)
        assertEquals(OcrExecutionProvider.AUTO, runtime.provider)
        assertEquals(1, runtime.safeThreads)
        assertEquals(OcrExecutionProvider.NNAPI, OcrExecutionProvider.fromId(" NNAPI "))
        assertEquals(OcrExecutionProvider.AUTO, OcrExecutionProvider.fromId("unknown-ep"))
        assertTrue(OcrAcceleratorPolicy.buildFallbackChain(OcrExecutionProvider.AUTO).last() == OcrExecutionProvider.CPU)
    }
}
