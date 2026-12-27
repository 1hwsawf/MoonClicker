package com.xaxaxax.moonclicker.adb

import timber.log.Timber
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.math.BigInteger
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLSocket

/**
 * AOSP 无线调试配对协议帧头（6 字节）：
 * `[1B version=1][1B type][4B big-endian payloadSize]`。
 */
data class PairingPacketHeader(
    val version: Int,
    val type: Int,
    val payloadSize: Int,
) {
    fun encode(): ByteArray {
        require(payloadSize in 0..MAX_PAYLOAD_SIZE) { "Invalid pairing payload size: $payloadSize" }
        val buf = ByteBuffer.allocate(HEADER_SIZE).order(ByteOrder.BIG_ENDIAN)
        buf.put(version.toByte())
        buf.put(type.toByte())
        buf.putInt(payloadSize)
        return buf.array()
    }

    companion object {
        const val HEADER_SIZE = 6
        const val CURRENT_VERSION = 1
        const val TYPE_SPAKE2_MSG = 0
        const val TYPE_PEER_INFO = 1
        const val MAX_PAYLOAD_SIZE = 16 * 1024

        fun readFrom(input: InputStream): PairingPacketHeader {
            val raw = ByteArray(HEADER_SIZE)
            DataInputStream(input).readFully(raw)
            val buf = ByteBuffer.wrap(raw).order(ByteOrder.BIG_ENDIAN)
            val version = buf.get().toInt() and 0xFF
            val type = buf.get().toInt() and 0xFF
            val payloadSize = buf.int
            if (version != CURRENT_VERSION) {
                throw IOException("Unsupported ADB pairing protocol version: $version")
            }
            if (payloadSize < 0 || payloadSize > MAX_PAYLOAD_SIZE) {
                throw IOException("ADB pairing payload size out of bounds: $payloadSize")
            }
            return PairingPacketHeader(version, type, payloadSize)
        }
    }
}

/**
 * AOSP `PeerInfo` 结构（固定 8192 字节：`1B type + 8191B data`）。
 */
data class AdbPeerInfo(
    val type: Int,
    val data: ByteArray,
) {
    fun encodeFixed(): ByteArray {
        require(data.size <= MAX_DATA_SIZE) { "PeerInfo data exceeds $MAX_DATA_SIZE bytes" }
        val out = ByteArray(TOTAL_SIZE)
        out[0] = type.toByte()
        System.arraycopy(data, 0, out, 1, data.size)
        return out
    }

    fun dataAsUtf8Trimmed(): String {
        val nulIdx = data.indexOf(0.toByte())
        val effective = if (nulIdx >= 0) data.copyOfRange(0, nulIdx) else data
        return String(effective, Charsets.UTF_8).trim()
    }

    companion object {
        const val TYPE_ADB_RSA_PUB_KEY = 0
        const val TYPE_ADB_DEVICE_GUID = 1
        const val TOTAL_SIZE = 8192
        const val MAX_DATA_SIZE = TOTAL_SIZE - 1

        fun decodeFixed(raw: ByteArray): AdbPeerInfo {
            if (raw.size != TOTAL_SIZE) {
                throw IOException("Invalid PeerInfo size: ${raw.size} (expected $TOTAL_SIZE)")
            }
            val type = raw[0].toInt() and 0xFF
            val payload = raw.copyOfRange(1, raw.size)
            return AdbPeerInfo(type, payload)
        }
    }
}

/**
 * AOSP `pairing_auth/aes_128_gcm.cpp` 对齐的 HKDF-SHA256 + AES-128-GCM 会话加解密器：
 * - 使用 HKDF-SHA256（空 salt，info = `"adb pairing_auth aes-128-gcm key"`）派生 16 字节会话密钥；
 * - 加解密各自维护独立的 64 位单调递增序列号（放入 12 字节 GCM IV 的前 8 字节小端）。
 */
class AdbPairingCipher(sharedSecret: ByteArray) {
    private val keySpec: SecretKeySpec = SecretKeySpec(deriveAes128Key(sharedSecret), "AES")
    private var encSeq: Long = 0L
    private var decSeq: Long = 0L

