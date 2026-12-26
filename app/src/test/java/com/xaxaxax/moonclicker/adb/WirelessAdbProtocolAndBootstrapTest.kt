package com.xaxaxax.moonclicker.adb

import android.os.IBinder
import io.mockk.mockk
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket

/**
 * M9-2 端到端契约单测：
 * 1. AdbMessage 24B 帧编解码、Magic/Checksum 校验与超限负载拒绝；
 * 2. AdbProtocolClient 端到端本地回环：
 *    - Android 10 兼容模式（CNXN -> AUTH(TOKEN/SIGNATURE) -> CNXN -> shell 有界流读与对称 CLSE）；
 *    - Android 11+ 无线调试 TLS 升级模式（CNXN -> A_STLS -> TLS 握手 -> CNXN -> shell）；
 * 3. WirelessAdbCommands 防 Shell 注入校验、WirelessAdbBinderReceiver 恒定时间令牌验证；
 * 4. WirelessAdbBootstrapper 端到端自举拉起与对称停止。
 */
class WirelessAdbProtocolAndBootstrapTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `AdbMessage validates magic, checksum, and rejects oversized payload`() {
        val original = AdbMessage(AdbMessage.A_OPEN, 7, 0, "shell:id\u0000".toByteArray())
        val parsed = AdbMessage.readFrom(ByteArrayInputStream(original.encode()))
        assertEquals(AdbMessage.A_OPEN, parsed.command)
        assertEquals(7, parsed.arg0)
        assertEquals("shell:id", parsed.dataAsUtf8())

        // 破坏 magic 字段必须抛 IOException
        val badMagic = original.encode().also { it[20] = (it[20].toInt() xor 0xFF).toByte() }
        assertTrue(runCatching { AdbMessage.readFrom(ByteArrayInputStream(badMagic)) }.exceptionOrNull() is IOException)

        // 破坏 payload 校验和必须抛 IOException
        val badChecksum = original.encode().also { it[24] = (it[24].toInt() xor 0x01).toByte() }
        assertTrue(runCatching { AdbMessage.readFrom(ByteArrayInputStream(badChecksum)) }.exceptionOrNull() is IOException)

