package com.xaxaxax.moonclicker.vision

import android.graphics.BitmapFactory
import com.xaxaxax.moonclicker.script.TemplateRoi
import java.io.ByteArrayInputStream
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

data class DecodedRgbImage(
    val width: Int,
    val height: Int,
    val argb: IntArray,
) {
    fun rgbAt(x: Int, y: Int): ParsedRgb {
        val px = argb[y * width + x]
        return ParsedRgb(
            r = (px ushr 16) and 0xFF,
            g = (px ushr 8) and 0xFF,
            b = px and 0xFF,
        )
    }
}

data class VerifiedColorSample(
    val dx: Int,
    val dy: Int,
    val expectedHex: String,
    val actualHex: String,
    val delta: Int,
    val matched: Boolean,
)

data class MultiColorVerifyResult(
    val found: Boolean,
    val matchedX: Int?,
    val matchedY: Int?,
    val imageWidth: Int,
    val imageHeight: Int,
    val logicalWidth: Int,
    val logicalHeight: Int,
    val maxChannelDelta: Int,
    val samples: List<VerifiedColorSample>,
    val elapsedMs: Long,
    val luaSnippet: String,
)

/**
 * 远程在线多点找色验证器（M7-4）：
 * - 100% 复用 [ColorSyntaxHelper] 语法解析，与 Native `color.find(...)` 规则一致。
 * - 支持 Android [BitmapFactory] 与 JVM `javax.imageio.ImageIO` 双路径真 PNG 解码。
 * - 支持逻辑坐标缩放映射、ROI 区域限定、偏色 `#RRGGBB-#DRDGDB` 与单点容差。
 */
object MultiColorVerifier {

    const val MAX_PNG_BYTES: Int = 32 * 1024 * 1024
    const val MAX_IMAGE_DIMENSION: Int = 16_384
    const val MAX_DECODED_PIXELS: Long = 16_777_216L

