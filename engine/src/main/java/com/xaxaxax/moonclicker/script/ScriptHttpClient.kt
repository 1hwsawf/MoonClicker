package com.xaxaxax.moonclicker.script

import timber.log.Timber
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL
import java.net.URLDecoder
import java.util.UUID

/**
 * M3-11 面向 Lua `http.*` 的增强型 HTTP 客户端（纯 Kotlin 零第三方依赖，JVM 单元测试与 Android 运行时一致）：
 * - 自定义连接/读取超时（`timeoutMs` + `X-MC-Connect-Timeout-Ms` / `X-MC-Read-Timeout-Ms`）
 * - Cookie 持久化罐（`<scriptDir>/.moonclicker_cookies.json`，原子落盘，支持 `X-MC-Cookie-Jar: false` 与 `X-MC-Cookie-Clear: true` 对称清理，严格校验 RFC 6265 Domain/Path 边界）
 * - 代理配置（`X-MC-Proxy: http://host:port | socks://host:port | direct`，局域网默认直连）
 * - 沙盒流式文件下载（`X-MC-Download-To: <relPath>`，唯一 `.part` 原子替换，支持字节上限、取消令牌中断与路径穿越拦截）
 * - 沙盒 `multipart/form-data` 文件上传（`X-MC-Multipart-File: field=relPath` + `X-MC-Multipart-Fields`）
 */
