package com.xaxaxax.moonclicker.overlay

import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToLong

data class FloatingHudSnapshot(
    val fps: Double = 0.0,
    val lastFrameLatencyMs: Long = 0L,
    val lastVisionOpName: String = "",
    val lastVisionOpMs: Long = 0L,
    val avgVisionOpMs: Long = 0L,
    val visionOpCount: Int = 0,
    val isScriptRunning: Boolean = false,
    val isScriptPaused: Boolean = false,
    val runningScriptName: String? = null,
    val elapsedMs: Long = 0L,
) {
    /** 收起态悬浮胶囊单行紧凑 HUD 文案。 */
    fun formatCompactCapsuleText(): String {
        val parts = mutableListOf<String>()
        if (isScriptRunning) {
            val prefix = if (isScriptPaused) "⏸" else ""
            parts += "$prefix${FloatingHudMetrics.formatElapsed(elapsedMs)}"
        }
        if (fps.isFinite() && fps > 0.05) {
            parts += String.format(Locale.US, "%.1ffps", fps)
        }
        if (lastVisionOpMs > 0L) {
            parts += "${lastVisionOpMs}ms"
        }
        return if (parts.isEmpty()) "HUD" else parts.joinToString("·")
    }

    /** 展开态卡片顶栏详细 HUD 文案。 */
    fun formatExpandedHudLine(): String {
        val fpsText = if (fps.isFinite() && fps > 0.05) String.format(Locale.US, "%.1f", fps) else "--"
        val frameText = if (lastFrameLatencyMs > 0L) "${lastFrameLatencyMs}ms" else "--"
        val visionText = when {
            lastVisionOpMs > 0L && lastVisionOpName.isNotBlank() ->
                "$lastVisionOpName ${lastVisionOpMs}ms(均${avgVisionOpMs}ms)"
            lastVisionOpMs > 0L ->
                "${lastVisionOpMs}ms(均${avgVisionOpMs}ms)"
            else -> "--"
        }
        val runText = when {
            isScriptRunning && isScriptPaused -> "暂停 ${FloatingHudMetrics.formatElapsed(elapsedMs)}"
            isScriptRunning -> "运行 ${FloatingHudMetrics.formatElapsed(elapsedMs)}"
            else -> "待机"
        }
        return "FPS $fpsText · 帧 $frameText · 识别 $visionText · $runText"
    }
}

/**
 * 悬浮窗实时 FPS 与脚本耗时 HUD 遥测聚合器（M4-9）。
 *
 * - 滑动时间窗统计实时画面预览帧率与单帧抓取耗时；
 * - 记录单次找图/找色/OCR 耗时与滑动均值，并支持从脚本日志自动解析耗时指标；
 * - 精确累计脚本运行计时（支持暂停冻结、恢复续计、停止对称清零）。
 */
@Singleton
class FloatingHudMetrics @Inject constructor() {

    private val lock = Any()
    private val frameTimestamps = ArrayDeque<Long>()
    private val visionLatencies = ArrayDeque<Long>()

    private var lastFrameLatencyMs: Long = 0L
    private var lastVisionOpName: String = ""
    private var lastVisionOpMs: Long = 0L
    private var totalVisionOpCount: Int = 0

    private var scriptRunning: Boolean = false
    private var scriptPaused: Boolean = false
    private var scriptName: String? = null
    private var accumulatedRunMs: Long = 0L
    private var activeSegmentStartMs: Long = 0L

