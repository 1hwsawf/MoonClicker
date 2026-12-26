package com.xaxaxax.moonclicker.core

import android.content.Context
import android.os.Build
import com.xaxaxax.moonclicker.script.LuaErrorFormatter
import com.xaxaxax.moonclicker.script.ScriptLogExporter
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class CrashReportKind(val label: String) {
    JVM_CRASH("应用崩溃"),
    LUA_ERROR("Lua 脚本异常"),
}

data class CrashLogEntry(
    val fileName: String,
    val lastModifiedMs: Long,
    val sizeBytes: Long,
    val summary: String,
    val kind: CrashReportKind = CrashReportKind.JVM_CRASH,
    val scriptId: String? = null,
)

/**
 * 全局未捕获异常与 Lua 脚本异常统一归档管理器（AUD-C3 / M8-1）。
 *
 * - 将 JVM/Kotlin 未捕获异常与 Lua 脚本运行异常诊断（由 [LuaErrorFormatter] 解析源码上下文与调用栈）
 *   统一原子落盘至 `files/crash_logs/`，按最新 [maxFiles] 份自动滚动清理。
 * - 供关于页 UI、`ScriptSession` 与 Workbench MCP（`list_crash_reports` / `get_crash_report` / `clear_crash_reports`）共享读写。
 */
