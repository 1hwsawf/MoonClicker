package com.xaxaxax.moonclicker.workbench

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import timber.log.Timber

/**
 * 标准化 MCP 错误码，随 `isError = true` 一并返回给调用方（保留原始文本兼容旧客户端）。
 */
enum class McpErrorCode {
    INVALID_ARGUMENT,
    SECURITY_VIOLATION,
    NOT_FOUND,
    CONFLICT,
    SERVICE_UNAVAILABLE,
    EXECUTION_FAILED,
    INTERNAL_ERROR,
}

/** 带有标准化错误码的 MCP 工具异常。 */
internal class McpToolException(
    val code: McpErrorCode,
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause)

object McpErrorClassifier {
    fun classify(error: Throwable): McpErrorCode {
        if (error is McpToolException) return error.code
        val msg = error.message.orEmpty().lowercase(Locale.US)
        return when {
            error is SecurityException -> McpErrorCode.SECURITY_VIOLATION
            error is NoSuchElementException -> McpErrorCode.NOT_FOUND
            error is IllegalArgumentException -> McpErrorCode.INVALID_ARGUMENT
            msg.contains("escapes") || msg.contains("traversal") || msg.contains("forbidden") ->
                McpErrorCode.SECURITY_VIOLATION
            msg.contains("missing ") || msg.contains("invalid ") || msg.contains("must ") || msg.contains("requires ") ->
                McpErrorCode.INVALID_ARGUMENT
            msg.contains("not found") || msg.contains("no such") || msg.contains("unknown script") ->
                McpErrorCode.NOT_FOUND
            msg.contains("already exists") || msg.contains("already running") || msg.contains("conflict") ->
                McpErrorCode.CONFLICT
            msg.contains("not connected") || msg.contains("unavailable") || msg.contains("requires android") ->
                McpErrorCode.SERVICE_UNAVAILABLE
            error is IllegalStateException -> McpErrorCode.EXECUTION_FAILED
            else -> McpErrorCode.INTERNAL_ERROR
        }
    }
}

/** 单条 MCP 关键操作审计日志记录（持久化 JSONL）。 */
@Serializable
data class McpAuditRecord(
    val timestampMs: Long,
    val tool: String,
    val category: String,
    val argsSummary: String,
    val success: Boolean,
    val errorCode: String? = null,
    val durationMs: Long,
    val detail: String = "",
)

/**
 * MCP 调用审计日志持久化存储：
 * - 将关键写操作（启停脚本、修改定时、执行 REPL、模板/变量变更、设备注入等）与全部失败调用落盘至 JSONL；
 * - 自动脱敏/截断大体积或敏感参数（如 `pngBase64`、`token`、`password`、`code`）；
 * - 支持按条数与字节上限滚动裁剪，提供对称的 `record` / `readRecent` / `clear` 能力。
 */