    fun recordFrameCapture(
        captureLatencyMs: Long,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            lastFrameLatencyMs = captureLatencyMs.coerceAtLeast(0L)
            // 防壁钟回拨（NTP 校时）破坏滑动时间窗单调性导致虚假超高 FPS
            if (frameTimestamps.isNotEmpty() && nowMs < frameTimestamps.last()) {
                frameTimestamps.clear()
            }
            frameTimestamps.addLast(nowMs)
            pruneOldFramesLocked(nowMs)
        }
    }

    fun recordVisionOp(
        opName: String,
        durationMs: Long,
    ) {
        if (durationMs < 0L) return
        synchronized(lock) {
            lastVisionOpName = opName.trim().take(12)
            lastVisionOpMs = durationMs
            totalVisionOpCount += 1
            visionLatencies.addLast(durationMs)
            while (visionLatencies.size > MAX_VISION_SAMPLES) {
                visionLatencies.removeFirst()
            }
        }
    }

    /**
     * 尝试从脚本日志行提取单次找图/找色/OCR 耗时（如 `ocr 42ms`、`find_image 耗时 18ms`）。
     * 返回是否命中并更新了 HUD 指标。
     */
    fun ingestLogLine(line: String): Boolean {
        val parsed = parseTimingFromLogLine(line) ?: return false
        recordVisionOp(parsed.first, parsed.second)
        return true
    }

    fun onScriptRunStateChanged(
        running: Boolean,
        paused: Boolean,
        runningScriptName: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        synchronized(lock) {
            if (!running) {
                scriptRunning = false
                scriptPaused = false
                scriptName = null
                accumulatedRunMs = 0L
                activeSegmentStartMs = 0L
                return
            }

            val switchedScript = scriptRunning &&
                runningScriptName != null &&
                scriptName != null &&
                scriptName != runningScriptName
            if (!scriptRunning || switchedScript) {
                scriptRunning = true
                scriptPaused = paused
                scriptName = runningScriptName
                accumulatedRunMs = 0L
                activeSegmentStartMs = if (paused) 0L else nowMs
                return
            }

            if (runningScriptName != null) {
                scriptName = runningScriptName
            }

            if (!scriptPaused && paused) {
                // 运行 -> 暂停：结算当前活跃段
                if (activeSegmentStartMs > 0L) {
                    accumulatedRunMs += (nowMs - activeSegmentStartMs).coerceAtLeast(0L)
                }
                activeSegmentStartMs = 0L
                scriptPaused = true
            } else if (scriptPaused && !paused) {
                // 暂停 -> 恢复：开启新活跃段
                activeSegmentStartMs = nowMs
                scriptPaused = false
            }
        }
    }

    fun snapshot(nowMs: Long = System.currentTimeMillis()): FloatingHudSnapshot {
        synchronized(lock) {
            pruneOldFramesLocked(nowMs)
            val fps = computeFpsLocked()
            val avgVision = if (visionLatencies.isEmpty()) {
                0L
            } else {
                (visionLatencies.sum().toDouble() / visionLatencies.size).roundToLong()
            }
            val elapsed = computeElapsedLocked(nowMs)
            return FloatingHudSnapshot(
                fps = fps,
                lastFrameLatencyMs = lastFrameLatencyMs,
                lastVisionOpName = lastVisionOpName,
                lastVisionOpMs = lastVisionOpMs,
                avgVisionOpMs = avgVision,
                visionOpCount = totalVisionOpCount,
                isScriptRunning = scriptRunning,
                isScriptPaused = scriptPaused,
                runningScriptName = scriptName,
                elapsedMs = elapsed,
            )
        }
    }

    /** 对称清空全部采样窗口与运行计时器。 */
    fun resetMetrics() {
        synchronized(lock) {
            frameTimestamps.clear()
            visionLatencies.clear()
            lastFrameLatencyMs = 0L
            lastVisionOpName = ""
            lastVisionOpMs = 0L
            totalVisionOpCount = 0
            scriptRunning = false
            scriptPaused = false
            scriptName = null
            accumulatedRunMs = 0L
            activeSegmentStartMs = 0L
        }
    }

    private fun pruneOldFramesLocked(nowMs: Long) {
        val cutoff = nowMs - FPS_WINDOW_MS
        while (frameTimestamps.isNotEmpty() && frameTimestamps.first() < cutoff) {
            frameTimestamps.removeFirst()
        }
        while (frameTimestamps.size > MAX_FRAME_SAMPLES) {
            frameTimestamps.removeFirst()
        }
    }

    private fun computeFpsLocked(): Double {
        if (frameTimestamps.size < 2) return 0.0
        val spanMs = (frameTimestamps.last() - frameTimestamps.first()).coerceAtLeast(1L)
        return ((frameTimestamps.size - 1) * 1000.0) / spanMs.toDouble()
    }

    private fun computeElapsedLocked(nowMs: Long): Long {
        if (!scriptRunning) return 0L
        val currentSegment = if (!scriptPaused && activeSegmentStartMs > 0L) {
            (nowMs - activeSegmentStartMs).coerceAtLeast(0L)
        } else {
            0L
        }
        return accumulatedRunMs + currentSegment
    }

    companion object {
        private const val FPS_WINDOW_MS = 5_000L
        private const val MAX_FRAME_SAMPLES = 24
        private const val MAX_VISION_SAMPLES = 20
        private const val MAX_LOG_LINE_SCAN_CHARS = 512

        private val TIMING_REGEX = Regex(
            """(?i)\b(ocr|find_image|find_color|find_multi_color|vision|match|detect)\b[^\n\r]{0,32}?(\d+(?:\.\d+)?)\s*ms\b""",
        )
        private val CN_TIMING_REGEX = Regex(
            """(找图|找色|识别|OCR|耗时)\s*[:=：]?\s*(\d+(?:\.\d+)?)\s*ms""",
            RegexOption.IGNORE_CASE,
        )

        fun parseTimingFromLogLine(line: String): Pair<String, Long>? {
            if (line.isBlank()) return null
            val sample = if (line.length > MAX_LOG_LINE_SCAN_CHARS) line.substring(0, MAX_LOG_LINE_SCAN_CHARS) else line
            val en = TIMING_REGEX.find(sample)
            if (en != null) {
                val op = normalizeOpLabel(en.groupValues[1])
                val parsed = en.groupValues[2].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
                if (parsed in 0.0..60_000.0) return op to parsed.roundToLong()
            }
            val cn = CN_TIMING_REGEX.find(sample)
            if (cn != null) {
                val op = normalizeOpLabel(cn.groupValues[1])
                val parsed = cn.groupValues[2].toDoubleOrNull()?.takeIf { it.isFinite() } ?: return null
                if (parsed in 0.0..60_000.0) return op to parsed.roundToLong()
            }
            return null
        }

        private fun normalizeOpLabel(raw: String): String = when (raw.lowercase(Locale.US)) {
            "ocr" -> "OCR"
            "find_image", "找图", "match" -> "找图"
            "find_color", "find_multi_color", "找色" -> "找色"
            "vision", "detect", "识别", "耗时" -> "识别"
            else -> raw.take(8)
        }

        fun formatElapsed(durationMs: Long): String {
            val totalSec = (durationMs.coerceAtLeast(0L)) / 1000L
            val h = totalSec / 3600L
            val m = (totalSec % 3600L) / 60L
            val s = totalSec % 60L
            return if (h > 0L) {
                String.format(Locale.US, "%d:%02d:%02d", h, m, s)
            } else {
                String.format(Locale.US, "%02d:%02d", m, s)
            }
        }
    }
}
