package com.xaxaxax.moonclicker.script

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

@Serializable
data class ScriptUpdateDiff(
    val scriptId: String,
    val isNewInstall: Boolean,
    val isUnchanged: Boolean,
    val localDigest: String? = null,
    val incomingDigest: String,
    val addedFiles: List<String> = emptyList(),
    val modifiedFiles: List<String> = emptyList(),
    val removedFiles: List<String> = emptyList(),
    val mainLuaAddedLines: Int = 0,
    val mainLuaRemovedLines: Int = 0,
    val versionLabel: String? = null,
    val changelog: String? = null,
) {
    fun formatSummary(): String {
        val parts = ArrayList<String>()
        if (!versionLabel.isNullOrBlank()) parts.add("v$versionLabel")
        when {
            isNewInstall -> parts.add("首次安装（${addedFiles.size} 个文件）")
            isUnchanged -> parts.add("内容无变化，已跳过")
            else -> {
                val stats = ArrayList<String>()
                if (addedFiles.isNotEmpty()) stats.add("新增 ${addedFiles.size}")
                if (modifiedFiles.isNotEmpty()) stats.add("修改 ${modifiedFiles.size}")
                if (removedFiles.isNotEmpty()) stats.add("删除 ${removedFiles.size}")
                if (mainLuaAddedLines > 0 || mainLuaRemovedLines > 0) {
                    stats.add("main.lua +$mainLuaAddedLines/-$mainLuaRemovedLines 行")
                }
                parts.add(stats.joinToString("，"))
            }
        }
        if (!changelog.isNullOrBlank()) {
            parts.add(changelog.trim().take(120))
        }
        return parts.joinToString(" · ")
    }
}

@Serializable
data class ScriptRollbackSnapshot(
    val snapshotId: String,
    val scriptId: String,
    val createdAtMs: Long,
    val contentDigest: String,
    val fileCount: Int,
    val versionLabel: String? = null,
    val changelog: String? = null,
    val reason: String = "update",
)

data class ScriptRollbackResult(
    val scriptId: String,
    val snapshotId: String,
    val restoredDigest: String,
    val restoredFileCount: Int,
    val versionLabel: String? = null,
)

/**
 * 订阅脚本版本差异比对与一键回滚快照仓库（M5-6）。
 *
 * - 通过确定性 SHA-256 目录指纹（流式分块计算，忽略运行期 `.moonclicker_kv.json`、`.tmp` 与越界符号链接）
 *   实现增量更新检测：内容无变化时跳过无效磁盘覆写。
 * - 覆盖升级前自动为上一可用版本打包 ZIP 快照并保留最近 [MAX_SNAPSHOTS_PER_SCRIPT] 份，
 *   支持一键原子回滚且保留脚本既有运行期 KV 状态。
 */
