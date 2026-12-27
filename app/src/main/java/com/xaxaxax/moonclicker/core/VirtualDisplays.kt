package com.xaxaxax.moonclicker.core

import android.content.Context
import android.hardware.display.DisplayManager
import android.util.DisplayMetrics
import timber.log.Timber

/** 一個顯示器目前的幾何，從公開的 Display API 讀出來——不需要經過 MoonClickerService。 */
data class DisplayInfo(
    val displayId: Int,
    val name: String = "Display $displayId",
    val width: Int,
    val height: Int,
    val densityDpi: Int,
    val isPhysical: Boolean = false,
    val isMirrorActive: Boolean = false,
    val rotation: Int = 0,
)

private const val DEFAULT_DISPLAY_DPI = 320

internal fun normalizeDisplayRotation(rawRotation: Int): Int = ((rawRotation % 4) + 4) % 4

internal fun buildDisplayInfoOrNull(
    displayId: Int,
    rawName: String?,
    width: Int,
    height: Int,
    densityDpi: Int,
    rawRotation: Int,
): DisplayInfo? {
    if (displayId < 0 || width <= 0 || height <= 0) return null
    val safeName = rawName
        ?.filterNot { it.code < 0x20 || it.code == 0x7F }
        ?.trim()
        ?.take(DisplayConfig.MAX_NAME_LENGTH)
        ?.ifEmpty { null }
        ?: "Display $displayId"
    val safeDpi = if (densityDpi > 0) densityDpi else DEFAULT_DISPLAY_DPI
    return DisplayInfo(
        displayId = displayId,
        name = safeName,
        width = width,
        height = height,
        densityDpi = safeDpi,
        rotation = normalizeDisplayRotation(rawRotation),
    )
}

/** 顯示器可能已經消失（被別處銷毀），所以回傳 nullable 而不是丟例外。 */
fun Context.readDisplayInfo(displayId: Int): DisplayInfo? {
    if (displayId < 0) return null
    val display = runCatching {
        getSystemService(DisplayManager::class.java)?.getDisplay(displayId)
    }.onFailure {
        Timber.w(it, "Failed to query DisplayManager for displayId=%d", displayId)
    }.getOrNull() ?: return null

    val metrics = DisplayMetrics()
    val metricsOk = runCatching {
        @Suppress("DEPRECATION")
        display.getRealMetrics(metrics)
    }.onFailure {
        Timber.w(it, "Failed to read real metrics for displayId=%d", displayId)
    }.isSuccess
    if (!metricsOk) return null

    val rot = runCatching { display.rotation }
        .onFailure { Timber.w(it, "Failed to read rotation for displayId=%d", displayId) }
        .getOrDefault(0)
    val rawName = runCatching { display.name }
        .onFailure { Timber.w(it, "Failed to read name for displayId=%d", displayId) }
        .getOrNull()

    return buildDisplayInfoOrNull(
        displayId = displayId,
        rawName = rawName,
        width = metrics.widthPixels,
        height = metrics.heightPixels,
        densityDpi = metrics.densityDpi,
        rawRotation = rot,
    )
}
