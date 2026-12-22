package com.xaxaxax.moonclicker.overlay

import android.content.Context
import com.xaxaxax.moonclicker.workbench.DisplayScreenshot
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton

/** 一筆由浮動控制條觸發的截圖紀錄，同時寫入磁碟並保留在記憶體環形緩衝，供電腦端 MCP 即時讀取。 */
data class CapturedFloatingScreenshot(
    val id: String,
    val displayId: Int,
    val timestampMs: Long,
    val width: Int,
    val height: Int,
    val imageWidth: Int,
    val imageHeight: Int,
    val filePath: String,
    val png: ByteArray,
)

@Singleton
class FloatingScreenshotStore @Inject constructor(
    @param:ApplicationContext private val context: Context,
) {
    private val lock = Any()
    private val history = ArrayDeque<CapturedFloatingScreenshot>()
    private var currentMemoryBytes: Long = 0L

    val screenshotsDir: File
        get() = File(context.getExternalFilesDir(null) ?: context.filesDir, "floating_screenshots").also {
            it.mkdirs()
        }

    fun record(displayId: Int, shot: DisplayScreenshot): CapturedFloatingScreenshot {
        val now = System.currentTimeMillis()
        val id = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(now))
        val file = File(screenshotsDir, "shot_${id}_d${displayId}.png")
        runCatching { file.writeBytes(shot.png) }

        val entry = CapturedFloatingScreenshot(
            id = id,
            displayId = displayId,
            timestampMs = now,
            width = shot.width,
            height = shot.height,
            imageWidth = shot.imageWidth,
            imageHeight = shot.imageHeight,
            filePath = file.absolutePath,
            png = shot.png,
        )
        synchronized(lock) {
            history.addLast(entry)
            currentMemoryBytes += entry.png.size.toLong()
            // 按条数与总内存字节预算双重淘汰，始终保留最新 1 张避免空读
            while (history.size > MAX_IN_MEMORY || (history.size > 1 && currentMemoryBytes > maxMemoryBytes)) {
                val evicted = history.removeFirst()
                currentMemoryBytes = (currentMemoryBytes - evicted.png.size.toLong()).coerceAtLeast(0L)
            }
        }
        pruneDiskFiles()
        return entry
    }

    fun latest(): CapturedFloatingScreenshot? = synchronized(lock) { history.lastOrNull() }

    fun getById(id: String): CapturedFloatingScreenshot? = synchronized(lock) {
        history.lastOrNull { it.id == id }
    }

    fun list(): List<CapturedFloatingScreenshot> = synchronized(lock) { history.toList().reversed() }

    /** 当前常驻内存中的截图字节总量。 */
    fun memoryBytes(): Long = synchronized(lock) { currentMemoryBytes }

    /** 释放内存中的截图字节缓存（不删除磁盘文件）。 */
    fun clearMemoryCache() = synchronized(lock) {
        history.clear()
        currentMemoryBytes = 0L
    }

    private fun pruneDiskFiles() {
        runCatching {
            val files = screenshotsDir.listFiles { f -> f.isFile && f.name.endsWith(".png") }
                ?.sortedByDescending { it.lastModified() }
                ?: return
            if (files.size > MAX_ON_DISK) {
                files.drop(MAX_ON_DISK).forEach { it.delete() }
            }
        }
    }

    internal var maxMemoryBytes: Long = MAX_IN_MEMORY_BYTES

    companion object {
        private const val MAX_IN_MEMORY = 10
        private const val MAX_IN_MEMORY_BYTES = 8L * 1024L * 1024L
        private const val MAX_ON_DISK = 30
    }
}
