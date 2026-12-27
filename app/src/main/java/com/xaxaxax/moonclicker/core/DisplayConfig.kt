package com.xaxaxax.moonclicker.core

data class DisplayConfig(
    val name: String,
    val width: Int,
    val height: Int,
    val densityDpi: Int = 320,
    val flags: Int = 0,
    val managed: Boolean = false,
    /** false 時這個顯示器不綁定輸入法，按鍵不會被使用者的輸入法組字；見 IMoonClickerService.setDisplayKeyboardEnabled。 */
    val keyboard: Boolean = true,
    /** 目標幀率上限（fps）；0 表示不限/沿用全域預設，正值（如 5/10/15/30）啟用低幀率省電。 */
    val maxFps: Int = 0,
) {
    /** 清洗並鉗制虛擬屏配置邊界，攔截控制字元名稱、非正/越界解析度、異常 DPI 與非法幀率。 */
    fun sanitized(): DisplayConfig {
        val cleanName = name
            .filterNot { it.code < 0x20 || it.code == 0x7F }
            .trim()
            .take(MAX_NAME_LENGTH)
            .ifEmpty { DEFAULT_NAME }
        return copy(
            name = cleanName,
            width = width.coerceIn(MIN_DIMENSION, MAX_DIMENSION),
            height = height.coerceIn(MIN_DIMENSION, MAX_DIMENSION),
            densityDpi = densityDpi.coerceIn(MIN_DPI, MAX_DPI),
            maxFps = normalizeFps(maxFps),
        )
    }

    companion object {
        const val DEFAULT_NAME = "Display"
        const val MAX_NAME_LENGTH = 64
        const val MIN_DIMENSION = 64
        const val MAX_DIMENSION = 8192
        const val MIN_DPI = 72
        const val MAX_DPI = 1200

        val FPS_PRESETS: List<Int> = listOf(0, 5, 10, 15, 30, 60)

        fun normalizeFps(fps: Int): Int = if (fps <= 0) 0 else fps.coerceIn(1, 120)

        fun formatFpsLabel(fps: Int): String = when {
            fps <= 0 -> "不限"
            fps <= 5 -> "${fps}fps 极省电"
            fps <= 10 -> "${fps}fps 省电"
            fps <= 15 -> "${fps}fps 均衡"
            fps <= 30 -> "${fps}fps 流畅"
            else -> "${fps}fps"
        }
    }
}
