package com.xaxaxax.moonclicker.overlay

import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.ScriptLogExporter
import com.xaxaxax.moonclicker.vision.ColorSyntaxHelper
import com.xaxaxax.moonclicker.vision.ParsedRgb
import kotlin.math.min
import kotlin.math.roundToInt

/** 悬浮窗展开面板模式：多屏画面预览 / 实时日志控制台 / 实时取色器。 */
enum class FloatingPanelMode(val label: String) {
    PREVIEW("画面"),
    LOGS("日志"),
    COLOR_PICKER("取色"),
}

/** 悬浮窗日志面板快捷过滤级别。 */
enum class FloatingLogFilter(val label: String, val keyword: String) {
    ALL("全部", ""),
    ERROR("仅错误", "ERROR"),
    SCHEDULER("调度", "SCHEDULER"),
}

/** 单次取色采样点（使用真实帧分辨率坐标）。 */
data class FloatingColorSample(
    val x: Int,
    val y: Int,
    val rgb: ParsedRgb,
)

/**
 * 悬浮窗实时日志控制台状态管理器：
 * - 统一复用 [PersistentLogStore] 与 [ScriptLogExporter]，与 App 详情页和 MCP 共享同一日志源；
 * - 支持暂停滚动（冻结当前视图快照）、快捷级别/关键词过滤、导出复制文本与对称清空。
 */
class FloatingLogConsoleController(
    private val logStore: PersistentLogStore,
    private val maxLines: Int = 120,
) {
    var filter: FloatingLogFilter = FloatingLogFilter.ALL
        private set

    var customKeyword: String = ""
        private set

    var scrollPaused: Boolean = false
        private set

    private var frozenLines: List<String> = emptyList()
    private var lastLoadedLines: List<String> = emptyList()

    fun setFilter(next: FloatingLogFilter) {
        filter = next
    }

    fun setCustomKeyword(keyword: String) {
        customKeyword = keyword.trim()
    }

    fun toggleScrollPaused(): Boolean {
        scrollPaused = !scrollPaused
        if (scrollPaused) {
            frozenLines = lastLoadedLines
        }
        return scrollPaused
    }

    fun resetScrollPaused() {
        scrollPaused = false
        frozenLines = emptyList()
    }

    /** 拉取当前脚本可见日志（若暂停滚动则返回冻结快照）。 */
    fun loadVisibleLines(scriptId: String?): List<String> {
        if (scriptId.isNullOrBlank()) {
            lastLoadedLines = emptyList()
            return emptyList()
        }
        if (scrollPaused) {
            return applyFilters(frozenLines)
        }
        val raw = logStore.readLines(scriptId, limit = maxLines)
        lastLoadedLines = raw
        return applyFilters(raw)
    }

    /** 对称清空：清理持久日志并同步重置冻结快照。 */
    fun clear(scriptId: String?) {
        if (!scriptId.isNullOrBlank()) {
            logStore.clear(scriptId)
        }
        lastLoadedLines = emptyList()
        frozenLines = emptyList()
    }

    fun formatCopyText(scriptName: String, scriptId: String): String {
        val visible = loadVisibleLines(scriptId)
        return ScriptLogExporter.formatExportText(
            scriptName = scriptName,
            scriptId = scriptId,
            lines = visible,
        )
    }

    private fun applyFilters(lines: List<String>): List<String> {
        var result = when (filter) {
            FloatingLogFilter.ALL -> lines
            FloatingLogFilter.ERROR -> lines.filter {
                it.contains("ERROR", ignoreCase = true) ||
                    it.contains("[错误]") ||
                    it.contains("FAIL", ignoreCase = true)
            }
            FloatingLogFilter.SCHEDULER -> lines.filter {
                it.contains("SCHEDULER", ignoreCase = true) ||
                    it.contains("EVENT", ignoreCase = true) ||
                    it.contains("定时")
            }
        }
        if (customKeyword.isNotBlank()) {
            result = ScriptLogExporter.filterLines(result, customKeyword)
        }
        return result
    }
}

