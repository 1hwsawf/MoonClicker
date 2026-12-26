package com.xaxaxax.moonclicker.script

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton

/** 脚本启动触发来源。 */
@Serializable
enum class RunTriggerSource(val label: String) {
    MANUAL("手动"),
    SCHEDULED("定时"),
    MCP("MCP/远控"),
    FLOATING("悬浮窗"),
    RESTART("重跑"),
}

/** 脚本退出原因。 */
@Serializable
enum class RunExitReason(val label: String) {
    RUNNING("运行中"),
    NORMAL("正常结束"),
    MANUAL_STOP("手动停止"),
    SCHEDULED_STOP("定时停止"),
    TIMEOUT("超时自停"),
    CRASH("异常崩溃"),
    START_FAILED("启动失败"),
    APP_INTERRUPTED("进程中断"),
}

/** 单次脚本运行持久化记录。 */
@Serializable
data class ScriptRunRecord(
    val runId: String,
    val scriptId: String,
    val scriptName: String,
    val displayId: Int,
    val triggerSource: RunTriggerSource,
    val startedAtMs: Long,
    val endedAtMs: Long? = null,
    val durationMs: Long = 0L,
    val exitReason: RunExitReason = RunExitReason.RUNNING,
    val errorSummary: String? = null,
)

/** 单个脚本的运行统计汇总。 */
data class ScriptRunStats(
    val scriptId: String,
    val totalRuns: Int,
    val completedRuns: Int,
    val successCount: Int,
    val crashCount: Int,
    val stoppedCount: Int,
    val successRatePercent: Int,
    val totalDurationMs: Long,
    val averageDurationMs: Long,
    val lastRun: ScriptRunRecord?,
)

/**
 * 脚本运行历史统计与退出原因持久化仓库（AUD-C2 / M5-3）：
 *
 * - 按 `scriptId` 原子落盘至 `<files>/script_run_history/<safeId>.json`，App 重启后不丢失。
 * - 自动限制每脚本历史条数上限，避免长时运行无限膨胀。
 * - 支持进程异常强杀后的自愈恢复（将遗留 `RUNNING` 记录收敛为 `APP_INTERRUPTED`）。
 * - 供 `ScriptSession`、详情页 UI 与 Workbench MCP 统一读写与清理。
 */