    @Synchronized
    fun encrypt(plaintext: ByteArray): ByteArray {
        if (encSeq < 0L || encSeq >= MAX_SEQUENCE) {
            throw IOException("ADB pairing cipher encrypt nonce exhausted")
        }
        val iv = buildNonce(encSeq++)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
        return cipher.doFinal(plaintext)
    }

    @Synchronized
    fun decrypt(ciphertext: ByteArray): ByteArray {
        if (ciphertext.size < 16) {
            throw IOException("Encrypted pairing payload too short: ${ciphertext.size}")
        }
        if (decSeq < 0L || decSeq >= MAX_SEQUENCE) {
            throw IOException("ADB pairing cipher decrypt nonce exhausted")
        }
        val iv = buildNonce(decSeq++)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, keySpec, GCMParameterSpec(128, iv))
        return cipher.doFinal(ciphertext)
    }

    companion object {
        private const val MAX_SEQUENCE = Long.MAX_VALUE - 1L
        private val HKDF_INFO = "adb pairing_auth aes-128-gcm key".toByteArray(Charsets.US_ASCII)

        fun deriveAes128Key(sharedSecret: ByteArray): ByteArray {
            // HKDF-Extract(salt=zeros(32), IKM=sharedSecret)
            val prk = hmacSha256(ByteArray(32), sharedSecret)
            // HKDF-Expand(PRK, info, L=16) -> T(1) = HMAC(PRK, info || 0x01)
            val expandInput = ByteArray(HKDF_INFO.size + 1)
            System.arraycopy(HKDF_INFO, 0, expandInput, 0, HKDF_INFO.size)
            expandInput[HKDF_INFO.size] = 0x01
            return hmacSha256(prk, expandInput).copyOf(16)
        }

        private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }

        private fun buildNonce(seq: Long): ByteArray {
            val nonce = ByteArray(12)
            ByteBuffer.wrap(nonce, 0, 8).order(ByteOrder.LITTLE_ENDIAN).putLong(seq)
            return nonce
        }
    }
}

enum class Spake2Role {
    CLIENT,
    SERVER,
}

/**
 * 零第三方依赖的纯 Kotlin/JVM SPAKE2-Ed25519-SHA512 握手实现（对齐 BoringSSL `SPAKE2_CTX`）：
 * - 基于 Edwards25519（$p = 2^{255}-19$，$d = -121665/121666 \bmod p$）；
 * - 双方仅持有共同配对码（与可选 TLS 导出密钥材料）即可派生出一致的 64 字节共享密钥；
 * - 任一方配对码错误时派生结果完全不同，后续 AES-128-GCM 认证立即失败。
 */
