package com.xaxaxax.moonclicker.vision

import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * 线程安全的单帧内存缓存快照（RGBA_8888，一帧多用，零历史队列）。
 */
data class FrameBuffer(
    val width: Int,
    val height: Int,
    val stride: Int,
    val frameId: Long,
    val timestampMs: Long,
    val buffer: ByteBuffer,
    val locked: Boolean,
    val reused: Boolean,
) {
    val isValid: Boolean
        get() {
            if (width <= 0 || height <= 0) return false
            val minStride = width.toLong() * 4L
            if (stride.toLong() < minStride) return false
            val requiredBytes = height.toLong() * stride.toLong()
            if (requiredBytes <= 0L || requiredBytes > SingleFrameCache.MAX_FRAME_BYTES) return false
            return buffer.capacity().toLong() >= requiredBytes
        }
}

/**
 * `screen.capture()` 返回的帧元数据。
 */
data class ScreenCaptureInfo(
    val width: Int,
    val height: Int,
    val frameId: Long,
)

/**
 * RGB 像素结构。
 */
data class RgbColor(
    val r: Int,
    val g: Int,
    val b: Int,
) {
    companion object {
        fun parseHex(raw: String): RgbColor {
            val clean = raw.trim().removePrefix("#").removePrefix("0x").removePrefix("0X")
            require(clean.length == 6 && clean.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
                "Invalid hex color: $raw"
            }
            val rgb = clean.toInt(16)
            return RgbColor(
                r = (rgb ushr 16) and 0xFF,
                g = (rgb ushr 8) and 0xFF,
                b = rgb and 0xFF,
            )
        }
    }
}

/**
 * 找色命中坐标。
 */
data class PixelPoint(val x: Int, val y: Int)

/**
 * 最新一帧像素源（例如 ImageReader / 截屏回调）；仅在需要刷新时调用。
 */
data class RawRgbaFrame(
    val width: Int,
    val height: Int,
    val stride: Int,
    val rotation: Int = 0,
    val timestampMs: Long = System.currentTimeMillis(),
    val pixels: ByteArray,
)

/**
 * 单帧内存缓存控制器（一帧多用）：
 * - 仅保留最新 1 帧并复用同一块 ByteBuffer 内存，避免 GC 抖动和 OOM；
 * - 分辨率变化或屏幕旋转时自动重分配 buffer 并重置 locked = false；
 * - 脚本结束/停止/异常时调用 [unlock] 兜底释放锁定，或调用 [clear] 对称释放底层缓冲。
 */
