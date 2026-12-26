package com.xaxaxax.moonclicker.script

import android.app.KeyguardManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.media.ToneGenerator
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.WindowManager
import timber.log.Timber
import java.io.Closeable
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/** 屏幕点亮与锁屏状态快照。 */
data class DeviceScreenState(
    val screenOn: Boolean,
    val locked: Boolean,
    val deviceLocked: Boolean,
)

/** 指定音频流音量状态快照。 */
data class DeviceVolumeState(
    val stream: String,
    val volume: Int,
    val max: Int,
    val muted: Boolean,
) {
    val percent: Int
        get() = if (max <= 0) 0 else ((volume * 100.0) / max).roundToInt().coerceIn(0, 100)
}

/** 屏幕亮度状态快照（0..255 及自动亮度开关）。 */
data class DeviceBrightnessState(
    val brightness: Int,
    val auto: Boolean,
) {
    val percent: Int
        get() = ((brightness.coerceIn(0, 255) * 100.0) / 255.0).roundToInt().coerceIn(0, 100)
}

/** 网络连接与类型状态快照。 */
data class DeviceNetworkState(
    val connected: Boolean,
    val type: String,
    val metered: Boolean,
    val validated: Boolean,
)

/** 系统设备状态与控制适配器，支持在 JVM 契约单测中无痛注入替身实现。 */
interface DeviceSystemAdapter : Closeable {
    fun getScreenState(): DeviceScreenState?
    fun getVolume(streamName: String): DeviceVolumeState?
    fun setVolume(streamName: String, level: Int): Pair<Int, DeviceVolumeState>?
    fun getBrightness(): DeviceBrightnessState?
    fun canWriteSettings(): Boolean
    fun setBrightness(level: Int?, auto: Boolean?): Pair<DeviceBrightnessState, DeviceBrightnessState>?
    fun getNetworkState(): DeviceNetworkState?
    fun playTone(toneType: Int, durationMs: Int, volumePercent: Int): Boolean
    fun stopTone(): Boolean
    override fun close() {
        stopTone()
    }
}

/**
 * 面向 Lua `device.*` 扩展 API 的设备能力桥接：
 * - 基础能力：系统剪贴板读写、电池状态查询、物理屏幕尺寸/DPI、自定义震动与设备基础信息；
 * - M3-9 系统状态与控制扩展：亮灭屏/锁屏检测（`screen_state`）、音量对称读写（`get_volume` / `set_volume`）、
 *   亮度对称读写（`get_brightness` / `set_brightness`）、网络类型查询（`network`）与本地提示音播放/停止（`beep` / `play_tone` / `stop_tone`）。
 * 剪贴板读写自动切回主线程执行，避免后台 Lua 线程调用 ClipboardManager 缺少 Looper 崩溃。
 */
