package com.xaxaxax.moonclicker.engine

import com.xaxaxax.moonclicker.script.ScriptCancellationToken
import com.xaxaxax.moonclicker.script.ScriptHttpClient
import com.xaxaxax.moonclicker.script.ScriptKvStore
import com.xaxaxax.moonclicker.script.ScriptWebSocketClient
import com.xaxaxax.moonclicker.security.SecretCipher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

class EngineNetworkAndKvHardeningTest {

    private val noopCipher = object : SecretCipher {
        override val isHardwareBackedOrActive: Boolean = false
        override fun encrypt(plaintext: String): String = plaintext
        override fun decrypt(payload: String): String = payload
        override fun isEncrypted(value: String): Boolean = false
    }

    @Test
    fun cancellationTokenIsolatesDuplicateListenersAndExceptions() {
        val token = ScriptCancellationToken()
        val calls = AtomicInteger(0)
        val sameLambda: () -> Unit = { calls.incrementAndGet() }

        val reg1 = token.register(sameLambda)
        val reg2 = token.register(sameLambda)
        val reg3 = token.register { throw IllegalStateException("boom") }
        assertEquals(3, token.activeListenerCount())

        // 关闭第一个句柄不应误注销第二个相同引用的监听器
        reg1.close()
        assertEquals(2, token.activeListenerCount())

        token.cancel()
        assertTrue(token.isCancelled)
        assertEquals(0, token.activeListenerCount())
        assertEquals(1, calls.get())

        reg2.close()
        reg3.close()
    }

    @Test
    fun httpClientGuardsCookieJarSizeMaxAgeOverflowAndSingleLabelDomain() {
        val scriptDir = Files.createTempDirectory("http_guard").toFile()
        try {
            // 1. 超大 Cookie 罐文件（>2MB）应跳过读取而不 OOM
            val cookieFile = File(scriptDir, ScriptHttpClient.COOKIE_FILE_NAME)
            cookieFile.writeBytes(ByteArray((ScriptHttpClient.MAX_COOKIE_FILE_BYTES + 64).toInt()) { ' '.code.toByte() })
            val oversizedClient = ScriptHttpClient(scriptDir = scriptDir, maxMemoryBodyBytes = 0L, maxDownloadBytes = 0L)
            assertTrue(oversizedClient.listCookies().isEmpty())
            cookieFile.delete()

            // 2. 通过本地回环 HTTP 服务验证 Max-Age 溢出钳制与非法单标签 Domain=com 拦截
            ServerSocket(0).use { server ->
                val port = server.localPort
                val serverThread = Thread {
                    server.accept().use { sock ->
                        val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                        while (true) {
                            val line = reader.readLine() ?: break
                            if (line.isEmpty()) break
                        }
                        val resp = buildString {
                            append("HTTP/1.1 200 OK\r\n")
                            append("Content-Length: 2\r\n")
                            append("Set-Cookie: sid=abc; Max-Age=9223372036854775807; Path=/\r\n")
                            append("Set-Cookie: bad=1; Domain=com; Path=/\r\n")
                            append("Connection: close\r\n\r\n")
                            append("ok")
                        }
                        sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                        sock.getOutputStream().flush()
                    }
                }.apply { isDaemon = true; start() }

                val now = 1_700_000_000_000L
                val client = ScriptHttpClient(scriptDir = scriptDir, nowMs = { now })
                val respJson = client.execute("GET", "http://127.0.0.1:$port/test")
                serverThread.join(2000)

                assertTrue("expected ok HTTP response: $respJson", respJson.contains("\"ok\":true"))
                val cookies = client.listCookies()
                assertEquals(1, cookies.size)
                assertEquals("sid", cookies[0].name)
                assertEquals(now + ScriptHttpClient.MAX_COOKIE_AGE_SECONDS * 1000L, cookies[0].expiresAtMs)
            }
        } finally {
            scriptDir.deleteRecursively()
        }
    }

