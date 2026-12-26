package com.xaxaxax.moonclicker.backend

import java.nio.ByteBuffer
import timber.log.Timber
import java.nio.ByteOrder

/**
 * Android `screencap` 原始帧支持的常见像素格式常量（对应 `PixelFormat.h`）。
 */
enum class RawPixelFormat(val androidFormatCode: Int, val bytesPerPixel: Int) {
    RGBA_8888(1, 4),
    RGBX_8888(2, 4),
    RGB_565(4, 2),
    BGRA_8888(5, 4);

    companion object {
        fun fromCode(code: Int): RawPixelFormat? = entries.firstOrNull { it.androidFormatCode == code }
    }
}

/**
 * `screencap` 原始帧二进制头部元数据。
 *
 * - Android 8+（API 26+）：16 字节头（width, height, format, colorspace，均为 little-endian uint32）
 * - Android 5~7（API 21~25）：12 字节头（width, height, format，均为 little-endian uint32）
 */
data class RawScreencapHeader(
    val width: Int,
    val height: Int,
    val format: RawPixelFormat,
    val headerSizeBytes: Int,
    val colorSpace: Int,
    val payloadBytes: Int,
)

/**
 * 解码后的标准 `RGBA_8888` 像素帧，可直接交给 `Bitmap.copyPixelsFromBuffer(rgbaBuffer)`。
 */
data class RawScreencapFrame(
    val header: RawScreencapHeader,
    val rgbaBuffer: ByteBuffer,
)

/**
 * 纯 JVM 可测的 Root `screencap` 原始帧零拷贝解析与像素归一化解码器。
 */
object RootRawScreencapDecoder {
    private const val HEADER_V1_BYTES = 12
    private const val HEADER_V2_BYTES = 16
    private const val MAX_DIMENSION = 16_384
    private const val MAX_PAYLOAD_BYTES = 64L * 1024L * 1024L

    /**
     * 解析并严格校验 `screencap` 原始字节流头部；若字节流截断、格式不支持或尺寸非法则返回 null。
     */
    fun parseHeader(bytes: ByteArray): RawScreencapHeader? {
        if (bytes.size < HEADER_V1_BYTES) return null
        val headerBuf = ByteBuffer.wrap(bytes, 0, minOf(bytes.size, HEADER_V2_BYTES))
            .order(ByteOrder.LITTLE_ENDIAN)
        val width = headerBuf.int
        val height = headerBuf.int
        val formatCode = headerBuf.int
        if (width !in 1..MAX_DIMENSION || height !in 1..MAX_DIMENSION) return null
        val format = RawPixelFormat.fromCode(formatCode) ?: return null

        val pixelCount = width.toLong() * height.toLong()
        val expectedPayload = pixelCount * format.bytesPerPixel.toLong()
        val decodedRgbaBytes = pixelCount * 4L
        if (expectedPayload <= 0L || expectedPayload > MAX_PAYLOAD_BYTES || decodedRgbaBytes <= 0L || decodedRgbaBytes > MAX_PAYLOAD_BYTES) {
            return null
        }

        val totalSize = bytes.size.toLong()
        return when {
            totalSize == HEADER_V2_BYTES + expectedPayload -> RawScreencapHeader(
                width = width,
                height = height,
                format = format,
                headerSizeBytes = HEADER_V2_BYTES,
                colorSpace = headerBuf.int,
                payloadBytes = expectedPayload.toInt(),
            )
            totalSize == HEADER_V1_BYTES + expectedPayload -> RawScreencapHeader(
                width = width,
                height = height,
                format = format,
                headerSizeBytes = HEADER_V1_BYTES,
                colorSpace = 0,
                payloadBytes = expectedPayload.toInt(),
            )
            else -> null
        }
    }

