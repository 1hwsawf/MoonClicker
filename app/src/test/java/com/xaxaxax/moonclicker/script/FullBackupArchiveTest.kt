package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class FullBackupArchiveTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun createScript(
        scriptsRoot: File,
        folderName: String,
        uniqueId: String,
        name: String,
        luaSource: String,
        kvJson: String? = null,
        templatePng: ByteArray? = null,
    ): File {
        val dir = File(scriptsRoot, folderName).apply { mkdirs() }
        File(dir, Script.MAIN_FILE).writeText(luaSource, Charsets.UTF_8)
        File(dir, Script.META_FILE).writeText(
            """{"name":"$name","uniqueId":"$uniqueId","description":"desc-$folderName"}""",
            Charsets.UTF_8,
        )
        if (kvJson != null) {
            File(dir, FullBackupArchive.SCRIPT_KV_FILE_NAME).writeText(kvJson, Charsets.UTF_8)
        }
        if (templatePng != null) {
            File(dir, "btn_ok.png").writeBytes(templatePng)
            File(dir, TemplateStore.META_FILE).writeText(
                """{"btn_ok.png":{"roi":{"x":10,"y":20,"w":30,"h":40}}}""",
                Charsets.UTF_8,
            )
        }
        return dir
    }

    @Test
    fun `full backup roundtrip migrates scripts templates kv org subscriptions schedules and logs`() {
        val srcScripts = tempFolder.newFolder("src_scripts")
        val srcKv = tempFolder.newFolder("src_kv")
        val srcConfig = tempFolder.newFolder("src_config")
        val srcLogs = tempFolder.newFolder("src_logs")
        val logStore = PersistentLogStore.forDirectory(srcLogs)

        val pngBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        createScript(
            scriptsRoot = srcScripts,
            folderName = "sgs_daily",
            uniqueId = "sgs-daily-01",
            name = "三国杀日常",
            luaSource = "local count = 1\nlog('hello ' .. count)\n",
            kvJson = """{"streak":7,"account":"main"}""",
            templatePng = pngBytes,
        )
        createScript(
            scriptsRoot = srcScripts,
            folderName = "xiangqi_bot",
            uniqueId = "xq-bot-02",
            name = "象棋助手",
            luaSource = "local function step()\n  return true\nend\nstep()\n",
        )
        // Internal/dot dir should NOT be exported
        File(srcScripts, ".scratch").apply {
            mkdirs()
            File(this, Script.MAIN_FILE).writeText("log('ignored')", Charsets.UTF_8)
        }

        File(srcKv, "shared_state.json").writeText("""{"token_ver":2}""", Charsets.UTF_8)

        val orgFile = File(srcConfig, ScriptOrganizationStore.FILE_NAME)
        val orgStore = ScriptOrganizationStore.forFile(orgFile)
        orgStore.togglePin("sgs_daily", nowMs = 1234L)
        orgStore.setTags("sgs_daily", listOf("游戏", "日常"))

        val subsFile = File(srcConfig, "script_subscriptions.json")
        subsFile.writeText(
            """[{"id":"sub-1","name":"官方源","url":"https://example.com/repo","enabled":true}]""",
            Charsets.UTF_8,
        )
        val schedulesJson = """[{"scriptId":"sgs_daily","enabled":true,"mode":"CRON","cronExpression":"0 8 * * *"}]"""

        val archiveBytes = ByteArrayOutputStream()
        val exportResult = FullBackupArchive.export(
            scriptsRoot = srcScripts,
            globalKvDir = srcKv,
            organizationFile = orgFile,
            subscriptionsFile = subsFile,
            schedulesJson = schedulesJson,
            appVersionName = "1.1.66",
            output = archiveBytes,
            logStore = logStore,
            nowMs = 9999L,
        )
        assertTrue(exportResult.isSuccess)
        val exportSummary = exportResult.getOrThrow()
        assertEquals(2, exportSummary.manifest.scriptCount)
        assertEquals(1, exportSummary.manifest.globalKvCount)
        assertEquals(1, exportSummary.manifest.templateFileCount)
        assertTrue(exportSummary.manifest.hasOrganization)
        assertTrue(exportSummary.manifest.hasSubscriptions)
        assertTrue(exportSummary.manifest.hasSchedules)

        // Inspect on empty destination device
        val dstScripts = tempFolder.newFolder("dst_scripts")
        val inspect = FullBackupArchive.inspect(ByteArrayInputStream(archiveBytes.toByteArray()), dstScripts)
        assertTrue(inspect is BackupInspectResult.Success)
        inspect as BackupInspectResult.Success
        assertEquals("1.1.66", inspect.manifest.appVersionName)
        assertEquals(2, inspect.manifest.scriptCount)
        assertTrue(inspect.conflictingScriptIds.isEmpty())

        // Import onto clean device
        val dstKv = tempFolder.newFolder("dst_kv")
        val dstConfig = tempFolder.newFolder("dst_config")
        val dstOrgFile = File(dstConfig, ScriptOrganizationStore.FILE_NAME)
        val dstSubsFile = File(dstConfig, "script_subscriptions.json")
        var importedSchedulesRaw = ""
        val importResult = FullBackupArchive.import(
            input = ByteArrayInputStream(archiveBytes.toByteArray()),
            scriptsRoot = dstScripts,
            globalKvDir = dstKv,
            organizationFile = dstOrgFile,
            subscriptionsFile = dstSubsFile,
            onImportSchedules = { raw, _ ->
                importedSchedulesRaw = raw
                1
            },
            mode = BackupImportMode.MERGE_SKIP_EXISTING,
            checkSyntax = true,
            logStore = logStore,
        )
        assertTrue(importResult is BackupImportResult.Success)
        val summary = (importResult as BackupImportResult.Success).summary
        assertEquals(listOf("sgs_daily", "xiangqi_bot"), summary.importedScripts)
        assertTrue(summary.overwrittenScripts.isEmpty())
        assertTrue(summary.skippedScripts.isEmpty())
        assertEquals(1, summary.restoredGlobalKvCount)
        assertTrue(summary.restoredOrganization)
        assertTrue(summary.restoredSubscriptions)
        assertEquals(1, summary.restoredScheduleCount)

        // Verify restored files, template PNG, per-script KV, global KV, org & schedules
        assertArrayEquals(pngBytes, File(dstScripts, "sgs_daily/btn_ok.png").readBytes())
        assertEquals("""{"streak":7,"account":"main"}""", File(dstScripts, "sgs_daily/${FullBackupArchive.SCRIPT_KV_FILE_NAME}").readText())
        assertEquals("""{"token_ver":2}""", File(dstKv, "shared_state.json").readText())
        val reloadedOrg = ScriptOrganizationStore.forFile(dstOrgFile)
        assertTrue(reloadedOrg.getEntry("sgs_daily").pinned)
        assertEquals(listOf("游戏", "日常"), reloadedOrg.getEntry("sgs_daily").tags)
        assertTrue(importedSchedulesRaw.contains("sgs_daily"))
        assertFalse(File(dstScripts, ".scratch").exists())

        // Audit logs recorded both export and import
        val logs = logStore.readLines(FullBackupArchive.LOG_CHANNEL_ID).joinToString("\n")
        assertTrue(logs.contains("BACKUP_EXPORT"))
        assertTrue(logs.contains("BACKUP_IMPORT"))
    }

    @Test
    fun `merge skips existing conflicts while overwrite atomically replaces them`() {
        val srcScripts = tempFolder.newFolder("conflict_src")
        val srcKv = tempFolder.newFolder("conflict_src_kv")
        createScript(srcScripts, "demo", "uid-demo", "Demo New", "log('v2')\n")
        File(srcKv, "global.json").writeText("""{"v":2}""", Charsets.UTF_8)

        val backupBytes = ByteArrayOutputStream()
        FullBackupArchive.export(
            scriptsRoot = srcScripts,
            globalKvDir = srcKv,
            output = backupBytes,
        ).getOrThrow()

        val dstScripts = tempFolder.newFolder("conflict_dst")
        val dstKv = tempFolder.newFolder("conflict_dst_kv")
        createScript(dstScripts, "demo", "uid-demo", "Demo Old", "log('v1')\n")
        File(dstKv, "global.json").writeText("""{"v":1}""", Charsets.UTF_8)

        // Inspect detects conflict
        val inspect = FullBackupArchive.inspect(ByteArrayInputStream(backupBytes.toByteArray()), dstScripts)
        assertTrue(inspect is BackupInspectResult.Success)
        assertEquals(listOf("demo"), (inspect as BackupInspectResult.Success).conflictingScriptIds)

        // MERGE_SKIP_EXISTING preserves local v1
        val mergeRes = FullBackupArchive.import(
            input = ByteArrayInputStream(backupBytes.toByteArray()),
            scriptsRoot = dstScripts,
            globalKvDir = dstKv,
            mode = BackupImportMode.MERGE_SKIP_EXISTING,
        )
        assertTrue(mergeRes is BackupImportResult.Success)
        val mergeSummary = (mergeRes as BackupImportResult.Success).summary
        assertEquals(listOf("demo"), mergeSummary.skippedScripts)
        assertEquals(0, mergeSummary.restoredGlobalKvCount)
        assertEquals("log('v1')\n", File(dstScripts, "demo/main.lua").readText())
        assertEquals("""{"v":1}""", File(dstKv, "global.json").readText())

        // OVERWRITE_EXISTING replaces with v2
        val overwriteRes = FullBackupArchive.import(
            input = ByteArrayInputStream(backupBytes.toByteArray()),
            scriptsRoot = dstScripts,
            globalKvDir = dstKv,
            mode = BackupImportMode.OVERWRITE_EXISTING,
        )
        assertTrue(overwriteRes is BackupImportResult.Success)
        val overwriteSummary = (overwriteRes as BackupImportResult.Success).summary
        assertEquals(listOf("demo"), overwriteSummary.overwrittenScripts)
        assertEquals(1, overwriteSummary.restoredGlobalKvCount)
        assertEquals("log('v2')\n", File(dstScripts, "demo/main.lua").readText())
        assertEquals("""{"v":2}""", File(dstKv, "global.json").readText())
    }

    @Test
    fun `broken lua syntax in backup aborts import cleanly without touching existing scripts`() {
        val srcScripts = tempFolder.newFolder("bad_lua_src")
        createScript(srcScripts, "broken", "uid-broken", "Broken", "if true then\n  log('missing end')\n")

        val backupBytes = ByteArrayOutputStream()
        FullBackupArchive.export(scriptsRoot = srcScripts, output = backupBytes).getOrThrow()

        val dstScripts = tempFolder.newFolder("bad_lua_dst")
        createScript(dstScripts, "healthy", "uid-healthy", "Healthy", "log('ok')\n")
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("bad_lua_logs"))

        val res = FullBackupArchive.import(
            input = ByteArrayInputStream(backupBytes.toByteArray()),
            scriptsRoot = dstScripts,
            checkSyntax = true,
            logStore = logStore,
        )
        assertTrue(res is BackupImportResult.Failed)
        assertTrue((res as BackupImportResult.Failed).reason.contains("语法预检失败"))
        assertFalse(File(dstScripts, "broken").exists())
        assertTrue(File(dstScripts, "healthy/main.lua").isFile)
        // Staging directory cleaned up
        assertTrue(dstScripts.listFiles().orEmpty().none { it.name.startsWith(".mcbackup-import-") })
        assertTrue(logStore.readLines(FullBackupArchive.LOG_CHANNEL_ID).joinToString("\n").contains("BACKUP_IMPORT_ERROR"))
    }

    @Test
    fun `blocks zip slip and rejects invalid or missing manifest archives`() {
        val dstScripts = tempFolder.newFolder("sec_dst")

        // 1. ZipSlip attack
        val zipSlipBytes = ByteArrayOutputStream()
        ZipOutputStream(zipSlipBytes).use { zip ->
            zip.putNextEntry(ZipEntry("../../evil.txt"))
            zip.write("pwn".toByteArray())
            zip.closeEntry()
        }
        val slipInspect = FullBackupArchive.inspect(ByteArrayInputStream(zipSlipBytes.toByteArray()), dstScripts)
        assertTrue(slipInspect is BackupInspectResult.Failed)
        val slipImport = FullBackupArchive.import(ByteArrayInputStream(zipSlipBytes.toByteArray()), dstScripts)
        assertTrue(slipImport is BackupImportResult.Failed)
        assertTrue((slipImport as BackupImportResult.Failed).reason.contains("不安全路径"))

        // 2. Plain ZIP without manifest.json
        val plainZipBytes = ByteArrayOutputStream()
        ZipOutputStream(plainZipBytes).use { zip ->
            zip.putNextEntry(ZipEntry("main.lua"))
            zip.write("log('plain')".toByteArray())
            zip.closeEntry()
        }
        val noManifest = FullBackupArchive.import(ByteArrayInputStream(plainZipBytes.toByteArray()), dstScripts)
        assertTrue(noManifest is BackupImportResult.Failed)
        assertTrue((noManifest as BackupImportResult.Failed).reason.contains("manifest.json"))
    }
}
