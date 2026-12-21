package com.xaxaxax.moonclicker.backend

/**
 * 執行引擎與權限模式：
 * - [SHIZUKU]：透過 Shizuku UserService（支援虛擬顯示與實體螢幕）。
 * - [ROOT]：透過 su 超級使用者權限直接操作本機（點擊、截圖、UI 樹、權限授權、熄屏）。
 * - [ACCESSIBILITY]：透過系統無障礙（輔助功能）服務直接操作本機，免 Root 免 Shizuku。
 */
enum class WorkMode {
    SHIZUKU,
    ROOT,
    ACCESSIBILITY,
}
