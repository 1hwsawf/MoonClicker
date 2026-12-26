package com.xaxaxax.moonclicker.script

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * 统一的脚本运行日志持久化底座。
 *
 * - 按 `scriptId` 自动落盘到 `<files>/script_runtime_logs/<safeId>.log`，App 重启后不丢失。
 * - 自动按单文件字节上限滚动裁剪，保留最新尾部日志，防止长期挂机撑爆存储。
 * - 同时供 App 详情页、定时调度器与 Workbench MCP (`script_logs`) 统一消费。
 */
@Singleton
class PersistentLogStore private constructor(
    private val logsDir: File,
    maxLinesPerScript: Int,
    maxBytesPerFile: Long,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        logsDir = File(context.getExternalFilesDir(null) ?: context.filesDir, RUNTIME_LOGS_DIR),
        maxLinesPerScript = DEFAULT_MAX_LINES,
        maxBytesPerFile = DEFAULT_MAX_BYTES,
    )

    private val safeMaxLines: Int = maxLinesPerScript.coerceAtLeast(1)
    private val safeMaxBytes: Long = maxBytesPerFile.coerceAtLeast(MIN_BYTES_PER_FILE)

    private val locks = ConcurrentHashMap<String, Any>()
    private val _logUpdates = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val logUpdates: SharedFlow<String> = _logUpdates.asSharedFlow()

    /** 返回指定脚本持久化日志文件的绝对路径，便于 UI 展示与排查。 */
    fun logFilePath(scriptId: String): String = fileFor(scriptId).absolutePath

    /** 按规范化文件名键控锁，保证读写与孤儿回收共享同一锁实例。 */
    private fun lockFor(scriptIdOrSafeName: String): Any {
        val normalizedKey = ScriptLogExporter.sanitizeName(scriptIdOrSafeName)
        return locks.computeIfAbsent(normalizedKey) { Any() }
    }

    private fun fileFor(scriptId: String): File {
        val safe = ScriptLogExporter.sanitizeName(scriptId)
        return SafePath.resolve(logsDir, "$safe.log") ?: File(logsDir, "script.log")
    }

    /** 追加一条脚本原始输出（自动附加精确到毫秒的时间戳）。 */
    fun append(scriptId: String, line: String, nowMs: Long = System.currentTimeMillis()): String {
        val formatted = "${formatTimestamp(nowMs)} | $line"
        appendFormatted(scriptId, formatted)
        return formatted
    }

    /** 追加一条系统级生命周期/调度事件日志，便于事后回溯启停原因。 */
    fun appendSystem(
        scriptId: String,
        category: String,
        message: String,
        nowMs: Long = System.currentTimeMillis(),
    ): String {
        val formatted = "${formatTimestamp(nowMs)} | [$category] $message"
        appendFormatted(scriptId, formatted)
        return formatted
    }

    /** 直接写入已格式化的一行日志。 */
    fun appendFormatted(scriptId: String, formattedLine: String) {
        if (scriptId.isBlank()) return
        val sanitizedLine = formattedLine
            .replace('\r', ' ')
            .replace('\n', ' ')
            .let { if (it.length > MAX_SINGLE_LINE_CHARS) it.take(MAX_SINGLE_LINE_CHARS) + "...(truncated)" else it }
        synchronized(lockFor(scriptId)) {
            runCatching {
                if (!logsDir.exists()) logsDir.mkdirs()
                val file = fileFor(scriptId)
                file.appendText(sanitizedLine + "\n", Charsets.UTF_8)
                if (file.length() > safeMaxBytes) {
                    trimFileLocked(file)
                }
            }.onFailure { err ->
                Timber.w(err, "Failed to append persistent log for %s", scriptId)
            }
        }
        _logUpdates.tryEmit(scriptId)
    }

    /** 读取指定脚本最近的持久化日志，支持关键词过滤（不区分大小写）。 */
    fun readLines(
        scriptId: String,
        limit: Int = DEFAULT_READ_LIMIT,
        keyword: String? = null,
    ): List<String> {
        if (scriptId.isBlank()) return emptyList()
        val safeLimit = limit.coerceIn(1, safeMaxLines)
        synchronized(lockFor(scriptId)) {
            val file = fileFor(scriptId)
            if (!file.isFile) return emptyList()
            val all = runCatching { readTailLinesLocked(file, maxReadableBytes()) }
                .onFailure { Timber.w(it, "Failed to read persistent log for %s", scriptId) }
                .getOrDefault(emptyList())
            val filtered = if (keyword.isNullOrBlank()) {
                all
            } else {
                ScriptLogExporter.filterLines(all, keyword)
            }
            return if (filtered.size <= safeLimit) filtered else filtered.takeLast(safeLimit)
        }
    }

    /** 清空指定脚本的落盘日志及遗留临时文件。 */
    fun clear(scriptId: String) {
        if (scriptId.isBlank()) return
        synchronized(lockFor(scriptId)) {
            runCatching {
                val file = fileFor(scriptId)
                val tmp = File(logsDir, "${file.name}.tmp")
                if (tmp.exists()) tmp.delete()
                if (file.exists()) file.delete()
            }.onFailure { err ->
                Timber.w(err, "Failed to clear persistent log for %s", scriptId)
            }
        }
        _logUpdates.tryEmit(scriptId)
    }

    /** 清理日志裁剪中断遗留的 `*.tmp` 临时文件，返回清理个数。 */
    fun cleanupOrphanTemps(): Int {
        if (!logsDir.isDirectory) return 0
        var removed = 0
        logsDir.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }
            .orEmpty()
            .forEach { tmp ->
                if (tmp.delete()) removed++
            }
        return removed
    }

    /**
     * 回收已删除脚本残留的运行日志（保留 [existingScriptIds] 与所有 `_` 前缀的系统日志通道）。
     * @return 被清理的日志文件数量。
     */
    fun pruneOrphans(existingScriptIds: Set<String>): Int {
        if (!logsDir.isDirectory) return 0
        val allowed = existingScriptIds
            .filter { it.isNotBlank() }
            .map { ScriptLogExporter.sanitizeName(it) }
            .toSet()
        var removed = 0
        val files = logsDir.listFiles { f ->
            f.isFile && (f.name.endsWith(".log") || f.name.endsWith(".log.tmp"))
        }.orEmpty()
        for (file in files) {
            val baseName = file.name.removeSuffix(".tmp").removeSuffix(".log")
            if (isSystemChannelBaseName(baseName) || baseName in allowed) continue
            synchronized(lockFor(baseName)) {
                if (file.exists() && file.delete()) {
                    removed++
                }
            }
        }
        return removed
    }

    /** 列出当前已有落盘日志的脚本文件名（不含 `.log` 后缀）。 */
    fun listLoggedScripts(): List<String> {
        if (!logsDir.isDirectory) return emptyList()
        return logsDir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
            ?.sortedByDescending { it.lastModified() }
            ?.map { it.name.removeSuffix(".log") }
            .orEmpty()
    }

    private fun maxReadableBytes(): Long =
        maxOf(safeMaxBytes * 4L, DEFAULT_MAX_READABLE_BYTES)

    private fun readTailLinesLocked(file: File, maxBytes: Long): List<String> {
        val length = file.length()
        if (length <= 0L) return emptyList()
        if (length <= maxBytes) {
            return file.readLines(Charsets.UTF_8)
        }
        val bytesToRead = maxBytes.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
        val buf = ByteArray(bytesToRead)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(length - bytesToRead)
            raf.readFully(buf)
        }
        val text = String(buf, Charsets.UTF_8)
        // 丢弃首段可能截断的半行，避免 UTF-8 截断残片污染日志
        val firstNewline = text.indexOf('\n')
        val clean = if (firstNewline >= 0 && firstNewline + 1 < text.length) {
            text.substring(firstNewline + 1)
        } else {
            text
        }
        return clean.lines().dropLastWhile { it.isEmpty() }
    }

    private fun trimFileLocked(file: File) {
        val lines = runCatching { readTailLinesLocked(file, maxReadableBytes()) }
            .onFailure { Timber.w(it, "Failed to read log during trim: %s", file.name) }
            .getOrNull() ?: return
        val kept = if (lines.size > safeMaxLines) {
            lines.takeLast(safeMaxLines)
        } else {
            // 按字节超限时保留后半段，避免单行过长导致频繁重写
            lines.takeLast((lines.size / 2).coerceAtLeast(1))
        }
        val tmp = File(logsDir, "${file.name}.tmp")
        runCatching {
            tmp.writeText(kept.joinToString("\n") + "\n", Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(kept.joinToString("\n") + "\n", Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { err ->
            tmp.delete()
            Timber.w(err, "Failed to trim log file: %s", file.name)
        }
    }

    companion object {
        const val RUNTIME_LOGS_DIR = "script_runtime_logs"
        const val DEFAULT_MAX_LINES = 2000
        const val DEFAULT_READ_LIMIT = 200
        const val DEFAULT_MAX_BYTES = 1024L * 1024L
        private const val MIN_BYTES_PER_FILE = 1024L
        internal const val DEFAULT_MAX_READABLE_BYTES = 4L * 1024L * 1024L
        internal const val MAX_SINGLE_LINE_CHARS = 8192

        internal fun isSystemChannelBaseName(baseName: String): Boolean =
            baseName.startsWith("_") ||
                baseName.startsWith("system_") ||
                baseName.startsWith("pikafish_")

        fun forDirectory(
            logsDir: File,
            maxLinesPerScript: Int = DEFAULT_MAX_LINES,
            maxBytesPerFile: Long = DEFAULT_MAX_BYTES,
        ): PersistentLogStore = PersistentLogStore(logsDir, maxLinesPerScript, maxBytesPerFile)

        fun formatTimestamp(nowMs: Long): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(nowMs))
    }
}