class Ed25519Spake2(
    private val role: Spake2Role,
    private val myName: ByteArray = if (role == Spake2Role.CLIENT) CLIENT_NAME else SERVER_NAME,
    private val theirName: ByteArray = if (role == Spake2Role.CLIENT) SERVER_NAME else CLIENT_NAME,
    private val random: SecureRandom = SecureRandom(),
) {
    private var scalar: BigInteger? = null
    private var passwordScalar: BigInteger? = null
    private var myMsg: ByteArray? = null
    private var completed: Boolean = false

    fun generateMessage(password: ByteArray): ByteArray {
        if (myMsg != null) {
            throw IllegalStateException("SPAKE2 generateMessage can only be called once per session")
        }
        val pwHash = MessageDigest.getInstance("SHA-512").digest(password)
        val w = fromLittleEndianUnsigned(pwHash).mod(ORDER_L)
        val x = generateRandomScalar()
        val basePart = scalarMul(BASE_POINT, x)
        val maskPoint = if (role == Spake2Role.CLIENT) POINT_M else POINT_N
        val msgPoint = pointAdd(basePart, scalarMul(maskPoint, w))
        val encoded = encodePoint(msgPoint)
        scalar = x
        passwordScalar = w
        myMsg = encoded
        return encoded
    }

    fun processMessage(theirMsg: ByteArray): ByteArray {
        if (completed) {
            throw IllegalStateException("SPAKE2 processMessage can only be called once per session")
        }
        val x = scalar ?: throw IllegalStateException("generateMessage must be called first")
        val w = passwordScalar ?: throw IllegalStateException("generateMessage must be called first")
        val ownMsg = myMsg ?: throw IllegalStateException("generateMessage must be called first")
        if (theirMsg.size != 32) {
            throw IOException("Invalid SPAKE2 Ed25519 message size: ${theirMsg.size}")
        }
        val peerPoint = decodePoint(theirMsg)
        val peerMask = if (role == Spake2Role.CLIENT) POINT_N else POINT_M
        // K = x * (theirMsg - w * peerMask)
        val unmasked = pointAdd(peerPoint, pointNegate(scalarMul(peerMask, w)))
        val sharedPoint = scalarMul(unmasked, x)
        if (sharedPoint == IDENTITY) {
            throw IOException("Invalid SPAKE2 Ed25519 shared point (identity)")
        }
        completed = true
        val sharedBytes = encodePoint(sharedPoint)

        val md = MessageDigest.getInstance("SHA-512")
        val clientName = if (role == Spake2Role.CLIENT) myName else theirName
        val serverName = if (role == Spake2Role.CLIENT) theirName else myName
        val clientMsg = if (role == Spake2Role.CLIENT) ownMsg else theirMsg
        val serverMsg = if (role == Spake2Role.CLIENT) theirMsg else ownMsg
        updateWithLengthPrefix(md, clientName)
        updateWithLengthPrefix(md, serverName)
        updateWithLengthPrefix(md, clientMsg)
        updateWithLengthPrefix(md, serverMsg)
        updateWithLengthPrefix(md, sharedBytes)
        updateWithLengthPrefix(md, toLittleEndian32(w))
        return md.digest()
    }

    private fun generateRandomScalar(): BigInteger {
        val bytes = ByteArray(32)
        random.nextBytes(bytes)
        val candidate = fromLittleEndianUnsigned(bytes).mod(ORDER_L.subtract(BigInteger.ONE)).add(BigInteger.ONE)
        return candidate
    }

    companion object {
        val CLIENT_NAME: ByteArray = "adb pair client\u0000".toByteArray(Charsets.US_ASCII)
        val SERVER_NAME: ByteArray = "adb pair server\u0000".toByteArray(Charsets.US_ASCII)

        private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
        private val ORDER_L: BigInteger = BigInteger.ONE.shiftLeft(252)
            .add(BigInteger("27742317777372353535851937790883648493"))
        private val D: BigInteger = BigInteger.valueOf(-121665).mod(P)
            .multiply(BigInteger.valueOf(121666).modInverse(P)).mod(P)
        private val SQRT_M1: BigInteger = BigInteger.valueOf(2)
            .modPow(P.subtract(BigInteger.ONE).shiftRight(2), P)
        private val P_PLUS_3_DIV_8: BigInteger = P.add(BigInteger.valueOf(3)).shiftRight(3)

        private data class EdPoint(val x: BigInteger, val y: BigInteger)

        private val IDENTITY = EdPoint(BigInteger.ZERO, BigInteger.ONE)

        private val BASE_POINT: EdPoint = run {
            val y = BigInteger.valueOf(4).multiply(BigInteger.valueOf(5).modInverse(P)).mod(P)
            val x = recoverX(y, signBit = 0)
            EdPoint(x, y)
        }

        // BoringSSL SPAKE2 Ed25519 标准公开基点 M 与 N（RFC 9382 / BoringSSL spake25519.c）
        private val POINT_M: EdPoint = decodePoint(
            hexToBytes("d048032c6ea0b6d697ddc2e86bda85a33adac920f1bf18e1b0c6d166a5cecdaf"),
        )
        private val POINT_N: EdPoint = decodePoint(
            hexToBytes("d3bfb518f44f3430f29d0c92af503865a1ed3281dc69b35dd868ba85f886c4ab"),
        )

        private fun pointNegate(pt: EdPoint): EdPoint = EdPoint(P.subtract(pt.x).mod(P), pt.y)

        private fun pointAdd(p1: EdPoint, p2: EdPoint): EdPoint {
            val x1x2 = p1.x.multiply(p2.x).mod(P)
            val y1y2 = p1.y.multiply(p2.y).mod(P)
            val x1y2 = p1.x.multiply(p2.y).mod(P)
            val y1x2 = p1.y.multiply(p2.x).mod(P)
            val dx1x2y1y2 = D.multiply(x1x2).mod(P).multiply(y1y2).mod(P)

            val numX = x1y2.add(y1x2).mod(P)
            val denX = BigInteger.ONE.add(dx1x2y1y2).mod(P)
            val numY = y1y2.add(x1x2).mod(P)
            val denY = BigInteger.ONE.subtract(dx1x2y1y2).mod(P)
            return EdPoint(
                numX.multiply(denX.modInverse(P)).mod(P),
                numY.multiply(denY.modInverse(P)).mod(P),
            )
        }

        private fun scalarMul(point: EdPoint, k: BigInteger): EdPoint {
            var acc = IDENTITY
            var addend = point
            var n = k.mod(ORDER_L)
            while (n.signum() > 0) {
                if (n.testBit(0)) {
                    acc = pointAdd(acc, addend)
                }
                addend = pointAdd(addend, addend)
                n = n.shiftRight(1)
            }
            return acc
        }

        private fun encodePoint(point: EdPoint): ByteArray {
            val out = toLittleEndian32(point.y)
            if (point.x.testBit(0)) {
                out[31] = (out[31].toInt() or 0x80).toByte()
            }
            return out
        }

        private fun decodePoint(encoded: ByteArray): EdPoint {
            if (encoded.size != 32) throw IOException("Invalid Ed25519 point length: ${encoded.size}")
            val copy = encoded.copyOf()
            val signBit = (copy[31].toInt() ushr 7) and 1
            copy[31] = (copy[31].toInt() and 0x7F).toByte()
            val y = fromLittleEndianUnsigned(copy)
            if (y >= P) throw IOException("Invalid Ed25519 y coordinate >= p")
            val x = recoverX(y, signBit)
            return EdPoint(x, y)
        }

        private fun recoverX(y: BigInteger, signBit: Int): BigInteger {
            val y2 = y.multiply(y).mod(P)
            val u = y2.subtract(BigInteger.ONE).mod(P)
            val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
            val x2 = u.multiply(v.modInverse(P)).mod(P)
            var x = x2.modPow(P_PLUS_3_DIV_8, P)
            if (x.multiply(x).subtract(x2).mod(P).signum() != 0) {
                x = x.multiply(SQRT_M1).mod(P)
            }
            if (x.multiply(x).subtract(x2).mod(P).signum() != 0) {
                throw IOException("Point does not lie on Ed25519 curve")
            }
            if ((if (x.testBit(0)) 1 else 0) != signBit) {
                x = P.subtract(x).mod(P)
            }
            return x
        }

        private fun updateWithLengthPrefix(md: MessageDigest, data: ByteArray) {
            val lenBuf = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(data.size.toLong()).array()
            md.update(lenBuf)
            md.update(data)
        }

        private fun fromLittleEndianUnsigned(bytes: ByteArray): BigInteger {
            val reversed = ByteArray(bytes.size)
            for (i in bytes.indices) reversed[bytes.lastIndex - i] = bytes[i]
            return BigInteger(1, reversed)
        }

        private fun toLittleEndian32(value: BigInteger): ByteArray {
            val be = value.toByteArray()
            val out = ByteArray(32)
            var idx = 0
            for (i in be.lastIndex downTo 0) {
                if (idx >= 32) break
                out[idx++] = be[i]
            }
            return out
        }

        private fun hexToBytes(hex: String): ByteArray {
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                out[i] = hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
            }
            return out
        }
    }
}

