package com.xaxaxax.moonclicker.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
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
 * 2. 严格响应码处理：`206` 追加写入并校验 `Content-Range` 起始与总长；`200` 自动回退从 0 覆写；
 *    `416` 时若偏移已等于服务端总长直接完成，否则清空旧 `.part` 并从 0 重试一次。
 * 3. SHA-256 强校验：若提供 `expectedSha256`，校验不通过时立即销毁损坏 `.part` 与元数据并切换下一镜像，
 *    绝不覆盖既有有效目标文件。
 */
class ResumableMirrorDownloader(
    private val connectTimeoutMs: Int = 15_000,
    private val readTimeoutMs: Int = 60_000,
    private val userAgent: String = DEFAULT_USER_AGENT,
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
        val existingMeta = readMeta(partFile)
        val existingOffset = existingPartialBytes(partFile)

        val conn = openConnection(url, existingOffset, existingMeta)
        try {
            val code = conn.responseCode
            when (code) {
                HttpURLConnection.HTTP_PARTIAL -> {
                    val range = parseContentRange(conn.getHeaderField("Content-Range"))
                    if (existingOffset <= 0L) {
                        throw IOException("未请求 Range 却收到 HTTP 206")
                    }
                    if (range?.start != null && range.start != existingOffset) {
                        clearPartial(partFile)
                        if (allowResetRetry) {
                            return downloadFromSingleMirror(
                                url, host, mirrorIndex, mirrorCount, partFile,
                                allowResetRetry = false, onProgress = onProgress,
                            )
                        }
                        throw IOException("Content-Range 起始偏移不匹配：期望 $existingOffset 实际 ${range.start}")
                    }
                    val remoteTotal = range?.total
                        ?: conn.contentLengthLong.takeIf { it > 0L }?.let { existingOffset + it }
                        ?: existingMeta?.totalBytes
                        ?: 0L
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
                        mirrorIndex = mirrorIndex,
                        mirrorCount = mirrorCount,
                        mirrorHost = host,
                        onProgress = onProgress,
                    )
                    return SingleTransferResult(code, existingOffset, remoteTotal)
                }

                HttpURLConnection.HTTP_OK -> {
                    val total = conn.contentLengthLong.coerceAtLeast(0L)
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
                    if (remoteTotal > 0L && existingOffset == remoteTotal) {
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
        conn.inputStream.use { input ->
            FileOutputStream(partFile, append).use { output ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read <= 0) break
                    output.write(buffer, 0, read)
                    downloaded += read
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
        return (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", userAgent)
            setRequestProperty("Accept", "*/*")
            if (existingOffset > 0L) {
                setRequestProperty("Range", "bytes=$existingOffset-")
                if (existingMeta != null && existingMeta.url == urlStr) {
                    val validator = existingMeta.etag?.takeIf { it.isNotBlank() }
                        ?: existingMeta.lastModified?.takeIf { it.isNotBlank() }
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
        }.getOrNull()
    }

    private fun writeMeta(partFile: File, meta: PartialDownloadMeta) {
        val metaFile = metaFileFor(partFile)
        runCatching {
            metaFile.parentFile?.mkdirs()
            metaFile.writeText(json.encodeToString(meta), Charsets.UTF_8)
        }
    }

    companion object {
        const val DEFAULT_USER_AGENT = "MoonClicker-XQ/1.1.59"

        fun metaFileFor(partFile: File): File = File(partFile.parentFile, "${partFile.name}.meta.json")

        fun existingPartialBytes(partFile: File): Long =
            if (partFile.isFile) partFile.length().coerceAtLeast(0L) else 0L

        fun clearPartial(partFile: File) {
            runCatching { if (partFile.exists()) partFile.delete() }
            val meta = metaFileFor(partFile)
            runCatching { if (meta.exists()) meta.delete() }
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
