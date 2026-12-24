package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceBridgeExtendedTest {

    private class FakeDeviceSystemAdapter : DeviceSystemAdapter {
        var currentScreenState = DeviceScreenState(screenOn = true, locked = false, deviceLocked = false)
        val volumes = mutableMapOf(
            "music" to DeviceVolumeState("music", volume = 6, max = 15, muted = false),
            "ring" to DeviceVolumeState("ring", volume = 4, max = 7, muted = false),
            "alarm" to DeviceVolumeState("alarm", volume = 7, max = 7, muted = false),
            "notification" to DeviceVolumeState("notification", volume = 3, max = 7, muted = false),
            "voice" to DeviceVolumeState("voice", volume = 5, max = 8, muted = false),
            "system" to DeviceVolumeState("system", volume = 2, max = 7, muted = false),
        )
        var currentBrightness = DeviceBrightnessState(brightness = 128, auto = false)
        var writeSettingsGranted = true
        var currentNetworkState = DeviceNetworkState(connected = true, type = "wifi", metered = false, validated = true)

        var lastToneType: Int? = null
        var lastToneDurationMs: Int? = null
        var lastToneVolume: Int? = null
        var playingTone: Boolean = false
        var stopCount: Int = 0

        override fun getScreenState(): DeviceScreenState = currentScreenState

        override fun getVolume(streamName: String): DeviceVolumeState? = volumes[streamName]

        override fun setVolume(streamName: String, level: Int): Pair<Int, DeviceVolumeState>? {
            val cur = volumes[streamName] ?: return null
            val clamped = level.coerceIn(0, cur.max)
            val next = cur.copy(volume = clamped, muted = clamped == 0)
            volumes[streamName] = next
            return cur.volume to next
        }

        override fun getBrightness(): DeviceBrightnessState = currentBrightness

        override fun canWriteSettings(): Boolean = writeSettingsGranted

        override fun setBrightness(level: Int?, auto: Boolean?): Pair<DeviceBrightnessState, DeviceBrightnessState> {
            val prev = currentBrightness
            currentBrightness = DeviceBrightnessState(
                brightness = level?.coerceIn(0, 255) ?: prev.brightness,
                auto = auto ?: prev.auto,
            )
            return prev to currentBrightness
        }

        override fun getNetworkState(): DeviceNetworkState = currentNetworkState

        override fun playTone(toneType: Int, durationMs: Int, volumePercent: Int): Boolean {
            lastToneType = toneType
            lastToneDurationMs = durationMs
            lastToneVolume = volumePercent
            playingTone = true
            return true
        }

        override fun stopTone(): Boolean {
            playingTone = false
            stopCount++
            return true
        }
    }

    @Test
    fun screenState_reportsInteractiveAndLockFlags() {
        val adapter = FakeDeviceSystemAdapter()
        val bridge = DeviceBridge(context = null, systemAdapter = adapter)

        val awake = bridge.dispatch("screen_state", null, null).decodeToString()
        assertEquals("""{"ok":true,"screen_on":true,"locked":false,"device_locked":false}""", awake)

        adapter.currentScreenState = DeviceScreenState(screenOn = false, locked = true, deviceLocked = true)
        val locked = bridge.dispatch("screen_state", null, null).decodeToString()
        assertEquals("""{"ok":true,"screen_on":false,"locked":true,"device_locked":true}""", locked)
    }

    @Test
    fun volume_readsWritesClampsAndSupportsPercentAndAliases() {
        val adapter = FakeDeviceSystemAdapter()
        val bridge = DeviceBridge(context = null, systemAdapter = adapter)

        val initial = bridge.dispatch("get_volume", "media", null).decodeToString()
        assertTrue(initial.contains(""""stream":"music""""))
        assertTrue(initial.contains(""""volume":6"""))
        assertTrue(initial.contains(""""max":15"""))
        assertTrue(initial.contains(""""percent":40"""))

        // 百分比设置 + 返回 previous_volume 支持对称恢复
        val setPct = bridge.dispatch("set_volume", "100%", "music").decodeToString()
        assertTrue(setPct.contains(""""ok":true"""))
        assertTrue(setPct.contains(""""volume":15"""))
        assertTrue(setPct.contains(""""previous_volume":6"""))

        // 静音置 0 与越界钳位
        val setMute = bridge.dispatch("set_volume", "-5", "ring").decodeToString()
        assertTrue(setMute.contains(""""stream":"ring""""))
        assertTrue(setMute.contains(""""volume":0"""))
        assertTrue(setMute.contains(""""muted":true"""))
        assertTrue(setMute.contains(""""previous_volume":4"""))

        // 非法参数返回清晰错误
        val invalid = bridge.dispatch("set_volume", "abc", "music").decodeToString()
        assertTrue(invalid.contains(""""ok":false"""))
        assertTrue(invalid.contains("invalid volume value"))
    }

    @Test
    fun brightness_readsWritesAutoModeAndChecksWritePermission() {
        val adapter = FakeDeviceSystemAdapter()
        val bridge = DeviceBridge(context = null, systemAdapter = adapter)

        val initial = bridge.dispatch("get_brightness", null, null).decodeToString()
        assertTrue(initial.contains(""""brightness":128"""))
        assertTrue(initial.contains(""""auto":false"""))

        // 百分比设置亮度
        val setPct = bridge.dispatch("set_brightness", "80%", null).decodeToString()
        assertTrue(setPct.contains(""""ok":true"""))
        assertTrue(setPct.contains(""""brightness":204"""))
        assertTrue(setPct.contains(""""previous_brightness":128"""))

        // 切回自动亮度模式
        val setAuto = bridge.dispatch("set_brightness", "auto", null).decodeToString()
        assertTrue(setAuto.contains(""""ok":true"""))
        assertTrue(setAuto.contains(""""auto":true"""))

        // 缺少 WRITE_SETTINGS 权限时优雅返回错误而非崩溃
        adapter.writeSettingsGranted = false
        val denied = bridge.dispatch("set_brightness", "120", null).decodeToString()
        assertTrue(denied.contains(""""ok":false"""))
        assertTrue(denied.contains("WRITE_SETTINGS"))
    }

    @Test
    fun network_reportsConnectedTypeMeteredAndValidated() {
        val adapter = FakeDeviceSystemAdapter()
        val bridge = DeviceBridge(context = null, systemAdapter = adapter)

        val wifi = bridge.dispatch("network", null, null).decodeToString()
        assertEquals("""{"ok":true,"connected":true,"type":"wifi","metered":false,"validated":true}""", wifi)

        adapter.currentNetworkState = DeviceNetworkState(connected = true, type = "cellular", metered = true, validated = true)
        val cell = bridge.dispatch("network", null, null).decodeToString()
        assertEquals("""{"ok":true,"connected":true,"type":"cellular","metered":true,"validated":true}""", cell)

        adapter.currentNetworkState = DeviceNetworkState(connected = false, type = "none", metered = false, validated = false)
        val offline = bridge.dispatch("network", null, null).decodeToString()
        assertEquals("""{"ok":true,"connected":false,"type":"none","metered":false,"validated":false}""", offline)
    }

    @Test
    fun tone_playsClampsAndStopsSymmetricallyOnStopAndClose() {
        val adapter = FakeDeviceSystemAdapter()
        val bridge = DeviceBridge(context = null, systemAdapter = adapter)

        val played = bridge.dispatch("beep", "alert", "350,90").decodeToString()
        assertTrue(played.contains(""""ok":true"""))
        assertTrue(played.contains(""""duration_ms":350"""))
        assertTrue(played.contains(""""volume":90"""))
        assertTrue(adapter.playingTone)
        assertEquals(350, adapter.lastToneDurationMs)
        assertEquals(90, adapter.lastToneVolume)

        // 支持 (durationMs, volume) 传参习惯并钳位上限
        val clamped = bridge.dispatch("play_tone", "99999", "150").decodeToString()
        assertTrue(clamped.contains(""""duration_ms":5000"""))
        assertTrue(clamped.contains(""""volume":100"""))

        // 对称停止
        val stopped = bridge.dispatch("stop_tone", null, null).decodeToString()
        assertEquals("""{"ok":true}""", stopped)
        assertFalse(adapter.playingTone)

        // close() 自动释放音频资源
        bridge.dispatch("beep", "success", "200,60")
        assertTrue(adapter.playingTone)
        bridge.close()
        assertFalse(adapter.playingTone)
        assertTrue(adapter.stopCount >= 2)
    }

    @Test
    fun nullAdapter_failsGracefullyAcrossAllExtendedActions() {
        val bridge = DeviceBridge(context = null, systemAdapter = null)
        assertTrue(bridge.dispatch("screen_state", null, null).decodeToString().contains(""""ok":false"""))
        assertTrue(bridge.dispatch("get_volume", "music", null).decodeToString().contains(""""ok":false"""))
        assertTrue(bridge.dispatch("set_volume", "50%", "music").decodeToString().contains(""""ok":false"""))
        assertTrue(bridge.dispatch("get_brightness", null, null).decodeToString().contains(""""ok":false"""))
        assertTrue(bridge.dispatch("set_brightness", "128", null).decodeToString().contains(""""ok":false"""))
        assertTrue(bridge.dispatch("network", null, null).decodeToString().contains(""""ok":false"""))
        assertTrue(bridge.dispatch("beep", "beep", "200,80").decodeToString().contains(""""ok":false"""))
        assertEquals("""{"ok":false}""", bridge.dispatch("stop_tone", null, null).decodeToString())
    }
}
