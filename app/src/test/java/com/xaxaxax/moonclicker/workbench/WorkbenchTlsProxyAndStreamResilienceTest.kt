package com.xaxaxax.moonclicker.workbench

import io.ktor.websocket.Frame
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import moonclicker.workbench.StreamEvent
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * AUD-B23 端到端契约测试：覆盖 `WorkbenchTlsProxy` 并发连接上限/超限拒连/无阻塞关闭、
 * `MirrorGesture.toLogical` 零尺寸防崩，以及 `WorkbenchStreamSupport.dataFrame` 非有限浮点安全编码。
 */
class WorkbenchTlsProxyAndStreamResilienceTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildClientSslContext(material: WorkbenchTlsMaterial): SSLContext {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("workbench", material.certificate)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(ks)
        }
        return SSLContext.getInstance("TLS").apply {
            init(null, tmf.trustManagers, null)
        }
    }

    @Test
    fun tlsProxyEnforcesConnectionCapAndRecoversCleanlyOnClose() {
        val tlsMaterial = WorkbenchTlsCertificateStore(
            File(tempFolder.root, WorkbenchTlsCertificateStore.FILE_NAME),
        ).getOrCreate("127.0.0.1")

        // 构造一个保持连接打开直到 releaseLatch 触发的模拟上游服务器
        val acceptedFirst = CountDownLatch(1)
        val releaseUpstream = CountDownLatch(1)
        val upstreamServer = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
        val upstreamThread = thread(isDaemon = true) {
            runCatching {
                upstreamServer.accept().use { s ->
                    acceptedFirst.countDown()
                    releaseUpstream.await(5, TimeUnit.SECONDS)
                }
            }
        }

        val proxy = WorkbenchTlsProxy(
            bindHost = "127.0.0.1",
            httpsPort = 0,
            upstreamHost = "127.0.0.1",
            upstreamPort = upstreamServer.localPort,
            tlsMaterial = tlsMaterial,
            maxConcurrentConnections = 1,
            shutdownJoinTimeoutMs = 150L,
        )

        try {
            val port = proxy.start()
            assertTrue(port > 0)
            assertTrue(proxy.isRunning())

            val clientCtx = buildClientSslContext(tlsMaterial)
            val firstClient = (clientCtx.socketFactory.createSocket("127.0.0.1", port) as SSLSocket).apply {
                soTimeout = 3_000
                startHandshake()
            }
            assertTrue("First upstream connection should be established", acceptedFirst.await(3, TimeUnit.SECONDS))
            assertEquals(1, proxy.activeConnections())
            assertEquals(1L, proxy.totalAcceptedConnections())

            // 第 2 条并发连接必须被并发上限拒收并计入 rejectedConnections
            val secondResult = runCatching {
                (clientCtx.socketFactory.createSocket("127.0.0.1", port) as SSLSocket).use { s ->
                    s.soTimeout = 2_000
                    s.startHandshake()
                    s.inputStream.read()
                }
            }
            assertTrue(secondResult.isFailure || secondResult.getOrNull() == -1)

            // 等待拒收计数更新
            val deadline = System.currentTimeMillis() + 2_000
            while (proxy.totalRejectedConnections() < 1L && System.currentTimeMillis() < deadline) {
                Thread.sleep(20)
            }
            assertTrue("Expected at least 1 rejected connection", proxy.totalRejectedConnections() >= 1L)

            // 释放第 1 条连接后，即便上游慢关也应在 shutdownJoinTimeoutMs 附近快速回收
            val closeStart = System.currentTimeMillis()
            firstClient.close()
            val closeDeadline = System.currentTimeMillis() + 3_000
            while (proxy.activeConnections() > 0 && System.currentTimeMillis() < closeDeadline) {
                Thread.sleep(20)
            }
            val elapsed = System.currentTimeMillis() - closeStart
            assertEquals(0, proxy.activeConnections())
            assertTrue("Teardown should not stall for idle timeout (elapsed=${elapsed}ms)", elapsed < 2_500L)
        } finally {
            releaseUpstream.countDown()
            proxy.stop()
            proxy.stop() // 幂等二次停止不抛异常
            assertFalse(proxy.isRunning())
            runCatching { upstreamServer.close() }
            upstreamThread.join(1_000)
        }
    }

    @Test
    fun mirrorGestureToLogicalGuardsZeroDimensionsAndMapsValidCoordinates() {
        val tap = MirrorGesture(points = listOf(listOf(0.5, 0.25)), durationMs = 50L)
        assertTrue(tap.isValid)
        assertArrayEquals(intArrayOf(), tap.toLogical(0, 1080))
        assertArrayEquals(intArrayOf(), tap.toLogical(1080, 0))
        assertArrayEquals(intArrayOf(), tap.toLogical(-1, -1))
        assertArrayEquals(intArrayOf(500, 500, 500, 500), tap.toLogical(1000, 2000))
    }

    @Test
    fun dataFrameSafelyEncodesNonFiniteDoublesWithoutCrashing() {
        val frame = dataFrame(
            scriptId = "demo",
            previous = null,
            current = mapOf(
                "ok" to 42.5,
                "nanVal" to Double.NaN,
                "infVal" to Double.POSITIVE_INFINITY,
                "negInfVal" to Double.NEGATIVE_INFINITY,
            ),
        )
        assertNotNull(frame)
        val binary = frame as Frame.Binary
        val decoded = StreamEvent.ADAPTER.decode(binary.data)
        val values = decoded.data_?.values.orEmpty()
        assertEquals(42.5, values["ok"])
        assertEquals("NaN", values["nanVal"])
        assertEquals("Infinity", values["infVal"])
        assertEquals("-Infinity", values["negInfVal"])
    }
}
