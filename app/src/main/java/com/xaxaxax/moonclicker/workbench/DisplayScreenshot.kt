package com.xaxaxax.moonclicker.workbench

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import com.xaxaxax.moonclicker.backend.BitmapFramePool
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import com.xaxaxax.moonclicker.DisplaySink
import com.xaxaxax.moonclicker.IMoonClickerService
import java.io.ByteArrayOutputStream
import kotlin.coroutines.resume
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** 一張顯示器截圖。[width]/[height] 是顯示器的邏輯尺寸，點擊座標以它為準；[png] 可能縮小過。 */
class DisplayScreenshot(val png: ByteArray, val width: Int, val height: Int, val imageWidth: Int, val imageHeight: Int)

private val screenshotHandler by lazy { Handler(HandlerThread("WorkbenchScreenshot").apply { start() }.looper) }
private val screenshotBitmapPool = BitmapFramePool(maxEntries = 3, maxBytes = 24L * 1024L * 1024L)
private val scalePaint = Paint(Paint.FILTER_BITMAP_FLAG)

/** [bitmap] 已轉正、縮到長邊不超過 maxEdge；[width]/[height] 是顯示器的邏輯尺寸。 */
internal class DisplayFrame(val bitmap: Bitmap, val width: Int, val height: Int)

/**
 * 掛一個 [DisplaySink] 收一張影格。新掛上的 sink 即使畫面靜止也會收到目前這張（見 GlesDistributor）。
 * 實體螢幕沒開鏡像時掛不上，回 failure。長邊超過 [maxEdge] 時等比縮小。
 */
internal suspend fun captureFrame(service: IMoonClickerService, displayId: Int, maxEdge: Int): Result<DisplayFrame> {
    var acquiredMirror = false
    if (displayId == 0 && !runCatching { service.isDisplayMirrorActive(0) }.getOrDefault(false)) {
        acquiredMirror = runCatching { service.acquireDisplayMirror(0) }.getOrDefault(false)
    }
    val surfaceSize = service.getDisplaySurfaceSize(displayId)
    if (surfaceSize == null || surfaceSize.size < 2 || surfaceSize[0] <= 0 || surfaceSize[1] <= 0) {
        if (acquiredMirror) runCatching { service.releaseDisplayMirror(0) }
        return Result.failure(IllegalArgumentException("Display $displayId not found"))
    }
    val logical = service.getDisplaySize(displayId)?.takeIf { it.size >= 2 && it[0] > 0 } ?: surfaceSize
    val (w, h) = surfaceSize[0] to surfaceSize[1]
    val reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
    val sink = DisplaySink(displayId, reader.surface)
    try {
        val frame = withTimeoutOrNull(FRAME_TIMEOUT_MS) {
            suspendCancellableCoroutine<Bitmap?> { cont ->
                reader.setOnImageAvailableListener({ r ->
                    val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                    val bitmap = image.use {
                        val plane = it.planes[0]
                        val strideWidth = plane.rowStride / plane.pixelStride
                        screenshotBitmapPool.acquire(strideWidth, h).apply {
                            copyPixelsFromBuffer(plane.buffer)
                        }
                    }
                    r.setOnImageAvailableListener(null, null)
                    if (cont.isActive) cont.resume(bitmap) else screenshotBitmapPool.release(bitmap)
                }, screenshotHandler)
                if (!sink.attach(service)) cont.resume(null)
            }
        } ?: return Result.failure(
            IllegalStateException("No frame from display $displayId; a physical display needs its mirror turned on"),
        )
        val scale = minOf(1.0, maxEdge.toDouble() / maxOf(logical[0], logical[1]))
        val outW = (logical[0] * scale).toInt().coerceAtLeast(1)
        val outH = (logical[1] * scale).toInt().coerceAtLeast(1)
        // 单次 Canvas 绘制同时完成裁边与等比缩放，消除中间 cropped Bitmap 分配并将原帧归还缓冲池
        val scaled = screenshotBitmapPool.acquire(outW, outH)
        try {
            val canvas = Canvas(scaled)
            canvas.drawBitmap(frame, Rect(0, 0, w, h), Rect(0, 0, outW, outH), scalePaint)
        } finally {
            screenshotBitmapPool.release(frame)
        }
        return Result.success(DisplayFrame(scaled, logical[0], logical[1]))
    } finally {
        sink.close()
        reader.close()
        if (acquiredMirror) runCatching { service.releaseDisplayMirror(0) }
    }
}

/** 一張 PNG 截圖，見 [captureFrame]。 */
internal suspend fun captureScreenshot(service: IMoonClickerService, displayId: Int, maxEdge: Int): Result<DisplayScreenshot> =
    captureFrame(service, displayId, maxEdge).map { frame ->
        val png = ByteArrayOutputStream().use { out ->
            frame.bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
            out.toByteArray()
        }
        DisplayScreenshot(png, frame.width, frame.height, frame.bitmap.width, frame.bitmap.height).also {
            screenshotBitmapPool.release(frame.bitmap)
        }
    }

private const val FRAME_TIMEOUT_MS = 3000L
