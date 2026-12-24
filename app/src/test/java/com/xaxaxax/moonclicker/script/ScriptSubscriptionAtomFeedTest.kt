package com.xaxaxax.moonclicker.script

import com.xaxaxax.moonclicker.core.DownloadMirrorMode
import com.xaxaxax.moonclicker.core.DownloadMirrorResolver
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScriptSubscriptionAtomFeedTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private val sampleAtomXml = """
        <?xml version="1.0" encoding="UTF-8"?>
        <feed xmlns="http://www.w3.org/2005/Atom">
          <title>AutoLua 脚本广场</title>
          <subtitle>AutoLua 社区最新发布的 Lua 自动化脚本包与更新订阅</subtitle>
          <id>http://192.168.10.5:8080/scripts</id>
          <link href="http://192.168.10.5:8080/scripts/feed.xml" rel="self" type="application/atom+xml"/>
          <link href="http://192.168.10.5:8080/scripts" rel="alternate" type="text/html"/>
          <updated>2026-12-24T17:10:52Z</updated>
          <author><name>AutoLua 社区</name></author>
          <entry>
            <title>JJ象棋 v1.0.0 [通用]</title>
            <id>http://192.168.10.5:8080/scripts?inspect=1</id>
            <link href="http://192.168.10.5:8080/scripts?inspect=1" rel="alternate" type="text/html"/>
            <link href="http://192.168.10.5:8080/scripts/1/download" rel="enclosure" type="application/zip" length="87658"/>
            <category term="通用"/>
            <author><name>hwsawf</name></author>
            <updated>2026-12-24T17:10:52Z</updated>
            <summary>分类：通用 | 版本：v1.0.0 | 作者：hwsawf | 大小：85.6 KB

自动进行排位，记得下载皮卡鱼引擎</summary>
          </entry>
        </feed>
    """.trimIndent()

    private fun buildScriptZip(luaCode: String): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            zos.putNextEntry(ZipEntry("main.lua"))
            zos.write(luaCode.toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return baos.toByteArray()
    }

    @Test
    fun parseAtomFeedEntries_rewritesLanHostToPublicFeedOrigin() {
        val entries = ScriptSubscriptionManager.parseAtomFeedEntries(
            xmlText = sampleAtomXml,
            feedUrl = "https://24356.ccwu.cc/scripts/feed.xml",
        )
        assertEquals(1, entries.size)
        val e = entries.first()
        assertEquals("JJ象棋 v1.0.0 [通用]", e.title)
        assertEquals("https://24356.ccwu.cc/scripts/1/download", e.downloadUrl)
        assertEquals(87658L, e.lengthBytes)
        assertEquals("hwsawf", e.author)
        assertEquals("通用", e.category)
        assertEquals("JJ象棋.zip", e.suggestedFileName)
    }

    @Test
    fun defaultSubscriptionAndAtomSync_importsScriptFromRewrittenUrl() = runTest {
        val scriptsRoot = tempFolder.newFolder("atom_scripts")
        val storageFile = File(tempFolder.newFolder("atom_meta"), "script_subscriptions.json")
        val zipBytes = buildScriptZip("log('jj xiangqi ready')\n")
        val xmlWithMatchingLen = sampleAtomXml.replace("length=\"87658\"", "length=\"${zipBytes.size}\"")

        val requestedUrls = mutableListOf<String>()
        val manager = ScriptSubscriptionManager(
            storageFile = storageFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = {},
            logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("atom_logs")),
            fetcher = RemoteFetcher { url, _ ->
                requestedUrls += url
                when (url) {
                    "https://24356.ccwu.cc/scripts/feed.xml" ->
                        RemoteFetchResponse(xmlWithMatchingLen.toByteArray(Charsets.UTF_8))
                    "https://24356.ccwu.cc/scripts/1/download" ->
                        RemoteFetchResponse(zipBytes, zipBytes.size.toLong())
                    else -> error("Unexpected URL: $url")
                }
            },
        )

        // 1. 默认订阅自动指向 https://24356.ccwu.cc/scripts/feed.xml
        assertEquals(1, manager.subscriptions.value.size)
        assertEquals(
            "https://24356.ccwu.cc/scripts/feed.xml",
            manager.subscriptions.value.first().url,
        )

        // 2. 列表浏览接口同样支持 Atom Feed
        val items = manager.listGitHubZipFiles("https://24356.ccwu.cc/scripts/feed.xml")
        assertEquals(1, items.size)
        assertEquals("https://24356.ccwu.cc/scripts/1/download", items.first().downloadUrl)

        // 3. 同步导入会自动下载重写后的公网 ZIP 并解包安装
        val summary = manager.syncSubscription(ScriptSubscriptionManager.DEFAULT_SUBSCRIPTION_ID)
        assertTrue("Expected no errors, got ${summary.errors}", summary.errors.isEmpty())
        assertEquals(1, summary.importedIds.size)
        val installedDir = File(scriptsRoot, summary.importedIds.first())
        assertTrue(File(installedDir, "main.lua").isFile)
        assertTrue(requestedUrls.contains("https://24356.ccwu.cc/scripts/1/download"))
    }

    @Test
    fun downloadMirrorResolver_prioritizesAutoLuaPortalUrls() {
        val ocrCandidates = DownloadMirrorResolver.resolveCandidateUrls(
            officialUrl = "https://github.com/example/ocr.zip",
            mode = DownloadMirrorMode.AUTO_MIRROR,
            extraMirrorUrls = DownloadMirrorResolver.AUTOLUA_OCR_MIRROR_URLS,
        )
        assertEquals(
            "https://lua.24356.ccwu.cc/extensions/ocr-pack-arm64-v8a-zip/download",
            ocrCandidates.first(),
        )
        assertTrue(ocrCandidates.contains("https://24356.ccwu.cc/extensions/ocr-pack-arm64-v8a-zip/download"))

        val pikafishCandidates = DownloadMirrorResolver.resolveCandidateUrls(
            officialUrl = "https://github.com/official-pikafish/Networks/releases/download/master-net/pikafish.nnue",
            mode = DownloadMirrorMode.AUTO_MIRROR,
            extraMirrorUrls = DownloadMirrorResolver.AUTOLUA_PIKAFISH_MIRROR_URLS,
        )
        assertEquals(
            "https://lua.24356.ccwu.cc/extensions/pikafish-nnue/download",
            pikafishCandidates.first(),
        )
        assertTrue(pikafishCandidates.contains("https://24356.ccwu.cc/extensions/pikafish-nnue/download"))
    }
}
