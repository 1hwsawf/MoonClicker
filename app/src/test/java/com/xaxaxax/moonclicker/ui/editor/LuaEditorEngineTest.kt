package com.xaxaxax.moonclicker.ui.editor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * M5-1 契约测试：覆盖 Lua 词法着色扫描、自动缩进、撤销/重做历史栈与快捷 API 片段插入。
 */
class LuaEditorEngineTest {

    @Test
    fun tokenizer_recognizesKeywordsApisStringsCommentsAndNumbersWithoutOverlap() {
        val code = """
            -- 顶部注释
            local function run()
              local hit = vision.find({ image = "ok\"1.png", threshold = 0.85 })
              local hex = 0xFF00AA
              local block = [[多行字符串]]
              --[[ 块注释 ]]
              if hit ~= nil then sleep(500) end
            end
        """.trimIndent()

        val tokens = LuaSyntaxTokenizer.tokenize(code)
        assertTrue(tokens.isNotEmpty())

        // 验证所有区间严格合法且互不重叠
        var prevEnd = 0
        for (t in tokens) {
            assertTrue("Token start out of bounds: $t", t.start >= prevEnd && t.end <= code.length)
            assertTrue("Token empty: $t", t.end > t.start)
            prevEnd = t.end
        }

        val byType = tokens.groupBy { it.type }
        assertTrue(byType[LuaTokenType.COMMENT].orEmpty().any { code.substring(it.start, it.end).contains("顶部注释") })
        assertTrue(byType[LuaTokenType.COMMENT].orEmpty().any { code.substring(it.start, it.end).contains("块注释") })
        assertTrue(byType[LuaTokenType.KEYWORD].orEmpty().any { code.substring(it.start, it.end) == "local" })
        assertTrue(byType[LuaTokenType.KEYWORD].orEmpty().any { code.substring(it.start, it.end) == "function" })
        assertTrue(byType[LuaTokenType.BUILTIN_API].orEmpty().any { code.substring(it.start, it.end) == "vision" })
        assertTrue(byType[LuaTokenType.BUILTIN_API].orEmpty().any { code.substring(it.start, it.end) == "sleep" })
        assertTrue(byType[LuaTokenType.STRING].orEmpty().any { code.substring(it.start, it.end) == "\"ok\\\"1.png\"" })
        assertTrue(byType[LuaTokenType.STRING].orEmpty().any { code.substring(it.start, it.end) == "[[多行字符串]]" })
        assertTrue(byType[LuaTokenType.NUMBER].orEmpty().any { code.substring(it.start, it.end) == "0.85" })
        assertTrue(byType[LuaTokenType.NUMBER].orEmpty().any { code.substring(it.start, it.end) == "0xFF00AA" })
        assertTrue(byType[LuaTokenType.OPERATOR].orEmpty().any { code.substring(it.start, it.end) == "~=" })
    }

    @Test
    fun autoIndent_preservesAndIncreasesIndentOnBlockOpeners() {
        val code1 = "  if ok then"
        val res1 = LuaAutoIndent.applyNewlineIndent(code1, code1.length)
        assertEquals("  if ok then\n    ", res1.text)
        assertEquals(res1.text.length, res1.cursor)

        val code2 = "local function tick(dt)"
        val res2 = LuaAutoIndent.applyNewlineIndent(code2, code2.length)
        assertEquals("local function tick(dt)\n  ", res2.text)

        // 同行已闭合 end 不追加缩进
        val code3 = "  if ok then return end"
        val res3 = LuaAutoIndent.applyNewlineIndent(code3, code3.length)
        assertEquals("  if ok then return end\n  ", res3.text)

        // 行尾带注释的块头仍能识别
        val code4 = "  for i = 1, 5 do -- loop"
        val res4 = LuaAutoIndent.applyNewlineIndent(code4, code4.length)
        assertEquals("  for i = 1, 5 do -- loop\n    ", res4.text)
    }

    @Test
    fun undoHistory_supportsUndoRedoBranchTruncationAndCapacityLimit() {
        val history = LuaUndoHistory(initialText = "a", initialCursor = 1, maxSnapshots = 3)
        assertFalse(history.canUndo)
        assertFalse(history.canRedo)

        history.push("ab", 2)
        history.push("abc", 3)
        assertTrue(history.canUndo)
        assertFalse(history.canRedo)

        val u1 = history.undo()!!
        assertEquals("ab", u1.text)
        assertTrue(history.canRedo)

        // 撤销后新写入截断 redo 分支
        history.push("abX", 3)
        assertFalse(history.canRedo)
        assertNull(history.redo())

        // 超出容量上限淘汰最早快照
        history.push("abXY", 4)
        assertEquals("abX", history.undo()!!.text)
        assertEquals("ab", history.undo()!!.text)
        assertNull(history.undo())

        // 重置对称清空历史
        history.reset("fresh", 5)
        assertFalse(history.canUndo)
        assertFalse(history.canRedo)
        assertEquals("fresh", history.current.text)
    }

    @Test
    fun quickSnippetInsertion_placesCursorInsideTemplateAndReplacesSelection() {
        val visionSnippet = LUA_QUICK_SNIPPETS.first { it.label == "vision.find" }
        val base = "local h = "
        val res = LuaAutoIndent.insertSnippet(
            text = base,
            selectionStart = base.length,
            selectionEnd = base.length,
            snippet = visionSnippet.insertText,
            cursorBackOffset = visionSnippet.cursorBackOffset,
        )
        assertEquals("local h = vision.find({ image = \"\", threshold = 0.85 })", res.text)
        // 光标精准落在 image = "|" 双引号之间
        assertEquals('\"', res.text[res.cursor - 1])
        assertEquals('\"', res.text[res.cursor])

        // 替换选中文本
        val replaced = LuaAutoIndent.insertTab("hello world", selectionStart = 5, selectionEnd = 11)
        assertEquals("hello  ", replaced.text)
        assertEquals(7, replaced.cursor)
    }
}
