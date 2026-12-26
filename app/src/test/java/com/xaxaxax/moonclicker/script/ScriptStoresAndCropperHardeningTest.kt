package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * AUD-B44 契约单测：
 * 1. ScriptRunHistoryStore 非正数上限钳制、超大历史文件防 OOM 拒绝与特殊字符 scriptId 锁一致；
 * 2. ScriptOrganizationStore 并发 addTag 无丢写、控制字符清洗、超大文件防 OOM 与孤儿 .tmp 清理；
 * 3. PersistentLogStore 非正数上限钳制、CRLF 注入/超长单行截断与尾部有界读防 OOM；
 * 4. ScriptLogExporter 非正数 maxFiles 钳制、头部 CRLF 清洗与孤儿 .tmp 清理；
 * 5. PngCropper 整数溢出 ROI 拦截与 PNG IHDR 像素炸弹前置阻断。
 */
class ScriptStoresAndCropperHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun runHistoryStore_clampsNonPositiveMaxRecordsAndGuardsOversizedFile() {
        val dir = tempFolder.newFolder("history")
        val store = ScriptRunHistoryStore.forDirectory(dir, maxRecordsPerScript = 0)

        val r1 = store.recordStart("demo.script/1", "Demo", 0, RunTriggerSource.MANUAL, startedAtMs = 1000L)
        store.recordFinish("demo.script/1", r1.runId, RunExitReason.NORMAL, endedAtMs = 2000L)
        val r2 = store.recordStart("demo.script/1", "Demo", 0, RunTriggerSource.MANUAL, startedAtMs = 3000L)
        store.recordFinish("demo.script/1", r2.runId, RunExitReason.NORMAL, endedAtMs = 4000L)

        // maxRecordsPerScript=0 被安全钳制为 1，不会在 listRuns/coerceIn 抛出 IllegalArgumentException
        val runs = store.listRuns("demo.script/1", limit = 10)
        assertEquals(1, runs.size)
        assertEquals(r2.runId, runs.first().runId)

