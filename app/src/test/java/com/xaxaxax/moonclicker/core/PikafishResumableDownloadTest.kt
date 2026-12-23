package com.xaxaxax.moonclicker.core

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

/**
 * M6-4 契约测试：覆盖多镜像故障转移、HTTP Range 206 断点续传、跨镜像续传、
 * 200 回退重下、416 处理、SHA-256 校验拦截与 DownloadMirrorResolver 路由顺序。
 */
class PikafishResumableDownloadTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var server: HttpServer
    private lateinit var baseUrl: String
    private lateinit var payload: ByteArray
    private lateinit var payloadSha256: String

    @Before
    fun setUp() {
        payload = ByteArray(256 * 1024) { idx -> ((idx * 31 + 17) and 0xFF).toByte() }
        payloadSha256 = sha256Hex(payload)

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun `parseContentRange and normalizeSha256 handle valid and invalid inputs`() {
        assertEquals(ParsedContentRange(100L, 199L, 200L), ResumableMirrorDownloader.parseContentRange("bytes 100-199/200"))
        assertEquals(ParsedContentRange(0L, 99L, null), ResumableMirrorDownloader.parseContentRange("bytes 0-99/*"))
        assertEquals(ParsedContentRange(null, null, 2048L), ResumableMirrorDownloader.parseContentRange("bytes */2048"))
        assertNull(ResumableMirrorDownloader.parseContentRange("items 0-10/20"))
        assertNull(ResumableMirrorDownloader.parseContentRange("bytes 200-100/300"))
        assertNull(ResumableMirrorDownloader.parseContentRange(null))

        val upper = "SHA256:${payloadSha256.uppercase()}"
        assertEquals(payloadSha256, ResumableMirrorDownloader.normalizeSha256(upper))
        assertNull(ResumableMirrorDownloader.normalizeSha256("not-a-valid-sha"))
        assertNull(ResumableMirrorDownloader.normalizeSha256("a".repeat(63)))
        assertNull(ResumableMirrorDownloader.normalizeSha256("z".repeat(64)))
    }

    @Test
    fun `mirror failover skips 502 and 404 mirrors and verifies sha256 on healthy mirror`() = runBlocking {
        server.createContext("/m1") { ex ->
            ex.sendResponseHeaders(502, -1)
            ex.close()
        }
        server.createContext("/m2") { ex ->
            ex.sendResponseHeaders(404, -1)
            ex.close()
        }
        server.createContext("/m3") { ex ->
            serveRangeOrFull(ex, payload, supportRange = true)
        }

        val partFile = File(tmp.root, "pikafish.nnue.part")
        val downloader = ResumableMirrorDownloader(connectTimeoutMs = 5_000, readTimeoutMs = 10_000)
        val result = downloader.download(
            candidateUrls = listOf("$baseUrl/m1", "$baseUrl/m2", "$baseUrl/m3"),
            partFile = partFile,
            expectedSha256 = payloadSha256,
        )

        assertEquals("$baseUrl/m3", result.sourceUrl)
        assertEquals(payloadSha256, result.sha256)
        assertEquals(payload.size.toLong(), result.sizeBytes)
        assertEquals(0L, result.resumedFromBytes)
        assertEquals(3, result.attempts.size)
        assertEquals(502, result.attempts[0].httpCode)
        assertEquals(404, result.attempts[1].httpCode)
        assertEquals(200, result.attempts[2].httpCode)
        assertArrayEquals(payload, partFile.readBytes())
        assertFalse(ResumableMirrorDownloader.metaFileFor(partFile).exists())
    }

    @Test
    fun `resumes from existing part file via HTTP 206 Partial Content`() = runBlocking {
        val observedRange = AtomicReference<String?>()
        server.createContext("/resume") { ex ->
            observedRange.set(ex.requestHeaders.getFirst("Range"))
            serveRangeOrFull(ex, payload, supportRange = true)
        }

        val splitOffset = 150_000
        val partFile = File(tmp.root, "pikafish.nnue.part")
        partFile.writeBytes(payload.copyOfRange(0, splitOffset))

        val downloader = ResumableMirrorDownloader(connectTimeoutMs = 5_000, readTimeoutMs = 10_000)
        val result = downloader.download(
            candidateUrls = listOf("$baseUrl/resume"),
            partFile = partFile,
            expectedSha256 = payloadSha256,
        )

        assertEquals("bytes=$splitOffset-", observedRange.get())
        assertEquals(splitOffset.toLong(), result.resumedFromBytes)
        assertEquals(206, result.attempts.single().httpCode)
        assertEquals(payloadSha256, result.sha256)
        assertArrayEquals(payload, partFile.readBytes())
    }

    @Test
    fun `cross-mirror failover resumes partial bytes written by truncated first mirror`() = runBlocking {
        val truncatedBytes = 90_000
        server.createContext("/truncated") { ex ->
            // 声明总长度为 payload.size，但仅发送 truncatedBytes 后直接断开连接
            ex.responseHeaders.add("Accept-Ranges", "bytes")
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.write(payload, 0, truncatedBytes)
            ex.responseBody.flush()
            ex.close()
        }
        val secondMirrorRange = AtomicReference<String?>()
        server.createContext("/backup") { ex ->
            secondMirrorRange.set(ex.requestHeaders.getFirst("Range"))
            serveRangeOrFull(ex, payload, supportRange = true)
        }

        val partFile = File(tmp.root, "pikafish.nnue.part")
        val downloader = ResumableMirrorDownloader(connectTimeoutMs = 5_000, readTimeoutMs = 10_000)
        val result = downloader.download(
            candidateUrls = listOf("$baseUrl/truncated", "$baseUrl/backup"),
            partFile = partFile,
            expectedSha256 = payloadSha256,
        )

        assertEquals("bytes=$truncatedBytes-", secondMirrorRange.get())
        assertEquals(truncatedBytes.toLong(), result.resumedFromBytes)
        assertEquals("$baseUrl/backup", result.sourceUrl)
        assertEquals(2, result.attempts.size)
        assertNotNull(result.attempts[0].error)
        assertEquals(206, result.attempts[1].httpCode)
        assertArrayEquals(payload, partFile.readBytes())
    }

    @Test
    fun `falls back cleanly when server ignores Range and returns 200 OK`() = runBlocking {
        server.createContext("/no-range") { ex ->
            serveRangeOrFull(ex, payload, supportRange = false)
        }

        val partFile = File(tmp.root, "pikafish.nnue.part")
        partFile.writeBytes(payload.copyOfRange(0, 64_000))

        val downloader = ResumableMirrorDownloader(connectTimeoutMs = 5_000, readTimeoutMs = 10_000)
        val result = downloader.download(
            candidateUrls = listOf("$baseUrl/no-range"),
            partFile = partFile,
            expectedSha256 = payloadSha256,
        )

        assertEquals(0L, result.resumedFromBytes)
        assertEquals(200, result.attempts.single().httpCode)
        assertEquals(payload.size.toLong(), partFile.length())
        assertArrayEquals(payload, partFile.readBytes())
    }

    @Test
    fun `handles HTTP 416 when partial file is already complete`() = runBlocking {
        server.createContext("/complete") { ex ->
            ex.responseHeaders.add("Content-Range", "bytes */${payload.size}")
            ex.sendResponseHeaders(416, -1)
            ex.close()
        }

        val partFile = File(tmp.root, "pikafish.nnue.part")
        partFile.writeBytes(payload)

        val downloader = ResumableMirrorDownloader(connectTimeoutMs = 5_000, readTimeoutMs = 10_000)
        val result = downloader.download(
            candidateUrls = listOf("$baseUrl/complete"),
            partFile = partFile,
            expectedSha256 = payloadSha256,
        )

        assertEquals(payload.size.toLong(), result.resumedFromBytes)
        assertEquals(payloadSha256, result.sha256)
    }

    @Test
    fun `sha256 mismatch rejects corrupt mirror cleans partial file and fails over to clean mirror`() = runBlocking {
        val corrupt = payload.copyOf().also { it[0] = (it[0].toInt() xor 0xFF).toByte() }
        server.createContext("/corrupt") { ex ->
            serveRangeOrFull(ex, corrupt, supportRange = true)
        }
        server.createContext("/clean") { ex ->
            serveRangeOrFull(ex, payload, supportRange = true)
        }

        val partFile = File(tmp.root, "pikafish.nnue.part")
        val downloader = ResumableMirrorDownloader(connectTimeoutMs = 5_000, readTimeoutMs = 10_000)
        val result = downloader.download(
            candidateUrls = listOf("$baseUrl/corrupt", "$baseUrl/clean"),
            partFile = partFile,
            expectedSha256 = payloadSha256,
        )

        assertEquals("$baseUrl/clean", result.sourceUrl)
        assertEquals(2, result.attempts.size)
        assertTrue(result.attempts[0].error.orEmpty().contains("SHA256"))
        assertArrayEquals(payload, partFile.readBytes())
    }

    @Test
    fun `all mirrors failing sha256 throws Sha256MismatchException and deletes corrupt part`() = runBlocking {
        val corrupt = payload.copyOf().also { it[10] = (it[10].toInt() xor 0x55).toByte() }
        server.createContext("/bad-only") { ex ->
            serveRangeOrFull(ex, corrupt, supportRange = true)
        }

        val partFile = File(tmp.root, "pikafish.nnue.part")
        val downloader = ResumableMirrorDownloader(connectTimeoutMs = 5_000, readTimeoutMs = 10_000)
        var caught: Throwable? = null
        try {
            downloader.download(
                candidateUrls = listOf("$baseUrl/bad-only"),
                partFile = partFile,
                expectedSha256 = payloadSha256,
            )
        } catch (t: Throwable) {
            caught = t
        }

        assertTrue("Expected Sha256MismatchException but got $caught", caught is Sha256MismatchException)
        assertFalse("Corrupt .part file must be deleted on SHA-256 mismatch", partFile.exists())
        assertFalse(ResumableMirrorDownloader.metaFileFor(partFile).exists())
    }

    @Test
    fun `DownloadMirrorResolver prioritizes custom then domestic mirrors then official`() {
        val official = PikafishNnueManager.DEFAULT_NNUE_RELEASE_URL
        val custom = "https://cdn.example.cn/pikafish.nnue"

        val autoList = DownloadMirrorResolver.resolveCandidateUrls(
            officialUrl = official,
            mode = DownloadMirrorMode.AUTO_MIRROR,
            customUrl = custom,
        )
        assertEquals(custom, autoList.first())
        assertEquals(official, autoList.last())
        assertTrue(autoList.size >= 4)

        val customOnly = DownloadMirrorResolver.resolveCandidateUrls(
            officialUrl = official,
            mode = DownloadMirrorMode.CUSTOM,
            customUrl = custom,
        )
        assertEquals(listOf(custom), customOnly)

        val directOnly = DownloadMirrorResolver.resolveCandidateUrls(
            officialUrl = official,
            mode = DownloadMirrorMode.DIRECT,
            customUrl = custom,
        )
        assertEquals(listOf(official), directOnly)
    }

    private fun serveRangeOrFull(exchange: HttpExchange, data: ByteArray, supportRange: Boolean) {
        val rangeHeader = exchange.requestHeaders.getFirst("Range")
        if (supportRange && rangeHeader != null && rangeHeader.startsWith("bytes=")) {
            val start = rangeHeader.removePrefix("bytes=").substringBefore('-').toLongOrNull() ?: 0L
            if (start >= data.size) {
                exchange.responseHeaders.add("Content-Range", "bytes */${data.size}")
                exchange.sendResponseHeaders(416, -1)
                exchange.close()
                return
            }
            val startInt = start.toInt()
            val remaining = data.size - startInt
            exchange.responseHeaders.add("Accept-Ranges", "bytes")
            exchange.responseHeaders.add("Content-Range", "bytes $startInt-${data.size - 1}/${data.size}")
            exchange.sendResponseHeaders(206, remaining.toLong())
            exchange.responseBody.use { out ->
                out.write(data, startInt, remaining)
            }
            return
        }
        exchange.responseHeaders.add("Accept-Ranges", if (supportRange) "bytes" else "none")
        exchange.sendResponseHeaders(200, data.size.toLong())
        exchange.responseBody.use { out ->
            out.write(data)
        }
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        return md.digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
