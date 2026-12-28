package com.xaxaxax.moonclicker.backend

import android.graphics.Bitmap
import timber.log.Timber

/**
 * 动态帧率自适应节流状态。
 */
enum class FrameRateMode {
    /** 画面持续变化：保持基础高频间隔，保证找图/找色响应速度。 */
    ACTIVE,
    /** 画面短时静止：降频至节能间隔，降低 CPU 与截屏功耗。 */
    IDLE,
    /** 画面长期静止：进入深度节能间隔，直到任意像素变化瞬间恢复。 */
    DEEP_IDLE,
    /** 显式手动设置了目标帧率：忽略自动降频，严格尊重调用方上限。 */
    MANUAL,
}

/**
 * 动态帧率控制器运行时快照，用于可观测性与日志诊断。
 */
data class AdaptiveFrameRateSnapshot(
    val mode: FrameRateMode,
    val currentIntervalMs: Long,
    val consecutiveStaticFrames: Int,
    val totalFrames: Long,
    val throttledFrames: Long,
    val lastFingerprint: Long,
    val adaptiveEnabled: Boolean,
)

/**
 * 纯 Kotlin 动态帧率节流控制器（M1-5）：
 * 根据连续帧的轻量级网格指纹自动在 ACTIVE / IDLE / DEEP_IDLE 之间切换。
 * - 画面静止达到阈值时平滑降频省电；
 * - 画面出现任意采样变化时零延迟瞬间恢复 ACTIVE 间隔；
 * - 显式指定手动 FPS（`manualOverride = true`）时自动让位给调用方。
 */
