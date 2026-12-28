package com.xaxaxax.moonclicker.ui.editor

/** Lua 语法词法类别，供轻量级代码编辑器着色。 */
enum class LuaTokenType {
    KEYWORD,
    BUILTIN_API,
    STRING,
    COMMENT,
    NUMBER,
    OPERATOR,
}

/** 单个非重叠词法区间 `[start, end)`。 */
data class LuaToken(
    val start: Int,
    val end: Int,
    val type: LuaTokenType,
)

/** 快捷补全片段定义。 */
data class LuaQuickSnippet(
    val label: String,
    val insertText: String,
    /** 插入后光标相对末尾向左回退的字符数（0 表示停在末尾）。 */
    val cursorBackOffset: Int = 0,
)

/** 编辑快照（用于撤销/重做栈）。 */
data class LuaEditorSnapshot(
    val text: String,
    val cursor: Int,
)

/**
 * 纯 JVM Lua 5.4/5.5 词法着色扫描器（零 Android 依赖）：
 * 支持行注释 `--`、块注释 `--[[...]]`、单双引号转义串、长方括号串 `[[...]]`、
 * 十六进制/浮点数字、Lua 关键字及 MoonClicker 内置 API 模块高亮。
 */
object LuaSyntaxTokenizer {
    private val KEYWORDS = setOf(
        "and", "break", "do", "else", "elseif", "end", "false", "for",
        "function", "goto", "if", "in", "local", "nil", "not", "or",
        "repeat", "return", "then", "true", "until", "while",
    )

    private val BUILTIN_APIS = setOf(
        "vision", "input", "node", "color", "device", "ui", "data", "uci",
        "sleep", "log", "print", "require", "pcall", "xpcall", "ipairs",
        "pairs", "tonumber", "tostring", "type", "string", "table", "math",
        "os", "cjson",
    )

    const val DEFAULT_MAX_TOKENIZE_CHARS = 512 * 1024
    const val MAX_LONG_BRACKET_EQUALS = 64

    fun tokenize(code: String, maxLength: Int = DEFAULT_MAX_TOKENIZE_CHARS): List<LuaToken> {
        if (code.isEmpty() || maxLength <= 0) return emptyList()
        val tokens = mutableListOf<LuaToken>()
        val n = minOf(code.length, maxLength)
        var i = 0

        while (i < n) {
            val c = code[i]

            // 1. 注释：-- 或 --[[ ... ]]
            if (c == '-' && i + 1 < n && code[i + 1] == '-') {
                val start = i
                i += 2
                val eqCount = matchLongBracketOpen(code, i, n)
                if (eqCount >= 0) {
                    i += 2 + eqCount
                    i = findLongBracketClose(code, i, eqCount, n)
                } else {
                    while (i < n && code[i] != '\n') i++
                }
                tokens += LuaToken(start, i, LuaTokenType.COMMENT)
                continue
            }

            // 2. 长方括号字符串 [[ ... ]] 或 [=[ ... ]=]
            if (c == '[') {
                val eqCount = matchLongBracketOpen(code, i, n)
                if (eqCount >= 0) {
                    val start = i
                    i += 2 + eqCount
                    i = findLongBracketClose(code, i, eqCount, n)
                    tokens += LuaToken(start, i, LuaTokenType.STRING)
                    continue
                }
            }

            // 3. 单引号 / 双引号字符串（处理转义）
            if (c == '"' || c == '\'') {
                val quote = c
                val start = i
                i++
                while (i < n) {
                    val ch = code[i]
                    if (ch == '\\' && i + 1 < n) {
                        i += 2
                    } else if (ch == quote) {
                        i++
                        break
                    } else if (ch == '\n') {
                        break
                    } else {
                        i++
                    }
                }
                tokens += LuaToken(start, i, LuaTokenType.STRING)
                continue
            }

            // 4. 数字（含 0x 十六进制与小数）
            if (c.isDigit() || (c == '.' && i + 1 < n && code[i + 1].isDigit())) {
                val start = i
                if (c == '0' && i + 1 < n && (code[i + 1] == 'x' || code[i + 1] == 'X')) {
                    i += 2
                    while (i < n && (code[i].isDigit() || code[i] in 'a'..'f' || code[i] in 'A'..'F')) {
                        i++
                    }
                } else {
                    while (i < n && (code[i].isDigit() || code[i] == '.')) i++
                    if (i < n && (code[i] == 'e' || code[i] == 'E')) {
                        i++
                        if (i < n && (code[i] == '+' || code[i] == '-')) i++
                        while (i < n && code[i].isDigit()) i++
                    }
                }
                tokens += LuaToken(start, i, LuaTokenType.NUMBER)
                continue
            }

            // 5. 标识符 / 关键字 / 内置 API
            if (c.isLetter() || c == '_') {
                val start = i
                i++
                while (i < n && (code[i].isLetterOrDigit() || code[i] == '_')) i++
                val word = code.substring(start, i)
                when {
                    word in KEYWORDS -> tokens += LuaToken(start, i, LuaTokenType.KEYWORD)
                    word in BUILTIN_APIS -> tokens += LuaToken(start, i, LuaTokenType.BUILTIN_API)
                }
                continue
            }

            // 6. 运算符
            if (c in "+-*/%^#=~<>:") {
                val start = i
                i++
                if (i < n && ((c == '=' && code[i] == '=') ||
                        (c == '~' && code[i] == '=') ||
                        (c == '<' && code[i] == '=') ||
                        (c == '>' && code[i] == '=') ||
                        (c == '/' && code[i] == '/'))
                ) {
                    i++
                }
                tokens += LuaToken(start, i, LuaTokenType.OPERATOR)
                continue
            }

            i++
        }
        return tokens
    }

