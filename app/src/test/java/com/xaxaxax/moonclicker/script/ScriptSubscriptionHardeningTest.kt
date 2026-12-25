package com.xaxaxax.moonclicker.script

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress

/**
 * AUD-B33 远程脚本订阅加固契约测试：
 * 1. defaultHttpFetcher 严格限制 Content-Length 与流式响应体积上限，并有界截断超长 HTTP 错误体；
 * 2. manifest.json 与 Atom Feed 强制全链路 http/https 协议校验，阻断 file:// / javascript: / CRLF 注入；
 * 3. importFromAtomFeed 保持与 GitHub/Manifest 对齐的增量跳过、diff 与回滚状态透传；
 * 4. importFromUrl / fetchWithDefaultFeedFallback 显式透传 CancellationException，不静默吞没或误触发备用源；
 * 5. recoverInterruptedUpdates 对称清理遗留 script_subscriptions.json.tmp，DownloadPayloadVerifier 支持 sha256: 前缀并拦截空摘要与超限负载。
 */
class ScriptSubscriptionHardeningTest {

    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `defaultHttpFetcher enforces content-length and chunked stream caps and truncates large error bodies`() {
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        var observedAccept: String? = null
        server.createContext("/ok") { ex ->
            observedAccept = ex.requestHeaders.getFirst("Accept")
            val body = "log('ok')".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/too-big-header") { ex ->
            val body = ByteArray(256) { 'A'.code.toByte() }
            ex.sendResponseHeaders(200, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.createContext("/too-big-chunked") { ex ->
            ex.sendResponseHeaders(200, 0L) // chunked transfer encoding
            ex.responseBody.use { out ->
                repeat(16) {
                    out.write(ByteArray(32) { 'B'.code.toByte() })
                    out.flush()
                }
            }
        }
        server.createContext("/big-error") { ex ->
            val body = ("ERR_START:" + "X".repeat(16_384)).toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(500, body.size.toLong())
            ex.responseBody.use { it.write(body) }
        }
        server.start()
        try {
            val base = "http://127.0.0.1:${server.address.port}"
            val fetcher = ScriptSubscriptionManager.defaultHttpFetcher(maxBytes = 128L)

            // 1. 正常响应 + Accept CRLF 清洗
            val ok = fetcher.fetch("$base/ok", "text/plain\r\nX-Injected: 1")
            assertEquals("log('ok')", String(ok.bytes, Charsets.UTF_8))
            assertEquals("text/plainX-Injected: 1", observedAccept)

            // 2. Content-Length 超限拒绝
            try {
                fetcher.fetch("$base/too-big-header", "*/*")
                fail("Expected IOException for oversized Content-Length")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("安全上限"))
            }

            // 3. Chunked 无 Content-Length 流式超限拒绝
            try {
                fetcher.fetch("$base/too-big-chunked", "*/*")
                fail("Expected IOException for oversized chunked stream")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("安全上限"))
            }

            // 4. 超大 HTTP 500 错误体有界截断且保留前导信息
            try {
                fetcher.fetch("$base/big-error", "*/*")
                fail("Expected IllegalStateException for HTTP 500")
            } catch (e: IllegalStateException) {
                val msg = e.message.orEmpty()
                assertTrue(msg.startsWith("HTTP 500: ERR_START:"))
                assertTrue("Error message should be bounded, got len=${msg.length}", msg.length <= 180)
            }

            // 5. 拒绝非法协议
            try {
                fetcher.fetch("file:///etc/passwd", "*/*")
                fail("Expected IllegalArgumentException for file:// scheme")
            } catch (e: IllegalArgumentException) {
                assertTrue(e.message.orEmpty().contains("拒绝协议"))
            }
        } finally {
            server.stop(0)
        }
    }

    @Test
    fun `manifest and atom feed block unsafe schemes and crlf urls before calling fetcher`() = runBlocking {
        val scriptsRoot = temp.newFolder("scripts_unsafe")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("logs_unsafe"))
        val storageFile = File(temp.newFolder("sub_unsafe"), "script_subscriptions.json")
        val fetchedUrls = mutableListOf<String>()

        val evilManifest = """
            {
              "scripts": [
                { "url": "file:///etc/passwd" },
                { "url": "https://example.com/good.lua" }
              ]
            }
        """.trimIndent()

        val manager = ScriptSubscriptionManager(
            storageFile = storageFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = {},
            logStore = logStore,
            fetcher = RemoteFetcher { url, _ ->
                fetchedUrls += url
                when (url) {
                    "https://example.com/manifest.json" -> RemoteFetchResponse(evilManifest.toByteArray(Charsets.UTF_8))
                    "https://example.com/good.lua" -> RemoteFetchResponse("log('safe')\n".toByteArray(Charsets.UTF_8))
                    else -> error("Should never fetch illegal URL: $url")
                }
            },
        )

        // 1. importFromUrl 拒绝空 host 与 CRLF 注入
        val emptyHostRes = manager.importFromUrl("http://")
        assertTrue(emptyHostRes.importedIds.isEmpty())
        assertTrue(emptyHostRes.errors.isNotEmpty())

        val crlfRes = manager.importFromUrl("https://example.com/a.lua\r\nX-Test: 1")
        assertTrue(crlfRes.importedIds.isEmpty())
        assertTrue(crlfRes.errors.any { it.contains("非法空白或控制字符") })

