package com.xaxaxax.moonclicker.adb

import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/**
 * 持久化 ADB 密钥材料：同时承载 TLS 客户端证书（Android 11+ 无线调试）
 * 与传统 ADB RSA 公钥（AOSP `android_pubkey` 524 字节小端结构）。
 */
data class AdbKeyMaterial(
    val keyStore: KeyStore,
    val password: CharArray,
    val privateKey: PrivateKey,
    val certificate: X509Certificate,
    val rsaPublicKey: RSAPublicKey,
    val sha256Fingerprint: String,
    val adbPublicKeyLine: String,
) {
    /** 创建用于连接本机 `adbd`（TLSv1.3 / TLSv1.2）的客户端 SSLContext。 */
    fun createClientSslContext(): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, password)
        val trustAll = arrayOf<TrustManager>(
            object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            },
        )
        val ctx = runCatching { SSLContext.getInstance("TLSv1.3") }
            .getOrElse { SSLContext.getInstance("TLS") }
        ctx.init(kmf.keyManagers, trustAll, SecureRandom())
        return ctx
    }

    /** 使用 RSA PKCS#1 v1.5（SHA-1 DigestInfo 原始签名）签署 ADB AUTH 挑战令牌。 */
    fun signAdbAuthToken(token: ByteArray): ByteArray {
        require(token.isNotEmpty() && token.size <= MAX_AUTH_TOKEN_BYTES) {
            "Invalid ADB AUTH token length: ${token.size}"
        }
        val signature = Signature.getInstance("NONEwithRSA")
        signature.initSign(privateKey)
        // AOSP adbd AUTH_SIGNATURE 固定要求对 20 字节挑战附加 SHA-1 DigestInfo 前缀
        signature.update(SHA1_DIGEST_INFO_PREFIX)
        signature.update(token)
        return signature.sign()
    }

    /** 以 NUL 结尾的 ADB 公钥字节（供无线配对 PeerInfo 与 AUTH_RSAPUBLICKEY 使用）。 */
    fun adbPublicKeyNullTerminatedBytes(): ByteArray =
        (adbPublicKeyLine + "\u0000").toByteArray(Charsets.UTF_8)

    companion object {
        const val MAX_AUTH_TOKEN_BYTES = 64
        private val SHA1_DIGEST_INFO_PREFIX = byteArrayOf(
            0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
            0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
        )
    }
}

/**
 * M9-1 零第三方依赖的无线 ADB RSA-2048 密钥与自签名 X.509 v3 证书持久化仓库。
 *
 * - 以 PKCS#12 原子落盘（`.tmp` -> rename）至 `wireless_adb_key.p12`，重启后免重新配对；
 * - 完整支持对称清理 [clearKey]、孤儿临时文件回收 [cleanupOrphanTemps] 与重签 [regenerate]；
 * - 严格按 AOSP `libcrypto_utils/android_pubkey.c` 生成 524 字节 `RSAPublicKey` 编码。
 */