class ScriptVersionSnapshotStore(
    private val snapshotsRoot: File,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    private val lock = Any()

    /**
     * 在覆盖升级前捕获 [sourceDir] 的完整版本快照，自动裁剪超出上限的历史快照。
     */
    fun captureSnapshot(
        scriptId: String,
        sourceDir: File,
        reason: String = "update",
        versionLabel: String? = null,
        changelog: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): ScriptRollbackSnapshot? {
        if (!sourceDir.isDirectory || !File(sourceDir, Script.MAIN_FILE).isFile) return null
        val safeId = ScriptArchive.sanitizeId(scriptId)
        val scriptSnapDir = SafePath.resolve(snapshotsRoot, safeId) ?: return null

        return synchronized(lock) {
            scriptSnapDir.mkdirs()
            val files = collectTrackedFiles(sourceDir)
            if (files.isEmpty()) return@synchronized null

            val digest = computeFingerprint(sourceDir, files)
            val snapshotId = "snap-${nowMs}-${UUID.randomUUID().toString().take(6)}"
            val zipFile = File(scriptSnapDir, "$snapshotId.zip")
            val tmpZip = File(scriptSnapDir, "$snapshotId.zip.tmp")

            val archived = runCatching {
                ZipOutputStream(tmpZip.outputStream()).use { zip ->
                    for ((rel, file) in files) {
                        zip.putNextEntry(ZipEntry(rel))
                        try {
                            file.inputStream().use { it.copyTo(zip) }
                        } finally {
                            zip.closeEntry()
                        }
                    }
                }
                if (!tmpZip.renameTo(zipFile)) {
                    tmpZip.copyTo(zipFile, overwrite = true)
                    if (!tmpZip.delete()) {
                        Timber.w("Failed to delete tmp snapshot zip after fallback copy: %s", tmpZip.name)
                    }
                }
            }
            if (archived.isFailure) {
                if (tmpZip.exists() && !tmpZip.delete()) {
                    Timber.w("Failed to clean up failed tmp snapshot zip: %s", tmpZip.name)
                }
                if (zipFile.exists() && !zipFile.delete()) {
                    Timber.w("Failed to clean up partial snapshot zip: %s", zipFile.name)
                }
                Timber.w(archived.exceptionOrNull(), "Failed to capture snapshot for %s", safeId)
                return@synchronized null
            }

            val record = ScriptRollbackSnapshot(
                snapshotId = snapshotId,
                scriptId = safeId,
                createdAtMs = nowMs,
                contentDigest = digest,
                fileCount = files.size,
                versionLabel = versionLabel?.trim()?.takeIf { it.isNotEmpty() },
                changelog = changelog?.trim()?.takeIf { it.isNotEmpty() },
                reason = reason,
            )

            val history = loadHistoryLocked(scriptSnapDir).toMutableList()
            history.add(0, record)
            val droppedSnapshots = mutableListOf<ScriptRollbackSnapshot>()
            while (history.size > MAX_SNAPSHOTS_PER_SCRIPT) {
                droppedSnapshots.add(history.removeAt(history.lastIndex))
            }
            if (!saveHistoryLocked(scriptSnapDir, history)) {
                if (zipFile.exists() && !zipFile.delete()) {
                    Timber.w("Failed to clean up unindexed snapshot zip: %s", zipFile.name)
                }
                return@synchronized null
            }
            for (dropped in droppedSnapshots) {
                val droppedZip = resolveSnapshotZip(scriptSnapDir, dropped.snapshotId)
                if (droppedZip != null && droppedZip.exists() && !droppedZip.delete()) {
                    Timber.w("Failed to delete pruned snapshot zip: %s", droppedZip.name)
                }
            }
            record
        }
    }

    fun listSnapshots(scriptId: String): List<ScriptRollbackSnapshot> {
        val safeId = ScriptArchive.sanitizeId(scriptId)
        val scriptSnapDir = SafePath.resolve(snapshotsRoot, safeId) ?: return emptyList()
        return synchronized(lock) {
            loadHistoryLocked(scriptSnapDir).filter { snap ->
                resolveSnapshotZip(scriptSnapDir, snap.snapshotId)?.isFile == true
            }
        }
    }

    fun listAllSnapshots(): Map<String, List<ScriptRollbackSnapshot>> = synchronized(lock) {
        if (!snapshotsRoot.isDirectory) return emptyMap()
        val out = LinkedHashMap<String, List<ScriptRollbackSnapshot>>()
        snapshotsRoot.listFiles()
            ?.filter { it.isDirectory }
            ?.sortedBy { it.name }
            ?.forEach { dir ->
                val items = loadHistoryLocked(dir).filter { snap ->
                    resolveSnapshotZip(dir, snap.snapshotId)?.isFile == true
                }
                if (items.isNotEmpty()) {
                    out[dir.name] = items
                }
            }
        out
    }

    /**
     * 一键回滚 [scriptId] 至指定 [snapshotId]（为 null 时默认回滚至最新快照）。
     * 回滚走 [AtomicScriptTransaction.commitStagingDir] 原子替换，并保留脚本既有 `.moonclicker_kv.json`。
     */
    fun rollbackToSnapshot(
        scriptId: String,
        snapshotId: String? = null,
        scriptsRoot: File,
        logStore: PersistentLogStore? = null,
        maxEntries: Int = MAX_SNAPSHOT_ENTRIES,
        maxExtractBytes: Long = MAX_SNAPSHOT_BYTES,
    ): Result<ScriptRollbackResult> {
        val safeMaxEntries = maxEntries.coerceAtLeast(1)
        val safeMaxExtractBytes = maxExtractBytes.coerceAtLeast(1L)
        val safeId = ScriptArchive.sanitizeId(scriptId)
        val scriptSnapDir = SafePath.resolve(snapshotsRoot, safeId)
            ?: return Result.failure(IllegalArgumentException("非法脚本 ID: $scriptId"))

        val targetSnap = synchronized(lock) {
            val list = loadHistoryLocked(scriptSnapDir)
            if (snapshotId.isNullOrBlank()) {
                list.firstOrNull()
            } else {
                list.firstOrNull { it.snapshotId == snapshotId }
            }
        } ?: return Result.failure(NoSuchElementException("未找到脚本 $safeId 的可回滚快照"))

        val zipFile = resolveSnapshotZip(scriptSnapDir, targetSnap.snapshotId)
            ?: return Result.failure(SecurityException("非法快照路径: ${targetSnap.snapshotId}"))
        if (!zipFile.isFile) {
            return Result.failure(NoSuchElementException("回滚快照文件已丢失: ${targetSnap.snapshotId}"))
        }

        scriptsRoot.mkdirs()
        val stagingDir = File(scriptsRoot, "${AtomicScriptTransaction.STAGING_PREFIX}rb-${UUID.randomUUID()}")
        stagingDir.mkdirs()
        try {
            var restoredFiles = 0
            var entryCount = 0
            var totalBytes = 0L
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            ZipInputStream(zipFile.inputStream().buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    try {
                        entryCount++
                        if (entryCount > safeMaxEntries) {
                            throw SecurityException("快照条目数超过安全上限（>$safeMaxEntries）")
                        }
                        val dest = SafePath.resolve(stagingDir, entry.name)
                            ?: throw SecurityException("快照包含不安全路径: ${entry.name}")
                        if (entry.isDirectory) {
                            dest.mkdirs()
                        } else {
                            dest.parentFile?.mkdirs()
                            dest.outputStream().use { out ->
                                while (true) {
                                    val read = zip.read(buffer)
                                    if (read <= 0) break
                                    totalBytes += read
                                    if (totalBytes > safeMaxExtractBytes) {
                                        throw SecurityException("快照解压体积超过安全上限（>$safeMaxExtractBytes 字节）")
                                    }
                                    out.write(buffer, 0, read)
                                }
                            }
                            restoredFiles++
                        }
                    } finally {
                        runCatching { zip.closeEntry() }
                    }
                }
            }

            if (!File(stagingDir, Script.MAIN_FILE).isFile) {
                throw IllegalStateException("快照损坏：缺少 ${Script.MAIN_FILE}")
            }

            // 保留当前脚本目录内的运行期持久化 KV，避免版本回滚抹掉用户进度
            val existingKv = File(File(scriptsRoot, safeId), FullBackupArchive.SCRIPT_KV_FILE_NAME)
            if (existingKv.isFile) {
                existingKv.copyTo(File(stagingDir, FullBackupArchive.SCRIPT_KV_FILE_NAME), overwrite = true)
            }

            AtomicScriptTransaction.commitStagingDir(
                root = scriptsRoot,
                targetDirName = safeId,
                stagingDir = stagingDir,
                overwrite = true,
            )

            val result = ScriptRollbackResult(
                scriptId = safeId,
                snapshotId = targetSnap.snapshotId,
                restoredDigest = targetSnap.contentDigest,
                restoredFileCount = restoredFiles,
                versionLabel = targetSnap.versionLabel,
            )
            logStore?.appendSystem(
                "_system_subscription",
                "SUBSCRIPTION_ROLLBACK_OK",
                "已回滚脚本 $safeId 至快照 ${targetSnap.snapshotId} (files=$restoredFiles)",
            )
            logStore?.appendSystem(
                safeId,
                "SUBSCRIPTION_ROLLBACK_OK",
                "已一键回滚至历史快照 ${targetSnap.snapshotId}",
            )
            return Result.success(result)
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            Timber.w(t, "Failed to rollback script %s to snapshot %s", safeId, targetSnap.snapshotId)
            logStore?.appendSystem(
                "_system_subscription",
                "SUBSCRIPTION_ROLLBACK_ERROR",
                "回滚脚本 $safeId 失败: ${t.message ?: t.javaClass.simpleName}",
            )
            return Result.failure(t)
        }
    }

    /** 对称清理指定脚本的单条历史快照，返回是否存在并被移除。 */
    fun deleteSnapshot(scriptId: String, snapshotId: String): Boolean {
        if (scriptId.isBlank() || snapshotId.isBlank()) return false
        val safeId = ScriptArchive.sanitizeId(scriptId)
        val scriptSnapDir = SafePath.resolve(snapshotsRoot, safeId) ?: return false
        val zipFile = resolveSnapshotZip(scriptSnapDir, snapshotId) ?: return false
        return synchronized(lock) {
            val history = loadHistoryLocked(scriptSnapDir)
            val remaining = history.filterNot { it.snapshotId == snapshotId }
            val removedFromHistory = remaining.size != history.size
            val removedFile = if (zipFile.exists()) zipFile.delete() else false
            if (removedFromHistory) {
                saveHistoryLocked(scriptSnapDir, remaining)
            }
            removedFromHistory || removedFile
        }
    }

    /** 对称清理指定脚本的全部历史快照。 */
    fun deleteSnapshots(scriptId: String) {
        val safeId = ScriptArchive.sanitizeId(scriptId)
        val scriptSnapDir = SafePath.resolve(snapshotsRoot, safeId) ?: return
        synchronized(lock) {
            if (scriptSnapDir.exists() && !scriptSnapDir.deleteRecursively()) {
                Timber.w("Failed to delete snapshot directory for %s", safeId)
            }
        }
    }

    /** 清理中断遗留的快照临时文件（`*.tmp`），返回清理个数。 */
    fun cleanupOrphanTemps(): Int = synchronized(lock) {
        if (!snapshotsRoot.isDirectory) return 0
        var removed = 0
        snapshotsRoot.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".tmp") }
            .forEach { tmp ->
                if (tmp.delete()) {
                    removed++
                } else {
                    Timber.w("Failed to delete orphan snapshot tmp file: %s", tmp.name)
                }
            }
        removed
    }

    /** 回收已删除脚本残留的快照目录（保留 [existingScriptIds]），返回清理目录个数。 */
    fun pruneOrphans(existingScriptIds: Set<String>): Int = synchronized(lock) {
        if (!snapshotsRoot.isDirectory) return 0
        val allowed = existingScriptIds
            .filter { it.isNotBlank() }
            .map { ScriptArchive.sanitizeId(it) }
            .toSet()
        var removed = 0
        snapshotsRoot.listFiles()
            ?.filter { it.isDirectory && it.name !in allowed }
            ?.forEach { dir ->
                if (dir.deleteRecursively()) {
                    removed++
                } else {
                    Timber.w("Failed to prune orphan snapshot dir: %s", dir.name)
                }
            }
        removed
    }

    private fun resolveSnapshotZip(scriptSnapDir: File, snapshotId: String): File? {
        if (snapshotId.isBlank() || '/' in snapshotId || '\\' in snapshotId) return null
        return SafePath.resolve(scriptSnapDir, "$snapshotId.zip")
    }

    private fun loadHistoryLocked(scriptSnapDir: File): List<ScriptRollbackSnapshot> {
        val file = File(scriptSnapDir, HISTORY_FILE)
        if (!file.isFile) return emptyList()
        if (file.length() > MAX_HISTORY_BYTES) {
            Timber.w("Snapshot history exceeds size cap (%d bytes) in %s", file.length(), scriptSnapDir.name)
            return emptyList()
        }
        return runCatching {
            val raw = file.readText(Charsets.UTF_8)
            if (raw.isBlank()) emptyList() else json.decodeFromString<List<ScriptRollbackSnapshot>>(raw)
        }.getOrElse { err ->
            Timber.w(err, "Failed to load snapshot history in %s", scriptSnapDir.name)
            emptyList()
        }
    }

    private fun saveHistoryLocked(scriptSnapDir: File, list: List<ScriptRollbackSnapshot>): Boolean {
        val tmp = File(scriptSnapDir, "$HISTORY_FILE.tmp")
        return runCatching {
            scriptSnapDir.mkdirs()
            val target = File(scriptSnapDir, HISTORY_FILE)
            val payload = json.encodeToString(list)
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(target)) {
                target.writeText(payload, Charsets.UTF_8)
                if (!tmp.delete()) {
                    Timber.w("Failed to delete tmp history file after fallback write: %s", tmp.name)
                }
            }
            true
        }.getOrElse { err ->
            if (tmp.exists() && !tmp.delete()) {
                Timber.w("Failed to clean up tmp history file: %s", tmp.name)
            }
            Timber.w(err, "Failed to save snapshot history in %s", scriptSnapDir.name)
            false
        }
    }

    companion object {
        const val MAX_SNAPSHOTS_PER_SCRIPT = 5
        const val MAX_SNAPSHOT_ENTRIES = 1_000
        const val MAX_SNAPSHOT_BYTES = 128L * 1024L * 1024L
        const val MAX_HISTORY_BYTES = 2L * 1024L * 1024L
        const val MAX_MAIN_LUA_DIFF_BYTES = 8L * 1024L * 1024L
        private const val HISTORY_FILE = "history.json"

        fun collectTrackedFiles(dir: File): List<Pair<String, File>> {
            if (!dir.isDirectory) return emptyList()
            val rootCanonicalPath = runCatching { dir.canonicalFile.toPath() }
                .onFailure { Timber.w(it, "Failed to resolve canonical root for %s", dir.path) }
                .getOrNull()
                ?: return emptyList()
            return dir.walkTopDown()
                .filter { file ->
                    if (!file.isFile ||
                        file.name.endsWith(".tmp", ignoreCase = true) ||
                        file.name == FullBackupArchive.SCRIPT_KV_FILE_NAME
                    ) {
                        return@filter false
                    }
                    val canonical = runCatching { file.canonicalFile.toPath() }.getOrNull() ?: return@filter false
                    canonical.startsWith(rootCanonicalPath)
                }
                .map { file ->
                    val rel = rootCanonicalPath.relativize(file.canonicalFile.toPath())
                        .toString()
                        .replace('\\', '/')
                    rel to file
                }
                .sortedBy { it.first }
                .toList()
        }

        fun computeDirectoryFingerprint(dir: File): String =
            computeFingerprint(dir, collectTrackedFiles(dir))

        private fun computeFingerprint(dir: File, files: List<Pair<String, File>>): String {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            for ((rel, file) in files) {
                digest.update(rel.toByteArray(Charsets.UTF_8))
                digest.update(0)
                file.inputStream().use { input ->
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        digest.update(buffer, 0, read)
                    }
                }
                digest.update(0)
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        /** 流式逐块比较两文件内容是否完全一致，避免大文件双份 readBytes() 引发 OOM。 */
        internal fun filesContentEquals(first: File, second: File): Boolean {
            if (first.length() != second.length()) return false
            val bufA = ByteArray(DEFAULT_BUFFER_SIZE)
            val bufB = ByteArray(DEFAULT_BUFFER_SIZE)
            return first.inputStream().use { inA ->
                second.inputStream().use { inB ->
                    while (true) {
                        val readA = inA.read(bufA)
                        if (readA <= 0) {
                            return@use inB.read() == -1
                        }
                        var offsetB = 0
                        while (offsetB < readA) {
                            val readB = inB.read(bufB, offsetB, readA - offsetB)
                            if (readB <= 0) return@use false
                            offsetB += readB
                        }
                        for (i in 0 until readA) {
                            if (bufA[i] != bufB[i]) return@use false
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    true
                }
            }
        }

        /**
         * 比对本机目录 [localDir] 与待安装目录 [incomingDir] 的文件与 `main.lua` 行级差异。
         */
        fun diffDirectories(
            scriptId: String,
            localDir: File?,
            incomingDir: File,
            versionLabel: String? = null,
            changelog: String? = null,
        ): ScriptUpdateDiff {
            val incomingFiles = collectTrackedFiles(incomingDir).toMap()
            val incomingDigest = computeFingerprint(incomingDir, incomingFiles.entries.map { it.key to it.value })

            if (localDir == null || !localDir.isDirectory || !File(localDir, Script.MAIN_FILE).isFile) {
                return ScriptUpdateDiff(
                    scriptId = scriptId,
                    isNewInstall = true,
                    isUnchanged = false,
                    localDigest = null,
                    incomingDigest = incomingDigest,
                    addedFiles = incomingFiles.keys.sorted(),
                    versionLabel = versionLabel,
                    changelog = changelog,
                )
            }

            val localFiles = collectTrackedFiles(localDir).toMap()
            val localDigest = computeFingerprint(localDir, localFiles.entries.map { it.key to it.value })
            if (localDigest == incomingDigest) {
                return ScriptUpdateDiff(
                    scriptId = scriptId,
                    isNewInstall = false,
                    isUnchanged = true,
                    localDigest = localDigest,
                    incomingDigest = incomingDigest,
                    versionLabel = versionLabel,
                    changelog = changelog,
                )
            }

            val added = ArrayList<String>()
            val modified = ArrayList<String>()
            val removed = ArrayList<String>()

            for ((rel, incFile) in incomingFiles) {
                val locFile = localFiles[rel]
                if (locFile == null) {
                    added.add(rel)
                } else if (!filesContentEquals(locFile, incFile)) {
                    modified.add(rel)
                }
            }
            for (rel in localFiles.keys) {
                if (rel !in incomingFiles) {
                    removed.add(rel)
                }
            }

            var mainAdded = 0
            var mainRemoved = 0
            val locMain = localFiles[Script.MAIN_FILE]
            val incMain = incomingFiles[Script.MAIN_FILE]
            if (locMain != null && incMain != null && Script.MAIN_FILE in modified &&
                locMain.length() <= MAX_MAIN_LUA_DIFF_BYTES &&
                incMain.length() <= MAX_MAIN_LUA_DIFF_BYTES
            ) {
                val (a, r) = estimateLineDelta(
                    locMain.readText(Charsets.UTF_8).lines(),
                    incMain.readText(Charsets.UTF_8).lines(),
                )
                mainAdded = a
                mainRemoved = r
            }

            return ScriptUpdateDiff(
                scriptId = scriptId,
                isNewInstall = false,
                isUnchanged = false,
                localDigest = localDigest,
                incomingDigest = incomingDigest,
                addedFiles = added.sorted(),
                modifiedFiles = modified.sorted(),
                removedFiles = removed.sorted(),
                mainLuaAddedLines = mainAdded,
                mainLuaRemovedLines = mainRemoved,
                versionLabel = versionLabel,
                changelog = changelog,
            )
        }

        private fun estimateLineDelta(oldLines: List<String>, newLines: List<String>): Pair<Int, Int> {
            val oldCounts = HashMap<String, Int>()
            for (line in oldLines) oldCounts[line] = (oldCounts[line] ?: 0) + 1
            var matched = 0
            for (line in newLines) {
                val c = oldCounts[line] ?: 0
                if (c > 0) {
                    matched++
                    oldCounts[line] = c - 1
                }
            }
            val added = (newLines.size - matched).coerceAtLeast(0)
            val removed = (oldLines.size - matched).coerceAtLeast(0)
            return added to removed
        }
    }
}
