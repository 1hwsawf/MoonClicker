package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.engine.ReplResult
import com.xaxaxax.moonclicker.engine.ReplStatus
import com.xaxaxax.moonclicker.script.ReplChunk
import com.xaxaxax.moonclicker.script.ReplInfo
import com.xaxaxax.moonclicker.script.ReplLogLine
import com.xaxaxax.moonclicker.script.ReplManager
import com.xaxaxax.moonclicker.script.ReplState
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptAssetRepository
import com.xaxaxax.moonclicker.script.ScriptVariableRepository
import com.xaxaxax.moonclicker.script.TemplateRoi
import com.xaxaxax.moonclicker.script.VarRuleType
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkbenchRoutesAndRepositoriesHardeningTest {

    @Test
    fun `MirrorGesture rejects non-finite coordinates and invalid dimensions`() {
        val nanGesture = MirrorGesture(listOf(listOf(Double.NaN, 0.5)), durationMs = 100)
        assertFalse(nanGesture.isValid)
        assertEquals(0, nanGesture.toLogical(1080, 1920).size)

        val infGesture = MirrorGesture(listOf(listOf(0.5, Double.POSITIVE_INFINITY)), durationMs = 100)
        assertFalse(infGesture.isValid)
        assertEquals(0, infGesture.toLogical(1080, 1920).size)

        val validTap = MirrorGesture(listOf(listOf(0.5, 0.5)), durationMs = 100)
        assertTrue(validTap.isValid)
        assertEquals(0, validTap.toLogical(0, 1920).size)
        assertEquals(0, validTap.toLogical(1080, -1).size)
        assertArrayEquals(intArrayOf(540, 960, 540, 960), validTap.toLogical(1080, 1920))
    }

    @Test
    fun `readBytesBounded and writeBytesAtomically enforce limits and leave no tmp`() {
        val data = ByteArray(100) { it.toByte() }
        assertNull(ByteArrayInputStream(data).readBytesBounded(0L))
        assertNull(ByteArrayInputStream(data).readBytesBounded(-10L))
        assertNull(ByteArrayInputStream(data).readBytesBounded(99L))
        assertArrayEquals(data, ByteArrayInputStream(data).readBytesBounded(100L))

        val dir = Files.createTempDirectory("workbench_atomic_write").toFile()
        try {
            val target = File(dir, "sub/file.bin")
            writeBytesAtomically(target, data)
            assertArrayEquals(data, target.readBytes())
            val leftovers = target.parentFile?.listFiles()?.filter { it.name.endsWith(".tmp") }.orEmpty()
            assertTrue("No .tmp files should remain", leftovers.isEmpty())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun `ReplRunner closeAll isolates individual close failures and rethrows cancellation`() = runBlocking {
        val closedIds = mutableListOf<String>()
        val runner = object : ReplRunner {
            override val state: StateFlow<List<ReplState>> = MutableStateFlow(
                listOf(
                    ReplState(ReplInfo("1", 0, null)),
                    ReplState(ReplInfo("2", 1, null)),
                    ReplState(ReplInfo("3", 2, null)),
                ),
            )
            override val logLines: Flow<ReplLogLine> = emptyFlow()
            override val chunks: Flow<ReplChunk> = emptyFlow()
            override val sharedData: Flow<Map<String, Map<String, Any>>> = emptyFlow()
            override suspend fun open(displayId: Int, scriptId: String?) = error("unused")
            override suspend fun reset(id: String) = null
            override suspend fun close(id: String): Boolean {
                if (id == "2") throw IllegalStateException("boom")
                closedIds.add(id)
                return true
            }
            override suspend fun eval(id: String, code: String, client: String) = ReplResult(ReplStatus.OK, "")
            override fun interrupt(id: String) = false
        }

        val count = runner.closeAll()
        assertEquals(2, count)
        assertEquals(listOf("1", "3"), closedIds)

        val cancellingRunner = object : ReplRunner {
            override val state: StateFlow<List<ReplState>> = runner.state
            override val logLines: Flow<ReplLogLine> = emptyFlow()
            override val chunks: Flow<ReplChunk> = emptyFlow()
            override val sharedData: Flow<Map<String, Map<String, Any>>> = emptyFlow()
            override suspend fun open(displayId: Int, scriptId: String?) = error("unused")
            override suspend fun reset(id: String) = null
            override suspend fun close(id: String): Boolean {
                throw CancellationException("cancelled")
            }
            override suspend fun eval(id: String, code: String, client: String) = ReplResult(ReplStatus.OK, "")
            override fun interrupt(id: String) = false
        }
        var caughtCancel = false
        try {
            cancellingRunner.closeAll()
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must propagate out of closeAll", caughtCancel)
    }

    @Test
    fun `ReplManager resolveReplBaseDir rejects control chars in scriptId`() {
        val root = Files.createTempDirectory("repl_base_dir").toFile()
        try {
            val res = ReplManager.resolveReplBaseDir(root, "demo\nscript")
            assertTrue(res.isFailure)
            assertTrue(res.exceptionOrNull() is SecurityException)

            val nulRes = ReplManager.resolveReplBaseDir(root, "demo\u0000")
            assertTrue(nulRes.isFailure)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `ScriptAssetRepository rejects control chars and bounds oversized asset reads`() {
        assertNull(ScriptAssetRepository.parseUri("script://demo\n/a.png"))
        assertNull(ScriptAssetRepository.parseUri("script://demo/a\u0000.png"))

        val root = Files.createTempDirectory("asset_repo_hardening").toFile()
        try {
            val scriptDir = File(root, "demo").apply { mkdirs() }
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            val roi = TemplateRoi(0, 0, 10, 10)

            assertTrue(ScriptAssetRepository.writeTemplate(root, "demo", "bad\n.png", roi, png).isFailure)
            assertTrue(ScriptAssetRepository.deleteTemplate(root, "demo", "bad\r.png").isFailure)
            assertTrue(ScriptAssetRepository.listAssets(root, "demo\u0000").isFailure)

            val hugeAsset = File(scriptDir, "huge.png")
            hugeAsset.outputStream().use { out ->
                val chunk = ByteArray(64 * 1024)
                var remaining = ScriptAssetRepository.MAX_ASSET_BYTES + 1024
                while (remaining > 0) {
                    val toWrite = minOf(remaining, chunk.size.toLong()).toInt()
                    out.write(chunk, 0, toWrite)
                    remaining -= toWrite
                }
            }
            val readRes = ScriptAssetRepository.readAsset(root, "demo", "huge.png")
            assertTrue("Oversized asset must fail without OOM", readRes.isFailure)
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `ScriptVariableRepository infers NaN and Infinity as string and bounds oversized main lua`() {
        val root = Files.createTempDirectory("var_repo_hardening").toFile()
        try {
            val scriptDir = File(root, "demo").apply { mkdirs() }
            val mainFile = File(scriptDir, Script.MAIN_FILE)
            mainFile.writeText("-- demo\n", Charsets.UTF_8)

            val nanVar = ScriptVariableRepository.setVariable(root, "demo", "tag", "NaN").getOrThrow()
            assertEquals(VarRuleType.STRING, nanVar.type)
            assertEquals("NaN", nanVar.value)

            val infVar = ScriptVariableRepository.setVariable(root, "demo", "limit", "Infinity").getOrThrow()
            assertEquals(VarRuleType.STRING, infVar.type)

            assertTrue(ScriptVariableRepository.listVariables(root, "demo\n").isFailure)
            assertTrue(ScriptVariableRepository.cleanupOrphanTemps(root, "demo\u0000").isFailure)

            // Oversized main.lua (> MAX_MAIN_LUA_BYTES) must fail safely without OOM
            mainFile.outputStream().use { out ->
                val chunk = ByteArray(64 * 1024) { '-'.code.toByte() }
                var remaining = ScriptVariableRepository.MAX_MAIN_LUA_BYTES + 1024
                while (remaining > 0) {
                    val toWrite = minOf(remaining, chunk.size.toLong()).toInt()
                    out.write(chunk, 0, toWrite)
                    remaining -= toWrite
                }
            }
            assertTrue(ScriptVariableRepository.listVariables(root, "demo").isFailure)
            assertTrue(ScriptVariableRepository.setVariable(root, "demo", "x", "1").isFailure)
        } finally {
            root.deleteRecursively()
        }
    }
}
