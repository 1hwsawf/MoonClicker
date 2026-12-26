package com.xaxaxax.moonclicker.workbench

import timber.log.Timber
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.math.BigInteger
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

data class WorkbenchTlsMaterial(
    val keyStore: KeyStore,
    val password: CharArray,
    val certificate: X509Certificate,
    val sha256Fingerprint: String,
    val pemCertificate: String,
    val sanIps: Set<String>,
) {
    fun createServerSslContext(): SSLContext {
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(keyStore, password)
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(kmf.keyManagers, null, SecureRandom())
        return ctx
    }
}

/**
 * 零第三方依赖的 Workbench/MCP 本地 HTTPS 自签名 X.509 v3 证书管理仓库。
 *
 * - 使用纯标准库生成 RSA-2048 + SHA256withRSA 自签名证书，自动写入 SAN（`DNS:localhost`、`IP:127.0.0.1` 及当前局域网 IPv4）；
 * - 以 PKCS#12 原子落盘至 `workbench_tls.p12`，重启后复用同一指纹避免客户端反复确认；
 * - 若设备局域网 IP 变更导致当前 IP 不在 SAN 中、或证书已过期/损坏，则自动重建并覆盖。
 */
class WorkbenchTlsCertificateStore(
    private val keyStoreFile: File,
) {
    private val lock = Any()

    fun getOrCreate(lanIpv4: String? = null): WorkbenchTlsMaterial = synchronized(lock) {
        cleanupOrphanTempsLocked()
        val targetIps = buildTargetIps(lanIpv4)
        loadExistingLocked(targetIps)?.let { return it }
        return generateAndPersistLocked(targetIps)
    }

    fun regenerate(lanIpv4: String? = null): WorkbenchTlsMaterial = synchronized(lock) {
        cleanupOrphanTempsLocked()
        val targetIps = buildTargetIps(lanIpv4)
        generateAndPersistLocked(targetIps)
    }

    /** 对称清理已持久化的 TLS 证书文件及遗留临时文件。 */
    fun clearCertificate(): Boolean = synchronized(lock) {
        val deletedTmp = cleanupOrphanTempsLocked() > 0
        val deletedMain = keyStoreFile.exists() && keyStoreFile.delete()
        deletedMain || deletedTmp
    }

    /** 清理证书写入中断遗留的 `.tmp` 临时文件，返回清理个数。 */
    fun cleanupOrphanTemps(): Int = synchronized(lock) {
        cleanupOrphanTempsLocked()
    }

    private fun cleanupOrphanTempsLocked(): Int {
        val tmp = File(keyStoreFile.parentFile ?: return 0, "${keyStoreFile.name}.tmp")
        return if (tmp.isFile && tmp.delete()) 1 else 0
    }

    private fun buildTargetIps(lanIpv4: String?): Set<String> {
        val ips = LinkedHashSet<String>()
        ips.add("127.0.0.1")
        val trimmed = lanIpv4?.trim().orEmpty()
        if (trimmed.isNotEmpty() && trimmed != "0.0.0.0" && parseIpv4Bytes(trimmed) != null) {
            ips.add(trimmed)
        }
        return ips
    }

    private fun loadExistingLocked(requiredIps: Set<String>): WorkbenchTlsMaterial? {
        if (!keyStoreFile.isFile) return null
        return runCatching {
            val ks = KeyStore.getInstance(KEYSTORE_TYPE)
            keyStoreFile.inputStream().use { ks.load(it, DEFAULT_PASSWORD) }
            val cert = ks.getCertificate(KEY_ALIAS) as? X509Certificate ?: return null
            val key = ks.getKey(KEY_ALIAS, DEFAULT_PASSWORD) as? PrivateKey ?: return null
            // 校验证书当前在有效期内
            cert.checkValidity(Date())
            val sanIps = extractSanIps(cert)
            if (!sanIps.containsAll(requiredIps)) {
                Timber.i("Workbench TLS cert SAN %s missing %s; regenerating", sanIps, requiredIps)
                return null
            }
            // 确保私钥可用
            require(key.encoded != null)
            buildMaterial(ks, cert, sanIps)
        }.onFailure { err ->
            Timber.w(err, "Failed to load existing workbench TLS keystore; will regenerate")
        }.getOrNull()
    }

    private fun generateAndPersistLocked(targetIps: Set<String>): WorkbenchTlsMaterial {
        val kpg = KeyPairGenerator.getInstance("RSA")
        kpg.initialize(2048, SecureRandom())
        val keyPair = kpg.generateKeyPair()

        val now = System.currentTimeMillis()
        val notBefore = Date(now - 24L * 3600_000L)
        val notAfter = Date(now + 10L * 365L * 24L * 3600_000L)
        val serial = BigInteger(128, SecureRandom()).abs().max(BigInteger.ONE)

        val certBytes = buildSelfSignedX509V3Der(
            publicKeySpki = keyPair.public.encoded,
            privateKey = keyPair.private,
            serial = serial,
            notBefore = notBefore,
            notAfter = notAfter,
            dnsNames = listOf("localhost"),
            ipAddresses = targetIps.toList(),
        )

        val certFactory = CertificateFactory.getInstance("X.509")
        val cert = certFactory.generateCertificate(ByteArrayInputStream(certBytes)) as X509Certificate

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
            Timber.w(err, "Failed to persist workbench_tls.p12 (continuing in-memory)")
        }

        return buildMaterial(ks, cert, targetIps)
    }

    private fun buildMaterial(
        ks: KeyStore,
        cert: X509Certificate,
        sanIps: Set<String>,
    ): WorkbenchTlsMaterial {
        val digest = MessageDigest.getInstance("SHA-256").digest(cert.encoded)
        val fp = digest.joinToString(":") { "%02X".format(Locale.US, it) }
        val b64 = Base64.getMimeEncoder(64, "\n".toByteArray(Charsets.US_ASCII)).encodeToString(cert.encoded)
        val pem = "-----BEGIN CERTIFICATE-----\n$b64\n-----END CERTIFICATE-----\n"
        return WorkbenchTlsMaterial(
            keyStore = ks,
            password = DEFAULT_PASSWORD.copyOf(),
            certificate = cert,
            sha256Fingerprint = fp,
            pemCertificate = pem,
            sanIps = sanIps,
        )
    }

    private fun extractSanIps(cert: X509Certificate): Set<String> {
        val result = LinkedHashSet<String>()
        val sans = runCatching { cert.subjectAlternativeNames }
            .onFailure { Timber.w(it, "Failed to read SAN entries from TLS certificate") }
            .getOrNull() ?: return result
        for (entry in sans) {
            val type = entry.getOrNull(0) as? Int ?: continue
            val value = entry.getOrNull(1) as? String ?: continue
            if (type == 7) { // GEN_IPADDRESS
                result.add(value)
            }
        }
        return result
    }

    companion object {
        const val FILE_NAME = "workbench_tls.p12"
        private const val KEYSTORE_TYPE = "PKCS12"
        private const val KEY_ALIAS = "moonclicker-workbench"
        private val DEFAULT_PASSWORD = "moonclicker-tls-local".toCharArray()

        // OIDs
        private val OID_SHA256_WITH_RSA = intArrayOf(1, 2, 840, 113549, 1, 1, 11)
        private val OID_COMMON_NAME = intArrayOf(2, 5, 4, 3)
        private val OID_ORG_NAME = intArrayOf(2, 5, 4, 10)
        private val OID_BASIC_CONSTRAINTS = intArrayOf(2, 5, 29, 19)
        private val OID_KEY_USAGE = intArrayOf(2, 5, 29, 15)
        private val OID_EXT_KEY_USAGE = intArrayOf(2, 5, 29, 37)
        private val OID_SERVER_AUTH = intArrayOf(1, 3, 6, 1, 5, 5, 7, 3, 1)
        private val OID_SUBJECT_ALT_NAME = intArrayOf(2, 5, 29, 17)

        /** 严格解析点分十进制 IPv4 字面量，杜绝非法字符串触发阻塞式 DNS 解析。 */
        internal fun parseIpv4Bytes(ip: String): ByteArray? {
            val parts = ip.split('.')
            if (parts.size != 4) return null
            val out = ByteArray(4)
            for (i in 0 until 4) {
                val p = parts[i]
                if (p.isEmpty() || p.length > 3 || !p.all { it in '0'..'9' }) return null
                val v = p.toIntOrNull() ?: return null
                if (v !in 0..255) return null
                out[i] = v.toByte()
            }
            return out
        }

        internal fun buildSelfSignedX509V3Der(
            publicKeySpki: ByteArray,
            privateKey: PrivateKey,
            serial: BigInteger,
            notBefore: Date,
            notAfter: Date,
            dnsNames: List<String>,
            ipAddresses: List<String>,
        ): ByteArray {
            val sigAlgId = derSequence(derOid(OID_SHA256_WITH_RSA), derNull())
            val subjectName = derSequence(
                derSet(derSequence(derOid(OID_ORG_NAME), derUtf8String("MoonClicker"))),
                derSet(derSequence(derOid(OID_COMMON_NAME), derUtf8String("MoonClicker MCP Local"))),
            )
            val validity = derSequence(derGeneralizedTime(notBefore), derGeneralizedTime(notAfter))

            // Extensions
            val extList = mutableListOf<ByteArray>()
            // BasicConstraints: CA=TRUE
            extList += derExtension(
                oid = OID_BASIC_CONSTRAINTS,
                critical = true,
                value = derSequence(derBoolean(true)),
            )
            // KeyUsage: digitalSignature (bit 0) + keyEncipherment (bit 2) + keyCertSign (bit 5)
            extList += derExtension(
                oid = OID_KEY_USAGE,
                critical = true,
                value = derBitString(byteArrayOf(0xA4.toByte()), unusedBits = 2),
            )
            // ExtendedKeyUsage: serverAuth
            extList += derExtension(
                oid = OID_EXT_KEY_USAGE,
                critical = false,
                value = derSequence(derOid(OID_SERVER_AUTH)),
            )
            // SubjectAlternativeName: dNSName [2] + iPAddress [7]
            val sanEntries = mutableListOf<ByteArray>()
            for (dns in dnsNames) {
                sanEntries += derTag(0x82, dns.toByteArray(Charsets.US_ASCII))
            }
            for (ip in ipAddresses) {
                val addr = parseIpv4Bytes(ip) ?: continue
                sanEntries += derTag(0x87, addr)
            }
            extList += derExtension(
                oid = OID_SUBJECT_ALT_NAME,
                critical = false,
                value = derSequence(*sanEntries.toTypedArray()),
            )

            val extensionsWrapped = derTag(0xA3, derSequence(*extList.toTypedArray()))
            val versionV3 = derTag(0xA0, derInteger(BigInteger.valueOf(2)))

            val tbsCert = derSequence(
                versionV3,
                derInteger(serial),
                sigAlgId,
                subjectName, // issuer == subject (self-signed)
                validity,
                subjectName,
                publicKeySpki,
                extensionsWrapped,
            )

            val sig = Signature.getInstance("SHA256withRSA")
            sig.initSign(privateKey)
            sig.update(tbsCert)
            val signatureBytes = sig.sign()

            return derSequence(
                tbsCert,
                sigAlgId,
                derBitString(signatureBytes, unusedBits = 0),
            )
        }

        private fun derExtension(oid: IntArray, critical: Boolean, value: ByteArray): ByteArray {
            val parts = mutableListOf(derOid(oid))
            if (critical) parts += derBoolean(true)
            parts += derOctetString(value)
            return derSequence(*parts.toTypedArray())
        }

        private fun derSequence(vararg elements: ByteArray): ByteArray = derTag(0x30, concat(*elements))
        private fun derSet(vararg elements: ByteArray): ByteArray = derTag(0x31, concat(*elements))
        private fun derNull(): ByteArray = byteArrayOf(0x05, 0x00)
        private fun derBoolean(v: Boolean): ByteArray = byteArrayOf(0x01, 0x01, if (v) 0xFF.toByte() else 0x00)
        private fun derInteger(v: BigInteger): ByteArray = derTag(0x02, v.toByteArray())
        private fun derOctetString(bytes: ByteArray): ByteArray = derTag(0x04, bytes)
        private fun derUtf8String(s: String): ByteArray = derTag(0x0C, s.toByteArray(Charsets.UTF_8))

        private fun derBitString(bytes: ByteArray, unusedBits: Int): ByteArray {
            val out = ByteArray(bytes.size + 1)
            out[0] = unusedBits.toByte()
            System.arraycopy(bytes, 0, out, 1, bytes.size)
            return derTag(0x03, out)
        }

        private fun derGeneralizedTime(date: Date): ByteArray {
            val fmt = SimpleDateFormat("yyyyMMddHHmmss'Z'", Locale.US).apply {
                timeZone = TimeZone.getTimeZone("UTC")
            }
            return derTag(0x18, fmt.format(date).toByteArray(Charsets.US_ASCII))
        }

        private fun derOid(oid: IntArray): ByteArray {
            val out = ByteArrayOutputStream()
            out.write(oid[0] * 40 + oid[1])
            for (i in 2 until oid.size) {
                var v = oid[i]
                val buf = IntArray(8)
                var len = 0
                buf[len++] = v and 0x7F
                v = v ushr 7
                while (v > 0) {
                    buf[len++] = (v and 0x7F) or 0x80
                    v = v ushr 7
                }
                for (j in len - 1 downTo 0) {
                    out.write(buf[j])
                }
            }
            return derTag(0x06, out.toByteArray())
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

        private fun concat(vararg chunks: ByteArray): ByteArray {
            val total = chunks.sumOf { it.size }
            val out = ByteArray(total)
            var offset = 0
            for (c in chunks) {
                System.arraycopy(c, 0, out, offset, c.size)
                offset += c.size
            }
            return out
        }
    }
}
