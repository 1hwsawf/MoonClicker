package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

/**
 * AUD-B45 契约单测：
 * 1. ScriptVariableRule 拦截 Lua 保留关键字与 NaN/Infinity、防规则注释换行注入、CR/NUL 转义与单趟反转义；
 * 2. NodeSelectorHelper 容错损坏 JSON、防深层嵌套栈溢出与节点预算、循环 parent 防护及 boundsInside 整数溢出防护；
 * 3. LuaSyntaxChecker 拦截超大源码/文件与越界符号链接。
 */
class ScriptParsingAndSelectorHardeningTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun variableRule_blocksLuaKeywordsAndNonFiniteNumbers() {
        val kwErr = ScriptVariableRule.validate(
            ScriptVariable(name = "end", type = VarRuleType.NUMBER, value = "10"),
        )
        assertNotNull(kwErr)
        assertTrue(kwErr!!.contains("保留关键字"))

        val nanErr = ScriptVariableRule.validate(
            ScriptVariable(name = "speed", type = VarRuleType.NUMBER, value = "NaN", min = 0.0, max = 100.0),
        )
        assertNotNull(nanErr)
        assertTrue(nanErr!!.contains("有限数字"))

        val infErr = ScriptVariableRule.validate(
            ScriptVariable(name = "speed", type = VarRuleType.NUMBER, value = "Infinity"),
        )
        assertNotNull(infErr)
        assertEquals("0", ScriptVariableRule.formatNumber(Double.NaN))
        assertEquals("0", ScriptVariableRule.formatNumber(Double.POSITIVE_INFINITY))
    }

    @Test
    fun variableRule_sanitizesCommentAttributesAndEscapesCrNulAndRoundTripsBackslashN() {
        val v = ScriptVariable(
            name = "greeting",
            type = VarRuleType.STRING,
            value = "line1\r\nliteral\\nend",
            label = "提示\"\nos.execute('boom')",
        )
        assertNull(ScriptVariableRule.validate(v))

        val comment = ScriptVariableRule.formatRuleComment(v)
        assertTrue(!comment.contains('\n') && !comment.contains('\r'))

        val literal = ScriptVariableRule.formatLuaLiteral(v)
        assertTrue(!literal.contains('\r') && !literal.contains('\n'))

        val applied = ScriptVariableRule.apply("", listOf(v))
        assertTrue(LuaSyntaxChecker.checkSource(applied) is LuaSyntaxResult.Valid)

        val reparsed = ScriptVariableRule.parse(applied).first { it.name == "greeting" }
        assertEquals("line1\r\nliteral\\nend", reparsed.value)
    }

    @Test
    fun nodeSelector_handlesMalformedJsonDeepTreesAndOverflowBounds() {
        assertTrue(NodeSelectorHelper.parseWindowsJson("{corrupted json").isEmpty())

        // 构造超过 MAX_PARSE_DEPTH 的深层嵌套树，不得抛出 StackOverflowError
        val depth = NodeSelectorHelper.MAX_PARSE_DEPTH + 40
        val sb = StringBuilder()
        sb.append("[{\"package\":\"com.demo\",\"root\":")
        repeat(depth) { idx ->
            sb.append("{\"text\":\"n$idx\",\"x\":0,\"y\":0,\"w\":10,\"h\":10,\"children\":[")
        }
        sb.append("{\"text\":\"leaf\",\"x\":0,\"y\":0,\"w\":10,\"h\":10}")
        repeat(depth) { sb.append("]}") }
        sb.append("}]")

        val roots = NodeSelectorHelper.parseWindowsJson(sb.toString())
        assertEquals(1, roots.size)
        val all = NodeSelectorHelper.findAll(roots, NodeQuery())
        assertEquals(NodeSelectorHelper.MAX_PARSE_DEPTH + 1, all.size)

        // boundsInside 整数溢出防护：bx=Int.MAX_VALUE, bw=100 不得因溢出导致越界节点误匹配
        val node = UiNodeSnapshot(x = 10, y = 10, w = 20, h = 20)
        assertTrue(
            !NodeSelectorHelper.matches(
                node,
                NodeQuery(boundsInside = intArrayOf(0, 0, Int.MAX_VALUE, Int.MAX_VALUE)).copy(
                    boundsInside = intArrayOf(Int.MAX_VALUE - 5, 0, 100, 100),
                ),
            ),
        )
        assertTrue(
            NodeSelectorHelper.matches(
                UiNodeSnapshot(x = 10, y = 10, w = 20, h = 20),
                NodeQuery(boundsInside = intArrayOf(0, 0, 100, 100)),
            ),
        )
    }

    @Test
    fun luaSyntaxChecker_rejectsOversizedFileAndSkipsEscapingSymlink() {
        val dir = tempFolder.newFolder("script_dir")
        val outside = tempFolder.newFile("broken_outside.lua").apply {
            writeText("function broken( ")
        }
        File(dir, "main.lua").writeText("local x = 1\nreturn x\n")

        // 创建指向目录外损坏文件的符号链接，checkDirectory 必须忽略越界链接
        val link = File(dir, "escape.lua").toPath()
        runCatching { Files.createSymbolicLink(link, outside.toPath()) }
        assertTrue(LuaSyntaxChecker.checkDirectory(dir) is LuaSyntaxResult.Valid)

        // 超过安全体积上限的文件直接返回 Invalid
        val hugeFile = File(dir, "huge.lua")
        hugeFile.writeBytes(ByteArray((LuaSyntaxChecker.MAX_LUA_FILE_BYTES + 16L).toInt()) { ' '.code.toByte() })
        val res = LuaSyntaxChecker.checkFile(hugeFile)
        assertTrue(res is LuaSyntaxResult.Invalid)
        assertTrue((res as LuaSyntaxResult.Invalid).formatSummary().contains("安全上限"))
    }
}
