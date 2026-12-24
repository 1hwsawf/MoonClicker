package com.xaxaxax.moonclicker.script

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

class ScriptWebSocketClientTest {

    private lateinit var serverSocket: ServerSocket
    private lateinit var client: ScriptWebSocketClient
    private val capturedAuthHeader = AtomicReference<String>("")
    private val pongReceivedLatch = CountDownLatch(1)
    private val closeReceivedLatch = CountDownLatch(1)
    @Volatile private var serverRunning = true
    private var serverThread: Thread? = null

    @Before
    fun setUp() {
        client = ScriptWebSocketClient()
        serverSocket = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        serverThread = Thread({
            while (serverRunning) {
                val sock = try {
                    serverSocket.accept()
                } catch (_: Exception) {
                    break
                }
                Thread({ handleServerClient(sock) }, "test-ws-peer").apply {
                    isDaemon = true
                    start()
                }
            }
        }, "test-ws-server").apply {
            isDaemon = true
            start()
        }
    }

    @After
    fun tearDown() {
        serverRunning = false
        client.close()
        runCatching { serverSocket.close() }
    }

    private fun wsUrl(): String = "ws://127.0.0.1:${serverSocket.localPort}/ws"

    private fun dispatch(
        action: String,
        arg1: String? = null,
        arg2: String? = null,
        arg3: String? = null,
        token: ScriptCancellationToken? = null,
    ): String = String(client.dispatch(action, arg1, arg2, arg3, token), StandardCharsets.UTF_8)

    @Test
    fun connectSendRecvPingAndGracefulClose() {
        val connectResp = dispatch(
            "connect",
            wsUrl(),
            "{\"Authorization\":\"Bearer test-token\"}",
            "3000",
        )
        assertTrue("connect failed: $connectResp", connectResp.contains("\"ok\":true"))
        val id = extractId(connectResp)
        assertEquals("Bearer test-token", capturedAuthHeader.get())

        // 验证多字节 UTF-8 与 >125 字节长帧（16-bit 长度编码）双向回显
        val longMsg = "你好MoonClicker🚀-" + "A".repeat(200)
        val sendResp = dispatch("send", id, longMsg)
        assertTrue(sendResp.contains("\"sent\":true"))

        val recvResp = dispatch("recv", id, "3000")
        assertTrue("recv failed: $recvResp", recvResp.contains("\"hasMessage\":true"))
        assertTrue(recvResp.contains(longMsg))

        // 验证服务端发送 Ping 时客户端自动回复 Pong
        assertTrue(dispatch("send", id, "CMD_PING_ME").contains("\"sent\":true"))
        assertTrue("client did not auto-reply Pong", pongReceivedLatch.await(3, TimeUnit.SECONDS))

        val statusResp = dispatch("status", id)
        assertTrue(statusResp.contains("\"state\":\"open\""))
        assertTrue(statusResp.contains("\"sentCount\":2"))

        val closeResp = dispatch("close", id, "1000", "bye")
        assertTrue(closeResp.contains("\"closed\":true"))
        assertTrue("server did not receive close frame", closeReceivedLatch.await(3, TimeUnit.SECONDS))
    }

    @Test
    fun recvSupportsTimeoutAndCancellationToken() {
        val connectResp = dispatch("connect", wsUrl())
        val id = extractId(connectResp)

        val timeoutResp = dispatch("recv", id, "120")
        assertTrue("expected timeout: $timeoutResp", timeoutResp.contains("\"timeout\":true"))

        val token = ScriptCancellationToken()
        Thread {
            Thread.sleep(80)
            token.cancel()
        }.start()
        val cancelResp = dispatch("recv", id, "5000", null, token)
        assertTrue("expected cancelled: $cancelResp", cancelResp.contains("\"cancelled\":true"))

        val closeAllResp = dispatch("close_all")
        assertTrue(closeAllResp.contains("\"closedCount\":1"))
    }