    fun verifyPng(
        pngBytes: ByteArray,
        firstColorRaw: String,
        offsetsRaw: String? = null,
        tolerance: Int = 16,
        logicalWidth: Int? = null,
        logicalHeight: Int? = null,
        roi: TemplateRoi? = null,
    ): Result<MultiColorVerifyResult> {
        if (pngBytes.isEmpty()) {
            return Result.failure(IllegalArgumentException("PNG image bytes are empty"))
        }
        if (pngBytes.size > MAX_PNG_BYTES) {
            return Result.failure(IllegalArgumentException("PNG image exceeds max size limit (${MAX_PNG_BYTES} bytes)"))
        }
        val baseSpec = ColorSyntaxHelper.parseColorSpec(firstColorRaw)
            ?: return Result.failure(IllegalArgumentException("Invalid firstColor syntax: $firstColorRaw"))
        val offsetPoints = if (offsetsRaw.isNullOrBlank()) {
            emptyList()
        } else {
            ColorSyntaxHelper.parseOffsetString(offsetsRaw)
                ?: return Result.failure(IllegalArgumentException("Invalid offsets syntax: $offsetsRaw"))
        }
        val safeTol = tolerance.coerceIn(0, 255)
        val decoded = decodePng(pngBytes).getOrElse { return Result.failure(it) }
        val logW = (logicalWidth ?: decoded.width).coerceAtLeast(1)
        val logH = (logicalHeight ?: decoded.height).coerceAtLeast(1)

        val scaleX = decoded.width.toDouble() / logW.toDouble()
        val scaleY = decoded.height.toDouble() / logH.toDouble()

        val (startX, startY, endX, endY) = if (roi != null) {
            if (roi.x < 0 || roi.y < 0 || roi.w <= 0 || roi.h <= 0) {
                return Result.failure(IllegalArgumentException("Invalid ROI: $roi"))
            }
            val px = (roi.x * scaleX).roundToInt().coerceIn(0, decoded.width - 1)
            val py = (roi.y * scaleY).roundToInt().coerceIn(0, decoded.height - 1)
            val ex = ((roi.x + roi.w) * scaleX).roundToInt().coerceIn(px + 1, decoded.width)
            val ey = ((roi.y + roi.h) * scaleY).roundToInt().coerceIn(py + 1, decoded.height)
            intArrayOf(px, py, ex, ey)
        } else {
            intArrayOf(0, 0, decoded.width, decoded.height)
        }

        val scaledOffsets = offsetPoints.map { pt ->
            val sdx = (pt.x * scaleX).roundToInt()
            val sdy = (pt.y * scaleY).roundToInt()
            Triple(pt, sdx, sdy)
        }

        val startNs = System.nanoTime()
        var matchedPxX: Int? = null
        var matchedPxY: Int? = null
        var matchedSamples: List<VerifiedColorSample> = emptyList()
        var matchedMaxDelta = Int.MAX_VALUE

        outer@ for (y in startY until endY) {
            for (x in startX until endX) {
                val baseActual = decoded.rgbAt(x, y)
                val baseDelta = specDelta(baseActual, baseSpec, safeTol)
                if (baseDelta < 0) continue

                var allMatched = true
                var worstDelta = baseDelta
                val pointSamples = ArrayList<VerifiedColorSample>(scaledOffsets.size + 1)
                pointSamples.add(
                    VerifiedColorSample(
                        dx = 0,
                        dy = 0,
                        expectedHex = baseSpec.color.hex0x,
                        actualHex = baseActual.hex0x,
                        delta = baseDelta,
                        matched = true,
                    )
                )

                for ((pt, sdx, sdy) in scaledOffsets) {
                    val tx = x + sdx
                    val ty = y + sdy
                    if (tx !in 0 until decoded.width || ty !in 0 until decoded.height) {
                        allMatched = false
                        break
                    }
                    val actual = decoded.rgbAt(tx, ty)
                    val ptTol = pt.tolerance ?: safeTol
                    val delta = specDelta(actual, pt.spec, ptTol)
                    if (delta < 0) {
                        allMatched = false
                        break
                    }
                    if (delta > worstDelta) worstDelta = delta
                    pointSamples.add(
                        VerifiedColorSample(
                            dx = pt.x,
                            dy = pt.y,
                            expectedHex = pt.spec.color.hex0x,
                            actualHex = actual.hex0x,
                            delta = delta,
                            matched = true,
                        )
                    )
                }

                if (allMatched) {
                    matchedPxX = x
                    matchedPxY = y
                    matchedSamples = pointSamples
                    matchedMaxDelta = worstDelta
                    break@outer
                }
            }
        }

        val elapsed = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
        val logicalMatchX = matchedPxX?.let { (it / scaleX).roundToInt().coerceIn(0, logW - 1) }
        val logicalMatchY = matchedPxY?.let { (it / scaleY).roundToInt().coerceIn(0, logH - 1) }

        val snippet = buildLuaSnippet(firstColorRaw.trim(), offsetsRaw?.trim(), safeTol, roi)
        return Result.success(
            MultiColorVerifyResult(
                found = matchedPxX != null,
                matchedX = logicalMatchX,
                matchedY = logicalMatchY,
                imageWidth = decoded.width,
                imageHeight = decoded.height,
                logicalWidth = logW,
                logicalHeight = logH,
                maxChannelDelta = if (matchedPxX != null) matchedMaxDelta else -1,
                samples = matchedSamples,
                elapsedMs = elapsed,
                luaSnippet = snippet,
            )
        )
    }

    /** 若满足偏色或容差约束，返回最大通道色差（>=0）；否则返回 -1。 */
    private fun specDelta(actual: ParsedRgb, spec: ParsedColorSpec, tolerance: Int): Int {
        val dr = abs(actual.r - spec.color.r)
        val dg = abs(actual.g - spec.color.g)
        val db = abs(actual.b - spec.color.b)
        val bias = spec.bias
        val ok = if (bias != null) {
            dr <= bias.r && dg <= bias.g && db <= bias.b
        } else {
            dr <= tolerance && dg <= tolerance && db <= tolerance
        }
        return if (ok) max(dr, max(dg, db)) else -1
    }

