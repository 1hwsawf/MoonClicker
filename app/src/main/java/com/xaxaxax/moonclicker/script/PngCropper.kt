package com.xaxaxax.moonclicker.script

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

/**
 * 按逻辑坐标 ROI 从整屏 PNG 截图裁切出模板 PNG 字节。
 *
 * - Android 运行时直接使用 [BitmapFactory] / [Bitmap.createBitmap]；
 * - JVM 单元测试环境（Android Bitmap 为 stub）自动回退至 JDK `javax.imageio.ImageIO`（反射调用以避免 Android SDK 编译依赖），
 *   确保生产与契约单测均基于真实 PNG 字节验证。
 */
object PngCropper {

    internal const val MAX_PNG_BYTES: Int = 32 * 1024 * 1024
    internal const val MAX_DECODED_PIXELS: Long = 16_777_216L // 4096 x 4096

    private val PNG_SIGNATURE = byteArrayOf(
        0x89.toByte(),
        0x50,
        0x4E,
        0x47,
        0x0D,
        0x0A,
        0x1A,
        0x0A,
    )

    fun cropLogicalRoi(
        fullPng: ByteArray,
        logicalWidth: Int,
        logicalHeight: Int,
        roi: TemplateRoi,
    ): Result<ByteArray> {
        if (fullPng.isEmpty()) {
            return Result.failure(IllegalArgumentException("Screenshot PNG is empty"))
        }
        if (fullPng.size > MAX_PNG_BYTES) {
            return Result.failure(
                IllegalArgumentException("Screenshot PNG exceeds max allowed size ($MAX_PNG_BYTES bytes): ${fullPng.size}"),
            )
        }
        if (logicalWidth <= 0 || logicalHeight <= 0) {
            return Result.failure(IllegalArgumentException("Invalid logical display size: ${logicalWidth}x${logicalHeight}"))
        }
        if (roi.x < 0 || roi.y < 0 || roi.w <= 0 || roi.h <= 0) {
            return Result.failure(IllegalArgumentException("Invalid ROI: $roi"))
        }
        if (roi.x.toLong() + roi.w.toLong() > logicalWidth.toLong() ||
            roi.y.toLong() + roi.h.toLong() > logicalHeight.toLong()
        ) {
            return Result.failure(
                IllegalArgumentException(
                    "ROI (${roi.x},${roi.y},${roi.w}x${roi.h}) exceeds display bounds (${logicalWidth}x${logicalHeight})",
                ),
            )
        }

        val headerCheck = checkPngIhdrPixelBudget(fullPng)
        if (headerCheck != null) {
            return Result.failure(headerCheck)
        }

        val androidAttempt = runCatching { cropWithAndroidBitmap(fullPng, logicalWidth, logicalHeight, roi) }
        if (androidAttempt.isSuccess && androidAttempt.getOrNull() != null) {
            return Result.success(androidAttempt.getOrThrow()!!)
        }
        val androidError = androidAttempt.exceptionOrNull()
        if (androidError is IllegalArgumentException) {
            return Result.failure(androidError)
        }

        return runCatching { cropWithJvmImageIo(fullPng, logicalWidth, logicalHeight, roi) }
    }

    /** 若输入为标准 PNG，在真正分配像素缓冲前校验 IHDR 声明的像素总数，防止像素炸弹 OOM。 */
    internal fun checkPngIhdrPixelBudget(bytes: ByteArray): IllegalArgumentException? {
        if (bytes.size < 24) return null
        for (i in PNG_SIGNATURE.indices) {
            if (bytes[i] != PNG_SIGNATURE[i]) return null
        }
        if (bytes[12] != 'I'.code.toByte() ||
            bytes[13] != 'H'.code.toByte() ||
            bytes[14] != 'D'.code.toByte() ||
            bytes[15] != 'R'.code.toByte()
        ) {
            return null
        }
        val width = readBigEndianInt(bytes, 16)
        val height = readBigEndianInt(bytes, 20)
        if (width <= 0 || height <= 0) {
            return IllegalArgumentException("Invalid PNG IHDR dimensions: ${width}x${height}")
        }
        val pixels = width.toLong() * height.toLong()
        if (pixels > MAX_DECODED_PIXELS) {
            return IllegalArgumentException(
                "PNG dimensions ${width}x${height} ($pixels pixels) exceed safety budget ($MAX_DECODED_PIXELS)",
            )
        }
        return null
    }

