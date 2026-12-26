package com.xaxaxax.moonclicker.engine

import com.xaxaxax.moonclicker.script.AppControlBackend
import com.xaxaxax.moonclicker.script.AppControlBridge
import com.xaxaxax.moonclicker.script.DeviceBridge
import com.xaxaxax.moonclicker.script.DeviceBrightnessState
import com.xaxaxax.moonclicker.script.DeviceNetworkState
import com.xaxaxax.moonclicker.script.DeviceScreenState
import com.xaxaxax.moonclicker.script.DeviceSystemAdapter
import com.xaxaxax.moonclicker.script.DeviceVolumeState
import com.xaxaxax.moonclicker.script.ForceStopResult
import com.xaxaxax.moonclicker.script.ForegroundAppInfo
import com.xaxaxax.moonclicker.script.InstalledAppInfo
import com.xaxaxax.moonclicker.script.ScriptFileSystem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class EngineFsAppDeviceHardeningTest {

    @Test
    fun scriptFileSystemEnforcesAppendCapClampsLimitsAndRejectsNonTerminalBase64Padding() {
        val dir = Files.createTempDirectory("fs_guard").toFile()
        try {
            // 1. 非正数上限自动钳制为 1，允许单字节读写
            val tinyFs = ScriptFileSystem(
                scriptDir = dir,
                maxReadBytes = 0L,
                maxWriteBytes = 0L,
                maxZipEntries = 0,
                maxUnzipBytes = 0L,
            )
            val writeOne = String(tinyFs.dispatch("write_text", "a.txt", "X"), StandardCharsets.UTF_8)
            assertTrue("single byte write should succeed: $writeOne", writeOne.contains("\"ok\":true"))

            // 2. append_text 必须校验累计文件总大小不超过 maxWriteBytes
            val cappedFs = ScriptFileSystem(scriptDir = dir, maxWriteBytes = 10L)
            assertTrue(String(cappedFs.dispatch("write_text", "log.txt", "123456"), StandardCharsets.UTF_8).contains("\"ok\":true"))
            val appendOverflow = String(cappedFs.dispatch("append_text", "log.txt", "78901"), StandardCharsets.UTF_8)
            assertTrue("append exceeding total maxWriteBytes should fail: $appendOverflow", appendOverflow.contains("\"ok\":false"))
            assertEquals("123456", File(dir, "log.txt").readText())

            // 3. Base64 中间出现填充字符（如 "QQ==QQ=="）应被拒绝
            assertNull(ScriptFileSystem.decodeBase64("QQ==QQ=="))
            val badB64Write = String(cappedFs.dispatch("write_bytes", "bin.dat", "QQ==QQ=="), StandardCharsets.UTF_8)
            assertTrue("non-terminal base64 padding should be rejected: $badB64Write", badB64Write.contains("\"ok\":false"))

            // 4. rename 覆盖已有目标文件正常成功且不留 .bak.tmp 残余
            File(dir, "src.txt").writeText("new-content")
            File(dir, "dst.txt").writeText("old-content")
            val renameResp = String(cappedFs.dispatch("rename", "src.txt", "dst.txt"), StandardCharsets.UTF_8)
            assertTrue("rename overwrite should succeed: $renameResp", renameResp.contains("\"ok\":true"))
            assertEquals("new-content", File(dir, "dst.txt").readText())
            assertTrue("no leftover tmp files", dir.listFiles().orEmpty().none { it.name.endsWith(".tmp") })
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun appControlBridgeIsolatesBackendThrowsAndBlocksSelfStop() {
        val throwingBackend = object : AppControlBackend {
            override val selfPackageName: String
                get() = throw SecurityException("selfPackageName unavailable")

            override fun queryForegroundApp(displayId: Int): ForegroundAppInfo? =
                throw IllegalStateException("window service busy")

            override fun forceStopPackage(packageName: String): ForceStopResult =
                throw SecurityException("shell denied")

            override fun listInstalledApps(includeSystem: Boolean): List<InstalledAppInfo> =
                throw RuntimeException("pm died")

            override fun getAppInfo(packageName: String): InstalledAppInfo? =
                throw RuntimeException("pm died")

            override fun launchApp(packageName: String, displayId: Int, excludeFromRecents: Boolean): Boolean =
                throw RuntimeException("am died")

            override fun muteApp(packageName: String, muted: Boolean): Boolean =
                throw RuntimeException("audio died")
        }

        val bridge = AppControlBridge(displayId = 0, backend = throwingBackend)
        for (call in listOf(
            bridge.dispatch("current"),
            bridge.dispatch("force_stop", "com.example.demo"),
            bridge.dispatch("installed"),
            bridge.dispatch("info", "com.example.demo"),
            bridge.dispatch("launch", "com.example.demo"),
            bridge.dispatch("mute", "com.example.demo", "true"),
        )) {
            val resp = String(call, StandardCharsets.UTF_8)
            assertTrue("expected structured ok=false error json: $resp", resp.contains("\"ok\":false"))
        }

        // is_installed 遇到后端异常时安全降级为 installed=false 而不崩溃
        val isInst = String(bridge.dispatch("is_installed", "com.example.demo"), StandardCharsets.UTF_8)
        assertTrue("expected graceful installed=false: $isInst", isInst.contains("\"ok\":true") && isInst.contains("\"installed\":false"))
    }

    @Test
    fun deviceBridgeRejectsNonFinitePercentagesAndIsolatesAdapterExceptions() {
        val stubAdapter = object : DeviceSystemAdapter {
            override fun getScreenState(): DeviceScreenState = throw SecurityException("power denied")
            override fun getVolume(streamName: String): DeviceVolumeState =
                DeviceVolumeState(stream = streamName, volume = 5, max = 15, muted = false)

            override fun setVolume(streamName: String, level: Int): Pair<Int, DeviceVolumeState> =
                5 to DeviceVolumeState(stream = streamName, volume = level, max = 15, muted = level == 0)

            override fun getBrightness(): DeviceBrightnessState = DeviceBrightnessState(brightness = 128, auto = false)
            override fun canWriteSettings(): Boolean = true
            override fun setBrightness(level: Int?, auto: Boolean?): Pair<DeviceBrightnessState, DeviceBrightnessState> =
                DeviceBrightnessState(128, false) to DeviceBrightnessState(level ?: 128, auto ?: false)

            override fun getNetworkState(): DeviceNetworkState = throw IllegalStateException("connectivity denied")
            override fun playTone(toneType: Int, durationMs: Int, volumePercent: Int): Boolean = true
            override fun stopTone(): Boolean = true
        }

        val bridge = DeviceBridge(context = null, systemAdapter = stubAdapter)

        // NaN% / Infinity% 必须返回 ok=false 而非抛出 roundToInt 崩溃
        for (bad in listOf("NaN%", "Infinity%", "-Infinity%")) {
            val volResp = String(bridge.dispatch("set_volume", bad, "music"), StandardCharsets.UTF_8)
            assertTrue("expected bad volume $bad rejected: $volResp", volResp.contains("\"ok\":false"))

            val briResp = String(bridge.dispatch("set_brightness", bad, null), StandardCharsets.UTF_8)
            assertTrue("expected bad brightness $bad rejected: $briResp", briResp.contains("\"ok\":false"))
        }

        // 适配器抛出 OEM 异常时 dispatch 必须返回结构化错误 JSON 而不崩溃
        val screenResp = String(bridge.dispatch("screen_state", null, null), StandardCharsets.UTF_8)
        assertTrue("expected screen_state exception isolated: $screenResp", screenResp.contains("\"ok\":false"))

        val netResp = String(bridge.dispatch("network", null, null), StandardCharsets.UTF_8)
        assertTrue("expected network exception isolated: $netResp", netResp.contains("\"ok\":false"))
    }
}
