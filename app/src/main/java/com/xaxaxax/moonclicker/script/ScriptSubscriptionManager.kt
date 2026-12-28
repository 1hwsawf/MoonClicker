package com.xaxaxax.moonclicker.script

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class ScriptSubscription(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val url: String,
    val lastUpdatedMs: Long = 0L,
    val scriptCount: Int = 0,
    val lastError: String? = null,
    val lastRollbackCount: Int = 0,
    val lastSkippedCount: Int = 0,
    val lastChangelog: String? = null,
)

data class RemoteZipItem(
    val name: String,
    val path: String,
    val downloadUrl: String,
    val sizeBytes: Long = 0L,
)

data class UrlImportSummary(
    val importedIds: List<String>,
    val errors: List<String>,
    val rolledBackIds: List<String> = emptyList(),
    val skippedUnchangedIds: List<String> = emptyList(),
    val diffs: List<ScriptUpdateDiff> = emptyList(),
    val snapshotIdsByScript: Map<String, String> = emptyMap(),
) {
    val count: Int get() = importedIds.size
    val skippedCount: Int get() = skippedUnchangedIds.size
}

data class RemoteFetchResponse(
    val bytes: ByteArray,
    val contentLength: Long = -1L,
)

fun interface RemoteFetcher {
    fun fetch(url: String, accept: String): RemoteFetchResponse
}

/**
 * 脚本订阅与 URL 导入管理器：
 * - 首次启动默认预置 `https://github.com/1hwsawf/luaegg` 仓库订阅
 * - 支持扫描 GitHub 仓库中的 `.zip` 脚本包供用户弹窗点选下载
 * - 支持从 GitHub 仓库或目录网址（`https://github.com/owner/repo[/tree/branch/path]`）下载里面的全部脚本与 `.zip`
 * - 支持从单一 `.lua`、GitHub `blob` 链接、`.zip` 压缩包或订阅清单 `.json` 导入/更新脚本
 * - 所有覆盖更新均走 [AtomicScriptTransaction] 原子替换：下载截断/摘要不匹配/损坏包直接拦截，中途切换失败自动回滚至上一可用版本
 * - 进程强杀重启后自动恢复中断事务，全流程事件与失败/回滚原因统一落盘至 [PersistentLogStore] (`_system_subscription`)
 * - 订阅源持久化保存于 `filesDir/script_subscriptions.json`
 */
