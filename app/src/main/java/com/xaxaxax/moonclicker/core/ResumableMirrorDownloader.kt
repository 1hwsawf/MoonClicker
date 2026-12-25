package com.xaxaxax.moonclicker.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URI
import java.net.URL
import java.security.MessageDigest

/**
 * 断点续传临时元数据，与 `.part` 同目录持久化，用于跨重试与跨镜像校验总长度/ETag。
 */
@Serializable
data class PartialDownloadMeta(
    val url: String = "",
    val totalBytes: Long = 0L,
    val etag: String? = null,
    val lastModified: String? = null,
    val updatedAtMs: Long = 0L,
)

/** 解析后的 HTTP `Content-Range` 头信息。 */
data class ParsedContentRange(
    val start: Long?,
    val end: Long?,
    val total: Long?,
)

/** 下载进度回调快照（含当前镜像索引、域名与续传起始偏移）。 */
data class MirrorDownloadProgress(
    val bytes: Long,
    val total: Long,
    val mirrorIndex: Int,
    val mirrorCount: Int,
    val mirrorHost: String,
    val resumedFromBytes: Long,
)

/** 单次镜像尝试记录，便于诊断日志与单测断言。 */
data class MirrorAttemptRecord(
    val url: String,
    val host: String,
    val resumedFromBytes: Long,
    val httpCode: Int? = null,
    val error: String? = null,
)

/** 多镜像断点续传完成后的结果。 */
data class ResumableDownloadResult(
    val partFile: File,
    val sha256: String,
    val sizeBytes: Long,
    val sourceUrl: String,
    val resumedFromBytes: Long,
    val attempts: List<MirrorAttemptRecord>,
)

/** SHA-256 完整性校验不匹配异常。 */
class Sha256MismatchException(
    val expected: String,
    val actual: String,
) : IllegalStateException(
    "SHA256 校验不匹配（期望 ${expected.take(12)}…，实际 ${actual.take(12)}…）"
)

/**
 * 通用多镜像故障转移 + HTTP Range 断点续传 + SHA-256 完整性校验下载引擎（纯 JVM，无 Android 依赖）。
 *
 * 关键保证：
 * 1. 多镜像自动回退：前序镜像 4xx/5xx/断连时，保留已写入的有效 `.part` 与 `.meta.json`，下一镜像自动续传。
 * 2. 严格响应码处理：`206` 追加写入并校验 `Content-Range` 起始与总长（缺失起始偏移时安全重置重下）；`200` 自动回退从 0 覆写；
 *    `416` 时若偏移已等于服务端总长直接完成，否则清空旧 `.part` 并从 0 重试一次。
 * 3. 安全与资源边界：强制校验 http/https 协议与请求头防 CRLF 注入，强制 [maxDownloadBytes] 体积上限（超限即中止并清理损坏分片），
 *    `.meta.json` 采用 `.tmp` 原子替换并提供对称 [cleanupOrphanTemps]。
 * 4. SHA-256 强校验：若提供 `expectedSha256`，校验不通过时立即销毁损坏 `.part` 与元数据并切换下一镜像，
 *    绝不覆盖既有有效目标文件。
 */
