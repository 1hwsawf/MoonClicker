package com.xaxaxax.moonclicker.vision

/**
 * 单行 OCR 识别结果（用于 Kotlin 侧后处理、过滤与坐标还原）。
 */
data class OcrTextLine(
    val text: String,
    val confidence: Float,
    val x: Int = 0,
    val y: Int = 0,
    val w: Int = 0,
    val h: Int = 0,
)

/**
 * 局部矩形框（用于旋转后 ROI 坐标逆映射校验）。
 */
data class OcrBox(
    val x: Int,
    val y: Int,
    val w: Int,
    val h: Int,
)

/**
 * OCR 后处理增强器（M6-1）：
 * - 支持纯数字 (`digits_only` / `"digits"`)、数值 (`"number"`)、字母数字 (`"alnum"`)、十六进制 (`"hex"`)
 *   及自定义 Unicode 字符白名单过滤；
 * - 支持非有限安全钳制的置信度阈值过滤 (`minConfidence`)；
 * - 支持 `0° / 90° / 180° / 270°` ROI 方向矫正与识别框坐标逆映射。
 */
object OcrPostProcessor {
    const val PRESET_DIGITS: String = "0123456789"
    const val PRESET_NUMBER: String = "0123456789.-+/,%"
    const val PRESET_ALNUM: String = "0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ"
    const val PRESET_HEX: String = "0123456789abcdefABCDEF"

    /**
     * 归一化顺时针旋转角度：仅接受 90° 整数倍，其余非法值回退为 `0`。
     */
    fun normalizeRotation(degrees: Int): Int {
        if (degrees % 90 != 0) return 0
        return ((degrees % 360) + 360) % 360
    }

    /**
     * 展开字符白名单：返回允许的 Unicode codepoint 集合；无白名单约束时返回 `null`。
     */
    fun resolveAllowedCodePoints(
        whitelist: String? = null,
        digitsOnly: Boolean = false,
    ): Set<Int>? {
        val raw = when {
            !whitelist.isNullOrEmpty() -> whitelist
            digitsOnly -> PRESET_DIGITS
            else -> return null
        }
        val expanded = when (raw.lowercase()) {
            "digits", "0-9" -> PRESET_DIGITS
            "number", "numeric" -> PRESET_NUMBER
            "alnum" -> PRESET_ALNUM
            "hex" -> PRESET_HEX
            else -> raw
        }
        val set = HashSet<Int>(expanded.length)
        var i = 0
        while (i < expanded.length) {
            val cp = expanded.codePointAt(i)
            set.add(cp)
            i += Character.charCount(cp)
        }
        return set
    }

    /**
     * 按置信度阈值与字符白名单过滤 OCR 结果行；过滤后文本为空的行将被丢弃。
     */
    fun filterLines(
        lines: List<OcrTextLine>,
        opts: OcrRecognizeOptions = OcrRecognizeOptions(),
    ): List<OcrTextLine> {
        val minConf = if (opts.minConfidence.isFinite()) {
            opts.minConfidence.coerceIn(0f, 1f)
        } else {
            0f
        }
        val allowed = resolveAllowedCodePoints(opts.whitelist, opts.digitsOnly)

        val result = ArrayList<OcrTextLine>(lines.size)
        for (line in lines) {
            if (!line.confidence.isFinite() || line.confidence < minConf) {
                continue
            }
            val filteredText = if (allowed == null) {
                line.text
            } else {
                filterTextByCodePoints(line.text, allowed)
            }
            if (filteredText.isEmpty()) continue
            result.add(
                if (filteredText == line.text) line else line.copy(text = filteredText),
            )
        }
        return result
    }

    /**
     * 将顺时针旋转 [rotateDegrees] 后的 ROI 局部框逆映射回未旋转 ROI 坐标系。
     */
    fun restoreRotatedBox(
        box: OcrBox,
        unrotatedW: Int,
        unrotatedH: Int,
        rotateDegrees: Int,
    ): OcrBox {
        if (unrotatedW <= 0 || unrotatedH <= 0) return box
        return when (normalizeRotation(rotateDegrees)) {
            90 -> {
                // 旋转 90° CW 后宽高为 (unrotatedH, unrotatedW)：(x', y') = (H - 1 - y, x)
                // 逆映射：x = y', y = H - (x' + w')
                val origX = box.y.coerceIn(0, unrotatedW)
                val origY = (unrotatedH - (box.x + box.w)).coerceIn(0, unrotatedH)
                val origW = box.h.coerceIn(0, unrotatedW - origX)
                val origH = box.w.coerceIn(0, unrotatedH - origY)
                OcrBox(origX, origY, origW, origH)
            }
            180 -> {
                val origX = (unrotatedW - (box.x + box.w)).coerceIn(0, unrotatedW)
                val origY = (unrotatedH - (box.y + box.h)).coerceIn(0, unrotatedH)
                val origW = box.w.coerceIn(0, unrotatedW - origX)
                val origH = box.h.coerceIn(0, unrotatedH - origY)
                OcrBox(origX, origY, origW, origH)
            }
            270 -> {
                // 旋转 270° CW (90° CCW) 后：(x', y') = (y, W - 1 - x)
                // 逆映射：x = W - (y' + h'), y = x'
                val origX = (unrotatedW - (box.y + box.h)).coerceIn(0, unrotatedW)
                val origY = box.x.coerceIn(0, unrotatedH)
                val origW = box.h.coerceIn(0, unrotatedW - origX)
                val origH = box.w.coerceIn(0, unrotatedH - origY)
                OcrBox(origX, origY, origW, origH)
            }
            else -> box
        }
    }

    private fun filterTextByCodePoints(text: String, allowed: Set<Int>): String {
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (cp in allowed) {
                sb.appendCodePoint(cp)
            }
            i += Character.charCount(cp)
        }
        return sb.toString()
    }
}
