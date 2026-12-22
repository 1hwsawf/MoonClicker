package com.xaxaxax.moonclicker.script

import android.content.Context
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
    private val maxFiles: Int = DEFAULT_MAX_FILES,
) {
    fun exportToFile(
        scriptName: String,
        scriptId: String,
        lines: List<String>,
        nowMs: Long = System.currentTimeMillis(),
    ): File? = runCatching {
        if (!logsDir.exists()) logsDir.mkdirs()
        val safeName = sanitizeName(scriptName.ifBlank { scriptId })
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(nowMs))
        val outFile = File(logsDir, "${safeName}_${stamp}.log")
        val content = formatExportText(scriptName, scriptId, lines, nowMs)
        val tmp = File(logsDir, "${outFile.name}.tmp")
        tmp.writeText(content, Charsets.UTF_8)
        if (!tmp.renameTo(outFile)) {
            outFile.writeText(content, Charsets.UTF_8)
            tmp.delete()
        }
        outFile.setLastModified(nowMs)
        pruneOldFiles()
        outFile
    }.getOrNull()

    private fun pruneOldFiles() {
        val files = logsDir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            ?: return
        if (files.size > maxFiles) {
            files.drop(maxFiles).forEach { it.delete() }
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
            appendLine("=== MoonClicker Script Log ===")
            appendLine("Script: ${scriptName.ifBlank { scriptId }} ($scriptId)")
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
