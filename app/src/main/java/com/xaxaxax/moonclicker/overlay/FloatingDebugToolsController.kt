package com.xaxaxax.moonclicker.overlay

import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.ScriptAssetInfo
import com.xaxaxax.moonclicker.script.ScriptAssetRepository
import com.xaxaxax.moonclicker.script.ScriptLogExporter
import com.xaxaxax.moonclicker.script.TemplateRoi
import com.xaxaxax.moonclicker.vision.ColorSyntaxHelper
import com.xaxaxax.moonclicker.vision.ParsedRgb
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 悬浮窗展开面板模式：多屏画面预览 / 实时日志控制台 / 实时取色器 / 区域框选裁剪。 */
enum class FloatingPanelMode(val label: String) {
    PREVIEW("画面"),
    LOGS("日志"),
    COLOR_PICKER("取色"),
    REGION_CROP("框选"),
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

/** 位图空间裁剪矩形（像素坐标）。 */
data class FloatingCropRect(
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
)

/** 悬浮窗区域框选结果：包含预览视图绘制框、位图裁剪框与逻辑分辨率 ROI。 */
data class FloatingCropSelection(
    val viewLeft: Float,
    val viewTop: Float,
    val viewRight: Float,
    val viewBottom: Float,
    val bitmapRect: FloatingCropRect,
    val roi: TemplateRoi,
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

/**
 * 悬浮窗区域框选截图与模板裁剪控制器（M4-6）：
 * - 精准处理 `FIT_CENTER` 预览留白黑边，将框选手势映射为位图裁剪区与逻辑坐标 [TemplateRoi]；
 * - 统一通过 [ScriptAssetRepository.writeTemplate] 写入脚本目录 PNG 与 `templates.json`，
 *   自动与 App 详情页、Lua `vision.find` 及 MCP `list_script_assets` 三端同步；
 * - 一键生成可直接粘贴到 Lua 的 ROI 表与 `vision.find(...)` 代码片段。
 */
class FloatingRegionCropController(
    private val minEdgePx: Int = 4,
) {
    var selection: FloatingCropSelection? = null
        private set

    var lastSavedTemplateName: String? = null
        private set

    fun updateDragSelection(
        startX: Float,
        startY: Float,
        endX: Float,
        endY: Float,
        viewWidth: Int,
        viewHeight: Int,
        bitmapWidth: Int,
        bitmapHeight: Int,
        logicalFrameWidth: Int = bitmapWidth,
        logicalFrameHeight: Int = bitmapHeight,
    ): FloatingCropSelection? {
        if (viewWidth <= 0 || viewHeight <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0) return null
        val scale = min(viewWidth.toFloat() / bitmapWidth, viewHeight.toFloat() / bitmapHeight)
        val drawnW = bitmapWidth * scale
        val drawnH = bitmapHeight * scale
        val offsetX = (viewWidth - drawnW) / 2f
        val offsetY = (viewHeight - drawnH) / 2f

        val clampedLeft = min(startX, endX).coerceIn(offsetX, offsetX + drawnW)
        val clampedTop = min(startY, endY).coerceIn(offsetY, offsetY + drawnH)
        val clampedRight = max(startX, endX).coerceIn(offsetX, offsetX + drawnW)
        val clampedBottom = max(startY, endY).coerceIn(offsetY, offsetY + drawnH)

        val p1 = FloatingColorPickerController.mapFitCenterTouchToPixel(
            touchX = clampedLeft,
            touchY = clampedTop,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            bitmapWidth = bitmapWidth,
            bitmapHeight = bitmapHeight,
            logicalFrameWidth = logicalFrameWidth,
            logicalFrameHeight = logicalFrameHeight,
        ) ?: return null
        val p2 = FloatingColorPickerController.mapFitCenterTouchToPixel(
            touchX = clampedRight,
            touchY = clampedBottom,
            viewWidth = viewWidth,
            viewHeight = viewHeight,
            bitmapWidth = bitmapWidth,
            bitmapHeight = bitmapHeight,
            logicalFrameWidth = logicalFrameWidth,
            logicalFrameHeight = logicalFrameHeight,
        ) ?: return null

        val bmpLeft = min(p1.first.first, p2.first.first)
        val bmpTop = min(p1.first.second, p2.first.second)
        val bmpRight = max(p1.first.first, p2.first.first)
        val bmpBottom = max(p1.first.second, p2.first.second)
        val bmpW = (bmpRight - bmpLeft + 1).coerceAtMost(bitmapWidth - bmpLeft)
        val bmpH = (bmpBottom - bmpTop + 1).coerceAtMost(bitmapHeight - bmpTop)

        val targetW = logicalFrameWidth.coerceAtLeast(1)
        val targetH = logicalFrameHeight.coerceAtLeast(1)
        val roiLeft = min(p1.second.first, p2.second.first)
        val roiTop = min(p1.second.second, p2.second.second)
        val roiRight = max(p1.second.first, p2.second.first)
        val roiBottom = max(p1.second.second, p2.second.second)
        val roiW = (roiRight - roiLeft + 1).coerceAtMost(targetW - roiLeft)
        val roiH = (roiBottom - roiTop + 1).coerceAtMost(targetH - roiTop)

        if (roiW < minEdgePx || roiH < minEdgePx || bmpW < 1 || bmpH < 1) {
            return null
        }

        val next = FloatingCropSelection(
            viewLeft = clampedLeft,
            viewTop = clampedTop,
            viewRight = clampedRight,
            viewBottom = clampedBottom,
            bitmapRect = FloatingCropRect(x = bmpLeft, y = bmpTop, w = bmpW, h = bmpH),
            roi = TemplateRoi(x = roiLeft, y = roiTop, w = roiW, h = roiH),
        )
        selection = next
        return next
    }

    fun clear() {
        selection = null
        lastSavedTemplateName = null
    }

    /** 生成标准 Lua ROI 表：`{ x = 120, y = 340, w = 88, h = 44 }`。 */
    fun formatRoiLuaTable(): String? {
        val r = selection?.roi ?: return null
        return "{ x = ${r.x}, y = ${r.y}, w = ${r.w}, h = ${r.h} }"
    }

    /** 生成与 Native `lua_vision_find` 100% 对齐的 Lua 找图代码片段。 */
    fun formatFindTemplateLuaSnippet(
        templateName: String? = lastSavedTemplateName,
        threshold: Float = 0.85f,
    ): String? {
        val roiTable = formatRoiLuaTable() ?: return null
        val safeName = templateName?.takeIf { it.isNotBlank() } ?: "template.png"
        val formattedThreshold = String.format(Locale.US, "%.2f", threshold.coerceIn(0.1f, 0.99f))
        return "vision.find({ image = \"$safeName\", threshold = $formattedThreshold, roi = $roiTable })"
    }

    /** 通过 [ScriptAssetRepository.writeTemplate] 原子保存裁剪模板 PNG 与 `templates.json` ROI。 */
    fun saveCroppedTemplate(
        scriptsRoot: File,
        scriptId: String,
        templateName: String,
        pngBytes: ByteArray,
        overwrite: Boolean = false,
    ): Result<ScriptAssetInfo> {
        val current = selection
            ?: return Result.failure(IllegalStateException("请先在画面上框选模板区域"))
        val res = ScriptAssetRepository.writeTemplate(
            scriptsRoot = scriptsRoot,
            scriptId = scriptId,
            name = templateName,
            roi = current.roi,
            pngBytes = pngBytes,
            overwrite = overwrite,
        )
        res.onSuccess { info ->
            lastSavedTemplateName = info.relativePath
        }
        return res
    }

    companion object {
        /** 生成符合 SafePath 规范的时间戳模板文件名（如 `crop_20261223_223500.png`）。 */
        fun nextTemplateFileName(nowMs: Long = System.currentTimeMillis()): String {
            val fmt = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)
            return "crop_${fmt.format(Date(nowMs))}.png"
        }

        /**
         * 将逻辑分辨率下的 [TemplateRoi] 精确映射到任意目标位图尺寸（例如高清全尺寸截图或缩放预览帧），
         * 确保 `Bitmap.createBitmap(src, x, y, w, h)` 绝不越界。
         */
        fun computeBitmapCropForLogicalRoi(
            roi: TemplateRoi,
            logicalFrameWidth: Int,
            logicalFrameHeight: Int,
            sourceBitmapWidth: Int,
            sourceBitmapHeight: Int,
        ): FloatingCropRect? {
            if (logicalFrameWidth <= 0 || logicalFrameHeight <= 0 ||
                sourceBitmapWidth <= 0 || sourceBitmapHeight <= 0 ||
                roi.w <= 0 || roi.h <= 0
            ) {
                return null
            }
            val scaleX = sourceBitmapWidth.toFloat() / logicalFrameWidth.toFloat()
            val scaleY = sourceBitmapHeight.toFloat() / logicalFrameHeight.toFloat()
            val x = (roi.x * scaleX).roundToInt().coerceIn(0, sourceBitmapWidth - 1)
            val y = (roi.y * scaleY).roundToInt().coerceIn(0, sourceBitmapHeight - 1)
            val w = (roi.w * scaleX).roundToInt().coerceIn(1, sourceBitmapWidth - x)
            val h = (roi.h * scaleY).roundToInt().coerceIn(1, sourceBitmapHeight - y)
            return FloatingCropRect(x = x, y = y, w = w, h = h)
        }
    }
}
