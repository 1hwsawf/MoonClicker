package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptLogLine
import com.xaxaxax.moonclicker.script.ScriptStartOutcome
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyStore
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory

class WorkbenchHttpsMcpTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val noopRunner = object : ScriptRunner {
        override fun isRunning(scriptId: String) = false
        override suspend fun start(script: Script) = ScriptStartOutcome.Started
        override suspend fun startOnDisplay(script: Script, displayId: Int) = ScriptStartOutcome.Started
        override suspend fun stop(scriptId: String?) = Unit
    }

    private val noopStream = object : ScriptStream {
        override val logLines: Flow<ScriptLogLine> = emptyFlow()
        override val sharedData: Flow<Map<String, Map<String, Any>>> = emptyFlow()
        override val runningScriptIds: Flow<List<String>> = emptyFlow()
    }

    @Test
    fun `certificate store generates valid x509 v3 cert with SANs, persists across reloads, and regenerates on IP change`() {
        val ksFile = File(tmp.root, WorkbenchTlsCertificateStore.FILE_NAME)
        val store = WorkbenchTlsCertificateStore(ksFile)

        val first = store.getOrCreate("192.168.10.25")
        assertTrue(ksFile.isFile)
        assertEquals(3, first.certificate.version)
        assertTrue("127.0.0.1" in first.sanIps)
        assertTrue("192.168.10.25" in first.sanIps)
        assertTrue(first.pemCertificate.contains("BEGIN CERTIFICATE"))
        assertTrue(first.sha256Fingerprint.split(":").size == 32)

        // 重载同一 IP 必须复用持久化证书与相同指纹
        val reloaded = store.getOrCreate("192.168.10.25")
        assertEquals(first.sha256Fingerprint, reloaded.sha256Fingerprint)
        assertEquals(first.pemCertificate, reloaded.pemCertificate)

        // 切换局域网 IP 后自动重建并包含新 IP
        val rotated = store.getOrCreate("10.0.0.88")
        assertTrue("10.0.0.88" in rotated.sanIps)
        assertTrue("127.0.0.1" in rotated.sanIps)
        assertNotEquals(first.sha256Fingerprint, rotated.sha256Fingerprint)
    }

    @Test
    fun `mcp and workbench routes work simultaneously over HTTP and HTTPS with TLS verification`() = runBlocking {
        val scriptsRoot = tmp.newFolder("scripts")
        val ksFile = File(tmp.root, WorkbenchTlsCertificateStore.FILE_NAME)
        val tlsMaterial = WorkbenchTlsCertificateStore(ksFile).getOrCreate("127.0.0.1")

        var boundHttpsPort = -1
        val httpServer = embeddedServer(
            CIO,
            port = 0,
            host = "127.0.0.1",
            watchPaths = emptyList(),
            module = {
                workbenchModule(
                    scriptsRoot = scriptsRoot,
                    scriptRunner = noopRunner,
                    scriptStream = noopStream,
                    tlsInfoProvider = {
                        WorkbenchTlsInfo(
                            enabled = boundHttpsPort > 0,
                            httpPort = 0,
                            httpsPort = boundHttpsPort,
                            sha256Fingerprint = tlsMaterial.sha256Fingerprint,
                            sanIps = tlsMaterial.sanIps.toList(),
                            mcpHttpsUrl = "https://127.0.0.1:$boundHttpsPort/mcp",
                        )
                    },
                    tlsPemProvider = { tlsMaterial.pemCertificate },
                )
            },
        ).start(wait = false)

        val httpPort = httpServer.engine.resolvedConnectors().first().port
        val proxy = WorkbenchTlsProxy(
            bindHost = "127.0.0.1",
            httpsPort = 0,
            upstreamHost = "127.0.0.1",
            upstreamPort = httpPort,
            tlsMaterial = tlsMaterial,
        )

        try {
            boundHttpsPort = proxy.start()
            assertTrue(boundHttpsPort > 0)
            assertTrue(proxy.isRunning())

            // 用刚签发的自签名证书构造严格校验的客户端 SSLContext（不使用 trust-all）
            val clientSslContext = buildPinnedClientSslContext(tlsMaterial)

            // 1. HTTP & HTTPS /health 双栈同时可用
            assertEquals(200 to "OK", httpGet("http://127.0.0.1:$httpPort/health"))
            assertEquals(200 to "OK", httpsGet("https://127.0.0.1:$boundHttpsPort/health", clientSslContext))

            // 2. /tls/info 与 /tls/cert 均返回正确元数据与 PEM
            val (infoCode, infoBody) = httpsGet("https://127.0.0.1:$boundHttpsPort/tls/info", clientSslContext)
            assertEquals(200, infoCode)
            val infoJson = Json.parseToJsonElement(infoBody).jsonObject
            assertTrue(infoJson["enabled"]!!.jsonPrimitive.boolean)
            assertEquals(tlsMaterial.sha256Fingerprint, infoJson["sha256Fingerprint"]!!.jsonPrimitive.content)

            val (certCode, certPem) = httpGet("http://127.0.0.1:$httpPort/tls/cert")
            assertEquals(200, certCode)
            assertEquals(tlsMaterial.pemCertificate.trim(), certPem.trim())

            // 3. HTTP & HTTPS /mcp initialize 与 tools/list 双栈返回一致结果
            val initPayload = """{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2024-11-05","capabilities":{},"clientInfo":{"name":"test","version":"1.0"}}}"""
            val (httpInitCode, httpInitBody) = httpPostJson("http://127.0.0.1:$httpPort/mcp", initPayload)
            val (httpsInitCode, httpsInitBody) = httpsPostJson("https://127.0.0.1:$boundHttpsPort/mcp", initPayload, clientSslContext)
            assertEquals(200, httpInitCode)
            assertEquals(200, httpsInitCode)
            assertTrue(httpInitBody.contains("\"serverInfo\""))
            assertTrue(httpsInitBody.contains("\"serverInfo\""))

            val listPayload = """{"jsonrpc":"2.0","id":2,"method":"tools/list","params":{}}"""
            val (httpListCode, httpListBody) = httpPostJson("http://127.0.0.1:$httpPort/mcp", listPayload)
            val (httpsListCode, httpsListBody) = httpsPostJson("https://127.0.0.1:$boundHttpsPort/mcp", listPayload, clientSslContext)
            assertEquals(200, httpListCode)
            assertEquals(200, httpsListCode)
            val httpTools = Json.parseToJsonElement(httpListBody).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
            val httpsTools = Json.parseToJsonElement(httpsListBody).jsonObject["result"]!!.jsonObject["tools"]!!.jsonArray
            assertTrue(httpTools.isNotEmpty())
            assertEquals(httpTools.size, httpsTools.size)
        } finally {
            proxy.stop()
            assertFalse(proxy.isRunning())
            httpServer.stop(200, 1000)
        }

        // 4. 停止后 HTTPS 端口应已释放无法连接
        try {
            httpsGet("https://127.0.0.1:$boundHttpsPort/health", buildPinnedClientSslContext(tlsMaterial))
            fail("Expected connection failure after proxy.stop()")
        } catch (_: Exception) {
            // expected
        }
    }

    private fun buildPinnedClientSslContext(material: WorkbenchTlsMaterial): SSLContext {
        val trustStore = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("moonclicker", material.certificate)
        }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trustStore)
        }
        return SSLContext.getInstance("TLS").apply {
            init(null, tmf.trustManagers, null)
        }
    }

    private fun httpGet(url: String): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            requestMethod = "GET"
        }
        return readResponse(conn)
    }

    private fun httpsGet(url: String, sslContext: SSLContext): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = sslContext.socketFactory
            connectTimeout = 5000
            readTimeout = 5000
            requestMethod = "GET"
        }
        return readResponse(conn)
    }

    private fun httpPostJson(url: String, body: String): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 5000
            readTimeout = 5000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        return readResponse(conn)
    }

    private fun httpsPostJson(url: String, body: String, sslContext: SSLContext): Pair<Int, String> {
        val conn = (URL(url).openConnection() as HttpsURLConnection).apply {
            sslSocketFactory = sslContext.socketFactory
            connectTimeout = 5000
            readTimeout = 5000
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
        }
        conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        return readResponse(conn)
    }

    private fun readResponse(conn: HttpURLConnection): Pair<Int, String> {
        return try {
            val code = conn.responseCode
            val stream = if (code in 200..399) conn.inputStream else conn.errorStream
            val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            code to text
        } finally {
            conn.disconnect()
        }
    }
}