@Singleton
class ScriptSubscriptionManager internal constructor(
    private val storageFile: File,
    private val scriptsRoot: File,
    private val onScriptsChanged: () -> Unit,
    private val logStore: PersistentLogStore? = null,
    private val fetcher: RemoteFetcher = defaultHttpFetcher(),
    private val beforeCommitHook: (() -> Unit)? = null,
) {
    @Inject
    constructor(
        @ApplicationContext context: Context,
        scriptStore: ScriptStore,
        logStore: PersistentLogStore,
    ) : this(
        storageFile = File(context.filesDir, "script_subscriptions.json"),
        scriptsRoot = scriptStore.root,
        onScriptsChanged = { scriptStore.refresh() },
        logStore = logStore,
    )

    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val snapshotStore = ScriptVersionSnapshotStore(
        File(storageFile.parentFile ?: scriptsRoot, "script_snapshots"),
    )

    private val stateLock = Any()

    private val _subscriptions = MutableStateFlow<List<ScriptSubscription>>(emptyList())
    val subscriptions: StateFlow<List<ScriptSubscription>> = _subscriptions.asStateFlow()

    private val _rollbackSnapshots = MutableStateFlow<Map<String, List<ScriptRollbackSnapshot>>>(emptyMap())
    val rollbackSnapshots: StateFlow<Map<String, List<ScriptRollbackSnapshot>>> = _rollbackSnapshots.asStateFlow()

    init {
        recoverInterruptedUpdates()
        load()
        refreshRollbackSnapshots()
    }

    fun listRollbackSnapshots(scriptId: String): List<ScriptRollbackSnapshot> =
        snapshotStore.listSnapshots(scriptId)

    fun listAllRollbackSnapshots(): Map<String, List<ScriptRollbackSnapshot>> =
        snapshotStore.listAllSnapshots()

    /** 删除指定脚本的单条历史回滚快照并同步刷新内存态。 */
    fun deleteRollbackSnapshot(scriptId: String, snapshotId: String): Boolean {
        if (scriptId.isBlank() || snapshotId.isBlank()) return false
        val removed = snapshotStore.deleteSnapshot(scriptId, snapshotId)
        if (removed) {
            refreshRollbackSnapshots()
        }
        return removed
    }

    /** 删除指定脚本的全部历史回滚快照并同步刷新内存态（脚本删除时对称调用）。 */
    fun deleteRollbackSnapshots(scriptId: String) {
        if (scriptId.isBlank()) return
        snapshotStore.deleteSnapshots(scriptId)
        refreshRollbackSnapshots()
    }

    private fun refreshRollbackSnapshots() {
        _rollbackSnapshots.value = snapshotStore.listAllSnapshots()
    }

    /** 一键原子回滚脚本至指定历史快照（默认最新快照），并保留脚本运行期 KV 数据。 */
    suspend fun rollbackScript(
        scriptId: String,
        snapshotId: String? = null,
    ): Result<ScriptRollbackResult> = withContext(Dispatchers.IO) {
        val result = snapshotStore.rollbackToSnapshot(
            scriptId = scriptId,
            snapshotId = snapshotId,
            scriptsRoot = scriptsRoot,
            logStore = logStore,
        )
        if (result.isSuccess) {
            onScriptsChanged()
            refreshRollbackSnapshots()
        }
        result
    }

    /**
     * 检测并恢复上次进程异常中断遗留的事务备份与临时目录，所有恢复记录落盘至 [PersistentLogStore]。
     */
    fun recoverInterruptedUpdates(): List<TransactionRecoveryRecord> {
        val records = AtomicScriptTransaction.recoverInterruptedTransactions(scriptsRoot)
        if (records.isNotEmpty()) {
            for (record in records) {
                logEvent("RECOVERY", record.detail)
                if (record.restored) {
                    logStore?.appendSystem(record.targetDirName, "SUBSCRIPTION", record.detail)
                }
            }
            if (records.any { it.restored }) {
                onScriptsChanged()
            }
        }
        val cleanedTemps = snapshotStore.cleanupOrphanTemps()
        if (cleanedTemps > 0) {
            logEvent("RECOVERY", "已清理 $cleanedTemps 个快照遗留临时文件")
        }
        val cleanedStorageTmp = cleanupOrphanStorageTemp()
        if (cleanedStorageTmp) {
            logEvent("RECOVERY", "已清理订阅配置遗留临时文件 ${storageFile.name}.tmp")
        }
        return records
    }

    /** 从磁盘重新加载订阅列表（用于整机备份恢复后立即刷新内存态）。 */
    fun reload() {
        load()
    }

    /** 对称清理中断遗留的 `script_subscriptions.json.tmp` 临时文件。 */
    fun cleanupOrphanStorageTemp(): Boolean = synchronized(stateLock) {
        val parent = storageFile.parentFile ?: return@synchronized false
        val tmp = File(parent, "${storageFile.name}.tmp")
        if (tmp.isFile) {
            val deleted = tmp.delete()
            if (!deleted) {
                Timber.w("Failed to delete orphan subscription temp file: %s", tmp.name)
            }
            deleted
        } else {
            false
        }
    }

    private fun load() = synchronized(stateLock) {
        val file = storageFile
        if (!file.isFile) {
            saveLocked(listOf(defaultSubscription()))
            return@synchronized
        }
        runCatching {
            val loaded = json.decodeFromString<List<ScriptSubscription>>(file.readText())
            var migrated = false
            val normalized = loaded.map { sub ->
                val cleanUrl = sub.url.trim().trimEnd('/')
                val isLegacy = LEGACY_DEFAULT_SUBSCRIPTION_URLS.any { it.equals(cleanUrl, ignoreCase = true) }
                if (sub.id == DEFAULT_SUBSCRIPTION_ID && isLegacy) {
                    migrated = true
                    sub.copy(name = DEFAULT_SUBSCRIPTION_NAME, url = DEFAULT_SUBSCRIPTION_URL)
                } else if (isLegacy) {
                    migrated = true
                    sub.copy(url = DEFAULT_SUBSCRIPTION_URL)
                } else {
                    sub
                }
            }
            if (migrated) saveLocked(normalized) else _subscriptions.value = normalized
        }.onFailure {
            Timber.w(it, "Failed to load script_subscriptions.json")
            logEvent("LOAD_ERROR", "订阅配置损坏，已重置为默认源: ${it.message}")
            saveLocked(listOf(defaultSubscription()))
        }
    }

    private fun saveLocked(list: List<ScriptSubscription>) {
        _subscriptions.value = list
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        runCatching {
            storageFile.parentFile?.mkdirs()
            val serialized = json.encodeToString(list)
            tmp.writeText(serialized, Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(serialized, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure {
            tmp.delete()
            Timber.w(it, "Failed to save script_subscriptions.json")
            logEvent("SAVE_ERROR", "保存订阅配置失败: ${it.message}")
        }
    }

    fun markSubscriptionUpdated(
        id: String,
        count: Int,
        error: String? = null,
        rollbackCount: Int = 0,
        skippedCount: Int = 0,
        changelog: String? = null,
    ) = synchronized(stateLock) {
        val current = _subscriptions.value
        if (current.none { it.id == id }) return@synchronized
        saveLocked(
            current.map { sub ->
                if (sub.id == id) {
                    sub.copy(
                        lastUpdatedMs = System.currentTimeMillis(),
                        scriptCount = if (count > 0) count else sub.scriptCount,
                        lastError = error,
                        lastRollbackCount = rollbackCount,
                        lastSkippedCount = skippedCount,
                        lastChangelog = changelog?.takeIf { it.isNotBlank() } ?: sub.lastChangelog,
                    )
                } else {
                    sub
                }
            }
        )
    }

    suspend fun addSubscription(
        name: String,
        url: String,
        syncNow: Boolean = true,
    ): Pair<ScriptSubscription, UrlImportSummary> {
        val cleanUrl = requireHttpUrl(url)
        val displayName = name.trim().ifEmpty { inferNameFromUrl(cleanUrl) }
        val (sub, isUpdate) = synchronized(stateLock) {
            val current = _subscriptions.value
            val existing = current.firstOrNull {
                it.url.trimEnd('/').equals(cleanUrl.trimEnd('/'), ignoreCase = true)
            }
            val next = existing?.copy(name = displayName) ?: ScriptSubscription(
                name = displayName,
                url = cleanUrl,
            )
            val updatedList = if (existing != null) {
                current.map { if (it.id == existing.id) next else it }
            } else {
                current + next
            }
            saveLocked(updatedList)
            next to (existing != null)
        }
        logEvent(
            if (isUpdate) "SUB_UPDATE" else "SUB_ADD",
            "${sub.name} (id=${sub.id}, url=${sub.url}, syncNow=$syncNow)",
        )
        val summary = if (syncNow) {
            syncSubscription(sub.id)
        } else {
            UrlImportSummary(emptyList(), emptyList())
        }
        val latest = _subscriptions.value.firstOrNull { it.id == sub.id } ?: sub
        return latest to summary
    }

    fun removeSubscription(id: String): Boolean {
        val cleanId = id.trim()
        val existing = synchronized(stateLock) {
            val current = _subscriptions.value
            val target = current.firstOrNull { it.id == cleanId } ?: return false
            saveLocked(current.filterNot { it.id == cleanId })
            target
        }
        logEvent("SUB_REMOVE", "${existing.name} (id=${existing.id}, url=${existing.url})")
        return true
    }

    /**
     * 列出 GitHub 仓库或指定子目录下的所有 `.zip` 文件，供前端弹窗给用户点击下载。
     * 若不是 GitHub 仓库链接，返回空列表。
     */
    suspend fun listGitHubZipFiles(rawUrl: String): List<RemoteZipItem> = withContext(Dispatchers.IO) {
        val url = rawUrl.trim().removeSuffix("/")
        val repoMatch = GITHUB_REPO_REGEX.matchEntire(url)
        if (repoMatch == null) {
            return@withContext listAtomFeedZipFiles(rawUrl.trim())
        }
        val owner = repoMatch.groupValues[1]
        val repo = repoMatch.groupValues[2].removeSuffix(".git")
        val explicitBranch = repoMatch.groupValues[4].takeIf { it.isNotEmpty() }
        val subPath = repoMatch.groupValues[5].trim('/')

        val branch = explicitBranch ?: fetchGitHubDefaultBranch(owner, repo)
        val treeUrl = "https://api.github.com/repos/$owner/$repo/git/trees/$branch?recursive=1"
        val treeText = String(httpGetBytes(treeUrl, accept = "application/vnd.github.v3+json"))
        val rootObj = json.parseToJsonElement(treeText).jsonObject
        val treeArray = rootObj["tree"]?.jsonArray ?: return@withContext emptyList()

        val prefix = if (subPath.isEmpty()) "" else "$subPath/"
        treeArray.mapNotNull { el ->
            val obj = el.jsonObject
            if (obj["type"]?.jsonPrimitive?.content != "blob") return@mapNotNull null
            val path = obj["path"]?.jsonPrimitive?.content ?: return@mapNotNull null
            if (prefix.isNotEmpty() && !path.startsWith(prefix)) return@mapNotNull null
            if (path.startsWith(".") || path.contains("/.")) return@mapNotNull null
            if (!path.endsWith(".zip", ignoreCase = true)) return@mapNotNull null
            val size = obj["size"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L
            RemoteZipItem(
                name = path.substringAfterLast('/'),
                path = path,
                downloadUrl = "https://raw.githubusercontent.com/$owner/$repo/$branch/${encodePathSegments(path)}",
                sizeBytes = size,
            )
        }.sortedBy { it.name.lowercase() }
    }

    suspend fun syncSubscription(id: String): UrlImportSummary {
        val sub = _subscriptions.value.firstOrNull { it.id == id }
            ?: return UrlImportSummary(emptyList(), listOf("订阅不存在"))
        logEvent("SYNC_START", "开始同步订阅 ${sub.name} (${sub.url})")
        val summary = importFromUrl(sub.url, overwrite = true)
        val changelogPreview = summary.diffs
            .filterNot { it.isUnchanged }
            .take(3)
            .joinToString("；") { "${it.scriptId}: ${it.formatSummary()}" }
            .takeIf { it.isNotBlank() }
        markSubscriptionUpdated(
            id = id,
            count = summary.count,
            error = summary.errors.firstOrNull(),
            rollbackCount = summary.rolledBackIds.size,
            skippedCount = summary.skippedCount,
            changelog = changelogPreview,
        )
        logEvent(
            "SYNC_DONE",
            "订阅 ${sub.name} 同步完成: imported=${summary.count} skipped=${summary.skippedCount} rolledBack=${summary.rolledBackIds.size} errors=${summary.errors.size}",
        )
        return summary
    }

    suspend fun syncAllSubscriptions(): UrlImportSummary {
        val imported = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val diffs = mutableListOf<ScriptUpdateDiff>()
        val snapshots = LinkedHashMap<String, String>()
        val errors = mutableListOf<String>()
        val rolledBack = mutableListOf<String>()
        for (sub in _subscriptions.value) {
            val res = syncSubscription(sub.id)
            imported += res.importedIds
            skipped += res.skippedUnchangedIds
            diffs += res.diffs
            snapshots.putAll(res.snapshotIdsByScript)
            rolledBack += res.rolledBackIds
            errors += res.errors.map { "[${sub.name}] $it" }
        }
        return UrlImportSummary(imported, errors, rolledBack.distinct(), skipped, diffs, snapshots)
    }

    suspend fun importFromUrl(rawUrl: String, overwrite: Boolean = true): UrlImportSummary =
        withContext(Dispatchers.IO) {
            val url = try {
                requireHttpUrl(rawUrl)
            } catch (e: IllegalArgumentException) {
                val msg = e.message ?: "请输入有效的 http/https 地址"
                logEvent("INVALID_URL", "${rawUrl.trim()} -> $msg")
                return@withContext UrlImportSummary(emptyList(), listOf(msg))
            }

            val result = runCatching {
                // 1. GitHub blob 链接转 raw
                val blobMatch = GITHUB_BLOB_REGEX.matchEntire(url)
                if (blobMatch != null) {
                    val (owner, repo, branch, filePath) = blobMatch.destructured
                    val raw = "https://raw.githubusercontent.com/$owner/$repo/$branch/${encodePathSegments(filePath)}"
                    return@runCatching importSingleFileUrl(raw, overwrite)
                }

                // 2. GitHub 仓库或目录链接
                val repoMatch = GITHUB_REPO_REGEX.matchEntire(url.removeSuffix("/"))
                if (repoMatch != null) {
                    val owner = repoMatch.groupValues[1]
                    val repo = repoMatch.groupValues[2].removeSuffix(".git")
                    val branch = repoMatch.groupValues[4].takeIf { it.isNotEmpty() }
                    val subPath = repoMatch.groupValues[5].trim('/')
                    return@runCatching importFromGitHubRepo(owner, repo, branch, subPath, overwrite)
                }

                // 3. 一般文件链接（.zip / .lua / .json 清单）
                importSingleFileUrl(url, overwrite)
            }.getOrElse {
                if (it is CancellationException) throw it
                Timber.e(it, "importFromUrl failed for $url")
                val reason = it.message ?: "下载失败"
                val rolledBack = if (it is ScriptUpdateRolledBackException && it.rolledBack) {
                    listOf(it.scriptId)
                } else {
                    emptyList()
                }
                logEvent("IMPORT_FAILED", "$url -> $reason")
                UrlImportSummary(emptyList(), listOf(reason), rolledBack)
            }

            if (result.importedIds.isNotEmpty()) {
                onScriptsChanged()
            }
            result
        }

    private data class GitHubBlobMeta(val path: String, val sizeBytes: Long?)

    private fun importFromGitHubRepo(
        owner: String,
        repo: String,
        explicitBranch: String?,
        subPath: String,
        overwrite: Boolean,
    ): UrlImportSummary {
        val branch = explicitBranch ?: fetchGitHubDefaultBranch(owner, repo)
        val treeUrl = "https://api.github.com/repos/$owner/$repo/git/trees/$branch?recursive=1"
        val treeText = String(httpGetBytes(treeUrl, accept = "application/vnd.github.v3+json"))
        val rootObj = json.parseToJsonElement(treeText).jsonObject
        val treeArray = rootObj["tree"]?.jsonArray
            ?: return UrlImportSummary(emptyList(), listOf("无法读取 GitHub 仓库文件树"))

        val prefix = if (subPath.isEmpty()) "" else "$subPath/"
        val blobMetas = treeArray.mapNotNull { el ->
            val obj = el.jsonObject
            if (obj["type"]?.jsonPrimitive?.content != "blob") return@mapNotNull null
            val path = obj["path"]?.jsonPrimitive?.content ?: return@mapNotNull null
            if (prefix.isNotEmpty() && !path.startsWith(prefix)) return@mapNotNull null
            val size = obj["size"]?.jsonPrimitive?.longOrNull
            GitHubBlobMeta(path = path, sizeBytes = size)
        }
        val blobs = blobMetas.map { it.path }
        val sizeByPath = blobMetas.associate { it.path to it.sizeBytes }

        // 找出所有包含 main.lua 的脚本文件夹
        val scriptFolders = blobs
            .filter { it == "main.lua" || it.endsWith("/main.lua") }
            .map { path -> if (path == "main.lua") "" else path.substringBeforeLast("/main.lua") }
            .distinct()

        val importedIds = mutableListOf<String>()
        val skippedIds = mutableListOf<String>()
        val diffs = mutableListOf<ScriptUpdateDiff>()
        val snapshots = LinkedHashMap<String, String>()
        val errors = mutableListOf<String>()
        val rolledBackIds = mutableListOf<String>()

        // 下载每个脚本文件夹的完整内容（main.lua、script.json、辅助 lua 与图档）
        for (folder in scriptFolders) {
            val folderPrefix = if (folder.isEmpty()) "" else "$folder/"
            val folderFiles = blobs.filter { p ->
                val rel = if (folderPrefix.isEmpty()) p else if (p.startsWith(folderPrefix)) p.removePrefix(folderPrefix) else return@filter false
                // 避免把嵌套的其他脚本文件夹拉进来
                val nestedOther = scriptFolders.any { other ->
                    other.length > folder.length && other.startsWith(folderPrefix) && p.startsWith("$other/")
                }
                !nestedOther && isAllowedScriptAsset(rel)
            }
            val folderName = folder.substringAfterLast('/').ifEmpty { repo }
            val dirName = ScriptArchive.sanitizeId(folderName)
            val existedBefore = File(scriptsRoot, dirName).isDirectory
            runCatching {
                val outcome = installFolderFromGitHub(
                    owner = owner,
                    repo = repo,
                    branch = branch,
                    folderPrefix = folderPrefix,
                    folderName = folderName,
                    files = folderFiles,
                    sizeByPath = sizeByPath,
                    overwrite = overwrite,
                )
                diffs += outcome.diff
                if (outcome.diff.isUnchanged) {
                    skippedIds += outcome.scriptId
                } else {
                    importedIds += outcome.scriptId
                    outcome.snapshotId?.let { snapshots[outcome.scriptId] = it }
                }
            }.onFailure { err ->
                recordInstallFailure(
                    label = folderName,
                    scriptId = dirName,
                    existedBefore = existedBefore,
                    err = err,
                    errors = errors,
                    rolledBackIds = rolledBackIds,
                )
            }
        }

        // 找出不在任何 main.lua 文件夹底下的独立 .lua 脚本
        val standaloneLuas = blobs.filter { p ->
            p.endsWith(".lua", ignoreCase = true) &&
                !p.endsWith("/main.lua") &&
                p != "main.lua" &&
                scriptFolders.none { folder ->
                    if (folder.isEmpty()) true else p.startsWith("$folder/")
                }
        }
        for (luaPath in standaloneLuas) {
            val rawUrl = "https://raw.githubusercontent.com/$owner/$repo/$branch/${encodePathSegments(luaPath)}"
            val name = luaPath.substringAfterLast('/').removeSuffix(".lua")
            val dirName = ScriptArchive.sanitizeId(name)
            val existedBefore = File(scriptsRoot, dirName).isDirectory
            runCatching {
                val bytes = httpGetBytes(rawUrl)
                val outcome = installSingleLua(
                    name = name,
                    sourceUrl = rawUrl,
                    luaBytes = bytes,
                    overwrite = overwrite,
                    expectedSizeBytes = sizeByPath[luaPath],
                )
                diffs += outcome.diff
                if (outcome.diff.isUnchanged) {
                    skippedIds += outcome.scriptId
                } else {
                    importedIds += outcome.scriptId
                    outcome.snapshotId?.let { snapshots[outcome.scriptId] = it }
                }
            }.onFailure { err ->
                recordInstallFailure(
                    label = name,
                    scriptId = dirName,
                    existedBefore = existedBefore,
                    err = err,
                    errors = errors,
                    rolledBackIds = rolledBackIds,
                )
            }
        }

        // 支持直接导入仓库中的 .zip 脚本压缩包
        val zipBlobs = blobs.filter { p ->
            p.endsWith(".zip", ignoreCase = true) && !p.startsWith(".") && !p.contains("/.")
        }
        for (zipPath in zipBlobs) {
            val rawUrl = "https://raw.githubusercontent.com/$owner/$repo/$branch/${encodePathSegments(zipPath)}"
            val zipRes = runCatching {
                importSingleFileUrl(rawUrl, overwrite, expectedSizeBytes = sizeByPath[zipPath])
            }.getOrElse {
                val msg = "${zipPath.substringAfterLast('/')}: ${it.message ?: "下载失败"}"
                logEvent("ZIP_FAILED", msg)
                UrlImportSummary(emptyList(), listOf(msg))
            }
            importedIds += zipRes.importedIds
            skippedIds += zipRes.skippedUnchangedIds
            diffs += zipRes.diffs
            snapshots.putAll(zipRes.snapshotIdsByScript)
            errors += zipRes.errors
            rolledBackIds += zipRes.rolledBackIds
        }

        if (importedIds.isEmpty() && skippedIds.isEmpty() && errors.isEmpty()) {
            errors += "该 GitHub 路径下未找到任何 .lua 脚本或 .zip 压缩包"
        }
        return UrlImportSummary(importedIds, errors, rolledBackIds.distinct(), skippedIds, diffs, snapshots)
    }

    private data class SingleInstallOutcome(
        val scriptId: String,
        val diff: ScriptUpdateDiff,
        val snapshotId: String? = null,
    )

    private fun installFolderFromGitHub(
        owner: String,
        repo: String,
        branch: String,
        folderPrefix: String,
        folderName: String,
        files: List<String>,
        sizeByPath: Map<String, Long?>,
        overwrite: Boolean,
    ): SingleInstallOutcome {
        val dirName = ScriptArchive.sanitizeId(folderName)
        val stagingDir = File(scriptsRoot, "${AtomicScriptTransaction.STAGING_PREFIX}${UUID.randomUUID()}")
        stagingDir.mkdirs()
        try {
            for (path in files) {
                val rel = if (folderPrefix.isEmpty()) path else path.removePrefix(folderPrefix)
                val dest = SafePath.resolve(stagingDir, rel) ?: continue
                dest.parentFile?.mkdirs()
                val rawUrl = "https://raw.githubusercontent.com/$owner/$repo/$branch/${encodePathSegments(path)}"
                val bytes = httpGetBytes(rawUrl)
                DownloadPayloadVerifier.verifyPayload(
                    bytes = bytes,
                    expectedSizeBytes = sizeByPath[path],
                    label = rel,
                )
                dest.writeBytes(bytes)
            }
            ensureScriptMeta(stagingDir, folderName, "gh:$owner/$repo/$folderPrefix")
            val syntaxResult = LuaSyntaxChecker.checkDirectory(stagingDir)
            if (syntaxResult is LuaSyntaxResult.Invalid) {
                logEvent("SYNTAX_FAILED", "$dirName -> ${syntaxResult.formatSummary()}")
                throw IllegalArgumentException("Lua 语法预检失败: ${syntaxResult.formatSummary()}")
            }
            return commitWithIncrementalDiff(
                dirName = dirName,
                stagingDir = stagingDir,
                overwrite = overwrite,
                label = "文件夹脚本",
            )
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            throw t
        }
    }

    private fun importSingleFileUrl(
        url: String,
        overwrite: Boolean,
        expectedSizeBytes: Long? = null,
        expectedSha256: String? = null,
        versionLabel: String? = null,
        changelog: String? = null,
        explicitFileName: String? = null,
    ): UrlImportSummary {
        val (effectiveUrl, bytes) = fetchWithDefaultFeedFallback(url)
        val pathPart = effectiveUrl.substringBefore('?').substringBefore('#')
        val fileName = explicitFileName?.takeIf { it.isNotBlank() }
            ?: pathPart.substringAfterLast('/').ifEmpty { "script" }

        DownloadPayloadVerifier.verifyPayload(
            bytes = bytes,
            expectedSizeBytes = expectedSizeBytes,
            expectedSha256 = expectedSha256,
            label = fileName,
        )

        // ZIP 压缩包（依扩展名或 PK magic header 判断）
        val isZip = fileName.endsWith(".zip", ignoreCase = true) ||
            (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte())
        if (isZip) {
            val res = ScriptArchive.import(ByteArrayInputStream(bytes), scriptsRoot, fileName)
            val finalRes = when (res) {
                is ScriptArchive.ImportResult.Conflict -> ScriptArchive.resolveConflict(res, overwrite)
                else -> res
            }
            return when (finalRes) {
                is ScriptArchive.ImportResult.Imported -> {
                    logEvent("INSTALL_OK", "原子导入 ZIP 脚本 ${finalRes.dir.name} ($fileName)")
                    UrlImportSummary(listOf(finalRes.dir.name), emptyList())
                }
                is ScriptArchive.ImportResult.Failed -> {
                    logEvent("ZIP_FAILED", "$fileName -> ${finalRes.reason}")
                    UrlImportSummary(emptyList(), listOf(finalRes.reason))
                }
                is ScriptArchive.ImportResult.Conflict -> {
                    logEvent("ZIP_CONFLICT", "$fileName -> 脚本冲突")
                    UrlImportSummary(emptyList(), listOf("脚本冲突"))
                }
            }
        }

        // Atom XML 订阅源（如 AutoLua 脚本广场 /scripts/feed.xml）
        val textHead = String(bytes, 0, minOf(bytes.size, 256), Charsets.UTF_8).trimStart()
        if (fileName.endsWith(".xml", ignoreCase = true) ||
            textHead.startsWith("<?xml", ignoreCase = true) ||
            textHead.startsWith("<feed", ignoreCase = true)
        ) {
            return importFromAtomFeed(String(bytes, Charsets.UTF_8), effectiveUrl, overwrite)
        }

        // JSON 订阅清单
        if (fileName.endsWith(".json", ignoreCase = true)) {
            return importFromManifestJson(String(bytes, Charsets.UTF_8), overwrite)
        }

        // 单一 Lua 脚本（走原子事务替换 + 失败回滚）
        val scriptName = fileName.removeSuffix(".lua").ifEmpty { "script" }
        val dirName = ScriptArchive.sanitizeId(scriptName)
        val existedBefore = File(scriptsRoot, dirName).isDirectory
        val errors = mutableListOf<String>()
        val rolledBack = mutableListOf<String>()
        return runCatching {
            val outcome = installSingleLua(
                name = scriptName,
                sourceUrl = url,
                luaBytes = bytes,
                overwrite = overwrite,
                expectedSizeBytes = expectedSizeBytes,
                expectedSha256 = expectedSha256,
                versionLabel = versionLabel,
                changelog = changelog,
            )
            if (outcome.diff.isUnchanged) {
                UrlImportSummary(
                    importedIds = emptyList(),
                    errors = emptyList(),
                    skippedUnchangedIds = listOf(outcome.scriptId),
                    diffs = listOf(outcome.diff),
                )
            } else {
                UrlImportSummary(
                    importedIds = listOf(outcome.scriptId),
                    errors = emptyList(),
                    diffs = listOf(outcome.diff),
                    snapshotIdsByScript = outcome.snapshotId?.let { mapOf(outcome.scriptId to it) } ?: emptyMap(),
                )
            }
        }.getOrElse { err ->
            recordInstallFailure(
                label = scriptName,
                scriptId = dirName,
                existedBefore = existedBefore,
                err = err,
                errors = errors,
                rolledBackIds = rolledBack,
            )
            UrlImportSummary(emptyList(), errors, rolledBack.distinct())
        }
    }

    private fun importFromManifestJson(text: String, overwrite: Boolean): UrlImportSummary {
        val el = json.parseToJsonElement(text)
        val arr: JsonArray = when (el) {
            is JsonArray -> el
            is JsonObject -> el["scripts"]?.jsonArray
                ?: return UrlImportSummary(emptyList(), listOf("清单 JSON 缺少 scripts 数组"))
            else -> return UrlImportSummary(emptyList(), listOf("无效的订阅清单格式"))
        }
        val imported = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val diffs = mutableListOf<ScriptUpdateDiff>()
        val snapshots = LinkedHashMap<String, String>()
        val errors = mutableListOf<String>()
        val rolledBack = mutableListOf<String>()
        val topChangelog = (el as? JsonObject)?.get("changelog")?.jsonPrimitive?.contentOrNull
        for (item in arr) {
            val obj = item as? JsonObject ?: continue
            val itemUrl = obj["url"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() } ?: continue
            val itemSha256 = obj["sha256"]?.jsonPrimitive?.contentOrNull
            val itemSize = obj["size"]?.jsonPrimitive?.longOrNull
                ?: obj["sizeBytes"]?.jsonPrimitive?.longOrNull
            val itemVersion = obj["version"]?.jsonPrimitive?.contentOrNull
            val itemChangelog = obj["changelog"]?.jsonPrimitive?.contentOrNull ?: topChangelog
            val sub = runCatching {
                importSingleFileUrl(
                    url = itemUrl,
                    overwrite = overwrite,
                    expectedSizeBytes = itemSize,
                    expectedSha256 = itemSha256,
                    versionLabel = itemVersion,
                    changelog = itemChangelog,
                )
            }.getOrElse { err ->
                val msg = "$itemUrl: ${err.message ?: "下载失败"}"
                logEvent("MANIFEST_ITEM_FAILED", msg)
                val rb = if (err is ScriptUpdateRolledBackException && err.rolledBack) {
                    listOf(err.scriptId)
                } else {
                    emptyList()
                }
                UrlImportSummary(emptyList(), listOf(msg), rb)
            }
            imported += sub.importedIds
            skipped += sub.skippedUnchangedIds
            diffs += sub.diffs
            snapshots.putAll(sub.snapshotIdsByScript)
            errors += sub.errors
            rolledBack += sub.rolledBackIds
        }
        return UrlImportSummary(imported, errors, rolledBack.distinct(), skipped, diffs, snapshots)
    }

    private fun installSingleLua(
        name: String,
        sourceUrl: String,
        luaBytes: ByteArray,
        overwrite: Boolean,
        expectedSizeBytes: Long? = null,
        expectedSha256: String? = null,
        versionLabel: String? = null,
        changelog: String? = null,
    ): SingleInstallOutcome {
        DownloadPayloadVerifier.verifyPayload(
            bytes = luaBytes,
            expectedSizeBytes = expectedSizeBytes,
            expectedSha256 = expectedSha256,
            label = "$name.lua",
        )
        DownloadPayloadVerifier.verifyLuaPayload(luaBytes, "$name.lua")
        val syntaxResult = LuaSyntaxChecker.checkSource(String(luaBytes, Charsets.UTF_8), "${name}.lua")
        if (syntaxResult is LuaSyntaxResult.Invalid) {
            logEvent("SYNTAX_FAILED", "${name}.lua -> ${syntaxResult.formatSummary()}")
            throw IllegalArgumentException("Lua 语法预检失败: ${syntaxResult.formatSummary()}")
        }

        val dirName = ScriptArchive.sanitizeId(name)
        val stagingDir = File(scriptsRoot, "${AtomicScriptTransaction.STAGING_PREFIX}${UUID.randomUUID()}")
        stagingDir.mkdirs()
        try {
            File(stagingDir, Script.MAIN_FILE).writeBytes(luaBytes)
            ensureScriptMeta(stagingDir, name, sourceUrl)
            return commitWithIncrementalDiff(
                dirName = dirName,
                stagingDir = stagingDir,
                overwrite = overwrite,
                label = "单文件脚本",
                versionLabel = versionLabel,
                changelog = changelog,
            )
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            throw t
        }
    }

    private fun commitWithIncrementalDiff(
        dirName: String,
        stagingDir: File,
        overwrite: Boolean,
        label: String,
        versionLabel: String? = null,
        changelog: String? = null,
    ): SingleInstallOutcome {
        val existingDir = File(scriptsRoot, dirName).takeIf { it.isDirectory }
        val diff = ScriptVersionSnapshotStore.diffDirectories(
            scriptId = dirName,
            localDir = existingDir,
            incomingDir = stagingDir,
            versionLabel = versionLabel,
            changelog = changelog,
        )
        if (diff.isUnchanged) {
            stagingDir.deleteRecursively()
            logEvent("SYNC_SKIP_UNCHANGED", "$label $dirName 内容无变化，已跳过增量覆盖")
            return SingleInstallOutcome(scriptId = dirName, diff = diff)
        }

        // 保留既有脚本运行期持久化 KV，避免订阅更新覆盖用户数据
        val existingKv = existingDir?.let { File(it, FullBackupArchive.SCRIPT_KV_FILE_NAME) }
        if (existingKv != null && existingKv.isFile) {
            existingKv.copyTo(File(stagingDir, FullBackupArchive.SCRIPT_KV_FILE_NAME), overwrite = true)
        }

        val snapshot = if (existingDir != null && overwrite) {
            snapshotStore.captureSnapshot(
                scriptId = dirName,
                sourceDir = existingDir,
                reason = "subscription_update",
                versionLabel = versionLabel,
                changelog = diff.formatSummary(),
            )
        } else {
            null
        }

        val committed = AtomicScriptTransaction.commitStagingDir(
            root = scriptsRoot,
            targetDirName = dirName,
            stagingDir = stagingDir,
            overwrite = overwrite,
            beforeCommitHook = beforeCommitHook,
        )
        if (snapshot != null) {
            refreshRollbackSnapshots()
        }
        logEvent(
            "INSTALL_OK",
            "原子更新$label ${committed.dir.name} (overwrite=${committed.hadPreviousVersion}, diff=${diff.formatSummary()})",
        )
        return SingleInstallOutcome(
            scriptId = committed.dir.name,
            diff = diff,
            snapshotId = snapshot?.snapshotId,
        )
    }

    private fun recordInstallFailure(
        label: String,
        scriptId: String,
        existedBefore: Boolean,
        err: Throwable,
        errors: MutableList<String>,
        rolledBackIds: MutableList<String>,
    ) {
        val rolledBack = (err is ScriptUpdateRolledBackException && err.rolledBack) ||
            (existedBefore && File(scriptsRoot, "$scriptId/${Script.MAIN_FILE}").isFile)
        val baseReason = err.message ?: "下载失败"
        val fullMsg = if (rolledBack && !baseReason.contains("回滚")) {
            "$label: $baseReason（已保留上一可用版本）"
        } else {
            "$label: $baseReason"
        }
        errors += fullMsg
        if (rolledBack) {
            rolledBackIds += scriptId
            logEvent("ROLLBACK", fullMsg)
            logStore?.appendSystem(scriptId, "SUBSCRIPTION_ROLLBACK", fullMsg)
        } else {
            logEvent("INSTALL_FAILED", fullMsg)
        }
    }

    private fun ensureScriptMeta(dir: File, displayName: String, seed: String) {
        val metaFile = File(dir, Script.META_FILE)
        val existing = if (metaFile.isFile) {
            runCatching { json.decodeFromString<ScriptMeta>(metaFile.readText()) }.getOrNull()
        } else {
            null
        }
        if (existing?.uniqueId != null && Script.UNIQUE_ID_PATTERN.matches(existing.uniqueId)) return
        val uid = deterministicUniqueId(seed)
        val meta = (existing ?: ScriptMeta(name = displayName)).copy(
            uniqueId = uid,
            name = existing?.name?.takeIf { it.isNotBlank() } ?: displayName,
        )
        metaFile.writeText(json.encodeToString(meta))
    }

    private fun deterministicUniqueId(seed: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(seed.toByteArray())
        return digest.take(4).joinToString("") { "%02x".format(it) }
    }

    private fun fetchGitHubDefaultBranch(owner: String, repo: String): String {
        val infoUrl = "https://api.github.com/repos/$owner/$repo"
        val body = String(httpGetBytes(infoUrl, accept = "application/vnd.github.v3+json"))
        val obj = json.parseToJsonElement(body).jsonObject
        return obj["default_branch"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: "main"
    }

    private fun httpGetBytes(urlStr: String, accept: String = "*/*"): ByteArray {
        val cleanUrl = requireHttpUrl(urlStr)
        val resp = fetcher.fetch(cleanUrl, sanitizeHeaderValue(accept, "*/*"))
        if (resp.contentLength >= 0L && resp.bytes.size.toLong() != resp.contentLength) {
            throw IOException(
                "下载截断 ($cleanUrl): 预期 Content-Length=${resp.contentLength} 字节，实际接收 ${resp.bytes.size} 字节",
            )
        }
        return resp.bytes
    }

    private fun logEvent(category: String, message: String) {
        logStore?.appendSystem(SUBSCRIPTION_LOG_ID, category, message)
    }

    private fun encodePathSegments(path: String): String =
        path.split("/").joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

    private fun isAllowedScriptAsset(relativePath: String): Boolean {
        if (relativePath.startsWith(".") || relativePath.contains("/.")) return false
        val ext = relativePath.substringAfterLast('.', "").lowercase()
        return ext in ALLOWED_ASSET_EXTENSIONS
    }

    private fun inferNameFromUrl(url: String): String {
        val repoMatch = GITHUB_REPO_REGEX.matchEntire(url.removeSuffix("/"))
        if (repoMatch != null) {
            val repo = repoMatch.groupValues[2].removeSuffix(".git")
            val sub = repoMatch.groupValues[5].trim('/').substringAfterLast('/')
            return if (sub.isNotEmpty()) "$repo/$sub" else repo
        }
        return url.substringBefore('?').substringAfterLast('/').ifEmpty { "订阅源" }
    }

    private fun defaultSubscription(): ScriptSubscription = ScriptSubscription(
        id = DEFAULT_SUBSCRIPTION_ID,
        name = DEFAULT_SUBSCRIPTION_NAME,
        url = DEFAULT_SUBSCRIPTION_URL,
    )


    private fun fetchWithDefaultFeedFallback(url: String, accept: String = "*/*"): Pair<String, ByteArray> {
        return try {
            url to httpGetBytes(url, accept = accept)
        } catch (primaryErr: Throwable) {
            if (primaryErr is CancellationException) throw primaryErr
            val trimmed = url.trim()
            val fallback = when {
                trimmed.equals(DEFAULT_SUBSCRIPTION_URL, ignoreCase = true) -> DEFAULT_SUBSCRIPTION_FALLBACK_URL
                trimmed.equals(DEFAULT_SUBSCRIPTION_FALLBACK_URL, ignoreCase = true) -> DEFAULT_SUBSCRIPTION_URL
                else -> null
            }
            if (fallback != null) {
                logEvent("FEED_FALLBACK", "$trimmed 请求失败，自动切换备用订阅源 $fallback")
                fallback to httpGetBytes(fallback, accept = accept)
            } else {
                throw primaryErr
            }
        }
    }

    private fun listAtomFeedZipFiles(feedUrl: String): List<RemoteZipItem> {
        val cleanFeedUrl = runCatching { requireHttpUrl(feedUrl) }.getOrNull() ?: return emptyList()
        val (effectiveUrl, bytes) = runCatching {
            fetchWithDefaultFeedFallback(cleanFeedUrl, accept = "application/atom+xml, application/xml, text/xml, */*")
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            Timber.w(err, "Failed to fetch atom feed list from %s", cleanFeedUrl)
            return emptyList()
        }
        val body = String(bytes, Charsets.UTF_8)
        val trimmed = body.trimStart()
        if (!trimmed.startsWith("<?xml", ignoreCase = true) && !trimmed.startsWith("<feed", ignoreCase = true)) {
            return emptyList()
        }
        val entries = parseAtomFeedEntries(body, effectiveUrl)
        return entries.map { e ->
            RemoteZipItem(
                name = e.title.ifBlank { e.suggestedFileName },
                path = e.suggestedFileName,
                downloadUrl = e.downloadUrl,
                sizeBytes = e.lengthBytes.coerceAtLeast(0L),
            )
        }
    }

    private fun importFromAtomFeed(
        xmlText: String,
        feedUrl: String,
        overwrite: Boolean,
    ): UrlImportSummary {
        val entries = parseAtomFeedEntries(xmlText, feedUrl)
        if (entries.isEmpty()) {
            logEvent("ATOM_EMPTY", "$feedUrl 未解析到可下载脚本条目")
            return UrlImportSummary(emptyList(), listOf("Atom 订阅源中未找到可下载的脚本包"))
        }
        val imported = mutableListOf<String>()
        val skipped = mutableListOf<String>()
        val diffs = mutableListOf<ScriptUpdateDiff>()
        val snapshots = LinkedHashMap<String, String>()
        val errors = mutableListOf<String>()
        val rolledBack = mutableListOf<String>()
        for (entry in entries) {
            val res = runCatching {
                importSingleFileUrl(
                    url = entry.downloadUrl,
                    overwrite = overwrite,
                    expectedSizeBytes = entry.lengthBytes.takeIf { it > 0L },
                    explicitFileName = entry.suggestedFileName,
                )
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                val msg = "${entry.title}: ${err.message ?: "下载失败"}"
                logEvent("ATOM_ITEM_FAILED", msg)
                val rb = if (err is ScriptUpdateRolledBackException && err.rolledBack) {
                    listOf(err.scriptId)
                } else {
                    emptyList()
                }
                UrlImportSummary(emptyList(), listOf(msg), rb)
            }
            imported += res.importedIds
            skipped += res.skippedUnchangedIds
            diffs += res.diffs
            snapshots.putAll(res.snapshotIdsByScript)
            errors += res.errors
            rolledBack += res.rolledBackIds
        }
        logEvent("ATOM_SYNC", "$feedUrl 共解析 ${entries.size} 个条目，成功导入 ${imported.size} 个，跳过 ${skipped.size} 个")
        return UrlImportSummary(imported, errors, rolledBack.distinct(), skipped, diffs, snapshots)
    }

    data class AtomFeedScriptEntry(
        val title: String,
        val downloadUrl: String,
        val lengthBytes: Long,
        val author: String = "",
        val category: String = "",
        val summary: String = "",
        val suggestedFileName: String = "script.zip",
    )

    companion object {
        const val DEFAULT_SUBSCRIPTION_ID = "default_luaegg"
        const val DEFAULT_SUBSCRIPTION_NAME = "AutoLua 脚本广场"
        const val DEFAULT_SUBSCRIPTION_URL = "https://hwsawf.asia/scripts/feed.xml"
        const val DEFAULT_SUBSCRIPTION_FALLBACK_URL = "http://hwsawf.asia/scripts/feed.xml"
        private val LEGACY_DEFAULT_SUBSCRIPTION_URLS = listOf(
            "https://github.com/1hwsawf/luaegg",
            "https://24356.ccwu.cc/scripts/feed.xml",
            "https://lua.24356.ccwu.cc/scripts/feed.xml",
        )
        const val SUBSCRIPTION_LOG_ID = "_system_subscription"

        /** 校验订阅 URL 必须为合法的 http/https 地址，拒绝 file:// 等危险协议或控制字符。 */
        fun requireHttpUrl(rawUrl: String): String {
            val clean = rawUrl.trim()
            if (clean.isEmpty()) throw IllegalArgumentException("订阅链接不能为空")
            if (clean.any { it.isISOControl() || it.isWhitespace() }) {
                throw IllegalArgumentException("订阅链接包含非法空白或控制字符")
            }
            val parsed = runCatching { URL(clean) }.getOrNull()
                ?: throw IllegalArgumentException("订阅链接格式非法: $clean")
            val scheme = parsed.protocol.lowercase()
            if (scheme != "http" && scheme != "https") {
                throw IllegalArgumentException("仅支持 http:// 或 https:// 订阅链接，拒绝协议: $scheme")
            }
            if (parsed.host.isNullOrBlank()) {
                throw IllegalArgumentException("订阅链接缺少有效主机名: $clean")
            }
            return clean
        }

        private val ATOM_ENTRY_REGEX = Regex("""<entry\b[^>]*>([\s\S]*?)</entry>""", RegexOption.IGNORE_CASE)
        private val ATOM_TAG_TITLE_REGEX = Regex("""<title\b[^>]*>([\s\S]*?)</title>""", RegexOption.IGNORE_CASE)
        private val ATOM_TAG_SUMMARY_REGEX = Regex("""<summary\b[^>]*>([\s\S]*?)</summary>""", RegexOption.IGNORE_CASE)
        private val ATOM_TAG_AUTHOR_REGEX = Regex("""<author\b[^>]*>[\s\S]*?<name\b[^>]*>([\s\S]*?)</name>[\s\S]*?</author>""", RegexOption.IGNORE_CASE)
        private val ATOM_TAG_CATEGORY_REGEX = Regex("""<category\b[^>]*\bterm="([^"]*)"[^>]*/?>""", RegexOption.IGNORE_CASE)
        private val ATOM_LINK_TAG_REGEX = Regex("""<link\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
        private val XML_ATTR_REGEX = Regex("([a-zA-Z_:][\\w:.-]*)\\s*=\\s*\"([^\"]*)\"")

        /**
         * 解析 Atom 1.0 XML 脚本订阅源（如 AutoLua `/scripts/feed.xml`），
         * 自动将内网/回环 enclosure 链接（如 `http://192.168.10.5:8080/...`）重写为订阅源公网 origin。
         */
        fun parseAtomFeedEntries(xmlText: String, feedUrl: String): List<AtomFeedScriptEntry> {
            val out = mutableListOf<AtomFeedScriptEntry>()
            for (match in ATOM_ENTRY_REGEX.findAll(xmlText)) {
                val block = match.groupValues[1]
                val title = decodeXmlEntities(ATOM_TAG_TITLE_REGEX.find(block)?.groupValues?.get(1).orEmpty()).trim()
                val summary = decodeXmlEntities(ATOM_TAG_SUMMARY_REGEX.find(block)?.groupValues?.get(1).orEmpty()).trim()
                val author = decodeXmlEntities(ATOM_TAG_AUTHOR_REGEX.find(block)?.groupValues?.get(1).orEmpty()).trim()
                val category = decodeXmlEntities(ATOM_TAG_CATEGORY_REGEX.find(block)?.groupValues?.get(1).orEmpty()).trim()

                var enclosureHref: String? = null
                var enclosureLength = 0L
                for (linkMatch in ATOM_LINK_TAG_REGEX.findAll(block)) {
                    val attrs = XML_ATTR_REGEX.findAll(linkMatch.groupValues[1])
                        .associate { it.groupValues[1].lowercase() to decodeXmlEntities(it.groupValues[2]) }
                    val rel = attrs["rel"]?.lowercase().orEmpty()
                    val href = attrs["href"]?.trim().orEmpty()
                    if (rel == "enclosure" && href.isNotEmpty()) {
                        enclosureHref = href
                        enclosureLength = attrs["length"]?.toLongOrNull() ?: 0L
                        break
                    }
                }
                val rawHref = enclosureHref ?: continue
                val resolvedUrl = runCatching {
                    requireHttpUrl(rewriteAtomEnclosureUrl(rawHref, feedUrl))
                }.onFailure { err ->
                    Timber.w(err, "Skipping unsafe Atom enclosure URL: %s", rawHref)
                }.getOrNull() ?: continue
                val cleanBaseName = extractScriptNameFromTitle(title)
                val urlPath = resolvedUrl.substringBefore('?').substringBefore('#')
                val suggestedFile = when {
                    cleanBaseName.endsWith(".zip", ignoreCase = true) ||
                        cleanBaseName.endsWith(".lua", ignoreCase = true) -> cleanBaseName
                    urlPath.endsWith(".lua", ignoreCase = true) -> "$cleanBaseName.lua"
                    else -> "$cleanBaseName.zip"
                }
                out += AtomFeedScriptEntry(
                    title = title.ifBlank { cleanBaseName },
                    downloadUrl = resolvedUrl,
                    lengthBytes = enclosureLength,
                    author = author,
                    category = category,
                    summary = summary,
                    suggestedFileName = suggestedFile,
                )
            }
            return out
        }

        /** 将内网/回环或相对路径的 enclosure 链接重写为订阅源的公网 origin。 */
        fun rewriteAtomEnclosureUrl(enclosureUrl: String, feedUrl: String): String {
            val trimmed = enclosureUrl.trim()
            val feedParsed = runCatching { URL(feedUrl.trim()) }.getOrNull() ?: return trimmed
            val feedOrigin = buildString {
                append(feedParsed.protocol).append("://").append(feedParsed.host)
                if (feedParsed.port != -1 && feedParsed.port != feedParsed.defaultPort) {
                    append(':').append(feedParsed.port)
                }
            }
            if (trimmed.startsWith("/")) {
                return feedOrigin + trimmed
            }
            val encParsed = runCatching { URL(trimmed) }.getOrNull() ?: return trimmed
            val host = encParsed.host.lowercase()
            if (isPrivateOrLoopbackHost(host) && !isPrivateOrLoopbackHost(feedParsed.host.lowercase())) {
                val pathAndQuery = buildString {
                    append(encParsed.path.ifEmpty { "/" })
                    if (!encParsed.query.isNullOrEmpty()) append('?').append(encParsed.query)
                }
                return feedOrigin + pathAndQuery
            }
            return trimmed
        }

        private fun isPrivateOrLoopbackHost(host: String): Boolean {
            if (host == "localhost" || host == "127.0.0.1" || host == "::1" || host == "0.0.0.0") return true
            if (host.startsWith("192.168.") || host.startsWith("10.")) return true
            if (host.startsWith("172.")) {
                val second = host.removePrefix("172.").substringBefore('.').toIntOrNull()
                if (second != null && second in 16..31) return true
            }
            return false
        }

        private fun extractScriptNameFromTitle(title: String): String {
            // 示例："JJ象棋 v1.0.0 [通用]" -> "JJ象棋"
            val stripped = title
                .replace(Regex("""\s*\[[^\]]*]\s*$"""), "")
                .replace(Regex("""\s+v?\d+(?:\.\d+){1,3}\s*$""", RegexOption.IGNORE_CASE), "")
                .trim()
            return stripped.ifEmpty { "script" }
        }

        private fun decodeXmlEntities(s: String): String = s
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&apos;", "'")

        private val ALLOWED_ASSET_EXTENSIONS = setOf("lua", "json", "png", "jpg", "jpeg", "webp", "txt")

        private val GITHUB_BLOB_REGEX =
            Regex("""^https?://github\.com/([^/]+)/([^/]+)/blob/([^/]+)/(.+)$""")

        private val GITHUB_REPO_REGEX =
            Regex("""^https?://github\.com/([^/]+)/([^/]+?)(/tree/([^/]+)/?(.*))?$""")

        const val DEFAULT_MAX_FETCH_BYTES: Long = 64L * 1024L * 1024L
        private const val MAX_ERROR_BODY_BYTES: Int = 4 * 1024

        internal fun sanitizeHeaderValue(raw: String, fallback: String): String {
            val clean = raw.filterNot { it == '\r' || it == '\n' || it.isISOControl() }.trim()
            return clean.ifEmpty { fallback }
        }

        private fun readBoundedSnippet(input: InputStream, maxBytes: Int): String {
            val buf = ByteArray(minOf(maxBytes, 1024))
            val out = ByteArrayOutputStream()
            var remaining = maxBytes
            while (remaining > 0) {
                val read = input.read(buf, 0, minOf(buf.size, remaining))
                if (read <= 0) break
                out.write(buf, 0, read)
                remaining -= read
            }
            return out.toString(Charsets.UTF_8.name())
        }

        internal fun readBoundedBytes(input: InputStream, maxBytes: Long): ByteArray {
            val cap = maxBytes.coerceAtLeast(1L)
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            val out = ByteArrayOutputStream()
            var total = 0L
            while (true) {
                val read = input.read(buffer)
                if (read <= 0) break
                total += read
                if (total > cap) {
                    throw IOException("远程响应体积超过安全上限 ($cap 字节)")
                }
                out.write(buffer, 0, read)
            }
            return out.toByteArray()
        }

        internal fun defaultHttpFetcher(maxBytes: Long = DEFAULT_MAX_FETCH_BYTES): RemoteFetcher = RemoteFetcher { urlStr, accept ->
            val cleanUrl = requireHttpUrl(urlStr)
            val cleanAccept = sanitizeHeaderValue(accept, "*/*")
            val conn = (URL(cleanUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MoonClicker-XQ/1.1.42")
                setRequestProperty("Accept", cleanAccept)
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    val err = runCatching {
                        conn.errorStream?.use { stream ->
                            readBoundedSnippet(stream, MAX_ERROR_BODY_BYTES)
                        }?.take(160)
                    }.getOrNull()
                    throw IllegalStateException("HTTP $code${if (!err.isNullOrBlank()) ": $err" else ""}")
                }
                val contentLength = conn.contentLengthLong
                if (contentLength > maxBytes) {
                    throw IOException("远程响应声明体积 ($contentLength 字节) 超过安全上限 ($maxBytes 字节)")
                }
                val bytes = conn.inputStream.use { readBoundedBytes(it, maxBytes) }
                RemoteFetchResponse(bytes = bytes, contentLength = contentLength)
            } finally {
                conn.disconnect()
            }
        }
    }
}
