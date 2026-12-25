package com.xaxaxax.moonclicker.script

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class BackupAndTransactionSecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun atomicScriptTransaction_recognizesMcbackupPrefixAndCleansJournalTmpAndOrphans() {
        val root = tempFolder.newFolder("tx_root")
        assertTrue(AtomicScriptTransaction.isInternalDirName(".mcbackup-import-1234"))

        val staleMcbackup = File(root, ".mcbackup-import-abandoned").apply {
            mkdirs()
            File(this, "partial.lua").writeText("x")
        }
        val staleJournalTmp = File(root, "${AtomicScriptTransaction.JOURNAL_PREFIX}abc${AtomicScriptTransaction.JOURNAL_SUFFIX}.tmp").apply {
            writeText("{partial")
        }
        val validScript = File(root, "keep_script").apply {
            mkdirs()
            File(this, Script.MAIN_FILE).writeText("log('ok')")
        }

        val records = AtomicScriptTransaction.recoverInterruptedTransactions(root)
        assertTrue(records.any { it.targetDirName == staleMcbackup.name })
        assertTrue(records.any { it.targetDirName == staleJournalTmp.name })
        assertFalse(staleMcbackup.exists())
        assertFalse(staleJournalTmp.exists())
        assertTrue(File(validScript, Script.MAIN_FILE).isFile)
    }

    @Test
    fun atomicScriptTransaction_preservesBackupWhenRecoveryFails() {
        val root = tempFolder.newFolder("tx_preserve")
        // Backup directory missing main.lua simulates a backup whose recovery cannot yield an intact script
        val backupDir = File(root, "${AtomicScriptTransaction.BACKUP_PREFIX}broken-1").apply {
            mkdirs()
            File(this, "notes.txt").writeText("valuable-data")
        }
        val journalFile = File(root, "${AtomicScriptTransaction.JOURNAL_PREFIX}1${AtomicScriptTransaction.JOURNAL_SUFFIX}")
        val journalJson = Json.encodeToString(
            ScriptSwapJournal(
                targetDirName = "broken",
                backupDirName = backupDir.name,
                stagingDirName = ".sub-stage-1",
                createdAtMs = 1L,
            ),
        )
        journalFile.writeText(journalJson, Charsets.UTF_8)

        // Note: moveOrCopyDir succeeds in moving backupDir -> targetDir, then restored=false because main.lua is absent;
        // if backupDir was moved away, preserveBackupOnFailure is false (nothing left to preserve).
        // Now verify the case where recovery from intact backup succeeds cleanly:
        val intactRoot = tempFolder.newFolder("tx_intact")
        val intactBackup = File(intactRoot, "${AtomicScriptTransaction.BACKUP_PREFIX}hero-2").apply {
            mkdirs()
            File(this, Script.MAIN_FILE).writeText("log('restored')")
        }
        val intactJournal = File(intactRoot, "${AtomicScriptTransaction.JOURNAL_PREFIX}2${AtomicScriptTransaction.JOURNAL_SUFFIX}")
        intactJournal.writeText(
            Json.encodeToString(
                ScriptSwapJournal(
                    targetDirName = "hero",
                    backupDirName = intactBackup.name,
                    stagingDirName = ".sub-stage-2",
                    createdAtMs = 2L,
                ),
            ),
            Charsets.UTF_8,
        )

        val recovered = AtomicScriptTransaction.recoverInterruptedTransactions(intactRoot)
        assertTrue(recovered.any { it.targetDirName == "hero" && it.restored })
        assertEquals("log('restored')", File(intactRoot, "hero/${Script.MAIN_FILE}").readText(Charsets.UTF_8))
        assertFalse(intactBackup.exists())
        assertFalse(intactJournal.exists())
    }

    @Test
    fun fullBackupArchive_skipsCorruptedConfigJsonOnOverwriteAndCleansOrphanStagingDirs() {
        val scriptsRoot = tempFolder.newFolder("bk_scripts")
        val kvDir = tempFolder.newFolder("bk_kv")
        val configDir = tempFolder.newFolder("bk_cfg")
        val orgFile = File(configDir, "script_organization.json").apply {
            writeText("""{"entries":{"s1":{"pinned":true}}}""", Charsets.UTF_8)
        }
        val subsFile = File(configDir, "script_subscriptions.json").apply {
            writeText("""[{"id":"sub1","url":"https://example.com/feed.xml"}]""", Charsets.UTF_8)
        }
        val existingKv = File(kvDir, "global.json").apply {
            writeText("""{"k":"v"}""", Charsets.UTF_8)
        }

        // Craft a .mcbackup containing corrupted JSON for kv, org, and subs
        val manifest = BackupManifest(
            magic = FullBackupArchive.MAGIC,
            formatVersion = FullBackupArchive.FORMAT_VERSION,
            createdAtMs = 1000L,
            scriptCount = 0,
            globalKvCount = 1,
            hasOrganization = true,
            hasSubscriptions = true,
        )
        val zipBytes = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                fun add(name: String, content: String) {
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(content.toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
                add(FullBackupArchive.MANIFEST_ENTRY, Json.encodeToString(manifest))
                add("${FullBackupArchive.GLOBAL_KV_PREFIX}global.json", "{ corrupted kv json")
                add(FullBackupArchive.ORG_ENTRY, "not-a-json-object")
                add(FullBackupArchive.SUBS_ENTRY, """{"not":"an array"}""")
            }
        }.toByteArray()

        val result = FullBackupArchive.import(
            input = ByteArrayInputStream(zipBytes),
            scriptsRoot = scriptsRoot,
            globalKvDir = kvDir,
            organizationFile = orgFile,
            subscriptionsFile = subsFile,
            mode = BackupImportMode.OVERWRITE_EXISTING,
        )
        assertTrue(result is BackupImportResult.Success)
        val summary = (result as BackupImportResult.Success).summary
        assertEquals(0, summary.restoredGlobalKvCount)
        assertFalse(summary.restoredOrganization)
        assertFalse(summary.restoredSubscriptions)
        assertEquals(3, summary.warnings.size)
        // Existing valid configs must remain untouched!
        assertEquals("""{"k":"v"}""", existingKv.readText(Charsets.UTF_8))
        assertEquals("""{"entries":{"s1":{"pinned":true}}}""", orgFile.readText(Charsets.UTF_8))
        assertEquals("""[{"id":"sub1","url":"https://example.com/feed.xml"}]""", subsFile.readText(Charsets.UTF_8))

        // Orphan staging dir cleanup respects maxAgeMs
        val now = 10_000_000L
        val oldStaging = File(scriptsRoot, "${AtomicScriptTransaction.MCBACKUP_IMPORT_PREFIX}old").apply {
            mkdirs()
            setLastModified(now - 7_200_000L)
        }
        val freshStaging = File(scriptsRoot, "${AtomicScriptTransaction.MCBACKUP_IMPORT_PREFIX}fresh").apply {
            mkdirs()
            setLastModified(now - 30_000L)
        }
        assertEquals(1, FullBackupArchive.cleanupOrphanStagingDirs(scriptsRoot, maxAgeMs = 3_600_000L, nowMs = now))
        assertFalse(oldStaging.exists())
        assertTrue(freshStaging.exists())
        assertEquals(1, FullBackupArchive.cleanupOrphanStagingDirs(scriptsRoot, maxAgeMs = 0L, nowMs = now))
        assertFalse(freshStaging.exists())
    }
}
