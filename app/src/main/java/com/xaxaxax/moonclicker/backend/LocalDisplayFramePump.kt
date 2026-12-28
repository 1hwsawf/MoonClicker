package com.xaxaxax.moonclicker.backend

import android.graphics.Bitmap
import android.graphics.Rect
import android.os.IBinder
import android.os.RemoteException
import android.view.Surface
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap

/**
 * 本機（Root / 無障礙模式）物理螢幕影格推送器：
 * 將 [captureFrame] 產生的 Bitmap 定期繪製到所有透過 `attachDisplaySink(0, surface, token)`
 * 掛載的消費者 [Surface]（包含 `NativeImageReader` 視覺辨識與 `DisplayScreenshot` 截圖）。
 */
class LocalDisplayFramePump(
    intervalMs: Long,
    private val bitmapPool: BitmapFramePool? = null,
    private val captureFrame: () -> Bitmap?,
) {
    private data class SinkEntry(
        val surface: Surface,
        val token: IBinder,
        val deathRecipient: IBinder.DeathRecipient,
    )

    private val defaultIntervalMs: Long = intervalMs.coerceAtLeast(MIN_INTERVAL_MS)
    private val sinks = ConcurrentHashMap<IBinder, SinkEntry>()
    private val workerLock = Any()
    private val adaptiveController = run {
        val safeBase = defaultIntervalMs.coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
        val idle = (safeBase * 4L).coerceIn(safeBase, MAX_INTERVAL_MS)
        val deepIdle = (safeBase * 8L).coerceIn(idle, MAX_INTERVAL_MS)
        AdaptiveFrameRateController(
            baseIntervalMs = safeBase,
            idleIntervalMs = idle,
            deepIdleIntervalMs = deepIdle,
            minIntervalMs = MIN_INTERVAL_MS,
            maxIntervalMs = MAX_INTERVAL_MS,
        )
    }

    @Volatile
    private var targetFps: Float = 0f

    @Volatile
    private var activeIntervalMs: Long = defaultIntervalMs

    /** 動態調整本地截屏幀率上限（非有限數或 fps <= 0 恢復自適應預設間隔，低幀率可顯著降低截屏功耗）。 */
    fun setTargetFps(fps: Float) {
        if (!fps.isFinite() || fps <= 0f) {
            targetFps = 0f
            adaptiveController.setManualIntervalMs(null)
            activeIntervalMs = adaptiveController.currentIntervalMs()
        } else {
            val clamped = fps.coerceIn(1f, 60f)
            val interval = (1000f / clamped).toLong().coerceIn(MIN_INTERVAL_MS, MAX_INTERVAL_MS)
            targetFps = clamped
            adaptiveController.setManualIntervalMs(interval)
            activeIntervalMs = interval
        }
    }

    fun setAdaptiveThrottleEnabled(enabled: Boolean) {
        adaptiveController.setAdaptiveEnabled(enabled)
        activeIntervalMs = adaptiveController.currentIntervalMs()
    }

    fun frameRateSnapshot(): AdaptiveFrameRateSnapshot = adaptiveController.snapshot()

    fun currentTargetFps(): Float = targetFps

    fun currentIntervalMs(): Long = activeIntervalMs

    fun activeSinkCount(): Int = sinks.size

    @Volatile
    private var workerGeneration: Long = 0L
    private var worker: Thread? = null

    fun attach(surface: Surface, token: IBinder): Boolean {
        if (!surface.isValid) return false
        val death = IBinder.DeathRecipient { detach(token) }
        val entry = SinkEntry(surface, token, death)
        if (sinks.putIfAbsent(token, entry) != null) return false
        try {
            token.linkToDeath(death, 0)
        } catch (e: RemoteException) {
            // 绑定死亡通知失败意味着对端 Binder 已死亡，回滚登记避免泄漏僵尸消费者与空转线程
            sinks.remove(token, entry)
            Timber.w(e, "LocalDisplayFramePump rejected dead sink binder token")
            return false
        } catch (e: RuntimeException) {
            Timber.w(e, "LocalDisplayFramePump linkToDeath failed unexpectedly")
        }
        ensureRunning()
        return true
    }

    fun detach(token: IBinder): Boolean {
        val removed = sinks.remove(token) ?: return false
        runCatching { token.unlinkToDeath(removed.deathRecipient, 0) }
            .onFailure { Timber.w(it, "LocalDisplayFramePump unlinkToDeath failed") }
        if (sinks.isEmpty()) {
            adaptiveController.reset()
            activeIntervalMs = adaptiveController.currentIntervalMs()
            stopWorker()
        }
        return true
    }

    fun shutdown() {
        val keys = sinks.keys.toList()
        keys.forEach { detach(it) }
        stopWorker()
        bitmapPool?.clear()
    }

    /**
     * 使用代数编号（workerGeneration）同步管理推送线程生命周期，
     * 避免旧线程退出时误停新启动线程，以及最后一个 sink 刚卸载又挂载时的漏启动竞态。
     */
    private fun ensureRunning() {
        synchronized(workerLock) {
            if (worker != null || sinks.isEmpty()) return
            val gen = ++workerGeneration
            worker = Thread({ loop(gen) }, "LocalDisplayFramePump-$gen").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun stopWorker() {
        synchronized(workerLock) {
            workerGeneration++
            worker?.interrupt()
            worker = null
        }
    }

    private fun loop(myGen: Long) {
        try {
            while (workerGeneration == myGen && sinks.isNotEmpty()) {
                val startNs = System.nanoTime()
                val bmp = runCatching { captureFrame() }.onFailure {
                    Timber.w(it, "LocalDisplayFramePump capture failed")
                }.getOrNull()

                if (bmp != null) {
                    // 硬件 Bitmap 必须先拷贝为软件 ARGB_8888；若拷贝失败则安全回收并跳过本帧，避免软件 Canvas 崩溃
                    val drawableBmp = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
                        bmp.config == Bitmap.Config.HARDWARE
                    ) {
                        try {
                            bmp.copy(Bitmap.Config.ARGB_8888, false)
                        } catch (t: Throwable) {
                            Timber.w(t, "Failed to copy HARDWARE bitmap to software ARGB_8888")
                            null
                        } finally {
                            if (!bmp.isRecycled) bmp.recycle()
                        }
                    } else {
                        bmp
                    }

                    if (drawableBmp != null) {
                        try {
                            activeIntervalMs = adaptiveController.onBitmap(drawableBmp)
                            val entries = sinks.values.toList()
                            val dst = Rect()
                            for (entry in entries) {
                                if (workerGeneration != myGen) break
                                if (!entry.surface.isValid) {
                                    detach(entry.token)
                                    continue
                                }
                                runCatching {
                                    val canvas = entry.surface.lockCanvas(null) ?: return@runCatching
                                    try {
                                        dst.set(0, 0, canvas.width, canvas.height)
                                        canvas.drawBitmap(drawableBmp, null, dst, null)
                                    } finally {
                                        entry.surface.unlockCanvasAndPost(canvas)
                                    }
                                }.onFailure {
                                    Timber.w(it, "Failed to draw frame to sink surface")
                                }
                            }
                        } finally {
                            if (bitmapPool != null) {
                                bitmapPool.release(drawableBmp)
                            } else if (!drawableBmp.isRecycled) {
                                drawableBmp.recycle()
                            }
                        }
                    }
                }

                if (workerGeneration != myGen || sinks.isEmpty()) break
                val elapsedMs = ((System.nanoTime() - startNs) / 1_000_000L).coerceAtLeast(0L)
                val targetInterval = activeIntervalMs.coerceAtLeast(MIN_INTERVAL_MS)
                val sleepMs = (targetInterval - elapsedMs).coerceIn(MIN_INTERVAL_MS, targetInterval)
                try {
                    Thread.sleep(sleepMs)
                } catch (_: InterruptedException) {
                    if (workerGeneration != myGen) break
                }
            }
        } finally {
            synchronized(workerLock) {
                if (workerGeneration == myGen) {
                    worker = null
                    // 若退出瞬间有新 sink 挂载，立即补启新线程，防止帧泵静默停摆
                    if (sinks.isNotEmpty()) {
                        ensureRunning()
                    }
                }
            }
        }
    }

    companion object {
        private const val MIN_INTERVAL_MS = 30L
        private const val MAX_INTERVAL_MS = 2000L
    }
}
