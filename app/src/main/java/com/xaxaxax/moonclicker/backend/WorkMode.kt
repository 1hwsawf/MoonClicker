package com.xaxaxax.moonclicker.backend

/**
 * 執行引擎與權限模式：
 * - [SHIZUKU]：透過 Shizuku UserService（支援虛擬顯示與實體螢幕）。
 * - [WIRELESS_ADB]：透過內建無線 ADB 自舉 `app_process` 常駐服務（免 Shizuku 免 Root，支援虛擬顯示與實體螢幕）。
 * - [ROOT]：透過 su 超級使用者權限直接操作本機（點擊、截圖、UI 樹、權限授權、熄屏）。
 * - [ACCESSIBILITY]：透過系統無障礙（輔助功能）服務直接操作本機，免 Root 免 Shizuku。
 */
enum class WorkMode {
    SHIZUKU,
    WIRELESS_ADB,
    ROOT,
    ACCESSIBILITY;

    /** 是否運行完整 `MoonClickerService`（支援虛擬顯示與實體屏鏡像）。 */
    val supportsVirtualDisplay: Boolean
        get() = this == SHIZUKU || this == WIRELESS_ADB
}
