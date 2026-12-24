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
    companion object {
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
