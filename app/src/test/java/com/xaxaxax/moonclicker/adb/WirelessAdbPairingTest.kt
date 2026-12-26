package com.xaxaxax.moonclicker.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.Signature
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

/**
 * M9-1 端到端契约单测：
 * 1. AdbKeyStore 密钥生成、PKCS#12 持久化跨实例重载、AOSP 524B android_pubkey 结构与签名、对称清理；
 * 2. AdbMdnsEndpointRegistry 本机地址过滤、端口边界校验、去重与对称清空；
 * 3. PairingPacketHeader / AdbPeerInfo / AdbPairingCipher(HKDF+AES-128-GCM) / Ed25519Spake2；
 * 4. AdbPairingClient 端到端本地回环 TLS + SPAKE2 + 加密 PeerInfo 配对（正确配对码成功、错误配对码拒绝）。
 */
class WirelessAdbPairingTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `AdbKeyStore persists RSA-2048 keypair, encodes 524B android_pubkey, signs token, and clears symmetrically`() {
        val ksFile = File(tempFolder.root, "wireless_adb_key.p12")
        val orphanTmp = File(tempFolder.root, "wireless_adb_key.p12.tmp").apply { writeText("stale") }

        val store = AdbKeyStore(ksFile)
        val first = store.getOrCreate()
        assertFalse("Orphan .tmp should be cleaned on getOrCreate", orphanTmp.exists())
        assertTrue(store.hasPersistedKey())

        // 验证 AOSP android_pubkey 524 字节小端结构
        val parts = first.adbPublicKeyLine.split(' ')
        assertEquals(2, parts.size)
        assertEquals(AdbKeyStore.DEFAULT_KEY_LABEL, parts[1])
        val decoded = Base64.getDecoder().decode(parts[0])
        assertEquals(AdbKeyStore.ANDROID_PUBKEY_ENCODED_SIZE, decoded.size)
        val buf = ByteBuffer.wrap(decoded).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(AdbKeyStore.ANDROID_PUBKEY_MODULUS_WORDS, buf.int)
        buf.position(decoded.size - 4)
        assertEquals(first.rsaPublicKey.publicExponent.toInt(), buf.int)

        // 验证 AUTH 令牌签名可被公钥验签
        val challenge = ByteArray(20) { (it + 1).toByte() }
        val sig = first.signAdbAuthToken(challenge)
        val verifier = Signature.getInstance("NONEwithRSA").apply {
            initVerify(first.rsaPublicKey)
            update(
                byteArrayOf(
                    0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e,
                    0x03, 0x02, 0x1a, 0x05, 0x00, 0x04, 0x14,
                ),
            )
            update(challenge)
        }
        assertTrue(verifier.verify(sig))

        // 重建实例应复用同一持久化密钥指纹
        val reloaded = AdbKeyStore(ksFile).getOrCreate()
        assertEquals(first.sha256Fingerprint, reloaded.sha256Fingerprint)
        assertEquals(first.adbPublicKeyLine, reloaded.adbPublicKeyLine)