/**
 * 悬浮窗实时取色器状态与坐标映射器：
 * - 精准处理 `ImageView.ScaleType.FIT_CENTER` 留白黑边，将悬浮窗触控点映射到原始帧像素坐标；
 * - 复用 [ColorSyntaxHelper.formatMultiColorLuaSnippet] 生成与 Native `color.find` 100% 对齐的 Lua 代码片段。
 */
class FloatingColorPickerController(
    private val maxSamples: Int = 8,
) {
    private val _samples = mutableListOf<FloatingColorSample>()
    val samples: List<FloatingColorSample> get() = _samples.toList()

    var lastSample: FloatingColorSample? = null
        private set

    fun addSample(x: Int, y: Int, argbPixel: Int): FloatingColorSample {
        val rgb = ParsedRgb(
            r = (argbPixel ushr 16) and 0xFF,
            g = (argbPixel ushr 8) and 0xFF,
            b = argbPixel and 0xFF,
        )
        val sample = FloatingColorSample(x = x, y = y, rgb = rgb)
        lastSample = sample
        if (_samples.size >= maxSamples) {
            _samples.removeAt(0)
        }
        _samples.add(sample)
        return sample
    }

    fun undoLast(): Boolean {
        if (_samples.isEmpty()) return false
        _samples.removeAt(_samples.lastIndex)
        lastSample = _samples.lastOrNull()
        return true
    }

    fun clear() {
        _samples.clear()
        lastSample = null
    }

    /** 生成标准 `color.find(...)` Lua 多点找色代码片段；无采样点时返回 null。 */
    fun buildLuaSnippet(tolerance: Int = 16): String? {
        if (_samples.isEmpty()) return null
        val triples = _samples.map { Triple(it.x, it.y, it.rgb) }
        return ColorSyntaxHelper.formatMultiColorLuaSnippet(triples, tolerance = tolerance)
    }

    companion object {
        /**
         * 将 `FIT_CENTER` 缩放的预览 View 局部触摸坐标 `(touchX, touchY)` 转换为真实帧像素坐标 `(frameX, frameY)`。
         * 若点击在黑边留白区之外，自动钳位到有效画面边界，防止越界异常。
         */
        fun mapFitCenterTouchToPixel(
            touchX: Float,
            touchY: Float,
            viewWidth: Int,
            viewHeight: Int,
            bitmapWidth: Int,
            bitmapHeight: Int,
            logicalFrameWidth: Int = bitmapWidth,
            logicalFrameHeight: Int = bitmapHeight,
        ): Pair<Pair<Int, Int>, Pair<Int, Int>>? {
            if (viewWidth <= 0 || viewHeight <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0) return null
            val scale = min(viewWidth.toFloat() / bitmapWidth, viewHeight.toFloat() / bitmapHeight)
            val drawnW = bitmapWidth * scale
            val drawnH = bitmapHeight * scale
            val offsetX = (viewWidth - drawnW) / 2f
            val offsetY = (viewHeight - drawnH) / 2f

            val normX = ((touchX - offsetX) / drawnW).coerceIn(0f, 1f)
            val normY = ((touchY - offsetY) / drawnH).coerceIn(0f, 1f)

            val bmpX = (normX * (bitmapWidth - 1)).roundToInt().coerceIn(0, bitmapWidth - 1)
            val bmpY = (normY * (bitmapHeight - 1)).roundToInt().coerceIn(0, bitmapHeight - 1)

            val targetW = logicalFrameWidth.coerceAtLeast(1)
            val targetH = logicalFrameHeight.coerceAtLeast(1)
            val frameX = (normX * (targetW - 1)).roundToInt().coerceIn(0, targetW - 1)
            val frameY = (normY * (targetH - 1)).roundToInt().coerceIn(0, targetH - 1)

            return (bmpX to bmpY) to (frameX to frameY)
        }
    }
}
