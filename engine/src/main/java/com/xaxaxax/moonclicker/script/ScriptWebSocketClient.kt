package com.xaxaxax.moonclicker.script

import timber.log.Timber
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLSocketFactory

/**
 * 面向 Lua `ws.*` 的 RFC 6455 WebSocket 实时通信客户端（M3-15，纯 Kotlin/JVM 零第三方依赖）：
 *
 * - **全生命周期对称**：`connect` ↔ `close` / `close_all` / `AutoCloseable.close()`，支持脚本强停时经由 [ScriptCancellationToken] 毫秒级唤醒并中断阻塞 `recv`，自动回收超限已关闭历史连接防内存泄漏。
 * - **完整 RFC 6455 协议**：`ws://` 与 `wss://` 握手（有界行长/头数校验 HTTP 101 与 `Sec-WebSocket-Accept`）、客户端强制 4 字节 Mask 掩码帧、7/16/64-bit 变长负载、控制帧规范校验（禁止分片与 >125B）、分片消息重组、自动回复 `Pong`、优雅 `Close` 帧与有界收件队列（防 OOM）。
 * - **可观测性**：`status` / `list` 查询连接状态、收发计数、队列积压与关闭码/错误原因，绝不静默吞异常。
 */
class ScriptWebSocketClient(
    private val secureRandom: SecureRandom = SecureRandom(),
    maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
    maxQueueSize: Int = DEFAULT_MAX_QUEUE_SIZE,
    maxFrameBytes: Int = DEFAULT_MAX_FRAME_BYTES,
    maxRetainedClosedConnections: Int = DEFAULT_MAX_RETAINED_CLOSED_CONNECTIONS,
) : AutoCloseable {

    private val effectiveMaxConnections: Int = maxConnections.coerceAtLeast(1)
    private val effectiveMaxQueueSize: Int = maxQueueSize.coerceAtLeast(1)
    private val effectiveMaxFrameBytes: Int = maxFrameBytes.coerceAtLeast(128)
    private val effectiveMaxRetainedClosedConnections: Int = maxRetainedClosedConnections.coerceAtLeast(0)

    private val idGenerator = AtomicLong(0L)
    private val connections = ConcurrentHashMap<String, WsConnection>()

    fun dispatch(
        action: String,
        arg1: String? = null,
        arg2: String? = null,
        arg3: String? = null,
        cancellationToken: ScriptCancellationToken? = null,
    ): ByteArray {
        val normalized = action.trim().lowercase(Locale.ROOT)
        return try {
            when (normalized) {
                "connect" -> handleConnect(
                    url = arg1 ?: return errorJson("ws.connect 缺少 url"),
                    headersJson = arg2,
                    timeoutMs = arg3?.trim()?.toIntOrNull() ?: DEFAULT_CONNECT_TIMEOUT_MS,
                    cancellationToken = cancellationToken,
                )

                "send" -> {
                    val id = arg1 ?: return errorJson("ws.send 缺少连接 id")
                    val message = arg2 ?: return errorJson("ws.send 缺少消息内容")
                    val conn = connections[id] ?: return errorJson("WebSocket 连接不存在：$id")
                    conn.sendText(message)
                    okJson("{\"id\":${escapeJson(id)},\"sent\":true}")
                }

                "ping" -> {
                    val id = arg1 ?: return errorJson("ws.ping 缺少连接 id")
                    val payload = arg2 ?: ""
                    val conn = connections[id] ?: return errorJson("WebSocket 连接不存在：$id")
                    conn.sendPing(payload.toByteArray(StandardCharsets.UTF_8))
                    okJson("{\"id\":${escapeJson(id)},\"pinged\":true}")
                }

                "recv" -> {
                    val id = arg1 ?: return errorJson("ws.recv 缺少连接 id")
                    val timeoutMs = (arg2?.trim()?.toLongOrNull() ?: DEFAULT_RECV_TIMEOUT_MS).coerceIn(0L, MAX_RECV_TIMEOUT_MS)
                    val conn = connections[id] ?: return errorJson("WebSocket 连接不存在：$id")
                    handleRecv(conn, timeoutMs, cancellationToken)
                }

                "poll" -> {
                    val id = arg1 ?: return errorJson("ws.poll 缺少连接 id")
                    val conn = connections[id] ?: return errorJson("WebSocket 连接不存在：$id")
                    val msg = conn.pollMessage()
                    if (msg != null) {
                        okJson("{\"hasMessage\":true,\"message\":${escapeJson(msg)},\"state\":${escapeJson(conn.stateLabel())}}")
                    } else {
                        okJson("{\"hasMessage\":false,\"message\":null,\"state\":${escapeJson(conn.stateLabel())}}")
                    }
                }

                "status" -> {
                    val id = arg1 ?: return errorJson("ws.status 缺少连接 id")
                    val conn = connections[id] ?: return errorJson("WebSocket 连接不存在：$id")
                    okJson(conn.toStatusJson())
                }

                "list" -> {
                    val items = connections.values.sortedBy { it.seq }.joinToString(",") { it.toStatusJson() }
                    okJson("{\"count\":${connections.size},\"connections\":[$items]}")
                }

                "close" -> {
                    val id = arg1 ?: return errorJson("ws.close 缺少连接 id")
                    val code = (arg2?.trim()?.toIntOrNull() ?: 1000).coerceIn(1000, 4999)
                    val reason = arg3 ?: ""
                    val conn = connections.remove(id)
                    if (conn == null) {
                        okJson("{\"id\":${escapeJson(id)},\"closed\":false}")
                    } else {
                        conn.closeGracefully(code, reason)
                        okJson("{\"id\":${escapeJson(id)},\"closed\":true}")
                    }
                }

                "close_all" -> {
                    val count = closeAllInternal()
                    okJson("{\"closedCount\":$count}")
                }

                "prune_closed" -> {
                    val pruned = pruneClosedConnections(retainLimit = 0)
                    okJson("{\"prunedCount\":$pruned}")
                }

                else -> errorJson("未知的 ws 操作：$action")
            }
        } catch (e: IllegalArgumentException) {
            Timber.w(e, "ws.$normalized invalid argument")
            errorJson(e.message ?: "参数非法")
        } catch (e: Exception) {
            Timber.w(e, "ws.$normalized failed")
            errorJson("ws.$normalized 执行失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    /** 回收已关闭的过期连接句柄，保留最近 [retainLimit] 条用于状态查询，防止长挂机重连导致内存持续增长。 */
    fun pruneClosedConnections(retainLimit: Int = effectiveMaxRetainedClosedConnections): Int {
        val closedList = connections.values
            .filter { !it.isOpen() }
            .sortedBy { it.seq }
        val overflow = closedList.size - retainLimit.coerceAtLeast(0)
        if (overflow <= 0) return 0
        var pruned = 0
        for (i in 0 until overflow) {
            val candidate = closedList[i]
            if (!candidate.isOpen() && connections.remove(candidate.id, candidate)) {
                pruned++
            }
        }
        return pruned
    }

    override fun close() {
        closeAllInternal()
    }

    private fun closeAllInternal(): Int {
        val snapshot = connections.keys.toList()
        var closed = 0
        for (id in snapshot) {
            val conn = connections.remove(id) ?: continue
            runCatching { conn.closeGracefully(1000, "client shutdown") }
                .onFailure { Timber.w(it, "ws close failed for $id") }
            closed++
        }
        return closed
    }

    private fun handleConnect(
        url: String,
        headersJson: String?,
        timeoutMs: Int,
        cancellationToken: ScriptCancellationToken?,
    ): ByteArray {
        if (cancellationToken?.isCancelled == true) {
            return errorJson("脚本已停止，取消建立 WebSocket 连接")
        }
        pruneClosedConnections()
        val activeOpen = connections.values.count { it.isOpen() }
        if (activeOpen >= effectiveMaxConnections) {
            return errorJson("WebSocket 并发连接数已达上限（$effectiveMaxConnections），请先关闭闲置连接")
        }

        val trimmedUrl = url.trim()
        if ('\r' in trimmedUrl || '\n' in trimmedUrl) {
            return errorJson("无效的 WebSocket URL（包含非法换行符）")
        }
        val uri = try {
            URI(trimmedUrl)
        } catch (e: Exception) {
            return errorJson("无效的 WebSocket URL：$url")
        }
        val scheme = uri.scheme?.lowercase(Locale.ROOT)
        if (scheme != "ws" && scheme != "wss") {
            return errorJson("仅支持 ws:// 或 wss:// 协议：$url")
        }
        val host = uri.host ?: return errorJson("WebSocket URL 缺少主机名：$url")
        val isTls = scheme == "wss"
        val port = if (uri.port > 0) uri.port else if (isTls) 443 else 80
        val pathAndQuery = buildString {
            append(if (uri.rawPath.isNullOrEmpty()) "/" else uri.rawPath)
            if (!uri.rawQuery.isNullOrEmpty()) {
                append('?')
                append(uri.rawQuery)
            }
        }

        val clampedTimeout = timeoutMs.coerceIn(500, 60_000)
        val rawSocket = Socket()
        val activeSocket = AtomicReference<Socket>(rawSocket)
        val cancelReg = cancellationToken?.register {
            runCatching { activeSocket.get().close() }.onFailure { Timber.w(it, "ws cancel close failed") }
        }
        try {
            rawSocket.connect(InetSocketAddress(host, port), clampedTimeout)
            val socket = if (isTls) {
                val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
                sslFactory.createSocket(rawSocket, host, port, true).also { activeSocket.set(it) }
            } else {
                rawSocket
            }
            socket.soTimeout = clampedTimeout
            socket.tcpNoDelay = true

            val keyBytes = ByteArray(16)
            secureRandom.nextBytes(keyBytes)
            val secKey = ScriptCryptoBridge.encodeBase64(keyBytes, urlSafe = false)
            val expectedAccept = computeAcceptKey(secKey)

            val hostHeader = if ((isTls && port == 443) || (!isTls && port == 80)) host else "$host:$port"
            val customHeaders = parseFlatJsonObject(headersJson)
            val req = StringBuilder().apply {
                append("GET ").append(pathAndQuery).append(" HTTP/1.1\r\n")
                append("Host: ").append(hostHeader).append("\r\n")
                append("Upgrade: websocket\r\n")
                append("Connection: Upgrade\r\n")
                append("Sec-WebSocket-Key: ").append(secKey).append("\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
                for ((k, v) in customHeaders) {
                    val lower = k.lowercase(Locale.ROOT)
                    if (lower !in RESERVED_HANDSHAKE_HEADERS && !k.contains('\r') && !k.contains('\n') && !v.contains('\r') && !v.contains('\n')) {
                        append(k).append(": ").append(v).append("\r\n")
                    }
                }
                append("\r\n")
            }

            val out = socket.getOutputStream()
            out.write(req.toString().toByteArray(StandardCharsets.UTF_8))
            out.flush()

            val bufferedIn = BufferedInputStream(socket.getInputStream())
            val statusLine = readHttpLine(bufferedIn, MAX_HANDSHAKE_LINE_BYTES)
                ?: throw IOException("WebSocket 握手失败：服务端提前关闭连接")
            if (!isSwitchingProtocolsStatus(statusLine)) {
                throw IOException("WebSocket 握手被拒绝：$statusLine")
            }

            val respHeaders = LinkedHashMap<String, String>()
            var headerCount = 0
            while (true) {
                val line = readHttpLine(bufferedIn, MAX_HANDSHAKE_LINE_BYTES)
                    ?: throw IOException("WebSocket 握手响应头不完整")
                if (line.isEmpty()) break
                headerCount++
                if (headerCount > MAX_HANDSHAKE_HEADERS) {
                    throw IOException("WebSocket 握手响应头数量超过上限（$MAX_HANDSHAKE_HEADERS）")
                }
                val colon = line.indexOf(':')
                if (colon > 0) {
                    val name = line.substring(0, colon).trim().lowercase(Locale.ROOT)
                    val value = line.substring(colon + 1).trim()
                    respHeaders[name] = value
                }
            }

            val actualAccept = respHeaders["sec-websocket-accept"]
            if (actualAccept != expectedAccept) {
                throw IOException("WebSocket 握手校验失败：Sec-WebSocket-Accept 不匹配")
            }

            // 握手成功后取消读超时，改由后台读取线程阻塞监听帧
            socket.soTimeout = 0
            val seq = idGenerator.incrementAndGet()
            val id = "ws-$seq"
            val conn = WsConnection(
                id = id,
                seq = seq,
                url = url,
                socket = socket,
                input = DataInputStream(bufferedIn),
                output = out,
                secureRandom = secureRandom,
                maxQueueSize = effectiveMaxQueueSize,
                maxFrameBytes = effectiveMaxFrameBytes,
            )
            connections[id] = conn
            conn.startReader()
            return okJson(conn.toStatusJson())
        } catch (e: Exception) {
            runCatching { activeSocket.get().close() }.onFailure { Timber.w(it, "ws cleanup close failed") }
            throw e
        } finally {
            cancelReg?.close()
        }
    }

    private fun handleRecv(
        conn: WsConnection,
        timeoutMs: Long,
        cancellationToken: ScriptCancellationToken?,
    ): ByteArray {
        val immediate = conn.pollMessage()
        if (immediate != null) {
            return okJson("{\"hasMessage\":true,\"timeout\":false,\"cancelled\":false,\"message\":${escapeJson(immediate)},\"state\":${escapeJson(conn.stateLabel())}}")
        }
        if (cancellationToken?.isCancelled == true) {
            return okJson("{\"hasMessage\":false,\"timeout\":false,\"cancelled\":true,\"message\":null,\"state\":${escapeJson(conn.stateLabel())}}")
        }
        if (!conn.isOpen()) {
            return okJson("{\"hasMessage\":false,\"timeout\":false,\"cancelled\":false,\"closed\":true,\"message\":null,\"state\":${escapeJson(conn.stateLabel())}}")
        }

        val deadlineNs = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs)
        val currentThread = Thread.currentThread()
        val cancelReg = cancellationToken?.register { currentThread.interrupt() }
        try {
            while (true) {
                if (cancellationToken?.isCancelled == true) {
                    return okJson("{\"hasMessage\":false,\"timeout\":false,\"cancelled\":true,\"message\":null,\"state\":${escapeJson(conn.stateLabel())}}")
                }
                val remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNs - System.nanoTime())
                if (remainingMs <= 0L) {
                    val lastCheck = conn.pollMessage()
                    if (lastCheck != null) {
                        return okJson("{\"hasMessage\":true,\"timeout\":false,\"cancelled\":false,\"message\":${escapeJson(lastCheck)},\"state\":${escapeJson(conn.stateLabel())}}")
                    }
                    return okJson("{\"hasMessage\":false,\"timeout\":true,\"cancelled\":false,\"message\":null,\"state\":${escapeJson(conn.stateLabel())}}")
                }
                val waitSliceMs = remainingMs.coerceAtMost(100L)
                val msg = conn.awaitMessage(waitSliceMs)
                if (msg != null) {
                    return okJson("{\"hasMessage\":true,\"timeout\":false,\"cancelled\":false,\"message\":${escapeJson(msg)},\"state\":${escapeJson(conn.stateLabel())}}")
                }
                if (!conn.isOpen()) {
                    val drained = conn.pollMessage()
                    return if (drained != null) {
                        okJson("{\"hasMessage\":true,\"timeout\":false,\"cancelled\":false,\"message\":${escapeJson(drained)},\"state\":${escapeJson(conn.stateLabel())}}")
                    } else {
                        okJson("{\"hasMessage\":false,\"timeout\":false,\"cancelled\":false,\"closed\":true,\"message\":null,\"state\":${escapeJson(conn.stateLabel())}}")
                    }
                }
            }
        } catch (_: InterruptedException) {
            val wasCancelled = cancellationToken?.isCancelled == true
            if (!wasCancelled) Thread.currentThread().interrupt()
            return okJson("{\"hasMessage\":false,\"timeout\":false,\"cancelled\":$wasCancelled,\"message\":null,\"state\":${escapeJson(conn.stateLabel())}}")
        } finally {
            cancelReg?.close()
            if (cancellationToken?.isCancelled == true) {
                Thread.interrupted()
            }
        }
    }

    private class WsConnection(
        val id: String,
        val seq: Long,
        val url: String,
        private val socket: Socket,
        private val input: DataInputStream,
        private val output: OutputStream,
        private val secureRandom: SecureRandom,
        private val maxQueueSize: Int,
        private val maxFrameBytes: Int,
    ) {
        private val open = AtomicBoolean(true)
        private val writeLock = Any()
        private val inbound = LinkedBlockingQueue<String>(maxQueueSize)
        private val sentCount = AtomicInteger(0)
        private val recvCount = AtomicInteger(0)
        private val droppedCount = AtomicInteger(0)
        @Volatile private var closeCode: Int = 0
        @Volatile private var closeReason: String = ""
        @Volatile private var lastError: String = ""
        private var readerThread: Thread? = null

        fun isOpen(): Boolean = open.get()

        fun stateLabel(): String = when {
            open.get() -> "open"
            lastError.isNotEmpty() -> "error"
            else -> "closed"
        }

        fun pollMessage(): String? = inbound.poll()

        fun awaitMessage(timeoutMs: Long): String? = inbound.poll(timeoutMs, TimeUnit.MILLISECONDS)

        fun startReader() {
            val t = Thread({ readLoop() }, "mc-ws-reader-$id")
            t.isDaemon = true
            readerThread = t
            t.start()
        }

        fun sendText(message: String) {
            if (!open.get()) throw IOException("WebSocket 连接已关闭：$id")
            val payload = message.toByteArray(StandardCharsets.UTF_8)
            if (payload.size > maxFrameBytes) {
                throw IllegalArgumentException("消息大小超过上限（${payload.size} > $maxFrameBytes 字节）")
            }
            writeFrame(OPCODE_TEXT, payload)
            sentCount.incrementAndGet()
        }

        fun sendPing(payload: ByteArray) {
            if (!open.get()) throw IOException("WebSocket 连接已关闭：$id")
            if (payload.size > 125) {
                throw IllegalArgumentException("WebSocket Ping 负载不能超过 125 字节")
            }
            writeFrame(OPCODE_PING, payload)
        }

        fun closeGracefully(code: Int, reason: String) {
            if (!open.compareAndSet(true, false)) {
                runCatching { socket.close() }.onFailure { Timber.w(it, "ws socket close failed") }
                return
            }
            closeCode = code
            closeReason = reason
            runCatching {
                val reasonBytes = reason.toByteArray(StandardCharsets.UTF_8).let {
                    if (it.size > 123) it.copyOf(123) else it
                }
                val payload = ByteArray(2 + reasonBytes.size)
                payload[0] = ((code ushr 8) and 0xFF).toByte()
                payload[1] = (code and 0xFF).toByte()
                System.arraycopy(reasonBytes, 0, payload, 2, reasonBytes.size)
                writeFrame(OPCODE_CLOSE, payload)
            }.onFailure { Timber.w(it, "ws send close frame failed for $id") }
            runCatching { socket.close() }.onFailure { Timber.w(it, "ws socket close failed for $id") }
        }

        private fun writeFrame(opcode: Int, payload: ByteArray) {
            synchronized(writeLock) {
                val header = ByteArrayOutputStream(14)
                header.write(0x80 or (opcode and 0x0F))
                val len = payload.size
                when {
                    len <= 125 -> header.write(0x80 or len)
                    len <= 0xFFFF -> {
                        header.write(0x80 or 126)
                        header.write((len ushr 8) and 0xFF)
                        header.write(len and 0xFF)
                    }
                    else -> {
                        header.write(0x80 or 127)
                        val lenLong = len.toLong()
                        for (shift in 56 downTo 0 step 8) {
                            header.write(((lenLong ushr shift) and 0xFFL).toInt())
                        }
                    }
                }
                val mask = ByteArray(4)
                secureRandom.nextBytes(mask)
                header.write(mask)
                val masked = ByteArray(len)
                for (i in 0 until len) {
                    masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
                }
                output.write(header.toByteArray())
                output.write(masked)
                output.flush()
            }
        }

        private fun readLoop() {
            val fragmentBuffer = ByteArrayOutputStream()
            var fragmentOpcode = -1
            try {
                while (open.get()) {
                    val b0 = input.readUnsignedByte()
                    val b1 = input.readUnsignedByte()
                    val fin = (b0 and 0x80) != 0
                    val opcode = b0 and 0x0F
                    val masked = (b1 and 0x80) != 0
                    var payloadLen = (b1 and 0x7F).toLong()
                    if (payloadLen == 126L) {
                        payloadLen = input.readUnsignedShort().toLong()
                    } else if (payloadLen == 127L) {
                        payloadLen = input.readLong()
                    }
                    val isControlFrame = (opcode and 0x08) != 0
                    if (isControlFrame && (!fin || payloadLen > 125L)) {
                        throw IOException("协议错误：控制帧不允许分片或超过 125 字节（opcode=$opcode, len=$payloadLen）")
                    }
                    if (payloadLen < 0L || payloadLen > maxFrameBytes.toLong()) {
                        throw IOException("收到非法或超大 WebSocket 帧（$payloadLen 字节）")
                    }
                    val maskKey = if (masked) ByteArray(4).also { input.readFully(it) } else null
                    val payload = ByteArray(payloadLen.toInt())
                    if (payload.isNotEmpty()) {
                        input.readFully(payload)
                        if (maskKey != null) {
                            for (i in payload.indices) {
                                payload[i] = (payload[i].toInt() xor maskKey[i and 3].toInt()).toByte()
                            }
                        }
                    }

                    when (opcode) {
                        OPCODE_PING -> {
                            runCatching { writeFrame(OPCODE_PONG, payload) }
                                .onFailure { Timber.w(it, "ws pong reply failed for $id") }
                        }
                        OPCODE_PONG -> {
                            // 心跳响应，无需入队
                        }
                        OPCODE_CLOSE -> {
                            if (payload.size >= 2) {
                                closeCode = ((payload[0].toInt() and 0xFF) shl 8) or (payload[1].toInt() and 0xFF)
                                if (payload.size > 2) {
                                    closeReason = String(payload, 2, payload.size - 2, StandardCharsets.UTF_8)
                                }
                            } else {
                                closeCode = 1005
                            }
                            if (open.compareAndSet(true, false)) {
                                runCatching { writeFrame(OPCODE_CLOSE, payload) }
                                    .onFailure { Timber.w(it, "ws close echo failed for $id") }
                            }
                            break
                        }
                        OPCODE_TEXT, OPCODE_BINARY -> {
                            if (fragmentOpcode >= 0) {
                                throw IOException("协议错误：上一个分片消息尚未完成即收到新的数据帧")
                            }
                            if (fin) {
                                enqueueMessage(opcode, payload)
                            } else {
                                fragmentBuffer.reset()
                                fragmentBuffer.write(payload)
                                fragmentOpcode = opcode
                            }
                        }
                        OPCODE_CONTINUATION -> {
                            if (fragmentOpcode < 0) {
                                throw IOException("协议错误：收到孤立的分片续帧")
                            }
                            if (fragmentBuffer.size().toLong() + payload.size.toLong() > maxFrameBytes.toLong()) {
                                throw IOException("分片重组消息超过上限（$maxFrameBytes 字节）")
                            }
                            fragmentBuffer.write(payload)
                            if (fin) {
                                val full = fragmentBuffer.toByteArray()
                                val op = fragmentOpcode
                                fragmentOpcode = -1
                                fragmentBuffer.reset()
                                enqueueMessage(op, full)
                            }
                        }
                    }
                }
            } catch (_: EOFException) {
                if (open.get()) {
                    closeCode = 1006
                    closeReason = "EOF"
                }
            } catch (e: IOException) {
                if (open.get()) {
                    lastError = e.message ?: "IO 错误"
                    Timber.w(e, "ws readLoop error for $id")
                }
            } finally {
                open.set(false)
                runCatching { socket.close() }.onFailure { Timber.w(it, "ws reader final close failed") }
            }
        }

        private fun enqueueMessage(opcode: Int, payload: ByteArray) {
            val text = if (opcode == OPCODE_TEXT) {
                String(payload, StandardCharsets.UTF_8)
            } else {
                ScriptCryptoBridge.encodeBase64(payload, urlSafe = false)
            }
            if (!inbound.offer(text)) {
                inbound.poll()
                droppedCount.incrementAndGet()
                inbound.offer(text)
            }
            recvCount.incrementAndGet()
        }

        fun toStatusJson(): String = buildString {
            append('{')
            append("\"id\":").append(escapeJson(id))
            append(",\"url\":").append(escapeJson(url))
            append(",\"state\":").append(escapeJson(stateLabel()))
            append(",\"queued\":").append(inbound.size)
            append(",\"sentCount\":").append(sentCount.get())
            append(",\"recvCount\":").append(recvCount.get())
            append(",\"droppedCount\":").append(droppedCount.get())
            append(",\"closeCode\":").append(closeCode)
            append(",\"closeReason\":").append(escapeJson(closeReason))
            append(",\"lastError\":").append(escapeJson(lastError))
            append('}')
        }
    }

    private fun okJson(dataObjectJson: String): ByteArray =
        "{\"ok\":true,\"data\":$dataObjectJson}".toByteArray(StandardCharsets.UTF_8)

    private fun errorJson(message: String): ByteArray =
        "{\"ok\":false,\"error\":${escapeJson(message)}}".toByteArray(StandardCharsets.UTF_8)

    companion object {
        const val DEFAULT_MAX_CONNECTIONS = 8
        const val DEFAULT_MAX_QUEUE_SIZE = 256
        const val DEFAULT_MAX_FRAME_BYTES = 4 * 1024 * 1024
        const val DEFAULT_MAX_RETAINED_CLOSED_CONNECTIONS = 16
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000
        const val DEFAULT_RECV_TIMEOUT_MS = 5_000L
        const val MAX_RECV_TIMEOUT_MS = 120_000L
        const val MAX_HANDSHAKE_LINE_BYTES = 16 * 1024
        const val MAX_HANDSHAKE_HEADERS = 128

        private val HANDSHAKE_101_REGEX = Regex("""^HTTP/\d+\.\d+\s+101(?:\s|$)""")

        private const val WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        private const val OPCODE_CONTINUATION = 0x0
        private const val OPCODE_TEXT = 0x1
        private const val OPCODE_BINARY = 0x2
        private const val OPCODE_CLOSE = 0x8
        private const val OPCODE_PING = 0x9
        private const val OPCODE_PONG = 0xA

        private val RESERVED_HANDSHAKE_HEADERS = setOf(
            "host",
            "upgrade",
            "connection",
            "sec-websocket-key",
            "sec-websocket-version",
        )

        internal fun isSwitchingProtocolsStatus(statusLine: String): Boolean =
            HANDSHAKE_101_REGEX.containsMatchIn(statusLine.trim())

        fun computeAcceptKey(secKey: String): String {
            val sha1 = MessageDigest.getInstance("SHA-1")
                .digest((secKey + WS_GUID).toByteArray(StandardCharsets.UTF_8))
            return ScriptCryptoBridge.encodeBase64(sha1, urlSafe = false)
        }

        private fun readHttpLine(input: BufferedInputStream, maxBytes: Int): String? {
            val buf = ByteArrayOutputStream(128)
            var prev = -1
            while (true) {
                val b = input.read()
                if (b == -1) {
                    return if (buf.size() == 0) null else String(buf.toByteArray(), StandardCharsets.UTF_8)
                }
                if (b == '\n'.code) {
                    val bytes = buf.toByteArray()
                    val end = if (prev == '\r'.code && bytes.isNotEmpty()) bytes.size - 1 else bytes.size
                    return String(bytes, 0, end, StandardCharsets.UTF_8)
                }
                if (buf.size() >= maxBytes) {
                    throw IOException("WebSocket 握手响应行超过上限（$maxBytes 字节）")
                }
                buf.write(b)
                prev = b
            }
        }

        private fun parseFlatJsonObject(json: String?): Map<String, String> {
            if (json.isNullOrBlank()) return emptyMap()
            val trimmed = json.trim()
            if (!trimmed.startsWith('{') || !trimmed.endsWith('}')) return emptyMap()
            val result = LinkedHashMap<String, String>()
            var i = 1
            val n = trimmed.length - 1
            while (i < n) {
                while (i < n && (trimmed[i].isWhitespace() || trimmed[i] == ',')) i++
                if (i >= n || trimmed[i] != '"') break
                val (key, afterKey) = readJsonString(trimmed, i) ?: break
                i = afterKey
                while (i < n && trimmed[i].isWhitespace()) i++
                if (i >= n || trimmed[i] != ':') break
                i++
                while (i < n && trimmed[i].isWhitespace()) i++
                if (i >= n) break
                if (trimmed[i] == '"') {
                    val (value, afterVal) = readJsonString(trimmed, i) ?: break
                    result[key] = value
                    i = afterVal
                } else {
                    val start = i
                    while (i < n && trimmed[i] != ',' && trimmed[i] != '}') i++
                    result[key] = trimmed.substring(start, i).trim()
                }
            }
            return result
        }

        private fun readJsonString(s: String, startQuote: Int): Pair<String, Int>? {
            val sb = StringBuilder()
            var i = startQuote + 1
            while (i < s.length) {
                val ch = s[i++]
                if (ch == '"') return sb.toString() to i
                if (ch == '\\' && i < s.length) {
                    when (val esc = s[i++]) {
                        '"', '\\', '/' -> sb.append(esc)
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        else -> sb.append(esc)
                    }
                } else {
                    sb.append(ch)
                }
            }
            return null
        }

        private fun escapeJson(value: String): String = ScriptCryptoBridge.escapeJson(value)
    }
}
