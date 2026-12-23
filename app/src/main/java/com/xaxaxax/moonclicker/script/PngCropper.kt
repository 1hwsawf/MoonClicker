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

    fun cropLogicalRoi(
        fullPng: ByteArray,
        logicalWidth: Int,
        logicalHeight: Int,
        roi: TemplateRoi,
    ): Result<ByteArray> {
        if (fullPng.isEmpty()) {
            return Result.failure(IllegalArgumentException("Screenshot PNG is empty"))
        }
        if (logicalWidth <= 0 || logicalHeight <= 0) {
            return Result.failure(IllegalArgumentException("Invalid logical display size: ${logicalWidth}x${logicalHeight}"))
        }
        if (roi.x < 0 || roi.y < 0 || roi.w <= 0 || roi.h <= 0) {
            return Result.failure(IllegalArgumentException("Invalid ROI: $roi"))
        }
        if (roi.x + roi.w > logicalWidth || roi.y + roi.h > logicalHeight) {
            return Result.failure(
                IllegalArgumentException(
                    "ROI (${roi.x},${roi.y},${roi.w}x${roi.h}) exceeds display bounds (${logicalWidth}x${logicalHeight})",
                ),
            )
        }

        val androidAttempt = runCatching { cropWithAndroidBitmap(fullPng, logicalWidth, logicalHeight, roi) }
        if (androidAttempt.isSuccess && androidAttempt.getOrNull() != null) {
            return Result.success(androidAttempt.getOrThrow()!!)
        }

        return runCatching { cropWithJvmImageIo(fullPng, logicalWidth, logicalHeight, roi) }
    }

    private fun cropWithAndroidBitmap(
        fullPng: ByteArray,
        logicalWidth: Int,
        logicalHeight: Int,
        roi: TemplateRoi,
    ): ByteArray? {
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
