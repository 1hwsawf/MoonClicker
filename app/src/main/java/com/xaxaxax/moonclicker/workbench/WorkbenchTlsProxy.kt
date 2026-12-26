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
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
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
    private val maxConcurrentConnections: Int = DEFAULT_MAX_CONCURRENT_CONNECTIONS,
    private val shutdownJoinTimeoutMs: Long = DEFAULT_SHUTDOWN_JOIN_TIMEOUT_MS,
) {
    private val lifecycleLock = Any()
    private val running = AtomicBoolean(false)
    private val activeSockets: MutableSet<Socket> = Collections.synchronizedSet(HashSet())
    private val activeConnectionCount = AtomicInteger(0)
    private val acceptedConnections = AtomicLong(0)
    private val rejectedConnections = AtomicLong(0)

    @Volatile
    private var serverSocket: SSLServerSocket? = null
    @Volatile
    private var executor: ExecutorService? = null

    /** 实际绑定的 HTTPS 端口（支持传入 0 分配临时测试端口）。 */
    val boundPort: Int
        get() = serverSocket?.localPort ?: -1

    fun isRunning(): Boolean = running.get()

    fun activeConnections(): Int = activeConnectionCount.get()

    fun totalAcceptedConnections(): Long = acceptedConnections.get()

    fun totalRejectedConnections(): Long = rejectedConnections.get()

    fun start(): Int = synchronized(lifecycleLock) {
        if (running.get()) {
            return boundPort
        }
        require(httpsPort in 0..65535) { "Invalid httpsPort: $httpsPort" }
        require(upstreamPort in 1..65535) { "Invalid upstreamPort: $upstreamPort" }
        running.set(true)
        try {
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
            val cap = maxConcurrentConnections.coerceAtLeast(1)
            val maxThreads = (cap * 2 + 2).coerceAtLeast(4)
            val pool = ThreadPoolExecutor(
                0,
                maxThreads,
                30L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                { r -> Thread(r, "workbench-tls-proxy").apply { isDaemon = true } },
            )
            executor = pool
            pool.execute { acceptLoop(srv, pool) }
            srv.localPort
        } catch (t: Throwable) {
            stopLocked()
            throw t
        }
    }

    fun stop() = synchronized(lifecycleLock) {
        stopLocked()
    }

    private fun stopLocked() {
        running.set(false)
        closeQuietly(serverSocket)
        serverSocket = null
        val snapshot = synchronized(activeSockets) { activeSockets.toList() }
        snapshot.forEach { closeQuietly(it) }
        activeSockets.clear()
        val pool = executor
        executor = null
        if (pool != null) {
            pool.shutdownNow()
            runCatching { pool.awaitTermination(1, TimeUnit.SECONDS) }
                .onFailure { Timber.w(it, "WorkbenchTlsProxy executor termination interrupted") }
        }
    }

    private fun acceptLoop(srv: SSLServerSocket, pool: ExecutorService) {
        val cap = maxConcurrentConnections.coerceAtLeast(1)
        while (running.get() && !srv.isClosed) {
            val client = try {
                srv.accept() as SSLSocket
            } catch (t: Throwable) {
                if (running.get()) {
                    Timber.w(t, "WorkbenchTlsProxy accept interrupted")
                }
                break
            }
            if (!running.get()) {
                closeQuietly(client)
                break
            }
            val current = activeConnectionCount.incrementAndGet()
            if (current > cap) {
                activeConnectionCount.decrementAndGet()
                rejectedConnections.incrementAndGet()
                Timber.w("WorkbenchTlsProxy rejected connection: active=%d exceeds cap=%d", current - 1, cap)
                closeQuietly(client)
                continue
            }
            activeSockets.add(client)
            if (!running.get()) {
                activeSockets.remove(client)
                activeConnectionCount.decrementAndGet()
                closeQuietly(client)
                break
            }
            acceptedConnections.incrementAndGet()
            try {
                pool.execute { handleClient(client, pool) }
            } catch (e: RejectedExecutionException) {
                activeSockets.remove(client)
                activeConnectionCount.decrementAndGet()
                rejectedConnections.incrementAndGet()
                Timber.w(e, "WorkbenchTlsProxy worker pool rejected connection")
                closeQuietly(client)
            }
        }
    }

    private fun handleClient(client: SSLSocket, pool: ExecutorService) {
        var upstream: Socket? = null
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
            if (!running.get()) {
                return
            }

            // 双向流转发：backend -> client 在子线程运行，client -> backend 在当前线程运行
            val downFuture = pool.submit {
                pumpStream(backend.getInputStream(), client.getOutputStream())
                closeQuietly(client)
            }
            try {
                pumpStream(client.getInputStream(), backend.getOutputStream())
            } finally {
                runCatching { backend.shutdownOutput() }
                try {
                    downFuture.get(shutdownJoinTimeoutMs.coerceAtLeast(50L), TimeUnit.MILLISECONDS)
                } catch (_: TimeoutException) {
                    downFuture.cancel(true)
                    closeQuietly(backend)
                    closeQuietly(client)
                } catch (_: Throwable) {
                    downFuture.cancel(true)
                }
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
            activeConnectionCount.decrementAndGet()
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
        const val DEFAULT_MAX_CONCURRENT_CONNECTIONS = 64
        const val DEFAULT_SHUTDOWN_JOIN_TIMEOUT_MS = 2_000L
        private const val HANDSHAKE_TIMEOUT_MS = 10_000
        private const val CONNECT_TIMEOUT_MS = 5_000
        private const val IDLE_TIMEOUT_MS = 120_000
    }
}
