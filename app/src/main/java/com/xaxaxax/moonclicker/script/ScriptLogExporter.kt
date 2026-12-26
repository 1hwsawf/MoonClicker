package com.xaxaxax.moonclicker.script

import android.content.Context
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 脚本运行日志导出与过滤工具。
 * 将单次运行日志写入 `files/script_logs/` 并按最新 30 份自动滚动清理。
 */
class ScriptLogExporter(
    private val logsDir: File,
    maxFiles: Int = DEFAULT_MAX_FILES,
) {
    private val safeMaxFiles: Int = maxFiles.coerceAtLeast(1)

    fun exportToFile(
        scriptName: String,
        scriptId: String,
        lines: List<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): File? {
        var tmp: File? = null
        return runCatching {
            if (!logsDir.exists()) logsDir.mkdirs()
            val safeName = sanitizeName(scriptName.ifBlank { scriptId })
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
            val outFile = SafePath.resolve(logsDir, "${safeName}_${stamp}.log") ?: throw IllegalArgumentException("Invalid export path")
            val content = formatExportText(scriptName, scriptId, lines, nowMs)
            val tmpFile = File(logsDir, "${outFile.name}.tmp")
            tmp = tmpFile
            tmpFile.writeText(content, Charsets.UTF_8)
            if (!tmpFile.renameTo(outFile)) {
                outFile.writeText(content, Charsets.UTF_8)
                tmpFile.delete()
            }
            outFile.setLastModified(nowMs)
            pruneOldFiles()
            outFile
        }.onFailure { err ->
            tmp?.delete()
            Timber.w(err, "Failed to export script log for %s", scriptId)
        }.getOrNull()
    }

    /** 清理导出中断遗留的 `*.tmp` 临时文件，返回清理个数。 */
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

    private fun pruneOldFiles() {
        cleanupOrphanTemps()
        val files = logsDir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            ?: return
        if (files.size > safeMaxFiles) {
            files.drop(safeMaxFiles).forEach { it.delete() }
        }
    }

    companion object {
        const val LOGS_DIR_NAME = "script_logs"
        const val DEFAULT_MAX_FILES = 30

        fun forContext(context: Context): ScriptLogExporter {
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            return ScriptLogExporter(File(base, LOGS_DIR_NAME))
        }

        fun filterLines(lines: List<String>, keyword: String): List<String> {
            val q = keyword.trim()
            if (q.isEmpty()) return lines
            return lines.filter { it.contains(q, ignoreCase = true) }
        }

        fun formatExportText(
            scriptName: String,
            scriptId: String,
            lines: List<String>,
            nowMs: Long = System.currentTimeMillis(),
        ): String = buildString {
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date(nowMs))
            val safeHeaderName = scriptName.ifBlank { scriptId }.replace('\r', ' ').replace('\n', ' ')
            val safeHeaderId = scriptId.replace('\r', ' ').replace('\n', ' ')
            appendLine("=== MoonClicker Script Log ===")
            appendLine("Script: $safeHeaderName ($safeHeaderId)")
            appendLine("ExportedAt: $ts")
            appendLine("Lines: ${lines.size}")
            appendLine("==============================")
            lines.forEach { appendLine(it) }
        }

        internal fun sanitizeName(raw: String): String =
            raw.replace(Regex("[^a-zA-Z0-9\\u4e00-\\u9fa5_-]"), "_")
                .trim('_')
                .ifEmpty { "script" }
                .take(48)
    }
}