    private fun buildLuaSnippet(
        firstColor: String,
        offsets: String?,
        tolerance: Int,
        roi: TemplateRoi?,
    ): String {
        val offsetsArg = if (offsets.isNullOrBlank()) "nil" else "\"$offsets\""
        val opts = buildList {
            add("tolerance = $tolerance")
            if (roi != null) add("region = { ${roi.x}, ${roi.y}, ${roi.w}, ${roi.h} }")
        }.joinToString(", ")
        return "local pt = color.find(\"$firstColor\", $offsetsArg, { $opts })"
    }

    fun decodePng(pngBytes: ByteArray): Result<DecodedRgbImage> {
        if (pngBytes.isEmpty()) {
            return Result.failure(IllegalArgumentException("PNG image bytes are empty"))
        }
        if (pngBytes.size > MAX_PNG_BYTES) {
            return Result.failure(IllegalArgumentException("PNG image exceeds max size limit (${MAX_PNG_BYTES} bytes)"))
        }
        val androidAttempt = runCatching { decodeWithAndroidBitmap(pngBytes) }
        if (androidAttempt.isSuccess && androidAttempt.getOrNull() != null) {
            return Result.success(androidAttempt.getOrThrow()!!)
        }
        if (androidAttempt.exceptionOrNull() is IllegalArgumentException) {
            return Result.failure(androidAttempt.exceptionOrNull()!!)
        }
        return runCatching { decodeWithJvmImageIo(pngBytes) }
    }

    internal fun validateDecodedDimensions(width: Int, height: Int) {
        if (width !in 1..MAX_IMAGE_DIMENSION || height !in 1..MAX_IMAGE_DIMENSION) {
            throw IllegalArgumentException("Invalid decoded PNG dimensions: ${width}x${height}")
        }
        val pixels = width.toLong() * height.toLong()
        if (pixels <= 0L || pixels > MAX_DECODED_PIXELS) {
            throw IllegalArgumentException("Decoded PNG pixel count ($pixels) exceeds safety limit ($MAX_DECODED_PIXELS)")
        }
    }

    private fun decodeWithAndroidBitmap(pngBytes: ByteArray): DecodedRgbImage? {
        val boundsOpts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size, boundsOpts)
        if (boundsOpts.outWidth > 0 && boundsOpts.outHeight > 0) {
            validateDecodedDimensions(boundsOpts.outWidth, boundsOpts.outHeight)
        }
        val bmp = BitmapFactory.decodeByteArray(pngBytes, 0, pngBytes.size) ?: return null
        try {
            val w = bmp.width
            val h = bmp.height
            validateDecodedDimensions(w, h)
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, 0, 0, w, h)
            return DecodedRgbImage(w, h, pixels)
        } finally {
            bmp.recycle()
        }
    }

    private fun decodeWithJvmImageIo(pngBytes: ByteArray): DecodedRgbImage {
        val imageIoClass = Class.forName("javax.imageio.ImageIO")
        val readMethod = imageIoClass.getMethod("read", java.io.InputStream::class.java)
        val img = readMethod.invoke(null, ByteArrayInputStream(pngBytes))
            ?: throw IllegalArgumentException("Failed to decode PNG image")
        val imgClass = img.javaClass
        val w = imgClass.getMethod("getWidth").invoke(img) as Int
        val h = imgClass.getMethod("getHeight").invoke(img) as Int
        validateDecodedDimensions(w, h)
        val pixels = IntArray(w * h)
        imgClass.getMethod(
            "getRGB",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            IntArray::class.java,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).invoke(img, 0, 0, w, h, pixels, 0, w)
        return DecodedRgbImage(w, h, pixels)
    }
}