class ScriptHttpClient(
    private val scriptDir: File? = null,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
    maxMemoryBodyBytes: Long = DEFAULT_MAX_MEMORY_BODY_BYTES,
    maxDownloadBytes: Long = DEFAULT_MAX_DOWNLOAD_BYTES,
) {
    private val effectiveMaxMemoryBodyBytes: Long = maxMemoryBodyBytes.coerceAtLeast(1L)
    private val effectiveMaxDownloadBytes: Long = maxDownloadBytes.coerceAtLeast(1L)

    data class CookieEntry(
        val name: String,
        val value: String,
        val domain: String,
        val path: String = "/",
        val expiresAtMs: Long? = null,
        val secure: Boolean = false,
    )

    private val cookieLock = Any()
    private val cookies = ArrayList<CookieEntry>()
    private var cookiesLoaded = false

    fun execute(
        method: String,
        url: String,
        body: ByteArray? = null,
        headersJson: String? = null,
        timeoutMs: Int = 15_000,
        cancellationToken: ScriptCancellationToken? = null,
    ): String {
        if (cancellationToken?.isCancelled == true) {
            return buildJsonResponse(
                ok = false,
                status = 0,
                body = "",
                error = "script stopped",
                cancelled = true,
            )
        }

        val rawHeaders = parseFlatJsonObject(headersJson)

        // 解析并剥离内部控制指令头（不透传给远端服务器）
        val connectTimeoutOverride = popHeaderIgnoreCase(rawHeaders, HDR_CONNECT_TIMEOUT)?.toIntOrNull()
        val readTimeoutOverride = popHeaderIgnoreCase(rawHeaders, HDR_READ_TIMEOUT)?.toIntOrNull()
        val proxySpec = popHeaderIgnoreCase(rawHeaders, HDR_PROXY)
        val downloadRelPath = popHeaderIgnoreCase(rawHeaders, HDR_DOWNLOAD_TO)
        val multipartFileSpec = popHeaderIgnoreCase(rawHeaders, HDR_MULTIPART_FILE)
        val multipartFieldsSpec = popHeaderIgnoreCase(rawHeaders, HDR_MULTIPART_FIELDS)
        val useCookieJar = !popHeaderIgnoreCase(rawHeaders, HDR_COOKIE_JAR).equals("false", ignoreCase = true)
        val clearCookiesFlag = popHeaderIgnoreCase(rawHeaders, HDR_COOKIE_CLEAR).equals("true", ignoreCase = true)

        if (clearCookiesFlag) {
            clearCookies()
        }

        var conn: HttpURLConnection? = null
        var cancelReg: AutoCloseable? = null
        try {
            val parsed = URL(url)
            val scheme = parsed.protocol.lowercase()
            if (scheme != "http" && scheme != "https") {
                throw IllegalArgumentException("仅支持 http/https 协议: $url")
            }

            // 校验外部请求头不包含 CRLF 注入字符
            rawHeaders.forEach { (k, v) ->
                if (k.isBlank() || containsCrlf(k) || containsCrlf(v)) {
                    throw IllegalArgumentException("非法 HTTP 请求头（包含换行符或空键名）: $k")
                }
            }

            val downloadTarget: File? = if (!downloadRelPath.isNullOrBlank()) {
                resolveSandboxFile(downloadRelPath)
                    ?: throw SecurityException("下载路径越界或未配置脚本目录: $downloadRelPath")
            } else {
                null
            }

            val uploadSpec: Pair<String, File>? = if (!multipartFileSpec.isNullOrBlank()) {
                val eqIdx = multipartFileSpec.indexOf('=')
                val fieldName = if (eqIdx > 0) multipartFileSpec.substring(0, eqIdx).trim() else "file"
                val relPath = if (eqIdx > 0) multipartFileSpec.substring(eqIdx + 1).trim() else multipartFileSpec.trim()
                val file = resolveSandboxFile(relPath)
                    ?: throw SecurityException("上传文件路径越界或未配置脚本目录: $relPath")
                if (!file.isFile || !file.canRead()) {
                    throw IllegalArgumentException("上传文件不存在或不可读: $relPath")
                }
                fieldName to file
            } else {
                null
            }

            val proxy = resolveProxy(parsed, proxySpec)
            val opened = if (proxy != null) parsed.openConnection(proxy) else parsed.openConnection()
            conn = (opened as HttpURLConnection).apply {
                val effectiveMethod = when {
                    uploadSpec != null && method.isBlank() -> "POST"
                    method.isBlank() -> "GET"
                    else -> method.uppercase()
                }
                requestMethod = effectiveMethod
                val baseTm = timeoutMs.coerceIn(1_000, 120_000)
                connectTimeout = (connectTimeoutOverride ?: baseTm).coerceIn(500, 120_000)
                readTimeout = (readTimeoutOverride ?: baseTm).coerceIn(500, 120_000)
                instanceFollowRedirects = true
                doInput = true
            }

            val activeConn = conn
            cancelReg = cancellationToken?.register { runCatching { activeConn.disconnect() } }
            if (cancellationToken?.isCancelled == true) {
                throw InterruptedIOException("script stopped")
            }

            var hasExplicitCookie = false
            rawHeaders.forEach { (k, v) ->
                if (k.equals("Cookie", ignoreCase = true)) hasExplicitCookie = true
                conn.setRequestProperty(k, v)
            }

            if (useCookieJar && !hasExplicitCookie) {
                val cookieHeader = buildCookieHeader(parsed)
                if (cookieHeader.isNotEmpty()) {
                    conn.setRequestProperty("Cookie", cookieHeader)
                }
            }

            if (uploadSpec != null) {
                val (fieldName, file) = uploadSpec
                val boundary = "----MoonClickerBoundary${UUID.randomUUID().toString().replace("-", "")}"
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
                val extraFields = parseQueryFields(multipartFieldsSpec)
                BufferedOutputStream(conn.outputStream).use { out ->
                    extraFields.forEach { (fk, fv) ->
                        out.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
                        out.write("Content-Disposition: form-data; name=\"${escapeQuotes(fk)}\"\r\n\r\n".toByteArray(Charsets.UTF_8))
                        out.write(fv.toByteArray(Charsets.UTF_8))
                        out.write("\r\n".toByteArray(Charsets.UTF_8))
                    }
                    out.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
                    out.write(
                        "Content-Disposition: form-data; name=\"${escapeQuotes(fieldName)}\"; filename=\"${escapeQuotes(file.name)}\"\r\n"
                            .toByteArray(Charsets.UTF_8),
                    )
                    out.write("Content-Type: application/octet-stream\r\n\r\n".toByteArray(Charsets.UTF_8))
                    FileInputStream(file).use { fis ->
                        val buf = ByteArray(16 * 1024)
                        while (true) {
                            if (cancellationToken?.isCancelled == true) {
                                throw InterruptedIOException("script stopped")
                            }
                            val n = fis.read(buf)
                            if (n <= 0) break
                            out.write(buf, 0, n)
                        }
                    }
                    out.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
                    out.flush()
                }
            } else if (body != null && (conn.requestMethod == "POST" || conn.requestMethod == "PUT" || conn.requestMethod == "PATCH")) {
                conn.doOutput = true
                if (conn.getRequestProperty("Content-Type") == null) {
                    conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                }
                conn.outputStream.use { it.write(body) }
            }

            val code = conn.responseCode

            val respHeaders = LinkedHashMap<String, String>()
            conn.headerFields?.forEach { (k, values) ->
                if (k != null && values != null) {
                    respHeaders[k] = values.joinToString(", ")
                    if (useCookieJar && k.equals("Set-Cookie", ignoreCase = true)) {
                        values.forEach { setCookie -> storeSetCookie(parsed, setCookie) }
                    }
                }
            }

            val stream = if (code in 200..399) conn.inputStream else (conn.errorStream ?: conn.inputStream)
            return if (downloadTarget != null && code in 200..299 && stream != null) {
                downloadTarget.parentFile?.mkdirs()
                val partSuffix = UUID.randomUUID().toString().replace("-", "").take(8)
                val partFile = File(downloadTarget.parentFile, "${downloadTarget.name}.$partSuffix.part")
                var totalBytes = 0L
                try {
                    stream.use { input ->
                        FileOutputStream(partFile).use { fos ->
                            val buf = ByteArray(16 * 1024)
                            while (true) {
                                if (cancellationToken?.isCancelled == true) {
                                    throw InterruptedIOException("script stopped")
                                }
                                val n = input.read(buf)
                                if (n <= 0) break
                                totalBytes += n
                                if (totalBytes > effectiveMaxDownloadBytes) {
                                    throw IllegalStateException("下载文件超过安全上限 ($effectiveMaxDownloadBytes 字节)")
                                }
                                fos.write(buf, 0, n)
                            }
                        }
                    }
                    if (!partFile.renameTo(downloadTarget)) {
                        partFile.copyTo(downloadTarget, overwrite = true)
                        partFile.delete()
                    }
                } catch (t: Throwable) {
                    if (partFile.exists()) {
                        runCatching { partFile.delete() }
                    }
                    throw t
                }
                buildJsonResponse(
                    ok = true,
                    status = code,
                    body = "",
                    headers = respHeaders,
                    downloadedPath = downloadTarget.absolutePath,
                    bytesWritten = totalBytes,
                )
            } else {
                val respBody = stream?.use { readStreamBounded(it, effectiveMaxMemoryBodyBytes, cancellationToken) } ?: ""
                buildJsonResponse(
                    ok = code in 200..399,
                    status = code,
                    body = respBody,
                    headers = respHeaders,
                )
            }
        } catch (t: Throwable) {
            Timber.w(t, "ScriptHttpClient failed: %s %s", method, url)
            return buildJsonResponse(
                ok = false,
                status = 0,
                body = "",
                error = t.message ?: t.javaClass.simpleName,
                cancelled = cancellationToken?.isCancelled == true,
            )
        } finally {
            runCatching { cancelReg?.close() }
            conn?.disconnect()
        }
    }

    /** 对称清空内存与磁盘中持久化的全部 Cookie（含残留 .tmp）。 */
    fun clearCookies() {
        synchronized(cookieLock) {
            cookies.clear()
            cookiesLoaded = true
            cookieFile()?.let { f ->
                if (f.exists()) runCatching { f.delete() }
                val tmp = File(f.parentFile, "$COOKIE_FILE_NAME.tmp")
                if (tmp.exists()) runCatching { tmp.delete() }
            }
        }
    }

    /** 清理脚本目录内因中断/崩溃残留的 Cookie `.tmp` 与下载 `.part` 临时文件。 */
    fun cleanupOrphanTemps(): Int {
        val root = scriptDir ?: return 0
        if (!root.isDirectory) return 0
        var removed = 0
        val cookieTmp = File(root, "$COOKIE_FILE_NAME.tmp")
        if (cookieTmp.isFile && cookieTmp.delete()) {
            removed++
        }
        val rootCanonical = runCatching { root.canonicalPath }.getOrNull() ?: return removed
        val prefix = if (rootCanonical.endsWith(File.separator)) rootCanonical else rootCanonical + File.separator
        runCatching {
            root.walkTopDown().forEach { f ->
                if (f.isFile && f.name.endsWith(".part")) {
                    val c = runCatching { f.canonicalPath }.getOrNull()
                    if (c != null && c.startsWith(prefix) && f.delete()) {
                        removed++
                    }
                }
            }
        }.onFailure { t ->
            Timber.w(t, "ScriptHttpClient cleanupOrphanTemps failed under %s", root.absolutePath)
        }
        return removed
    }

    fun listCookies(): List<CookieEntry> = synchronized(cookieLock) {
        ensureCookiesLoadedLocked()
        pruneExpiredLocked()
        cookies.toList()
    }

    fun resolveProxy(parsed: URL, proxySpec: String?): Proxy? {
        val spec = proxySpec?.trim()
        if (!spec.isNullOrEmpty()) {
            if (spec.equals("direct", ignoreCase = true) || spec.equals("none", ignoreCase = true)) {
                return Proxy.NO_PROXY
            }
            val normalized = if ("://" in spec) spec else "http://$spec"
            val idx = normalized.indexOf("://")
            val scheme = normalized.substring(0, idx).lowercase()
            val hostPort = normalized.substring(idx + 3).substringBefore('/')
            val colon = hostPort.lastIndexOf(':')
            if (colon <= 0 || colon == hostPort.length - 1) {
                throw IllegalArgumentException("非法代理配置（需包含 host:port）: $spec")
            }
            val host = hostPort.substring(0, colon).trim()
            val port = hostPort.substring(colon + 1).toIntOrNull()
                ?: throw IllegalArgumentException("非法代理端口: $spec")
            if (host.isEmpty() || port !in 1..65535) {
                throw IllegalArgumentException("非法代理主机或端口范围: $spec")
            }
            val type = when (scheme) {
                "http", "https" -> Proxy.Type.HTTP
                "socks", "socks5" -> Proxy.Type.SOCKS
                else -> throw IllegalArgumentException("不支持的代理协议: $scheme")
            }
            return Proxy(type, InetSocketAddress(host, port))
        }

        val host = parsed.host.orEmpty().lowercase()
        val isLan = host == "localhost" ||
            host == "::1" ||
            host.startsWith("127.") ||
            host.startsWith("10.") ||
            host.startsWith("192.168.") ||
            LAN_172_REGEX.containsMatchIn(host)
        return if (isLan) Proxy.NO_PROXY else null
    }

    private fun readStreamBounded(
        input: InputStream,
        limitBytes: Long,
        cancellationToken: ScriptCancellationToken?,
    ): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0L
        while (true) {
            if (cancellationToken?.isCancelled == true) {
                throw InterruptedIOException("script stopped")
            }
            val n = input.read(buf)
            if (n <= 0) break
            total += n
            if (total > limitBytes) {
                throw IllegalStateException("响应体超过内存上限 ($limitBytes 字节)，请改用 X-MC-Download-To 流式下载")
            }
            out.write(buf, 0, n)
        }
        return out.toByteArray().decodeToString()
    }

    private fun resolveSandboxFile(relativePath: String): File? {
        val root = scriptDir ?: return null
        val trimmed = relativePath.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("/") || trimmed.startsWith("\\")) return null
        return runCatching {
            val target = File(root, trimmed)
            val rootCanonical = root.canonicalPath
            val targetCanonical = target.canonicalPath
            val prefix = if (rootCanonical.endsWith(File.separator)) rootCanonical else rootCanonical + File.separator
            if (!targetCanonical.startsWith(prefix)) null else target
        }.onFailure { t ->
            Timber.w(t, "ScriptHttpClient resolveSandboxFile failed: %s", relativePath)
        }.getOrNull()
    }

    private fun cookieFile(): File? = scriptDir?.let { File(it, COOKIE_FILE_NAME) }

    private fun ensureCookiesLoadedLocked() {
        if (cookiesLoaded) return
        cookiesLoaded = true
        val file = cookieFile() ?: return
        if (!file.isFile) return
        val length = runCatching { file.length() }.getOrDefault(0L)
        if (length > MAX_COOKIE_FILE_BYTES) {
            Timber.w("ScriptHttpClient skipped oversized cookie jar (%d bytes): %s", length, file.absolutePath)
            return
        }
        runCatching {
            val content = file.readText(Charsets.UTF_8)
            val objRegex = Regex("""\{[^{}]*\}""")
            for (m in objRegex.findAll(content)) {
                val map = parseFlatJsonObject(m.value)
                val name = map["name"].orEmpty()
                val domain = map["domain"].orEmpty()
                if (name.isEmpty() || domain.isEmpty()) continue
                cookies += CookieEntry(
                    name = name,
                    value = map["value"].orEmpty(),
                    domain = domain,
                    path = map["path"].orEmpty().ifBlank { "/" },
                    expiresAtMs = map["expires_at_ms"]?.toLongOrNull(),
                    secure = map["secure"].equals("true", ignoreCase = true),
                )
            }
        }.onFailure { t ->
            Timber.w(t, "ScriptHttpClient failed to load cookie jar: %s", file.absolutePath)
        }
    }

    private fun persistCookiesLocked() {
        val file = cookieFile() ?: return
        val tmp = File(file.parentFile, "$COOKIE_FILE_NAME.tmp")
        try {
            file.parentFile?.mkdirs()
            val serialized = buildString {
                append('[')
                cookies.forEachIndexed { idx, c ->
                    if (idx > 0) append(',')
                    append('{')
                    append("\"name\":").append(jsonString(c.name))
                    append(",\"value\":").append(jsonString(c.value))
                    append(",\"domain\":").append(jsonString(c.domain))
                    append(",\"path\":").append(jsonString(c.path))
                    if (c.expiresAtMs != null) {
                        append(",\"expires_at_ms\":").append(c.expiresAtMs)
                    }
                    append(",\"secure\":").append(c.secure)
                    append('}')
                }
                append(']')
            }
            tmp.writeText(serialized, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(serialized, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (t: Throwable) {
            if (tmp.exists()) {
                runCatching { tmp.delete() }
            }
            Timber.w(t, "ScriptHttpClient failed to persist cookie jar: %s", file.absolutePath)
        }
    }

    private fun pruneExpiredLocked() {
        val now = nowMs()
        cookies.removeAll { it.expiresAtMs != null && it.expiresAtMs <= now }
        while (cookies.size > MAX_COOKIES) {
            cookies.removeAt(0)
        }
    }

    internal fun storeSetCookie(url: URL, rawHeader: String) {
        val parts = rawHeader.split(';').map { it.trim() }.filter { it.isNotEmpty() }
        if (parts.isEmpty()) return
        val nv = parts[0]
        val eq = nv.indexOf('=')
        if (eq <= 0) return
        val name = nv.substring(0, eq).trim()
        val value = nv.substring(eq + 1).trim()
        if (name.isEmpty() || containsCrlf(name) || containsCrlf(value)) return
        val requestHost = url.host.orEmpty().lowercase()
        if (requestHost.isEmpty()) return
        var domain = requestHost
        var path = "/"
        var expiresAtMs: Long? = null
        var secure = false

        for (i in 1 until parts.size) {
            val attr = parts[i]
            val aEq = attr.indexOf('=')
            val k = if (aEq > 0) attr.substring(0, aEq).trim().lowercase() else attr.lowercase()
            val v = if (aEq > 0) attr.substring(aEq + 1).trim() else ""
            when (k) {
                "domain" -> if (v.isNotEmpty()) {
                    val candidate = v.trimStart('.').lowercase()
                    if (!isDomainAllowedForHost(requestHost, candidate)) {
                        Timber.w("ScriptHttpClient rejected cross-domain Set-Cookie: host=%s attrDomain=%s", requestHost, candidate)
                        return
                    }
                    domain = candidate
                }
                "path" -> if (v.isNotEmpty()) path = v
                "max-age" -> v.toLongOrNull()?.let { sec ->
                    val clampedSec = sec.coerceAtMost(MAX_COOKIE_AGE_SECONDS)
                    expiresAtMs = if (clampedSec <= 0L) nowMs() - 1L else nowMs() + clampedSec * 1000L
                }
                "secure" -> secure = true
            }
        }

        synchronized(cookieLock) {
            ensureCookiesLoadedLocked()
            cookies.removeAll { it.name == name && it.domain == domain && it.path == path }
            if (expiresAtMs == null || expiresAtMs > nowMs()) {
                cookies += CookieEntry(
                    name = name,
                    value = value,
                    domain = domain,
                    path = path,
                    expiresAtMs = expiresAtMs,
                    secure = secure,
                )
            }
            pruneExpiredLocked()
            persistCookiesLocked()
        }
    }

    private fun buildCookieHeader(url: URL): String {
        val host = url.host.orEmpty().lowercase()
        val reqPath = url.path.orEmpty().ifBlank { "/" }
        val isHttps = url.protocol.equals("https", ignoreCase = true)
        synchronized(cookieLock) {
            ensureCookiesLoadedLocked()
            pruneExpiredLocked()
            return cookies
                .filter { c ->
                    val domainOk = host == c.domain || host.endsWith(".${c.domain}")
                    val pathOk = isCookiePathMatch(reqPath, c.path)
                    val secureOk = !c.secure || isHttps
                    domainOk && pathOk && secureOk
                }
                .joinToString("; ") { "${it.name}=${it.value}" }
        }
    }

    internal fun isDomainAllowedForHost(requestHost: String, candidateDomain: String): Boolean {
        if (candidateDomain.isEmpty() || containsCrlf(candidateDomain)) return false
        if (requestHost == candidateDomain) return true
        // 拒绝跨站单标签顶级域（如 Domain=com）作为通配 Cookie 域
        if (!candidateDomain.contains('.')) return false
        return requestHost.endsWith(".$candidateDomain")
    }

    private fun isCookiePathMatch(requestPath: String, cookiePath: String): Boolean {
        if (cookiePath.isEmpty() || cookiePath == "/") return true
        if (requestPath == cookiePath) return true
        if (!requestPath.startsWith(cookiePath)) return false
        return cookiePath.endsWith("/") || requestPath[cookiePath.length] == '/'
    }

    private fun containsCrlf(s: String): Boolean = '\r' in s || '\n' in s

    private fun popHeaderIgnoreCase(headers: MutableMap<String, String>, name: String): String? {
        val key = headers.keys.firstOrNull { it.equals(name, ignoreCase = true) } ?: return null
        return headers.remove(key)
    }

    private fun parseQueryFields(spec: String?): List<Pair<String, String>> {
        if (spec.isNullOrBlank()) return emptyList()
        return spec.split('&').mapNotNull { pair ->
            val eq = pair.indexOf('=')
            if (eq <= 0) return@mapNotNull null
            val k = runCatching { URLDecoder.decode(pair.substring(0, eq), "UTF-8") }.getOrDefault(pair.substring(0, eq))
            val v = runCatching { URLDecoder.decode(pair.substring(eq + 1), "UTF-8") }.getOrDefault(pair.substring(eq + 1))
            k to v
        }
    }

    private fun escapeQuotes(s: String): String = s
        .replace("\r", "")
        .replace("\n", "")
        .replace("\"", "\\\"")

    private fun buildJsonResponse(
        ok: Boolean,
        status: Int,
        body: String,
        error: String? = null,
        cancelled: Boolean = false,
        headers: Map<String, String>? = null,
        downloadedPath: String? = null,
        bytesWritten: Long? = null,
    ): String = buildString {
        append('{')
        append("\"ok\":").append(ok)
        append(",\"status\":").append(status)
        append(",\"body\":").append(jsonString(body))
        if (error != null) append(",\"error\":").append(jsonString(error))
        if (cancelled) append(",\"cancelled\":true")
        if (downloadedPath != null) append(",\"downloaded_path\":").append(jsonString(downloadedPath))
        if (bytesWritten != null) append(",\"bytes_written\":").append(bytesWritten)
        if (headers != null) {
            append(",\"headers\":{")
            headers.entries.forEachIndexed { idx, (k, v) ->
                if (idx > 0) append(',')
                append(jsonString(k)).append(':').append(jsonString(v))
            }
            append('}')
        }
        append('}')
    }

    private fun parseFlatJsonObject(raw: String?): LinkedHashMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (raw.isNullOrBlank()) return map
        val pairRegex = Regex(""""((?:[^"\\]|\\.)*)"\s*:\s*(?:"((?:[^"\\]|\\.)*)"|(true|false|-?\d+(?:\.\d+)?))""")
        for (m in pairRegex.findAll(raw)) {
            val k = jsonUnescape(m.groupValues[1])
            val v = if (m.groupValues[2].isNotEmpty() || raw.substring(m.range).contains(":\"\"")) {
                jsonUnescape(m.groupValues[2])
            } else {
                m.groupValues[3]
            }
            map[k] = v
        }
        return map
    }

    private fun jsonString(s: String): String = buildString(s.length + 2) {
        append('"')
        for (ch in s) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch.code < 0x20) {
                    append("\\u").append(ch.code.toString(16).padStart(4, '0'))
                } else {
                    append(ch)
                }
            }
        }
        append('"')
    }

    private fun jsonUnescape(s: String): String {
        if ('\\' !in s) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val ch = s[i]
            if (ch == '\\' && i + 1 < s.length) {
                when (val next = s[i + 1]) {
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    '/' -> sb.append('/')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    'n' -> sb.append('\n')
                    'r' -> sb.append('\r')
                    't' -> sb.append('\t')
                    else -> sb.append(next)
                }
                i += 2
            } else {
                sb.append(ch)
                i++
            }
        }
        return sb.toString()
    }

    companion object {
        const val COOKIE_FILE_NAME = ".moonclicker_cookies.json"
        const val HDR_CONNECT_TIMEOUT = "X-MC-Connect-Timeout-Ms"
        const val HDR_READ_TIMEOUT = "X-MC-Read-Timeout-Ms"
        const val HDR_PROXY = "X-MC-Proxy"
        const val HDR_DOWNLOAD_TO = "X-MC-Download-To"
        const val HDR_MULTIPART_FILE = "X-MC-Multipart-File"
        const val HDR_MULTIPART_FIELDS = "X-MC-Multipart-Fields"
        const val HDR_COOKIE_JAR = "X-MC-Cookie-Jar"
        const val HDR_COOKIE_CLEAR = "X-MC-Cookie-Clear"
        const val DEFAULT_MAX_MEMORY_BODY_BYTES = 8L * 1024L * 1024L
        const val DEFAULT_MAX_DOWNLOAD_BYTES = 256L * 1024L * 1024L
        const val MAX_COOKIE_FILE_BYTES = 2L * 1024L * 1024L
        const val MAX_COOKIE_AGE_SECONDS = 315_360_000L // 10 年，防 Max-Age 乘 1000 溢出回绕
        const val MAX_COOKIES = 500
        private val LAN_172_REGEX = Regex("""^172\.(1[6-9]|2[0-9]|3[0-1])\.""")
    }
}
