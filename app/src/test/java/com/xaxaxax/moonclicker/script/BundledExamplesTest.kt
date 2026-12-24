package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class BundledExamplesTest {
    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun zipOf(vararg entries: Pair<String, String>): ByteArrayInputStream {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            entries.forEach { (name, content) ->
                zip.putNextEntry(ZipEntry(name))
                zip.write(content.toByteArray())
                zip.closeEntry()
            }
        }
        return ByteArrayInputStream(bytes.toByteArray())
    }

    private fun resolveExamplesDir(): File {
        val direct = File("examples")
        if (direct.isDirectory) return direct
        val parent = File("../examples")
        if (parent.isDirectory) return parent
        error("Could not locate repository examples/ directory from ${File(".").absolutePath}")
    }

    @Test
    fun `reads name, description and uniqueId from script json`() {
        val example = BundledExamples.read(
            "youtube-rickroll",
            zipOf(
                "main.lua" to "log('hi')",
                "script.json" to """{"uniqueId":"youtube-rickroll","name":"YouTube Rickroll","description":"Plays a video","display":{"width":720,"height":1280,"densityDpi":320}}""",
            ),
        )

        assertEquals("youtube-rickroll", example.assetName)
        assertEquals("YouTube Rickroll", example.name)
        assertEquals("Plays a video", example.description)
        assertEquals("youtube-rickroll", example.uniqueId)
    }

    @Test
    fun `falls back to the asset name without script json`() {
        val example = BundledExamples.read("plain", zipOf("main.lua" to "log('hi')"))

        assertEquals("plain", example.name)
        assertNull(example.description)
        assertNull(example.uniqueId)
    }

    @Test
    fun `falls back to the asset name when script json is malformed`() {
        val example = BundledExamples.read("broken", zipOf("script.json" to "{not json", "main.lua" to ""))

        assertEquals("broken", example.name)
    }

    @Test
    fun `all repository bundled examples pass lua syntax preflight and archive import contract`() {
        val examplesDir = resolveExamplesDir()
        val subdirs = examplesDir.listFiles { f -> f.isDirectory }?.sortedBy { it.name }.orEmpty()
        val names = subdirs.map { it.name }.toSet()

        // M3-16: 必须覆盖多点找色/拟人点击、OCR、节点查找、HTTP 模板及既有示例
        val expected = setOf(
            "youtube-rickroll",
            "youtube-rickroll-ui",
            "demo-multi-color-human-touch",
            "demo-ocr-watcher",
            "demo-node-picker-automation",
            "demo-http-webhook-sync",
        )
        for (req in expected) {
            assertTrue("Missing bundled example directory: $req (found=$names)", req in names)
        }

        val installRoot = tempFolder.newFolder("installed_examples")
        for (dir in subdirs) {
            val mainLua = File(dir, Script.MAIN_FILE)
            val metaFile = File(dir, Script.META_FILE)
            assertTrue("${dir.name} missing main.lua", mainLua.isFile)
            assertTrue("${dir.name} missing script.json", metaFile.isFile)

            val luaSource = mainLua.readText(Charsets.UTF_8)
            val syntaxResult = LuaSyntaxChecker.checkSource(luaSource, "${dir.name}/main.lua")
            assertTrue(
                "Bundled example ${dir.name} failed Lua 5.4 syntax check: ${(syntaxResult as? LuaSyntaxResult.Invalid)?.formatSummary()}",
                syntaxResult is LuaSyntaxResult.Valid,
            )

            // Zip and verify BundledExamples.read + ScriptArchive.import end-to-end
            val entries = dir.listFiles { f -> f.isFile }.orEmpty().map { it.name to it.readText(Charsets.UTF_8) }
            val parsed = BundledExamples.read(dir.name, zipOf(*entries.toTypedArray()))
            assertEquals(dir.name, parsed.uniqueId)
            assertFalse(parsed.name.isBlank())
            assertNotNull(parsed.description)

            val imported = ScriptArchive.import(zipOf(*entries.toTypedArray()), installRoot, dir.name)
            assertTrue(
                "Bundled example ${dir.name} failed ScriptArchive.import: $imported",
                imported is ScriptArchive.ImportResult.Imported,
            )
        }
    }
}
