package com.xaxaxax.moonclicker.script

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

class ScriptSubscriptionRollbackTest {

    @get:Rule
    val temp = TemporaryFolder()

    private fun createExistingScript(root: File, id: String, luaBody: String): File {
        val dir = File(root, id)
        dir.mkdirs()
        File(dir, Script.MAIN_FILE).writeText(luaBody, Charsets.UTF_8)
        File(dir, Script.META_FILE).writeText("""{"uniqueId":"12345678","name":"$id"}""", Charsets.UTF_8)
        return dir
    }

    @Test
    fun `truncated download is rejected without damaging existing script and logs failure`() = runBlocking {
        val scriptsRoot = temp.newFolder("scripts_trunc")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("logs_trunc"))
        val storageFile = File(temp.newFolder("sub_trunc"), "script_subscriptions.json")
        val existing = createExistingScript(scriptsRoot, "daily", "log('v1_stable')")

        val manager = ScriptSubscriptionManager(
            storageFile = storageFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = {},
            logStore = logStore,
            fetcher = RemoteFetcher { _, _ ->
                // 声明 100 字节但仅返回 12 字节，模拟网络中途断连截断
                RemoteFetchResponse(bytes = "log('part')".toByteArray(), contentLength = 100L)
            },
        )

        val summary = manager.importFromUrl("https://example.com/daily.lua", overwrite = true)