    @Test
    fun invalidSchemeAndUnknownIdReturnStructuredErrors() {
        val badScheme = dispatch("connect", "http://127.0.0.1:${serverSocket.localPort}/ws")
        assertTrue(badScheme.contains("\"ok\":false"))

        val missingId = dispatch("send", "ws-999", "hi")
        assertTrue(missingId.contains("\"ok\":false"))

        val badAction = dispatch("non_existent")
        assertTrue(badAction.contains("\"ok\":false"))
    }

    private fun handleServerClient(sock: Socket) {
        sock.use { s ->
            val bin = BufferedInputStream(s.getInputStream())
            val out = s.getOutputStream()
            var secKey = ""
            while (true) {
                val line = readLine(bin) ?: return
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase()
                    val value = line.substring(colon + 1).trim()
                    if (name == "sec-websocket-key") secKey = value
                    if (name == "authorization") capturedAuthHeader.set(value)
                }
            }
            val accept = ScriptWebSocketClient.computeAcceptKey(secKey)
            val resp = "HTTP/1.1 101 Switching Protocols\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Accept: $accept\r\n\r\n"
            out.write(resp.toByteArray(StandardCharsets.UTF_8))
            out.flush()

            val din = DataInputStream(bin)
            while (serverRunning) {
                val b0 = try {
                    din.readUnsignedByte()
                } catch (_: Exception) {
                    break
                }
                val b1 = din.readUnsignedByte()
                val opcode = b0 and 0x0F
                val masked = (b1 and 0x80) != 0
                var len = (b1 and 0x7F).toLong()
                if (len == 126L) len = din.readUnsignedShort().toLong()
                else if (len == 127L) len = din.readLong()
                val mask = if (masked) ByteArray(4).also { din.readFully(it) } else null
                val payload = ByteArray(len.toInt())
                if (payload.isNotEmpty()) {
                    din.readFully(payload)
                    if (mask != null) {
                        for (i in payload.indices) {
                            payload[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                        }
                    }
                }
                when (opcode) {
                    0x1 -> {
                        val text = String(payload, StandardCharsets.UTF_8)
                        if (text == "CMD_PING_ME") {
                            writeUnmaskedServerFrame(out, 0x9, "hb".toByteArray(StandardCharsets.UTF_8))
                        } else {
                            writeUnmaskedServerFrame(out, 0x1, payload)
                        }
                    }
                    0xA -> pongReceivedLatch.countDown()
                    0x8 -> {
                        closeReceivedLatch.countDown()
                        writeUnmaskedServerFrame(out, 0x8, payload)
                        break
                    }
                }
            }
        }
    }

    private fun writeUnmaskedServerFrame(out: OutputStream, opcode: Int, payload: ByteArray) {
        val header = ByteArrayOutputStream(10)
        header.write(0x80 or (opcode and 0x0F))
        val len = payload.size
        when {
            len <= 125 -> header.write(len)
            len <= 0xFFFF -> {
                header.write(126)
                header.write((len ushr 8) and 0xFF)
                header.write(len and 0xFF)
            }
            else -> {
                header.write(127)
                for (shift in 56 downTo 0 step 8) {
                    header.write(((len.toLong() ushr shift) and 0xFFL).toInt())
                }
            }
        }
        out.write(header.toByteArray())
        out.write(payload)
        out.flush()
    }

    private fun readLine(bin: BufferedInputStream): String? {
        val buf = ByteArrayOutputStream()
        var prev = -1
        while (true) {
            val b = bin.read()
            if (b == -1) return if (buf.size() == 0) null else String(buf.toByteArray(), StandardCharsets.UTF_8)
            if (b == '\n'.code) {
                val bytes = buf.toByteArray()
                val end = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                return String(bytes, 0, end, StandardCharsets.UTF_8)
            }
            buf.write(b)
            prev = b
        }
    }

    private fun extractId(json: String): String {
        val match = Regex("\"id\":\"([^\"]+)\"").find(json)
        assertTrue("No id in $json", match != null)
        return match!!.groupValues[1]
    }
}