@Singleton
class ScriptRunHistoryStore private constructor(
    private val historyDir: File,
    maxRecordsPerScript: Int,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        historyDir = File(context.getExternalFilesDir(null) ?: context.filesDir, HISTORY_DIR),
        maxRecordsPerScript = DEFAULT_MAX_RECORDS,
    )

    private val safeMaxRecords: Int = maxRecordsPerScript.coerceAtLeast(1)

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    private val locks = ConcurrentHashMap<String, Any>()
    private val runSeq = AtomicLong(0L)
    private val revisionSeq = AtomicLong(0L)
    private val revision = MutableStateFlow(0L)

    /** 按规范化后的磁盘文件名键控锁，确保按原始 scriptId 与按文件名扫描的路径共享同一互斥锁。 */
    private fun lockFor(scriptIdOrSafeName: String): Any {
        val normalizedKey = ScriptLogExporter.sanitizeName(scriptIdOrSafeName)
        return locks.computeIfAbsent(normalizedKey) { Any() }
    }

    private fun fileFor(scriptId: String): File {
        val safe = ScriptLogExporter.sanitizeName(scriptId)
        return SafePath.resolve(historyDir, "$safe.json") ?: File(historyDir, "script.json")
    }

    private fun notifyChanged() {
        revision.value = revisionSeq.incrementAndGet()
    }

    /** 记录脚本启动（初始状态为 [RunExitReason.RUNNING]）。 */
    fun recordStart(
        scriptId: String,
        scriptName: String,
        displayId: Int,
        triggerSource: RunTriggerSource,
        startedAtMs: Long = System.currentTimeMillis(),
    ): ScriptRunRecord {
        val record = ScriptRunRecord(
            runId = "${startedAtMs}-${runSeq.incrementAndGet()}",
            scriptId = scriptId,
            scriptName = scriptName,
            displayId = displayId,
            triggerSource = triggerSource,
            startedAtMs = startedAtMs,
            endedAtMs = null,
            durationMs = 0L,
            exitReason = RunExitReason.RUNNING,
            errorSummary = null,
        )
        if (scriptId.isBlank()) return record
        synchronized(lockFor(scriptId)) {
            val current = readRecordsLocked(scriptId).toMutableList()
            current.add(record)
            writeRecordsLocked(scriptId, current.takeLast(safeMaxRecords))
        }
        notifyChanged()
        return record
    }

    /** 记录脚本结束（更新结束时间、耗时、退出原因与可选错误摘要）。 */
    fun recordFinish(
        scriptId: String,
        runId: String,
        exitReason: RunExitReason,
        endedAtMs: Long = System.currentTimeMillis(),
        errorSummary: String? = null,
    ): ScriptRunRecord? {
        if (scriptId.isBlank() || runId.isBlank()) return null
        var updatedRecord: ScriptRunRecord? = null
        synchronized(lockFor(scriptId)) {
            val current = readRecordsLocked(scriptId).toMutableList()
            val idx = current.indexOfLast { it.runId == runId }
            if (idx < 0) return null
            val existing = current[idx]
            val safeEnd = endedAtMs.coerceAtLeast(existing.startedAtMs)
            val finished = existing.copy(
                endedAtMs = safeEnd,
                durationMs = (safeEnd - existing.startedAtMs).coerceAtLeast(0L),
                exitReason = exitReason,
                errorSummary = errorSummary?.trim()?.takeIf { it.isNotEmpty() }?.take(MAX_ERROR_SUMMARY_CHARS),
            )
            current[idx] = finished
            writeRecordsLocked(scriptId, current.takeLast(safeMaxRecords))
            updatedRecord = finished
        }
        notifyChanged()
        return updatedRecord
    }

    /** 记录启动前即失败（例如权限不足、缺少 uniqueId、目标显示器不可用）。 */
    fun recordStartFailure(
        scriptId: String,
        scriptName: String,
        displayId: Int,
        triggerSource: RunTriggerSource,
        errorSummary: String,
        nowMs: Long = System.currentTimeMillis(),
    ): ScriptRunRecord {
        val record = ScriptRunRecord(
            runId = "${nowMs}-${runSeq.incrementAndGet()}",
            scriptId = scriptId,
            scriptName = scriptName,
            displayId = displayId,
            triggerSource = triggerSource,
            startedAtMs = nowMs,
            endedAtMs = nowMs,
            durationMs = 0L,
            exitReason = RunExitReason.START_FAILED,
            errorSummary = errorSummary.trim().take(MAX_ERROR_SUMMARY_CHARS),
        )
        if (scriptId.isBlank()) return record
        synchronized(lockFor(scriptId)) {
            val current = readRecordsLocked(scriptId).toMutableList()
            current.add(record)
            writeRecordsLocked(scriptId, current.takeLast(safeMaxRecords))
        }
        notifyChanged()
        return record
    }

    /**
     * 进程重启自愈：将上次 App 被强杀或崩溃时遗留的 `RUNNING` 记录标记为 [RunExitReason.APP_INTERRUPTED]。
     * @return 被收敛修复的记录条数。
     */
    fun recoverInterruptedRuns(nowMs: Long = System.currentTimeMillis()): Int {
        if (!historyDir.isDirectory) return 0
        var recovered = 0
        val files = historyDir.listFiles { f -> f.isFile && f.name.endsWith(".json") }.orEmpty()
        for (file in files) {
            val key = file.name.removeSuffix(".json")
            synchronized(lockFor(key)) {
                val records = readFileLocked(file).toMutableList()
                var changed = false
                for (i in records.indices) {
                    val rec = records[i]
                    if (rec.exitReason == RunExitReason.RUNNING) {
                        val safeEnd = nowMs.coerceAtLeast(rec.startedAtMs)
                        records[i] = rec.copy(
                            endedAtMs = safeEnd,
                            durationMs = (safeEnd - rec.startedAtMs).coerceAtLeast(0L),
                            exitReason = RunExitReason.APP_INTERRUPTED,
                            errorSummary = rec.errorSummary ?: "应用进程异常退出，运行记录已自动收敛",
                        )
                        changed = true
                        recovered++
                    }
                }
                if (changed) {
                    writeFileLocked(file, records.takeLast(safeMaxRecords))
                }
            }
        }
        cleanupOrphanTemps()
        if (recovered > 0) notifyChanged()
        return recovered
    }

    /** 清理异常中断遗留的 `*.tmp` 临时历史文件，返回清理个数。 */
    fun cleanupOrphanTemps(): Int {
        if (!historyDir.isDirectory) return 0
        var removed = 0
        val temps = historyDir.listFiles { f -> f.isFile && f.name.endsWith(".tmp") }.orEmpty()
        for (tmp in temps) {
            if (tmp.delete()) {
                removed++
            }
        }
        return removed
    }

    /** 对称回收已删除脚本残留的运行历史文件（保留 [existingScriptIds] 对应历史），返回清理个数。 */
    fun pruneOrphans(existingScriptIds: Set<String>): Int {
        if (!historyDir.isDirectory) return 0
        val allowedNames = existingScriptIds
            .filter { it.isNotBlank() }
            .map { ScriptLogExporter.sanitizeName(it) }
            .toSet()
        var removed = 0
        val files = historyDir.listFiles { f ->
            f.isFile && (f.name.endsWith(".json") || f.name.endsWith(".json.tmp"))
        }.orEmpty()
        for (file in files) {
            val baseName = file.name.removeSuffix(".tmp").removeSuffix(".json")
            if (baseName !in allowedNames) {
                synchronized(lockFor(baseName)) {
                    if (file.exists() && file.delete()) {
                        removed++
                    }
                }
            }
        }
        if (removed > 0) notifyChanged()
        return removed
    }

    /** 查询指定脚本的运行历史（按开始时间倒序，最新在前）。 */
    fun listRuns(
        scriptId: String,
        limit: Int = DEFAULT_READ_LIMIT,
        exitReasonFilter: RunExitReason? = null,
    ): List<ScriptRunRecord> {
        if (scriptId.isBlank()) return emptyList()
        val safeLimit = limit.coerceIn(1, safeMaxRecords)
        val all = synchronized(lockFor(scriptId)) { readRecordsLocked(scriptId) }
        val filtered = if (exitReasonFilter == null) all else all.filter { it.exitReason == exitReasonFilter }
        return filtered.asReversed().take(safeLimit)
    }

    /** 汇总指定脚本的统计指标（总次数、成功率、异常数、总耗时、平均耗时与最近一次记录）。 */
    fun computeStats(scriptId: String): ScriptRunStats {
        val all = if (scriptId.isBlank()) emptyList() else synchronized(lockFor(scriptId)) { readRecordsLocked(scriptId) }
        val completed = all.filter { it.exitReason != RunExitReason.RUNNING }
        val success = completed.count { it.exitReason == RunExitReason.NORMAL }
        val crashes = completed.count {
            it.exitReason == RunExitReason.CRASH || it.exitReason == RunExitReason.START_FAILED
        }
        val stopped = completed.count {
            it.exitReason == RunExitReason.MANUAL_STOP ||
                it.exitReason == RunExitReason.SCHEDULED_STOP ||
                it.exitReason == RunExitReason.TIMEOUT ||
                it.exitReason == RunExitReason.APP_INTERRUPTED
        }
        val totalDuration = completed.sumOf { it.durationMs.coerceAtLeast(0L) }
        val avgDuration = if (completed.isEmpty()) 0L else totalDuration / completed.size
        val rate = if (completed.isEmpty()) 0 else ((success * 100.0) / completed.size).toInt().coerceIn(0, 100)
        return ScriptRunStats(
            scriptId = scriptId,
            totalRuns = all.size,
            completedRuns = completed.size,
            successCount = success,
            crashCount = crashes,
            stoppedCount = stopped,
            successRatePercent = rate,
            totalDurationMs = totalDuration,
            averageDurationMs = avgDuration,
            lastRun = all.lastOrNull(),
        )
    }

    /** 清空指定脚本的运行历史记录及遗留临时文件（与写入严格对称）。 */
    fun clear(scriptId: String): Boolean {
        if (scriptId.isBlank()) return false
        val deleted = synchronized(lockFor(scriptId)) {
            val file = fileFor(scriptId)
            val tmp = File(historyDir, "${file.name}.tmp")
            val deletedTmp = if (tmp.exists()) tmp.delete() else false
            val deletedMain = if (file.exists()) file.delete() else false
            deletedMain || deletedTmp
        }
        notifyChanged()
        return deleted
    }

    fun historyFlow(scriptId: String, limit: Int = DEFAULT_READ_LIMIT): Flow<List<ScriptRunRecord>> =
        revision.map { listRuns(scriptId, limit = limit) }.distinctUntilChanged()

    fun statsFlow(scriptId: String): Flow<ScriptRunStats> =
        revision.map { computeStats(scriptId) }.distinctUntilChanged()

    private fun readRecordsLocked(scriptId: String): List<ScriptRunRecord> =
        readFileLocked(fileFor(scriptId))

    private fun readFileLocked(file: File): List<ScriptRunRecord> {
        if (!file.isFile) return emptyList()
        val length = file.length()
        if (length > MAX_HISTORY_FILE_BYTES) {
            Timber.w(
                "Script run history file exceeds %d bytes (%d bytes), ignoring to prevent OOM: %s",
                MAX_HISTORY_FILE_BYTES,
                length,
                file.absolutePath,
            )
            return emptyList()
        }
        return runCatching {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.isBlank()) emptyList() else json.decodeFromString<List<ScriptRunRecord>>(raw)
        }.onFailure { err ->
            Timber.w(err, "Failed to read script run history: %s", file.absolutePath)
        }.getOrDefault(emptyList())
    }

    private fun writeRecordsLocked(scriptId: String, records: List<ScriptRunRecord>) {
        writeFileLocked(fileFor(scriptId), records)
    }

    private fun writeFileLocked(file: File, records: List<ScriptRunRecord>) {
        val tmp = File(historyDir, "${file.name}.tmp")
        runCatching {
            if (!historyDir.exists()) historyDir.mkdirs()
            val payload = json.encodeToString(records)
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { err ->
            tmp.delete()
            Timber.e(err, "Failed to persist script run history: %s", file.absolutePath)
        }
    }

    companion object {
        const val HISTORY_DIR = "script_run_history"
        const val DEFAULT_MAX_RECORDS = 200
        const val DEFAULT_READ_LIMIT = 50
        private const val MAX_ERROR_SUMMARY_CHARS = 300
        internal const val MAX_HISTORY_FILE_BYTES = 4L * 1024L * 1024L

        fun forDirectory(
            historyDir: File,
            maxRecordsPerScript: Int = DEFAULT_MAX_RECORDS,
        ): ScriptRunHistoryStore = ScriptRunHistoryStore(historyDir, maxRecordsPerScript)
    }
}

