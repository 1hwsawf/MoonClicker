package com.xaxaxax.moonclicker.portal

import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.update.Version
import com.xaxaxax.moonclicker.script.PersistentLogStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton

/** 资源站公开脚本条目（对齐 `GET /api/v1/scripts`）。 */
data class PortalScriptItem(
    val id: Long,
    val name: String,
    val version: String,
    val category: String,
    val platform: String,
    val platformLabel: String,
    val description: String,
    val author: String,
    val sha256: String,
    val sizeBytes: Long,
    val downloads: Long,
    val storage: String,
    val downloadUrl: String,
    val updatedAt: Long,
)

/** 资源站公开扩展插件条目（对齐 `GET /api/v1/extensions`）。 */
data class PortalExtensionItem(
    val slug: String,
    val name: String,
    val version: String,
    val description: String,
    val filename: String,
    val sha256: String,
    val sizeBytes: Long,
    val downloads: Long,
    val storage: String,
    val downloadUrl: String,
    val updatedAt: Long,
)

/** 资源站分享码解析结果条目（对齐 `GET /api/v1/share/:code`，同时支持 script 与 extension）。 */
data class PortalShareItem(
    val kind: String,
    val shareCode: String,
    val shareStatus: String,
    val shareExpiresAt: Long,
    val shareMaxDownloads: Int,
    val shareDownloads: Int,
    val remainingDownloads: Int?,
    val id: Long,
    val slug: String?,
    val name: String,
    val version: String,
    val category: String,
    val description: String,
    val author: String,
    val sha256: String,
    val sizeBytes: Long,
    val downloads: Long,
    val downloadUrl: String,
    val shareUrl: String,
    val updatedAt: Long,
) {
    val isScript: Boolean get() = kind.equals("script", ignoreCase = true)
    val isExtension: Boolean get() = kind.equals("extension", ignoreCase = true)
}

/** 资源站发布版本条目（对应 `/api/v1/latest-apk` 与 `/api/v1/apks`）。 */
data class PortalApkRelease(
    val id: Long,
    val version: String,
    val platform: String,
    val abi: String,
    val buildType: String,
    val storage: String,
    val filename: String,
    val changelog: String,
    val sha256: String,
    val sizeBytes: Long,
    val downloads: Long,
    val isLatest: Boolean,
    val downloadUrl: String,
    val pageUrl: String,
    val createdAt: Long,
) {
    val parsedVersion: Version? get() = Version.fromVersionName(version.trim().removePrefix("v").removePrefix("V"))
}

/** 资源站健康状态（对应 `/api/v1/health`）。 */
data class PortalHealthStatus(
    val ok: Boolean,
    val service: String,
    val version: String,
    val storageMode: String,
)

sealed interface PortalShareLookupResult {
    data class Found(val item: PortalShareItem) : PortalShareLookupResult
    data object NotFound : PortalShareLookupResult
    data class Expired(val message: String) : PortalShareLookupResult
    data class LimitReached(val message: String) : PortalShareLookupResult
    data class Failed(val reason: String) : PortalShareLookupResult
}

/**
 * MoonClicker 自建资源站（默认 `https://hwsawf.asia`）客户端仓储：
 * - 拉取站点公开脚本库（`GET /api/v1/scripts`）与扩展插件库（`GET /api/v1/extensions`）；
 * - 解析分享码 / 分享链接（`GET /api/v1/share/:code`）并安全下载（`GET /s/:code/download`）；
 * - 提供流式有界下载 + SHA-256 完整性校验，失败/篡改/取消时自动清理暂存文件，关键事件落盘至 [PersistentLogStore]。
 */