        // 对称清理
        assertTrue(store.clearKey())
        assertFalse(store.hasPersistedKey())
    }

    @Test
    fun `AdbMdnsEndpointRegistry filters local addresses, validates ports, and clears symmetrically`() {
        var now = 1000L
        val registry = AdbMdnsEndpointRegistry(
            localAddressesProvider = { setOf("127.0.0.1", "192.168.1.55") },
            clockMs = { now++ },
        )

        // 非法端口与非本机地址必须拒绝
        assertFalse(registry.onServiceResolved(AdbMdnsServiceKind.PAIRING, "adb-1", "127.0.0.1", 0))
        assertFalse(registry.onServiceResolved(AdbMdnsServiceKind.PAIRING, "adb-1", "127.0.0.1", 70000))
        assertFalse(registry.onServiceResolved(AdbMdnsServiceKind.PAIRING, "adb-1", "8.8.8.8", 37123))
        assertNull(registry.pairingEndpoint.value)

        // 合法本机地址接受
        assertTrue(registry.onServiceResolved(AdbMdnsServiceKind.PAIRING, "adb-pair", "192.168.1.55", 37123))
        assertTrue(registry.onServiceResolved(AdbMdnsServiceKind.CONNECT, "adb-conn", "127.0.0.1", 41234))
        assertEquals(37123, registry.pairingEndpoint.value?.port)
        assertEquals(41234, registry.connectEndpoint.value?.port)

        // 移除与清空
        assertTrue(registry.onServiceLost(AdbMdnsServiceKind.PAIRING, "adb-pair"))
        assertNull(registry.pairingEndpoint.value)
        assertNotNull(registry.connectEndpoint.value)
        registry.clear()
        assertNull(registry.connectEndpoint.value)
        assertTrue(registry.snapshot().isEmpty())
    }

    @Test
    fun `Ed25519Spake2 and AdbPairingCipher derive identical secret on matching password and diverge on mismatch`() {
        val client = Ed25519Spake2(Spake2Role.CLIENT)
        val server = Ed25519Spake2(Spake2Role.SERVER)
        val cMsg = client.generateMessage("123456".toByteArray())
        val sMsg = server.generateMessage("123456".toByteArray())
        assertEquals(32, cMsg.size)
        assertEquals(32, sMsg.size)

        val cSecret = client.processMessage(sMsg)
        val sSecret = server.processMessage(cMsg)
        assertArrayEquals(cSecret, sSecret)

        // AES-128-GCM 双向加解密往返
        val cCipher = AdbPairingCipher(cSecret)
        val sCipher = AdbPairingCipher(sSecret)
        val pt = "hello-wireless-adb".toByteArray()
        val ct = cCipher.encrypt(pt)
        assertArrayEquals(pt, sCipher.decrypt(ct))

        // 密码不匹配时派生的共享密钥必须完全不同
        val badClient = Ed25519Spake2(Spake2Role.CLIENT)
        val goodServer = Ed25519Spake2(Spake2Role.SERVER)
        val badCMsg = badClient.generateMessage("000000".toByteArray())
        val goodSMsg = goodServer.generateMessage("123456".toByteArray())
        val badSecret = badClient.processMessage(goodSMsg)
        val goodSecret = goodServer.processMessage(badCMsg)
        assertFalse(badSecret.contentEquals(goodSecret))
    }

    @Test
    fun `PairingPacketHeader rejects unsupported version and oversized payload`() {
        val badVersion = byteArrayOf(2, 0, 0, 0, 0, 10)
        val err1 = runCatching { PairingPacketHeader.readFrom(ByteArrayInputStream(badVersion)) }.exceptionOrNull()
        assertTrue(err1 is IOException)

        val oversized = ByteBuffer.allocate(6).order(ByteOrder.BIG_ENDIAN)
            .put(1).put(0).putInt(PairingPacketHeader.MAX_PAYLOAD_SIZE + 1).array()
        val err2 = runCatching { PairingPacketHeader.readFrom(ByteArrayInputStream(oversized)) }.exceptionOrNull()
        assertTrue(err2 is IOException)
    }

    @Test
    fun `AdbPairingClient completes end-to-end TLS SPAKE2 pairing on loopback and rejects wrong PIN`() {
        val clientStore = AdbKeyStore(File(tempFolder.root, "client_adb.p12"))
        val serverStore = AdbKeyStore(File(tempFolder.root, "server_adb.p12"))
        val serverMaterial = serverStore.getOrCreate()

        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(serverMaterial.keyStore, serverMaterial.password)
        }
        val serverSslCtx = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, null)
        }

        // 测试 1：正确 6 位配对码成功完成 TLS + SPAKE2 + 加密 PeerInfo 交换
        runMockPairingServer(serverSslCtx, serverPin = "654321", serverGuid = "adb-device-guid-test") { port ->
            val client = AdbPairingClient(
                keyStore = clientStore,
                exportKeyingMaterialProvider = { null },
            )
            val result = client.pair("127.0.0.1", port, "654321")
            assertTrue("Expected Success, got $result", result is AdbPairingResult.Success)
            val ok = result as AdbPairingResult.Success
            assertEquals("adb-device-guid-test", ok.peerGuid)
            assertEquals(port, ok.port)
            assertNotEquals("", ok.keyFingerprint)
        }

        // 测试 2：错误配对码在 AES-128-GCM 校验阶段失败
        runMockPairingServer(serverSslCtx, serverPin = "654321", serverGuid = "adb-device-guid-test") { port ->
            val client = AdbPairingClient(
                keyStore = clientStore,
                exportKeyingMaterialProvider = { null },
            )
            val result = client.pair("127.0.0.1", port, "111111")
            assertTrue("Expected Failed on wrong PIN, got $result", result is AdbPairingResult.Failed)
        }

        // 测试 3：非法格式配对码前置拦截
        val invalid = AdbPairingClient(clientStore).pair("127.0.0.1", 37123, "abc")
        assertTrue(invalid is AdbPairingResult.Failed)
    }

    private fun runMockPairingServer(
        sslCtx: SSLContext,
        serverPin: String,
        serverGuid: String,
        block: (port: Int) -> Unit,
    ) {
        val serverSocket = sslCtx.serverSocketFactory.createServerSocket(0) as SSLServerSocket
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit {
            serverSocket.accept().use { socket ->
                val dataIn = DataInputStream(socket.inputStream)
                val out = socket.outputStream
                val cHeader = PairingPacketHeader.readFrom(dataIn)
                val cMsg = ByteArray(cHeader.payloadSize).also { dataIn.readFully(it) }

                val spake2 = Ed25519Spake2(Spake2Role.SERVER)
                val sMsg = spake2.generateMessage(serverPin.toByteArray(Charsets.UTF_8))
                AdbPairingClient.writePacket(out, PairingPacketHeader.TYPE_SPAKE2_MSG, sMsg)

                val secret = spake2.processMessage(cMsg)
                val cipher = AdbPairingCipher(secret)

                val cPeerHeader = PairingPacketHeader.readFrom(dataIn)
                val cPeerEnc = ByteArray(cPeerHeader.payloadSize).also { dataIn.readFully(it) }
                val sPeerInfo = AdbPeerInfo(AdbPeerInfo.TYPE_ADB_DEVICE_GUID, serverGuid.toByteArray(Charsets.UTF_8))
                AdbPairingClient.writePacket(out, PairingPacketHeader.TYPE_PEER_INFO, cipher.encrypt(sPeerInfo.encodeFixed()))
                // 服务端也尝试解密客户端 PeerInfo
                runCatching { cipher.decrypt(cPeerEnc) }
            }
        }
        try {
            block(serverSocket.localPort)
        } finally {
            runCatching { future.get(5, TimeUnit.SECONDS) }
            runCatching { serverSocket.close() }
            executor.shutdownNow()
        }
    }
}
