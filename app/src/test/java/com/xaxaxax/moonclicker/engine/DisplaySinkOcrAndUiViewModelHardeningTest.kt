package com.xaxaxax.moonclicker.engine

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.CrashLogManager
import com.xaxaxax.moonclicker.ocr.OcrCalibration
import com.xaxaxax.moonclicker.ocr.OcrCalibrator
import com.xaxaxax.moonclicker.ocr.OcrRuntime
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import com.xaxaxax.moonclicker.ui.about.AboutViewModel
import com.xaxaxax.moonclicker.ui.component.ShizukuSetupStep
import com.xaxaxax.moonclicker.ui.component.ShizukuSetupViewModel
import com.xaxaxax.moonclicker.ui.component.toSetupStep
import com.xaxaxax.moonclicker.update
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class DisplaySinkOcrAndUiViewModelHardeningTest {

    @Test
    fun ocrCalibratorAndRuntimeFilterInvalidThreadsAndNonFiniteOrNegativeTimings() {
        // 1. 过滤非正数、超过核心数与重复候选线程数
        assertEquals(
            listOf(1, 2, 4),
            OcrCalibrator.selectCandidateThreads(listOf(-2, 0, 1, 2, 2, 4, 8, 32), availableCores = 4),
        )
        assertEquals(
            listOf(1),
            OcrCalibrator.selectCandidateThreads(listOf(0, 1, 2), availableCores = 0),
        )

        // 2. 中位数计算过滤 NaN / Infinity / 负数耗时
        assertEquals(12.5, OcrCalibrator.medianMillisOrNull(listOf(Double.NaN, -5.0, 20.0, 12.5, 10.0, Double.POSITIVE_INFINITY))!!, 1e-6)
        assertNull(OcrCalibrator.medianMillisOrNull(listOf(Double.NaN, -1.0, Double.NEGATIVE_INFINITY)))

        // 3. fastest 忽略非正线程数与异常耗时，选出真正最快的有效结果
        val results = listOf(
            OcrCalibration(threads = 0, millis = 1.0),
            OcrCalibration(threads = 1, millis = Double.NaN),
            OcrCalibration(threads = 2, millis = -3.0),
            OcrCalibration(threads = 4, millis = 18.0),
            OcrCalibration(threads = 2, millis = 14.2),
        )
        assertEquals(2, OcrCalibrator.fastest(results))
        assertNull(OcrCalibrator.fastest(listOf(OcrCalibration(0, 10.0), OcrCalibration(2, Double.NaN))))

        // 4. OcrRuntime.safeThreads 钳制到 [1, 16]
        assertEquals(1, OcrRuntime(File("/tmp"), 0).safeThreads)
        assertEquals(1, OcrRuntime(File("/tmp"), -4).safeThreads)
        assertEquals(16, OcrRuntime(File("/tmp"), 64).safeThreads)
        assertEquals(4, OcrRuntime(File("/tmp"), 4).safeThreads)
    }

    @Test
    fun shizukuSetupViewModelIsolatesActivityLaunchAndPermissionFailures() {
        val context = mockk<Context>()
        val shizukuManager = mockk<ShizukuManager>(relaxed = true)
        val installIntent = mockk<Intent>()
        val launchIntent = mockk<Intent>()

        every { shizukuManager.statusFlow } returns MutableStateFlow(ShizukuConnectionStatus.NOT_INSTALLED)
        every { shizukuManager.status } returns ShizukuConnectionStatus.NOT_INSTALLED
        every { shizukuManager.getInstallShizukuIntent() } returns installIntent
        every { shizukuManager.getLaunchShizukuIntent() } returns launchIntent
        every { context.startActivity(any()) } throws ActivityNotFoundException("no browser")
        every { shizukuManager.requestPermission() } throws SecurityException("shizuku dead")

        val vm = ShizukuSetupViewModel(context, shizukuManager)
        assertEquals(ShizukuSetupStep.INSTALL, ShizukuConnectionStatus.NOT_INSTALLED.toSetupStep())

        // install / openShizuku / requestPermission 均隔离异常不崩溃，且 openShizuku 失败回退 refreshAccess()
        vm.install()
        vm.openShizuku()
        vm.requestPermission()
        verify(exactly = 1) { shizukuManager.refreshAccess() }
    }

    @Test
    fun aboutViewModelIsolatesCrashLogStorageFailures() {
        val context = mockk<Context>(relaxed = true)
        val appSettings = mockk<AppSettings>(relaxed = true)
        val crashLogManager = mockk<CrashLogManager>()

        every { crashLogManager.listCrashLogs() } throws IllegalStateException("storage unavailable")
        every { crashLogManager.readCrashLog(any()) } throws IllegalStateException("read failed")
        every { crashLogManager.clearAll() } throws IllegalStateException("clear failed")

        val vm = AboutViewModel(context, appSettings, crashLogManager)
        assertTrue(vm.crashLogs.value.isEmpty())
        assertNull(vm.readCrashLog("crash.log"))
        vm.clearCrashLogs()
        assertEquals("当前无崩溃日志", vm.message.value)
    }

    @Test
    fun listUpdateHandlesOutOfBoundsIndicesSymmetrically() {
        val src = listOf("a", "b", "c")
        assertEquals(listOf("a", "X", "c"), src.update(1, "X"))
        assertEquals(src, src.update(-1, "X"))
        assertEquals(src, src.update(3, "X"))
        assertEquals(emptyList<String>(), emptyList<String>().update(0, "X"))

        assertEquals(listOf("a", "B", "c"), src.update(1) { it.uppercase() })
        assertEquals(src, src.update(-1) { it.uppercase() })
        assertEquals(src, src.update(3) { it.uppercase() })
    }
}
