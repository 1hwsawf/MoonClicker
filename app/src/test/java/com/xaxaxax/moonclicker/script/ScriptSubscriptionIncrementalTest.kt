package com.xaxaxax.moonclicker.script

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScriptSubscriptionIncrementalTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `incremental sync skips unchanged scripts and captures diff changelog plus rollback snapshot on upgrade`() = runBlocking {
        val baseDir = tempFolder.newFolder("sub_inc")
        val scriptsRoot = File(baseDir, "scripts").apply { mkdirs() }
        val storageFile = File(baseDir, "script_subscriptions.json")
        val logStore = PersistentLogStore.forDirectory(File(baseDir, "logs"))

        var remoteLua = "local v = 1\nlog('version 1')\n"
        var remoteManifest = """
            {
              "scripts": [
                {
                  "url": "https://example.com/auto_daily.lua",
                  "version": "1.0.0",
                  "changelog": "初始版本"
                }
              ]
            }
        """.trimIndent()

        var refreshCalls = 0
        val manager = ScriptSubscriptionManager(
            storageFile = storageFile,
            scriptsRoot = scriptsRoot,
            onScriptsChanged = { refreshCalls++ },
            logStore = logStore,
            fetcher = RemoteFetcher { url, _ ->
                when (url) {
                    "https://example.com/manifest.json" -> RemoteFetchResponse(remoteManifest.toByteArray(Charsets.UTF_8))
                    "https://example.com/auto_daily.lua" -> RemoteFetchResponse(remoteLua.toByteArray(Charsets.UTF_8))
                    else -> throw IllegalArgumentException("Unexpected url: $url")
                }
            },
        )

        // 1. Initial install
        val (sub, firstSummary) = manager.addSubscription("测试订阅", "https://example.com/manifest.json")
        assertEquals(listOf("auto_daily"), firstSummary.importedIds)
        assertTrue(firstSummary.skippedUnchangedIds.isEmpty())
        assertTrue(manager.listRollbackSnapshots("auto_daily").isEmpty())

        // Write runtime KV file to ensure both upgrade and rollback preserve it
        val kvFile = File(scriptsRoot, "auto_daily/${FullBackupArchive.SCRIPT_KV_FILE_NAME}")
        kvFile.writeText("""{"progress":42}""", Charsets.UTF_8)

        // 2. Second sync with identical content -> incremental skip
        val secondSummary = manager.syncSubscription(sub.id)
        assertTrue(secondSummary.importedIds.isEmpty())
        assertEquals(listOf("auto_daily"), secondSummary.skippedUnchangedIds)
        assertTrue(secondSummary.errors.isEmpty())
        assertTrue(manager.listRollbackSnapshots("auto_daily").isEmpty())
        val logsAfterSkip = logStore.readLines("_system_subscription").joinToString("\n")
        assertTrue(logsAfterSkip.contains("SYNC_SKIP_UNCHANGED"))

        // 3. Upgrade remote script to v2 with changelog -> diff computed & v1 snapshot captured
        remoteLua = "local v = 2\nlog('version 2')\nlog('bonus line')\n"
        remoteManifest = """
            {
              "scripts": [
                {
                  "url": "https://example.com/auto_daily.lua",
                  "version": "2.0.0",
                  "changelog": "修复领奖按钮坐标"
                }
              ]
            }
        """.trimIndent()
        val upgradeSummary = manager.syncSubscription(sub.id)
        assertEquals(listOf("auto_daily"), upgradeSummary.importedIds)
        assertTrue(upgradeSummary.skippedUnchangedIds.isEmpty())
        assertEquals(1, upgradeSummary.diffs.size)
        val diff = upgradeSummary.diffs.single()
        assertFalse(diff.isNewInstall)
        assertFalse(diff.isUnchanged)
        assertEquals(listOf(Script.MAIN_FILE), diff.modifiedFiles)
        assertEquals("2.0.0", diff.versionLabel)
        assertEquals("修复领奖按钮坐标", diff.changelog)
        assertTrue(diff.mainLuaAddedLines >= 2)
        assertTrue(upgradeSummary.snapshotIdsByScript.containsKey("auto_daily"))

        // Verify v2 installed & runtime KV preserved
        assertEquals(remoteLua, File(scriptsRoot, "auto_daily/${Script.MAIN_FILE}").readText())
        assertEquals("""{"progress":42}""", kvFile.readText())

        // Verify subscription metadata records changelog preview
        val updatedSub = manager.subscriptions.value.first { it.id == sub.id }
        assertTrue(updatedSub.lastChangelog.orEmpty().contains("修复领奖按钮坐标"))

        // 4. One-click rollback restores v1 atomically and keeps runtime KV intact
        val snapshots = manager.listRollbackSnapshots("auto_daily")
        assertEquals(1, snapshots.size)
        val rbResult = manager.rollbackScript("auto_daily", snapshots.first().snapshotId)
        assertTrue(rbResult.isSuccess)
        assertEquals("local v = 1\nlog('version 1')\n", File(scriptsRoot, "auto_daily/${Script.MAIN_FILE}").readText())
        assertEquals("""{"progress":42}""", kvFile.readText())
        assertTrue(refreshCalls >= 1)

        val logsAfterRollback = logStore.readLines("_system_subscription").joinToString("\n")
        assertTrue(logsAfterRollback.contains("SUBSCRIPTION_ROLLBACK_OK"))
    }

    @Test
    fun `snapshot store enforces retention limit and rejects missing or corrupt snapshots safely`() {
        val baseDir = tempFolder.newFolder("snap_limits")
        val scriptsRoot = File(baseDir, "scripts").apply { mkdirs() }
        val snapRoot = File(baseDir, "snaps")
        val store = ScriptVersionSnapshotStore(snapRoot)

        val scriptDir = File(scriptsRoot, "bot").apply { mkdirs() }
        File(scriptDir, Script.META_FILE).writeText("""{"name":"Bot","uniqueId":"bot-1"}""")

        // Capture 7 distinct versions -> only latest 5 retained
        for (i in 1..7) {
            File(scriptDir, Script.MAIN_FILE).writeText("log('ver $i')\n")
            store.captureSnapshot(
                scriptId = "bot",
                sourceDir = scriptDir,
                versionLabel = "$i.0",
                nowMs = 1000L + i,
            )
        }
        val list = store.listSnapshots("bot")
        assertEquals(ScriptVersionSnapshotStore.MAX_SNAPSHOTS_PER_SCRIPT, list.size)
        assertEquals("7.0", list.first().versionLabel)
        assertEquals("3.0", list.last().versionLabel)

        // Missing script rollback fails cleanly
        assertTrue(store.rollbackToSnapshot("nonexistent", null, scriptsRoot).isFailure)

        // Corrupt snapshot ZIP fails cleanly without touching installed main.lua
        File(scriptDir, Script.MAIN_FILE).writeText("log('current healthy')\n")
        val latestZip = File(snapRoot, "bot/${list.first().snapshotId}.zip")
        latestZip.writeText("not a valid zip", Charsets.UTF_8)
        val corruptResult = store.rollbackToSnapshot("bot", list.first().snapshotId, scriptsRoot)
        assertTrue(corruptResult.isFailure)
        assertEquals("log('current healthy')\n", File(scriptDir, Script.MAIN_FILE).readText())

        // Symmetric deleteSnapshots clears all history
        store.deleteSnapshots("bot")
        assertTrue(store.listSnapshots("bot").isEmpty())
    }
}
