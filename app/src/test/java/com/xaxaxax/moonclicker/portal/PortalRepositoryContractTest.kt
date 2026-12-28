package com.xaxaxax.moonclicker.portal

import com.sun.net.httpserver.HttpServer
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.ScriptArchive
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetSocketAddress
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class PortalRepositoryContractTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun normalizeBaseUrl_andExtractShareCode_handleValidAndMalformedInputs() {
        assertEquals("https://hwsawf.asia", PortalRepository.normalizeBaseUrl("hwsawf.asia/"))
        assertEquals("https://hwsawf.asia", PortalRepository.normalizeBaseUrl("https://hwsawf.asia///"))
        assertEquals("http://127.0.0.1:8080", PortalRepository.normalizeBaseUrl("http://127.0.0.1:8080/"))
        assertEquals(PortalRepository.DEFAULT_PORTAL_BASE_URL, PortalRepository.normalizeBaseUrl("ftp://evil.com"))
        assertEquals(PortalRepository.DEFAULT_PORTAL_BASE_URL, PortalRepository.normalizeBaseUrl("https://bad\nhost.com"))
        assertEquals(PortalRepository.DEFAULT_PORTAL_BASE_URL, PortalRepository.normalizeBaseUrl("   "))

        assertEquals("AB12CD34", PortalRepository.extractShareCode("ab12cd34"))
        assertEquals("XY_99-Z", PortalRepository.extractShareCode("https://hwsawf.asia/s/xy_99-z"))
        assertEquals("CODE88", PortalRepository.extractShareCode("https://hwsawf.asia/s/code88/download"))
        assertEquals("QRY777", PortalRepository.extractShareCode("https://hwsawf.asia/share?code=qry777"))
        assertEquals("API666", PortalRepository.extractShareCode("https://hwsawf.asia/api/v1/share/api666"))
        assertNull(PortalRepository.extractShareCode("../etc/passwd"))
        assertNull(PortalRepository.extractShareCode("ab"))
        assertNull(PortalRepository.extractShareCode("bad\ncode"))
    }

    @Test
    fun portalRepository_fetchesScriptsExtensions_resolvesShareCodes_andVerifiesSha256EndToEnd() = runBlocking {
        val sampleZipBytes = buildSampleScriptZip("print('hello portal')\n")
        val sampleSha256 = sha256Hex(sampleZipBytes)
        val logs = PersistentLogStore.forDirectory(tmp.newFolder("portal_logs"))

        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val baseUrl = "http://127.0.0.1:${server.address.port}"
        try {
            server.createContext("/api/v1/scripts") { ex ->
                val body = """
                    {
                      "total": 1,
                      "scripts": [
                        {
                          "id": 7,
                          "name": "自动日常脚本",
                          "version": "2.1.0",
                          "category": "日常",
                          "platform": "android",
                          "platformLabel": "Android",
                          "description": "自动完成日常任务",
                          "author": "admin",
                          "sha256": "$sampleSha256",
                          "sizeBytes": ${sampleZipBytes.size},
                          "downloads": 42,
                          "storage": "local",
                          "downloadUrl": "$baseUrl/scripts/7/download",
                          "updatedAt": 1735300000
                        }
                      ]
                    }
                """.trimIndent().toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }

            server.createContext("/api/v1/extensions") { ex ->
                val body = """
                    {
                      "total": 1,
                      "extensions": [
                        {
                          "slug": "ocr-cn-pack",
                          "name": "中文高精度 OCR 插件",
                          "version": "1.3.0",
                          "description": "PP-OCR 中文识别包",
                          "filename": "ocr-cn-pack.zip",
                          "sha256": "$sampleSha256",
                          "sizeBytes": ${sampleZipBytes.size},
                          "downloads": 18,
                          "storage": "local",
                          "downloadUrl": "$baseUrl/api/v1/extensions/ocr-cn-pack/download",
                          "updatedAt": 1735300000
                        }
                      ]
                    }
                """.trimIndent().toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }

            server.createContext("/api/v1/share/SCRIPT01") { ex ->
                val body = """
                    {
                      "ok": true,
                      "kind": "script",
                      "shareCode": "SCRIPT01",
                      "shareStatus": "active",
                      "shareExpiresAt": 0,
                      "shareMaxDownloads": 10,
                      "shareDownloads": 3,
                      "remainingDownloads": 7,
                      "id": 7,
                      "slug": null,
                      "name": "分享测试脚本",
                      "version": "1.0.0",
                      "category": "通用",
                      "description": "分享码下载测试",
                      "author": "authorA",
                      "sha256": "$sampleSha256",
                      "sizeBytes": ${sampleZipBytes.size},
                      "downloads": 3,
                      "downloadUrl": "$baseUrl/s/SCRIPT01/download",
                      "shareUrl": "$baseUrl/s/SCRIPT01",
                      "updatedAt": 1735300000
                    }
                """.trimIndent().toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json; charset=utf-8")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }

            server.createContext("/api/v1/share/EXPIRED1") { ex ->
                val body = """{"ok":false,"error":"share_expired"}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(410, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }

            server.createContext("/api/v1/share/LIMIT99") { ex ->
                val body = """{"ok":false,"error":"share_limit_reached","shareMaxDownloads":5}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(410, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }

            server.createContext("/api/v1/share/MISSING1") { ex ->
                val body = """{"ok":false,"error":"share_code_not_found"}""".toByteArray(Charsets.UTF_8)
                ex.sendResponseHeaders(404, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }

            server.createContext("/s/SCRIPT01/download") { ex ->
                ex.sendResponseHeaders(200, sampleZipBytes.size.toLong())
                ex.responseBody.use { it.write(sampleZipBytes) }
            }

            server.start()

            val repo = PortalRepository(baseUrlProvider = { baseUrl }, logStore = logs)
            assertEquals("$baseUrl/scripts/feed.xml", repo.portalScriptsFeedUrl())

            // 1. Fetch scripts & extensions
            val scripts = repo.fetchScripts(platform = "android").getOrThrow()
            assertEquals(1, scripts.size)
            assertEquals("自动日常脚本", scripts[0].name)
            assertEquals("$baseUrl/scripts/7/download", scripts[0].downloadUrl)

            val exts = repo.fetchExtensions().getOrThrow()
            assertEquals(1, exts.size)
            assertEquals("ocr-cn-pack", exts[0].slug)

            // 2. Lookup share codes (found / expired / limit / not found)
            val found = repo.lookupShareCode("$baseUrl/s/script01")
            assertTrue(found is PortalShareLookupResult.Found)
            val item = (found as PortalShareLookupResult.Found).item
            assertTrue(item.isScript)
            assertEquals("SCRIPT01", item.shareCode)
            assertEquals(7, item.remainingDownloads)

            assertTrue(repo.lookupShareCode("EXPIRED1") is PortalShareLookupResult.Expired)
            assertTrue(repo.lookupShareCode("LIMIT99") is PortalShareLookupResult.LimitReached)
            assertTrue(repo.lookupShareCode("MISSING1") is PortalShareLookupResult.NotFound)

            // 3. Download with valid SHA-256 and import via ScriptArchive
            val okFile = File(tmp.root, "ok_script.zip")
            val dlOk = repo.downloadVerifiedToFile(item.downloadUrl, okFile, expectedSha256 = item.sha256)
            assertTrue(dlOk.isSuccess)
            val scriptsRoot = tmp.newFolder("scripts_root")
            val imported = okFile.inputStream().use { ScriptArchive.import(it, scriptsRoot, suggestedName = item.name) }
            assertTrue(imported is ScriptArchive.ImportResult.Imported)

            // 4. Download with tampered SHA-256 must fail and delete the staging file
            val badFile = File(tmp.root, "bad_script.zip")
            val dlBad = repo.downloadVerifiedToFile(item.downloadUrl, badFile, expectedSha256 = "0".repeat(64))
            assertTrue(dlBad.isFailure)
            assertFalse(badFile.exists())

            val logLines = logs.readLines(PortalRepository.PORTAL_LOG_ID)
            assertTrue(logLines.any { it.contains("PORTAL_SHARE_HIT") })
            assertTrue(logLines.any { it.contains("PORTAL_SHA_MISMATCH") })
        } finally {
            server.stop(0)
        }
    }

    private fun buildSampleScriptZip(mainLua: String): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("main.lua"))
            zos.write(mainLua.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("script.json"))
            zos.write("""{"name":"分享测试脚本","uniqueId":"com.hwsawf.portal.test"}""".toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
}