class AdaptiveFrameRateController(
    baseIntervalMs: Long = DEFAULT_BASE_INTERVAL_MS,
    idleIntervalMs: Long = DEFAULT_IDLE_INTERVAL_MS,
    deepIdleIntervalMs: Long = DEFAULT_DEEP_IDLE_INTERVAL_MS,
    private val staticFramesBeforeIdle: Int = DEFAULT_STATIC_FRAMES_BEFORE_IDLE,
    private val staticFramesBeforeDeepIdle: Int = DEFAULT_STATIC_FRAMES_BEFORE_DEEP_IDLE,
    private val minIntervalMs: Long = DEFAULT_MIN_INTERVAL_MS,
    private val maxIntervalMs: Long = DEFAULT_MAX_INTERVAL_MS,
) {
    private val safeMinMs = minIntervalMs.coerceAtLeast(1L)
    private val safeMaxMs = maxIntervalMs.coerceAtLeast(safeMinMs)
    private val safeBaseMs = baseIntervalMs.coerceIn(safeMinMs, safeMaxMs)
    private val safeIdleMs = idleIntervalMs.coerceIn(safeBaseMs, safeMaxMs)
    private val safeDeepIdleMs = deepIdleIntervalMs.coerceIn(safeIdleMs, safeMaxMs)
    private val safeIdleThreshold = staticFramesBeforeIdle.coerceAtLeast(1)
    private val safeDeepIdleThreshold = staticFramesBeforeDeepIdle.coerceAtLeast(safeIdleThreshold)

    private val lock = Any()
    private var adaptiveEnabled: Boolean = true
    private var manualIntervalMs: Long? = null
    private var hasFingerprint: Boolean = false
    private var lastFingerprint: Long = 0L
    private var consecutiveStaticFrames: Int = 0
    private var currentMode: FrameRateMode = FrameRateMode.ACTIVE
    private var currentIntervalMs: Long = safeBaseMs
    private var totalFrames: Long = 0L
    private var throttledFrames: Long = 0L

    /** 开启或关闭自动降频；关闭后立即恢复基础间隔（若无手动覆盖）。 */
    fun setAdaptiveEnabled(enabled: Boolean) {
        synchronized(lock) {
            adaptiveEnabled = enabled
            if (!enabled) {
                consecutiveStaticFrames = 0
                if (manualIntervalMs != null) {
                    currentMode = FrameRateMode.MANUAL
                    currentIntervalMs = manualIntervalMs!!
                } else {
                    currentMode = FrameRateMode.ACTIVE
                    currentIntervalMs = safeBaseMs
                }
            }
        }
    }

    /** 设置或清除手动帧率间隔覆盖（传 null 恢复自动/基础模式）。 */
    fun setManualIntervalMs(intervalMs: Long?) {
        synchronized(lock) {
            if (intervalMs == null) {
                manualIntervalMs = null
                currentMode = if (adaptiveEnabled) {
                    computeModeForStaticCount(consecutiveStaticFrames)
                } else {
                    FrameRateMode.ACTIVE
                }
                currentIntervalMs = intervalForMode(currentMode)
            } else {
                val clamped = intervalMs.coerceIn(safeMinMs, safeMaxMs)
                manualIntervalMs = clamped
                currentMode = FrameRateMode.MANUAL
                currentIntervalMs = clamped
            }
        }
    }

    /** 重置全部状态与统计计数（如新任务启动或所有消费者卸载）。 */
    fun reset() {
        synchronized(lock) {
            hasFingerprint = false
            lastFingerprint = 0L
            consecutiveStaticFrames = 0
            totalFrames = 0L
            throttledFrames = 0L
            if (manualIntervalMs != null) {
                currentMode = FrameRateMode.MANUAL
                currentIntervalMs = manualIntervalMs!!
            } else {
                currentMode = FrameRateMode.ACTIVE
                currentIntervalMs = safeBaseMs
            }
        }
    }

    /** 传入一帧的轻量指纹，更新状态并返回本帧之后应当使用的休眠目标间隔。 */
    fun onFrameFingerprint(fingerprint: Long): Long {
        synchronized(lock) {
            totalFrames++
            val manual = manualIntervalMs
            if (manual != null) {
                if (!hasFingerprint || fingerprint != lastFingerprint) {
                    hasFingerprint = true
                    lastFingerprint = fingerprint
                    consecutiveStaticFrames = 0
                } else {
                    if (consecutiveStaticFrames < Int.MAX_VALUE) consecutiveStaticFrames++
                }
                currentMode = FrameRateMode.MANUAL
                currentIntervalMs = manual
                return manual
            }
            if (!adaptiveEnabled) {
                currentMode = FrameRateMode.ACTIVE
                currentIntervalMs = safeBaseMs
                hasFingerprint = true
                lastFingerprint = fingerprint
                return safeBaseMs
            }

            if (!hasFingerprint || fingerprint != lastFingerprint) {
                hasFingerprint = true
                lastFingerprint = fingerprint
                consecutiveStaticFrames = 0
                currentMode = FrameRateMode.ACTIVE
                currentIntervalMs = safeBaseMs
                return safeBaseMs
            }

            if (consecutiveStaticFrames < Int.MAX_VALUE) consecutiveStaticFrames++
            val nextMode = computeModeForStaticCount(consecutiveStaticFrames)
            currentMode = nextMode
            val nextInterval = intervalForMode(nextMode)
            currentIntervalMs = nextInterval
            if (nextMode != FrameRateMode.ACTIVE) {
                throttledFrames++
            }
            return nextInterval
        }
    }

    /** 直接采样 Bitmap 计算 64 位 FNV-1a 网格指纹并更新节流间隔（零额外内存分配）。 */
    fun onBitmap(bitmap: Bitmap): Long = onFrameFingerprint(computeBitmapFingerprint(bitmap))

    fun currentIntervalMs(): Long = synchronized(lock) { currentIntervalMs }

    fun currentMode(): FrameRateMode = synchronized(lock) { currentMode }

    fun snapshot(): AdaptiveFrameRateSnapshot = synchronized(lock) {
        AdaptiveFrameRateSnapshot(
            mode = currentMode,
            currentIntervalMs = currentIntervalMs,
            consecutiveStaticFrames = consecutiveStaticFrames,
            totalFrames = totalFrames,
            throttledFrames = throttledFrames,
            lastFingerprint = lastFingerprint,
            adaptiveEnabled = adaptiveEnabled,
        )
    }

    private fun computeModeForStaticCount(staticCount: Int): FrameRateMode = when {
        staticCount >= safeDeepIdleThreshold -> FrameRateMode.DEEP_IDLE
        staticCount >= safeIdleThreshold -> FrameRateMode.IDLE
        else -> FrameRateMode.ACTIVE
    }

    private fun intervalForMode(mode: FrameRateMode): Long = when (mode) {
        FrameRateMode.ACTIVE -> safeBaseMs
        FrameRateMode.IDLE -> safeIdleMs
        FrameRateMode.DEEP_IDLE -> safeDeepIdleMs
        FrameRateMode.MANUAL -> manualIntervalMs ?: safeBaseMs
    }

    companion object {
        const val DEFAULT_BASE_INTERVAL_MS = 80L
        const val DEFAULT_IDLE_INTERVAL_MS = 320L
        const val DEFAULT_DEEP_IDLE_INTERVAL_MS = 600L
        const val DEFAULT_STATIC_FRAMES_BEFORE_IDLE = 5
        const val DEFAULT_STATIC_FRAMES_BEFORE_DEEP_IDLE = 20
        const val DEFAULT_MIN_INTERVAL_MS = 30L
        const val DEFAULT_MAX_INTERVAL_MS = 2000L

        private const val FNV_OFFSET_BASIS = -3750763034362895579L // 0xcbf29ce484222325
        private const val FNV_PRIME = 1099511628211L // 0x100000001b3

        /**
         * 采样 8×8 均匀网格（最多 64 像素）计算轻量级 64 位 FNV-1a 哈希。
         * 若 Bitmap 已回收或尺寸非法返回 0L。
         */
        fun computeBitmapFingerprint(bitmap: Bitmap): Long {
            return runCatching {
                if (bitmap.isRecycled) return 0L
                val w = bitmap.width
                val h = bitmap.height
                if (w <= 0 || h <= 0) return 0L
                val cols = 8.coerceAtMost(w)
                val rows = 8.coerceAtMost(h)
                var hash = FNV_OFFSET_BASIS
                hash = mixInt(hash, w)
                hash = mixInt(hash, h)
                for (r in 0 until rows) {
                    val y = ((r + 0.5f) * h / rows).toInt().coerceIn(0, h - 1)
                    for (c in 0 until cols) {
                        val x = ((c + 0.5f) * w / cols).toInt().coerceIn(0, w - 1)
                        hash = mixInt(hash, bitmap.getPixel(x, y))
                    }
                }
                hash
            }.getOrElse { err ->
                Timber.w(err, "AdaptiveFrameRateController: failed to sample bitmap fingerprint")
                0L
            }
        }

        internal fun mixInt(currentHash: Long, value: Int): Long {
            var h = currentHash
            h = (h xor (value and 0xFF).toLong()) * FNV_PRIME
            h = (h xor ((value ushr 8) and 0xFF).toLong()) * FNV_PRIME
            h = (h xor ((value ushr 16) and 0xFF).toLong()) * FNV_PRIME
            h = (h xor ((value ushr 24) and 0xFF).toLong()) * FNV_PRIME
            return h
        }
    }
}
