package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ScriptLogExporterTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `filters lines case-insensitively and formats export header`() {
        val lines = listOf(
            "10:00:01.100 | [启动] 引擎就绪",
            "10:00:02.200 | [UCI] bestmove h2e2",
            "10:00:03.300 | [错误] uci timeout",
        )
        assertEquals(3, ScriptLogExporter.filterLines(lines, "  ").size)
        assertEquals(2, ScriptLogExporter.filterLines(lines, "uci").size)

        val text = ScriptLogExporter.formatExportText("象棋AI", "xq", lines, 1_700_000_000_000L)
        assertTrue(text.contains("Script: 象棋AI (xq)"))
        assertTrue(text.contains("Lines: 3"))
        assertTrue(text.contains("bestmove h2e2"))
    }

    @Test
    fun `exports sanitized log files and prunes beyond maxFiles`() {
        val dir = tempFolder.newFolder("script_logs")
        val exporter = ScriptLogExporter(dir, maxFiles = 2)

        val f1 = exporter.exportToFile("../xq/demo", "xq", listOf("line1"), 1_700_000_001_000L)
        val f2 = exporter.exportToFile("xq", "xq", listOf("line2"), 1_700_000_002_000L)
        val f3 = exporter.exportToFile("xq", "xq", listOf("line3"), 1_700_000_003_000L)

        assertNotNull(f1)
        assertNotNull(f2)
        assertNotNull(f3)
        assertTrue(f1!!.name.startsWith("xq_demo_"))
        val remaining = dir.listFiles { f -> f.name.endsWith(".log") }?.map { it.name }?.sorted().orEmpty()
        assertEquals(2, remaining.size)
        assertTrue(remaining.contains(f3!!.name))
        assertTrue(f3.readText(Charsets.UTF_8).contains("line3"))
    }
}