        assertEquals(0, summary.count)
        assertTrue(summary.errors.any { it.contains("下载截断") })
        assertEquals("log('v1_stable')", File(existing, Script.MAIN_FILE).readText())
        val logs = logStore.readLines(ScriptSubscriptionManager.SUBSCRIPTION_LOG_ID)
        assertTrue(logs.any { it.contains("下载截断") })
    }

    @Test
    fun `manifest sha256 mismatch rejects corrupt payload and preserves existing script`() = runBlocking {
        val scriptsRoot = temp.newFolder("scripts_sha")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("logs_sha"))
        val storageFile = File(temp.newFolder("sub_sha"), "script_subscriptions.json")
        val existing = createExistingScript(scriptsRoot, "farm", "log('v1_good')")

        val manifestJson = """
            {
              "scripts": [
                {
                  "url": "https://example.com/farm.lua",
                  "sha256": "0000000000000000000000000000000000000000000000000000000000000000"
                }
              ]
            }
        """.trimIndent()

        val manager = ScriptSubscriptionManager(
            storageFile = storageFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = {},
            logStore = logStore,
            fetcher = RemoteFetcher { url, _ ->
                when {
                    url.endsWith("manifest.json") -> RemoteFetchResponse(manifestJson.toByteArray())
                    else -> RemoteFetchResponse("log('v2_tampered')".toByteArray())
                }
            },
        )

        val summary = manager.importFromUrl("https://example.com/manifest.json", overwrite = true)

        assertEquals(0, summary.count)
        assertTrue(summary.errors.any { it.contains("摘要校验失败") })
        assertEquals("log('v1_good')", File(existing, Script.MAIN_FILE).readText())
        val logs = logStore.readLines(ScriptSubscriptionManager.SUBSCRIPTION_LOG_ID)
        assertTrue(logs.any { it.contains("摘要校验失败") })
    }

    @Test
    fun `corrupt zip and html error page are rejected without touching installed script`() = runBlocking {
        val scriptsRoot = temp.newFolder("scripts_corrupt")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("logs_corrupt"))
        val storageFile = File(temp.newFolder("sub_corrupt"), "script_subscriptions.json")
        val existing = createExistingScript(scriptsRoot, "bot", "log('v1_bot')")

        val manager = ScriptSubscriptionManager(
            storageFile = storageFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = {},
            logStore = logStore,
            fetcher = RemoteFetcher { url, _ ->
                when {
                    url.endsWith(".zip") -> RemoteFetchResponse(byteArrayOf(0x50, 0x4B, 0x03, 0x04, 0x11, 0x22))
                    else -> RemoteFetchResponse("<!DOCTYPE html><html><body>502 Bad Gateway</body></html>".toByteArray())
                }
            },
        )

        val zipRes = manager.importFromUrl("https://example.com/bot.zip", overwrite = true)
        assertEquals(0, zipRes.count)
        assertTrue(zipRes.errors.isNotEmpty())

        val htmlRes = manager.importFromUrl("https://example.com/bot.lua", overwrite = true)
        assertEquals(0, htmlRes.count)
        assertTrue(htmlRes.errors.any { it.contains("HTML") })
        assertTrue("bot" in htmlRes.rolledBackIds)

        // 旧版本保持完好且不遗留 .sub-* 临时目录
        assertEquals("log('v1_bot')", File(existing, Script.MAIN_FILE).readText())
        assertTrue(scriptsRoot.listFiles()!!.none { AtomicScriptTransaction.isInternalDirName(it.name) })
    }

    @Test
    fun `mid-swap failure rolls back atomically to previous version and records persisted rollback log`() = runBlocking {
        val scriptsRoot = temp.newFolder("scripts_rb")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("logs_rb"))
        val storageFile = File(temp.newFolder("sub_rb"), "script_subscriptions.json")
        val existing = createExistingScript(scriptsRoot, "arena", "log('v1_previous')")

        val manager = ScriptSubscriptionManager(
            storageFile = storageFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = {},
            logStore = logStore,
            fetcher = RemoteFetcher { _, _ ->
                RemoteFetchResponse("log('v2_new')".toByteArray())
            },
            beforeCommitHook = {
                throw IOException("模拟磁盘空间不足导致切换中断")
            },
        )

        val (_, summary) = manager.addSubscription("测试源", "https://example.com/arena.lua")

        assertEquals(0, summary.count)
        assertEquals(listOf("arena"), summary.rolledBackIds)
        assertTrue(summary.errors.any { it.contains("已自动回滚") })
        assertEquals("log('v1_previous')", File(existing, Script.MAIN_FILE).readText())
        // 清理干净：无残留备份与事务日志
        assertEquals(listOf("arena"), scriptsRoot.listFiles()!!.map { it.name })

        // 校验订阅元数据与 PersistentLogStore 落盘
        val sub = manager.subscriptions.value.first { it.name == "测试源" }
        assertEquals(1, sub.lastRollbackCount)
        assertTrue(sub.lastError!!.contains("回滚"))
        assertTrue(logStore.readLines(ScriptSubscriptionManager.SUBSCRIPTION_LOG_ID).any { it.contains("ROLLBACK") })
        assertTrue(logStore.readLines("arena").any { it.contains("SUBSCRIPTION_ROLLBACK") })
    }

    @Test
    fun `crash-restart recovery restores interrupted script update from transaction journal`() {
        val scriptsRoot = temp.newFolder("scripts_recover")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("logs_recover"))
        val storageFile = File(temp.newFolder("sub_recover"), "script_subscriptions.json")

        // 模拟上次更新在把原目录移走后、新目录写入完成前被强杀
        val backupDir = File(scriptsRoot, "${AtomicScriptTransaction.BACKUP_PREFIX}quest-tx1")
        backupDir.mkdirs()
        File(backupDir, Script.MAIN_FILE).writeText("log('recovered_v1')")
        val staleStaging = File(scriptsRoot, "${AtomicScriptTransaction.STAGING_PREFIX}tx1")
        staleStaging.mkdirs()
        File(staleStaging, "partial.tmp").writeText("half")
        val journalFile = File(scriptsRoot, "${AtomicScriptTransaction.JOURNAL_PREFIX}tx1${AtomicScriptTransaction.JOURNAL_SUFFIX}")
        journalFile.writeText(
            Json.encodeToString(
                ScriptSwapJournal(
                    targetDirName = "quest",
                    backupDirName = backupDir.name,
                    stagingDirName = staleStaging.name,
                    createdAtMs = 123456L,
                )
            )
        )

        // 构造 ScriptSubscriptionManager 时自动执行启动恢复
        var refreshed = false
        ScriptSubscriptionManager(
            storageFile = storageFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = { refreshed = true },
            logStore = logStore,
        )

        val restoredTarget = File(scriptsRoot, "quest")
        assertTrue(restoredTarget.isDirectory)
        assertEquals("log('recovered_v1')", File(restoredTarget, Script.MAIN_FILE).readText())
        assertFalse(backupDir.exists())
        assertFalse(staleStaging.exists())
        assertFalse(journalFile.exists())
        assertTrue(refreshed)
        assertTrue(logStore.readLines(ScriptSubscriptionManager.SUBSCRIPTION_LOG_ID).any { it.contains("RECOVERY") })
        assertTrue(logStore.readLines("quest").any { it.contains("原子恢复") })
    }
}