    private fun matchLongBracketOpen(code: String, pos: Int, limit: Int): Int {
        if (pos >= limit || code[pos] != '[') return -1
        var j = pos + 1
        var eq = 0
        while (j < limit && code[j] == '=' && eq <= MAX_LONG_BRACKET_EQUALS) {
            eq++
            j++
        }
        if (eq > MAX_LONG_BRACKET_EQUALS) return -1
        return if (j < limit && code[j] == '[') eq else -1
    }

    private fun findLongBracketClose(code: String, startPos: Int, eqCount: Int, limit: Int): Int {
        val closer = "]" + "=".repeat(eqCount) + "]"
        val idx = code.indexOf(closer, startPos)
        return if (idx >= 0 && idx + closer.length <= limit) idx + closer.length else limit
    }
}

/**
 * Lua 自动缩进与快捷代码插入引擎（纯 JVM）。
 */
object LuaAutoIndent {
    const val INDENT_UNIT = "  "

    private val BLOCK_OPEN_SUFFIXES = listOf("then", "do", "else", "repeat", "{")

    /**
     * 在 `cursor` 处插入换行并计算目标缩进：
     * - 继承当前行首空白；
     * - 若当前行（光标前）以 Lua 块起始词结尾且同行未闭合 `end`，自动追加一级缩进。
     */
    fun applyNewlineIndent(text: String, cursor: Int): LuaEditorSnapshot {
        val safeCursor = cursor.coerceIn(0, text.length)
        val lineStart = text.lastIndexOf('\n', (safeCursor - 1).coerceAtLeast(0))
            .let { if (safeCursor == 0 || it < 0) 0 else it + 1 }
        val currentLineBeforeCursor = text.substring(lineStart, safeCursor)
        val leadingWs = currentLineBeforeCursor.takeWhile { it == ' ' || it == '\t' }
        val trimmedCode = stripTrailingLineComment(currentLineBeforeCursor).trim()

        val shouldIncrease = shouldIncreaseIndent(trimmedCode)
        val indent = if (shouldIncrease) leadingWs + INDENT_UNIT else leadingWs
        val inserted = "\n$indent"
        val newText = text.substring(0, safeCursor) + inserted + text.substring(safeCursor)
        return LuaEditorSnapshot(newText, safeCursor + inserted.length)
    }

    /** 在光标处插入两空格缩进。 */
    fun insertTab(text: String, selectionStart: Int, selectionEnd: Int = selectionStart): LuaEditorSnapshot {
        return insertSnippet(text, selectionStart, selectionEnd, INDENT_UNIT, cursorBackOffset = 0)
    }

    /** 在当前选区/光标处插入快捷代码片段并定位光标。 */
    fun insertSnippet(
        text: String,
        selectionStart: Int,
        selectionEnd: Int,
        snippet: String,
        cursorBackOffset: Int = 0,
    ): LuaEditorSnapshot {
        val start = minOf(selectionStart, selectionEnd).coerceIn(0, text.length)
        val end = maxOf(selectionStart, selectionEnd).coerceIn(0, text.length)
        val newText = text.substring(0, start) + snippet + text.substring(end)
        val newCursor = (start + snippet.length - cursorBackOffset).coerceIn(start, start + snippet.length)
        return LuaEditorSnapshot(newText, newCursor)
    }

    private fun shouldIncreaseIndent(trimmedCode: String): Boolean {
        if (trimmedCode.isEmpty()) return false
        if (trimmedCode.endsWith("end") || trimmedCode.endsWith("}")) return false
        if (BLOCK_OPEN_SUFFIXES.any { suffix ->
                if (suffix == "{") {
                    trimmedCode.endsWith("{")
                } else {
                    trimmedCode == suffix || trimmedCode.endsWith(" $suffix") || trimmedCode.endsWith(")$suffix")
                }
            }
        ) {
            return true
        }
        val isFunctionHeader = (trimmedCode.startsWith("function ") ||
            trimmedCode.startsWith("function(") ||
            trimmedCode.startsWith("local function ")) &&
            trimmedCode.endsWith(")")
        return isFunctionHeader
    }

