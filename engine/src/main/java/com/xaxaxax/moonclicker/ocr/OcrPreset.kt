package com.xaxaxax.moonclicker.ocr

import java.io.File

/**
 * 离线 OCR（ONNX Runtime Android）两档模型预设：
 * - [FAST]：默认推荐，轻量 mobile det + rec，低耗时、低发热。
 * - [ACCURATE]：高精度中文 rec（PP-OCRv4 server / PP-OCRv5）+ det。
 */
enum class OcrPreset(
    val id: String,
    val displayName: String,
    val description: String,
    val recModelFile: String,
    val requiredFiles: List<String>,
) {
    FAST(
        id = "fast",
        displayName = "极速轻量 (fast)",
        description = "手机端默认推荐：轻量 mobile det + rec，低耗时、低发热",
        recModelFile = OcrPack.REC,
        requiredFiles = listOf(OcrPack.LIBRARY, OcrPack.DET, OcrPack.REC, OcrPack.DICT),
    ),
    ACCURATE(
        id = "accurate",
        displayName = "高精度中文 (accurate)",
        description = "高精度中文 rec（PP-OCRv4 server / PP-OCRv5）+ det，适合复杂小字",
        recModelFile = "rec_accurate.onnx",
        requiredFiles = listOf(OcrPack.LIBRARY, OcrPack.DET, "rec_accurate.onnx", OcrPack.DICT),
    );

    companion object {
        fun fromId(raw: String?): OcrPreset = when (raw?.trim()?.lowercase()) {
            "accurate", "server", "high" -> ACCURATE
            else -> FAST
        }

        /**
         * 严格检查指定档位所需的全部本地模型文件，禁止静默回退。
         */
        fun inspectAvailability(preset: OcrPreset, packDir: File?): OcrPresetAvailability {
            if (packDir == null || !packDir.isDirectory) {
                return OcrPresetAvailability(
                    preset = preset,
                    ready = false,
                    missingFiles = preset.requiredFiles,
                    modelSummary = "${OcrPack.DET} + ${preset.recModelFile}",
                )
            }
            val missing = preset.requiredFiles.filter { name ->
                val f = File(packDir, name)
                !f.isFile || f.length() <= 0L
            }
            return OcrPresetAvailability(
                preset = preset,
                ready = missing.isEmpty(),
                missingFiles = missing,
                modelSummary = "${OcrPack.DET} + ${preset.recModelFile}",
            )
        }
    }
}

/**
 * 指定 OCR 预设在本地目录中的就绪检查结果。
 */
data class OcrPresetAvailability(
    val preset: OcrPreset,
    val ready: Boolean,
    val missingFiles: List<String>,
    val modelSummary: String,
) {
    fun missingSummary(): String =
        if (missingFiles.isEmpty()) "" else "缺少模型文件：${missingFiles.joinToString(", ")}"
}