        // 超限负载长度必须抛 IOException
        val huge = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(AdbMessage.A_WRTE)
            .putInt(1).putInt(1)
            .putInt(AdbMessage.MAX_DATA_BYTES + 1)
            .putInt(0)
            .putInt(AdbMessage.A_WRTE xor -1)
            .array()
        assertTrue(runCatching { AdbMessage.readFrom(ByteArrayInputStream(huge)) }.exceptionOrNull() is IOException)
    }

    @Test
    fun `AdbProtocolClient handles legacy RSA AUTH handshake and bounded shell execution`() {
        val store = AdbKeyStore(File(tempFolder.root, "legacy_adb.p12"))
        val material = store.getOrCreate()
        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit {
            server.accept().use { socket ->
                val inp = socket.inputStream
                val out = socket.outputStream
                val cnxn = AdbMessage.readFrom(inp)
                assertEquals(AdbMessage.A_CNXN, cnxn.command)

                // 发 AUTH TOKEN
                val token = ByteArray(20) { (it + 3).toByte() }
                out.write(AdbMessage(AdbMessage.A_AUTH, AdbMessage.AUTH_TYPE_TOKEN, 0, token).encode())
                out.flush()

                // 收 SIGNATURE 并回复 CNXN
                val sigMsg = AdbMessage.readFrom(inp)
                assertEquals(AdbMessage.A_AUTH, sigMsg.command)
                assertEquals(AdbMessage.AUTH_TYPE_SIGNATURE, sigMsg.arg0)
                assertTrue(sigMsg.data.isNotEmpty())
                out.write(AdbMessage(AdbMessage.A_CNXN, AdbMessage.A_VERSION, 1024 * 1024, "device::ro.product.model=Test\u0000".toByteArray()).encode())
                out.flush()

                // 收 shell:id 并回 OKAY + WRTE + CLSE
                val openMsg = AdbMessage.readFrom(inp)
                assertEquals(AdbMessage.A_OPEN, openMsg.command)
                assertEquals("shell:id", openMsg.dataAsUtf8())
                val clientStreamId = openMsg.arg0
                val serverStreamId = 99
                out.write(AdbMessage(AdbMessage.A_OKAY, serverStreamId, clientStreamId).encode())
                out.write(AdbMessage(AdbMessage.A_WRTE, serverStreamId, clientStreamId, "uid=2000(shell) gid=2000(shell)\n".toByteArray()).encode())
                out.flush()
                val ack = AdbMessage.readFrom(inp)
                assertEquals(AdbMessage.A_OKAY, ack.command)
                out.write(AdbMessage(AdbMessage.A_CLSE, serverStreamId, clientStreamId).encode())
                out.flush()
            }
        }
        try {
            AdbProtocolClient(material).use { client ->
                val banner = client.connect("127.0.0.1", server.localPort, useTls = false)
                assertTrue(banner.contains("ro.product.model=Test"))
                val res = client.execShell("id")
                assertFalse(res.truncated)
                assertTrue(res.output.contains("uid=2000(shell)"))
            }
        } finally {
            runCatching { future.get(5, TimeUnit.SECONDS) }
            runCatching { server.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun `AdbProtocolClient upgrades to TLS via A_STLS and WirelessAdbBootstrapper bootstraps and stops cleanly`() {
        val clientStore = AdbKeyStore(File(tempFolder.root, "tls_client.p12"))
        val serverStore = AdbKeyStore(File(tempFolder.root, "tls_server.p12"))
        val serverMat = serverStore.getOrCreate()
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(serverMat.keyStore, serverMat.password)
        }
        val serverSslCtx = SSLContext.getInstance("TLS").apply {
            init(kmf.keyManagers, null, null)
        }

        val server = ServerSocket(0)
        val executor = Executors.newSingleThreadExecutor()
        val future = executor.submit {
            // 依次处理 2 次连接：1) bootstrap (id + startCmd), 2) stopRemoteServer
            repeat(2) {
                server.accept().use { plain ->
                    val cnxn = AdbMessage.readFrom(plain.inputStream)
                    assertEquals(AdbMessage.A_CNXN, cnxn.command)
                    plain.outputStream.write(AdbMessage(AdbMessage.A_STLS, AdbMessage.A_STLS_VERSION, 0).encode())
                    plain.outputStream.flush()
                    val clientStls = AdbMessage.readFrom(plain.inputStream)
                    assertEquals(AdbMessage.A_STLS, clientStls.command)

                    val sslSock = serverSslCtx.socketFactory.createSocket(
                        plain,
                        plain.inetAddress.hostAddress,
                        plain.port,
                        true,
                    ) as SSLSocket
                    sslSock.useClientMode = false
                    sslSock.startHandshake()

                    val sIn = sslSock.inputStream
                    val sOut = sslSock.outputStream
                    sOut.write(AdbMessage(AdbMessage.A_CNXN, AdbMessage.A_VERSION, 1024 * 1024, "device::tls-ok\u0000".toByteArray()).encode())
                    sOut.flush()

                    while (true) {
                        val open = runCatching { AdbMessage.readFrom(sIn, verifyChecksum = false) }.getOrNull() ?: break
                        if (open.command != AdbMessage.A_OPEN) break
                        val cmd = open.dataAsUtf8().removePrefix("shell:")
                        val reply = when {
                            cmd == "id" -> "uid=2000(shell)\n"
                            cmd.contains("WirelessAdbServerMain") -> "MC_PID=4242\n"
                            cmd.contains("MC_STOPPED") -> "MC_STOPPED=4242\n"
                            else -> "OK\n"
                        }
                        sOut.write(AdbMessage(AdbMessage.A_OKAY, 55, open.arg0).encode())
                        sOut.write(AdbMessage(AdbMessage.A_WRTE, 55, open.arg0, reply.toByteArray()).encode())
                        sOut.flush()
                        AdbMessage.readFrom(sIn, verifyChecksum = false) // OKAY
                        sOut.write(AdbMessage(AdbMessage.A_CLSE, 55, open.arg0).encode())
                        sOut.flush()
                    }
                }
            }
        }
        try {
            val bootstrapper = WirelessAdbBootstrapper(clientStore)
            val token = WirelessAdbCommands.generateHandshakeToken()
            val result = bootstrapper.connectAndBootstrap(
                host = "127.0.0.1",
                port = server.localPort,
                useTls = true,
                apkPath = "/data/app/com.xq.moonclicker/base.apk",
                appPackage = "com.xq.moonclicker",
                token = token,
            )
            assertTrue("Expected Success, got $result", result is WirelessAdbBootstrapResult.Success)
            val ok = result as WirelessAdbBootstrapResult.Success
            assertEquals(2000, ok.uid)
            assertEquals(4242, ok.serverPid)
            assertTrue(ok.deviceBanner.contains("tls-ok"))

            val stopRes = bootstrapper.stopRemoteServer("127.0.0.1", server.localPort, useTls = true)
            assertTrue(stopRes.isSuccess)
            assertEquals("MC_STOPPED=4242", stopRes.getOrNull())
        } finally {
            runCatching { future.get(5, TimeUnit.SECONDS) }
            runCatching { server.close() }
            executor.shutdownNow()
        }
    }

    @Test
    fun `WirelessAdbCommands blocks shell injection and WirelessAdbBinderReceiver verifies token`() = runBlocking {
        assertFalse(WirelessAdbCommands.isSafeApkPath("/data/app/a.apk; rm -rf /"))
        assertFalse(WirelessAdbCommands.isSafeApkPath("/data/../evil.apk"))
        assertFalse(WirelessAdbCommands.isSafePackageName("com.xq;id"))
        assertFalse(WirelessAdbCommands.isSafeToken("short"))
        assertTrue(WirelessAdbCommands.isSafeApkPath("/data/app/~~abc==/com.xq.moonclicker-1/base.apk"))
        assertFalse(WirelessAdbCommands.isSafeApkPath("/data/app/$(id)/base.apk"))
        assertTrue(WirelessAdbCommands.isSafeApkPath("/data/app/com.xq.moonclicker-1/base.apk"))

        val receiver = WirelessAdbBinderReceiver()
        val token = WirelessAdbCommands.generateHandshakeToken()
        val fakeBinder = mockk<IBinder>(relaxed = true)
        receiver.beginHandshake(token)

        assertFalse(receiver.deliverBinder("wrong-token-1234567890", fakeBinder))
        val deferred = async { receiver.awaitBinder(timeoutMs = 2_000L) }
        assertTrue(receiver.deliverBinder(token, fakeBinder))
        assertSame(fakeBinder, deferred.await())
        assertNotNull(receiver.currentBinder())

        receiver.reset()
        assertNull(receiver.currentBinder())
    }
}
