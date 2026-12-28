package com.xaxaxax.moonclicker.ocr

import java.io.File

/** 腳本執行時載入 OCR 所需的設定：已安裝的套件目錄與執行緒數。 */
data class OcrRuntime(
    val packDir: File,
    val threads: Int,
    val preset: OcrPreset = OcrPreset.FAST,
) {
    /** 鉗制至安全區間 `[1, 16]`，避免異常配置傳入原生執行緒池。 */
    val safeThreads: Int get() = threads.coerceIn(1, 16)
}