class DeviceBridge(
    private val context: Context?,
    private val systemAdapter: DeviceSystemAdapter? = context?.let { AndroidDeviceSystemAdapter(it) },
) : Closeable {
    fun dispatch(action: String, arg1: String?, arg2: String?): ByteArray {
        val resp = try {
            when (action) {
                "get_clipboard" -> handleGetClipboard()
                "set_clipboard" -> handleSetClipboard(arg1.orEmpty())
                "battery" -> handleBattery()
                "screen_size" -> handleScreenSize()
                "vibrate" -> handleVibrate(arg1, arg2)
                "info" -> handleInfo()
                "screen_state" -> handleScreenState()
                "get_volume" -> handleGetVolume(arg1)
                "set_volume" -> handleSetVolume(arg1, arg2)
                "get_brightness" -> handleGetBrightness()
                "set_brightness" -> handleSetBrightness(arg1, arg2)
                "network" -> handleNetwork()
                "beep", "play_tone" -> handlePlayTone(arg1, arg2)
                "stop_tone" -> handleStopTone()
                else -> """{"ok":false,"error":${escapeJson("unknown device action: $action")}}"""
            }
        } catch (e: Exception) {
            Timber.w(e, "DeviceBridge dispatch failed: action=%s", action)
            """{"ok":false,"error":${escapeJson(e.message ?: "device.$action failed")}}"""
        }
        return resp.toByteArray(Charsets.UTF_8)
    }

    override fun close() {
        runCatching { systemAdapter?.close() }.onFailure { Timber.w(it, "DeviceBridge close failed") }
    }

    internal fun getClipboardText(): String? {
        val ctx = context ?: return null
        return runOnMainSync {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            val clip = cm?.primaryClip
            if (clip != null && clip.itemCount > 0) {
                clip.getItemAt(0).coerceToText(ctx)?.toString().orEmpty()
            } else {
                ""
            }
        }
    }

    internal fun setClipboardText(text: String): Boolean {
        val ctx = context ?: return false
        return runOnMainSync {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                ?: return@runOnMainSync false
            cm.setPrimaryClip(ClipData.newPlainText("MoonClicker", text))
            true
        } ?: false
    }

    private fun handleGetClipboard(): String {
        val text = getClipboardText()
        return if (text != null) {
            """{"ok":true,"text":${escapeJson(text)}}"""
        } else {
            """{"ok":false,"text":""}"""
        }
    }

    private fun handleSetClipboard(text: String): String {
        val ok = setClipboardText(text)
        return """{"ok":$ok}"""
    }

    private fun handleBattery(): String {
        val ctx = context ?: return formatBatteryJson(level = -1, charging = false, temperatureC = 0.0, voltageMv = 0)
        return runCatching {
            val intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val rawLevel = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            val level = if (rawLevel >= 0 && scale > 0) ((rawLevel * 100) / scale).coerceIn(0, 100) else -1
            val status = intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
            val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
            val tempTenths = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
            val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
            formatBatteryJson(
                level = level,
                charging = charging,
                temperatureC = tempTenths / 10.0,
                voltageMv = voltageMv,
            )
        }.getOrElse {
            Timber.w(it, "DeviceBridge battery query failed")
            formatBatteryJson(level = -1, charging = false, temperatureC = 0.0, voltageMv = 0)
        }
    }

    @Suppress("DEPRECATION")
    private fun handleScreenSize(): String {
        val ctx = context ?: return formatScreenSizeJson(0, 0, 1f, 160)
        return runCatching {
            val dm = ctx.resources.displayMetrics
            val wm = ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            val (w, h) = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && wm != null) {
                val bounds = wm.maximumWindowMetrics.bounds
                bounds.width() to bounds.height()
            } else if (wm != null) {
                val real = DisplayMetrics()
                wm.defaultDisplay?.getRealMetrics(real)
                if (real.widthPixels > 0 && real.heightPixels > 0) {
                    real.widthPixels to real.heightPixels
                } else {
                    dm.widthPixels to dm.heightPixels
                }
            } else {
                dm.widthPixels to dm.heightPixels
            }
            formatScreenSizeJson(w, h, dm.density, dm.densityDpi)
        }.getOrElse {
            Timber.w(it, "DeviceBridge screen_size query failed")
            formatScreenSizeJson(0, 0, 1f, 160)
        }
    }

    @Suppress("DEPRECATION")
    private fun handleVibrate(durationArg: String?, amplitudeArg: String?): String {
        val ctx = context ?: return """{"ok":false}"""
        val durationMs = normalizeVibrateDuration(durationArg?.toLongOrNull())
        val amplitude = normalizeAmplitude(amplitudeArg?.toIntOrNull())
        val ok = runCatching {
            val vibrator: Vibrator? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager
                vm?.defaultVibrator
            } else {
                ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
            if (vibrator == null || !vibrator.hasVibrator()) return@runCatching false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val amp = amplitude ?: VibrationEffect.DEFAULT_AMPLITUDE
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amp))
            } else {
                vibrator.vibrate(durationMs)
            }
            true
        }.getOrElse {
            Timber.w(it, "DeviceBridge vibrate failed")
            false
        }
        return """{"ok":$ok}"""
    }

    private fun handleInfo(): String {
        val abi = Build.SUPPORTED_ABIS?.firstOrNull().orEmpty()
        return formatDeviceInfoJson(
            model = Build.MODEL.orEmpty(),
            brand = Build.BRAND.orEmpty(),
            manufacturer = Build.MANUFACTURER.orEmpty(),
            sdkInt = Build.VERSION.SDK_INT,
            release = Build.VERSION.RELEASE.orEmpty(),
            abi = abi,
        )
    }

    private fun handleScreenState(): String {
        val state = systemAdapter?.getScreenState()
            ?: return """{"ok":false,"error":"screen state unavailable"}"""
        return formatScreenStateJson(state)
    }

    private fun handleGetVolume(streamArg: String?): String {
        val streamName = normalizeAudioStreamName(streamArg)
        val state = systemAdapter?.getVolume(streamName)
            ?: return """{"ok":false,"error":"audio manager unavailable"}"""
        return formatVolumeJson(state)
    }

    private fun handleSetVolume(valueArg: String?, streamArg: String?): String {
        val adapter = systemAdapter ?: return """{"ok":false,"error":"audio manager unavailable"}"""
        val streamName = normalizeAudioStreamName(streamArg)
        val current = adapter.getVolume(streamName)
            ?: return """{"ok":false,"error":"audio manager unavailable"}"""
        val raw = valueArg?.trim().orEmpty()
        if (raw.isEmpty()) {
            return """{"ok":false,"error":"volume value required"}"""
        }
        val targetLevel = parseVolumeLevel(raw, current.max)
            ?: return """{"ok":false,"error":${escapeJson("invalid volume value: $raw")}}"""
        val updated = adapter.setVolume(streamName, targetLevel)
            ?: return """{"ok":false,"error":"failed to set volume"}"""
        return formatVolumeJson(updated.second, previousVolume = updated.first)
    }

    private fun handleGetBrightness(): String {
        val state = systemAdapter?.getBrightness()
            ?: return """{"ok":false,"error":"brightness unavailable"}"""
        return formatBrightnessJson(state)
    }

    private fun handleSetBrightness(valueArg: String?, modeArg: String?): String {
        val adapter = systemAdapter ?: return """{"ok":false,"error":"brightness unavailable"}"""
        if (!adapter.canWriteSettings()) {
            return """{"ok":false,"error":"WRITE_SETTINGS permission required"}"""
        }
        val rawValue = valueArg?.trim().orEmpty()
        val rawMode = modeArg?.trim().orEmpty()
        val autoFlag: Boolean? = when {
            rawValue.equals("auto", ignoreCase = true) || rawMode.equals("auto", ignoreCase = true) -> true
            rawValue.equals("manual", ignoreCase = true) || rawMode.equals("manual", ignoreCase = true) -> false
            rawValue.isNotEmpty() -> false
            else -> null
        }
        val level: Int? = if (
            rawValue.isEmpty() ||
            rawValue.equals("auto", ignoreCase = true) ||
            rawValue.equals("manual", ignoreCase = true)
        ) {
            null
        } else {
            parseBrightnessLevel(rawValue)
                ?: return """{"ok":false,"error":${escapeJson("invalid brightness value: $rawValue")}}"""
        }
        if (level == null && autoFlag == null) {
            return """{"ok":false,"error":"brightness value or mode required"}"""
        }
        val result = adapter.setBrightness(level = level, auto = autoFlag)
            ?: return """{"ok":false,"error":"failed to set brightness"}"""
        return formatBrightnessJson(result.second, previousBrightness = result.first.brightness)
    }

    private fun handleNetwork(): String {
        val state = systemAdapter?.getNetworkState()
            ?: return """{"ok":false,"connected":false,"type":"none","metered":false,"validated":false,"error":"connectivity unavailable"}"""
        return formatNetworkJson(state)
    }

    private fun handlePlayTone(arg1: String?, arg2: String?): String {
        val adapter = systemAdapter ?: return """{"ok":false,"error":"tone generator unavailable"}"""
        // 支持两种传参习惯：(preset, "durationMs,volume") 或 (durationMs, preset/volume)
        val first = arg1?.trim().orEmpty()
        val second = arg2?.trim().orEmpty()
        val durationFirst = first.toIntOrNull()
        val toneType: Int
        val durationMs: Int
        val volumePercent: Int
        if (durationFirst != null && durationFirst >= MIN_TONE_MS) {
            durationMs = normalizeToneDuration(durationFirst)
            val secondNum = second.toIntOrNull()
            if (secondNum != null) {
                toneType = DEFAULT_TONE_TYPE
                volumePercent = normalizeToneVolume(secondNum)
            } else {
                toneType = resolveTonePreset(second)
                volumePercent = DEFAULT_TONE_VOLUME
            }
        } else {
            toneType = resolveTonePreset(first)
            val parts = second.split(',', ':', ';').map { it.trim() }.filter { it.isNotEmpty() }
            durationMs = normalizeToneDuration(parts.getOrNull(0)?.toIntOrNull())
            volumePercent = normalizeToneVolume(parts.getOrNull(1)?.toIntOrNull())
        }
        val ok = adapter.playTone(toneType = toneType, durationMs = durationMs, volumePercent = volumePercent)
        return """{"ok":$ok,"tone":$toneType,"duration_ms":$durationMs,"volume":$volumePercent}"""
    }

    private fun handleStopTone(): String {
        val ok = systemAdapter?.stopTone() ?: false
        return """{"ok":$ok}"""
    }

    private fun <T> runOnMainSync(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching(block)
                .onFailure { Timber.w(it, "DeviceBridge main-thread task failed") }
                .getOrNull()
        }
        val ref = AtomicReference<T?>(null)
        val latch = CountDownLatch(1)
        Handler(Looper.getMainLooper()).post {
            try {
                ref.set(block())
            } catch (t: Throwable) {
                Timber.w(t, "DeviceBridge main-thread task failed")
            } finally {
                latch.countDown()
            }
        }
        try {
            if (!latch.await(1500, TimeUnit.MILLISECONDS)) {
                Timber.w("DeviceBridge main-thread task timed out after 1500ms")
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return ref.get()
    }

    companion object {
        const val DEFAULT_VIBRATE_MS = 100L
        const val MIN_VIBRATE_MS = 10L
        const val MAX_VIBRATE_MS = 10_000L

        const val DEFAULT_TONE_MS = 200
        const val MIN_TONE_MS = 50
        const val MAX_TONE_MS = 5_000
        const val DEFAULT_TONE_VOLUME = 80
        const val DEFAULT_TONE_TYPE = ToneGenerator.TONE_PROP_BEEP

        internal fun normalizeVibrateDuration(ms: Long?): Long =
            (ms ?: DEFAULT_VIBRATE_MS).coerceIn(MIN_VIBRATE_MS, MAX_VIBRATE_MS)

        internal fun normalizeAmplitude(amp: Int?): Int? {
            if (amp == null || amp <= 0) return null
            return amp.coerceIn(1, 255)
        }

        internal fun normalizeAudioStreamName(raw: String?): String = when (raw?.trim()?.lowercase(Locale.US)) {
            "ring", "ringtone" -> "ring"
            "alarm" -> "alarm"
            "notification", "notify" -> "notification"
            "voice", "call", "voice_call" -> "voice"
            "system" -> "system"
            else -> "music"
        }

        internal fun parseVolumeLevel(raw: String, maxLevel: Int): Int? {
            if (maxLevel <= 0) return 0
            val trimmed = raw.trim()
            if (trimmed.endsWith("%")) {
                val pct = trimmed.dropLast(1).trim().toDoubleOrNull() ?: return null
                if (!pct.isFinite()) return null
                return ((pct.coerceIn(0.0, 100.0) / 100.0) * maxLevel).roundToInt().coerceIn(0, maxLevel)
            }
            val num = trimmed.toIntOrNull() ?: return null
            return num.coerceIn(0, maxLevel)
        }

        internal fun parseBrightnessLevel(raw: String): Int? {
            val trimmed = raw.trim()
            if (trimmed.endsWith("%")) {
                val pct = trimmed.dropLast(1).trim().toDoubleOrNull() ?: return null
                if (!pct.isFinite()) return null
                return ((pct.coerceIn(0.0, 100.0) / 100.0) * 255.0).roundToInt().coerceIn(0, 255)
            }
            val num = trimmed.toIntOrNull() ?: return null
            return num.coerceIn(0, 255)
        }

        internal fun normalizeToneDuration(ms: Int?): Int =
            (ms ?: DEFAULT_TONE_MS).coerceIn(MIN_TONE_MS, MAX_TONE_MS)

        internal fun normalizeToneVolume(vol: Int?): Int =
            (vol ?: DEFAULT_TONE_VOLUME).coerceIn(0, 100)

        internal fun resolveTonePreset(raw: String?): Int {
            val key = raw?.trim()?.lowercase(Locale.US).orEmpty()
            key.toIntOrNull()?.let { id ->
                if (id in 0..99) return id
            }
            return when (key) {
                "ack", "success", "ok" -> ToneGenerator.TONE_PROP_ACK
                "nack", "error", "fail" -> ToneGenerator.TONE_PROP_NACK
                "alert", "warn", "warning" -> ToneGenerator.TONE_CDMA_ALERT_CALL_GUARD
                "beep2", "double" -> ToneGenerator.TONE_PROP_BEEP2
                "ding", "prompt" -> ToneGenerator.TONE_PROP_PROMPT
                else -> DEFAULT_TONE_TYPE
            }
        }

        internal fun formatBatteryJson(
            level: Int,
            charging: Boolean,
            temperatureC: Double,
            voltageMv: Int,
        ): String =
            """{"ok":true,"level":$level,"charging":$charging,"temperature":${"%.1f".format(Locale.US, temperatureC)},"voltage_mv":$voltageMv}"""

        internal fun formatScreenSizeJson(
            width: Int,
            height: Int,
            density: Float,
            dpi: Int,
        ): String =
            """{"ok":true,"width":$width,"height":$height,"density":${"%.2f".format(Locale.US, density)},"dpi":$dpi}"""

        internal fun formatDeviceInfoJson(
            model: String,
            brand: String,
            manufacturer: String,
            sdkInt: Int,
            release: String,
            abi: String,
        ): String =
            """{"ok":true,"model":${escapeJson(model)},"brand":${escapeJson(brand)},"manufacturer":${escapeJson(manufacturer)},"sdk_int":$sdkInt,"release":${escapeJson(release)},"abi":${escapeJson(abi)}}"""

        internal fun formatScreenStateJson(state: DeviceScreenState): String =
            """{"ok":true,"screen_on":${state.screenOn},"locked":${state.locked},"device_locked":${state.deviceLocked}}"""

        internal fun formatVolumeJson(state: DeviceVolumeState, previousVolume: Int? = null): String {
            val prevPart = if (previousVolume != null) ""","previous_volume":$previousVolume""" else ""
            return """{"ok":true,"stream":${escapeJson(state.stream)},"volume":${state.volume},"max":${state.max},"percent":${state.percent},"muted":${state.muted}$prevPart}"""
        }

        internal fun formatBrightnessJson(state: DeviceBrightnessState, previousBrightness: Int? = null): String {
            val prevPart = if (previousBrightness != null) ""","previous_brightness":$previousBrightness""" else ""
            return """{"ok":true,"brightness":${state.brightness},"percent":${state.percent},"auto":${state.auto}$prevPart}"""
        }

        internal fun formatNetworkJson(state: DeviceNetworkState): String =
            """{"ok":true,"connected":${state.connected},"type":${escapeJson(state.type)},"metered":${state.metered},"validated":${state.validated}}"""

        internal fun escapeJson(value: String): String = ScriptKvStore.escapeJsonString(value)
    }
}