    /**
     * 将 `screencap` 原始输出转换为 `ARGB_8888` Bitmap 可直接加载的 `RGBA_8888` 缓冲区。
     *
     * - `RGBA_8888`：零拷贝切片包装（直接复用原始字节数组，无额外像素拷贝）；
     * - `RGBX_8888`：归一化 Alpha 通道为 `0xFF`；
     * - `BGRA_8888`：交换 R/B 通道为标准 `RGBA_8888`；
     * - `RGB_565`：展开 16-bit 像素为 32-bit `RGBA_8888`。
     */
    fun decodeToRgba(bytes: ByteArray): RawScreencapFrame? {
        val header = parseHeader(bytes) ?: return null
        val offset = header.headerSizeBytes
        val payloadLen = header.payloadBytes
        val pixelCount = header.width * header.height

        val rgbaBuffer: ByteBuffer = when (header.format) {
            RawPixelFormat.RGBA_8888 -> {
                ByteBuffer.wrap(bytes, offset, payloadLen).slice()
            }
            RawPixelFormat.RGBX_8888 -> {
                val out = ByteArray(payloadLen)
                System.arraycopy(bytes, offset, out, 0, payloadLen)
                var i = 3
                while (i < payloadLen) {
                    out[i] = 0xFF.toByte()
                    i += 4
                }
                ByteBuffer.wrap(out)
            }
            RawPixelFormat.BGRA_8888 -> {
                val out = ByteArray(payloadLen)
                var i = 0
                while (i < payloadLen) {
                    val src = offset + i
                    out[i] = bytes[src + 2]     // R
                    out[i + 1] = bytes[src + 1] // G
                    out[i + 2] = bytes[src]     // B
                    out[i + 3] = bytes[src + 3] // A
                    i += 4
                }
                ByteBuffer.wrap(out)
            }
            RawPixelFormat.RGB_565 -> {
                val out = ByteArray(pixelCount * 4)
                var src = offset
                var dst = 0
                repeat(pixelCount) {
                    val lo = bytes[src].toInt() and 0xFF
                    val hi = bytes[src + 1].toInt() and 0xFF
                    val px = lo or (hi shl 8)
                    val r5 = (px ushr 11) and 0x1F
                    val g6 = (px ushr 5) and 0x3F
                    val b5 = px and 0x1F
                    out[dst] = ((r5 shl 3) or (r5 ushr 2)).toByte()
                    out[dst + 1] = ((g6 shl 2) or (g6 ushr 4)).toByte()
                    out[dst + 2] = ((b5 shl 3) or (b5 ushr 2)).toByte()
                    out[dst + 3] = 0xFF.toByte()
                    src += 2
                    dst += 4
                }
                ByteBuffer.wrap(out)
            }
        }
        return RawScreencapFrame(header = header, rgbaBuffer = rgbaBuffer)
    }
}

enum class ScreencapMode {
    NONE,
    RAW,
    PNG,
}

data class RootScreencapStats(
    val rawAttempts: Long,
    val rawSuccesses: Long,
    val pngFallbacks: Long,
    val pngSuccesses: Long,
    val consecutiveRawFailures: Int,
    val circuitOpen: Boolean,
    val lastMode: ScreencapMode,
    val lastCaptureMs: Long,
    val avgRawMs: Long,
    val avgPngMs: Long,
)

/**
 * Root 截屏双通道调度器（原始帧优先 + 熔断降级 PNG + 周期探活恢复）。
 *
 * - 默认优先执行原始帧直读（跳过 PNG 压缩/解压）；
 * - 单次原始帧失败时当帧立即无缝回退 `screencap -p`，不丢帧；
 * - 连续失败达到 [maxConsecutiveRawFailures] 后打开熔断器，后续 [probeIntervalFrames] 帧直走 PNG，
 *   到期自动探活一次原始帧并在成功后恢复，避免不兼容 ROM 每帧白白重试。
 */
