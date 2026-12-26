package com.xaxaxax.moonclicker.overlay

import android.content.Context
import com.xaxaxax.moonclicker.script.SafePath
import com.xaxaxax.moonclicker.workbench.DisplayScreenshot
import dagger.hilt.android.qualifiers.ApplicationContext
import timber.log.Timber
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
class FloatingScreenshotStore private constructor(
    private val dirProvider: () -> File,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        dirProvider = {
            File(context.getExternalFilesDir(null) ?: context.filesDir, DIR_NAME)
        },
    )

    private val lock = Any()
    private val history = ArrayDeque<CapturedFloatingScreenshot>()
    private var currentMemoryBytes: Long = 0L
    private var lastAllocatedTimestampMs: Long = 0L

    internal var maxMemoryBytes: Long = MAX_IN_MEMORY_BYTES
    internal var maxSingleFileBytes: Long = MAX_SINGLE_FILE_BYTES

    val screenshotsDir: File
        get() = dirProvider().also { it.mkdirs() }

    init {
        reloadFromDisk()
    }

    fun record(displayId: Int, shot: DisplayScreenshot): CapturedFloatingScreenshot {
        val now = synchronized(lock) {
            val candidate = System.currentTimeMillis()
            val unique = if (candidate <= lastAllocatedTimestampMs) {
                lastAllocatedTimestampMs + 1L
            } else {
                candidate
            }
            lastAllocatedTimestampMs = unique
            unique
        }
        val id = SimpleDateFormat(ID_DATE_PATTERN, Locale.US).format(Date(now))
        val dir = screenshotsDir
        val file = File(dir, "shot_${id}_d${displayId}.png")
        val tmp = File(dir, "${file.name}.tmp")
        runCatching {
            tmp.writeBytes(shot.png)
            if (!tmp.renameTo(file)) {
                file.writeBytes(shot.png)
                tmp.delete()
            }
        }.onFailure { err ->
            runCatching { if (tmp.exists()) tmp.delete() }
            Timber.w(err, "Failed to persist floating screenshot: %s", file.absolutePath)
        }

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
            appendToMemoryLocked(entry)
        }
        pruneDiskFiles()
        return entry
    }

    /** 重启自愈：从磁盘恢复最近保存的截屏并回收残留 `.tmp` 文件。 */
    fun reloadFromDisk(): Int {
        cleanupOrphanTemps()
        val dir = dirProvider()
        if (!dir.isDirectory) return 0
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".png") }
            ?.sortedByDescending { it.lastModified() }
            ?.take(MAX_IN_MEMORY)
            ?.reversed()
            ?: return 0

        val maxBytes = maxSingleFileBytes.coerceAtLeast(1L)
        var loaded = 0
        synchronized(lock) {
            history.clear()
            currentMemoryBytes = 0L
            for (file in files) {
                val parsed = parseShotFilename(file.name) ?: continue
                val fileSize = file.length()
                if (fileSize <= 0L || fileSize > maxBytes) {
                    Timber.w(
                        "Skipping floating screenshot with invalid size (%d bytes, limit=%d): %s",
                        fileSize,
                        maxBytes,
                        file.name,
                    )
                    continue
                }
                val bytes = runCatching { file.readBytes() }
                    .onFailure { Timber.w(it, "Failed to reload screenshot: %s", file.name) }
                    .getOrNull() ?: continue
                if (bytes.isEmpty()) continue
                val entry = CapturedFloatingScreenshot(
                    id = parsed.first,
                    displayId = parsed.second,
                    timestampMs = file.lastModified(),
                    width = 0,
                    height = 0,
                    imageWidth = 0,
                    imageHeight = 0,
                    filePath = file.absolutePath,
                    png = bytes,
                )
                appendToMemoryLocked(entry)
                loaded++
            }
        }
        return loaded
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

    /** 对称删除指定 [id] 的截屏（同时移除内存缓存与磁盘文件）。 */
    fun deleteById(id: String): Boolean {
        if (id.isBlank() || '/' in id || '\\' in id || ".." in id) return false
        var removedFromMem = false
        var matchedPath: String? = null
        synchronized(lock) {
            val iter = history.iterator()
            while (iter.hasNext()) {
                val item = iter.next()
                if (item.id == id) {
                    matchedPath = item.filePath
                    currentMemoryBytes = (currentMemoryBytes - item.png.size.toLong()).coerceAtLeast(0L)
                    iter.remove()
                    removedFromMem = true
                }
            }
        }
        var removedFromDisk = false
        val dir = dirProvider()
        if (dir.isDirectory) {
            matchedPath?.let { path ->
                val f = File(path)
                val safe = SafePath.resolve(dir, f.name)
                if (safe != null && safe.exists() && safe.delete()) {
                    removedFromDisk = true
                }
            }
            dir.listFiles { f -> f.isFile && f.name.startsWith("shot_${id}_d") && f.name.endsWith(".png") }
                .orEmpty()
                .forEach { f ->
                    if (f.delete()) removedFromDisk = true
                }
        }
        return removedFromMem || removedFromDisk
    }

    /** 对称清空全部内存缓存与磁盘截屏及临时文件，返回磁盘删除文件数。 */
    fun clearAll(): Int {
        clearMemoryCache()
        val dir = dirProvider()
        if (!dir.isDirectory) return 0
        var removed = 0
        dir.listFiles { f -> f.isFile && (f.name.endsWith(".png") || f.name.endsWith(".tmp")) }
            .orEmpty()
            .forEach { f ->
                if (f.delete()) removed++
            }
        return removed
    }

    /** 清理异常中断遗留的 `*.tmp` 临时截屏文件，返回清理个数。 */
    fun cleanupOrphanTemps(): Int {
        val dir = dirProvider()
        if (!dir.isDirectory) return 0
        var removed = 0
        dir.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }
            .orEmpty()
            .forEach { f ->
                if (f.delete()) removed++
            }
        return removed
    }

    private fun appendToMemoryLocked(entry: CapturedFloatingScreenshot) {
        val budget = maxMemoryBytes.coerceAtLeast(0L)
        history.addLast(entry)
        currentMemoryBytes += entry.png.size.toLong()
        // 按条数与总内存字节预算双重淘汰，始终保留最新 1 张避免空读
        while (history.size > MAX_IN_MEMORY || (history.size > 1 && currentMemoryBytes > budget)) {
            val evicted = history.removeFirst()
            currentMemoryBytes = (currentMemoryBytes - evicted.png.size.toLong()).coerceAtLeast(0L)
        }
    }

    private fun pruneDiskFiles() {
        runCatching {
            val files = screenshotsDir.listFiles { f -> f.isFile && f.name.endsWith(".png") }
                ?.sortedByDescending { it.lastModified() }
                ?: return
            if (files.size > MAX_ON_DISK) {
                files.drop(MAX_ON_DISK).forEach { it.delete() }
            }
        }.onFailure { err ->
            Timber.w(err, "Failed to prune floating screenshots on disk")
        }
    }

    companion object {
        private const val DIR_NAME = "floating_screenshots"
        private const val ID_DATE_PATTERN = "yyyyMMdd_HHmmss_SSS"
        private const val MAX_IN_MEMORY = 10
        private const val MAX_IN_MEMORY_BYTES = 8L * 1024L * 1024L
        internal const val MAX_SINGLE_FILE_BYTES = 16L * 1024L * 1024L
        private const val MAX_ON_DISK = 30
        private val SHOT_FILE_REGEX = Regex("""^shot_(.+)_d(\d+)\.png$""")

        fun forDirectory(dir: File): FloatingScreenshotStore = FloatingScreenshotStore { dir }

        internal fun parseShotFilename(name: String): Pair<String, Int>? {
            val m = SHOT_FILE_REGEX.matchEntire(name) ?: return null
            val id = m.groupValues[1]
            val displayId = m.groupValues[2].toIntOrNull() ?: return null
            return id to displayId
        }
    }
}
