package com.xaxaxax.moonclicker.script

import com.sun.net.httpserver.HttpServer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

/**
 * AUD-B27 契约单测：覆盖 ScriptHttpClient 有界流读/CRLF 防护/RFC6265 Cookie 防伪造/孤儿清理
 * 与 ScriptKvStore 外部修改热感知/写盘失败回滚/异常 JSON 降级/孤儿清理。
 */
class HttpAndKvHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var server: HttpServer
    private var baseUrl: String = ""

    @Before
    fun setUp() {
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        server.createContext("/big") { ex ->
            val payload = ByteArray(4096) { 'A'.code.toByte() }
            ex.sendResponseHeaders(200, payload.size.toLong())
            ex.responseBody.use { it.write(payload) }
        }
        server.createContext("/cookie-spoof") { ex ->
            // 尝试伪造跨域 Cookie，以及设置限定 /api 路径的合法 Cookie
            ex.responseHeaders.add("Set-Cookie", "evil=1; Domain=bank.example.com; Path=/")
            ex.responseHeaders.add("Set-Cookie", "scoped=ok; Path=/api")
            val resp = "done".toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/api/echo") { ex ->
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            val resp = cookie.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.createContext("/api-evil/echo") { ex ->
            val cookie = ex.requestHeaders.getFirst("Cookie").orEmpty()
            val resp = cookie.toByteArray(Charsets.UTF_8)
            ex.sendResponseHeaders(200, resp.size.toLong())
            ex.responseBody.use { it.write(resp) }
        }
        server.start()
        baseUrl = "http://127.0.0.1:${server.address.port}"
    }

    @After
    fun tearDown() {
        server.stop(0)
    }

    @Test
    fun httpClientEnforcesBodyAndDownloadLimitsBlocksCrlfAndCleansOrphanParts() {
        val scriptDir = tempFolder.newFolder("http_limits")
        val client = ScriptHttpClient(
            scriptDir = scriptDir,
            maxMemoryBodyBytes = 1024L,
            maxDownloadBytes = 2048L,
        )

        // 1. 超过内存上限应直接拒绝并返回 ok=false
        val memFail = Json.parseToJsonElement(client.execute("GET", "$baseUrl/big")).jsonObject
        assertFalse(memFail["ok"]!!.jsonPrimitive.boolean)
        assertTrue(memFail["error"]!!.jsonPrimitive.content.contains("内存上限"))

        // 2. 超过流式下载上限应拒绝且不残留目标文件与 .part 文件
        val dlFail = Json.parseToJsonElement(
            client.execute("GET", "$baseUrl/big", headersJson = """{"X-MC-Download-To":"dl/huge.bin"}"""),
        ).jsonObject
        assertFalse(dlFail["ok"]!!.jsonPrimitive.boolean)
        assertTrue(dlFail["error"]!!.jsonPrimitive.content.contains("安全上限"))
        assertFalse(File(scriptDir, "dl/huge.bin").exists())
        val leftoverParts = File(scriptDir, "dl").listFiles()?.filter { it.name.endsWith(".part") }.orEmpty()
        assertTrue("下载失败不应残留 .part: $leftoverParts", leftoverParts.isEmpty())

        // 3. CRLF 请求头注入应被拦截
        val crlfFail = Json.parseToJsonElement(
            client.execute("GET", "$baseUrl/api/echo", headersJson = """{"X-Test":"ok\r\nInjected: 1"}"""),
        ).jsonObject
        assertFalse(crlfFail["ok"]!!.jsonPrimitive.boolean)
        assertTrue(crlfFail["error"]!!.jsonPrimitive.content.contains("换行符"))

        // 4. 孤儿 .tmp 与 .part 对称清理
        File(scriptDir, "${ScriptHttpClient.COOKIE_FILE_NAME}.tmp").writeText("stale")
        File(scriptDir, "dl/orphan.bin.12345678.part").apply {
            parentFile?.mkdirs()
            writeText("partial")
        }
        assertEquals(2, client.cleanupOrphanTemps())
        assertFalse(File(scriptDir, "${ScriptHttpClient.COOKIE_FILE_NAME}.tmp").exists())
        assertFalse(File(scriptDir, "dl/orphan.bin.12345678.part").exists())
    }

    @Test
    fun httpClientRejectsCrossDomainCookieSpoofingAndEnforcesExactPathBoundary() {
        val scriptDir = tempFolder.newFolder("http_cookie_sec")
        val client = ScriptHttpClient(scriptDir = scriptDir)

        val setRes = Json.parseToJsonElement(client.execute("GET", "$baseUrl/cookie-spoof")).jsonObject
        assertTrue(setRes["ok"]!!.jsonPrimitive.boolean)

        val stored = client.listCookies()
        assertFalse("跨域伪造 Cookie 不应被写入", stored.any { it.name == "evil" })
        assertTrue("同域合法 Cookie 应被写入", stored.any { it.name == "scoped" && it.path == "/api" })

        val apiEcho = Json.parseToJsonElement(client.execute("GET", "$baseUrl/api/echo")).jsonObject
        assertEquals("scoped=ok", apiEcho["body"]!!.jsonPrimitive.content)

        // /api-evil 不是 /api 的子路径，不得携带 scoped Cookie
        val evilPathEcho = Json.parseToJsonElement(client.execute("GET", "$baseUrl/api-evil/echo")).jsonObject
        assertEquals("", evilPathEcho["body"]!!.jsonPrimitive.content)
    }

    @Test
    fun kvStoreHotReloadsExternalDiskUpdatesAndCleansOrphanTemps() {
        val scriptDir = tempFolder.newFolder("kv_hot")
        val globalDir = tempFolder.newFolder("kv_global")
        val store = ScriptKvStore(scriptDir = scriptDir, globalBaseDir = globalDir)

        store.setRaw(null, "ui_param.speed", "1")
        assertEquals("1", store.getRaw(null, "ui_param.speed"))

        // 模拟悬浮窗调参或生命周期钩子在外部更新同一份 .moonclicker_kv.json
        val kvFile = File(scriptDir, ".moonclicker_kv.json")
        kvFile.writeText("""{"ui_param.speed":99,"_lifecycle.state":"running"}""", Charsets.UTF_8)
        kvFile.setLastModified(System.currentTimeMillis() + 5_000L)

        // 运行中脚本再次读取应立即感知外部更新而非返回陈旧缓存
        assertEquals("99", store.getRaw(null, "ui_param.speed"))
        assertEquals("\"running\"", store.getRaw(null, "_lifecycle.state"))

        // 孤儿 .json.tmp 清理（脚本目录 + 全局 kv 目录）
        val localTmp = File(scriptDir, ".moonclicker_kv.json.tmp").apply { writeText("stale") }
        val globalKvDir = File(globalDir, "kv").apply { mkdirs() }
        val globalTmp = File(globalKvDir, "shared.json.tmp").apply { writeText("stale") }
        assertEquals(2, store.cleanupOrphanTemps())
        assertFalse(localTmp.exists())
        assertFalse(globalTmp.exists())

        // 模拟磁盘写失败（将目标路径占为同名目录），dispatch 应捕获异常并返回结构化错误而非崩毁，且不污染内存缓存
        val badScriptDir = tempFolder.newFolder("kv_bad_disk")
        File(badScriptDir, ".moonclicker_kv.json").mkdirs()
        val badStore = ScriptKvStore(scriptDir = badScriptDir, globalBaseDir = null)
        val failResp = Json.parseToJsonElement(
            badStore.dispatch("set", null, "k1", "123".toByteArray()).decodeToString(),
        ).jsonObject
        assertFalse(failResp["ok"]!!.jsonPrimitive.boolean)
        assertFalse(File(badScriptDir, ".moonclicker_kv.json.tmp").exists())
        assertFalse("写盘失败后内存缓存不应残留脏键", badStore.has(null, "k1"))
    }
}