class ResumableMirrorDownloader(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 60_000,
    private val userAgent: String = DEFAULT_USER_AGENT,
    private val maxDownloadBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
    }

    suspend fun download(
        candidateUrls: List<String>,
        partFile: File,
        expectedSha256: String? = null,
        onProgress: (MirrorDownloadProgress) -> Unit = {},
    ): ResumableDownloadResult {
        val urls = candidateUrls.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        require(urls.isNotEmpty()) { "候选下载地址列表不能为空" }

        val normalizedExpected = if (expectedSha256.isNullOrBlank()) {
            null
        } else {
            normalizeSha256(expectedSha256)
                ?: throw IllegalArgumentException("无效的 SHA-256 校验值：需为 64 位十六进制字符")
        }

        partFile.parentFile?.mkdirs()
        val attempts = mutableListOf<MirrorAttemptRecord>()
        var lastError: Throwable? = null

        for ((idx, url) in urls.withIndex()) {
            currentCoroutineContext().ensureActive()
            val mirrorIndex = idx + 1
            val host = extractHost(url)
            val initialOffset = existingPartialBytes(partFile)
            try {
                val transfer = downloadFromSingleMirror(
                    url = url,
                    host = host,
                    mirrorIndex = mirrorIndex,
                    mirrorCount = urls.size,
                    partFile = partFile,
                    allowResetRetry = true,
                    onProgress = onProgress,
                )
                val actualSha256 = computeSha256(partFile)
                if (normalizedExpected != null && !actualSha256.equals(normalizedExpected, ignoreCase = true)) {
                    // 校验不通过说明 .part 本身损坏或来源错误，必须清理后再切换下一镜像
                    clearPartial(partFile)
                    throw Sha256MismatchException(normalizedExpected, actualSha256)
                }
                attempts += MirrorAttemptRecord(
                    url = url,
                    host = host,
                    resumedFromBytes = transfer.resumedFromBytes,
                    httpCode = transfer.httpCode,
                )
                metaFileFor(partFile).delete()
                metaTmpFileFor(partFile).delete()
                return ResumableDownloadResult(
                    partFile = partFile,
                    sha256 = actualSha256,
                    sizeBytes = partFile.length(),
                    sourceUrl = url,
                    resumedFromBytes = transfer.resumedFromBytes,
                    attempts = attempts.toList(),
                )
            } catch (e: CancellationException) {
                // 主动取消时保留 .part 与 .meta.json，支持下次一键断点续传
                throw e
            } catch (t: Throwable) {
                lastError = t
                val code = (t as? HttpStatusException)?.statusCode
                attempts += MirrorAttemptRecord(
                    url = url,
                    host = host,
                    resumedFromBytes = initialOffset,
                    httpCode = code,
                    error = t.message ?: t.javaClass.simpleName,
                )
            }
        }

        throw (lastError ?: IllegalStateException("所有镜像源均不可达（已尝试 ${urls.size} 条线路）"))
    }

    private data class SingleTransferResult(
        val httpCode: Int,
        val resumedFromBytes: Long,
        val totalBytes: Long,
    )

    private class HttpStatusException(val statusCode: Int) : IOException("HTTP $statusCode")

    private suspend fun downloadFromSingleMirror(
        url: String,
        host: String,
        mirrorIndex: Int,
        mirrorCount: Int,
        partFile: File,
        allowResetRetry: Boolean,
        onProgress: (MirrorDownloadProgress) -> Unit,
    ): SingleTransferResult {
        if (!DownloadMirrorResolver.isValidHttpUrl(url)) {
            throw IllegalArgumentException("仅支持合法的 http/https 下载地址: $url")
        }
        val sizeCap = maxDownloadBytes.coerceAtLeast(1L)
        val existingMeta = readMeta(partFile)
        var existingOffset = existingPartialBytes(partFile)
        if (existingOffset > sizeCap) {
            clearPartial(partFile)
            existingOffset = 0L
        }

        val conn = openConnection(url, existingOffset, existingMeta)
        try {
            val code = conn.responseCode
            when (code) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    val range = parseContentRange(conn.getHeaderField("Content-Range"))
                    if (existingOffset <= 0L) {
                        throw IOException("未请求 Range 却收到 HTTP 206")
                    }
                    if (range?.start == null || range.start != existingOffset) {
                        clearPartial(partFile)
                        if (allowResetRetry) {
                            return downloadFromSingleMirror(
                                url, host, mirrorIndex, mirrorCount, partFile,
                                allowResetRetry = false, onProgress = onProgress,
                            )
                        }
                        throw IOException("Content-Range 起始偏移异常：期望 $existingOffset 实际 ${range?.start}")
                    }
                    val remoteTotal = range.total
                        ?: conn.contentLengthLong.takeIf { it > 0L }?.let { existingOffset + it }
                        ?: existingMeta?.totalBytes
                        ?: 0L
                    if (remoteTotal > sizeCap) {
                        clearPartial(partFile)
                        throw IOException("远端文件大小 $remoteTotal 超过安全上限 $sizeCap 字节")
                    }
                    if (existingMeta != null && existingMeta.totalBytes > 0L &&
                        remoteTotal > 0L && remoteTotal != existingMeta.totalBytes
                    ) {
                        // 跨镜像发现远端总长度与本地 .part 不一致，丢弃旧分片重下
                        clearPartial(partFile)
                        if (allowResetRetry) {
                            return downloadFromSingleMirror(
                                url, host, mirrorIndex, mirrorCount, partFile,
                                allowResetRetry = false, onProgress = onProgress,
                            )
                        }
                        throw IOException("远端总大小变更（本地 ${existingMeta.totalBytes} != 远端 $remoteTotal）")
                    }
                    writeMeta(
                        partFile,
                        PartialDownloadMeta(
                            url = url,
                            totalBytes = remoteTotal,
                            etag = conn.getHeaderField("ETag") ?: existingMeta?.etag,
                            lastModified = conn.getHeaderField("Last-Modified") ?: existingMeta?.lastModified,
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    streamToFile(
                        conn = conn,
                        partFile = partFile,
                        append = true,
                        startOffset = existingOffset,
                        totalBytes = remoteTotal,
                        sizeCap = sizeCap,
                        mirrorIndex = mirrorIndex,
                        mirrorCount = mirrorCount,
                        mirrorHost = host,
                        onProgress = onProgress,
                    )
                    return SingleTransferResult(code, existingOffset, remoteTotal)
                }

                HttpURLConnection.HTTP_OK -> {
                    val total = conn.contentLengthLong.coerceAtLeast(0L)
                    if (total > sizeCap) {
                        clearPartial(partFile)
                        throw IOException("远端文件大小 $total 超过安全上限 $sizeCap 字节")
                    }
                    writeMeta(
                        partFile,
                        PartialDownloadMeta(
                            url = url,
                            totalBytes = total,
                            etag = conn.getHeaderField("ETag"),
                            lastModified = conn.getHeaderField("Last-Modified"),
                            updatedAtMs = System.currentTimeMillis(),
                        ),
                    )
                    streamToFile(
                        conn = conn,
                        partFile = partFile,
                        append = false,
                        startOffset = 0L,
                        totalBytes = total,
                        sizeCap = sizeCap,
                        mirrorIndex = mirrorIndex,
                        mirrorCount = mirrorCount,
                        mirrorHost = host,
                        onProgress = onProgress,
                    )
                    return SingleTransferResult(code, 0L, total)
                }

                416 -> {
                    val range = parseContentRange(conn.getHeaderField("Content-Range"))
                    val remoteTotal = range?.total ?: 0L
                    if (remoteTotal > 0L && remoteTotal <= sizeCap && existingOffset == remoteTotal) {
                        onProgress(
                            MirrorDownloadProgress(
                                bytes = existingOffset,
                                total = remoteTotal,
                                mirrorIndex = mirrorIndex,
                                mirrorCount = mirrorCount,
                                mirrorHost = host,
                                resumedFromBytes = existingOffset,
                            ),
                        )
                        return SingleTransferResult(code, existingOffset, remoteTotal)
                    }
                    clearPartial(partFile)
                    if (allowResetRetry) {
                        return downloadFromSingleMirror(
                            url, host, mirrorIndex, mirrorCount, partFile,
                            allowResetRetry = false, onProgress = onProgress,
                        )
                    }
                    throw HttpStatusException(code)
                }

                else -> throw HttpStatusException(code)
            }
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun streamToFile(
        conn: HttpURLConnection,
        partFile: File,
        append: Boolean,
        startOffset: Long,
        totalBytes: Long,
        sizeCap: Long,
        mirrorIndex: Int,
        mirrorCount: Int,
        mirrorHost: String,
        onProgress: (MirrorDownloadProgress) -> Unit,
    ) {
        var downloaded = startOffset
        var lastEmitBytes = startOffset
        var lastEmitTime = 0L
        val buffer = ByteArray(64 * 1024)
        onProgress(
            MirrorDownloadProgress(
                bytes = downloaded,
                total = totalBytes,
                mirrorIndex = mirrorIndex,
                mirrorCount = mirrorCount,
                mirrorHost = mirrorHost,
                resumedFromBytes = startOffset,
            ),
        )
        var exceededCap = false
        try {
            conn.inputStream.use { input ->
                FileOutputStream(partFile, append).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        downloaded += read
                        if (downloaded > sizeCap) {
                            exceededCap = true
                            throw IOException("下载流超过安全上限 $sizeCap 字节")
                        }
                        output.write(buffer, 0, read)
                        val now = System.currentTimeMillis()
                        if (downloaded - lastEmitBytes >= 128 * 1024 || now - lastEmitTime >= 150L) {
                            lastEmitBytes = downloaded
                            lastEmitTime = now
                            onProgress(
                                MirrorDownloadProgress(
                                    bytes = downloaded,
                                    total = totalBytes,
                                    mirrorIndex = mirrorIndex,
                                    mirrorCount = mirrorCount,
                                    mirrorHost = mirrorHost,
                                    resumedFromBytes = startOffset,
                                ),
                            )
                        }
                    }
                    output.flush()
                }
            }
        } catch (t: Throwable) {
            if (exceededCap) {
                clearPartial(partFile)
            }
            throw t
        }
        onProgress(
            MirrorDownloadProgress(
                bytes = downloaded,
                total = totalBytes,
                mirrorIndex = mirrorIndex,
                mirrorCount = mirrorCount,
                mirrorHost = mirrorHost,
                resumedFromBytes = startOffset,
            ),
        )
        if (totalBytes > 0L && downloaded < totalBytes) {
            throw IOException("连接提前中断：已接收 $downloaded / $totalBytes 字节")
        }
    }

    private fun openConnection(
        urlStr: String,
        existingOffset: Long,
        existingMeta: PartialDownloadMeta?,
    ): HttpURLConnection {
        val rawConn = URL(urlStr).openConnection()
        val conn = rawConn as? HttpURLConnection
            ?: throw IllegalArgumentException("不支持的非 HTTP 连接类型: $urlStr")
        return conn.apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", sanitizeHeaderValue(userAgent) ?: DEFAULT_USER_AGENT)
            setRequestProperty("Accept", "*/*")
            if (existingOffset > 0L) {
                setRequestProperty("Range", "bytes=$existingOffset-")
                if (existingMeta != null && existingMeta.url == urlStr) {
                    val validator = sanitizeHeaderValue(existingMeta.etag)
                        ?: sanitizeHeaderValue(existingMeta.lastModified)
                    if (validator != null) {
                        setRequestProperty("If-Range", validator)
                    }
                }
            }
        }
    }

    private fun readMeta(partFile: File): PartialDownloadMeta? {
        val metaFile = metaFileFor(partFile)
        if (!metaFile.isFile) return null
        return runCatching {
            json.decodeFromString<PartialDownloadMeta>(metaFile.readText(Charsets.UTF_8))
        }.onFailure {
            Timber.w(it, "ResumableMirrorDownloader failed to parse meta: %s", metaFile.name)
        }.getOrNull()
    }

    private fun writeMeta(partFile: File, meta: PartialDownloadMeta) {
        val metaFile = metaFileFor(partFile)
        val tmpFile = metaTmpFileFor(partFile)
        runCatching {
            metaFile.parentFile?.mkdirs()
            tmpFile.writeText(json.encodeToString(meta), Charsets.UTF_8)
            if (!tmpFile.renameTo(metaFile)) {
                metaFile.writeText(tmpFile.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmpFile.delete()
            }
        }.onFailure {
            Timber.w(it, "ResumableMirrorDownloader failed to persist meta: %s", metaFile.name)
            runCatching { tmpFile.delete() }
        }
    }

    companion object {
        const val DEFAULT_USER_AGENT = "MoonClicker-XQ/1.1.59"
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 512L * 1024L * 1024L

        fun metaFileFor(partFile: File): File = File(partFile.parentFile, "${partFile.name}.meta.json")

        internal fun metaTmpFileFor(partFile: File): File = File(partFile.parentFile, "${partFile.name}.meta.json.tmp")

        fun existingPartialBytes(partFile: File): Long =
            if (partFile.isFile) partFile.length().coerceAtLeast(0L) else 0L

        fun clearPartial(partFile: File) {
            runCatching { if (partFile.exists()) partFile.delete() }
                .onFailure { Timber.w(it, "Failed to delete part file: %s", partFile.name) }
            val meta = metaFileFor(partFile)
            runCatching { if (meta.exists()) meta.delete() }
                .onFailure { Timber.w(it, "Failed to delete meta file: %s", meta.name) }
            val tmp = metaTmpFileFor(partFile)
            runCatching { if (tmp.exists()) tmp.delete() }
                .onFailure { Timber.w(it, "Failed to delete meta tmp file: %s", tmp.name) }
        }

        /** 对称清理下载目录中残留的孤儿 `.meta.json.tmp` 临时文件（不误删有效 `.part` 续传分片）。 */
        fun cleanupOrphanTemps(directory: File): Int {
            if (!directory.isDirectory) return 0
            var removed = 0
            directory.listFiles()?.forEach { f ->
                if (f.isFile && f.name.endsWith(".meta.json.tmp")) {
                    if (runCatching { f.delete() }.getOrDefault(false)) {
                        removed++
                    }
                }
            }
            return removed
        }

        internal fun sanitizeHeaderValue(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if (trimmed.any { it == '\r' || it == '\n' || it == '\u0000' }) return null
            return trimmed
        }

        fun extractHost(url: String): String {
            return runCatching { URI(url).host.orEmpty() }.getOrDefault("").ifBlank { url.take(32) }
        }

        /**
         * 规范化 SHA-256 字符串（支持 `sha256:` 前缀与大小写），不合法返回 null。
         */
        fun normalizeSha256(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val cleaned = raw.trim()
                .removePrefix("sha256:")
                .removePrefix("SHA256:")
                .trim()
                .lowercase()
            if (cleaned.length != 64) return null
            return if (cleaned.all { it in '0'..'9' || it in 'a'..'f' }) cleaned else null
        }

        /** 流式计算文件 SHA-256（64 位小写十六进制）。 */
        fun computeSha256(file: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            val buf = ByteArray(64 * 1024)
            file.inputStream().use { input ->
                while (true) {
                    val read = input.read(buf)
                    if (read <= 0) break
                    md.update(buf, 0, read)
                }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }

        /**
         * 解析 HTTP `Content-Range` 头：
         * - `bytes 100-199/200` -> `ParsedContentRange(100, 199, 200)`
         * - `bytes 100-199/*` -> `ParsedContentRange(100, 199, null)`
         * - `bytes */200` -> `ParsedContentRange(null, null, 200)`
         */
        fun parseContentRange(header: String?): ParsedContentRange? {
            if (header.isNullOrBlank()) return null
            val trimmed = header.trim()
            if (!trimmed.startsWith("bytes ", ignoreCase = true)) return null
            val spec = trimmed.substring(6).trim()
            val slashIdx = spec.indexOf('/')
            if (slashIdx <= 0) return null
            val rangePart = spec.substring(0, slashIdx).trim()
            val totalPart = spec.substring(slashIdx + 1).trim()
            val total = if (totalPart == "*") null else totalPart.toLongOrNull() ?: return null
            if (rangePart == "*") {
                return ParsedContentRange(start = null, end = null, total = total)
            }
            val dashIdx = rangePart.indexOf('-')
            if (dashIdx <= 0) return null
            val start = rangePart.substring(0, dashIdx).trim().toLongOrNull() ?: return null
            val end = rangePart.substring(dashIdx + 1).trim().toLongOrNull() ?: return null
            if (end < start) return null
            return ParsedContentRange(start = start, end = end, total = total)
        }
    }
}