sealed interface AdbPairingResult {
    data class Success(
        val host: String,
        val port: Int,
        val peerGuid: String,
        val keyFingerprint: String,
    ) : AdbPairingResult

    data class Failed(val reason: String) : AdbPairingResult
}

/**
 * Android 11+ 无线调试 TLS 配对客户端（有连必有关、带超时、异常全观测）：
 * 1. 建立 TLSv1.3 连接并（若平台支持 Conscrypt Exporter）导出 `adb-label\0` 64 字节密钥材料；
 * 2. 交换 `SPAKE2_MSG`（Ed25519-SHA512），派生 AES-128-GCM 会话密钥；
 * 3. 加密交换 `PEER_INFO`（上报本机 `AdbKeyStore` RSA-2048 公钥，接收服务端 GUID）。
 */
class AdbPairingClient(
    private val keyStore: AdbKeyStore,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
    private val exportKeyingMaterialProvider: (SSLSocket) -> ByteArray? = ::tryExportTlsKeyingMaterial,
) {
    fun pair(host: String, port: Int, pairingCode: String): AdbPairingResult {
        val cleanHost = host.trim()
        val cleanCode = pairingCode.trim()
        if (host.any { it.code < 0x20 } || cleanHost.isEmpty() || cleanHost.any { it.isWhitespace() } || port !in 1..65535) {
            return AdbPairingResult.Failed("无效的配对地址或端口：$cleanHost:$port")
        }
        if (!cleanCode.matches(Regex("^\\d{6}$"))) {
            return AdbPairingResult.Failed("无线调试配对码必须为 6 位数字")
        }

        val material = runCatching { keyStore.getOrCreate() }
            .onFailure { Timber.w(it, "AdbPairingClient failed to prepare key material") }
            .getOrElse { return AdbPairingResult.Failed("准备 ADB 密钥失败：${it.message}") }

        var socket: SSLSocket? = null
        return try {
            val sslContext = material.createClientSslContext()
            val rawSocket = sslContext.socketFactory.createSocket() as SSLSocket
            socket = rawSocket
            rawSocket.soTimeout = readTimeoutMs.coerceAtLeast(1_000)
            rawSocket.connect(InetSocketAddress(cleanHost, port), connectTimeoutMs.coerceAtLeast(1_000))
            rawSocket.startHandshake()

            val exported = exportKeyingMaterialProvider(rawSocket)
            val passwordBytes = buildPairingPassword(cleanCode, exported)
            val peerInfo = executePairingHandshake(
                input = rawSocket.inputStream,
                output = rawSocket.outputStream,
                passwordBytes = passwordBytes,
                localPubKeyBytes = material.adbPublicKeyNullTerminatedBytes(),
            )
            AdbPairingResult.Success(
                host = cleanHost,
                port = port,
                peerGuid = peerInfo.dataAsUtf8Trimmed(),
                keyFingerprint = material.sha256Fingerprint,
            )
        } catch (t: Throwable) {
            Timber.w(t, "AdbPairingClient.pair(%s:%d) failed", cleanHost, port)
            AdbPairingResult.Failed(t.message ?: t.javaClass.simpleName)
        } finally {
            socket?.let { s ->
                runCatching { s.close() }.onFailure { Timber.w(it, "AdbPairingClient socket.close failed") }
            }
        }
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000
        const val DEFAULT_READ_TIMEOUT_MS = 10_000
        const val TLS_EXPORTER_LABEL = "adb-label\u0000"
        const val TLS_EXPORTER_LENGTH = 64

        /** 将 6 位配对码与可选 TLS 导出密钥材料拼接（对齐 AOSP `pairing_connection.cpp`）。 */
        fun buildPairingPassword(pairingCode: String, exportedKeyMaterial: ByteArray?): ByteArray {
            val codeBytes = pairingCode.toByteArray(Charsets.UTF_8)
            if (exportedKeyMaterial == null || exportedKeyMaterial.isEmpty()) {
                return codeBytes
            }
            val combined = ByteArray(codeBytes.size + exportedKeyMaterial.size)
            System.arraycopy(codeBytes, 0, combined, 0, codeBytes.size)
            System.arraycopy(exportedKeyMaterial, 0, combined, codeBytes.size, exportedKeyMaterial.size)
            return combined
        }

        /** 执行流级配对握手（纯 JVM 可测，便于本地 SSLSocket 回环契约测试）。 */
        fun executePairingHandshake(
            input: InputStream,
            output: OutputStream,
            passwordBytes: ByteArray,
            localPubKeyBytes: ByteArray,
        ): AdbPeerInfo {
            val dataIn = DataInputStream(input)
            val dataOut = DataOutputStream(output)

            // 1. SPAKE2 交换
            val spake2 = Ed25519Spake2(Spake2Role.CLIENT)
            val clientMsg = spake2.generateMessage(passwordBytes)
            writePacket(dataOut, PairingPacketHeader.TYPE_SPAKE2_MSG, clientMsg)

            val serverSpakeHeader = PairingPacketHeader.readFrom(dataIn)
            if (serverSpakeHeader.type != PairingPacketHeader.TYPE_SPAKE2_MSG) {
                throw IOException("Expected SPAKE2_MSG packet, got type=${serverSpakeHeader.type}")
            }
            if (serverSpakeHeader.payloadSize != 32) {
                throw IOException("Invalid SPAKE2_MSG payload size: ${serverSpakeHeader.payloadSize} (expected 32)")
            }
            val serverMsg = ByteArray(serverSpakeHeader.payloadSize)
            dataIn.readFully(serverMsg)
            val sharedSecret = spake2.processMessage(serverMsg)

            // 2. AES-128-GCM 加密交换 PeerInfo
            val cipher = AdbPairingCipher(sharedSecret)
            val localPeerInfo = AdbPeerInfo(AdbPeerInfo.TYPE_ADB_RSA_PUB_KEY, localPubKeyBytes)
            val encryptedLocal = cipher.encrypt(localPeerInfo.encodeFixed())
            writePacket(dataOut, PairingPacketHeader.TYPE_PEER_INFO, encryptedLocal)

            val serverPeerHeader = PairingPacketHeader.readFrom(dataIn)
            if (serverPeerHeader.type != PairingPacketHeader.TYPE_PEER_INFO) {
                throw IOException("Expected PEER_INFO packet, got type=${serverPeerHeader.type}")
            }
            if (serverPeerHeader.payloadSize < 16) {
                throw IOException("Invalid PEER_INFO encrypted payload size: ${serverPeerHeader.payloadSize}")
            }
            val encryptedPeer = ByteArray(serverPeerHeader.payloadSize)
            dataIn.readFully(encryptedPeer)
            val decryptedPeer = try {
                cipher.decrypt(encryptedPeer)
            } catch (e: Exception) {
                throw IOException("配对码校验失败或对端加密数据损坏", e)
            }
            return AdbPeerInfo.decodeFixed(decryptedPeer)
        }

        fun writePacket(output: OutputStream, type: Int, payload: ByteArray) {
            val header = PairingPacketHeader(
                version = PairingPacketHeader.CURRENT_VERSION,
                type = type,
                payloadSize = payload.size,
            ).encode()
            output.write(header)
            output.write(payload)
            output.flush()
        }

        /**
         * 通过反射尝试调用 Android Conscrypt 的 `Conscrypt.exportKeyingMaterial`（API 30+ 系统内置），
         * 纯 JVM 或不支持环境优雅返回 null。
         */
        private fun tryExportTlsKeyingMaterial(socket: SSLSocket): ByteArray? = runCatching {
            val conscryptClass = Class.forName("com.android.org.conscrypt.Conscrypt")
            val method = conscryptClass.getMethod(
                "exportKeyingMaterial",
                SSLSocket::class.java,
                String::class.java,
                ByteArray::class.java,
                Int::class.javaPrimitiveType,
            )
            method.invoke(null, socket, TLS_EXPORTER_LABEL, null, TLS_EXPORTER_LENGTH) as? ByteArray
        }.getOrNull()
    }
}