    private fun stripTrailingLineComment(line: String): String {
        var inQuote: Char? = null
        var i = 0
        while (i < line.length) {
            val ch = line[i]
            if (inQuote != null) {
                if (ch == '\\' && i + 1 < line.length) {
                    i += 2
                    continue
                }
                if (ch == inQuote) inQuote = null
                i++
                continue
            }
            if (ch == '"' || ch == '\'') {
                inQuote = ch
                i++
                continue
            }
            if (ch == '-' && i + 1 < line.length && line[i + 1] == '-') {
                return line.substring(0, i)
            }
            i++
        }
        return line
    }
}

/**
 * 有界撤销/重做历史栈（纯 JVM）。
 */
class LuaUndoHistory(
    initialText: String = "",
    initialCursor: Int = initialText.length,
    maxSnapshots: Int = 60,
) {
    private val safeMaxSnapshots: Int = maxSnapshots.coerceAtLeast(1)
    private val stack = mutableListOf(LuaEditorSnapshot(initialText, initialCursor.coerceIn(0, initialText.length)))
    private var cursorIndex = 0

    val current: LuaEditorSnapshot get() = stack[cursorIndex]
    val canUndo: Boolean get() = cursorIndex > 0
    val canRedo: Boolean get() = cursorIndex < stack.lastIndex

    fun push(text: String, cursor: Int) {
        val normalizedCursor = cursor.coerceIn(0, text.length)
        if (stack[cursorIndex].text == text) {
            stack[cursorIndex] = LuaEditorSnapshot(text, normalizedCursor)
            return
        }
        while (stack.lastIndex > cursorIndex) {
            stack.removeAt(stack.lastIndex)
        }
        stack += LuaEditorSnapshot(text, normalizedCursor)
        while (stack.size > safeMaxSnapshots) {
            stack.removeAt(0)
        }
        cursorIndex = stack.lastIndex
    }

    fun undo(): LuaEditorSnapshot? {
        if (!canUndo) return null
        cursorIndex--
        return stack[cursorIndex]
    }

    fun redo(): LuaEditorSnapshot? {
        if (!canRedo) return null
        cursorIndex++
        return stack[cursorIndex]
    }

    fun reset(text: String, cursor: Int = text.length) {
        stack.clear()
        stack += LuaEditorSnapshot(text, cursor.coerceIn(0, text.length))
        cursorIndex = 0
    }
}

/** 内置常用 MoonClicker Lua API 快捷补全栏预设。 */
val LUA_QUICK_SNIPPETS: List<LuaQuickSnippet> = listOf(
    LuaQuickSnippet("vision.find", "vision.find({ image = \"\", threshold = 0.85 })", cursorBackOffset = 22),
    LuaQuickSnippet("vision.wait_stable", "vision.wait_stable({ stable_ms = 300, timeout = 5000 })", cursorBackOffset = 0),
    LuaQuickSnippet("vision.color_ratio", "vision.color_ratio(0xFF0000, 16, 0, 0, 200, 30)", cursorBackOffset = 0),
    LuaQuickSnippet("screen.keep_frame", "screen.keep_frame(true)", cursorBackOffset = 0),
    LuaQuickSnippet("ocr.recognize", "ocr.recognize(0, 0, 300, 32, { preset = \"fast\" })", cursorBackOffset = 0),
    LuaQuickSnippet("color.find", "color.find(0xFFFFFF, \"10|0|0x000000\", 16)", cursorBackOffset = 0),
    LuaQuickSnippet("node.text", "node.text(\"\"):clickable(true):waitFor(5000)", cursorBackOffset = 32),
    LuaQuickSnippet("input.tap", "input.human_tap(540, 960)", cursorBackOffset = 0),
    LuaQuickSnippet("input.pinch", "input.pinch(540, 960, 80, 240, 350)", cursorBackOffset = 0),
    LuaQuickSnippet("sleep", "sleep(500)", cursorBackOffset = 1),
    LuaQuickSnippet("log", "log(\"\")", cursorBackOffset = 2),
    LuaQuickSnippet("data.get", "data.get(\"key\", \"\")", cursorBackOffset = 2),
    LuaQuickSnippet("crypto.sha256", "crypto.sha256(\"\")", cursorBackOffset = 2),
    LuaQuickSnippet("crypto.hmac", "crypto.hmac_sha256(\"key\", \"\")", cursorBackOffset = 2),
    LuaQuickSnippet("ws.connect", "ws.connect(\"ws://127.0.0.1:8080/ws\")", cursorBackOffset = 2),
    LuaQuickSnippet("uci.bestmove", "uci.bestmove(fen, 1000)", cursorBackOffset = 0),
    LuaQuickSnippet("if..end", "if  then\n  \nend", cursorBackOffset = 12),
    LuaQuickSnippet("for..end", "for i = 1, 10 do\n  \nend", cursorBackOffset = 4),
    LuaQuickSnippet("local fn", "local function fn()\n  \nend", cursorBackOffset = 4),
)
