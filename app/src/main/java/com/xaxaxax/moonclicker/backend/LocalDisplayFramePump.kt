package com.xaxaxax.moonclicker.backend

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.IBinder
import android.view.Surface
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 本機（Root / 無障礙模式）物理螢幕影格推送器：
 * 將 [captureFrame] 產生的 Bitmap 定期繪製到所有透過 `attachDisplaySink(0, surface, token)`
 * 掛載的消費者 [Surface]（包含 `NativeImageReader` 視覺辨識與 `DisplayScreenshot` 截圖）。
 */
class LocalDisplayFramePump(
    private val intervalMs: Long,
    private val captureFrame: () -> Bitmap?,
) {
    private data class SinkEntry(
        val surface: Surface,
        val token: IBinder,
        val deathRecipient: IBinder.DeathRecipient,
    )

    private val sinks = ConcurrentHashMap<IBinder, SinkEntry>()
    private val running = AtomicBoolean(false)
    @Volatile
    private var worker: Thread? = null

    fun attach(surface: Surface, token: IBinder): Boolean {
        if (!surface.isValid || sinks.containsKey(token)) return false
        val death = IBinder.DeathRecipient { detach(token) }
        runCatching { token.linkToDeath(death, 0) }
        sinks[token] = SinkEntry(surface, token, death)
        ensureRunning()
        return true
    }

    fun detach(token: IBinder): Boolean {
        val removed = sinks.remove(token) ?: return false
        runCatching { token.unlinkToDeath(removed.deathRecipient, 0) }
        if (sinks.isEmpty()) stopWorker()
        return true
    }

    fun shutdown() {
        val keys = sinks.keys.toList()
        keys.forEach { detach(it) }
        stopWorker()
    }

    private fun ensureRunning() {
        if (running.compareAndSet(false, true)) {
            val t = Thread({ loop() }, "LocalDisplayFramePump").apply {
                isDaemon = true
                start()
            }
            worker = t
        }
    }

    private fun stopWorker() {
        running.set(false)
        worker?.interrupt()
        worker = null
    }

    private fun loop() {
        while (running.get() && sinks.isNotEmpty()) {
            val start = System.currentTimeMillis()
            val bmp = runCatching { captureFrame() }.onFailure {
                Timber.w(it, "LocalDisplayFramePump capture failed")
            }.getOrNull()

            if (bmp != null) {
                val drawableBmp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                    bmp.config == Bitmap.Config.HARDWARE
                ) {
                    bmp.copy(Bitmap.Config.ARGB_8888, false)?.also { bmp.recycle() } ?: bmp
                } else {
                    bmp
                }
                try {
                    val entries = sinks.values.toList()
                    for (entry in entries) {
                        if (!entry.surface.isValid) {
                            detach(entry.token)
                            continue
                        }
                        runCatching {
                            val canvas = entry.surface.lockCanvas(null)
                            try {
                                val dst = Rect(0, 0, canvas.width, canvas.height)
                                canvas.drawBitmap(drawableBmp, null, dst, null)
                            } finally {
                                entry.surface.unlockCanvasAndPost(canvas)
                            }
                        }.onFailure {
                            Timber.w(it, "Failed to draw frame to sink surface")
                        }
                    }
                } finally {
                    if (!drawableBmp.isRecycled) drawableBmp.recycle()
                }
            }

            val elapsed = System.currentTimeMillis() - start
            val sleepMs = (intervalMs - elapsed).coerceAtLeast(30L)
            try {
                Thread.sleep(sleepMs)
            } catch (_: InterruptedException) {
                if (!running.get()) break
            }
        }
        running.set(false)
    }
}
