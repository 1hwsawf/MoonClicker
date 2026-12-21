package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class LuaErrorDiagnosticTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `parses structured error output with source context and stack frames`() {
        val structured = """
            [定位] game_sync.lua:198 (函数 startup_and_locate)
            [原因] 本地皮卡鱼启动失败: 权重文件不存在
            [源码上下文]
              195 | local function startup_and_locate()
              196 |   local ok, err = uci.start(cfg)
              197 |   if not ok then
            >>198 |     error("本地皮卡鱼启动失败: " .. tostring(err))
              199 |   end
              200 | end
            [调用栈]
              #1 game_sync.lua:198 in startup_and_locate
              #2 main.lua:371 in main chunk
        """.trimIndent()

        val diag = LuaErrorFormatter.parse(structured)
        assertEquals("game_sync.lua", diag.file)
        assertEquals(198, diag.line)
        assertEquals("函数 startup_and_locate", diag.functionName)
        assertEquals("本地皮卡鱼启动失败: 权重文件不存在", diag.reason)
        assertEquals(6, diag.contextLines.size)
        assertTrue(diag.contextLines.first { it.lineNumber == 198 }.isErrorLine)
        assertFalse(diag.contextLines.first { it.lineNumber == 197 }.isErrorLine)
        assertEquals(listOf("game_sync.lua:198 in startup_and_locate", "main.lua:371 in main chunk"), diag.stackFrames)
    }

    @Test
    fun `parses raw lua syntax error and extracts surrounding 3 lines from scriptDir`() {
        val dir = tempFolder.newFolder("xq")
        File(dir, "main.lua").writeText(
            (1..10).joinToString("\n") { "local line_$it = $it" },
            Charsets.UTF_8,
        )

        val raw = "${dir.absolutePath}/main.lua:5: unexpected symbol near '}'"
        val diag = LuaErrorFormatter.parse(raw, scriptDir = dir)
        assertEquals("main.lua", diag.file)
        assertEquals(5, diag.line)
        assertEquals("unexpected symbol near '}'", diag.reason)
        assertEquals((2..8).toList(), diag.contextLines.map { it.lineNumber })
        assertEquals("local line_5 = 5", diag.contextLines.first { it.isErrorLine }.text)
        assertTrue(diag.toDisplayText().contains(">>  5 | local line_5 = 5"))
    }

    @Test
    fun `handles boundary lines and missing files without throwing`() {
        val dir = tempFolder.newFolder("tiny")
        val f = File(dir, "tiny.lua").apply { writeText("a()\nb()", Charsets.UTF_8) }

        val ctx = LuaErrorFormatter.readSourceContext(f, targetLine = 1, radius = 3)
        assertEquals(listOf(1, 2), ctx.map { it.lineNumber })
        assertTrue(ctx[0].isErrorLine)

        val missing = LuaErrorFormatter.parse("plain error message without file")
        assertNull(missing.file)
        assertNull(missing.line)
        assertEquals("plain error message without file", missing.reason)
        assertTrue(missing.contextLines.isEmpty())
    }
}