class AdbKeyStore(
    private val keyStoreFile: File,
    keyLabel: String = DEFAULT_KEY_LABEL,
) {
    private val sanitizedKeyLabel: String = sanitizeKeyLabel(keyLabel)
    private val lock = Any()

    fun getOrCreate(): AdbKeyMaterial = synchronized(lock) {
        cleanupOrphanTempsLocked()
        loadExistingLocked()?.let { return it }
        return generateAndPersistLocked()
    }

    fun hasPersistedKey(): Boolean = synchronized(lock) {
        keyStoreFile.isFile && keyStoreFile.length() in 1L..MAX_KEYSTORE_FILE_BYTES
    }

    fun regenerate(): AdbKeyMaterial = synchronized(lock) {
        cleanupOrphanTempsLocked()
        generateAndPersistLocked()
    }

    /** 对称删除持久化密钥文件与残留临时文件。 */
    fun clearKey(): Boolean = synchronized(lock) {
        val removedTmp = cleanupOrphanTempsLocked() > 0
        val removedMain = keyStoreFile.exists() && keyStoreFile.delete()
        removedMain || removedTmp
    }

    /** 清理异常中断遗留的 `.tmp` 文件。 */
    fun cleanupOrphanTemps(): Int = synchronized(lock) {
        cleanupOrphanTempsLocked()
    }

    private fun cleanupOrphanTempsLocked(): Int {
        val parent = keyStoreFile.parentFile ?: return 0
        val tmp = File(parent, "${keyStoreFile.name}.tmp")
        return if (tmp.isFile && tmp.delete()) 1 else 0
    }

    private fun loadExistingLocked(): AdbKeyMaterial? {
        if (!keyStoreFile.isFile) return null
        val fileLen = keyStoreFile.length()
        if (fileLen <= 0L || fileLen > MAX_KEYSTORE_FILE_BYTES) {
            Timber.w("Persisted wireless ADB keystore size out of bounds (%d bytes); regenerating", fileLen)
            return null
        }
        return runCatching {
            val ks = KeyStore.getInstance(KEYSTORE_TYPE)
            keyStoreFile.inputStream().use { ks.load(it, DEFAULT_PASSWORD) }
            val cert = ks.getCertificate(KEY_ALIAS) as? X509Certificate ?: return null
            val privateKey = ks.getKey(KEY_ALIAS, DEFAULT_PASSWORD) as? PrivateKey ?: return null
            val rsaPub = cert.publicKey as? RSAPublicKey ?: return null
            cert.checkValidity(Date())
            buildMaterial(ks, privateKey, cert, rsaPub)
        }.onFailure { err ->
            Timber.w(err, "Failed to load persisted wireless ADB keystore; regenerating")
        }.getOrNull()
    }

    private fun generateAndPersistLocked(): AdbKeyMaterial {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val keyPair = kpg.generateKeyPair()
        val rsaPub = keyPair.public as RSAPublicKey

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 3600_000L)
        val notAfter = Date(now + 10L * 365L * 24L * 3600_000L)
        val serial = BigInteger(128, SecureRandom()).abs().max(BigInteger.ONE)

        val certBytes = buildSelfSignedX509V3Der(
            publicKeySpki = rsaPub.encoded,
            privateKey = keyPair.private,
            serial = serial,
            notBefore = notBefore,
            notAfter = notAfter,
        )
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate

        val ks = KeyStore.getInstance(KEYSTORE_TYPE)
        ks.load(null, DEFAULT_PASSWORD)
        ks.setKeyEntry(KEY_ALIAS, keyPair.private, DEFAULT_PASSWORD, arrayOf(cert))

        val tmp = File(keyStoreFile.parentFile, "${keyStoreFile.name}.tmp")
        runCatching {
            keyStoreFile.parentFile?.mkdirs()
            tmp.outputStream().use { ks.store(it, DEFAULT_PASSWORD) }
            if (!tmp.renameTo(keyStoreFile)) {
                keyStoreFile.outputStream().use { ks.store(it, DEFAULT_PASSWORD) }
                tmp.delete()
            }
        }.onFailure { err ->
            runCatching { if (tmp.exists()) tmp.delete() }
            Timber.w(err, "Failed to persist wireless ADB keystore (continuing in-memory)")
        }

        return buildMaterial(ks, keyPair.private, cert, rsaPub)
    }

    private fun buildMaterial(
        ks: KeyStore,
        privateKey: PrivateKey,
        cert: X509Certificate,
        rsaPub: RSAPublicKey,
    ): AdbKeyMaterial {
        val fp = MessageDigest.getInstance("SHA-256")
            .digest(cert.encoded)
            .joinToString(":") { "%02X".format(it) }
        val encodedPub = encodeAndroidPubkey(rsaPub)
        val pubLine = "${Base64.getEncoder().encodeToString(encodedPub)} $sanitizedKeyLabel"
        return AdbKeyMaterial(
            keyStore = ks,
            password = DEFAULT_PASSWORD.copyOf(),
            privateKey = privateKey,
            certificate = cert,
            rsaPublicKey = rsaPub,
            sha256Fingerprint = fp,
            adbPublicKeyLine = pubLine,
        )
    }

    companion object {
        private const val KEYSTORE_TYPE = "PKCS12"
        private const val KEY_ALIAS = "moonclicker_wireless_adb"
        private val DEFAULT_PASSWORD = "moonclicker-adb-key".toCharArray()
        const val DEFAULT_KEY_LABEL = "moonclicker@android"
        const val MAX_KEYSTORE_FILE_BYTES = 1024L * 1024L
        const val MAX_KEY_LABEL_LENGTH = 128

        fun sanitizeKeyLabel(raw: String): String {
            val cleaned = buildString(raw.length.coerceAtMost(MAX_KEY_LABEL_LENGTH)) {
                for (ch in raw) {
                    if (ch.code >= 0x20 && !ch.isWhitespace()) {
                        append(ch)
                        if (length >= MAX_KEY_LABEL_LENGTH) break
                    }
                }
            }
            return cleaned.ifEmpty { DEFAULT_KEY_LABEL }
        }
        const val ANDROID_PUBKEY_MODULUS_SIZE = 256
        const val ANDROID_PUBKEY_MODULUS_WORDS = ANDROID_PUBKEY_MODULUS_SIZE / 4
        const val ANDROID_PUBKEY_ENCODED_SIZE = 4 + 4 + ANDROID_PUBKEY_MODULUS_SIZE + ANDROID_PUBKEY_MODULUS_SIZE + 4

        /**
         * 将 RSA-2048 公钥编码为 AOSP `RSAPublicKey` 524 字节小端二进制结构：
         * - `modulus_size_words` (uint32 = 64)
         * - `n0inv` (uint32 = -1 / N[0] mod 2^32)
         * - `n[64]` (256 bytes little-endian)
         * - `rr[64]` (256 bytes little-endian, R^2 mod N where R = 2^2048)
         * - `exponent` (uint32)
         */
        fun encodeAndroidPubkey(publicKey: RSAPublicKey): ByteArray {
            val n = publicKey.modulus
            val e = publicKey.publicExponent
            require(n.bitLength() in 2040..2048) { "ADB key requires RSA-2048 modulus, got ${n.bitLength()} bits" }

            val r32 = BigInteger.ONE.shiftLeft(32)
            val n0 = n.mod(r32)
            val n0Inv = r32.subtract(n0.modInverse(r32)).mod(r32)

            val r = BigInteger.ONE.shiftLeft(ANDROID_PUBKEY_MODULUS_SIZE * 8)
            val rr = r.multiply(r).mod(n)

            val buf = ByteBuffer.allocate(ANDROID_PUBKEY_ENCODED_SIZE).order(ByteOrder.LITTLE_ENDIAN)
            buf.putInt(ANDROID_PUBKEY_MODULUS_WORDS)
            buf.putInt(n0Inv.toInt())
            buf.put(toLittleEndianFixed(n, ANDROID_PUBKEY_MODULUS_SIZE))
            buf.put(toLittleEndianFixed(rr, ANDROID_PUBKEY_MODULUS_SIZE))
            buf.putInt(e.toInt())
            return buf.array()
        }

        private fun toLittleEndianFixed(value: BigInteger, size: Int): ByteArray {
            val bigEndian = value.toByteArray()
            val out = ByteArray(size)
            var outIdx = 0
            for (i in bigEndian.lastIndex downTo 0) {
                if (outIdx >= size) break
                out[outIdx++] = bigEndian[i]
            }
            return out
        }

        private fun buildSelfSignedX509V3Der(
            publicKeySpki: ByteArray,
            privateKey: PrivateKey,
            serial: BigInteger,
            notBefore: Date,
            notAfter: Date,
        ): ByteArray {
            val sha256WithRsaAlgId = derSequence(
                derOid(intArrayOf(1, 2, 840, 113549, 1, 1, 11)),
                derNull(),
            )
            val subjectName = derSequence(
                derSet(
                    derSequence(
                        derOid(intArrayOf(2, 5, 4, 3)),
                        derUtf8String("MoonClicker Wireless ADB"),
                    ),
                ),
                derSet(
                    derSequence(
                        derOid(intArrayOf(2, 5, 4, 10)),
                        derUtf8String("MoonClicker"),
                    ),
                ),
            )
            val validity = derSequence(
                derTime(notBefore),
                derTime(notAfter),
            )
            val version = derContextExplicit(0, derInteger(BigInteger.valueOf(2)))
            val tbsCert = derSequence(
                version,
                derInteger(serial),
                sha256WithRsaAlgId,
                subjectName,
                validity,
                subjectName,
                publicKeySpki,
            )
            val sig = Signature.getInstance("SHA256withRSA").apply {
                initSign(privateKey)
                update(tbsCert)
            }.sign()
            return derSequence(
                tbsCert,
                sha256WithRsaAlgId,
                derBitString(sig),
            )
        }

        private fun derSequence(vararg elements: ByteArray): ByteArray = derTag(0x30, concat(*elements))
        private fun derSet(vararg elements: ByteArray): ByteArray = derTag(0x31, concat(*elements))
        private fun derContextExplicit(tagNumber: Int, content: ByteArray): ByteArray = derTag(0xA0 or tagNumber, content)
        private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)
        private fun derInteger(value: BigInteger): ByteArray = derTag(0x02, value.toByteArray())
        private fun derUtf8String(value: String): ByteArray = derTag(0x0C, value.toByteArray(Charsets.UTF_8))

        private fun derBitString(bytes: ByteArray): ByteArray {
            val out = ByteArray(bytes.size + 1)
            out[0] = 0x00
            System.arraycopy(bytes, 0, out, 1, bytes.size)
            return derTag(0x03, out)
        }

        private fun derOid(arcs: IntArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(arcs[0] * 40 + arcs[1])
            for (i in 2 until arcs.size) {
                var v = arcs[i]
                val stack = IntArray(6)
                var count = 0
                stack[count++] = v and 0x7F
                v = v ushr 7
                while (v > 0) {
                    stack[count++] = (v and 0x7F) or 0x80
                    v = v ushr 7
                }
                for (j in count - 1 downTo 0) out.write(stack[j])
            }
            return derTag(0x06, out.toByteArray())
        }

        private fun derTime(date: Date): ByteArray {
            val cal = java.util.Calendar.getInstance(TimeZone.getTimeZone("UTC"))
            cal.time = date
            val year = cal.get(java.util.Calendar.YEAR)
            return if (year in 1950..2049) {
                val fmt = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                derTag(0x17, fmt.format(date).toByteArray(Charsets.US_ASCII))
            } else {
                val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
                    timeZone = TimeZone.getTimeZone("UTC")
                }
                derTag(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
            }
        }

        private fun derTag(tag: Int, content: ByteArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(tag)
            val len = content.size
            when {
                len < 0x80 -> out.write(len)
                len <= 0xFF -> {
                    out.write(0x81)
                    out.write(len)
                }
                len <= 0xFFFF -> {
                    out.write(0x82)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
                else -> {
                    out.write(0x83)
                    out.write((len ushr 16) and 0xFF)
                    out.write((len ushr 8) and 0xFF)
                    out.write(len and 0xFF)
                }
            }
            out.write(content)
            return out.toByteArray()
        }

        private fun concat(vararg arrays: ByteArray): ByteArray {
            val total = arrays.sumOf { it.size }
            val out = ByteArray(total)
            var offset = 0
            for (arr in arrays) {
                System.arraycopy(arr, 0, out, offset, arr.size)
                offset += arr.size
            }
            return out
        }
    }
}