/** 运行历史与统计格式化工具（供 MCP 与 UI 复用）。 */
object ScriptRunHistoryFormatter {

    fun formatDuration(durationMs: Long): String {
        val sec = (durationMs.coerceAtLeast(0L)) / 1000L
        return when {
            sec < 60L -> "${sec}s"
            sec < 3600L -> "${sec / 60L}m${sec % 60L}s"
            else -> "${sec / 3600L}h${(sec % 3600L) / 60L}m"
        }
    }

    fun formatTime(epochMs: Long): String =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.US).format(Date(epochMs))

    fun formatText(stats: ScriptRunStats, runs: List<ScriptRunRecord>): String = buildString {
        append("scriptId=").append(stats.scriptId)
        append(" totalRuns=").append(stats.totalRuns)
        append(" completed=").append(stats.completedRuns)
        append(" success=").append(stats.successCount)
        append(" crash=").append(stats.crashCount)
        append(" stopped=").append(stats.stoppedCount)
        append(" successRate=").append(stats.successRatePercent).append("%")
        append(" avgDuration=").append(formatDuration(stats.averageDurationMs))
        append(" totalDuration=").append(formatDuration(stats.totalDurationMs))
        if (runs.isEmpty()) {
            append("\nruns: (none)")
        } else {
            append("\nruns:")
            for (r in runs) {
                append("\n  - [").append(formatTime(r.startedAtMs)).append("] ")
                append("reason=").append(r.exitReason.name).append("(").append(r.exitReason.label).append(") ")
                append("source=").append(r.triggerSource.name).append(" ")
                append("display=").append(r.displayId).append(" ")
                append("duration=").append(formatDuration(r.durationMs))
                if (!r.errorSummary.isNullOrBlank()) {
                    append(" error=").append(r.errorSummary)
                }
            }
        }
    }

    fun toJson(stats: ScriptRunStats, runs: List<ScriptRunRecord>): JsonObject = buildJsonObject {
        put("scriptId", stats.scriptId)
        putJsonObject("stats") {
            put("totalRuns", stats.totalRuns)
            put("completedRuns", stats.completedRuns)
            put("successCount", stats.successCount)
            put("crashCount", stats.crashCount)
            put("stoppedCount", stats.stoppedCount)
            put("successRatePercent", stats.successRatePercent)
            put("totalDurationMs", stats.totalDurationMs)
            put("averageDurationMs", stats.averageDurationMs)
        }
        putJsonArray("runs") {
            for (r in runs) {
                add(
                    buildJsonObject {
                        put("runId", r.runId)
                        put("scriptName", r.scriptName)
                        put("displayId", r.displayId)
                        put("triggerSource", r.triggerSource.name)
                        put("startedAtMs", r.startedAtMs)
                        r.endedAtMs?.let { put("endedAtMs", it) }
                        put("durationMs", r.durationMs)
                        put("exitReason", r.exitReason.name)
                        r.errorSummary?.let { put("errorSummary", it) }
                    },
                )
            }
        }
    }
}
