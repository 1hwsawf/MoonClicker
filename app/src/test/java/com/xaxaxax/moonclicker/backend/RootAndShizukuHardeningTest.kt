package com.xaxaxax.moonclicker.backend

import com.xaxaxax.moonclicker.IMoonClickerService
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.time.Duration.Companion.milliseconds

class RootAndShizukuHardeningTest {

    // ── RootRawScreencapDecoder & RootScreencapEngine 加固契约 ──────────

    @Test
    fun rawDecoder_enforcesDecodedRgbaBudgetForRgb565() {
        // 4097 * 4097 = 16,785,409 像素：RGB_565 原始负载 ~33.5MB (<64MB)，但展开 RGBA_8888 需 ~67.1MB (>64MB)
        val header = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(4097)
            putInt(4097)
            putInt(RawPixelFormat.RGB_565.androidFormatCode)
            putInt(0)
        }.array()
        assertNull(RootRawScreencapDecoder.parseHeader(header))
    }

    @Test
    fun screencapEngine_isolatesOnModeTransitionExceptionAndClampsThresholds() {
        var rawOk = false
        val engine = RootScreencapEngine<String>(
            captureRawFrame = { if (rawOk) "raw" else null },
            capturePngFrame = { "png" },
            maxConsecutiveRawFailures = 0, // 应被钳制为 >= 1
            probeIntervalFrames = -5,      // 应被钳制为 >= 1
            onModeTransition = { _, _, _ -> throw IllegalStateException("log disk full") },
        )

        // 即使 onModeTransition 抛异常，仍必须返回已捕获的 PNG 帧而非崩溃丢帧
        assertEquals("png", engine.capture())
        assertTrue(engine.stats().circuitOpen)

        // probeIntervalFrames 钳制为 1：下一帧仍在熔断期内跳过 raw
        assertEquals("png", engine.capture())
        assertEquals(1L, engine.stats().rawAttempts)

        // 再下一帧探活恢复 RAW，onModeTransition 抛异常也不影响返回帧
        rawOk = true
        assertEquals("raw", engine.capture())
        assertFalse(engine.stats().circuitOpen)
        assertEquals(ScreencapMode.RAW, engine.stats().lastMode)
    }

    // ── RootMoonClickerService 加固契约 ─────────────────────────────────

    @Test
    fun readProcessBytesWithTimeout_abortsWhenOutputExceedsMaxBytes() {
        // 输出 4096 字节，上限设为 512 字节：必须提前中止并强杀子进程
        val proc = ProcessBuilder("sh", "-c", "dd if=/dev/zero bs=1024 count=4 2>/dev/null").start()
        val (finished, bytes) = RootMoonClickerService.readProcessBytesWithTimeout(
            proc = proc,
            timeoutMs = 2_000L,
            maxBytes = 512L,
        )
        assertFalse(finished)
        assertTrue(bytes.isEmpty())
        assertFalse("Oversized child process should be terminated", proc.isAlive)
    }

    @Test
    fun applyWmResolution_rejectsInvalidDimensionsBeforeShellExec() {
        assertFalse(RootMoonClickerService.applyWmResolution(0, 1920, 420).first)
        assertFalse(RootMoonClickerService.applyWmResolution(1080, -1, 420).first)
        assertFalse(RootMoonClickerService.applyWmResolution(1080, 1920, 10).first)
        assertFalse(RootMoonClickerService.applyWmResolution(99_999, 1920, 420).first)
    }

    // ── ShizukuManager.withService 取消透传与超时故障切换契约 ─────────────

    @Test
    fun withService_rethrowsExternalCancellationWithoutTriggeringFailover() = runBlocking {
        val shizuku = mockk<ShizukuManager>(relaxed = true) {
            every { service } returns null
            every { serviceFlow } returns MutableStateFlow(null)
            coEvery { triggerChannelRecovery(any(), any()) } throws IllegalStateException("should not be called")
        }
        every { shizuku.startUserService() } throws CancellationException("caller cancelled")

        var caughtCancellation = false
        try {
            shizuku.withService(timeout = 200.milliseconds) { "ok" }
        } catch (_: CancellationException) {
            caughtCancellation = true
        }

        assertTrue("External CancellationException must propagate directly", caughtCancellation)
        coVerify(exactly = 0) { shizuku.triggerChannelRecovery(any(), any()) }
    }

    @Test
    fun withService_timeoutTriggersChannelRecoveryInsteadOfAbortingAsExternalCancel() = runBlocking {
        val shizuku = mockk<ShizukuManager>(relaxed = true) {
            every { service } returns null
            every { serviceFlow } returns MutableStateFlow<IMoonClickerService?>(null)
            coEvery { triggerChannelRecovery(any(), any()) } returns mockk(relaxed = true)
        }

        val result = shizuku.withService(timeout = 30.milliseconds) { "ok" }

        assertTrue(result.isFailure)
        coVerify(exactly = 1) { shizuku.triggerChannelRecovery("service_call_failure", true) }
    }
}
