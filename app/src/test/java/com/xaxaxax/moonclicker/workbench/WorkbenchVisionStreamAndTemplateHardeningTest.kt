package com.xaxaxax.moonclicker.workbench

import com.xaxaxax.moonclicker.script.ReplLogLine
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.TemplateRoi
import com.xaxaxax.moonclicker.script.TemplateStore
import io.ktor.websocket.Frame
import java.io.File
import java.nio.file.Files
import moonclicker.workbench.StreamEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkbenchVisionStreamAndTemplateHardeningTest {

    @Test
    fun `VisionTestScript escapes control chars and quotes to block Lua injection`() {
        val payload = "a\"b\\c\nos.execute('id')\r\u0000\t"
        val escaped = VisionTestScript.escapeLuaLiteral(payload)

        assertFalse("Escaped literal must not contain raw newline", escaped.contains('\n'))
        assertFalse("Escaped literal must not contain raw CR", escaped.contains('\r'))
        assertFalse("Escaped literal must not contain NUL", escaped.contains('\u0000'))
        assertTrue(escaped.contains("\\\""))
        assertTrue(escaped.contains("\\\\"))
        assertTrue(escaped.contains("\\010"))
        assertTrue(escaped.contains("\\013"))
        assertTrue(escaped.contains("\\000"))
        assertTrue(escaped.contains("\\009"))
    }

    @Test
    fun `VisionTestScript sanitizes non-finite threshold and interval and cleans up symmetrically`() {
        assertEquals(VisionTestScript.DEFAULT_THRESHOLD, VisionTestScript.sanitizeThreshold(Double.NaN), 1e-9)
        assertEquals(VisionTestScript.DEFAULT_THRESHOLD, VisionTestScript.sanitizeThreshold(Double.POSITIVE_INFINITY), 1e-9)
        assertEquals(VisionTestScript.DEFAULT_THRESHOLD, VisionTestScript.sanitizeThreshold(Double.NEGATIVE_INFINITY), 1e-9)
        assertEquals(0.0, VisionTestScript.sanitizeThreshold(-0.2), 1e-9)
        assertEquals(1.0, VisionTestScript.sanitizeThreshold(2.5), 1e-9)

        assertEquals(VisionTestScript.MIN_INTERVAL_MS, VisionTestScript.sanitizeIntervalMs(-10L))
        assertEquals(VisionTestScript.MIN_INTERVAL_MS, VisionTestScript.sanitizeIntervalMs(0L))
        assertEquals(VisionTestScript.MAX_INTERVAL_MS, VisionTestScript.sanitizeIntervalMs(120_000L))

        val root = Files.createTempDirectory("vision_test_script").toFile()
        try {
            val script = VisionTestScript.materialize(
                scriptsRoot = root,
                imagePath = "/tmp/tpl\"\nend.png",
                roi = TemplateRoi(1, 2, 100, 200),
                threshold = Double.NaN,
                intervalMs = 5L,
            )
            val mainFile = File(script.dir, Script.MAIN_FILE)
            assertTrue(mainFile.isFile)
            assertFalse(File(script.dir, "${Script.MAIN_FILE}.tmp").exists())
            val source = mainFile.readText(Charsets.UTF_8)
            assertTrue(source.contains("threshold = ${VisionTestScript.DEFAULT_THRESHOLD}"))
            assertTrue(source.contains("sleep(${VisionTestScript.MIN_INTERVAL_MS})"))
            assertTrue(source.contains("""image = "/tmp/tpl\"\010end.png""""))

            assertTrue(VisionTestScript.cleanup(root))
            assertFalse(script.dir.exists())
            assertTrue("Idempotent cleanup should return true", VisionTestScript.cleanup(root))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `OcrTestScript sanitizes threshold and interval and cleans up symmetrically`() {
        assertEquals(OcrTestScript.DEFAULT_THRESHOLD, OcrTestScript.sanitizeThreshold(Double.NaN), 1e-9)
        assertEquals(OcrTestScript.DEFAULT_THRESHOLD, OcrTestScript.sanitizeThreshold(Double.POSITIVE_INFINITY), 1e-9)
        assertEquals(0.0, OcrTestScript.sanitizeThreshold(-1.0), 1e-9)
        assertEquals(1.0, OcrTestScript.sanitizeThreshold(5.0), 1e-9)

        assertEquals(OcrTestScript.MIN_INTERVAL_MS, OcrTestScript.sanitizeIntervalMs(0L))
        assertEquals(OcrTestScript.MAX_INTERVAL_MS, OcrTestScript.sanitizeIntervalMs(999_999L))

        val root = Files.createTempDirectory("ocr_test_script").toFile()
        try {
            val request = OcrTestRequest(
                displayId = 0,
                mode = OcrTestMode.FIND,
                roi = TemplateRoi(0, 0, 50, 50),
                text = "hello\n\"world\"",
                exact = true,
                threshold = Double.NaN,
                intervalMs = 1L,
            )
            val script = OcrTestScript.materialize(root, request)
            val mainFile = File(script.dir, Script.MAIN_FILE)
            assertTrue(mainFile.isFile)
            assertFalse(File(script.dir, "${Script.MAIN_FILE}.tmp").exists())
            val source = mainFile.readText(Charsets.UTF_8)
            assertTrue(source.contains("threshold = ${OcrTestScript.DEFAULT_THRESHOLD}"))
            assertTrue(source.contains("sleep(${OcrTestScript.MIN_INTERVAL_MS})"))
            assertTrue(source.contains("""text = "hello\010\"world\"""""))

            assertTrue(OcrTestScript.cleanup(root))
            assertFalse(script.dir.exists())
            assertTrue(OcrTestScript.cleanup(root))
        } finally {
            root.deleteRecursively()
        }
    }

    @Test
    fun `WorkbenchStreamSupport suppresses infinite diff spam on unchanged NaN and truncates huge text`() {
        val nanMap = mapOf<String, Any>("score" to Double.NaN, "inf" to Double.POSITIVE_INFINITY)
        val initial = dataFrame("s1", previous = null, current = nanMap)
        assertNotNull("Initial snapshot must be emitted", initial)

        val unchanged = dataFrame("s1", previous = nanMap, current = nanMap)
        assertNull("Unchanged NaN/Infinity values must not trigger infinite diff frames", unchanged)

        val changed = dataFrame("s1", previous = nanMap, current = mapOf("score" to 0.95, "inf" to Double.POSITIVE_INFINITY))
        assertNotNull("Real value change from NaN to finite double must emit diff", changed)

        assertEquals("short", truncateStreamText("short", maxChars = 10))
        val truncated = truncateStreamText("abcdefghijkl", maxChars = 5)
        assertEquals("abcde\n...[truncated]", truncated)

        val hugeLine = "x".repeat(MAX_STREAM_TEXT_CHARS + 2048)
        val encodedLog = logFrame("s1", hugeLine) as Frame.Binary
        val decodedLog = StreamEvent.ADAPTER.decode(encodedLog.data)
        val lineOut = decodedLog.log?.line.orEmpty()
        assertTrue(lineOut.endsWith("\n...[truncated]"))
        assertTrue(lineOut.length < hugeLine.length)

        val encodedRepl = replLogFrame(ReplLogLine("r1", hugeLine)) as Frame.Binary
        val decodedRepl = StreamEvent.ADAPTER.decode(encodedRepl.data)
        val replOut = decodedRepl.repl?.log.orEmpty()
        assertTrue(replOut.endsWith("\n...[truncated]"))
        assertTrue(replOut.length < hugeLine.length)
    }

    @Test
    fun `TemplateStore rejects control char names and bounds oversized metadata and lua scans`() {
        val scriptDir = Files.createTempDirectory("template_store_hardening").toFile()
        try {
            val roi = TemplateRoi(0, 0, 10, 10)
            val png = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)

            val badWrite = TemplateStore.write(scriptDir, "btn\n.png", roi, png)
            assertTrue(badWrite is TemplateStore.WriteResult.Failed)

            val badDelete = TemplateStore.delete(scriptDir, "btn\u0000.png")
            assertTrue(badDelete is TemplateStore.DeleteResult.Failed)

            // Oversized templates.json (> MAX_META_FILE_BYTES) must be rejected without OOM
            val metaFile = File(scriptDir, TemplateStore.META_FILE)
            metaFile.outputStream().use { out ->
                val chunk = ByteArray(64 * 1024) { ' '.code.toByte() }
                var remaining = TemplateStore.MAX_META_FILE_BYTES + 1024
                while (remaining > 0) {
                    val toWrite = minOf(remaining, chunk.size.toLong()).toInt()
                    out.write(chunk, 0, toWrite)
                    remaining -= toWrite
                }
            }
            assertTrue(TemplateStore.list(scriptDir).isEmpty())
            assertTrue(TemplateStore.write(scriptDir, "ok.png", roi, png) is TemplateStore.WriteResult.Failed)
            assertTrue(TemplateStore.scanOrphans(scriptDir).isFailure)

            // Replace with valid empty meta and an oversized .lua file; scanOrphans must skip it safely
            metaFile.writeText("{}", Charsets.UTF_8)
            val hugeLua = File(scriptDir, "huge.lua")
            hugeLua.outputStream().use { out ->
                val chunk = ByteArray(64 * 1024) { '-'.code.toByte() }
                var remaining = TemplateStore.MAX_LUA_SCAN_FILE_BYTES + 1024
                while (remaining > 0) {
                    val toWrite = minOf(remaining, chunk.size.toLong()).toInt()
                    out.write(chunk, 0, toWrite)
                    remaining -= toWrite
                }
            }
            File(scriptDir, "orphan.png").writeBytes(png)
            val scanResult = TemplateStore.scanOrphans(scriptDir)
            assertTrue(scanResult.isSuccess)
            assertEquals(listOf("orphan.png"), scanResult.getOrThrow().orphanFiles.map { it.name })
        } finally {
            scriptDir.deleteRecursively()
        }
    }
}
