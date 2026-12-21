package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DeviceBridgeTest {

    @Test
    fun `normalizes vibration duration and amplitude bounds`() {
        assertEquals(DeviceBridge.DEFAULT_VIBRATE_MS, DeviceBridge.normalizeVibrateDuration(null))
        assertEquals(DeviceBridge.MIN_VIBRATE_MS, DeviceBridge.normalizeVibrateDuration(1L))
        assertEquals(DeviceBridge.MAX_VIBRATE_MS, DeviceBridge.normalizeVibrateDuration(99_999L))
        assertEquals(250L, DeviceBridge.normalizeVibrateDuration(250L))

        assertNull(DeviceBridge.normalizeAmplitude(null))
        assertNull(DeviceBridge.normalizeAmplitude(0))
        assertNull(DeviceBridge.normalizeAmplitude(-5))
        assertEquals(1, DeviceBridge.normalizeAmplitude(1))
        assertEquals(255, DeviceBridge.normalizeAmplitude(500))
        assertEquals(128, DeviceBridge.normalizeAmplitude(128))
    }

    @Test
    fun `formats battery screen size and device info json cleanly`() {
        val battery = DeviceBridge.formatBatteryJson(level = 86, charging = true, temperatureC = 33.4, voltageMv = 4150)
        assertEquals("""{"ok":true,"level":86,"charging":true,"temperature":33.4,"voltage_mv":4150}""", battery)

        val screen = DeviceBridge.formatScreenSizeJson(width = 1080, height = 2400, density = 2.75f, dpi = 440)
        assertEquals("""{"ok":true,"width":1080,"height":2400,"density":2.75,"dpi":440}""", screen)

        val info = DeviceBridge.formatDeviceInfoJson(
            model = "Pixel 9 \"Pro\"",
            brand = "google",
            manufacturer = "Google",
            sdkInt = 35,
            release = "15",
            abi = "arm64-v8a",
        )
        assertTrue(info.contains(""""model":"Pixel 9 \"Pro\"""""))
        assertTrue(info.contains(""""sdk_int":35"""))
        assertTrue(info.contains(""""abi":"arm64-v8a""""))
    }

    @Test
    fun `dispatch handles null context and unknown action safely`() {
        val bridge = DeviceBridge(context = null)
        assertEquals("""{"ok":false,"text":""}""", bridge.dispatch("get_clipboard", null, null).decodeToString())
        assertEquals("""{"ok":false}""", bridge.dispatch("set_clipboard", "abc", null).decodeToString())
        assertEquals("""{"ok":false}""", bridge.dispatch("vibrate", "100", null).decodeToString())
        assertTrue(bridge.dispatch("unknown_op", null, null).decodeToString().contains("unknown device action"))
    }
}