class CrashLogManager(
    private val crashDir: File,
    private val maxFiles: Int = DEFAULT_MAX_FILES,
) {
    fun writeCrash(
        threadName: String,
        throwable: Throwable,
        appVersionName: String,
        appVersionCode: Int,
        deviceSummary: String = defaultDeviceSummary(),
        nowMs: Long = System.currentTimeMillis(),
    ): File? = runCatching {
        if (!crashDir.exists()) crashDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(nowMs))
        val readableTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(nowMs))
        val outFile = File(crashDir, "crash_${stamp}.log")
        val content = buildString {
            appendLine("=== MoonClicker Crash Report ===")
            appendLine("Kind: ${CrashReportKind.JVM_CRASH.name}")
            appendLine("Time: $readableTime")
            appendLine("App: $appVersionName ($appVersionCode)")
            appendLine("Device: $deviceSummary")
            appendLine("Thread: $threadName")
            appendLine("Exception: ${throwable.javaClass.name}: ${throwable.message.orEmpty()}")
            appendLine("--- StackTrace ---")
            val sw = StringWriter()
            throwable.printStackTrace(PrintWriter(sw))
            append(sw.toString())
        }
        writeAtomically(outFile, content, nowMs)
        pruneOldFiles()
        outFile
    }.onFailure { err ->
        runCatching { Timber.w(err, "Failed to write JVM crash report") }
    }.getOrNull()

    /**
     * 归档一次 Lua 脚本异常诊断报告（结合 [LuaErrorFormatter] 自动提取定位、源码上下文与调用栈）。
     */
    fun writeLuaError(
        scriptId: String,
        scriptName: String,
        rawError: String,
        scriptDir: File? = null,
        displayId: Int? = null,
        appVersionName: String = "",
        appVersionCode: Int = 0,
        deviceSummary: String = defaultDeviceSummary(),
        nowMs: Long = System.currentTimeMillis(),
    ): File? = runCatching {
        if (!crashDir.exists()) crashDir.mkdirs()
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date(nowMs))
        val readableTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(nowMs))
        val safeScriptId = ScriptLogExporter.sanitizeName(scriptId.ifBlank { "unknown" })
        val outFile = File(crashDir, "lua_error_${safeScriptId}_${stamp}.log")
        val diagnostic = LuaErrorFormatter.parse(rawError, scriptDir = scriptDir)
        val summaryLine = buildString {
            diagnostic.locationLabel?.let { append(it).append(" - ") }
            append(diagnostic.reason)
        }.replace('\n', ' ').trim()

        val content = buildString {
            appendLine("=== MoonClicker Lua Error Report ===")
            appendLine("Kind: ${CrashReportKind.LUA_ERROR.name}")
            appendLine("Time: $readableTime")
            if (appVersionName.isNotBlank()) appendLine("App: $appVersionName ($appVersionCode)")
            appendLine("Device: $deviceSummary")
            appendLine("ScriptId: $scriptId")
            appendLine("ScriptName: $scriptName")
            if (displayId != null) appendLine("DisplayId: $displayId")
            diagnostic.locationLabel?.let { appendLine("Location: $it") }
            appendLine("Exception: $summaryLine")
            appendLine("--- Diagnostic ---")
            appendLine(diagnostic.toDisplayText())
            appendLine("--- Raw Error ---")
            appendLine(rawError.trim())
        }
        writeAtomically(outFile, content, nowMs)
        pruneOldFiles()
        outFile
    }.onFailure { err ->
        Timber.w(err, "Failed to write Lua error report for script=%s", scriptId)
    }.getOrNull()

    fun listCrashLogs(
        kind: CrashReportKind? = null,
        scriptId: String? = null,
        limit: Int = maxFiles,
    ): List<CrashLogEntry> {
        if (!crashDir.isDirectory) return emptyList()
        val safeLimit = limit.coerceIn(1, maxFiles.coerceAtLeast(1))
        val entries = crashDir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            ?.map { file -> parseEntry(file) }
            .orEmpty()
        return entries
            .filter { entry ->
                (kind == null || entry.kind == kind) &&
                    (scriptId.isNullOrBlank() || entry.scriptId == scriptId)
            }
            .take(safeLimit)
    }

    fun readCrashLog(fileName: String, maxBytes: Int = MAX_READ_BYTES): String? {
        val target = resolveSafeLogFile(fileName) ?: return null
        if (!target.isFile) return null
        val limit = maxBytes.coerceAtLeast(1)
        return runCatching {
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0
            var truncated = false
            target.inputStream().use { input ->
                while (true) {
                    val remaining = limit - total
                    if (remaining <= 0) {
                        if (input.read() >= 0) truncated = true
                        break
                    }
                    val n = input.read(buf, 0, minOf(buf.size, remaining))
                    if (n < 0) break
                    out.write(buf, 0, n)
                    total += n
                }
            }
            val text = out.toString(Charsets.UTF_8.name())
            if (truncated) "$text\n... [truncated after $limit bytes]" else text
        }.onFailure { Timber.w(it, "Failed to read crash log: %s", target.name) }
            .getOrNull()
    }

    /** 删除单份崩溃或 Lua 异常报告及遗留临时文件（与写入、读取严格对称，带路径穿越拦截）。 */
    fun deleteCrashLog(fileName: String): Boolean {
        val target = resolveSafeLogFile(fileName) ?: return false
        val tmp = File(crashDir, "${target.name}.tmp")
        val deletedTmp = tmp.isFile && tmp.delete()
        val deletedMain = target.isFile && target.delete()
        return deletedMain || deletedTmp
    }

    /** 清理写入中断遗留的 `*.tmp` 临时崩溃报告文件，返回清理个数。 */
    fun cleanupOrphanTemps(): Int {
        if (!crashDir.isDirectory) return 0
        var removed = 0
        crashDir.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }
            ?.forEach { if (it.delete()) removed++ }
        return removed
    }

    fun clearAll(): Int {
        if (!crashDir.isDirectory) return 0
        var removed = 0
        crashDir.listFiles { f -> f.isFile && (f.name.endsWith(".log") || f.name.endsWith(".tmp")) }
            ?.forEach { if (it.delete()) removed++ }
        return removed
    }

    private fun resolveSafeLogFile(fileName: String): File? {
        if (fileName.isBlank() || fileName.contains('/') || fileName.contains('\\') || fileName.contains("..")) {
            return null
        }
        val target = File(crashDir, fileName)
        val canonicalDir = runCatching { crashDir.canonicalPath }.getOrNull() ?: return null
        val canonicalFile = runCatching { target.canonicalPath }.getOrNull() ?: return null
        if (!canonicalFile.startsWith(canonicalDir + File.separator)) return null
        return target
    }

    private fun parseEntry(file: File): CrashLogEntry {
        var detectedKind = if (file.name.startsWith("lua_error_")) CrashReportKind.LUA_ERROR else CrashReportKind.JVM_CRASH
        var scriptId: String? = null
        var summary = file.name
        runCatching {
            file.useLines(Charsets.UTF_8) { seq ->
                for (line in seq.take(20)) {
                    when {
                        line.startsWith("Kind:") -> {
                            val token = line.removePrefix("Kind:").trim()
                            CrashReportKind.entries.firstOrNull { it.name == token }?.let { detectedKind = it }
                        }
                        line.startsWith("ScriptId:") -> {
                            scriptId = line.removePrefix("ScriptId:").trim().takeIf { it.isNotEmpty() }
                        }
                        line.startsWith("Exception:") -> {
                            val parsed = line.removePrefix("Exception:").trim()
                            if (parsed.isNotBlank()) summary = parsed
                        }
                    }
                }
            }
        }.onFailure { err ->
            Timber.w(err, "Failed to parse crash report header: %s", file.name)
        }
        return CrashLogEntry(
            fileName = file.name,
            lastModifiedMs = file.lastModified(),
            sizeBytes = file.length(),
            summary = summary,
            kind = detectedKind,
            scriptId = scriptId,
        )
    }

    private fun writeAtomically(outFile: File, content: String, nowMs: Long) {
        val tmp = File(crashDir, "${outFile.name}.tmp")
        try {
            tmp.writeText(content, Charsets.UTF_8)
            if (!tmp.renameTo(outFile)) {
                outFile.writeText(content, Charsets.UTF_8)
                tmp.delete()
            }
            outFile.setLastModified(nowMs)
        } catch (t: Throwable) {
            tmp.delete()
            throw t
        }
    }

    private fun pruneOldFiles() {
        cleanupOrphanTemps()
        val keep = maxFiles.coerceAtLeast(1)
        val files = crashDir.listFiles { f -> f.isFile && f.name.endsWith(".log") }
            ?.sortedWith(compareByDescending<File> { it.lastModified() }.thenByDescending { it.name })
            ?: return
        if (files.size > keep) {
            files.drop(keep).forEach { it.delete() }
        }
    }

    companion object {
        const val CRASH_DIR_NAME = "crash_logs"
        const val DEFAULT_MAX_FILES = 20
        internal const val MAX_READ_BYTES = 2 * 1024 * 1024

        @Volatile
        private var installed = false

        fun crashDirectory(context: Context): File {
            val base = context.getExternalFilesDir(null) ?: context.filesDir
            return File(base, CRASH_DIR_NAME)
        }

        fun forContext(context: Context): CrashLogManager = CrashLogManager(crashDirectory(context))

        fun formatEntryListText(entries: List<CrashLogEntry>): String {
            if (entries.isEmpty()) return "No crash or Lua error reports archived."
            val fmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            return entries.joinToString("\n") { e ->
                buildString {
                    append(e.fileName)
                    append(" [").append(e.kind.name).append("]")
                    e.scriptId?.let { append(" script=").append(it) }
                    append(" time=").append(fmt.format(Date(e.lastModifiedMs)))
                    append(" size=").append(e.sizeBytes).append("B")
                    append(" summary=").append(e.summary)
                }
            }
        }

        fun formatEntryListJson(entries: List<CrashLogEntry>): JsonObject = buildJsonObject {
            put("count", entries.size)
            putJsonArray("reports") {
                for (e in entries) {
                    add(
                        buildJsonObject {
                            put("fileName", e.fileName)
                            put("kind", e.kind.name)
                            e.scriptId?.let { put("scriptId", it) }
                            put("lastModifiedMs", e.lastModifiedMs)
                            put("sizeBytes", e.sizeBytes)
                            put("summary", e.summary)
                        },
                    )
                }
            }
        }

        fun installGlobalHandler(
            context: Context,
            appVersionName: String,
            appVersionCode: Int,
        ) {
            if (installed) return
            synchronized(this) {
                if (installed) return
                val manager = forContext(context.applicationContext)
                val previous = Thread.getDefaultUncaughtExceptionHandler()
                Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
                    try {
                        manager.writeCrash(
                            threadName = "${thread.name} (id=${thread.id})",
                            throwable = throwable,
                            appVersionName = appVersionName,
                            appVersionCode = appVersionCode,
                        )
                    } catch (_: Throwable) {
                        // 崩溃收尾绝不二次抛出
                    } finally {
                        previous?.uncaughtException(thread, throwable)
                    }
                }
                installed = true
            }
        }

        internal fun defaultDeviceSummary(): String {
            val abi = runCatching { Build.SUPPORTED_ABIS?.firstOrNull().orEmpty() }.getOrDefault("")
            val brand = runCatching { Build.BRAND.orEmpty() }.getOrDefault("")
            val model = runCatching { Build.MODEL.orEmpty() }.getOrDefault("")
            val release = runCatching { Build.VERSION.RELEASE.orEmpty() }.getOrDefault("")
            val sdk = runCatching { Build.VERSION.SDK_INT }.getOrDefault(0)
            return "$brand $model / Android $release (API $sdk) / $abi".trim()
        }
    }
}