        // 2. manifest 中 file:// 条目被拦截且不触发 fetcher，合法条目仍成功导入
        val manifestRes = manager.importFromUrl("https://example.com/manifest.json")
        assertEquals(listOf("good"), manifestRes.importedIds)
        assertTrue(manifestRes.errors.any { it.contains("file:///etc/passwd") })
        assertFalse(fetchedUrls.any { it.startsWith("file://") })

        // 3. parseAtomFeedEntries 过滤掉 file:// 与 javascript: 非法 enclosure，仅保留合法项
        val mixedAtom = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <title>Evil File</title>
                <link href="file:///data/local/tmp/evil.zip" rel="enclosure" length="10"/>
              </entry>
              <entry>
                <title>Evil JS</title>
                <link href="javascript:alert(1)" rel="enclosure" length="10"/>
              </entry>
              <entry>
                <title>Valid Script</title>
                <link href="/scripts/valid.lua" rel="enclosure" length="12"/>
              </entry>
            </feed>
        """.trimIndent()
        val parsed = ScriptSubscriptionManager.parseAtomFeedEntries(mixedAtom, "https://example.com/feed.xml")
        assertEquals(1, parsed.size)
        assertEquals("https://example.com/scripts/valid.lua", parsed.first().downloadUrl)
    }

    @Test
    fun `importFromAtomFeed propagates skipped unchanged ids diffs and cancellation exception`() = runBlocking {
        val scriptsRoot = temp.newFolder("scripts_atom_inc")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("logs_atom_inc"))
        val storageFile = File(temp.newFolder("sub_atom_inc"), "script_subscriptions.json")

        val luaBody = "log('atom_lua_v1')\n".toByteArray(Charsets.UTF_8)
        val atomXml = """
            <?xml version="1.0" encoding="UTF-8"?>
            <feed xmlns="http://www.w3.org/2005/Atom">
              <entry>
                <title>demo_atom.lua</title>
                <link href="https://example.com/demo_atom.lua" rel="enclosure" length="${luaBody.size}"/>
              </entry>
            </feed>
        """.trimIndent()

        var cancelNext = false
        var fetchCalls = 0
        val manager = ScriptSubscriptionManager(
            storageFile = storageFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = {},
            logStore = logStore,
            fetcher = RemoteFetcher { url, _ ->
                fetchCalls++
                if (cancelNext) throw CancellationException("user cancelled sync")
                when (url) {
                    "https://example.com/feed.xml" -> RemoteFetchResponse(atomXml.toByteArray(Charsets.UTF_8))
                    "https://example.com/demo_atom.lua" -> RemoteFetchResponse(luaBody, luaBody.size.toLong())
                    else -> error("Unexpected url: $url")
                }
            },
        )

        // 首次导入
        val first = manager.importFromUrl("https://example.com/feed.xml")
        assertEquals(1, first.importedIds.size)
        assertTrue(first.skippedUnchangedIds.isEmpty())
        assertEquals(1, first.diffs.size)

        // 二次相同内容导入应透传 skippedUnchangedIds 与 diffs
        val second = manager.importFromUrl("https://example.com/feed.xml")
        assertTrue(second.importedIds.isEmpty())
        assertEquals(first.importedIds, second.skippedUnchangedIds)
        assertEquals(1, second.diffs.size)
        assertTrue(second.diffs.first().isUnchanged)

        // CancellationException 不得被吞没，且对默认订阅源也不应触发备用源重试
        cancelNext = true
        val callsBeforeCancel = fetchCalls
        try {
            manager.importFromUrl(ScriptSubscriptionManager.DEFAULT_SUBSCRIPTION_URL)
            fail("Expected CancellationException to propagate")
        } catch (_: CancellationException) {
            // expected
        }
        assertEquals(
            "Cancellation should not trigger fallback fetch",
            callsBeforeCancel + 1,
            fetchCalls,
        )
    }

    @Test
    fun `recoverInterruptedUpdates cleans orphan subscription temp and payload verifier handles sha256 prefix`() {
        val scriptsRoot = temp.newFolder("scripts_tmp")
        val subDir = temp.newFolder("sub_tmp")
        val storageFile = File(subDir, "script_subscriptions.json")
        val orphanTmp = File(subDir, "script_subscriptions.json.tmp")
        orphanTmp.writeText("""[{"broken":""", Charsets.UTF_8)
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("logs_tmp"))

        ScriptSubscriptionManager(
            storageFile = storageFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = {},
            logStore = logStore,
            fetcher = RemoteFetcher { _, _ -> RemoteFetchResponse(ByteArray(0)) },
        )

        assertFalse("Orphan subscription .tmp should be cleaned on init recovery", orphanTmp.exists())
        assertTrue(
            logStore.readLines(ScriptSubscriptionManager.SUBSCRIPTION_LOG_ID)
                .any { it.contains("script_subscriptions.json.tmp") }
        )

        // DownloadPayloadVerifier: 支持 sha256: 前缀，拒绝空 sha256: 与超限体积
        val payload = "log('hello')".toByteArray(Charsets.UTF_8)
        val digest = DownloadPayloadVerifier.sha256Hex(payload)
        DownloadPayloadVerifier.verifyPayload(payload, expectedSha256 = "sha256:$digest")

        try {
            DownloadPayloadVerifier.verifyPayload(payload, expectedSha256 = "sha256:   ")
            fail("Expected IOException for empty sha256: prefix")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("SHA-256 声明为空"))
        }

        try {
            DownloadPayloadVerifier.verifyPayload(payload, maxPayloadBytes = 4L)
            fail("Expected IOException for payload exceeding maxPayloadBytes")
        } catch (e: IOException) {
            assertTrue(e.message.orEmpty().contains("安全上限"))
        }
    }
}
