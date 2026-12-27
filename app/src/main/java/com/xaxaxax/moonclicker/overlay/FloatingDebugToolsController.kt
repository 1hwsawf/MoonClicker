package com.xaxaxax.moonclicker.overlay

import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.ScriptAssetInfo
import com.xaxaxax.moonclicker.script.ScriptAssetRepository
import com.xaxaxax.moonclicker.script.ScriptLogExporter
import com.xaxaxax.moonclicker.script.TemplateRoi
import com.xaxaxax.moonclicker.vision.ColorSyntaxHelper
import com.xaxaxax.moonclicker.vision.ParsedRgb
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.ArrayDeque
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** 悬浮窗展开面板模式：精简为多虚拟屏画面预览 / 实时日志 / 即时调参（移除取色、框选与节点拾取）。 */
enum class FloatingPanelMode(val label: String) {
    PREVIEW("画面"),
    LOGS("日志"),
    PARAMS("调参"),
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

/** 从无障碍/Shizuku 视窗树 JSON 解析出的单个 UI 节点。 */
data class FloatingUiNode(
    val id: String,
    val text: String,
    val desc: String,
    val className: String,
    val packageName: String,
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
    val clickable: Boolean,
    val enabled: Boolean,
    val visible: Boolean,
    val depth: Int,
) {
    val right: Int get() = (x.toLong() + w.toLong()).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
    val bottom: Int get() = (y.toLong() + h.toLong()).coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt()
    val rightLong: Long get() = x.toLong() + w.toLong()
    val bottomLong: Long get() = y.toLong() + h.toLong()
    val area: Long get() = w.toLong() * h.toLong()
    val shortClassName: String get() = className.substringAfterLast('.').ifBlank { "View" }
    val boundsText: String get() = "[$x,$y][$right,$bottom] (${w}×${h})"
}

/**
 * 悬浮窗实时日志控制台状态管理器：
 * - 统一复用 [PersistentLogStore] 与 [ScriptLogExporter]，与 App 详情页和 MCP 共享同一日志源；
 * - 支持暂停滚动（冻结当前视图快照）、快捷级别/关键词过滤、导出复制文本与对称清空。
 */
class FloatingLogConsoleController(
    private val logStore: PersistentLogStore,
    maxLines: Int = 120,
) {
    private val effectiveMaxLines: Int = maxLines.coerceAtLeast(1)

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
        val raw = logStore.readLines(scriptId, limit = effectiveMaxLines)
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
    maxSamples: Int = 8,
) {
    private val effectiveMaxSamples: Int = maxSamples.coerceAtLeast(1)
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
        if (_samples.size >= effectiveMaxSamples) {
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
         * 若点击在黑边留白区之外，自动钳位到有效画面边界，防止越界异常；非有限浮点直接返回 null。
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
            if (!touchX.isFinite() || !touchY.isFinite()) return null
            if (viewWidth <= 0 || viewHeight <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0) return null
            val scale = min(viewWidth.toFloat() / bitmapWidth, viewHeight.toFloat() / bitmapHeight)
            val drawnW = bitmapWidth * scale
            val drawnH = bitmapHeight * scale
            if (!drawnW.isFinite() || !drawnH.isFinite() || drawnW <= 0f || drawnH <= 0f) return null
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
    minEdgePx: Int = 4,
) {
    private val effectiveMinEdgePx: Int = minEdgePx.coerceAtLeast(1)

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
        if (!startX.isFinite() || !startY.isFinite() || !endX.isFinite() || !endY.isFinite()) return null
        if (viewWidth <= 0 || viewHeight <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0) return null
        val scale = min(viewWidth.toFloat() / bitmapWidth, viewHeight.toFloat() / bitmapHeight)
        val drawnW = bitmapWidth * scale
        val drawnH = bitmapHeight * scale
        if (!drawnW.isFinite() || !drawnH.isFinite() || drawnW <= 0f || drawnH <= 0f) return null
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

        if (roiW < effectiveMinEdgePx || roiH < effectiveMinEdgePx || bmpW < 1 || bmpH < 1) {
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

    /** 生成与 Native `lua_vision_find` 100% 对齐的 Lua 找图代码片段，防模板名 Lua 字符串注入与非有限阈值崩溃。 */
    fun formatFindTemplateLuaSnippet(
        templateName: String? = lastSavedTemplateName,
        threshold: Float = 0.85f,
    ): String? {
        val roiTable = formatRoiLuaTable() ?: return null
        val safeName = FloatingNodePickerController.escapeLuaString(
            templateName?.takeIf { it.isNotBlank() } ?: "template.png",
        )
        val validThreshold = if (threshold.isFinite()) threshold.coerceIn(0.1f, 0.99f) else 0.85f
        val formattedThreshold = String.format(Locale.US, "%.2f", validThreshold)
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

/**
 * 悬浮窗无障碍节点树实时拾取器（M4-7）：
 * - 直接解析 `MoonClickerAccessibilityService.dumpViewTreeJson()` / `svc.viewTree()` 标准 JSON；
 * - 按“最小包围面积优先 → 最深层级优先”命中点选屏幕元素，并支持向上步进切换父容器；
 * - 将命中节点反向投影至 `FIT_CENTER` 预览框绘制高亮边框，并一键生成与 Native `node.*` 100% 对齐的链式 Lua 代码。
 */
class FloatingNodePickerController {
    private val json = Json { ignoreUnknownKeys = true }

    private var nodes: List<FloatingUiNode> = emptyList()
    private var matchingStack: List<FloatingUiNode> = emptyList()
    private var stackCursor: Int = 0

    val nodeCount: Int get() = nodes.size

    var selectedNode: FloatingUiNode? = null
        private set

    /** 解析标准视窗树 JSON 并缓存所有可见有效节点（迭代式 DFS + 深度/节点数/体积上限防栈溢出与 OOM），返回加载节点总数。 */
    fun loadFromViewTreeJson(treeJson: String): Int {
        if (treeJson.length > MAX_TREE_JSON_CHARS) {
            Timber.w("FloatingNodePicker ignored oversized view tree JSON (%d chars)", treeJson.length)
            resetAll()
            return 0
        }
        val parsed = runCatching { json.parseToJsonElement(treeJson) }
            .onFailure { Timber.w(it, "FloatingNodePicker failed to parse view tree JSON") }
            .getOrNull()
        val out = mutableListOf<FloatingUiNode>()
        when (parsed) {
            is JsonArray -> {
                for (winEl in parsed) {
                    if (out.size >= MAX_NODES) break
                    val winObj = winEl as? JsonObject ?: continue
                    val pkg = winObj["package"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val root = winObj["root"] as? JsonObject
                    if (root != null) {
                        collectNodesIterative(root, pkg, out)
                    } else if (winObj.containsKey("x") && winObj.containsKey("w")) {
                        collectNodesIterative(winObj, pkg, out)
                    }
                }
            }
            is JsonObject -> {
                val pkg = parsed["package"]?.jsonPrimitive?.contentOrNull.orEmpty()
                val root = parsed["root"] as? JsonObject ?: parsed
                collectNodesIterative(root, pkg, out)
            }
            else -> {
                resetAll()
                return 0
            }
        }
        nodes = out
        clear()
        return out.size
    }

    /** 命中指定逻辑屏幕坐标下的最精确节点，并记录从内到外的父节点栈。 */
    fun pickAt(frameX: Int, frameY: Int): FloatingUiNode? {
        val fx = frameX.toLong()
        val fy = frameY.toLong()
        val hits = nodes.filter { n ->
            n.visible && fx >= n.x.toLong() && fx < n.rightLong && fy >= n.y.toLong() && fy < n.bottomLong
        }.sortedWith(
            compareBy<FloatingUiNode> { it.area }
                .thenByDescending { it.depth }
                .thenByDescending { if (it.id.isNotBlank() || it.text.isNotBlank() || it.desc.isNotBlank()) 1 else 0 }
                .thenByDescending { if (it.clickable) 1 else 0 },
        )
        matchingStack = hits
        stackCursor = 0
        selectedNode = hits.firstOrNull()
        return selectedNode
    }

    /** 向上步进选中当前命中点的外层父容器（到达最外层后回到最内层）。 */
    fun selectParent(): FloatingUiNode? {
        if (matchingStack.isEmpty()) return null
        stackCursor = (stackCursor + 1) % matchingStack.size
        selectedNode = matchingStack[stackCursor]
        return selectedNode
    }

    fun clear() {
        selectedNode = null
        matchingStack = emptyList()
        stackCursor = 0
    }

    fun resetAll() {
        clear()
        nodes = emptyList()
    }

    /** 展示 `id` / `text` / `desc` / `bounds` 紧凑摘要。 */
    fun formatInspectSummary(): String {
        val n = selectedNode ?: return "点画面拾取节点 · 已加载 ${nodes.size} 节点"
        val parts = mutableListOf<String>()
        if (n.id.isNotBlank()) parts += "id=${n.id.substringAfterLast('/')}"
        if (n.text.isNotBlank()) parts += "text=\"${n.text.take(18)}\""
        if (n.desc.isNotBlank()) parts += "desc=\"${n.desc.take(18)}\""
        if (parts.isEmpty()) parts += n.shortClassName
        val stackHint = if (matchingStack.size > 1) " [${stackCursor + 1}/${matchingStack.size}]" else ""
        return "${parts.joinToString(" · ")}$stackHint\nbounds=${n.boundsText}"
    }

    /**
     * 生成与 Native `NodeModule.h` (`node.*`) 100% 兼容的链式 Lua 代码片段；未选中节点返回 null。
     */
    fun buildNodeLuaSnippet(withClick: Boolean = true, timeoutMs: Int = 5000): String? {
        val n = selectedNode ?: return null
        val safeTimeout = timeoutMs.coerceAtLeast(0)
        val chain = StringBuilder("node")
        var hasPrimarySelector = false

        if (n.id.isNotBlank()) {
            chain.append(".id(\"${escapeLuaString(n.id)}\")")
            hasPrimarySelector = true
        }
        if (n.text.isNotBlank()) {
            val prefix = if (hasPrimarySelector) ":" else "."
            chain.append("${prefix}text(\"${escapeLuaString(n.text)}\")")
            hasPrimarySelector = true
        }
        if (!hasPrimarySelector && n.desc.isNotBlank()) {
            chain.append(".desc(\"${escapeLuaString(n.desc)}\")")
            hasPrimarySelector = true
        }
        if (!hasPrimarySelector) {
            if (n.className.isNotBlank()) {
                chain.append(".className(\"${escapeLuaString(n.className)}\")")
                chain.append(":boundsInside(${n.x}, ${n.y}, ${n.right}, ${n.bottom})")
            } else {
                chain.append(".boundsInside(${n.x}, ${n.y}, ${n.right}, ${n.bottom})")
            }
        }
        if (n.clickable) {
            chain.append(":clickable(true)")
        }

        return if (withClick) {
            "local n = $chain:waitFor($safeTimeout)\nif n then n:click() end"
        } else {
            "$chain:find()"
        }
    }

    private fun collectNodesIterative(
        root: JsonObject,
        packageName: String,
        out: MutableList<FloatingUiNode>,
    ) {
        val stack = ArrayDeque<Pair<JsonObject, Int>>()
        stack.addFirst(root to 0)
        while (stack.isNotEmpty() && out.size < MAX_NODES) {
            val (obj, depth) = stack.removeFirst()
            val x = obj["x"]?.jsonPrimitive?.intOrNull ?: 0
            val y = obj["y"]?.jsonPrimitive?.intOrNull ?: 0
            val w = obj["w"]?.jsonPrimitive?.intOrNull ?: 0
            val h = obj["h"]?.jsonPrimitive?.intOrNull ?: 0
            val visible = obj["visible"]?.jsonPrimitive?.booleanOrNull ?: true
            if (w > 0 && h > 0) {
                out += FloatingUiNode(
                    id = obj["id"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    text = obj["text"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    desc = obj["desc"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    className = obj["class"]?.jsonPrimitive?.contentOrNull.orEmpty(),
                    packageName = packageName,
                    x = x,
                    y = y,
                    w = w,
                    h = h,
                    clickable = obj["clickable"]?.jsonPrimitive?.booleanOrNull ?: false,
                    enabled = obj["enabled"]?.jsonPrimitive?.booleanOrNull ?: true,
                    visible = visible,
                    depth = depth,
                )
            }
            if (depth >= MAX_DEPTH) continue
            val children = obj["children"] as? JsonArray ?: continue
            for (i in children.size - 1 downTo 0) {
                val childObj = children[i] as? JsonObject ?: continue
                stack.addFirst(childObj to (depth + 1))
            }
        }
    }

    companion object {
        const val MAX_TREE_JSON_CHARS = 8 * 1024 * 1024
        const val MAX_DEPTH = 128
        const val MAX_NODES = 10_000

        fun escapeLuaString(raw: String): String {
            val sb = StringBuilder(raw.length)
            for (ch in raw) {
                when (ch) {
                    '\\' -> sb.append("\\\\")
                    '"' -> sb.append("\\\"")
                    '\r' -> sb.append("\\r")
                    '\n' -> sb.append("\\n")
                    '\t' -> sb.append("\\t")
                    else -> {
                        val code = ch.code
                        if (code < 0x20 || code == 0x7F) {
                            sb.append('\\').append(code.toString().padStart(3, '0'))
                        } else {
                            sb.append(ch)
                        }
                    }
                }
            }
            return sb.toString()
        }

        /**
         * 将节点逻辑屏幕坐标 `(x, y, w, h)` 反向映射到 `FIT_CENTER` 预览 View 坐标 `[left, top, right, bottom]`。
         */
        fun mapNodeToViewRect(
            node: FloatingUiNode,
            viewWidth: Int,
            viewHeight: Int,
            bitmapWidth: Int,
            bitmapHeight: Int,
            logicalFrameWidth: Int,
            logicalFrameHeight: Int,
        ): FloatArray? {
            if (viewWidth <= 0 || viewHeight <= 0 || bitmapWidth <= 0 || bitmapHeight <= 0 ||
                logicalFrameWidth <= 0 || logicalFrameHeight <= 0
            ) {
                return null
            }
            val scale = min(viewWidth.toFloat() / bitmapWidth, viewHeight.toFloat() / bitmapHeight)
            val drawnW = bitmapWidth * scale
            val drawnH = bitmapHeight * scale
            val offsetX = (viewWidth - drawnW) / 2f
            val offsetY = (viewHeight - drawnH) / 2f

            val l = offsetX + (node.x.toFloat() / logicalFrameWidth) * drawnW
            val t = offsetY + (node.y.toFloat() / logicalFrameHeight) * drawnH
            val r = offsetX + (node.right.toFloat() / logicalFrameWidth) * drawnW
            val b = offsetY + (node.bottom.toFloat() / logicalFrameHeight) * drawnH
            return floatArrayOf(
                l.coerceIn(offsetX, offsetX + drawnW),
                t.coerceIn(offsetY, offsetY + drawnH),
                r.coerceIn(offsetX, offsetX + drawnW),
                b.coerceIn(offsetY, offsetY + drawnH),
            )
        }
    }
}
