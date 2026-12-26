package com.xaxaxax.moonclicker.vision

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/**
 * 颜色语法解析与 Lua 多点找色代码片段生成工具，与 Native `color.*` 模块语法保持 100% 一致。
 */
data class ParsedRgb(
    val r: Int,
    val g: Int,
    val b: Int,
) {
    val packed: Int get() = ((r and 0xFF) shl 16) or ((g and 0xFF) shl 8) or (b and 0xFF)
    val hex: String get() = String.format("#%06X", packed)
    val hex0x: String get() = String.format("0x%06X", packed)
}

data class ParsedColorSpec(
    val color: ParsedRgb,
    val bias: ParsedRgb? = null,
)

data class ParsedColorPoint(
    val x: Int,
    val y: Int,
    val spec: ParsedColorSpec,
    val tolerance: Int? = null,
)

object ColorSyntaxHelper {

    /** 解析 `#RRGGBB`、`0xRRGGBB`、`0XRRGGBB` 或 `RRGGBB` 十六进制颜色。 */
    fun parseHexRgb(raw: String): ParsedRgb? {
        val s = raw.trim()
        val hex = when {
            s.startsWith("#") -> s.substring(1)
            s.startsWith("0x", ignoreCase = true) -> s.substring(2)
            else -> s
        }
        if (hex.length != 6) return null
        if (!hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return null
        val value = hex.toIntOrNull(16) ?: return null
        return ParsedRgb(
            r = (value ushr 16) and 0xFF,
            g = (value ushr 8) and 0xFF,
            b = value and 0xFF,
        )
    }

    /** 解析颜色规格，支持偏色语法 `#RRGGBB-#DRDGDB` / `0xRRGGBB-0xDRDGDB`。 */
    fun parseColorSpec(raw: String): ParsedColorSpec? {
        val text = raw.trim()
        if (text.isEmpty()) return null
        val dash = text.indexOf('-')
        if (dash >= 0) {
            val main = parseHexRgb(text.substring(0, dash)) ?: return null
            val bias = parseHexRgb(text.substring(dash + 1)) ?: return null
            return ParsedColorSpec(main, bias)
        }
        val main = parseHexRgb(text) ?: return null
        return ParsedColorSpec(main, null)
    }

    /** 解析大漠/按键精灵风格多点偏移字串：`dx|dy|0xRRGGBB,dx2|dy2|#RRGGBB-#101010|tol`。 */
    fun parseOffsetString(raw: String): List<ParsedColorPoint>? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return emptyList()
        val result = mutableListOf<ParsedColorPoint>()
        for (token in trimmed.split(',')) {
            val item = token.trim()
            if (item.isEmpty()) continue
            val parts = item.split('|').map { it.trim() }
            if (parts.size !in 3..4) return null
            val x = parts[0].toIntOrNull() ?: return null
            val y = parts[1].toIntOrNull() ?: return null
            val spec = parseColorSpec(parts[2]) ?: return null
            val tol = if (parts.size == 4 && parts[3].isNotEmpty()) {
                val t = parts[3].toIntOrNull() ?: return null
                if (t !in 0..255) return null
                t
            } else {
                null
            }
            result.add(ParsedColorPoint(x, y, spec, tol))
        }
        return result
    }

    fun maxChannelDiff(a: ParsedRgb, b: ParsedRgb): Int =
        max(abs(a.r - b.r), max(abs(a.g - b.g), abs(a.b - b.b)))

    fun euclideanDiff(a: ParsedRgb, b: ParsedRgb): Double {
        val dr = (a.r - b.r).toDouble()
        val dg = (a.g - b.g).toDouble()
        val db = (a.b - b.b).toDouble()
        return sqrt(dr * dr + dg * dg + db * db)
    }

    fun similarity(a: ParsedRgb, b: ParsedRgb): Double =
        (1.0 - maxChannelDiff(a, b) / 255.0).coerceIn(0.0, 1.0)

    /** 将多个屏幕采样点转为 `color.find("0x...", "dx|dy|0x...", {tolerance = ...})` Lua 代码片段。 */
    fun formatMultiColorLuaSnippet(
        samples: List<Triple<Int, Int, ParsedRgb>>,
        tolerance: Int = 16,
    ): String {
        require(samples.isNotEmpty()) { "samples must not be empty" }
        val safeTol = tolerance.coerceIn(0, 255)
        val (baseX, baseY, baseColor) = samples.first()
        if (samples.size == 1) {
            return "local pt = color.find(\"${baseColor.hex0x}\", nil, { tolerance = $safeTol })"
        }
        val offsets = samples.drop(1).joinToString(",") { (x, y, rgb) ->
            "${x - baseX}|${y - baseY}|${rgb.hex0x}"
        }
        return "local pt = color.find(\"${baseColor.hex0x}\", \"$offsets\", { tolerance = $safeTol })"
    }
}