    @Test
    fun webSocketClientClampsLimitsRejectsFake101AndRejectsOrphanContinuation() {
        // 1. 非正数构造参数钳制，不抛 LinkedBlockingQueue(0) 异常
        val wsClient = ScriptWebSocketClient(
            maxConnections = 0,
            maxQueueSize = 0,
            maxFrameBytes = 0,
            maxRetainedClosedConnections = -5,
        )

        // 2. 伪造含 " 101 " 的 200 响应行必须被握手校验拒绝
        ServerSocket(0).use { server ->
            val port = server.localPort
            val t = Thread {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                    }
                    val resp = "HTTP/1.1 200 OK 101 Fake\r\nConnection: close\r\n\r\n"
                    sock.getOutputStream().write(resp.toByteArray(StandardCharsets.UTF_8))
                    sock.getOutputStream().flush()
                }
            }.apply { isDaemon = true; start() }

            val connectResp = String(wsClient.dispatch("connect", "ws://127.0.0.1:$port/ws"), StandardCharsets.UTF_8)
            t.join(2000)
            assertTrue("expected fake 101 rejected: $connectResp", connectResp.contains("\"ok\":false"))
        }

        // 3. 合法握手后收到孤立续帧（opcode=0 且无前置分片）应立即报错关闭连接
        ServerSocket(0).use { server ->
            val port = server.localPort
            val t = Thread {
                server.accept().use { sock ->
                    val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                    var secKey = ""
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                            secKey = line.substringAfter(':').trim()
                        }
                    }
                    val accept = ScriptWebSocketClient.computeAcceptKey(secKey)
                    val handshake = "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n"
                    val out = sock.getOutputStream()
                    out.write(handshake.toByteArray(StandardCharsets.UTF_8))
                    // 发送 FIN=1, opcode=0x0 (CONTINUATION), payload="hi"
                    out.write(byteArrayOf(0x80.toByte(), 0x02, 'h'.code.toByte(), 'i'.code.toByte()))
                    out.flush()
                    Thread.sleep(300)
                }
            }.apply { isDaemon = true; start() }

            val connectResp = String(wsClient.dispatch("connect", "ws://127.0.0.1:$port/ws"), StandardCharsets.UTF_8)
            assertTrue("expected connect ok: $connectResp", connectResp.contains("\"ok\":true"))
            val id = Regex("\"id\":\"([^\"]+)\"").find(connectResp)!!.groupValues[1]

            // 等待后台读循环处理孤立续帧并进入 error 状态
            val recvResp = String(wsClient.dispatch("recv", id, "1000"), StandardCharsets.UTF_8)
            t.join(2000)
            val statusResp = String(wsClient.dispatch("status", id), StandardCharsets.UTF_8)
            assertTrue("expected closed/error on orphan continuation: recv=$recvResp status=$statusResp", statusResp.contains("\"state\":\"error\""))
            wsClient.close()
        }
    }

    @Test
    fun kvStoreEnforcesSizeCapsAndIsolatesOnDefaultRemovedCallback() {
        val scriptDir = Files.createTempDirectory("kv_guard").toFile()
        try {
            val store = ScriptKvStore(scriptDir = scriptDir, globalBaseDir = null, secretCipher = noopCipher)

            // 1. 超大值写入被拒绝并返回结构化错误
            val hugeVal = "\"" + "x".repeat(ScriptKvStore.MAX_VALUE_BYTES + 16) + "\""
            val setHuge = String(
                store.dispatch("set", null, "big", hugeVal.toByteArray(StandardCharsets.UTF_8)),
                StandardCharsets.UTF_8,
            )
            assertTrue("expected oversized value rejected: $setHuge", setHuge.contains("\"ok\":false"))

            // 2. 正常写入后，即使 onDefaultRemoved 回调抛异常，remove 仍返回 ok=true 且键已删除
            store.setRaw(null, "k1", "\"v1\"")
            val removeResp = String(
                store.dispatch("remove", null, "k1", null) { throw RuntimeException("observer failure") },
                StandardCharsets.UTF_8,
            )
            assertTrue("remove should succeed despite callback throw: $removeResp", removeResp.contains("\"ok\":true") && removeResp.contains("\"removed\":true"))
            assertNull(store.getRaw(null, "k1"))

            // 3. 磁盘 KV 文件超过 8MB 上限时安全跳过读取
            val kvFile = store.resolveFile(null)!!
            kvFile.writeBytes(ByteArray((ScriptKvStore.MAX_KV_FILE_BYTES + 64).toInt()) { ' '.code.toByte() })
            val freshStore = ScriptKvStore(scriptDir = scriptDir, globalBaseDir = null, secretCipher = noopCipher)
            assertFalse(freshStore.has(null, "k1"))
        } finally {
            scriptDir.deleteRecursively()
        }
    }
}
