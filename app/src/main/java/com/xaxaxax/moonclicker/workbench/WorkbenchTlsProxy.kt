package com.xaxaxax.moonclicker.workbench

import timber.log.Timber
import java.io.Closeable
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.Collections
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket

/**
 * 本地 HTTPS/TLS 1.2 & 1.3 反向代理终结器。
 *
 * 将外部 HTTPS/WSS 连接（默认 8788 端口）完成 TLS 握手后，全双工透明转发至本机 loopback 的
 * Ktor CIO HTTP 服务（默认 8787 端口），使 `/mcp`、`/web`、`/pair`、REST 与 WebSocket 全路由
 * 同时原生支持 HTTP 与 HTTPS，且零外部依赖。
 */
class WorkbenchTlsProxy(
    private val bindHost: String,
    private val httpsPort: Int,
    private val upstreamHost: String = "127.0.0.1",
    private val upstreamPort: Int,
    private val tlsMaterial: WorkbenchTlsMaterial,
) {
    private val running = AtomicBoolean(false)
    private val activeSockets: MutableSet<Socket> = Collections.synchronizedSet(HashSet())

    @Volatile
    private var serverSocket: SSLServerSocket? = null
    @Volatile
    private var executor: ExecutorService? = null

    /** 实际绑定的 HTTPS 端口（支持传入 0 分配临时测试端口）。 */
    val boundPort: Int
        get() = serverSocket?.localPort ?: -1

    fun isRunning(): Boolean = running.get()

    fun start(): Int {
        if (!running.compareAndSet(false, true)) {
            return boundPort
        }
        return try {
            val sslCtx = tlsMaterial.createServerSslContext()
            val factory = sslCtx.serverSocketFactory
            val bindAddr = InetAddress.getByName(bindHost)
            val srv = (factory.createServerSocket(httpsPort, 64, bindAddr) as SSLServerSocket).apply {
                reuseAddress = true
                // 优先启用 TLSv1.3 与 TLSv1.2，禁用已废弃的旧协议
                val supported = supportedProtocols.toSet()
                val preferred = listOf("TLSv1.3", "TLSv1.2").filter { it in supported }.toTypedArray()
                if (preferred.isNotEmpty()) {
                    enabledProtocols = preferred
                }
            }
            serverSocket = srv
            val pool = Executors.newCachedThreadPool { r ->
                Thread(r, "workbench-tls-proxy").apply { isDaemon = true }
            }
            executor = pool
            pool.execute { acceptLoop(srv, pool) }
            srv.localPort
        } catch (t: Throwable) {
            running.set(false)
            stop()
            throw t
        }
    }

    fun stop() {
        running.set(false)
        closeQuietly(serverSocket)
        serverSocket = null
        val snapshot = synchronized(activeSockets) { activeSockets.toList() }
        snapshot.forEach { closeQuietly(it) }
        activeSockets.clear()
        executor?.shutdownNow()
        executor = null
    }

    private fun acceptLoop(srv: SSLServerSocket, pool: ExecutorService) {
        while (running.get() && !srv.isClosed) {
            val client = try {
                srv.accept() as SSLSocket
            } catch (t: Throwable) {
                if (running.get()) {
                    Timber.w(t, "WorkbenchTlsProxy accept interrupted")
                }
                break
            }
            pool.execute { handleClient(client, pool) }
        }
    }

    private fun handleClient(client: SSLSocket, pool: ExecutorService) {
        var upstream: Socket? = null
        activeSockets.add(client)
        try {
            client.tcpNoDelay = true
            client.soTimeout = HANDSHAKE_TIMEOUT_MS
            client.startHandshake()
            client.soTimeout = IDLE_TIMEOUT_MS

            val backend = Socket().apply {
                tcpNoDelay = true
                soTimeout = IDLE_TIMEOUT_MS
                connect(InetSocketAddress(upstreamHost, upstreamPort), CONNECT_TIMEOUT_MS)
            }
            upstream = backend
            activeSockets.add(backend)

            // 双向流转发：backend -> client 在子线程运行，client -> backend 在当前线程运行
            val downFuture = pool.submit {
                pumpStream(backend.getInputStream(), client.getOutputStream())
                closeQuietly(client)
            }
            try {
                pumpStream(client.getInputStream(), backend.getOutputStream())
            } finally {
                runCatching { backend.shutdownOutput() }
                runCatching { downFuture.get() }
            }
        } catch (t: Throwable) {
            if (running.get()) {
                Timber.d(t, "WorkbenchTlsProxy connection closed")
            }
        } finally {
            closeQuietly(upstream)
            closeQuietly(client)
            upstream?.let { activeSockets.remove(it) }
            activeSockets.remove(client)
        }
    }

    private fun pumpStream(input: InputStream, output: OutputStream) {
        val buf = ByteArray(16 * 1024)
        try {
            while (running.get()) {
                val n = input.read(buf)
                if (n <= 0) break
                output.write(buf, 0, n)
                output.flush()
            }
        } catch (_: Throwable) {
            // 对端正常关闭或超时断开，终止转发循环
        }
    }

    private fun closeQuietly(c: Closeable?) {
        if (c == null) return
        runCatching { c.close() }
    }

    companion object {
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val IDLE_TIMEOUT_MS = 120_000
    }
}
