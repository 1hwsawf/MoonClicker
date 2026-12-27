package com.xaxaxax.moonclicker.adb

import timber.log.Timber
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLSocket

/**
 * ADB 传输协议 24 字节消息帧（小端序，对齐 AOSP `packages/modules/adb/protocol.txt`）：
 * `[command:4][arg0:4][arg1:4][data_length:4][data_check:4][magic:4][payload:data_length]`。
 */
data class AdbMessage(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val data: ByteArray = EMPTY_BYTES,
) {
    fun encode(): ByteArray {
        require(data.size <= MAX_DATA_BYTES) { "ADB message payload exceeds $MAX_DATA_BYTES bytes" }
        val buf = ByteBuffer.allocate(HEADER_SIZE + data.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(command)
        buf.putInt(arg0)
        buf.putInt(arg1)
        buf.putInt(data.size)
        buf.putInt(computeChecksum(data))
        buf.putInt(command xor -1)
        if (data.isNotEmpty()) {
            buf.put(data)
        }
        return buf.array()
    }

    fun dataAsUtf8(): String {
        val nulIdx = data.indexOf(0.toByte())
        val effective = if (nulIdx >= 0) data.copyOfRange(0, nulIdx) else data
        return String(effective, Charsets.UTF_8)
    }

    companion object {
        const val HEADER_SIZE = 24
        const val MAX_DATA_BYTES = 1024 * 1024
        val EMPTY_BYTES = ByteArray(0)

        const val A_CNXN = 0x4E584E43 // "CNXN"
        const val A_AUTH = 0x48545541 // "AUTH"
        const val A_STLS = 0x534C5453 // "STLS"
        const val A_OPEN = 0x4E45504F // "OPEN"
        const val A_OKAY = 0x59414B4F // "OKAY"
        const val A_WRTE = 0x45545257 // "WRTE"
        const val A_CLSE = 0x45534C43 // "CLSE"

        const val A_VERSION = 0x01000001
        const val A_STLS_VERSION = 0x01000000
        const val AUTH_TYPE_TOKEN = 1
        const val AUTH_TYPE_SIGNATURE = 2
        const val AUTH_TYPE_RSAPUBLICKEY = 3

        fun computeChecksum(data: ByteArray): Int {
            var sum = 0
            for (b in data) {
                sum += (b.toInt() and 0xFF)
            }
            return sum
        }

        fun readFrom(input: InputStream, verifyChecksum: Boolean = true): AdbMessage {
            val header = ByteArray(HEADER_SIZE)
            DataInputStream(input).readFully(header)
            val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val cmd = buf.int
            val arg0 = buf.int
            val arg1 = buf.int
            val len = buf.int
            val checksum = buf.int
            val magic = buf.int
            if (magic != (cmd xor -1)) {
                throw IOException("Invalid ADB frame magic: cmd=0x${cmd.toUInt().toString(16)} magic=0x${magic.toUInt().toString(16)}")
            }
            if (len < 0 || len > MAX_DATA_BYTES) {
                throw IOException("ADB frame payload out of bounds: $len")
            }
            val payload = if (len > 0) {
                ByteArray(len).also { DataInputStream(input).readFully(it) }
            } else {
                EMPTY_BYTES
            }
            if (verifyChecksum && len > 0 && checksum != 0 && computeChecksum(payload) != checksum) {
                throw IOException("ADB frame checksum mismatch")
            }
            return AdbMessage(cmd, arg0, arg1, payload)
        }
    }
}

data class AdbShellResult(
    val output: String,
    val truncated: Boolean,
)

/**
 * M9-2 零第三方依赖的内置无线 ADB 协议客户端（支持 Android 11+ TLS 升级与 Android 10 `tcpip 5555` RSA AUTH）：
 * - 全生命周期对称：[connect] 建立连接与握手，[execShell] 有界流读与自动 `A_CLSE`，[close] 幂等关闭全部套接字；
 * - 严格防护：强制最大帧长度、输出上限、超时与异常观测，绝不静默吞异常。
 */
class AdbProtocolClient(
    private val keyMaterial: AdbKeyMaterial,
    private val connectTimeoutMs: Int = DEFAULT_CONNECT_TIMEOUT_MS,
    private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS,
) : Closeable {

    private val closed = AtomicBoolean(false)
    private val nextLocalId = AtomicInteger(1)
    private val ioLock = Any()

    @Volatile
    private var plainSocket: Socket? = null

    @Volatile
    private var activeSocket: Socket? = null

    @Volatile
    private var input: InputStream? = null

    @Volatile
    private var output: OutputStream? = null

    @Volatile
    var deviceBanner: String = ""
        private set

    val isConnected: Boolean
        get() = !closed.get() && activeSocket?.let { it.isConnected && !it.isClosed } == true

    /**
     * 连接到本机或局域网 `adbd`：
     * - `useTls = true`：先发送 `CNXN`，收到 `STLS` 后立即在同一 TCP 套接字上升级为 TLSv1.3（Android 11+ 无线调试标准流程）；
     * - `useTls = false`：走传统 `CNXN` + `AUTH(TOKEN -> SIGNATURE / RSAPUBLICKEY)` 握手（兼容 Android 10 `adb tcpip 5555`）。
     */
    fun connect(host: String, port: Int, useTls: Boolean = true): String {
        synchronized(ioLock) {
        if (closed.get()) throw IOException("AdbProtocolClient is already closed")
        if (isConnected) throw IOException("AdbProtocolClient is already connected")
        val cleanHost = host.trim()
        require(
            !host.any { it.code < 0x20 } &&
                cleanHost.isNotEmpty() &&
                !cleanHost.any { it.isWhitespace() } &&
                port in 1..65535,
        ) { "Invalid ADB endpoint: $cleanHost:$port" }

        val raw = Socket()
        try {
            raw.soTimeout = readTimeoutMs.coerceAtLeast(1_000)
            raw.connect(InetSocketAddress(cleanHost, port), connectTimeoutMs.coerceAtLeast(1_000))
            plainSocket = raw
            activeSocket = raw
            input = raw.inputStream
            output = raw.outputStream

            sendLocked(
                AdbMessage(
                    command = AdbMessage.A_CNXN,
                    arg0 = AdbMessage.A_VERSION,
                    arg1 = MAX_PAYLOAD_NEGOTIATION,
                    data = HOST_BANNER_BYTES,
                ),
            )

            var triedSignature = false
            var sentPublicKey = false
            var tlsUpgraded = false
            var handshakeFrames = 0

            while (true) {
                if (++handshakeFrames > MAX_HANDSHAKE_FRAMES) {
                    throw IOException("ADB handshake exceeded maximum frames ($MAX_HANDSHAKE_FRAMES)")
                }
                val msg = readLocked(verifyChecksum = !tlsUpgraded)
                when (msg.command) {
                    AdbMessage.A_CNXN -> {
                        deviceBanner = msg.dataAsUtf8()
                        return deviceBanner
                    }

                    AdbMessage.A_STLS -> {
                        if (!useTls) {
                            throw IOException("adbd requested STLS but TLS is disabled")
                        }
                        if (tlsUpgraded) {
                            throw IOException("Duplicate A_STLS from adbd")
                        }
                        sendLocked(
                            AdbMessage(
                                command = AdbMessage.A_STLS,
                                arg0 = AdbMessage.A_STLS_VERSION,
                                arg1 = 0,
                            ),
                        )
                        val sslCtx = keyMaterial.createClientSslContext()
                        val sslSocket = sslCtx.socketFactory.createSocket(raw, cleanHost, port, true) as SSLSocket
                        sslSocket.soTimeout = readTimeoutMs.coerceAtLeast(1_000)
                        sslSocket.startHandshake()
                        activeSocket = sslSocket
                        input = sslSocket.inputStream
                        output = sslSocket.outputStream
                        tlsUpgraded = true
                    }

                    AdbMessage.A_AUTH -> {
                        if (msg.arg0 != AdbMessage.AUTH_TYPE_TOKEN) {
                            throw IOException("Unexpected ADB AUTH type: ${msg.arg0}")
                        }
                        if (!triedSignature) {
                            triedSignature = true
                            val signed = keyMaterial.signAdbAuthToken(msg.data)
                            sendLocked(
                                AdbMessage(
                                    command = AdbMessage.A_AUTH,
                                    arg0 = AdbMessage.AUTH_TYPE_SIGNATURE,
                                    arg1 = 0,
                                    data = signed,
                                ),
                            )
                        } else if (!sentPublicKey) {
                            sentPublicKey = true
                            sendLocked(
                                AdbMessage(
                                    command = AdbMessage.A_AUTH,
                                    arg0 = AdbMessage.AUTH_TYPE_RSAPUBLICKEY,
                                    arg1 = 0,
                                    data = keyMaterial.adbPublicKeyNullTerminatedBytes(),
                                ),
                            )
                        } else {
                            throw IOException("ADB RSA authentication rejected by device")
                        }
                    }

                    else -> throw IOException("Unexpected ADB handshake command: 0x${msg.command.toUInt().toString(16)}")
                }
            }
        } catch (t: Throwable) {
            close()
            throw t
        }
        }
    }

    /**
     * 在已握手连接上打开 `shell:<command>` 流并有界读取全部输出，结束时对称发送 `A_CLSE`。
     */
    fun execShell(
        command: String,
        maxOutputBytes: Int = DEFAULT_MAX_SHELL_OUTPUT_BYTES,
    ): AdbShellResult = synchronized(ioLock) {
        if (!isConnected) throw IOException("AdbProtocolClient is not connected")
        require(command.isNotBlank() && !command.contains('\u0000')) { "Invalid ADB shell command" }
        val serviceSpec = "shell:$command\u0000".toByteArray(Charsets.UTF_8)
        require(serviceSpec.size <= MAX_SHELL_COMMAND_BYTES) {
            "ADB shell command exceeds $MAX_SHELL_COMMAND_BYTES bytes"
        }

        val limit = maxOutputBytes.coerceIn(256, MAX_SHELL_OUTPUT_LIMIT)
        val localId = nextLocalId.getAndIncrement()
        sendLocked(AdbMessage(AdbMessage.A_OPEN, localId, 0, serviceSpec))

        var remoteId = 0
        val outBuf = ByteArrayOutputStream()
        var truncated = false
        var peerClosed = false
        var skippedFrames = 0

        try {
            while (true) {
                val msg = readLocked(verifyChecksum = false)
                if (msg.arg1 != localId && msg.command != AdbMessage.A_CLSE) {
                    if (++skippedFrames > MAX_SKIPPED_STREAM_FRAMES) {
                        throw IOException("ADB shell stream exceeded skipped frame limit ($MAX_SKIPPED_STREAM_FRAMES)")
                    }
                    continue
                }
                when (msg.command) {
                    AdbMessage.A_OKAY -> {
                        if (remoteId == 0) remoteId = msg.arg0
                    }

                    AdbMessage.A_WRTE -> {
                        if (remoteId == 0) remoteId = msg.arg0
                        val remaining = limit - outBuf.size()
                        if (remaining > 0) {
                            val toWrite = minOf(remaining, msg.data.size)
                            outBuf.write(msg.data, 0, toWrite)
                            if (toWrite < msg.data.size) truncated = true
                        } else if (msg.data.isNotEmpty()) {
                            truncated = true
                        }
                        sendLocked(AdbMessage(AdbMessage.A_OKAY, localId, remoteId))
                        if (truncated) break
                    }

                    AdbMessage.A_CLSE -> {
                        if (msg.arg1 == localId || (remoteId != 0 && msg.arg0 == remoteId)) {
                            peerClosed = true
                            break
                        }
                        if (++skippedFrames > MAX_SKIPPED_STREAM_FRAMES) {
                            throw IOException("ADB shell stream exceeded skipped frame limit ($MAX_SKIPPED_STREAM_FRAMES)")
                        }
                    }
                }
            }
        } finally {
            if (!peerClosed && remoteId != 0 && isConnected) {
                runCatching {
                    sendLocked(AdbMessage(AdbMessage.A_CLSE, localId, remoteId))
                }.onFailure { Timber.w(it, "AdbProtocolClient failed to send symmetric A_CLSE") }
            }
        }

        AdbShellResult(
            output = String(outBuf.toByteArray(), Charsets.UTF_8),
            truncated = truncated,
        )
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        val active = activeSocket
        val plain = plainSocket
        activeSocket = null
        plainSocket = null
        input = null
        output = null
        active?.let { s ->
            runCatching { s.close() }.onFailure { Timber.w(it, "AdbProtocolClient activeSocket.close failed") }
        }
        if (plain != null && plain !== active) {
            runCatching { plain.close() }.onFailure { Timber.w(it, "AdbProtocolClient plainSocket.close failed") }
        }
    }

    private fun sendLocked(msg: AdbMessage) {
        val out = output ?: throw IOException("ADB output stream unavailable")
        out.write(msg.encode())
        out.flush()
    }

    private fun readLocked(verifyChecksum: Boolean): AdbMessage {
        val inp = input ?: throw IOException("ADB input stream unavailable")
        return AdbMessage.readFrom(inp, verifyChecksum = verifyChecksum)
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 5_000
        const val DEFAULT_READ_TIMEOUT_MS = 10_000
        const val DEFAULT_MAX_SHELL_OUTPUT_BYTES = 256 * 1024
        const val MAX_SHELL_OUTPUT_LIMIT = 16 * 1024 * 1024
        const val MAX_SHELL_COMMAND_BYTES = 64 * 1024
        const val MAX_HANDSHAKE_FRAMES = 16
        const val MAX_SKIPPED_STREAM_FRAMES = 1024
        private const val MAX_PAYLOAD_NEGOTIATION = 1024 * 1024
        private val HOST_BANNER_BYTES = "host::features=shell_v2,cmd,stat_v2\u0000".toByteArray(Charsets.UTF_8)
    }
}
