package com.xaxaxax.moonclicker.script

import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TemplateAndVariableStoreSecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun templateStore_blocksPathTraversalOnWriteAndTamperedMetaDelete() {
        val root = tempFolder.newFolder("tpl_sec")
        val scriptDir = File(root, "demo").apply { mkdirs() }
        val outsideSecret = File(root, "secret.png").apply { writeBytes(byteArrayOf(7, 8, 9)) }

        // Direct write traversal must fail and never touch parent directory
        val writeRes = TemplateStore.write(
            scriptDir = scriptDir,
            name = "../secret.png",
            roi = TemplateRoi(0, 0, 10, 10),
            pngBytes = byteArrayOf(1, 2, 3),
            overwrite = true,
        )
        assertTrue(writeRes is TemplateStore.WriteResult.Failed)
        assertArrayEquals(byteArrayOf(7, 8, 9), outsideSecret.readBytes())

        // Tampered templates.json containing a traversal key must not delete outside files
        File(scriptDir, TemplateStore.META_FILE).writeText(
            """{"../secret.png": {"roi": {"x": 0, "y": 0, "w": 10, "h": 10}}}""",
        )
        val deleteRes = TemplateStore.delete(scriptDir, "../secret.png")
        assertTrue(deleteRes is TemplateStore.DeleteResult.Failed)
        assertTrue("外部文件绝不能被篡改的 templates.json 删除", outsideSecret.exists())
    }

    @Test
    fun templateStore_atomicOverwritePreservesOnCorruptedMetaAndCleansOrphanTemps() {
        val scriptsRoot = tempFolder.newFolder("scripts_atomic")
        val scriptDir = File(scriptsRoot, "arena").apply { mkdirs() }
        val png1 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 1)
        val png2 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 2, 2, 2)

        val initial = ScriptAssetRepository.writeTemplate(
            scriptsRoot = scriptsRoot,
            scriptId = "arena",
            name = "go.png",
            roi = TemplateRoi(1, 2, 30, 40),
            pngBytes = png1,
        )
        assertTrue(initial.isSuccess)
        assertFalse(File(scriptDir, "go.png.tmp").exists())
        assertFalse(File(scriptDir, "${TemplateStore.META_FILE}.tmp").exists())

        // Atomic overwrite updates both image and ROI cleanly
        val replaced = ScriptAssetRepository.writeTemplate(
            scriptsRoot = scriptsRoot,
            scriptId = "arena",
            name = "go.png",
            roi = TemplateRoi(5, 6, 50, 60),
            pngBytes = png2,
            overwrite = true,
        ).getOrThrow()
        assertEquals(TemplateRoi(5, 6, 50, 60), replaced.roi)
        assertArrayEquals(png2, File(scriptDir, "go.png").readBytes())
        assertFalse(File(scriptDir, "go.png.tmp").exists())
        assertFalse(File(scriptDir, "${TemplateStore.META_FILE}.tmp").exists())

        // Corrupted templates.json refuses overwrite without destroying existing PNG
        File(scriptDir, TemplateStore.META_FILE).writeText("{ corrupted")
        val failedOverwrite = ScriptAssetRepository.writeTemplate(
            scriptsRoot = scriptsRoot,
            scriptId = "arena",
            name = "go.png",
            roi = TemplateRoi(9, 9, 9, 9),
            pngBytes = byteArrayOf(9),
            overwrite = true,
        )
        assertTrue(failedOverwrite.isFailure)
        assertArrayEquals(png2, File(scriptDir, "go.png").readBytes())

        // Orphan temp cleanup removes .tmp files while keeping valid PNG
        val staleMetaTmp = File(scriptDir, "${TemplateStore.META_FILE}.tmp").apply { writeText("partial") }
        val staleImgTmp = File(scriptDir, "go.png.tmp").apply { writeBytes(byteArrayOf(0)) }
        val cleaned = ScriptAssetRepository.cleanupOrphanTemps(scriptsRoot, "arena").getOrThrow()
        assertEquals(2, cleaned)
        assertFalse(staleMetaTmp.exists())
        assertFalse(staleImgTmp.exists())
        assertTrue(File(scriptDir, "go.png").exists())

        assertTrue(ScriptAssetRepository.cleanupOrphanTemps(scriptsRoot, "../escape").isFailure)
    }

    @Test
    fun scriptVariableRepository_atomicWritesConcurrentUpdatesAndCleansOrphanTemps() {
        val scriptsRoot = tempFolder.newFolder("scripts_vars")
        val scriptDir = File(scriptsRoot, "farm").apply { mkdirs() }
        val mainFile = File(scriptDir, Script.MAIN_FILE).apply {
            writeText(
                """
                -- @var number min=1 max=100
                local a = 1
                -- @var number min=1 max=100
                local b = 1
                -- @var number min=1 max=100
                local c = 1
                -- @var number min=1 max=100
                local d = 1
                log("ready")
                """.trimIndent() + "\n",
                Charsets.UTF_8,
            )
        }

        // Concurrent variable updates across 4 threads must not clobber each other
        val names = listOf("a", "b", "c", "d")
        val pool = Executors.newFixedThreadPool(4)
        val startLatch = CountDownLatch(1)
        val doneLatch = CountDownLatch(names.size)
        val errors = mutableListOf<Throwable>()

        names.forEachIndexed { idx, varName ->
            pool.submit {
                try {
                    startLatch.await(5, TimeUnit.SECONDS)
                    val res = ScriptVariableRepository.setVariable(
                        scriptsRoot = scriptsRoot,
                        scriptId = "farm",
                        name = varName,
                        value = "${(idx + 1) * 10}",
                    )
                    if (res.isFailure) {
                        synchronized(errors) { errors.add(res.exceptionOrNull()!!) }
                    }
                } catch (t: Throwable) {
                    synchronized(errors) { errors.add(t) }
                } finally {
                    doneLatch.countDown()
                }
            }
        }
        startLatch.countDown()
        assertTrue(doneLatch.await(10, TimeUnit.SECONDS))
        pool.shutdownNow()
        assertTrue("Concurrent variable edits should not fail: $errors", errors.isEmpty())

        val parsed = ScriptVariableRepository.listVariables(scriptsRoot, "farm").getOrThrow()
            .associate { it.name to it.value }
        assertEquals("10", parsed["a"])
        assertEquals("20", parsed["b"])
        assertEquals("30", parsed["c"])
        assertEquals("40", parsed["d"])
        assertFalse(File(scriptDir, "${Script.MAIN_FILE}.tmp").exists())
        assertTrue(mainFile.readText(Charsets.UTF_8).contains("""log("ready")"""))

        // Orphan temp cleanup removes stale main.lua.tmp and rejects traversal
        val staleTmp = File(scriptDir, "${Script.MAIN_FILE}.tmp").apply { writeText("partial") }
        assertEquals(1, ScriptVariableRepository.cleanupOrphanTemps(scriptsRoot, "farm").getOrThrow())
        assertFalse(staleTmp.exists())
        assertEquals(0, ScriptVariableRepository.cleanupOrphanTemps(scriptsRoot, "farm").getOrThrow())
        assertTrue(ScriptVariableRepository.cleanupOrphanTemps(scriptsRoot, "../escape").isFailure)
    }
}
