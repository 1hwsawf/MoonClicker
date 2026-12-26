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
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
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
    var reader: ImageReader? = null
    var sink: DisplaySink? = null
    try {
        if (displayId == 0 && !runCatching { service.isDisplayMirrorActive(0) }.getOrDefault(false)) {
            acquiredMirror = runCatching { service.acquireDisplayMirror(0) }
                .onFailure { Timber.w(it, "captureFrame acquireDisplayMirror failed") }
                .getOrDefault(false)
        }
        val surfaceSize = service.getDisplaySurfaceSize(displayId)
        if (surfaceSize == null || surfaceSize.size < 2 || surfaceSize[0] <= 0 || surfaceSize[1] <= 0) {
            return Result.failure(IllegalArgumentException("Display $displayId not found"))
        }
        val logical = service.getDisplaySize(displayId)?.takeIf { it.size >= 2 && it[0] > 0 && it[1] > 0 } ?: surfaceSize
        val (w, h) = surfaceSize[0] to surfaceSize[1]
        val activeReader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        reader = activeReader
        val activeSink = DisplaySink(displayId, activeReader.surface)
        sink = activeSink
        val frame = withTimeoutOrNull(FRAME_TIMEOUT_MS) {
            suspendCancellableCoroutine<Bitmap?> { cont ->
                val resumed = AtomicBoolean(false)
                cont.invokeOnCancellation {
                    runCatching { activeReader.setOnImageAvailableListener(null, null) }
                }
                activeReader.setOnImageAvailableListener({ r ->
                    var acquiredBitmap: Bitmap? = null
                    try {
                        val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                        acquiredBitmap = image.use {
                            val plane = it.planes[0]
                            val strideWidth = plane.rowStride / plane.pixelStride
                            screenshotBitmapPool.acquire(strideWidth, h).apply {
                                copyPixelsFromBuffer(plane.buffer)
                            }
                        }
                        r.setOnImageAvailableListener(null, null)
                        if (resumed.compareAndSet(false, true) && cont.isActive) {
                            val delivered = acquiredBitmap
                            acquiredBitmap = null
                            cont.resume(delivered) { _, value, _ ->
                                if (value != null) screenshotBitmapPool.release(value)
                            }
                        }
                    } catch (t: Throwable) {
                        Timber.w(t, "captureFrame onImageAvailable failed for display %d", displayId)
                    } finally {
                        if (acquiredBitmap != null) {
                            screenshotBitmapPool.release(acquiredBitmap)
                        }
                    }
                }, screenshotHandler)
                if (!activeSink.attach(service)) {
                    runCatching { activeReader.setOnImageAvailableListener(null, null) }
                    if (resumed.compareAndSet(false, true) && cont.isActive) {
                        cont.resume(null) { _, _, _ -> }
                    }
                }
            }
        } ?: return Result.failure(
            IllegalStateException("No frame from display $displayId; a physical display needs its mirror turned on"),
        )
        val safeMaxEdge = maxEdge.coerceAtLeast(1)
        val scale = minOf(1.0, safeMaxEdge.toDouble() / maxOf(logical[0], logical[1]))
        val outW = (logical[0] * scale).toInt().coerceAtLeast(1)
        val outH = (logical[1] * scale).toInt().coerceAtLeast(1)
        // 单次 Canvas 绘制同时完成裁边与等比缩放，消除中间 cropped Bitmap 分配并将原帧归还缓冲池
        val scaled = screenshotBitmapPool.acquire(outW, outH)
        var drawSucceeded = false
        try {
            val canvas = Canvas(scaled)
            canvas.drawBitmap(frame, Rect(0, 0, w, h), Rect(0, 0, outW, outH), scalePaint)
            drawSucceeded = true
        } finally {
            screenshotBitmapPool.release(frame)
            if (!drawSucceeded) {
                screenshotBitmapPool.release(scaled)
            }
        }
        return Result.success(DisplayFrame(scaled, logical[0], logical[1]))
    } finally {
        sink?.let { s ->
            runCatching { s.close() }.onFailure { Timber.w(it, "captureFrame sink.close failed") }
        }
        reader?.let { r ->
            runCatching { r.setOnImageAvailableListener(null, null) }
            runCatching { r.close() }.onFailure { Timber.w(it, "captureFrame reader.close failed") }
        }
        if (acquiredMirror) {
            runCatching { service.releaseDisplayMirror(0) }
                .onFailure { Timber.w(it, "captureFrame releaseDisplayMirror failed") }
        }
    }
}

/** 一張 PNG 截圖，見 [captureFrame]。 */
internal suspend fun captureScreenshot(service: IMoonClickerService, displayId: Int, maxEdge: Int): Result<DisplayScreenshot> =
    captureFrame(service, displayId, maxEdge).map { frame ->
        try {
            val png = ByteArrayOutputStream().use { out ->
                frame.bitmap.compress(Bitmap.CompressFormat.PNG, 100, out)
                out.toByteArray()
            }
            DisplayScreenshot(png, frame.width, frame.height, frame.bitmap.width, frame.bitmap.height)
        } finally {
            screenshotBitmapPool.release(frame.bitmap)
        }
    }

private const val FRAME_TIMEOUT_MS = 3000L
