package com.xaxaxax.moonclicker.ocr

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File

/** 一種執行緒數的校準結果：一次偵測＋辨識的中位數毫秒數。 */
data class OcrCalibration(val threads: Int, val millis: Double)

/**
 * 決定 OCR 的執行緒數（ADR-0018：最佳值因機型而異，設錯慢 2～3 倍）。
 *
 * 每種執行緒數各自載入一次模型，暖機 1 次後量 [REPEATS] 次取中位數。輸入是固定形狀的假張量，
 * 推論耗時只取決於形狀，所以不需要校準圖片。腳本執行中不要校準：同時推論會互相拖慢。
 */
object OcrCalibrator {

    val CANDIDATES = listOf(1, 2, 4)
    private const val REPEATS = 3
    private const val MAX_THREADS = 16

    /** 過濾非正數與超過 CPU 核心數/安全上限的候選執行緒數並保序去重。 */
    fun selectCandidateThreads(candidates: List<Int>, availableCores: Int): List<Int> {
        val cap = availableCores.coerceIn(1, MAX_THREADS)
        return candidates.asSequence()
            .filter { it in 1..cap }
            .distinct()
            .toList()
    }

    /** 計算有限且非負耗時樣本的中位數；若無有效樣本回傳 null。 */
    fun medianMillisOrNull(samples: List<Double>): Double? {
        val valid = samples.filter { it.isFinite() && it >= 0.0 }.sorted()
        if (valid.isEmpty()) return null
        return valid[valid.size / 2]
    }

    /** 依 [candidates] 的順序回傳每一種的結果；非正數或超過 CPU 核心數的略過。 */
    suspend fun measure(packDir: File, candidates: List<Int> = CANDIDATES): List<OcrCalibration> =
        withContext(Dispatchers.Default) {
            val validCandidates = selectCandidateThreads(candidates, Runtime.getRuntime().availableProcessors())
            validCandidates.mapNotNull { threads ->
                currentCoroutineContext().ensureActive()
                val handle = OcrNative.nativeCreate(packDir.absolutePath, threads)
                if (handle == 0L) {
                    throw IllegalStateException("Failed to initialize native OCR engine for threads=$threads")
                }
                try {
                    OcrNative.nativeTimeDummyInference(handle)
                    val times = List(REPEATS) {
                        currentCoroutineContext().ensureActive()
                        OcrNative.nativeTimeDummyInference(handle)
                    }
                    val median = medianMillisOrNull(times) ?: return@mapNotNull null
                    OcrCalibration(threads, median)
                } finally {
                    OcrNative.nativeDestroy(handle)
                }
            }
        }

    /** 挑選有效結果中耗時最短的執行緒數，過濾非正執行緒數與 NaN/Infinity/負耗時。 */
    fun fastest(results: List<OcrCalibration>): Int? = results
        .filter { it.threads in 1..MAX_THREADS && it.millis.isFinite() && it.millis >= 0.0 }
        .minByOrNull { it.millis }
        ?.threads
}
