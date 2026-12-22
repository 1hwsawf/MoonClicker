package com.xaxaxax.moonclicker.script

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.DisplayMetrics
import android.view.WindowManager
import timber.log.Timber
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 面向 Lua `device.*` 扩展 API 的设备能力桥接：
 * 支持系统剪贴板读写、电池状态查询、物理屏幕尺寸/DPI、自定义震动与设备基础信息。
 * 剪贴板读写自动切回主线程执行，避免后台 Lua 线程调用 ClipboardManager 缺少 Looper 崩溃。
 */
internal class DeviceBridge(
    private val context: Context?,
) {
    fun dispatch(action: String, arg1: String?, arg2: String?): ByteArray {
        val resp = when (action) {
            "get_clipboard" -> handleGetClipboard()
            "set_clipboard" -> handleSetClipboard(arg1.orEmpty())
            "battery" -> handleBattery()
            "screen_size" -> handleScreenSize()
            "vibrate" -> handleVibrate(arg1, arg2)
            "info" -> handleInfo()
            else -> """{"ok":false,"error":${escapeJson("unknown device action: $action")}}"""
        }
        return resp.toByteArray(Charsets.UTF_8)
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

    private fun <T> runOnMainSync(block: () -> T): T? {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return runCatching(block).getOrNull()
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
        latch.await(1500, TimeUnit.MILLISECONDS)
        return ref.get()
    }

    companion object {
        const val DEFAULT_VIBRATE_MS = 100L
        const val MIN_VIBRATE_MS = 10L
        const val MAX_VIBRATE_MS = 10_000L

        internal fun normalizeVibrateDuration(ms: Long?): Long =
            (ms ?: DEFAULT_VIBRATE_MS).coerceIn(MIN_VIBRATE_MS, MAX_VIBRATE_MS)

        internal fun normalizeAmplitude(amp: Int?): Int? {
            if (amp == null || amp <= 0) return null
            return amp.coerceIn(1, 255)
        }

        internal fun formatBatteryJson(
            level: Int,
            charging: Boolean,
            temperatureC: Double,
            voltageMv: Int,
        ): String =
            """{"ok":true,"level":$level,"charging":$charging,"temperature":${"%.1f".format(java.util.Locale.US, temperatureC)},"voltage_mv":$voltageMv}"""

        internal fun formatScreenSizeJson(
            width: Int,
            height: Int,
            density: Float,
            dpi: Int,
        ): String =
            """{"ok":true,"width":$width,"height":$height,"density":${"%.2f".format(java.util.Locale.US, density)},"dpi":$dpi}"""

        internal fun formatDeviceInfoJson(
            model: String,
            brand: String,
            manufacturer: String,
            sdkInt: Int,
            release: String,
            abi: String,
        ): String =
            """{"ok":true,"model":${escapeJson(model)},"brand":${escapeJson(brand)},"manufacturer":${escapeJson(manufacturer)},"sdk_int":$sdkInt,"release":${escapeJson(release)},"abi":${escapeJson(abi)}}"""

        internal fun escapeJson(value: String): String = ScriptKvStore.escapeJsonString(value)
    }
}
