package com.xaxaxax.moonclicker.script

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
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
import java.io.File
import java.io.IOException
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
        return records
    }

    /** 从磁盘重新加载订阅列表（用于整机备份恢复后立即刷新内存态）。 */
    fun reload() {
        load()
    }

    private fun load() {
        val file = storageFile
        if (!file.isFile) {
            save(listOf(defaultSubscription()))
            return
        }
        runCatching {
            val loaded = json.decodeFromString<List<ScriptSubscription>>(file.readText())
            _subscriptions.value = loaded
        }.onFailure {
            Timber.w(it, "Failed to load script_subscriptions.json")
            logEvent("LOAD_ERROR", "订阅配置损坏，已重置为默认源: ${it.message}")
            save(listOf(defaultSubscription()))
        }
    }

    private fun save(list: List<ScriptSubscription>) {
        _subscriptions.value = list
        runCatching {
            storageFile.parentFile?.mkdirs()
            val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
            val serialized = json.encodeToString(list)
            tmp.writeText(serialized, Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(serialized, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure {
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
    ) {
        val current = _subscriptions.value
        if (current.none { it.id == id }) return
        save(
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

    suspend fun addSubscription(name: String, url: String): Pair<ScriptSubscription, UrlImportSummary> {
        val cleanUrl = url.trim()
        val displayName = name.trim().ifEmpty { inferNameFromUrl(cleanUrl) }
        val existing = _subscriptions.value.firstOrNull {
            it.url.trimEnd('/').equals(cleanUrl.trimEnd('/'), ignoreCase = true)
        }
        val sub = existing?.copy(name = displayName) ?: ScriptSubscription(
            name = displayName,
            url = cleanUrl,
        )
        val updatedList = if (existing != null) {
            _subscriptions.value.map { if (it.id == existing.id) sub else it }
        } else {
            _subscriptions.value + sub
        }
        save(updatedList)
        val summary = syncSubscription(sub.id)
        val latest = _subscriptions.value.firstOrNull { it.id == sub.id } ?: sub
        return latest to summary
    }

    fun removeSubscription(id: String) {
        save(_subscriptions.value.filterNot { it.id == id })
    }

    /**
     * 列出 GitHub 仓库或指定子目录下的所有 `.zip` 文件，供前端弹窗给用户点击下载。
     * 若不是 GitHub 仓库链接，返回空列表。
     */
    suspend fun listGitHubZipFiles(rawUrl: String): List<RemoteZipItem> = withContext(Dispatchers.IO) {
        val url = rawUrl.trim().removeSuffix("/")
        val repoMatch = GITHUB_REPO_REGEX.matchEntire(url) ?: return@withContext emptyList()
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
            val url = rawUrl.trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                val msg = "请输入有效的 http/https 地址"
                logEvent("INVALID_URL", "$url -> $msg")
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
    ): UrlImportSummary {
        val bytes = httpGetBytes(url)
        val pathPart = url.substringBefore('?').substringBefore('#')
        val fileName = pathPart.substringAfterLast('/').ifEmpty { "script" }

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
        val resp = fetcher.fetch(urlStr, accept)
        if (resp.contentLength >= 0L && resp.bytes.size.toLong() != resp.contentLength) {
            throw IOException(
                "下载截断 ($urlStr): 预期 Content-Length=${resp.contentLength} 字节，实际接收 ${resp.bytes.size} 字节",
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

    companion object {
        const val DEFAULT_SUBSCRIPTION_ID = "default_luaegg"
        const val DEFAULT_SUBSCRIPTION_NAME = "luaegg 官方脚本库"
        const val DEFAULT_SUBSCRIPTION_URL = "https://github.com/1hwsawf/luaegg"
        const val SUBSCRIPTION_LOG_ID = "_system_subscription"

        private val ALLOWED_ASSET_EXTENSIONS = setOf("lua", "json", "png", "jpg", "jpeg", "webp", "txt")

        private val GITHUB_BLOB_REGEX =
            Regex("""^https?://github\.com/([^/]+)/([^/]+)/blob/([^/]+)/(.+)$""")

        private val GITHUB_REPO_REGEX =
            Regex("""^https?://github\.com/([^/]+)/([^/]+?)(/tree/([^/]+)/?(.*))?$""")

        private fun defaultHttpFetcher(): RemoteFetcher = RemoteFetcher { urlStr, accept ->
            val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 15_000
                readTimeout = 30_000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "MoonClicker-XQ/1.1.42")
                setRequestProperty("Accept", accept)
            }
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    val err = runCatching { conn.errorStream?.bufferedReader()?.readText()?.take(160) }.getOrNull()
                    throw IllegalStateException("HTTP $code${if (!err.isNullOrBlank()) ": $err" else ""}")
                }
                val contentLength = conn.contentLengthLong
                val bytes = conn.inputStream.use { it.readBytes() }
                RemoteFetchResponse(bytes = bytes, contentLength = contentLength)
            } finally {
                conn.disconnect()
            }
        }
    }
}
