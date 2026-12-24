package com.xaxaxax.moonclicker.script

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

class ScriptHttpClientTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: HttpServer
    private var baseUrl: String = ""

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/login") { ex ->
            ex.responseHeaders.add("Set-Cookie", "sid=abc123; Path=/; Max-Age=3600")
            val resp = "logged_in".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/whoami") { ex ->
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            val leaked = ex.requestHeaders.keys.any { it.startsWith("X-MC-", ignoreCase = true) }
            val resp = "cookie=$cookie;leaked=$leaked".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/download") { ex ->
            val payload = ByteArray(32 * 1024) { (it % 251).toByte() }
            ex.responseHeaders.add("Content-Type", "application/octet-stream")
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        server.createContext("/upload") { ex ->
            val ct = ex.requestHeaders.getFirst("Content-Type").orEmpty()
            val bodyText = ex.requestBody.use { it.readBytes().decodeToString() }
            val ok = ct.startsWith("multipart/form-data; boundary=") &&
                bodyText.contains("name=\"note\"") &&
                bodyText.contains("hello_world") &&
                bodyText.contains("filename=\"sample.txt\"") &&
                bodyText.contains("FILE_PAYLOAD_123")
            val resp = if (ok) "UPLOAD_OK" else "UPLOAD_BAD:$ct"
            val bytes = resp.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(if (ok) 200 else 400, bytes.size.toLong())
            ex.responseBody.use { it.write(bytes) }
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun persistsCookiesAcrossClientRestartsAndSupportsSymmetricClear() {
        val scriptDir = tempFolder.newFolder("http_cookie")
        val client1 = ScriptHttpClient(scriptDir = scriptDir)

        val r1 = Json.parseToJsonElement(client1.execute("GET", "$baseUrl/login")).jsonObject
        assertTrue(r1["ok"]!!.jsonPrimitive.boolean)
        assertEquals(200, r1["status"]!!.jsonPrimitive.int)
        assertTrue(File(scriptDir, ScriptHttpClient.COOKIE_FILE_NAME).isFile)

        // 模拟脚本重启，新实例自动从磁盘恢复 Cookie，并验证内部控制头不会泄漏
        val client2 = ScriptHttpClient(scriptDir = scriptDir)
        val r2 = Json.parseToJsonElement(
            client2.execute("GET", "$baseUrl/whoami", headersJson = """{"X-MC-Read-Timeout-Ms":"5000"}"""),
        ).jsonObject
        assertTrue(r2["ok"]!!.jsonPrimitive.boolean)
        assertEquals("cookie=sid=abc123;leaked=false", r2["body"]!!.jsonPrimitive.content)

        // 对称清空 Cookie
        val r3 = Json.parseToJsonElement(
            client2.execute("GET", "$baseUrl/whoami", headersJson = """{"X-MC-Cookie-Clear":"true"}"""),
        ).jsonObject
        assertEquals("cookie=;leaked=false", r3["body"]!!.jsonPrimitive.content)
        assertFalse(File(scriptDir, ScriptHttpClient.COOKIE_FILE_NAME).exists())
    }

    @Test
    fun streamsDownloadToSandboxAndBlocksPathTraversal() {
        val scriptDir = tempFolder.newFolder("http_dl")
        val client = ScriptHttpClient(scriptDir = scriptDir)

        val okRes = Json.parseToJsonElement(
            client.execute(
                "GET",
                "$baseUrl/download",
                headersJson = """{"X-MC-Download-To":"downloads/asset.bin"}""",
            ),
        ).jsonObject
        assertTrue(okRes["ok"]!!.jsonPrimitive.boolean)
        assertEquals(32L * 1024L, okRes["bytes_written"]!!.jsonPrimitive.long)
        val downloaded = File(scriptDir, "downloads/asset.bin")
        assertTrue(downloaded.isFile)
        assertEquals(32 * 1024, downloaded.length().toInt())

        val badRes = Json.parseToJsonElement(
            client.execute(
                "GET",
                "$baseUrl/download",
                headersJson = """{"X-MC-Download-To":"../escape.bin"}""",
            ),
        ).jsonObject
        assertFalse(badRes["ok"]!!.jsonPrimitive.boolean)
        assertTrue(badRes["error"]!!.jsonPrimitive.content.contains("越界"))
    }

    @Test
    fun uploadsMultipartFileFromSandboxAndValidatesProxySpecs() {
        val scriptDir = tempFolder.newFolder("http_up")
        File(scriptDir, "sample.txt").writeText("FILE_PAYLOAD_123", Charsets.UTF_8)
        val client = ScriptHttpClient(scriptDir = scriptDir)

        val res = Json.parseToJsonElement(
            client.execute(
                "POST",
                "$baseUrl/upload",
                headersJson = """{"X-MC-Multipart-File":"upload_file=sample.txt","X-MC-Multipart-Fields":"note=hello_world"}""",
            ),
        ).jsonObject
        assertTrue("Unexpected upload response: $res", res["ok"]!!.jsonPrimitive.boolean)
        assertEquals("UPLOAD_OK", res["body"]!!.jsonPrimitive.content)

        // 代理配置解析与 LAN 直连校验
        val httpProxy = client.resolveProxy(URL("https://example.com"), "http://10.0.0.2:8080")
        assertEquals(Proxy.Type.HTTP, httpProxy?.type())
        val socksProxy = client.resolveProxy(URL("https://example.com"), "socks5://10.0.0.2:1080")
        assertEquals(Proxy.Type.SOCKS, socksProxy?.type())
        val directProxy = client.resolveProxy(URL("https://example.com"), "direct")
        assertEquals(Proxy.NO_PROXY, directProxy)
        val lanProxy = client.resolveProxy(URL("http://192.168.1.5/api"), null)
        assertEquals(Proxy.NO_PROXY, lanProxy)

        // 取消令牌立即短路
        val token = ScriptCancellationToken().apply { cancel() }
        val cancelled = Json.parseToJsonElement(
            client.execute("GET", "$baseUrl/whoami", cancellationToken = token),
        ).jsonObject
        assertFalse(cancelled["ok"]!!.jsonPrimitive.boolean)
        assertTrue(cancelled["cancelled"]!!.jsonPrimitive.boolean)
    }
}
