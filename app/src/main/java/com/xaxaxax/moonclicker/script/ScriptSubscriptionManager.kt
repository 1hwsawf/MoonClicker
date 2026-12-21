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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.File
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
) {
    val count: Int get() = importedIds.size
}

/**
 * 脚本订阅与 URL 导入管理器：
 * - 首次启动默认预置 `https://github.com/1hwsawf/luaegg` 仓库订阅
 * - 支持扫描 GitHub 仓库中的 `.zip` 脚本包供用户弹窗点选下载
 * - 支持从 GitHub 仓库或目录网址（`https://github.com/owner/repo[/tree/branch/path]`）下载里面的全部脚本与 `.zip`
 * - 支持从单一 `.lua`、GitHub `blob` 链接、`.zip` 压缩包或订阅清单 `.json` 导入/更新脚本
 * - 订阅源持久化保存于 `filesDir/script_subscriptions.json`
 */
@Singleton
class ScriptSubscriptionManager @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val scriptStore: ScriptStore,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        prettyPrint = true
        encodeDefaults = true
    }

    private val storageFile: File
        get() = File(context.filesDir, "script_subscriptions.json")

    private val _subscriptions = MutableStateFlow<List<ScriptSubscription>>(emptyList())
    val subscriptions: StateFlow<List<ScriptSubscription>> = _subscriptions.asStateFlow()

    init {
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
            save(listOf(defaultSubscription()))
        }
    }

    private fun save(list: List<ScriptSubscription>) {
        _subscriptions.value = list
        runCatching {
            storageFile.writeText(json.encodeToString(list))
        }.onFailure { Timber.w(it, "Failed to save script_subscriptions.json") }
    }

    fun markSubscriptionUpdated(id: String, count: Int, error: String? = null) {
        val current = _subscriptions.value
        if (current.none { it.id == id }) return
        save(
            current.map { sub ->
                if (sub.id == id) {
                    sub.copy(
                        lastUpdatedMs = System.currentTimeMillis(),
                        scriptCount = if (count > 0) count else sub.scriptCount,
                        lastError = error,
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
        val summary = importFromUrl(sub.url, overwrite = true)
        markSubscriptionUpdated(id, summary.count, summary.errors.firstOrNull())
        return summary
    }

    suspend fun syncAllSubscriptions(): UrlImportSummary {
        val imported = mutableListOf<String>()
        val errors = mutableListOf<String>()
        for (sub in _subscriptions.value) {
            val res = syncSubscription(sub.id)
            imported += res.importedIds
            errors += res.errors.map { "[${sub.name}] $it" }
        }
        return UrlImportSummary(imported, errors)
    }

    suspend fun importFromUrl(rawUrl: String, overwrite: Boolean = true): UrlImportSummary =
        withContext(Dispatchers.IO) {
            val url = rawUrl.trim()
            if (!url.startsWith("http://") && !url.startsWith("https://")) {
                return@withContext UrlImportSummary(emptyList(), listOf("请输入有效的 http/https 地址"))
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
                UrlImportSummary(emptyList(), listOf(it.message ?: "下载失败"))
            }

            if (result.importedIds.isNotEmpty()) {
                scriptStore.refresh()
            }
            result
        }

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
        val blobs = treeArray.mapNotNull { el ->
            val obj = el.jsonObject
            if (obj["type"]?.jsonPrimitive?.content != "blob") return@mapNotNull null
            val path = obj["path"]?.jsonPrimitive?.content ?: return@mapNotNull null
            if (prefix.isNotEmpty() && !path.startsWith(prefix)) return@mapNotNull null
            path
        }

        // 找出所有包含 main.lua 的脚本文件夹
        val scriptFolders = blobs
            .filter { it == "main.lua" || it.endsWith("/main.lua") }
            .map { path -> if (path == "main.lua") "" else path.substringBeforeLast("/main.lua") }
            .distinct()

        val importedIds = mutableListOf<String>()
        val errors = mutableListOf<String>()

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
            runCatching {
                val id = installFolderFromGitHub(owner, repo, branch, folderPrefix, folderName, folderFiles, overwrite)
                importedIds += id
            }.onFailure {
                errors += "$folderName: ${it.message ?: "下载失败"}"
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
            runCatching {
                val bytes = httpGetBytes(rawUrl)
                val id = installSingleLua(name, rawUrl, bytes, overwrite)
                importedIds += id
            }.onFailure {
                errors += "$name: ${it.message ?: "下载失败"}"
            }
        }

        // 支持直接导入仓库中的 .zip 脚本压缩包
        val zipBlobs = blobs.filter { p ->
            p.endsWith(".zip", ignoreCase = true) && !p.startsWith(".") && !p.contains("/.")
        }
        for (zipPath in zipBlobs) {
            val rawUrl = "https://raw.githubusercontent.com/$owner/$repo/$branch/${encodePathSegments(zipPath)}"
            val zipRes = runCatching { importSingleFileUrl(rawUrl, overwrite) }.getOrElse {
                UrlImportSummary(emptyList(), listOf("${zipPath.substringAfterLast('/')}: ${it.message ?: "下载失败"}"))
            }
            importedIds += zipRes.importedIds
            errors += zipRes.errors
        }

        if (importedIds.isEmpty() && errors.isEmpty()) {
            errors += "该 GitHub 路径下未找到任何 .lua 脚本或 .zip 压缩包"
        }
        return UrlImportSummary(importedIds, errors)
    }

    private fun installFolderFromGitHub(
        owner: String,
        repo: String,
        branch: String,
        folderPrefix: String,
        folderName: String,
        files: List<String>,
        overwrite: Boolean,
    ): String {
        val dirName = ScriptArchive.sanitizeId(folderName)
        val targetDir = File(scriptStore.root, dirName)
        if (targetDir.exists() && !overwrite) {
            throw IllegalStateException("脚本 $dirName 已存在")
        }
        val stagingDir = File(scriptStore.root, ".sub-${UUID.randomUUID()}")
        stagingDir.mkdirs()
        try {
            for (path in files) {
                val rel = if (folderPrefix.isEmpty()) path else path.removePrefix(folderPrefix)
                val dest = SafePath.resolve(stagingDir, rel) ?: continue
                dest.parentFile?.mkdirs()
                val rawUrl = "https://raw.githubusercontent.com/$owner/$repo/$branch/${encodePathSegments(path)}"
                dest.writeBytes(httpGetBytes(rawUrl))
            }
            ensureScriptMeta(stagingDir, folderName, "gh:$owner/$repo/$folderPrefix")
            targetDir.deleteRecursively()
            if (!stagingDir.renameTo(targetDir)) {
                stagingDir.copyRecursively(targetDir, overwrite = true)
                stagingDir.deleteRecursively()
            }
            return targetDir.name
        } catch (t: Throwable) {
            stagingDir.deleteRecursively()
            throw t
        }
    }

    private fun importSingleFileUrl(url: String, overwrite: Boolean): UrlImportSummary {
        val bytes = httpGetBytes(url)
        val pathPart = url.substringBefore('?').substringBefore('#')
        val fileName = pathPart.substringAfterLast('/').ifEmpty { "script" }

        // ZIP 压缩包（依扩展名或 PK magic header 判断）
        val isZip = fileName.endsWith(".zip", ignoreCase = true) ||
            (bytes.size >= 4 && bytes[0] == 0x50.toByte() && bytes[1] == 0x4B.toByte())
        if (isZip) {
            val res = ScriptArchive.import(ByteArrayInputStream(bytes), scriptStore.root, fileName)
            val finalRes = when (res) {
                is ScriptArchive.ImportResult.Conflict -> ScriptArchive.resolveConflict(res, overwrite)
                else -> res
            }
            return when (finalRes) {
                is ScriptArchive.ImportResult.Imported -> UrlImportSummary(listOf(finalRes.dir.name), emptyList())
                is ScriptArchive.ImportResult.Failed -> UrlImportSummary(emptyList(), listOf(finalRes.reason))
                is ScriptArchive.ImportResult.Conflict -> UrlImportSummary(emptyList(), listOf("脚本冲突"))
            }
        }

        // JSON 订阅清单
        if (fileName.endsWith(".json", ignoreCase = true)) {
            return importFromManifestJson(String(bytes), overwrite)
        }

        // 单一 Lua 脚本
        val scriptName = fileName.removeSuffix(".lua").ifEmpty { "script" }
        val id = installSingleLua(scriptName, url, bytes, overwrite)
        return UrlImportSummary(listOf(id), emptyList())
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
        val errors = mutableListOf<String>()
        for (item in arr) {
            val obj = item as? JsonObject ?: continue
            val itemUrl = obj["url"]?.jsonPrimitive?.content ?: continue
            val sub = runCatching { importSingleFileUrl(itemUrl, overwrite) }.getOrElse {
                UrlImportSummary(emptyList(), listOf("$itemUrl: ${it.message}"))
            }
            imported += sub.importedIds
            errors += sub.errors
        }
        return UrlImportSummary(imported, errors)
    }

    private fun installSingleLua(name: String, sourceUrl: String, luaBytes: ByteArray, overwrite: Boolean): String {
        val dirName = ScriptArchive.sanitizeId(name)
        val targetDir = File(scriptStore.root, dirName)
        if (targetDir.exists() && !overwrite) {
            throw IllegalStateException("脚本 $dirName 已存在")
        }
        targetDir.mkdirs()
        File(targetDir, Script.MAIN_FILE).writeBytes(luaBytes)
        ensureScriptMeta(targetDir, name, sourceUrl)
        return targetDir.name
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
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 15_000
            readTimeout = 30_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "MoonClicker-XQ/1.1.11")
            setRequestProperty("Accept", accept)
        }
        return try {
            val code = conn.responseCode
            if (code !in 200..299) {
                val err = runCatching { conn.errorStream?.bufferedReader()?.readText()?.take(160) }.getOrNull()
                throw IllegalStateException("HTTP $code${if (!err.isNullOrBlank()) ": $err" else ""}")
            }
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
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

        private val ALLOWED_ASSET_EXTENSIONS = setOf("lua", "json", "png", "jpg", "jpeg", "webp", "txt")

        private val GITHUB_BLOB_REGEX =
            Regex("""^https?://github\.com/([^/]+)/([^/]+)/blob/([^/]+)/(.+)$""")

        private val GITHUB_REPO_REGEX =
            Regex("""^https?://github\.com/([^/]+)/([^/]+?)(/tree/([^/]+)/?(.*))?$""")
    }
}
