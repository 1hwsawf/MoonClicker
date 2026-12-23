package com.xaxaxax.moonclicker.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

class ComponentManagerAndMirrorTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `auto mirror mode prepends domestic proxies before official github url`() {
        val official = "https://github.com/official-pikafish/Networks/releases/download/master-net/pikafish.nnue"
        val urls = DownloadMirrorResolver.resolveCandidateUrls(
            officialUrl = official,
            mode = DownloadMirrorMode.AUTO_MIRROR,
        )
        assertTrue(urls.size >= 4)
        assertTrue(urls.first().startsWith("https://gh-proxy.com/"))
        assertEquals(official, urls.last())
    }

    @Test
    fun `custom mode uses only user third-party url without touching github`() {
        val official = "https://github.com/kuomartin/MoonClicker-ocr-pack/releases/download/v1/ocr-pack-arm64-v8a.zip"
        val custom = "https://cdn.example.cn/moonclicker/ocr-pack-arm64-v8a.zip"
        val urls = DownloadMirrorResolver.resolveCandidateUrls(
            officialUrl = official,
            mode = DownloadMirrorMode.CUSTOM,
            customUrl = custom,
        )
        assertEquals(listOf(custom), urls)
    }

    @Test
    fun `custom component manager supports zip import export and delete`() = runBlocking {
        val dir = temp.newFolder("components")
        val manager = CustomComponentManager.forDirectory(dir)

        val zipBytes = buildZip(
            mapOf(
                "manifest.json" to """{"name":"视觉助手","version":"2.1.0","description":"常用图色封装"}""",
                "lib/helper.lua" to "return { version = '2.1.0' }",
            )
        )
        val imported = manager.importFromZip(ByteArrayInputStream(zipBytes), "vision_pack.zip").getOrThrow()
        assertEquals("视觉助手", imported.name)
        assertEquals("2.1.0", imported.version)
        assertEquals(2, imported.fileCount)
        assertEquals(1, manager.components.value.size)

        val exportedOut = ByteArrayOutputStream()
        val exportedCount = manager.exportToZip(imported.id, exportedOut).getOrThrow()
        assertTrue(exportedCount >= 2)

        val entryNames = mutableSetOf<String>()
        ZipInputStream(ByteArrayInputStream(exportedOut.toByteArray())).use { zis ->
            while (true) {
                val e = zis.nextEntry ?: break
                entryNames += e.name
            }
        }
        assertTrue("lib/helper.lua" in entryNames)

        assertTrue(manager.delete(imported.id))
        assertTrue(manager.components.value.isEmpty())
    }

    @Test
    fun `custom component manager skips zip slip traversal entries`() = runBlocking {
        val dir = temp.newFolder("components_safe")
        val manager = CustomComponentManager.forDirectory(dir)
        val maliciousZip = buildZip(
            mapOf(
                "../escape.txt" to "bad",
                "safe.lua" to "return true",
            )
        )
        val imported = manager.importFromZip(ByteArrayInputStream(maliciousZip), "safe.zip").getOrThrow()
        assertEquals(1, imported.fileCount)
        assertFalse(temp.root.resolve("escape.txt").exists())
    }

    private fun buildZip(entries: Map<String, String>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            entries.forEach { (name, body) ->
                zos.putNextEntry(ZipEntry(name))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }
}
