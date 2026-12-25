package com.xaxaxax.moonclicker.script

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScriptStoreAndArchiveSecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun scriptStore_atomicWriteLeavesNoTmpAndSafeDeleteBlocksOutOfRootTargets() {
        val outer = tempFolder.newFolder("outer")
        val scriptsRoot = File(outer, "scripts").apply { mkdirs() }
        val validScriptDir = File(scriptsRoot, "farm").apply { mkdirs() }
        val outsideSibling = File(outer, "important_data").apply { mkdirs() }
        File(outsideSibling, "keep.txt").writeText("must-not-delete")

        val mainFile = File(validScriptDir, Script.MAIN_FILE)
        ScriptStore.writeTextAtomically(mainFile, "log('v1')\n")
        assertEquals("log('v1')\n", mainFile.readText(Charsets.UTF_8))
        assertFalse(File(validScriptDir, "${Script.MAIN_FILE}.tmp").exists())

        ScriptStore.writeTextAtomically(mainFile, "log('v2')\n")
        assertEquals("log('v2')\n", mainFile.readText(Charsets.UTF_8))
        assertFalse(File(validScriptDir, "${Script.MAIN_FILE}.tmp").exists())

        // Refuses to delete scriptsRoot itself or sibling directory outside scriptsRoot
        assertFalse(ScriptStore.safeDeleteScriptDir(scriptsRoot, scriptsRoot))
        assertFalse(ScriptStore.safeDeleteScriptDir(scriptsRoot, outsideSibling))
        assertTrue(scriptsRoot.isDirectory)
        assertTrue(File(outsideSibling, "keep.txt").isFile)

        // Safely deletes valid child script directory
        assertTrue(ScriptStore.safeDeleteScriptDir(scriptsRoot, validScriptDir))
        assertFalse(validScriptDir.exists())
    }

    @Test
    fun scriptArchive_exportSkipsTmpFilesAndCleanupOrphanStagingDirsRespectsAge() {
        val scriptsRoot = tempFolder.newFolder("scripts_arch")
        val scriptDir = File(scriptsRoot, "daily").apply { mkdirs() }
        File(scriptDir, Script.MAIN_FILE).writeText("log('ok')")
        File(scriptDir, "${Script.MAIN_FILE}.tmp").writeText("partial")
        File(scriptDir, "${TemplateStore.META_FILE}.tmp").writeText("partial-meta")
        File(scriptDir, "btn.png").writeBytes(byteArrayOf(1, 2, 3))

        val exported = ByteArrayOutputStream().also {
            ScriptArchive.export(Script.from(scriptDir, null), it)
        }.toByteArray()

        val entryNames = mutableSetOf<String>()
        ZipInputStream(ByteArrayInputStream(exported)).use { zis ->
            var e = zis.nextEntry
            while (e != null) {
                entryNames.add(e.name)
                zis.closeEntry()
                e = zis.nextEntry
            }
        }
        assertTrue("main.lua" in entryNames)
        assertTrue("btn.png" in entryNames)
        assertFalse("main.lua.tmp" in entryNames)
        assertFalse("templates.json.tmp" in entryNames)

        // Abandoned staging dirs older than maxAgeMs are reclaimed; fresh ones & real scripts stay
        val now = 10_000_000L
        val staleStaging = File(scriptsRoot, ".import-stale").apply {
            mkdirs()
            File(this, "partial.lua").writeText("x")
            setLastModified(now - 7_200_000L)
        }
        val freshStaging = File(scriptsRoot, ".import-fresh").apply {
            mkdirs()
            setLastModified(now - 60_000L)
        }

        val cleaned = ScriptArchive.cleanupOrphanStagingDirs(
            root = scriptsRoot,
            maxAgeMs = 3_600_000L,
            nowMs = now,
        )
        assertEquals(1, cleaned)
        assertFalse(staleStaging.exists())
        assertTrue(freshStaging.exists())
        assertTrue(scriptDir.isDirectory)

        // Force cleanup with maxAgeMs=0 removes fresh staging too
        assertEquals(1, ScriptArchive.cleanupOrphanStagingDirs(scriptsRoot, maxAgeMs = 0L, nowMs = now))
        assertFalse(freshStaging.exists())
    }

    @Test
    fun scriptArchive_importFailureCleansStagingDirectoryWithoutLeaks() {
        val scriptsRoot = tempFolder.newFolder("scripts_fail")
        val badZip = ByteArrayOutputStream().also { out ->
            ZipOutputStream(out).use { zip ->
                zip.putNextEntry(ZipEntry("main.lua"))
                zip.write("function broken( end".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
        }.toByteArray()

        val res = ScriptArchive.import(
            input = ByteArrayInputStream(badZip),
            root = scriptsRoot,
            suggestedName = "broken.zip",
            checkSyntax = true,
        )
        assertTrue(res is ScriptArchive.ImportResult.Failed)
        assertTrue(
            "导入失败后不得残留 .import-* 暂存目录",
            scriptsRoot.listFiles().orEmpty().none { it.name.startsWith(".import-") },
        )
    }
}
