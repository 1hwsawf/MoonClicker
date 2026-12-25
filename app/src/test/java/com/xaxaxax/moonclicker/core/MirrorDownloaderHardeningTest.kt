package com.xaxaxax.moonclicker.core

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.util.concurrent.atomic.AtomicInteger

class MirrorDownloaderHardeningTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun mirrorResolverRejectsEmptyHostWhitespaceControlCharsAndNonHttpSchemes() {
        assertTrue(DownloadMirrorResolver.isValidHttpUrl("https://example.com/file.zip"))
        assertTrue(DownloadMirrorResolver.isValidHttpUrl("http://127.0.0.1:8080/a.bin"))

        assertFalse(DownloadMirrorResolver.isValidHttpUrl("https://"))
        assertFalse(DownloadMirrorResolver.isValidHttpUrl("http://"))
        assertFalse(DownloadMirrorResolver.isValidHttpUrl("file:///etc/passwd"))
        assertFalse(DownloadMirrorResolver.isValidHttpUrl("https://example.com/a\r\nX-Injected: 1"))
        assertFalse(DownloadMirrorResolver.isValidHttpUrl("https://example.com/with space"))
        assertFalse(DownloadMirrorResolver.isGitHubUrl("https://github.com/a\nb"))

        // sanitizeHeaderValue 拦截 CRLF 注入
        assertNull(ResumableMirrorDownloader.sanitizeHeaderValue("\"abc\"\r\nX-Evil: 1"))
        assertEquals("\"valid-etag\"", ResumableMirrorDownloader.sanitizeHeaderValue(" \"valid-etag\" "))
    }

    @Test
    fun downloaderEnforcesMaxDownloadBytesRejectsNonHttpAndCleansOrphanMetaTemps() = runBlocking {
        val dir = tmp.newFolder("dl")
        val part = File(dir, "model.bin.part")
        val downloader = ResumableMirrorDownloader(
            connectTimeoutMs = 3_000,
            readTimeoutMs = 5_000,
            maxDownloadBytes = 128L,
        )

        // 1. 非 http/https 协议直接拒绝（不抛出 ClassCastException）
        var badSchemeErr: Throwable? = null
        try {
            downloader.download(listOf("file:///tmp/secret"), part)
        } catch (t: Throwable) {
            badSchemeErr = t
        }
        assertTrue(badSchemeErr is IllegalArgumentException)

        // 2. 启动本地 HTTP 服务测试 200 超限与 206 缺失 Content-Range 重置重下
        val rangeCalls = AtomicInteger(0)
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/oversize") { ex ->
            val big = ByteArray(512) { 'A'.code.toByte() }
            ex.sendResponseHeaders(200, big.size.toLong())
            ex.responseBody.use { it.write(big) }
        }
        server.createContext("/bad206") { ex ->
            val n = rangeCalls.incrementAndGet()
            val body = "SMALL_VALID_PAYLOAD".toByteArray(Charsets.UTF_8)
            if (n == 1 && ex.requestHeaders.containsKey("Range")) {
                // 故意返回缺失 Content-Range 的 206，触发安全清空并从 0 重下
                ex.sendResponseHeaders(206, 4L)
                ex.responseBody.use { it.write("XXXX".toByteArray()) }
            } else {
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"

            // 超过 maxDownloadBytes=128 时中止并清理 .part 与 .meta.json
            var capErr: Throwable? = null
            try {
                downloader.download(listOf("$base/oversize"), part)
            } catch (t: Throwable) {
                capErr = t
            }
            assertTrue("expected cap error, got $capErr", capErr?.message?.contains("上限") == true)
            assertFalse(part.exists())
            assertFalse(ResumableMirrorDownloader.metaFileFor(part).exists())

            // 已有残片 + 服务端返回缺 Content-Range 的 206 -> 自动清空旧残片并重下成功
            part.writeText("STALE")
            val ok = downloader.download(listOf("$base/bad206"), part)
            assertEquals("SMALL_VALID_PAYLOAD", ok.partFile.readText())
            assertEquals(2, rangeCalls.get())
            assertFalse(ResumableMirrorDownloader.metaFileFor(part).exists())
        } finally {
            server.stop(0)
        }

        // 3. cleanupOrphanTemps 仅清理 .meta.json.tmp，不误删有效 .part
        val activePart = File(dir, "keep.part").apply { writeText("keep") }
        val orphanTmp = File(dir, "stale.part.meta.json.tmp").apply { writeText("{}") }
        assertEquals(1, ResumableMirrorDownloader.cleanupOrphanTemps(dir))
        assertFalse(orphanTmp.exists())
        assertTrue(activePart.exists())
    }
}