class RootScreencapEngine<T : Any>(
    private val captureRawFrame: () -> T?,
    private val capturePngFrame: () -> T?,
    maxConsecutiveRawFailures: Int = 3,
    probeIntervalFrames: Int = 20,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onModeTransition: ((from: ScreencapMode, to: ScreencapMode, reason: String) -> Unit)? = null,
) {
    private val safeMaxConsecutiveRawFailures: Int = maxConsecutiveRawFailures.coerceAtLeast(1)
    private val safeProbeIntervalFrames: Int = probeIntervalFrames.coerceAtLeast(1)
    private val lock = Any()
    private var rawAttempts: Long = 0L
    private var rawSuccesses: Long = 0L
    private var rawTotalMs: Long = 0L
    private var pngFallbacks: Long = 0L
    private var pngSuccesses: Long = 0L
    private var pngTotalMs: Long = 0L
    private var consecutiveRawFailures: Int = 0
    private var circuitOpen: Boolean = false
    private var pngFramesSinceCircuitOpen: Int = 0
    private var lastMode: ScreencapMode = ScreencapMode.NONE
    private var lastCaptureMs: Long = 0L

    fun capture(): T? {
        val tryRaw: Boolean
        synchronized(lock) {
            tryRaw = if (!circuitOpen) {
                true
            } else if (pngFramesSinceCircuitOpen >= safeProbeIntervalFrames) {
                pngFramesSinceCircuitOpen = 0
                true
            } else {
                pngFramesSinceCircuitOpen++
                false
            }
        }

        if (tryRaw) {
            val t0 = clockMs()
            val rawFrame = runCatching { captureRawFrame() }
                .onFailure { Timber.w(it, "RootScreencapEngine captureRawFrame threw unexpectedly") }
                .getOrNull()
            val elapsed = (clockMs() - t0).coerceAtLeast(0L)
            if (rawFrame != null) {
                var transition: Triple<ScreencapMode, ScreencapMode, String>? = null
                synchronized(lock) {
                    rawAttempts++
                    rawSuccesses++
                    rawTotalMs += elapsed
                    val wasCircuitOpen = circuitOpen
                    val prevMode = lastMode
                    consecutiveRawFailures = 0
                    circuitOpen = false
                    pngFramesSinceCircuitOpen = 0
                    lastMode = ScreencapMode.RAW
                    lastCaptureMs = elapsed
                    if (wasCircuitOpen || prevMode == ScreencapMode.PNG) {
                        transition = Triple(prevMode, ScreencapMode.RAW, "raw screencap recovered (${elapsed}ms)")
                    }
                }
                transition?.let { (from, to, reason) ->
                    runCatching { onModeTransition?.invoke(from, to, reason) }
                        .onFailure { Timber.w(it, "RootScreencapEngine onModeTransition callback failed") }
                }
                return rawFrame
            }

            // 原始帧失败：更新连续失败计数并在达到阈值时开启熔断
            synchronized(lock) {
                rawAttempts++
                consecutiveRawFailures++
                if (!circuitOpen && consecutiveRawFailures >= safeMaxConsecutiveRawFailures) {
                    circuitOpen = true
                    pngFramesSinceCircuitOpen = 0
                }
            }
        }

        // 当帧无缝降级到 PNG 截屏
        val t1 = clockMs()
        val pngFrame = runCatching { capturePngFrame() }
            .onFailure { Timber.w(it, "RootScreencapEngine capturePngFrame threw unexpectedly") }
            .getOrNull()
        val elapsedPng = (clockMs() - t1).coerceAtLeast(0L)
        var transition: Triple<ScreencapMode, ScreencapMode, String>? = null
        synchronized(lock) {
            pngFallbacks++
            if (pngFrame != null) {
                pngSuccesses++
                pngTotalMs += elapsedPng
                val prevMode = lastMode
                lastMode = ScreencapMode.PNG
                lastCaptureMs = elapsedPng
                if (prevMode != ScreencapMode.PNG) {
                    val reason = if (circuitOpen) {
                        "raw screencap circuit opened after $consecutiveRawFailures failures; fallback to PNG (${elapsedPng}ms)"
                    } else {
                        "raw screencap failed; fallback to PNG (${elapsedPng}ms)"
                    }
                    transition = Triple(prevMode, ScreencapMode.PNG, reason)
                }
            }
        }
        transition?.let { (from, to, reason) ->
            runCatching { onModeTransition?.invoke(from, to, reason) }
                .onFailure { Timber.w(it, "RootScreencapEngine onModeTransition callback failed") }
        }
        return pngFrame
    }

    fun stats(): RootScreencapStats = synchronized(lock) {
        RootScreencapStats(
            rawAttempts = rawAttempts,
            rawSuccesses = rawSuccesses,
            pngFallbacks = pngFallbacks,
            pngSuccesses = pngSuccesses,
            consecutiveRawFailures = consecutiveRawFailures,
            circuitOpen = circuitOpen,
            lastMode = lastMode,
            lastCaptureMs = lastCaptureMs,
            avgRawMs = if (rawSuccesses > 0L) rawTotalMs / rawSuccesses else 0L,
            avgPngMs = if (pngSuccesses > 0L) pngTotalMs / pngSuccesses else 0L,
        )
    }

    /** 对称复位运行态统计与熔断器（服务销毁/重启时调用）。 */
    fun reset() = synchronized(lock) {
        rawAttempts = 0L
        rawSuccesses = 0L
        rawTotalMs = 0L
        pngFallbacks = 0L
        pngSuccesses = 0L
        pngTotalMs = 0L
        consecutiveRawFailures = 0
        circuitOpen = false
        pngFramesSinceCircuitOpen = 0
        lastMode = ScreencapMode.NONE
        lastCaptureMs = 0L
    }
}