@Singleton
class McpAuditStore private constructor(
    private val auditFile: File,
    maxEntries: Int,
    maxBytes: Long,
) {
    private val safeMaxEntries: Int = maxEntries.coerceAtLeast(1)
    private val safeMaxBytes: Long = maxBytes.coerceAtLeast(1024L)

    @Inject
    constructor(@ApplicationContext context: Context) : this(
        auditFile = File(File(context.getExternalFilesDir(null) ?: context.filesDir, AUDIT_DIR), AUDIT_FILE_NAME),
        maxEntries = DEFAULT_MAX_ENTRIES,
        maxBytes = DEFAULT_MAX_BYTES,
    )

    private val lock = Any()
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    fun filePath(): String = auditFile.absolutePath

    fun record(
        tool: String,
        args: JsonObject,
        success: Boolean,
        durationMs: Long,
        errorCode: McpErrorCode? = null,
        detail: String = "",
        nowMs: Long = System.currentTimeMillis(),
    ): McpAuditRecord {
        val entry = McpAuditRecord(
            timestampMs = nowMs,
            tool = tool,
            category = categoryOf(tool),
            argsSummary = summarizeArgs(args),
            success = success,
            errorCode = errorCode?.name,
            durationMs = durationMs.coerceAtLeast(0L),
            detail = detail.take(MAX_DETAIL_CHARS),
        )
        synchronized(lock) {
            runCatching {
                auditFile.parentFile?.mkdirs()
                val line = json.encodeToString(entry)
                auditFile.appendText(line + "\n", Charsets.UTF_8)
                trimIfNeededLocked()
            }.onFailure { err ->
                Timber.e(err, "Failed to persist MCP audit record for %s", tool)
            }
        }
        return entry
    }

    fun readRecent(
        limit: Int = DEFAULT_READ_LIMIT,
        toolFilter: String? = null,
        onlyErrors: Boolean = false,
    ): List<McpAuditRecord> {
        val safeLimit = limit.coerceIn(1, safeMaxEntries)
        val filter = toolFilter?.trim()?.takeIf { it.isNotEmpty() }
        synchronized(lock) {
            if (!auditFile.isFile) return emptyList()
            val rawLines = runCatching { readBoundedTailLinesLocked() }
                .onFailure { Timber.w(it, "Failed to read MCP audit log: %s", auditFile.name) }
                .getOrDefault(emptyList())
            val all = rawLines
                .asReversed()
                .mapNotNull { line ->
                    if (line.isBlank()) return@mapNotNull null
                    runCatching { json.decodeFromString<McpAuditRecord>(line) }
                        .onFailure { Timber.w(it, "Skipping malformed MCP audit JSONL entry") }
                        .getOrNull()
                }
            return all
                .asSequence()
                .filter { rec ->
                    (filter == null || rec.tool.equals(filter, ignoreCase = true)) &&
                        (!onlyErrors || !rec.success)
                }
                .take(safeLimit)
                .toList()
        }
    }

    /** 对称清空持久化审计文件及遗留临时文件。 */
    fun clear(): Boolean = synchronized(lock) {
        val tmp = auditFile.parentFile?.let { File(it, "${auditFile.name}.tmp") }
        if (tmp != null && tmp.exists()) {
            tmp.delete()
        }
        if (!auditFile.exists()) return@synchronized true
        auditFile.delete()
    }

    /** 清理裁剪中断遗留的 `*.tmp` 临时审计文件，返回清理个数。 */
    fun cleanupOrphanTemps(): Int = synchronized(lock) {
        val parent = auditFile.parentFile ?: return@synchronized 0
        if (!parent.isDirectory) return@synchronized 0
        var removed = 0
        parent.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }
            ?.forEach { if (it.delete()) removed++ }
        removed
    }

    private fun readBoundedTailLinesLocked(): List<String> {
        val scanLimit = maxOf(safeMaxBytes * 2L, MIN_TAIL_SCAN_BYTES).coerceAtMost(MAX_TAIL_SCAN_BYTES)
        val length = auditFile.length()
        if (length <= scanLimit) {
            return auditFile.readLines(Charsets.UTF_8)
        }
        val startOffset = (length - scanLimit).coerceAtLeast(0L)
        val bytes = ByteArray(scanLimit.toInt())
        RandomAccessFile(auditFile, "r").use { raf ->
            raf.seek(startOffset)
            raf.readFully(bytes)
        }
        val text = String(bytes, Charsets.UTF_8)
        // 跳过截断的第一条残缺行
        val firstNewline = text.indexOf('\n')
        val clean = if (firstNewline >= 0) text.substring(firstNewline + 1) else text
        return clean.lines()
    }

    private fun trimIfNeededLocked() {
        if (!auditFile.isFile) return
        if (auditFile.length() <= safeMaxBytes) {
            val lines = readBoundedTailLinesLocked()
            if (lines.size <= safeMaxEntries) return
            rewriteLocked(lines.takeLast(safeMaxEntries))
            return
        }
        val lines = readBoundedTailLinesLocked()
        val kept = ArrayDeque<String>()
        var bytes = 0L
        for (i in lines.lastIndex downTo 0) {
            val line = lines[i]
            if (line.isBlank()) continue
            val lineBytes = line.toByteArray(Charsets.UTF_8).size + 1L
            if (kept.size >= safeMaxEntries || (kept.isNotEmpty() && bytes + lineBytes > safeMaxBytes)) {
                break
            }
            kept.addFirst(line)
            bytes += lineBytes
        }
        rewriteLocked(kept.toList())
    }

    private fun rewriteLocked(lines: List<String>) {
        val parent = auditFile.parentFile ?: return
        parent.mkdirs()
        val tmp = File(parent, "${auditFile.name}.tmp")
        try {
            tmp.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
            if (!tmp.renameTo(auditFile)) {
                auditFile.writeText(lines.joinToString("\n") + "\n", Charsets.UTF_8)
                tmp.delete()
            }
        } catch (t: Throwable) {
            runCatching { if (tmp.exists()) tmp.delete() }
            throw t
        }
    }

    companion object {
        const val AUDIT_DIR = "mcp_audit"
        const val AUDIT_FILE_NAME = "mcp_audit.jsonl"
        const val DEFAULT_MAX_ENTRIES = 500
        const val DEFAULT_READ_LIMIT = 50
        const val DEFAULT_MAX_BYTES = 512L * 1024L
        private const val MIN_TAIL_SCAN_BYTES = 2L * 1024L * 1024L
        private const val MAX_TAIL_SCAN_BYTES = 8L * 1024L * 1024L
        private const val MAX_DETAIL_CHARS = 240
        private const val MAX_VALUE_CHARS = 64

        private val REDACTED_KEYS = setOf("pngbase64", "token", "password", "secret", "authorization", "apikey", "api_key", "bearer", "cookie", "privatekey", "private_key", "passphrase")
        private val REDACTED_SUBSTRINGS = listOf("token", "password", "secret", "apikey", "api_key", "privatekey", "private_key", "passphrase", "authorization", "cookie", "bearer")
        private val TRUNCATED_KEYS = setOf("code", "content", "source")

        /** 需要默认落盘审计的关键写操作/高影响 MCP 工具集合。 */
        val AUDITED_WRITE_TOOLS: Set<String> = setOf(
            "start_script",
            "stop_script",
            "pause_script",
            "resume_script",
            "push_and_run_script",
            "repl_eval",
            "repl_reset",
            "tap",
            "swipe",
            "save_script_template",
            "crop_script_template",
            "delete_script_template",
            "cleanup_orphan_templates",
            "set_script_schedule",
            "remove_script_schedule",
            "set_script_variable",
            "remove_script_variable",
            "recover_channel",
            "reclaim_orphan_displays",
            "add_subscription",
            "remove_subscription",
            "sync_subscription",
            "rollback_subscription_script",
            "clear_black_overlay",
            "clear_script_run_history",
            "clear_crash_reports",
            "clear_mcp_audit_logs",
            "set_boot_autostart",
            "cancel_boot_autostart",
            "delete_component",
        )

        fun shouldAudit(toolName: String, failed: Boolean): Boolean =
            failed || toolName in AUDITED_WRITE_TOOLS

        fun categoryOf(toolName: String): String = when {
            toolName.contains("script") && (toolName.startsWith("start") || toolName.startsWith("stop") || toolName.startsWith("pause") || toolName.startsWith("resume") || toolName.startsWith("push_and_run")) -> "SCRIPT_RUN"
            toolName.startsWith("repl_") -> "REPL"
            toolName.contains("schedule") -> "SCHEDULE"
            toolName.contains("template") || toolName.contains("asset") -> "TEMPLATE"
            toolName.contains("variable") -> "VARIABLE"
            toolName == "tap" || toolName == "swipe" -> "INPUT"
            toolName.contains("audit") -> "AUDIT"
            toolName.contains("boot_autostart") -> "BOOT_AUTOSTART"
            toolName.contains("subscription") -> "SUBSCRIPTION"
            toolName.contains("component") -> "COMPONENT"
            else -> "SYSTEM"
        }

        fun summarizeArgs(args: JsonObject): String {
            if (args.isEmpty()) return "{}"
            return args.entries.joinToString(", ", prefix = "{", postfix = "}") { (k, v) ->
                val lk = k.lowercase(Locale.US)
                val raw = (v as? JsonPrimitive)?.contentOrNull ?: v.toString()
                val isSensitive = lk in REDACTED_KEYS || REDACTED_SUBSTRINGS.any { lk.contains(it) }
                val safeVal = when {
                    isSensitive -> "<redacted:${raw.length}c>"
                    lk in TRUNCATED_KEYS && raw.length > MAX_VALUE_CHARS ->
                        raw.take(MAX_VALUE_CHARS).replace('\n', ' ') + "…(${raw.length}c)"
                    raw.length > MAX_VALUE_CHARS ->
                        raw.take(MAX_VALUE_CHARS).replace('\n', ' ') + "…"
                    else -> raw.replace('\n', ' ')
                }
                "$k=$safeVal"
            }
        }

        fun formatTimestamp(ms: Long): String =
            SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date(ms))

        fun forDirectory(
            dir: File,
            maxEntries: Int = DEFAULT_MAX_ENTRIES,
            maxBytes: Long = DEFAULT_MAX_BYTES,
        ): McpAuditStore = McpAuditStore(
            auditFile = File(dir, AUDIT_FILE_NAME),
            maxEntries = maxEntries,
            maxBytes = maxBytes,
        )
    }
}