@Singleton
class PortalRepository internal constructor(
    private val baseUrlProvider: () -> String,
    private val logStore: PersistentLogStore? = null,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
) {
    @Inject
    constructor(
        appSettings: AppSettings,
        logStore: PersistentLogStore,
    ) : this(
        baseUrlProvider = { appSettings.portalBaseUrl.value },
        logStore = logStore,
    )

    fun currentBaseUrl(): String = normalizeBaseUrl(baseUrlProvider())

    /** 站点脚本库 Atom 订阅源 URL，可直接交给 `ScriptSubscriptionManager` 实现一键同步。 */
    fun portalScriptsFeedUrl(): String = "${currentBaseUrl()}/scripts/feed.xml"

    /** 返回资源站版本发布 Atom 订阅源 URL（`{base}/releases/feed.xml`）。 */
    fun portalReleasesFeedUrl(): String = "${currentBaseUrl()}/releases/feed.xml"

    /** 查询资源站公开脚本列表（支持关键词、分类、平台与排序）。 */
    suspend fun fetchScripts(
        query: String = "",
        category: String = "",
        platform: String = "android",
        sort: String = "newest",
    ): Result<List<PortalScriptItem>> = withContext(Dispatchers.IO) {
        val base = currentBaseUrl()
        val params = buildList {
            if (query.isNotBlank()) add("q=${encodeQuery(query.trim())}")
            if (category.isNotBlank()) add("category=${encodeQuery(category.trim())}")
            if (platform.isNotBlank() && platform != "all") add("platform=${encodeQuery(platform.trim())}")
            if (sort.isNotBlank()) add("sort=${encodeQuery(sort.trim())}")
        }
        val url = if (params.isEmpty()) "$base/api/v1/scripts" else "$base/api/v1/scripts?${params.joinToString("&")}"
        try {
            val (code, body) = httpGetUtf8(url, MAX_JSON_BYTES)
            if (code !in 200..299) {
                val msg = extractErrorMessage(body) ?: "HTTP $code"
                logEvent("PORTAL_SCRIPTS_ERR", "fetchScripts failed ($code): $msg")
                return@withContext Result.failure(IOException("拉取脚本库失败：$msg"))
            }
            val root = parseJsonObject(body)
            val arr = root.optArray("scripts")
            val list = buildList {
                if (arr != null) {
                    for (el in arr) {
                        val obj = el as? JsonObject ?: continue
                        val id = obj.optLong("id", 0L)
                        val name = obj.optString("name", "").trim()
                        if (id <= 0L || name.isEmpty()) continue
                        val rawDownload = obj.optString("downloadUrl", "").trim()
                            .ifEmpty { "/scripts/$id/download" }
                        add(
                            PortalScriptItem(
                                id = id,
                                name = name,
                                version = obj.optString("version", "1.0.0").ifBlank { "1.0.0" },
                                category = obj.optString("category", "通用").ifBlank { "通用" },
                                platform = obj.optString("platform", "all").ifBlank { "all" },
                                platformLabel = obj.optString("platformLabel", "全平台").ifBlank { "全平台" },
                                description = obj.optString("description", "").trim(),
                                author = obj.optString("author", "匿名").ifBlank { "匿名" },
                                sha256 = obj.optString("sha256", "").trim().lowercase(),
                                sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                                downloads = obj.optLong("downloads", 0L).coerceAtLeast(0L),
                                storage = obj.optString("storage", "local").ifBlank { "local" },
                                downloadUrl = resolveAbsoluteUrl(base, rawDownload),
                                updatedAt = obj.optLong("updatedAt", 0L).coerceAtLeast(0L),
                            ),
                        )
                    }
                }
            }
            Result.success(list)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "PortalRepository.fetchScripts failed")
            logEvent("PORTAL_SCRIPTS_ERR", "fetchScripts exception: ${t.message ?: t.javaClass.simpleName}")
            Result.failure(t)
        }
    }

    /** 查询资源站公开扩展插件列表。 */
    suspend fun fetchExtensions(
        query: String = "",
        sort: String = "newest",
    ): Result<List<PortalExtensionItem>> = withContext(Dispatchers.IO) {
        val base = currentBaseUrl()
        val params = buildList {
            if (query.isNotBlank()) add("q=${encodeQuery(query.trim())}")
            if (sort.isNotBlank()) add("sort=${encodeQuery(sort.trim())}")
        }
        val url = if (params.isEmpty()) "$base/api/v1/extensions" else "$base/api/v1/extensions?${params.joinToString("&")}"
        try {
            val (code, body) = httpGetUtf8(url, MAX_JSON_BYTES)
            if (code !in 200..299) {
                val msg = extractErrorMessage(body) ?: "HTTP $code"
                logEvent("PORTAL_EXT_ERR", "fetchExtensions failed ($code): $msg")
                return@withContext Result.failure(IOException("拉取扩展插件失败：$msg"))
            }
            val root = parseJsonObject(body)
            val arr = root.optArray("extensions")
            val list = buildList {
                if (arr != null) {
                    for (el in arr) {
                        val obj = el as? JsonObject ?: continue
                        val slug = obj.optString("slug", "").trim()
                        val name = obj.optString("name", "").trim()
                        if (slug.isEmpty() || name.isEmpty()) continue
                        val rawDownload = obj.optString("downloadUrl", "").trim()
                            .ifEmpty { "/api/v1/extensions/${encodeQuery(slug)}/download" }
                        add(
                            PortalExtensionItem(
                                slug = slug,
                                name = name,
                                version = obj.optString("version", "1.0.0").ifBlank { "1.0.0" },
                                description = obj.optString("description", "").trim(),
                                filename = obj.optString("filename", "$slug.zip").ifBlank { "$slug.zip" },
                                sha256 = obj.optString("sha256", "").trim().lowercase(),
                                sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                                downloads = obj.optLong("downloads", 0L).coerceAtLeast(0L),
                                storage = obj.optString("storage", "local").ifBlank { "local" },
                                downloadUrl = resolveAbsoluteUrl(base, rawDownload),
                                updatedAt = obj.optLong("updatedAt", 0L).coerceAtLeast(0L),
                            ),
                        )
                    }
                }
            }
            Result.success(list)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "PortalRepository.fetchExtensions failed")
            logEvent("PORTAL_EXT_ERR", "fetchExtensions exception: ${t.message ?: t.javaClass.simpleName}")
            Result.failure(t)
        }
    }

    /** 检测资源站服务健康状态（`/api/v1/health`）。 */
    suspend fun fetchHealth(): Result<PortalHealthStatus> = withContext(Dispatchers.IO) {
        val base = currentBaseUrl()
        val url = "$base/api/v1/health"
        try {
            val (code, body) = httpGetUtf8(url, MAX_JSON_BYTES)
            if (code !in 200..299) {
                val msg = extractErrorMessage(body) ?: "HTTP $code"
                return@withContext Result.failure(IOException("健康检查失败：$msg"))
            }
            val obj = parseJsonObject(body)
            Result.success(
                PortalHealthStatus(
                    ok = obj.optBoolean("ok", false),
                    service = obj.optString("service", "moonclicker-portal"),
                    version = obj.optString("version", ""),
                    storageMode = obj.optString("storageMode", "local"),
                ),
            )
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    /**
     * 按关键词在资源站公开扩展插件中查找匹配项（例如 `pikafish` / `.nnue` 或 `ocr`），
     * 用于引擎与内置组件动态发现站内上传的最新文件名与下载链接。
     */
    suspend fun findMatchingExtensions(keywords: List<String>): List<PortalExtensionItem> {
        val normalized = keywords.map { it.trim().lowercase() }.filter { it.isNotEmpty() }
        if (normalized.isEmpty()) return emptyList()
        val all = fetchExtensions(sort = "newest").getOrNull().orEmpty()
        return all.filter { item ->
            val hay = "${item.slug} ${item.name} ${item.filename} ${item.description}".lowercase()
            normalized.any { kw -> hay.contains(kw) }
        }.sortedByDescending { it.updatedAt }
    }

    /**
     * 查询资源站最新 Android APK 版本（优先 `/api/v1/apks?platform=android`，回退 `/api/v1/latest-apk`）。
     * 按语义版本号取最高版本，并按设备 [abis] 优先级选择匹配包（回退 `universal`）。
     */
    suspend fun fetchLatestApk(
        abis: List<String> = listOf("arm64-v8a"),
        includeDebug: Boolean = false,
    ): Result<PortalApkRelease?> = withContext(Dispatchers.IO) {
        val base = currentBaseUrl()
        try {
            val queryParams = buildList {
                add("platform=android")
                if (!includeDebug) add("build_type=release")
                add("sort=newest")
            }
            val listUrl = "$base/api/v1/apks?${queryParams.joinToString("&")}"
            val (listCode, listBody) = httpGetUtf8(listUrl, MAX_JSON_BYTES)
            if (listCode in 200..299) {
                val root = parseJsonObject(listBody)
                val arr = root.optArray("apks")
                val parsedList = buildList {
                    if (arr != null) {
                        for (el in arr) {
                            val obj = el as? JsonObject ?: continue
                            parseApkRelease(base, obj)?.let { add(it) }
                        }
                    }
                }.filter { it.platform.equals("android", ignoreCase = true) }
                    .filter { includeDebug || !it.buildType.equals("debug", ignoreCase = true) }

                val best = selectBestApkForAbis(parsedList, abis)
                if (best != null) {
                    logEvent("PORTAL_APK_CHECK", "latest apk=${best.version} abi=${best.abi} id=${best.id}")
                    return@withContext Result.success(best)
                }
            }

            // 回退至 /api/v1/latest-apk（按首选 ABI -> 不限 ABI 依次查询）
            val preferredAbi = abis.firstOrNull()?.trim().orEmpty()
            val fallbackUrls = buildList {
                if (preferredAbi.isNotEmpty()) add("$base/api/v1/latest-apk?platform=android&abi=${encodeQuery(preferredAbi)}")
                add("$base/api/v1/latest-apk?platform=android")
            }
            for (u in fallbackUrls) {
                val (code, body) = httpGetUtf8(u, MAX_JSON_BYTES)
                if (code == 404) continue
                if (code in 200..299) {
                    val obj = parseJsonObject(body)
                    val parsed = parseApkRelease(base, obj)
                    if (parsed != null && (includeDebug || !parsed.buildType.equals("debug", ignoreCase = true))) {
                        logEvent("PORTAL_APK_CHECK", "latest-apk fallback=${parsed.version} abi=${parsed.abi}")
                        return@withContext Result.success(parsed)
                    }
                }
            }
            Result.success(null)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "PortalRepository.fetchLatestApk failed")
            logEvent("PORTAL_APK_ERR", "fetchLatestApk exception: ${t.message ?: t.javaClass.simpleName}")
            Result.failure(t)
        }
    }

    private fun parseApkRelease(base: String, obj: JsonObject): PortalApkRelease? {
        val id = obj.optLong("id", 0L)
        val version = obj.optString("version", "").trim()
        if (id <= 0L || version.isEmpty()) return null
        val rawDownload = obj.optString("downloadUrl", "").trim().ifEmpty { "/download/apk/$id" }
        val abi = obj.optString("abi", "arm64-v8a").trim().ifEmpty { "arm64-v8a" }
        val buildType = obj.optString("buildType", "release").trim().ifEmpty { "release" }
        val filename = obj.optString("filename", "").trim()
            .ifEmpty { "MoonClicker-$version-$abi-$buildType.apk" }
        return PortalApkRelease(
            id = id,
            version = version,
            platform = obj.optString("platform", "android").trim().ifEmpty { "android" },
            abi = abi,
            buildType = buildType,
            storage = obj.optString("storage", "local").trim().ifEmpty { "local" },
            filename = filename,
            changelog = obj.optString("changelog", "").trim(),
            sha256 = obj.optString("sha256", "").trim().lowercase(),
            sizeBytes = obj.optLong("sizeBytes", 0L).coerceAtLeast(0L),
            downloads = obj.optLong("downloads", 0L).coerceAtLeast(0L),
            isLatest = obj.optBoolean("isLatest", false),
            downloadUrl = resolveAbsoluteUrl(base, rawDownload),
            pageUrl = "$base/releases",
            createdAt = obj.optLong("createdAt", 0L).coerceAtLeast(0L),
        )
    }

    private fun selectBestApkForAbis(items: List<PortalApkRelease>, abis: List<String>): PortalApkRelease? {
        val valid = items.filter { it.parsedVersion != null }
        if (valid.isEmpty()) return items.firstOrNull { it.isLatest } ?: items.firstOrNull()
        val highestVersion = valid.maxOf { it.parsedVersion!! }
        val topGroup = valid.filter { it.parsedVersion == highestVersion }
        for (abi in abis) {
            topGroup.firstOrNull { it.abi.equals(abi, ignoreCase = true) }?.let { return it }
        }
        topGroup.firstOrNull { it.abi.equals("universal", ignoreCase = true) }?.let { return it }
        return topGroup.firstOrNull { it.isLatest } ?: topGroup.firstOrNull()
    }

    /**
     * 通过分享码或分享链接查询对应资源（脚本或扩展插件）。
     * 支持纯编号（如 `AB12CD34`）以及完整链接（如 `https://hwsawf.asia/s/AB12CD34`）。
     */
    suspend fun lookupShareCode(rawInput: String): PortalShareLookupResult = withContext(Dispatchers.IO) {
        val code = extractShareCode(rawInput)
            ?: return@withContext PortalShareLookupResult.Failed("分享码格式无效，请输入 3~32 位字母/数字分享编号或分享链接")
        val base = currentBaseUrl()
        val url = "$base/api/v1/share/${encodeQuery(code)}"
        try {
            val (httpCode, body) = httpGetUtf8(url, MAX_JSON_BYTES)
            if (httpCode == 404) {
                logEvent("PORTAL_SHARE_MISS", "share code not found: $code")
                return@withContext PortalShareLookupResult.NotFound
            }
            val json = runCatching { parseJsonObject(body) }.getOrNull()
            if (httpCode == 410) {
                val err = json?.optString("error", "").orEmpty()
                return@withContext if (err == "share_expired") {
                    logEvent("PORTAL_SHARE_EXPIRED", "share code expired: $code")
                    PortalShareLookupResult.Expired("该分享码已超过有效期，请联系作者重新分享")
                } else {
                    val maxDl = json?.optInt("shareMaxDownloads", 0) ?: 0
                    val msg = if (maxDl > 0) "该分享码已达到最大下载次数上限（$maxDl 次）" else "该分享码下载次数已用尽"
                    logEvent("PORTAL_SHARE_LIMIT", "share code limit reached: $code")
                    PortalShareLookupResult.LimitReached(msg)
                }
            }
            if (httpCode !in 200..299 || json == null || !json.optBoolean("ok", false)) {
                val msg = extractErrorMessage(body) ?: "HTTP $httpCode"
                logEvent("PORTAL_SHARE_ERR", "lookupShareCode($code) failed: $msg")
                return@withContext PortalShareLookupResult.Failed("查询分享码失败：$msg")
            }
            val shareCode = json.optString("shareCode", code).trim().uppercase().ifEmpty { code }
            val rawDownload = json.optString("downloadUrl", "").trim()
                .ifEmpty { "/s/$shareCode/download" }
            val rawShareUrl = json.optString("shareUrl", "").trim()
                .ifEmpty { "/s/$shareCode" }
            val remaining = json.optIntOrNull("remainingDownloads")
            val item = PortalShareItem(
                kind = json.optString("kind", "script").ifBlank { "script" },
                shareCode = shareCode,
                shareStatus = json.optString("shareStatus", "active").ifBlank { "active" },
                shareExpiresAt = json.optLong("shareExpiresAt", 0L).coerceAtLeast(0L),
                shareMaxDownloads = json.optInt("shareMaxDownloads", 0).coerceAtLeast(0),
                shareDownloads = json.optInt("shareDownloads", 0).coerceAtLeast(0),
                remainingDownloads = remaining,
                id = json.optLong("id", 0L).coerceAtLeast(0L),
                slug = json.optString("slug", "").trim().takeIf { it.isNotEmpty() },
                name = json.optString("name", shareCode).trim().ifEmpty { shareCode },
                version = json.optString("version", "1.0.0").ifBlank { "1.0.0" },
                category = json.optString("category", "").trim(),
                description = json.optString("description", "").trim(),
                author = json.optString("author", "匿名").ifBlank { "匿名" },
                sha256 = json.optString("sha256", "").trim().lowercase(),
                sizeBytes = json.optLong("sizeBytes", 0L).coerceAtLeast(0L),
                downloads = json.optLong("downloads", 0L).coerceAtLeast(0L),
                downloadUrl = resolveAbsoluteUrl(base, rawDownload),
                shareUrl = resolveAbsoluteUrl(base, rawShareUrl),
                updatedAt = json.optLong("updatedAt", 0L).coerceAtLeast(0L),
            )
            logEvent("PORTAL_SHARE_HIT", "resolved share code=$shareCode kind=${item.kind} name=${item.name}")
            PortalShareLookupResult.Found(item)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Timber.w(t, "PortalRepository.lookupShareCode(%s) failed", code)
            logEvent("PORTAL_SHARE_ERR", "lookupShareCode($code) exception: ${t.message ?: t.javaClass.simpleName}")
            PortalShareLookupResult.Failed("查询分享码异常：${t.message ?: "网络请求失败"}")
        }
    }

    /**
     * 流式有界下载资源文件并可选校验 SHA-256；发生网络错误、超限、校验失败或协程取消时自动删除不完整文件。
     */
    suspend fun downloadVerifiedToFile(
        url: String,
        destFile: File,
        expectedSha256: String? = null,
        maxBytes: Long = MAX_DOWNLOAD_BYTES,
    ): Result<File> = withContext(Dispatchers.IO) {
        if (url.any { it.code < 0x20 || it.code == 0x7F }) {
            return@withContext Result.failure(IllegalArgumentException("下载链接包含非法控制字符"))
        }
        val cleanUrl = url.trim()
        if (!cleanUrl.startsWith("http://", ignoreCase = true) && !cleanUrl.startsWith("https://", ignoreCase = true)) {
            return@withContext Result.failure(IllegalArgumentException("仅支持 HTTP/HTTPS 下载链接"))
        }
        val safeCap = maxBytes.coerceAtLeast(1024L)
        val parentDir = destFile.parentFile
        parentDir?.mkdirs()
        val tempFile = File(parentDir ?: File("."), "${destFile.name}.${System.nanoTime()}.tmp")
        try {
            val conn = openConnectionWithRedirects(cleanUrl)
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    val errText = runCatching { readBoundedUtf8(conn.errorStream, MAX_ERROR_BYTES) }.getOrDefault("")
                    val msg = extractErrorMessage(errText) ?: "HTTP $code"
                    return@withContext Result.failure(IOException("下载失败（$msg）"))
                }
                val contentLen = conn.contentLengthLong
                if (contentLen > safeCap) {
                    return@withContext Result.failure(IOException("文件大小超过允许上限（${safeCap / (1024 * 1024)} MB）"))
                }
                val digest = MessageDigest.getInstance("SHA-256")
                var total = 0L
                val buf = ByteArray(16 * 1024)
                conn.inputStream.use { input ->
                    FileOutputStream(tempFile).use { out ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val n = input.read(buf)
                            if (n < 0) break
                            total += n
                            if (total > safeCap) {
                                throw IOException("下载内容超过允许上限（${safeCap / (1024 * 1024)} MB）")
                            }
                            out.write(buf, 0, n)
                            digest.update(buf, 0, n)
                        }
                    }
                }
                if (total <= 0L) {
                    tempFile.delete()
                    return@withContext Result.failure(IOException("下载的文件为空"))
                }
                val expected = expectedSha256?.trim()?.lowercase().orEmpty()
                if (expected.length == 64 && expected.all { it in '0'..'9' || it in 'a'..'f' }) {
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    if (actual != expected) {
                        tempFile.delete()
                        logEvent("PORTAL_SHA_MISMATCH", "sha256 mismatch for $cleanUrl expected=$expected actual=$actual")
                        return@withContext Result.failure(SecurityException("文件 SHA-256 校验未通过，已中止导入"))
                    }
                }
                if (destFile.exists() && !destFile.delete()) {
                    throw IOException("无法替换目标文件：${destFile.name}")
                }
                if (!tempFile.renameTo(destFile)) {
                    tempFile.copyTo(destFile, overwrite = true)
                    tempFile.delete()
                }
                logEvent("PORTAL_DOWNLOAD_OK", "downloaded $total bytes from $cleanUrl")
                Result.success(destFile)
            } finally {
                conn.disconnect()
            }
        } catch (ce: CancellationException) {
            tempFile.delete()
            throw ce
        } catch (t: Throwable) {
            tempFile.delete()
            Timber.w(t, "PortalRepository.downloadVerifiedToFile failed for %s", cleanUrl)
            logEvent("PORTAL_DOWNLOAD_ERR", "download failed for $cleanUrl: ${t.message ?: t.javaClass.simpleName}")
            Result.failure(t)
        }
    }

    private suspend fun httpGetUtf8(url: String, maxBytes: Int): Pair<Int, String> {
        val safeMax = maxBytes.coerceAtLeast(1)
        val conn = openConnectionWithRedirects(url)
        try {
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            if (stream == null) return code to ""
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8 * 1024)
            var total = 0
            stream.use { input ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buf)
                    if (n < 0) break
                    val remaining = safeMax - total
                    if (remaining <= 0) break
                    val toWrite = minOf(n, remaining)
                    out.write(buf, 0, toWrite)
                    total += toWrite
                }
            }
            return code to out.toString(Charsets.UTF_8.name())
        } finally {
            conn.disconnect()
        }
    }

    private fun readBoundedUtf8(stream: java.io.InputStream?, maxBytes: Int): String {
        if (stream == null) return ""
        val safeMax = maxBytes.coerceAtLeast(1)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(minOf(4096, safeMax))
        var total = 0
        stream.use { input ->
            while (total < safeMax) {
                val toRead = minOf(buf.size, safeMax - total)
                val n = input.read(buf, 0, toRead)
                if (n < 0) break
                out.write(buf, 0, n)
                total += n
            }
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun openConnectionWithRedirects(initialUrl: String): HttpURLConnection {
        if (initialUrl.any { it.code < 0x20 || it.code == 0x7F }) {
            throw IOException("请求地址包含非法控制字符")
        }
        val safeConnectMs = connectTimeoutMs.coerceIn(1_000, 120_000)
        val safeReadMs = readTimeoutMs.coerceIn(1_000, 120_000)
        var current = initialUrl
        var redirects = 0
        while (redirects <= MAX_REDIRECTS) {
            val conn = (URL(current).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = safeConnectMs
                readTimeout = safeReadMs
                requestMethod = "GET"
                setRequestProperty("Accept", "application/json, */*")
                setRequestProperty("User-Agent", USER_AGENT)
            }
            val code = conn.responseCode
            if (code in setOf(301, 302, 303, 307, 308)) {
                val rawLoc = conn.getHeaderField("Location").orEmpty()
                conn.disconnect()
                if (rawLoc.any { it.code < 0x20 || it.code == 0x7F }) {
                    throw IOException("重定向 Location 包含非法控制字符")
                }
                val loc = rawLoc.trim()
                if (loc.isEmpty()) throw IOException("重定向缺少 Location 头")
                current = URI(current).resolve(loc).toString()
                if (!current.startsWith("http://", ignoreCase = true) && !current.startsWith("https://", ignoreCase = true)) {
                    throw IOException("不允许重定向至非 HTTP/HTTPS 协议")
                }
                redirects++
                continue
            }
            return conn
        }
        throw IOException("重定向次数过多")
    }

    private fun extractErrorMessage(body: String): String? {
        if (body.isBlank()) return null
        return runCatching {
            val obj = parseJsonObject(body)
            obj.optString("message", "").trim().ifEmpty {
                obj.optString("error", "").trim()
            }.takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    private fun logEvent(tag: String, message: String) {
        runCatching {
            logStore?.appendSystem(PORTAL_LOG_ID, tag, message)
        }.onFailure { Timber.w(it, "PortalRepository logEvent failed") }
    }

    private fun parseJsonObject(body: String): JsonObject =
        PORTAL_JSON.parseToJsonElement(body).jsonObject

    private fun JsonObject.optString(key: String, default: String = ""): String {
        val el = this[key] ?: return default
        if (el is JsonNull) return default
        return (el as? JsonPrimitive)?.contentOrNull ?: default
    }

    private fun JsonObject.optLong(key: String, default: Long = 0L): Long {
        val el = this[key] ?: return default
        if (el is JsonNull) return default
        return (el as? JsonPrimitive)?.longOrNull ?: default
    }

    private fun JsonObject.optInt(key: String, default: Int = 0): Int {
        val el = this[key] ?: return default
        if (el is JsonNull) return default
        return (el as? JsonPrimitive)?.intOrNull ?: default
    }

    private fun JsonObject.optIntOrNull(key: String): Int? {
        val el = this[key] ?: return null
        if (el is JsonNull) return null
        return (el as? JsonPrimitive)?.intOrNull
    }

    private fun JsonObject.optBoolean(key: String, default: Boolean = false): Boolean {
        val el = this[key] ?: return default
        if (el is JsonNull) return default
        return (el as? JsonPrimitive)?.booleanOrNull ?: default
    }

    private fun JsonObject.optArray(key: String): JsonArray? =
        this[key] as? JsonArray

    companion object {
        private val PORTAL_JSON = Json { ignoreUnknownKeys = true; isLenient = true }
        const val DEFAULT_PORTAL_BASE_URL = "https://hwsawf.asia"
        const val PORTAL_LOG_ID = "_system_portal"
        const val MAX_JSON_BYTES = 2 * 1024 * 1024
        const val MAX_ERROR_BYTES = 4 * 1024
        const val MAX_DOWNLOAD_BYTES = 100L * 1024L * 1024L
        private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        private const val DEFAULT_READ_TIMEOUT_MS = 20_000
        private const val MAX_REDIRECTS = 5
        private const val USER_AGENT = "MoonClicker-Android/PortalClient"

        private val SHARE_CODE_REGEX = Regex("^[A-Z0-9_-]{3,32}$")
        private val SHARE_PATH_REGEX = Regex("(?:/api/v1/share/|/s/)([A-Za-z0-9_-]{3,32})(?:/download)?(?:[?#].*)?$", RegexOption.IGNORE_CASE)
        private val SHARE_QUERY_REGEX = Regex("[?&]code=([A-Za-z0-9_-]{3,32})(?:[&#].*)?$", RegexOption.IGNORE_CASE)

        /** 规范化资源站根地址（自动补全 https://、去掉尾斜杠、拦截控制字符与非 http(s) 协议）。 */
        fun normalizeBaseUrl(raw: String?): String {
            if (raw == null || raw.any { it.code < 0x20 || it.code == 0x7F }) return DEFAULT_PORTAL_BASE_URL
            val trimmed = raw.trim().trimEnd('/')
            if (trimmed.isEmpty() || trimmed.any { it.isWhitespace() }) return DEFAULT_PORTAL_BASE_URL
            val withScheme = when {
                trimmed.startsWith("https://", ignoreCase = true) -> trimmed
                trimmed.startsWith("http://", ignoreCase = true) -> trimmed
                trimmed.contains("://") -> return DEFAULT_PORTAL_BASE_URL
                else -> "https://$trimmed"
            }
            val parsed = runCatching { URI(withScheme) }.getOrNull() ?: return DEFAULT_PORTAL_BASE_URL
            val scheme = parsed.scheme?.lowercase() ?: return DEFAULT_PORTAL_BASE_URL
            val host = parsed.host?.takeIf { it.isNotBlank() } ?: return DEFAULT_PORTAL_BASE_URL
            if (scheme != "http" && scheme != "https") return DEFAULT_PORTAL_BASE_URL
            val portSuffix = if (parsed.port > 0) ":${parsed.port}" else ""
            val pathSuffix = parsed.rawPath?.trimEnd('/').orEmpty()
            return "$scheme://$host$portSuffix$pathSuffix"
        }

        /**
         * 从纯编号或分享链接中提取规范化的大写分享码。
         * 支持：`AB12CD34`、`https://hwsawf.asia/s/AB12CD34`、`https://hwsawf.asia/s/AB12CD34/download`、`https://hwsawf.asia/share?code=AB12CD34`。
         */
        fun extractShareCode(raw: String?): String? {
            if (raw == null || raw.any { it.code < 0x20 || it.code == 0x7F }) return null
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return null
            val direct = trimmed.uppercase()
            if (SHARE_CODE_REGEX.matches(direct)) return direct
            SHARE_PATH_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.uppercase()?.let { matched ->
                if (SHARE_CODE_REGEX.matches(matched)) return matched
            }
            SHARE_QUERY_REGEX.find(trimmed)?.groupValues?.getOrNull(1)?.uppercase()?.let { matched ->
                if (SHARE_CODE_REGEX.matches(matched)) return matched
            }
            return null
        }

        internal fun resolveAbsoluteUrl(baseUrl: String, rawUrl: String): String {
            val normalizedBase = normalizeBaseUrl(baseUrl)
            if (rawUrl.any { it.code < 0x20 || it.code == 0x7F }) return normalizedBase
            val clean = rawUrl.trim()
            if (clean.isEmpty()) return normalizedBase
            if (clean.startsWith("http://", ignoreCase = true) || clean.startsWith("https://", ignoreCase = true)) {
                return clean
            }
            if (clean.contains("://") || clean.startsWith("javascript:", ignoreCase = true) || clean.startsWith("file:", ignoreCase = true)) {
                return normalizedBase
            }
            return if (clean.startsWith("/")) "$normalizedBase$clean" else "$normalizedBase/$clean"
        }

        private fun encodeQuery(value: String): String =
            URLEncoder.encode(value, Charsets.UTF_8.name())
    }
}