    private fun readBigEndianInt(bytes: ByteArray, offset: Int): Int =
        ((bytes[offset].toInt() and 0xFF) shl 24) or
            ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
            ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
            (bytes[offset + 3].toInt() and 0xFF)

    private fun cropWithAndroidBitmap(
        fullPng: ByteArray,
        logicalWidth: Int,
        logicalHeight: Int,
        roi: TemplateRoi,
    ): ByteArray? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(fullPng, 0, fullPng.size, bounds)
        if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            val pixels = bounds.outWidth.toLong() * bounds.outHeight.toLong()
            if (pixels > MAX_DECODED_PIXELS) {
                throw IllegalArgumentException(
                    "Decoded image ${bounds.outWidth}x${bounds.outHeight} exceeds safety budget ($MAX_DECODED_PIXELS)",
                )
            }
        }
        val src = BitmapFactory.decodeByteArray(fullPng, 0, fullPng.size) ?: return null
        try {
            val (px, py, pw, ph) = mapRoiToPixels(src.width, src.height, logicalWidth, logicalHeight, roi)
            val cropped = Bitmap.createBitmap(src, px, py, pw, ph)
            try {
                val out = ByteArrayOutputStream()
                if (!cropped.compress(Bitmap.CompressFormat.PNG, 100, out)) {
                    throw IllegalStateException("Failed to encode cropped PNG")
                }
                return out.toByteArray()
            } finally {
                if (cropped !== src) cropped.recycle()
            }
        } finally {
            src.recycle()
        }
    }

    private fun cropWithJvmImageIo(
        fullPng: ByteArray,
        logicalWidth: Int,
        logicalHeight: Int,
        roi: TemplateRoi,
    ): ByteArray {
        val imageIoClass = Class.forName("javax.imageio.ImageIO")
        val readMethod = imageIoClass.getMethod("read", java.io.InputStream::class.java)
        val bufferedImage = readMethod.invoke(null, ByteArrayInputStream(fullPng))
            ?: throw IllegalArgumentException("Failed to decode PNG image")
        val imgClass = bufferedImage.javaClass
        val imgW = imgClass.getMethod("getWidth").invoke(bufferedImage) as Int
        val imgH = imgClass.getMethod("getHeight").invoke(bufferedImage) as Int
        val pixels = imgW.toLong() * imgH.toLong()
        if (imgW <= 0 || imgH <= 0 || pixels > MAX_DECODED_PIXELS) {
            throw IllegalArgumentException("Decoded image ${imgW}x${imgH} exceeds safety budget ($MAX_DECODED_PIXELS)")
        }
        val (px, py, pw, ph) = mapRoiToPixels(imgW, imgH, logicalWidth, logicalHeight, roi)
        val subImage = imgClass.getMethod(
            "getSubimage",
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
            Int::class.javaPrimitiveType,
        ).invoke(bufferedImage, px, py, pw, ph)

        val renderedImageClass = Class.forName("java.awt.image.RenderedImage")
        val writeMethod = imageIoClass.getMethod(
            "write",
            renderedImageClass,
            String::class.java,
            java.io.OutputStream::class.java,
        )
        val out = ByteArrayOutputStream()
        val ok = writeMethod.invoke(null, subImage, "png", out) as Boolean
        if (!ok) throw IllegalStateException("Failed to encode cropped PNG via ImageIO")
        return out.toByteArray()
    }

    internal fun mapRoiToPixels(
        imageWidth: Int,
        imageHeight: Int,
        logicalWidth: Int,
        logicalHeight: Int,
        roi: TemplateRoi,
    ): IntArray {
        require(imageWidth > 0 && imageHeight > 0) { "Invalid decoded image size: ${imageWidth}x${imageHeight}" }
        val scaleX = imageWidth.toDouble() / logicalWidth.toDouble()
        val scaleY = imageHeight.toDouble() / logicalHeight.toDouble()
        val px = (roi.x * scaleX).roundToInt().coerceIn(0, imageWidth - 1)
        val py = (roi.y * scaleY).roundToInt().coerceIn(0, imageHeight - 1)
        val pw = (roi.w * scaleX).roundToInt().coerceAtLeast(1).coerceAtMost(imageWidth - px)
        val ph = (roi.h * scaleY).roundToInt().coerceAtLeast(1).coerceAtMost(imageHeight - py)
        return intArrayOf(px, py, pw, ph)
    }
}
