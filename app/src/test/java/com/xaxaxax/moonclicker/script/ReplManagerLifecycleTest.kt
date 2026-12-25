package com.xaxaxax.moonclicker.script

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReplManagerLifecycleTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun resolveReplBaseDir_allowsNullAndValidScriptWhileBlockingTraversal() {
        val scriptsRoot = tempFolder.newFolder("scripts_repl")
        val demoDir = File(scriptsRoot, "demo").apply {
            mkdirs()
            File(this, Script.MAIN_FILE).writeText("log('ok')")
        }
        // Directory without main.lua is not a valid runnable script
        File(scriptsRoot, "empty_dir").mkdirs()

        assertEquals(scriptsRoot, ReplManager.resolveReplBaseDir(scriptsRoot, null).getOrThrow())
        assertEquals(demoDir.canonicalFile, ReplManager.resolveReplBaseDir(scriptsRoot, "demo").getOrThrow().canonicalFile)

        assertTrue(ReplManager.resolveReplBaseDir(scriptsRoot, "../escape").isFailure)
        assertTrue(ReplManager.resolveReplBaseDir(scriptsRoot, "a/b").isFailure)
        assertTrue(ReplManager.resolveReplBaseDir(scriptsRoot, "a\\b").isFailure)
        assertTrue(ReplManager.resolveReplBaseDir(scriptsRoot, "   ").isFailure)
        assertTrue(ReplManager.resolveReplBaseDir(scriptsRoot, "empty_dir").isFailure)
        assertTrue(ReplManager.resolveReplBaseDir(scriptsRoot, "nonexistent").isFailure)
    }

    @Test
    fun safeCloseResources_releasesLeaseAndCancelsLogJobEvenWhenSessionCloseThrows() {
        var logJobCancelled = false
        var leaseReleased = false
        var recordedError: Throwable? = null

        ReplManager.safeCloseResources(
            closeSession = { throw IllegalStateException("simulated native close crash") },
            cancelLogJob = { logJobCancelled = true },
            releaseLease = { leaseReleased = true },
            onError = { recordedError = it },
        )

        assertTrue("logJob must be cancelled even when session.close throws", logJobCancelled)
        assertTrue("Shizuku lease must be released even when session.close throws", leaseReleased)
        assertTrue(recordedError is IllegalStateException)
    }

    @Test
    fun replLogChannel_persistsAndIsProtectedFromOrphanLogPruning() {
        val logDir = tempFolder.newFolder("repl_logs")
        val store = PersistentLogStore.forDirectory(logDir)

        val formatted = ReplManager.formatReplLog("1", "hello from repl")
        assertEquals("[repl#1] hello from repl", formatted)

        store.append(ReplManager.LOG_CHANNEL_ID, formatted)
        store.appendSystem(ReplManager.LOG_CHANNEL_ID, "REPL_OPEN", "opened")

        // Prune with empty existingScriptIds must preserve _system_repl system channel
        val pruned = store.pruneOrphans(emptySet())
        assertEquals(0, pruned)
        val lines = store.readLines(ReplManager.LOG_CHANNEL_ID)
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("[repl#1] hello from repl"))
        assertTrue(lines[1].contains("REPL_OPEN"))
    }
}
