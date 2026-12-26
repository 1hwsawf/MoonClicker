package com.xaxaxax.moonclicker.script

import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.UUID
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 面向 Lua `crypto.*` 的常用编解码、哈希与 HMAC 签名模块（M3-14）：
 *
 * - **对称编解码**：
 *   - `base64_encode(text, urlSafe?)` / `base64_decode(b64, urlSafe?)`（支持标准 Base64 与 URL-Safe 无填充格式）
 *   - `hex_encode(text)` / `hex_decode(hex)`（支持大小写十六进制，严格校验偶数字节与合法字符）
 *   - `url_encode(text)` / `url_decode(encoded)`（严格遵循 RFC 3986 UTF-8 百分号编解码）
 * - **消息摘要哈希**：
 *   - `md5(text)`、`sha1(text)`、`sha256(text)`、`sha512(text)` 与通用 `hash(algorithm, text)`
 * - **HMAC 与恒定时间校验**：
 *   - `hmac_md5(key, data)`、`hmac_sha1(key, data)`、`hmac_sha256(key, data)`、`hmac_sha512(key, data)`
 *   - `hmac(algorithm, key, data)` 与防时序侧信道 `verify_hmac(algorithm, key, data, expectedHex)`、`constant_time_equals(a, b)`
 * - **安全随机数**：
 *   - `random_hex(byteCount)`（上限 1024 字节防 OOM）与 `uuid()`
 *
 * 纯 JVM 实现，不依赖 Android Runtime，所有异常均转为结构化 UTF-8 JSON 错误返回（不静默吞异常）。
 */