        // 构造超过 4MB 的损坏历史文件，读取时安全降级为空列表而非 OOM
        val oversizedFile = File(dir, "oversized.json")
        oversizedFile.writeBytes(ByteArray((ScriptRunHistoryStore.MAX_HISTORY_FILE_BYTES + 1024L).toInt()) { ' '.code.toByte() })
        assertTrue(store.listRuns("oversized").isEmpty())
    }

    @Test
    fun organizationStore_concurrentAddTag_preservesAllTagsAndCleansTemps() {
        val dir = tempFolder.newFolder("org")
        val file = File(dir, ScriptOrganizationStore.FILE_NAME)
        val store = ScriptOrganizationStore.forFile(file)

        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (1..8).map { idx ->
                Callable { store.addTag("s1", "tag\u0000_$idx") }
            }
            pool.invokeAll(tasks).forEach { it.get() }
        } finally {
            pool.shutdownNow()
        }

        val tags = store.getEntry("s1").tags
        assertEquals(8, tags.size)
        assertTrue(tags.none { it.contains('\u0000') })

        val orphanTmp = File(dir, "${ScriptOrganizationStore.FILE_NAME}.tmp").apply { writeText("partial") }
        assertTrue(orphanTmp.exists())
        store.reload()
        assertFalse(orphanTmp.exists())
        assertEquals(8, store.getEntry("s1").tags.size)
    }

    @Test
    fun persistentLogStore_clampsConfigSanitizesCrlfAndReadsTailBounded() {
        val dir = tempFolder.newFolder("logs")
        val store = PersistentLogStore.forDirectory(dir, maxLinesPerScript = 0, maxBytesPerFile = 10L)

        store.append("s1", "line1\r\ninjected")
        val huge = "A".repeat(PersistentLogStore.MAX_SINGLE_LINE_CHARS + 500)
        store.append("s1", huge)

        val lines = store.readLines("s1", limit = 10)
        assertEquals(1, lines.size)
        assertTrue(lines.first().endsWith("...(truncated)"))
        assertFalse(lines.first().contains('\r'))
        assertFalse(lines.first().contains('\n'))

        // 构造超出单次读取上限的大日志文件，验证尾部有界读取不 OOM 且保留末尾最新行
        val bigStore = PersistentLogStore.forDirectory(dir, maxLinesPerScript = 50, maxBytesPerFile = 1024L)
        val bigFile = File(dir, "biglog.log")
        val paddingLine = "X".repeat(200) + "\n"
        bigFile.outputStream().buffered().use { out ->
            val targetBytes = PersistentLogStore.DEFAULT_MAX_READABLE_BYTES + 20_000L
            var written = 0L
            val bytes = paddingLine.toByteArray(Charsets.UTF_8)
            while (written < targetBytes) {
                out.write(bytes)
                written += bytes.size
            }
            out.write("TAIL_MARKER_LAST_LINE\n".toByteArray(Charsets.UTF_8))
        }
        val tail = bigStore.readLines("biglog", limit = 5)
        assertEquals("TAIL_MARKER_LAST_LINE", tail.last())
    }

    @Test
    fun logExporter_clampsNonPositiveMaxFilesCleansTempsAndSanitizesHeader() {
        val dir = tempFolder.newFolder("export")
        val orphanTmp = File(dir, "stale.log.tmp").apply { writeText("partial") }
        val exporter = ScriptLogExporter(dir, maxFiles = -5)

        val out1 = exporter.exportToFile("My\r\nScript", "id\n1", listOf("hello"), nowMs = 1_700_000_000_000L)
        val out2 = exporter.exportToFile("MyScript", "id1", listOf("world"), nowMs = 1_700_000_060_000L)
        assertNotNull(out1)
        assertNotNull(out2)
        assertFalse(orphanTmp.exists())

        val remaining = dir.listFiles { f -> f.isFile && f.name.endsWith(".log") }.orEmpty()
        assertEquals(1, remaining.size)
        val exportedText = ScriptLogExporter.formatExportText("Bad\r\nName", "Bad\nId", listOf("ok"), nowMs = 1_700_000_000_000L)
        assertTrue(exportedText.contains("Script: Bad  Name (Bad Id)"))
    }

    @Test
    fun pngCropper_rejectsIntegerOverflowRoiAndPixelBombHeader() {
        val minimalHeader = byteArrayOf(1, 2, 3, 4)
        val overflowRes = PngCropper.cropLogicalRoi(
            fullPng = minimalHeader,
            logicalWidth = 1080,
            logicalHeight = 1920,
            roi = TemplateRoi(x = Int.MAX_VALUE, y = 0, w = 10, h = 10),
        )
        assertTrue(overflowRes.isFailure)
        assertTrue(overflowRes.exceptionOrNull()!!.message!!.contains("exceeds display bounds"))

        // 构造合法 PNG 签名 + IHDR 声明 20000 x 20000（4亿像素），必须在解码前直接拒绝
        val pixelBomb = ByteArray(24)
        val sig = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)
        sig.copyInto(pixelBomb, 0)
        pixelBomb[12] = 'I'.code.toByte()
        pixelBomb[13] = 'H'.code.toByte()
        pixelBomb[14] = 'D'.code.toByte()
        pixelBomb[15] = 'R'.code.toByte()
        val dim = 20_000
        for (offset in listOf(16, 20)) {
            pixelBomb[offset] = ((dim ushr 24) and 0xFF).toByte()
            pixelBomb[offset + 1] = ((dim ushr 16) and 0xFF).toByte()
            pixelBomb[offset + 2] = ((dim ushr 8) and 0xFF).toByte()
            pixelBomb[offset + 3] = (dim and 0xFF).toByte()
        }
        val bombRes = PngCropper.cropLogicalRoi(
            fullPng = pixelBomb,
            logicalWidth = 1080,
            logicalHeight = 1920,
            roi = TemplateRoi(x = 0, y = 0, w = 100, h = 100),
        )
        assertTrue(bombRes.isFailure)
        assertTrue(bombRes.exceptionOrNull()!!.message!!.contains("exceed safety budget"))
    }
}