/** 基于 Android 系统服务的默认设备适配器实现。 */
internal class AndroidDeviceSystemAdapter(
    private val context: Context,
) : DeviceSystemAdapter {
    private val activeToneGenerator = AtomicReference<ToneGenerator?>(null)

    override fun getScreenState(): DeviceScreenState? = runCatching {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val km = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val screenOn = pm?.isInteractive ?: true
        val locked = km?.isKeyguardLocked ?: false
        val deviceLocked = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            km?.isDeviceLocked ?: locked
        } else {
            locked
        }
        DeviceScreenState(screenOn = screenOn, locked = locked, deviceLocked = deviceLocked)
    }.onFailure { Timber.w(it, "AndroidDeviceSystemAdapter getScreenState failed") }.getOrNull()

    override fun getVolume(streamName: String): DeviceVolumeState? = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        val streamType = mapStreamType(streamName)
        val vol = am.getStreamVolume(streamType)
        val max = am.getStreamMaxVolume(streamType)
        val muted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            am.isStreamMute(streamType)
        } else {
            vol == 0
        }
        DeviceVolumeState(stream = streamName, volume = vol, max = max, muted = muted)
    }.onFailure { Timber.w(it, "AndroidDeviceSystemAdapter getVolume failed") }.getOrNull()

    override fun setVolume(streamName: String, level: Int): Pair<Int, DeviceVolumeState>? = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        val streamType = mapStreamType(streamName)
        val prev = am.getStreamVolume(streamType)
        val max = am.getStreamMaxVolume(streamType)
        val clamped = level.coerceIn(0, max)
        am.setStreamVolume(streamType, clamped, 0)
        val updated = getVolume(streamName) ?: DeviceVolumeState(streamName, clamped, max, clamped == 0)
        prev to updated
    }.onFailure { Timber.w(it, "AndroidDeviceSystemAdapter setVolume failed") }.getOrNull()

    override fun getBrightness(): DeviceBrightnessState? = runCatching {
        val cr = context.contentResolver
        val brightness = Settings.System.getInt(cr, Settings.System.SCREEN_BRIGHTNESS, 128).coerceIn(0, 255)
        val mode = Settings.System.getInt(
            cr,
            Settings.System.SCREEN_BRIGHTNESS_MODE,
            Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL,
        )
        DeviceBrightnessState(
            brightness = brightness,
            auto = mode == Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC,
        )
    }.onFailure { Timber.w(it, "AndroidDeviceSystemAdapter getBrightness failed") }.getOrNull()

    override fun canWriteSettings(): Boolean = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
        runCatching { Settings.System.canWrite(context) }.getOrDefault(false)
    } else {
        true
    }

    override fun setBrightness(level: Int?, auto: Boolean?): Pair<DeviceBrightnessState, DeviceBrightnessState>? =
        runCatching {
            val prev = getBrightness() ?: DeviceBrightnessState(brightness = 128, auto = false)
            val cr = context.contentResolver
            if (auto != null) {
                val mode = if (auto) {
                    Settings.System.SCREEN_BRIGHTNESS_MODE_AUTOMATIC
                } else {
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL
                }
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS_MODE, mode)
            }
            if (level != null) {
                Settings.System.putInt(cr, Settings.System.SCREEN_BRIGHTNESS, level.coerceIn(0, 255))
            }
            val next = getBrightness() ?: DeviceBrightnessState(
                brightness = level?.coerceIn(0, 255) ?: prev.brightness,
                auto = auto ?: prev.auto,
            )
            prev to next
        }.onFailure { Timber.w(it, "AndroidDeviceSystemAdapter setBrightness failed") }.getOrNull()

    @Suppress("DEPRECATION")
    override fun getNetworkState(): DeviceNetworkState? = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return null
        val metered = cm.isActiveNetworkMetered
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val net = cm.activeNetwork
            val caps = net?.let { cm.getNetworkCapabilities(it) }
            if (caps == null) {
                return@runCatching DeviceNetworkState(
                    connected = false,
                    type = "none",
                    metered = false,
                    validated = false,
                )
            }
            val type = when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_BLUETOOTH) -> "bluetooth"
                else -> "other"
            }
            val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
            val connected = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            DeviceNetworkState(connected = connected, type = type, metered = metered, validated = validated)
        } else {
            val info = cm.activeNetworkInfo
            val connected = info?.isConnected == true
            val type = when (info?.type) {
                ConnectivityManager.TYPE_WIFI -> "wifi"
                ConnectivityManager.TYPE_MOBILE -> "cellular"
                ConnectivityManager.TYPE_ETHERNET -> "ethernet"
                ConnectivityManager.TYPE_VPN -> "vpn"
                else -> if (connected) "other" else "none"
            }
            DeviceNetworkState(connected = connected, type = type, metered = metered, validated = connected)
        }
    }.onFailure { Timber.w(it, "AndroidDeviceSystemAdapter getNetworkState failed") }.getOrNull()

    override fun playTone(toneType: Int, durationMs: Int, volumePercent: Int): Boolean = runCatching {
        val tg = ToneGenerator(AudioManager.STREAM_NOTIFICATION, volumePercent.coerceIn(0, 100))
        val prev = activeToneGenerator.getAndSet(tg)
        if (prev != null) {
            releaseToneSafely(prev)
        }
        val started = runCatching { tg.startTone(toneType, durationMs) }
            .onFailure { Timber.w(it, "AndroidDeviceSystemAdapter startTone failed") }
            .getOrDefault(false)
        if (!started && activeToneGenerator.compareAndSet(tg, null)) {
            releaseToneSafely(tg)
        }
        started
    }.onFailure { Timber.w(it, "AndroidDeviceSystemAdapter playTone failed") }.getOrDefault(false)

    override fun stopTone(): Boolean {
        val prev = activeToneGenerator.getAndSet(null) ?: return true
        return releaseToneSafely(prev)
    }

    private fun releaseToneSafely(tg: ToneGenerator): Boolean = runCatching {
        tg.stopTone()
        tg.release()
        true
    }.onFailure { Timber.w(it, "AndroidDeviceSystemAdapter releaseTone failed") }.getOrDefault(false)

    private fun mapStreamType(streamName: String): Int = when (streamName) {
        "ring" -> AudioManager.STREAM_RING
        "alarm" -> AudioManager.STREAM_ALARM
        "notification" -> AudioManager.STREAM_NOTIFICATION
        "voice" -> AudioManager.STREAM_VOICE_CALL
        "system" -> AudioManager.STREAM_SYSTEM
        else -> AudioManager.STREAM_MUSIC
    }
}