class SingleFrameCache(
    private val acquireLatest: () -> RawRgbaFrame?,
) {
    private val lock = Any()
    private var width: Int = 0
    private var height: Int = 0
    private var stride: Int = 0
    private var rotation: Int = 0
    private var frameId: Long = 0L
    private var timestampMs: Long = 0L
    private var locked: Boolean = false
    private var backingArray: ByteArray = ByteArray(0)
    private var backingBuffer: ByteBuffer = ByteBuffer.wrap(backingArray)

    /**
     * 核心取帧逻辑：
     * 1. `!forceRefresh && locked && buffer 有效` -> 直接复用现有缓存（`reused = true`），不触发抓帧；
     * 2. 否则抓最新帧拷贝进复用 buffer，`frameId++`，`reused = false`；
     * 3. 若分辨率或旋转变化，重分配 buffer 并重置 `locked = false`。
     */
    fun getActiveFrame(forceRefresh: Boolean): FrameBuffer? = synchronized(lock) {
        getActiveFrameLocked(forceRefresh)
    }

    /**
     * 在互斥锁保护下读取当前活跃帧，杜绝并发刷新时的半帧撕裂（torn read）且不额外拷贝整图。
     */
    fun <T> withActiveFrame(forceRefresh: Boolean = false, block: (FrameBuffer) -> T): T? = synchronized(lock) {
        val frame = getActiveFrameLocked(forceRefresh) ?: return null
        block(frame)
    }

    private fun getActiveFrameLocked(forceRefresh: Boolean): FrameBuffer? {
        val currentRequired = height.toLong() * stride.toLong()
        val valid = width > 0 && height > 0 &&
            stride.toLong() >= width.toLong() * 4L &&
            currentRequired in 1L..MAX_FRAME_BYTES &&
            backingArray.size.toLong() >= currentRequired
        if (!forceRefresh && locked && valid) {
            return FrameBuffer(
                width = width,
                height = height,
                stride = stride,
                frameId = frameId,
                timestampMs = timestampMs,
                buffer = backingBuffer.asReadOnlyBuffer(),
                locked = true,
                reused = true,
            )
        }

        val raw = acquireLatest() ?: return if (valid) {
            FrameBuffer(
                width = width,
                height = height,
                stride = stride,
                frameId = frameId,
                timestampMs = timestampMs,
                buffer = backingBuffer.asReadOnlyBuffer(),
                locked = locked,
                reused = true,
            )
        } else {
            null
        }

        if (raw.width <= 0 || raw.height <= 0) return null
        val minStride = raw.width.toLong() * 4L
        if (raw.stride.toLong() < minStride) return null
        val requiredBytesLong = raw.height.toLong() * raw.stride.toLong()
        if (requiredBytesLong <= 0L || requiredBytesLong > MAX_FRAME_BYTES || raw.pixels.size.toLong() < requiredBytesLong) {
            return null
        }
        val requiredBytes = requiredBytesLong.toInt()

        val geometryChanged = (width != 0 && height != 0) &&
            (raw.width != width || raw.height != height || raw.stride != stride || raw.rotation != rotation)
        if (geometryChanged) {
            locked = false
        }

        if (backingArray.size < requiredBytes || geometryChanged) {
            backingArray = ByteArray(requiredBytes)
            backingBuffer = ByteBuffer.wrap(backingArray)
        }

        System.arraycopy(raw.pixels, 0, backingArray, 0, requiredBytes)
        width = raw.width
        height = raw.height
        stride = raw.stride
        rotation = raw.rotation
        timestampMs = raw.timestampMs
        frameId++

        return FrameBuffer(
            width = width,
            height = height,
            stride = stride,
            frameId = frameId,
            timestampMs = timestampMs,
            buffer = backingBuffer.asReadOnlyBuffer(),
            locked = locked,
            reused = false,
        )
    }

    /** `screen.keep_frame(true/false)`：true 时立刻强刷一帧并锁定；false 时解除锁定。 */
    fun keepFrame(enable: Boolean): FrameBuffer? = synchronized(lock) {
        if (!enable) {
            locked = false
            return null
        }
        val frame = getActiveFrameLocked(forceRefresh = true) ?: return null
        locked = true
        return frame.copy(locked = true)
    }

    /** `screen.capture()`：强制抓取最新帧并返回 `{ width, height, frame_id }`。 */
    fun capture(): ScreenCaptureInfo? {
        val frame = getActiveFrame(forceRefresh = true) ?: return null
        return ScreenCaptureInfo(width = frame.width, height = frame.height, frameId = frame.frameId)
    }

    /** 安全兜底：脚本结束、手动停止、抛异常或旋转时强制解除锁定。 */
    fun unlock() = synchronized(lock) {
        locked = false
    }

    /** 对称释放单帧缓存内存并复位几何与锁定状态（如会话销毁时）。 */
    fun clear() = synchronized(lock) {
        locked = false
        width = 0
        height = 0
        stride = 0
        rotation = 0
        timestampMs = 0L
        backingArray = ByteArray(0)
        backingBuffer = ByteBuffer.wrap(backingArray)
    }

    fun isLocked(): Boolean = synchronized(lock) { locked }

    /** 直接按 `y * stride + x * 4` 偏移读取 RGBA 像素，不拷贝整图。 */
    fun getColor(x: Int, y: Int): RgbColor? = synchronized(lock) {
        val frame = getActiveFrameLocked(forceRefresh = false) ?: return null
        if (x !in 0 until frame.width || y !in 0 until frame.height) return null
        val offset = y * frame.stride + x * 4
        val buf = frame.buffer
        RgbColor(
            r = buf.get(offset).toInt() and 0xFF,
            g = buf.get(offset + 1).toInt() and 0xFF,
            b = buf.get(offset + 2).toInt() and 0xFF,
        )
    }

    /** 直接按 `y * stride + x * 4` 扫描找色，不拷贝整图。 */
    fun findColor(
        target: RgbColor,
        tolerance: Int = 10,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        step: Int = 1,
    ): PixelPoint? = findAllColors(target, tolerance, roiX, roiY, roiW, roiH, step, limit = 1).firstOrNull()

    /** 直接按 `y * stride + x * 4` 查找所有匹配色点，不拷贝整图。 */
    fun findAllColors(
        target: RgbColor,
        tolerance: Int = 10,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        step: Int = 1,
        limit: Int = 100,
    ): List<PixelPoint> = synchronized(lock) {
        if (roiW <= 0 || roiH <= 0) return emptyList()
        val frame = getActiveFrameLocked(forceRefresh = false) ?: return emptyList()
        val tol = tolerance.coerceIn(0, 255)
        val safeStep = step.coerceAtLeast(1)
        val safeLimit = limit.coerceIn(1, MAX_FIND_COLORS_LIMIT)
        val x0 = roiX.coerceIn(0, frame.width)
        val y0 = roiY.coerceIn(0, frame.height)
        val x1 = (roiX.toLong() + roiW.toLong()).coerceIn(0L, frame.width.toLong()).toInt()
        val y1 = (roiY.toLong() + roiH.toLong()).coerceIn(0L, frame.height.toLong()).toInt()
        if (x0 >= x1 || y0 >= y1) return emptyList()

        val buf = frame.buffer
        val hits = ArrayList<PixelPoint>(minOf(16, safeLimit))
        var y = y0
        while (y < y1) {
            val rowBase = y * frame.stride
            var x = x0
            while (x < x1) {
                val off = rowBase + x * 4
                val r = buf.get(off).toInt() and 0xFF
                val g = buf.get(off + 1).toInt() and 0xFF
                val b = buf.get(off + 2).toInt() and 0xFF
                if (abs(r - target.r) <= tol && abs(g - target.g) <= tol && abs(b - target.b) <= tol) {
                    hits.add(PixelPoint(x, y))
                    if (hits.size >= safeLimit) return hits
                }
                x += safeStep
            }
            y += safeStep
        }
        hits
    }

    /**
     * 轮询等待画面（或指定 ROI）连续静止达到 [stableMs]（M1-9：`vision.wait_stable`）。
     * 每次采样在互斥锁内强制刷新并仅快照 ROI 字节，与单帧原地复用缓冲完全兼容。
     */
    fun waitStable(
        stableMs: Long = FrameMotionDetector.DEFAULT_STABLE_MS,
        timeoutMs: Long = FrameMotionDetector.DEFAULT_TIMEOUT_MS,
        pollIntervalMs: Long = FrameMotionDetector.DEFAULT_POLL_INTERVAL_MS,
        maxDiffRatio: Double = FrameMotionDetector.DEFAULT_MAX_DIFF_RATIO,
        pixelThreshold: Int = FrameMotionDetector.DEFAULT_PIXEL_THRESHOLD,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        step: Int = FrameMotionDetector.DEFAULT_STEP,
        isCancelled: () -> Boolean = { false },
        clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
        sleepMs: (Long) -> Unit = { Thread.sleep(it) },
    ): WaitStableResult = FrameMotionDetector.waitStable(
        sampleRoi = { rx, ry, rw, rh ->
            withActiveFrame(forceRefresh = true) { frame ->
                FrameMotionDetector.captureRoiSnapshot(frame, rx, ry, rw, rh)
            }
        },
        stableMs = stableMs,
        timeoutMs = timeoutMs,
        pollIntervalMs = pollIntervalMs,
        maxDiffRatio = maxDiffRatio,
        pixelThreshold = pixelThreshold,
        roiX = roiX,
        roiY = roiY,
        roiW = roiW,
        roiH = roiH,
        step = step,
        isCancelled = isCancelled,
        clockMs = clockMs,
        sleepMs = sleepMs,
    )

    /** 在当前活跃帧（遵循 keep_frame 锁）中按 HSV 范围找首个命中色点（M1-7）。 */
    fun findHsv(
        range: HsvRange,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        step: Int = 1,
    ): PixelPoint? = findAllHsv(range, roiX, roiY, roiW, roiH, step, limit = 1).firstOrNull()

    /** 在当前活跃帧（遵循 keep_frame 锁）中按 HSV 范围找全部命中色点（M1-7）。 */
    fun findAllHsv(
        range: HsvRange,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        step: Int = 1,
        limit: Int = 100,
    ): List<PixelPoint> = withActiveFrame(forceRefresh = false) { frame ->
        HsvColorMatcher.findAllHsv(frame, range, roiX, roiY, roiW, roiH, step, limit)
    }.orEmpty()

    /** 统计当前活跃帧指定 ROI 内匹配目标 RGB 容差的像素占比（M1-7：`vision.color_ratio`）。 */
    fun colorRatio(
        target: RgbColor,
        tolerance: Int = 16,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        step: Int = 1,
    ): ColorRatioResult? = withActiveFrame(forceRefresh = false) { frame ->
        HsvColorMatcher.computeColorRatio(frame, target, tolerance, roiX, roiY, roiW, roiH, step)
    }

    /** 统计当前活跃帧指定 ROI 内命中 HSV 范围的像素占比（M1-7，抗光照阴影变化）。 */
    /** 在当前活动帧的锁内执行透明通道掩码找图（共享 keep_frame 缓存，零整图拷贝）。 */
    fun findTemplateMasked(
        template: RgbaTemplate,
        threshold: Double = 0.85,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        alphaThreshold: Int = AlphaMaskTemplateMatcher.DEFAULT_ALPHA_THRESHOLD,
        step: Int = 1,
    ): TemplateMatchHit? = withActiveFrame(forceRefresh = false) { frame ->
        val w = if (roiW == Int.MAX_VALUE) frame.width else roiW
        val h = if (roiH == Int.MAX_VALUE) frame.height else roiH
        AlphaMaskTemplateMatcher.matchBest(
            frame = frame,
            template = template,
            threshold = threshold,
            roiX = roiX,
            roiY = roiY,
            roiW = w,
            roiH = h,
            alphaThreshold = alphaThreshold,
            step = step,
        )
    }

    /** 在当前活动帧的锁内执行多目标透明通道掩码找图（带 NMS 去重）。 */
    fun findAllTemplatesMasked(
        template: RgbaTemplate,
        threshold: Double = 0.85,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        alphaThreshold: Int = AlphaMaskTemplateMatcher.DEFAULT_ALPHA_THRESHOLD,
        step: Int = 1,
        limit: Int = 20,
    ): List<TemplateMatchHit> = withActiveFrame(forceRefresh = false) { frame ->
        val w = if (roiW == Int.MAX_VALUE) frame.width else roiW
        val h = if (roiH == Int.MAX_VALUE) frame.height else roiH
        AlphaMaskTemplateMatcher.findAll(
            frame = frame,
            template = template,
            threshold = threshold,
            roiX = roiX,
            roiY = roiY,
            roiW = w,
            roiH = h,
            alphaThreshold = alphaThreshold,
            step = step,
            limit = limit,
        )
    } ?: emptyList()

    fun hsvColorRatio(
        range: HsvRange,
        roiX: Int = 0,
        roiY: Int = 0,
        roiW: Int = Int.MAX_VALUE,
        roiH: Int = Int.MAX_VALUE,
        step: Int = 1,
    ): ColorRatioResult? = withActiveFrame(forceRefresh = false) { frame ->
        HsvColorMatcher.computeHsvColorRatio(frame, range, roiX, roiY, roiW, roiH, step)
    }

    companion object {
        /** 单帧最大允许 64MB RGBA 内存预算，防止畸形尺寸或整数溢出导致 OOM。 */
        const val MAX_FRAME_BYTES: Long = 64L * 1024L * 1024L

        /** 单次 `findAllColors` 返回点数上限，防止全屏高容差扫描撑爆内存。 */
        const val MAX_FIND_COLORS_LIMIT: Int = 10_000
    }
}
