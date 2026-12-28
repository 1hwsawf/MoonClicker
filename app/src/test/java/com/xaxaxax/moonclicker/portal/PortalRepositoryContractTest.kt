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
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.DownloadMirrorResolver
import com.xaxaxax.moonclicker.core.PikafishNnueManager
import com.xaxaxax.moonclicker.update.CheckOutcome
import com.xaxaxax.moonclicker.update.GitHubReleases
import com.xaxaxax.moonclicker.update.UpdateChecker
import com.xaxaxax.moonclicker.update.UpdateStore
import com.xaxaxax.moonclicker.update.AvailableUpdate
import com.xaxaxax.moonclicker.update.DownloadRecord
import java.nio.file.Files
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableStateFlow
import java.util.zip.GZIPOutputStream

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

    @Test
    fun portalApkUpdateCheck_prefersHigherPortalVersion_andPikafishDecompressRenamesToCanonical() = runBlocking {
        val tempRoot = Files.createTempDirectory("portal-update-nnue-test").toFile()
        val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        try {
            val baseUrl = "http://127.0.0.1:${server.address.port}"
            val fakeApkSha = "a".repeat(64)

            server.createContext("/api/v1/health") { ex ->
                val body = """{"ok":true,"service":"moonclicker-portal","version":"5.1.1","storageMode":"local"}""".toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }

            server.createContext("/api/v1/apks") { ex ->
                val body = """
                    {
                      "total": 2,
                      "apks": [
                        {
                          "id": 20,
                          "version": "1.2.0",
                          "platform": "android",
                          "abi": "arm64-v8a",
                          "buildType": "release",
                          "filename": "MoonClicker-1.2.0-arm64-v8a-release.apk",
                          "changelog": "新增资源站自动更新\n修复皮卡鱼重命名",
                          "sha256": "$fakeApkSha",
                          "sizeBytes": 8388608,
                          "downloads": 12,
                          "isLatest": true,
                          "downloadUrl": "/download/apk/20",
                          "createdAt": 1798465700
                        },
                        {
                          "id": 19,
                          "version": "1.1.158",
                          "platform": "android",
                          "abi": "arm64-v8a",
                          "buildType": "release",
                          "filename": "MoonClicker-1.1.158-arm64-v8a-release.apk",
                          "changelog": "old",
                          "sha256": "$fakeApkSha",
                          "sizeBytes": 8300000,
                          "downloads": 5,
                          "isLatest": false,
                          "downloadUrl": "/download/apk/19",
                          "createdAt": 1798465000
                        }
                      ]
                    }
                """.trimIndent().toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }

            server.createContext("/api/v1/extensions") { ex ->
                val body = """
                    {
                      "extensions": [
                        {
                          "slug": "pikafish-nnue",
                          "name": "皮卡鱼 NNUE 权重",
                          "version": "2026.12",
                          "description": "象棋 NNUE",
                          "filename": "pikafish_1798465603_278d3349.nnue",
                          "sha256": "",
                          "sizeBytes": 48000000,
                          "downloads": 3,
                          "storage": "local",
                          "downloadUrl": "/extensions/pikafish-nnue/download",
                          "updatedAt": 1798465603
                        }
                      ]
                    }
                """.trimIndent().toByteArray()
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, body.size.toLong())
                ex.responseBody.use { it.write(body) }
            }

            server.start()

            val repo = PortalRepository(baseUrlProvider = { baseUrl }, logStore = null)

            // 1. /api/v1/health
            val health = repo.fetchHealth().getOrThrow()
            assertTrue(health.ok)
            assertEquals("5.1.1", health.version)

            // 2. findMatchingExtensions finds pikafish_1798465603_278d3349.nnue
            val matched = repo.findMatchingExtensions(listOf("pikafish", ".nnue"))
            assertEquals(1, matched.size)
            assertEquals("pikafish_1798465603_278d3349.nnue", matched.first().filename)

            // 3. UpdateChecker detects portal 1.2.0 > installed 1.1.160 without needing GitHub
            val fakeSettings = mockk<AppSettings>(relaxed = true)
            every { fakeSettings.autoCheckUpdates } returns MutableStateFlow(true)
            every { fakeSettings.includePrereleases } returns MutableStateFlow(false)
            val memStore = object : UpdateStore {
                override var lastCheckedAtMs: Long = 0L
                override var lastAvailable: AvailableUpdate? = null
                override var skippedVersion: String? = null
                override var download: DownloadRecord? = null
            }
            val checker = UpdateChecker(
                releases = GitHubReleases(fetch = { error("GitHub should not be needed when portal has newer version") }),
                appSettings = fakeSettings,
                store = memStore,
                installedVersionName = "1.1.160",
                abis = listOf("arm64-v8a"),
                now = { 10_000L },
                portalRepository = repo,
            )
            val outcome = checker.check()
            assertTrue(outcome is CheckOutcome.Available)
            val avail = (outcome as CheckOutcome.Available).update
            assertEquals("1.2.0", avail.version.toString())
            assertEquals("$baseUrl/download/apk/20", avail.apk?.downloadUrl)
            assertEquals(fakeApkSha, avail.apk?.sha256)

            // 4. Pikafish NNUE payload detection + ZIP/GZIP extraction & rename to pikafish.nnue
            val rawNnueContent = ByteArray(4096) { (it % 251).toByte() }
            val zipFile = File(tempRoot, "pikafish_1798465603_278d3349.zip")
            ZipOutputStream(zipFile.outputStream()).use { zos ->
                zos.putNextEntry(ZipEntry("nested/pikafish_1798465603_278d3349.nnue"))
                zos.write(rawNnueContent)
                zos.closeEntry()
            }
            assertTrue(PikafishNnueManager.isPikafishNnuePayload(zipFile, zipFile.name))
            val canonicalFromZip = File(tempRoot, "from_zip/pikafish.nnue")
            val entryName = PikafishNnueManager.extractNnueFromZip(zipFile, canonicalFromZip)
            assertEquals("nested/pikafish_1798465603_278d3349.nnue", entryName)
            assertTrue(canonicalFromZip.readBytes().contentEquals(rawNnueContent))

            val gzFile = File(tempRoot, "pikafish_1798465603_278d3349.nnue.gz")
            GZIPOutputStream(gzFile.outputStream()).use { it.write(rawNnueContent) }
            assertTrue(PikafishNnueManager.isPikafishNnuePayload(gzFile, gzFile.name))
            val canonicalFromGz = File(tempRoot, "from_gz/pikafish.nnue")
            PikafishNnueManager.extractNnueFromGzip(gzFile, canonicalFromGz)
            assertTrue(canonicalFromGz.readBytes().contentEquals(rawNnueContent))

            // 5. DownloadMirrorResolver defaults to hwsawf.asia
            assertEquals("https://hwsawf.asia", DownloadMirrorResolver.AUTOLUA_PORTAL_PRIMARY_URL)
            assertTrue(DownloadMirrorResolver.portalPikafishMirrorUrls("http://hwsawf.asia/").first().startsWith("http://hwsawf.asia/"))
        } finally {
            server.stop(0)
            tempRoot.deleteRecursively()
        }
    }
}