class ScriptCryptoBridge(
    private val secureRandom: SecureRandom = SecureRandom(),
    maxInputBytes: Int = DEFAULT_MAX_INPUT_BYTES,
) {
    private val effectiveMaxInputBytes: Int = maxInputBytes.coerceAtLeast(1)

    fun dispatch(
        action: String,
        arg1: String? = null,
        arg2: String? = null,
        arg3: String? = null,
        arg4: String? = null,
    ): ByteArray {
        val normalized = action.trim().lowercase(Locale.ROOT)
        return try {
            when (normalized) {
                "base64_encode", "b64_encode" -> {
                    val text = arg1 ?: return errorJson("base64_encode 缺少输入内容")
                    val bytes = validateBytes(text.toByteArray(StandardCharsets.UTF_8))
                    val urlSafe = parseBooleanFlag(arg2)
                    okString(encodeBase64(bytes, urlSafe))
                }

                "base64_decode", "b64_decode" -> {
                    val encoded = arg1 ?: return errorJson("base64_decode 缺少输入内容")
                    validateBytes(encoded.toByteArray(StandardCharsets.UTF_8))
                    val urlSafe = parseBooleanFlag(arg2)
                    val decoded = decodeBase64(encoded, urlSafe)
                    okString(String(decoded, StandardCharsets.UTF_8))
                }

                "hex_encode" -> {
                    val text = arg1 ?: return errorJson("hex_encode 缺少输入内容")
                    val bytes = validateBytes(text.toByteArray(StandardCharsets.UTF_8))
                    okString(bytesToHex(bytes))
                }

                "hex_decode" -> {
                    val hex = arg1 ?: return errorJson("hex_decode 缺少十六进制输入")
                    validateBytes(hex.toByteArray(StandardCharsets.UTF_8))
                    val decoded = hexToBytes(hex)
                    okString(String(decoded, StandardCharsets.UTF_8))
                }

                "url_encode" -> {
                    val text = arg1 ?: return errorJson("url_encode 缺少输入内容")
                    validateBytes(text.toByteArray(StandardCharsets.UTF_8))
                    okString(urlEncodeRfc3986(text))
                }

                "url_decode" -> {
                    val encoded = arg1 ?: return errorJson("url_decode 缺少输入内容")
                    validateBytes(encoded.toByteArray(StandardCharsets.UTF_8))
                    okString(urlDecodeRfc3986(encoded))
                }

                "md5" -> hashResponse("MD5", arg1)
                "sha1", "sha-1" -> hashResponse("SHA-1", arg1)
                "sha256", "sha-256" -> hashResponse("SHA-256", arg1)
                "sha512", "sha-512" -> hashResponse("SHA-512", arg1)

                "hash" -> {
                    val alg = resolveDigestAlgorithm(arg1)
                        ?: return errorJson("不支持的哈希算法：${arg1.orEmpty()}（支持 MD5/SHA1/SHA256/SHA512）")
                    hashResponse(alg, arg2)
                }

                "hmac_md5" -> hmacResponse("HmacMD5", arg1, arg2)
                "hmac_sha1" -> hmacResponse("HmacSHA1", arg1, arg2)
                "hmac_sha256" -> hmacResponse("HmacSHA256", arg1, arg2)
                "hmac_sha512" -> hmacResponse("HmacSHA512", arg1, arg2)

                "hmac" -> {
                    val alg = resolveHmacAlgorithm(arg1)
                        ?: return errorJson("不支持的 HMAC 算法：${arg1.orEmpty()}（支持 MD5/SHA1/SHA256/SHA512）")
                    hmacResponse(alg, arg2, arg3)
                }

                "verify_hmac" -> {
                    val alg = resolveHmacAlgorithm(arg1)
                        ?: return errorJson("不支持的 HMAC 算法：${arg1.orEmpty()}")
                    val key = arg2 ?: return errorJson("verify_hmac 缺少 key")
                    val data = arg3 ?: return errorJson("verify_hmac 缺少 data")
                    val expectedHex = arg4?.trim()?.lowercase(Locale.ROOT)
                        ?: return errorJson("verify_hmac 缺少 expectedHex")
                    val keyBytes = validateBytes(key.toByteArray(StandardCharsets.UTF_8))
                    val dataBytes = validateBytes(data.toByteArray(StandardCharsets.UTF_8))
                    val expectedBytes = validateBytes(expectedHex.toByteArray(StandardCharsets.UTF_8))
                    val actual = computeHmac(alg, keyBytes, dataBytes)
                    val matched = MessageDigest.isEqual(
                        actual.toByteArray(StandardCharsets.UTF_8),
                        expectedBytes,
                    )
                    okBoolean(matched)
                }

                "constant_time_equals" -> {
                    val a = arg1 ?: return errorJson("constant_time_equals 缺少第一个参数")
                    val b = arg2 ?: return errorJson("constant_time_equals 缺少第二个参数")
                    val aBytes = validateBytes(a.toByteArray(StandardCharsets.UTF_8))
                    val bBytes = validateBytes(b.toByteArray(StandardCharsets.UTF_8))
                    val matched = MessageDigest.isEqual(aBytes, bBytes)
                    okBoolean(matched)
                }

                "random_hex" -> {
                    val count = arg1?.trim()?.toIntOrNull() ?: 16
                    if (count < 1 || count > MAX_RANDOM_BYTES) {
                        return errorJson("random_hex 字节数必须在 1..$MAX_RANDOM_BYTES 之间")
                    }
                    val buf = ByteArray(count)
                    secureRandom.nextBytes(buf)
                    okString(bytesToHex(buf))
                }

                "uuid" -> okString(UUID.randomUUID().toString())

                else -> errorJson("未知的 crypto 操作：$action")
            }
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "crypto.$normalized invalid argument")
            errorJson(e.message ?: "参数非法")
        } catch (e: Exception) {
            Timber.w(e, "crypto.$normalized failed")
            errorJson("crypto.$normalized 执行失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun hashResponse(jcaAlgorithm: String, input: String?): ByteArray {
        val text = input ?: return errorJson("$jcaAlgorithm 缺少输入内容")
        val bytes = validateBytes(text.toByteArray(StandardCharsets.UTF_8))
        val digest = MessageDigest.getInstance(jcaAlgorithm).digest(bytes)
        return okString(bytesToHex(digest))
    }

    private fun hmacResponse(jcaAlgorithm: String, key: String?, data: String?): ByteArray {
        val k = key ?: return errorJson("$jcaAlgorithm 缺少 key")
        val d = data ?: return errorJson("$jcaAlgorithm 缺少 data")
        val keyBytes = validateBytes(k.toByteArray(StandardCharsets.UTF_8))
        val dataBytes = validateBytes(d.toByteArray(StandardCharsets.UTF_8))
        return okString(computeHmac(jcaAlgorithm, keyBytes, dataBytes))
    }

    private fun computeHmac(jcaAlgorithm: String, keyBytes: ByteArray, dataBytes: ByteArray): String {
        val mac = Mac.getInstance(jcaAlgorithm)
        val effectiveKey = if (keyBytes.isEmpty()) ByteArray(1) else keyBytes
        mac.init(SecretKeySpec(effectiveKey, jcaAlgorithm))
        return bytesToHex(mac.doFinal(dataBytes))
    }

    private fun validateBytes(bytes: ByteArray): ByteArray {
        if (bytes.size > effectiveMaxInputBytes) {
            throw IllegalArgumentException("输入数据超过上限（${bytes.size} > $effectiveMaxInputBytes 字节）")
        }
        return bytes
    }

    private fun okString(value: String): ByteArray =
        "{\"ok\":true,\"value\":${escapeJson(value)}}".toByteArray(StandardCharsets.UTF_8)

    private fun okBoolean(value: Boolean): ByteArray =
        "{\"ok\":true,\"value\":$value}".toByteArray(StandardCharsets.UTF_8)

    private fun errorJson(message: String): ByteArray =
        "{\"ok\":false,\"error\":${escapeJson(message)}}".toByteArray(StandardCharsets.UTF_8)

    companion object {
        const val DEFAULT_MAX_INPUT_BYTES: Int = 16 * 1024 * 1024
        const val MAX_RANDOM_BYTES: Int = 1024

        private const val B64_STD = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        private const val B64_URL = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_"
        private val HEX_CHARS = "0123456789abcdef".toCharArray()

        internal fun resolveDigestAlgorithm(raw: String?): String? =
            when (raw?.trim()?.uppercase(Locale.ROOT)?.replace("_", "")?.replace("-", "")) {
                "MD5" -> "MD5"
                "SHA1" -> "SHA-1"
                "SHA256" -> "SHA-256"
                "SHA512" -> "SHA-512"
                else -> null
            }

        internal fun resolveHmacAlgorithm(raw: String?): String? =
            when (raw?.trim()?.uppercase(Locale.ROOT)?.replace("_", "")?.replace("-", "")) {
                "MD5", "HMACMD5" -> "HmacMD5"
                "SHA1", "HMACSHA1" -> "HmacSHA1"
                "SHA256", "HMACSHA256" -> "HmacSHA256"
                "SHA512", "HMACSHA512" -> "HmacSHA512"
                else -> null
            }

        internal fun parseBooleanFlag(raw: String?): Boolean {
            if (raw.isNullOrBlank()) return false
            return when (raw.trim().lowercase(Locale.ROOT)) {
                "1", "true", "yes", "urlsafe", "url_safe" -> true
                else -> false
            }
        }

        internal fun encodeBase64(data: ByteArray, urlSafe: Boolean = false): String {
            if (data.isEmpty()) return ""
            val alphabet = if (urlSafe) B64_URL else B64_STD
            val sb = StringBuilder(((data.size + 2) / 3) * 4)
            var i = 0
            while (i < data.size) {
                val b0 = data[i].toInt() and 0xFF
                val hasB1 = i + 1 < data.size
                val hasB2 = i + 2 < data.size
                val b1 = if (hasB1) data[i + 1].toInt() and 0xFF else 0
                val b2 = if (hasB2) data[i + 2].toInt() and 0xFF else 0

                sb.append(alphabet[(b0 ushr 2) and 0x3F])
                sb.append(alphabet[((b0 and 0x03) shl 4) or ((b1 ushr 4) and 0x0F)])
                if (hasB1) {
                    sb.append(alphabet[((b1 and 0x0F) shl 2) or ((b2 ushr 6) and 0x03)])
                } else if (!urlSafe) {
                    sb.append('=')
                }
                if (hasB2) {
                    sb.append(alphabet[b2 and 0x3F])
                } else if (!urlSafe) {
                    sb.append('=')
                }
                i += 3
            }
            return sb.toString()
        }

        internal fun decodeBase64(encoded: String, urlSafe: Boolean = false): ByteArray {
            val cleaned = StringBuilder(encoded.length)
            for (ch in encoded) {
                if (!ch.isWhitespace()) cleaned.append(ch)
            }
            if (cleaned.isEmpty()) return ByteArray(0)

            var body = cleaned.toString()
            var padCount = 0
            while (body.endsWith('=')) {
                padCount++
                body = body.dropLast(1)
            }
            if (padCount > 2 || body.contains('=')) {
                throw IllegalArgumentException("Base64 填充字符非法")
            }
            if (padCount > 0 && (body.length + padCount) % 4 != 0) {
                throw IllegalArgumentException("Base64 填充长度未按 4 字节对齐")
            }
            if (body.length % 4 == 1) {
                throw IllegalArgumentException("Base64 长度非法")
            }

            val out = ByteArrayOutputStream((body.length * 3) / 4)
            var i = 0
            while (i < body.length) {
                val c0 = decodeB64Char(body[i], urlSafe)
                val c1 = decodeB64Char(body[i + 1], urlSafe)
                val hasC2 = i + 2 < body.length
                val hasC3 = i + 3 < body.length
                val c2 = if (hasC2) decodeB64Char(body[i + 2], urlSafe) else 0
                val c3 = if (hasC3) decodeB64Char(body[i + 3], urlSafe) else 0

                out.write(((c0 shl 2) or (c1 ushr 4)) and 0xFF)
                if (hasC2) {
                    out.write((((c1 and 0x0F) shl 4) or (c2 ushr 2)) and 0xFF)
                }
                if (hasC3) {
                    out.write((((c2 and 0x03) shl 6) or c3) and 0xFF)
                }
                i += 4
            }
            return out.toByteArray()
        }

        private fun decodeB64Char(ch: Char, urlSafe: Boolean): Int = when {
            ch in 'A'..'Z' -> ch - 'A'
            ch in 'a'..'z' -> ch - 'a' + 26
            ch in '0'..'9' -> ch - '0' + 52
            ch == '+' && !urlSafe -> 62
            ch == '/' && !urlSafe -> 63
            ch == '-' && urlSafe -> 62
            ch == '_' && urlSafe -> 63
            else -> throw IllegalArgumentException("Base64 包含非法字符：'$ch'")
        }

        internal fun bytesToHex(bytes: ByteArray): String {
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xFF
                out[i * 2] = HEX_CHARS[v ushr 4]
                out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
            }
            return String(out)
        }

        internal fun hexToBytes(hex: String): ByteArray {
            val trimmed = hex.trim()
            if (trimmed.isEmpty()) return ByteArray(0)
            if (trimmed.length % 2 != 0) {
                throw IllegalArgumentException("十六进制字符串长度必须为偶数")
            }
            val out = ByteArray(trimmed.length / 2)
            for (i in out.indices) {
                val hi = Character.digit(trimmed[i * 2], 16)
                val lo = Character.digit(trimmed[i * 2 + 1], 16)
                if (hi < 0 || lo < 0) {
                    throw IllegalArgumentException("十六进制字符串包含非法字符")
                }
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        internal fun urlEncodeRfc3986(text: String): String {
            val bytes = text.toByteArray(StandardCharsets.UTF_8)
            val sb = StringBuilder(bytes.size * 2)
            for (b in bytes) {
                val v = b.toInt() and 0xFF
                val isUnreserved = (v in 'A'.code..'Z'.code) ||
                    (v in 'a'.code..'z'.code) ||
                    (v in '0'.code..'9'.code) ||
                    v == '-'.code || v == '_'.code || v == '.'.code || v == '~'.code
                if (isUnreserved) {
                    sb.append(v.toChar())
                } else {
                    sb.append('%')
                    sb.append(Character.toUpperCase(HEX_CHARS[v ushr 4]))
                    sb.append(Character.toUpperCase(HEX_CHARS[v and 0x0F]))
                }
            }
            return sb.toString()
        }

        internal fun urlDecodeRfc3986(encoded: String): String {
            val out = ByteArrayOutputStream(encoded.length)
            var i = 0
            while (i < encoded.length) {
                val ch = encoded[i]
                when {
                    ch == '%' -> {
                        if (i + 2 >= encoded.length) {
                            throw IllegalArgumentException("URL 编码不完整：尾部存在截断的 % 序列")
                        }
                        val hi = Character.digit(encoded[i + 1], 16)
                        val lo = Character.digit(encoded[i + 2], 16)
                        if (hi < 0 || lo < 0) {
                            throw IllegalArgumentException("URL 编码包含非法十六进制转义：${encoded.substring(i, i + 3)}")
                        }
                        out.write((hi shl 4) or lo)
                        i += 3
                    }
                    ch == '+' -> {
                        out.write(' '.code)
                        i++
                    }
                    else -> {
                        val utf8 = ch.toString().toByteArray(StandardCharsets.UTF_8)
                        out.write(utf8)
                        i++
                    }
                }
            }
            return String(out.toByteArray(), StandardCharsets.UTF_8)
        }

        internal fun escapeJson(value: String): String {
            val sb = StringBuilder(value.length + 2)
            sb.append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (ch.code < 0x20) {
                        sb.append(String.format(Locale.ROOT, "\\u%04x", ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
            sb.append('"')
            return sb.toString()
        }
    }
}
