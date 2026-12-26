package com.xaxaxax.moonclicker.script

import java.io.File

/**
 * 静态语法预检错误项（标注精确文件名、1-based 行号与列号）。
 */
data class LuaSyntaxError(
    val fileName: String,
    val line: Int,
    val column: Int,
    val message: String,
) {
    fun format(): String = "$fileName:$line:$column: $message"
}

sealed interface LuaSyntaxResult {
    data object Valid : LuaSyntaxResult
    data class Invalid(val errors: List<LuaSyntaxError>) : LuaSyntaxResult {
        val firstError: LuaSyntaxError get() = errors.first()
        fun formatSummary(): String = errors.joinToString("; ") { it.format() }
    }
}

/**
 * 纯 Kotlin 零依赖 Lua 5.4 静态词法与递归下降语法预检器。
 *
 * 用于脚本 ZIP 导入（[ScriptArchive]）、URL/订阅同步（[ScriptSubscriptionManager]）、
 * 内置代码编辑器保存校验与 MCP `push_and_run_script` 推送前预检，提前拦截缺失 `end`、
 * 未闭合字符串/注释、非法表达式与括号失配等语法错误，并精确标注 `file:line:col`。
 */
object LuaSyntaxChecker {

    private const val MAX_NESTING_DEPTH = 200
    internal const val MAX_SOURCE_CHARS = 8 * 1024 * 1024
    internal const val MAX_LUA_FILE_BYTES = 8L * 1024L * 1024L
    internal const val MAX_DIRECTORY_FILES = 500

    fun checkSource(source: String, fileName: String = Script.MAIN_FILE): LuaSyntaxResult {
        if (source.length > MAX_SOURCE_CHARS) {
            return LuaSyntaxResult.Invalid(
                listOf(LuaSyntaxError(fileName, 1, 1, "Lua 源码体积超过安全上限（${MAX_SOURCE_CHARS} 字符）")),
            )
        }
        val lexer = Lexer(source, fileName)
        val tokens = try {
            lexer.tokenize()
        } catch (e: SyntaxException) {
            return LuaSyntaxResult.Invalid(listOf(e.error))
        }
        return try {
            Parser(tokens, fileName).parseChunk()
            LuaSyntaxResult.Valid
        } catch (e: SyntaxException) {
            LuaSyntaxResult.Invalid(listOf(e.error))
        }
    }

    fun checkFile(file: File, displayName: String = file.name): LuaSyntaxResult {
        if (!file.isFile) {
            return LuaSyntaxResult.Invalid(
                listOf(LuaSyntaxError(displayName, 1, 1, "文件不存在")),
            )
        }
        val size = file.length()
        if (size > MAX_LUA_FILE_BYTES) {
            return LuaSyntaxResult.Invalid(
                listOf(LuaSyntaxError(displayName, 1, 1, "Lua 文件体积超过安全上限（${MAX_LUA_FILE_BYTES} 字节）")),
            )
        }
        val text = runCatching { file.readText(Charsets.UTF_8) }.getOrElse { err ->
            return LuaSyntaxResult.Invalid(
                listOf(LuaSyntaxError(displayName, 1, 1, "读取文件失败: ${err.message ?: err.javaClass.simpleName}")),
            )
        }
        return checkSource(text, displayName)
    }

    /**
     * 递归预检目录下所有 `.lua` 文件（优先检查 `main.lua`，其余按相对路径排序，自动拦截越界符号链接与过量文件）。
     */
    fun checkDirectory(dir: File): LuaSyntaxResult {
        if (!dir.isDirectory) {
            return LuaSyntaxResult.Invalid(
                listOf(LuaSyntaxError(dir.name, 1, 1, "脚本目录不存在")),
            )
        }
        val luaFiles = dir.walkTopDown()
            .filter { it.isFile && it.name.endsWith(".lua", ignoreCase = true) && SafePath.isStrictlyInside(dir, it) }
            .sortedWith(
                compareBy<File> { it.relativeTo(dir).invariantSeparatorsPath != Script.MAIN_FILE }
                    .thenBy { it.relativeTo(dir).invariantSeparatorsPath },
            )
            .take(MAX_DIRECTORY_FILES + 1)
            .toList()

        if (luaFiles.size > MAX_DIRECTORY_FILES) {
            return LuaSyntaxResult.Invalid(
                listOf(LuaSyntaxError(dir.name, 1, 1, "脚本目录内 .lua 文件数量超过安全上限（${MAX_DIRECTORY_FILES} 个）")),
            )
        }

        val errors = mutableListOf<LuaSyntaxError>()
        for (file in luaFiles) {
            val relPath = file.relativeTo(dir).invariantSeparatorsPath
            val res = checkFile(file, relPath)
            if (res is LuaSyntaxResult.Invalid) {
                errors.addAll(res.errors)
            }
        }
        return if (errors.isEmpty()) LuaSyntaxResult.Valid else LuaSyntaxResult.Invalid(errors)
    }

    private class SyntaxException(val error: LuaSyntaxError) : RuntimeException(error.format())

    private enum class TokenKind {
        IDENT, NUMBER, STRING,
        // Keywords
        KW_AND, KW_BREAK, KW_DO, KW_ELSE, KW_ELSEIF, KW_END, KW_FALSE, KW_FOR,
        KW_FUNCTION, KW_GOTO, KW_IF, KW_IN, KW_LOCAL, KW_NIL, KW_NOT, KW_OR,
        KW_REPEAT, KW_RETURN, KW_THEN, KW_TRUE, KW_UNTIL, KW_WHILE,
        // Multi-char operators
        CONCAT, VARARG, EQ, NE, LE, GE, IDIV, SHL, SHR, DOUBLE_COLON,
        // Single-char punctuation/operators
        PLUS, MINUS, STAR, SLASH, PERCENT, CARET, HASH, AMP, TILDE, PIPE,
        LT, GT, ASSIGN, LPAREN, RPAREN, LBRACE, RBRACE, LBRACKET, RBRACKET,
        SEMI, COLON, COMMA, DOT,
        EOF,
    }

    private data class Token(
        val kind: TokenKind,
        val text: String,
        val line: Int,
        val col: Int,
    )

    private val KEYWORDS = mapOf(
        "and" to TokenKind.KW_AND,
        "break" to TokenKind.KW_BREAK,
        "do" to TokenKind.KW_DO,
        "else" to TokenKind.KW_ELSE,
        "elseif" to TokenKind.KW_ELSEIF,
        "end" to TokenKind.KW_END,
        "false" to TokenKind.KW_FALSE,
        "for" to TokenKind.KW_FOR,
        "function" to TokenKind.KW_FUNCTION,
        "goto" to TokenKind.KW_GOTO,
        "if" to TokenKind.KW_IF,
        "in" to TokenKind.KW_IN,
        "local" to TokenKind.KW_LOCAL,
        "nil" to TokenKind.KW_NIL,
        "not" to TokenKind.KW_NOT,
        "or" to TokenKind.KW_OR,
        "repeat" to TokenKind.KW_REPEAT,
        "return" to TokenKind.KW_RETURN,
        "then" to TokenKind.KW_THEN,
        "true" to TokenKind.KW_TRUE,
        "until" to TokenKind.KW_UNTIL,
        "while" to TokenKind.KW_WHILE,
    )

    private class Lexer(raw: String, private val fileName: String) {
        private val src: String = if (raw.startsWith("\uFEFF")) raw.substring(1) else raw
        private val len: Int = src.length
        private var pos: Int = 0
        private var line: Int = 1
        private var col: Int = 1

        private fun fail(msg: String, errLine: Int = line, errCol: Int = col): Nothing =
            throw SyntaxException(LuaSyntaxError(fileName, errLine, errCol, msg))

        private fun peek(offset: Int = 0): Char = if (pos + offset < len) src[pos + offset] else '\u0000'

        private fun advance(): Char {
            val c = src[pos++]
            if (c == '\n') {
                line++
                col = 1
            } else {
                col++
            }
            return c
        }

        fun tokenize(): List<Token> {
            val out = ArrayList<Token>()
            // Optional shebang on line 1
            if (pos == 0 && peek() == '#') {
                while (pos < len && peek() != '\n') advance()
            }

            while (pos < len) {
                val c = peek()
                when {
                    c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '\u000C' || c == '\u000B' -> advance()
                    c == '-' && peek(1) == '-' -> skipComment()
                    c == '\'' || c == '"' -> out.add(readShortString())
                    c == '[' && (peek(1) == '[' || peek(1) == '=') -> out.add(readLongString())
                    c.isDigit() || (c == '.' && peek(1).isDigit()) -> out.add(readNumber())
                    isIdentStart(c) -> out.add(readIdentOrKeyword())
                    else -> out.add(readOperatorOrPunct())
                }
            }
            out.add(Token(TokenKind.EOF, "<eof>", line, col))
            return out
        }

        private fun isIdentStart(c: Char): Boolean = c == '_' || c.isLetter()
        private fun isIdentPart(c: Char): Boolean = c == '_' || c.isLetterOrDigit()

        private fun skipComment() {
            val startLine = line
            val startCol = col
            advance() // '-'
            advance() // '-'
            if (peek() == '[') {
                val eqCount = matchLongBracketOpen()
                if (eqCount >= 0) {
                    readLongBracketBody(eqCount, startLine, startCol, "未闭合的长注释")
                    return
                }
            }
            while (pos < len && peek() != '\n') advance()
        }

        /** 若当前位于 `[===[` 返回等号数，否则返回 -1（不消耗字符）。 */
        private fun matchLongBracketOpen(): Int {
            if (peek() != '[') return -1
            var off = 1
            while (peek(off) == '=') off++
            return if (peek(off) == '[') off - 1 else -1
        }

        private fun readLongBracketBody(eqCount: Int, startLine: Int, startCol: Int, errMsg: String): String {
            // Consume opening [===...[
            repeat(eqCount + 2) { advance() }
            val sb = StringBuilder()
            while (pos < len) {
                if (peek() == ']') {
                    var matched = true
                    for (k in 1..eqCount) {
                        if (peek(k) != '=') {
                            matched = false
                            break
                        }
                    }
                    if (matched && peek(eqCount + 1) == ']') {
                        repeat(eqCount + 2) { advance() }
                        return sb.toString()
                    }
                }
                sb.append(advance())
            }
            fail(errMsg, startLine, startCol)
        }

        private fun readLongString(): Token {
            val startLine = line
            val startCol = col
            val eqCount = matchLongBracketOpen()
            if (eqCount < 0) {
                advance()
                return Token(TokenKind.LBRACKET, "[", startLine, startCol)
            }
            val text = readLongBracketBody(eqCount, startLine, startCol, "未闭合的长字符串")
            return Token(TokenKind.STRING, text, startLine, startCol)
        }

        private fun readShortString(): Token {
            val startLine = line
            val startCol = col
            val quote = advance()
            val sb = StringBuilder()
            while (pos < len) {
                val c = peek()
                if (c == quote) {
                    advance()
                    return Token(TokenKind.STRING, sb.toString(), startLine, startCol)
                }
                if (c == '\n' || c == '\r') {
                    fail("未闭合的字符串字面量", startLine, startCol)
                }
                if (c == '\\') {
                    advance()
                    if (pos >= len) fail("未闭合的字符串转义序列", startLine, startCol)
                    val esc = advance()
                    when (esc) {
                        'z' -> {
                            while (pos < len && (peek() == ' ' || peek() == '\t' || peek() == '\r' || peek() == '\n')) {
                                advance()
                            }
                        }
                        'x' -> {
                            if (!isHexDigit(peek()) || !isHexDigit(peek(1))) {
                                fail("非法十六进制转义 \\x")
                            }
                            advance(); advance()
                        }
                        'u' -> {
                            if (peek() != '{') fail("非法 Unicode 转义，缺少 '{'")
                            advance()
                            var digits = 0
                            while (pos < len && isHexDigit(peek())) {
                                advance()
                                digits++
                            }
                            if (digits == 0 || peek() != '}') fail("非法 Unicode 转义 \\u{...}")
                            advance()
                        }
                        '\r' -> if (peek() == '\n') advance()
                        else -> {
                            // Standard single-char or decimal escape; advance already consumed esc
                        }
                    }
                    sb.append(esc)
                } else {
                    sb.append(advance())
                }
            }
            fail("未闭合的字符串字面量", startLine, startCol)
        }

        private fun isHexDigit(c: Char): Boolean =
            c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

        private fun readNumber(): Token {
            val startLine = line
            val startCol = col
            val startPos = pos
            if (peek() == '0' && (peek(1) == 'x' || peek(1) == 'X')) {
                advance(); advance()
                var digits = 0
                while (isHexDigit(peek())) { advance(); digits++ }
                if (peek() == '.') {
                    advance()
                    while (isHexDigit(peek())) { advance(); digits++ }
                }
                if (digits == 0) fail("非法十六进制数字字面量", startLine, startCol)
                if (peek() == 'p' || peek() == 'P') {
                    advance()
                    if (peek() == '+' || peek() == '-') advance()
                    if (!peek().isDigit()) fail("非法十六进制指数格式", startLine, startCol)
                    while (peek().isDigit()) advance()
                }
            } else {
                while (peek().isDigit()) advance()
                if (peek() == '.') {
                    advance()
                    while (peek().isDigit()) advance()
                }
                if (peek() == 'e' || peek() == 'E') {
                    advance()
                    if (peek() == '+' || peek() == '-') advance()
                    if (!peek().isDigit()) fail("非法科学计数法指数格式", startLine, startCol)
                    while (peek().isDigit()) advance()
                }
            }
            if (isIdentStart(peek())) {
                fail("数字字面量后存在非法字符 '${peek()}'", line, col)
            }
            return Token(TokenKind.NUMBER, src.substring(startPos, pos), startLine, startCol)
        }

        private fun readIdentOrKeyword(): Token {
            val startLine = line
            val startCol = col
            val startPos = pos
            while (pos < len && isIdentPart(peek())) advance()
            val word = src.substring(startPos, pos)
            val kind = KEYWORDS[word] ?: TokenKind.IDENT
            return Token(kind, word, startLine, startCol)
        }

        private fun readOperatorOrPunct(): Token {
            val startLine = line
            val startCol = col
            val c = advance()
            return when (c) {
                '+' -> Token(TokenKind.PLUS, "+", startLine, startCol)
                '-' -> Token(TokenKind.MINUS, "-", startLine, startCol)
                '*' -> Token(TokenKind.STAR, "*", startLine, startCol)
                '%' -> Token(TokenKind.PERCENT, "%", startLine, startCol)
                '^' -> Token(TokenKind.CARET, "^", startLine, startCol)
                '#' -> Token(TokenKind.HASH, "#", startLine, startCol)
                '&' -> Token(TokenKind.AMP, "&", startLine, startCol)
                '|' -> Token(TokenKind.PIPE, "|", startLine, startCol)
                '(' -> Token(TokenKind.LPAREN, "(", startLine, startCol)
                ')' -> Token(TokenKind.RPAREN, ")", startLine, startCol)
                '{' -> Token(TokenKind.LBRACE, "{", startLine, startCol)
                '}' -> Token(TokenKind.RBRACE, "}", startLine, startCol)
                '[' -> Token(TokenKind.LBRACKET, "[", startLine, startCol)
                ']' -> Token(TokenKind.RBRACKET, "]", startLine, startCol)
                ';' -> Token(TokenKind.SEMI, ";", startLine, startCol)
                ',' -> Token(TokenKind.COMMA, ",", startLine, startCol)
                '/' -> if (peek() == '/') { advance(); Token(TokenKind.IDIV, "//", startLine, startCol) }
                else Token(TokenKind.SLASH, "/", startLine, startCol)
                '=' -> if (peek() == '=') { advance(); Token(TokenKind.EQ, "==", startLine, startCol) }
                else Token(TokenKind.ASSIGN, "=", startLine, startCol)
                '~' -> if (peek() == '=') { advance(); Token(TokenKind.NE, "~=", startLine, startCol) }
                else Token(TokenKind.TILDE, "~", startLine, startCol)
                '<' -> when (peek()) {
                    '=' -> { advance(); Token(TokenKind.LE, "<=", startLine, startCol) }
                    '<' -> { advance(); Token(TokenKind.SHL, "<<", startLine, startCol) }
                    else -> Token(TokenKind.LT, "<", startLine, startCol)
                }
                '>' -> when (peek()) {
                    '=' -> { advance(); Token(TokenKind.GE, ">=", startLine, startCol) }
                    '>' -> { advance(); Token(TokenKind.SHR, ">>", startLine, startCol) }
                    else -> Token(TokenKind.GT, ">", startLine, startCol)
                }
                ':' -> if (peek() == ':') { advance(); Token(TokenKind.DOUBLE_COLON, "::", startLine, startCol) }
                else Token(TokenKind.COLON, ":", startLine, startCol)
                '.' -> when {
                    peek() == '.' && peek(1) == '.' -> { advance(); advance(); Token(TokenKind.VARARG, "...", startLine, startCol) }
                    peek() == '.' -> { advance(); Token(TokenKind.CONCAT, "..", startLine, startCol) }
                    else -> Token(TokenKind.DOT, ".", startLine, startCol)
                }
                else -> fail("非法字符 '$c'", startLine, startCol)
            }
        }
    }

    private enum class PrefixKind { VAR, CALL, EXPR }

    private class Parser(private val tokens: List<Token>, private val fileName: String) {
        private var idx = 0
        private var depth = 0

        private fun cur(): Token = tokens[idx]
        private fun peek(offset: Int = 1): Token = tokens[(idx + offset).coerceAtMost(tokens.lastIndex)]
        private fun advance(): Token = tokens[idx++]

        private fun fail(msg: String, tok: Token = cur()): Nothing =
            throw SyntaxException(LuaSyntaxError(fileName, tok.line, tok.col, msg))

        private fun expect(kind: TokenKind, label: String): Token {
            val tok = cur()
            if (tok.kind != kind) {
                fail("期望 $label，但遇到 '${tok.text}'", tok)
            }
            return advance()
        }

        private fun match(kind: TokenKind): Boolean {
            if (cur().kind == kind) {
                advance()
                return true
            }
            return false
        }

        private inline fun <T> withDepth(block: () -> T): T {
            if (++depth > MAX_NESTING_DEPTH) {
                fail("语法嵌套层级过深（超过 $MAX_NESTING_DEPTH 层）")
            }
            return try {
                block()
            } finally {
                depth--
            }
        }

        fun parseChunk() {
            parseBlock()
            if (cur().kind != TokenKind.EOF) {
                fail("意外的符号 '${cur().text}'，期望文件结束")
            }
        }

        private fun isBlockFollow(kind: TokenKind): Boolean = when (kind) {
            TokenKind.KW_ELSE, TokenKind.KW_ELSEIF, TokenKind.KW_END, TokenKind.KW_UNTIL, TokenKind.EOF -> true
            else -> false
        }

        private fun parseBlock() = withDepth {
            while (!isBlockFollow(cur().kind)) {
                if (cur().kind == TokenKind.KW_RETURN) {
                    parseReturnStat()
                    break
                }
                parseStat()
            }
        }

        private fun parseReturnStat() {
            advance() // 'return'
            if (!isBlockFollow(cur().kind) && cur().kind != TokenKind.SEMI) {
                parseExpList()
            }
            match(TokenKind.SEMI)
        }

        private fun parseStat() {
            when (cur().kind) {
                TokenKind.SEMI -> advance()
                TokenKind.DOUBLE_COLON -> {
                    advance()
                    expect(TokenKind.IDENT, "标签名")
                    expect(TokenKind.DOUBLE_COLON, "'::'")
                }
                TokenKind.KW_BREAK -> advance()
                TokenKind.KW_GOTO -> {
                    advance()
                    expect(TokenKind.IDENT, "跳转标签名")
                }
                TokenKind.KW_DO -> {
                    val startTok = advance()
                    parseBlock()
                    if (!match(TokenKind.KW_END)) {
                        fail("缺少与第 ${startTok.line} 行 'do' 匹配的 'end'")
                    }
                }
                TokenKind.KW_WHILE -> {
                    val startTok = advance()
                    parseExp()
                    expect(TokenKind.KW_DO, "'do'")
                    parseBlock()
                    if (!match(TokenKind.KW_END)) {
                        fail("缺少与第 ${startTok.line} 行 'while' 匹配的 'end'")
                    }
                }
                TokenKind.KW_REPEAT -> {
                    val startTok = advance()
                    parseBlock()
                    if (!match(TokenKind.KW_UNTIL)) {
                        fail("缺少与第 ${startTok.line} 行 'repeat' 匹配的 'until'")
                    }
                    parseExp()
                }
                TokenKind.KW_IF -> parseIfStat()
                TokenKind.KW_FOR -> parseForStat()
                TokenKind.KW_FUNCTION -> parseFuncStat()
                TokenKind.KW_LOCAL -> parseLocalStat()
                else -> parseExprOrAssignStat()
            }
        }

        private fun parseIfStat() {
            val startTok = advance() // 'if'
            parseExp()
            expect(TokenKind.KW_THEN, "'then'")
            parseBlock()
            while (match(TokenKind.KW_ELSEIF)) {
                parseExp()
                expect(TokenKind.KW_THEN, "'then'")
                parseBlock()
            }
            if (match(TokenKind.KW_ELSE)) {
                parseBlock()
            }
            if (!match(TokenKind.KW_END)) {
                fail("缺少与第 ${startTok.line} 行 'if' 匹配的 'end'")
            }
        }

        private fun parseForStat() {
            val startTok = advance() // 'for'
            expect(TokenKind.IDENT, "循环变量名")
            if (match(TokenKind.ASSIGN)) {
                // Numeric for: for Name = exp, exp [, exp] do block end
                parseExp()
                expect(TokenKind.COMMA, "','")
                parseExp()
                if (match(TokenKind.COMMA)) parseExp()
            } else {
                // Generic for: for namelist in explist do block end
                while (match(TokenKind.COMMA)) {
                    expect(TokenKind.IDENT, "循环变量名")
                }
                expect(TokenKind.KW_IN, "'in'")
                parseExpList()
            }
            expect(TokenKind.KW_DO, "'do'")
            parseBlock()
            if (!match(TokenKind.KW_END)) {
                fail("缺少与第 ${startTok.line} 行 'for' 匹配的 'end'")
            }
        }

        private fun parseFuncStat() {
            val startTok = advance() // 'function'
            expect(TokenKind.IDENT, "函数名")
            while (match(TokenKind.DOT)) {
                expect(TokenKind.IDENT, "字段名")
            }
            if (match(TokenKind.COLON)) {
                expect(TokenKind.IDENT, "方法名")
            }
            parseFuncBody(startTok.line)
        }

        private fun parseLocalStat() {
            val startTok = advance() // 'local'
            if (match(TokenKind.KW_FUNCTION)) {
                expect(TokenKind.IDENT, "局部函数名")
                parseFuncBody(startTok.line)
                return
            }
            parseLocalNameWithAttr()
            while (match(TokenKind.COMMA)) {
                parseLocalNameWithAttr()
            }
            if (match(TokenKind.ASSIGN)) {
                parseExpList()
            }
        }

        private fun parseLocalNameWithAttr() {
            expect(TokenKind.IDENT, "局部变量名")
            if (match(TokenKind.LT)) {
                val attr = expect(TokenKind.IDENT, "变量属性（const/close）")
                if (attr.text != "const" && attr.text != "close") {
                    fail("未知的 Lua 5.4 变量属性 '<${attr.text}>'", attr)
                }
                expect(TokenKind.GT, "'>'")
            }
        }

        private fun parseFuncBody(startLine: Int) {
            expect(TokenKind.LPAREN, "'('")
            if (cur().kind != TokenKind.RPAREN) {
                if (!match(TokenKind.VARARG)) {
                    expect(TokenKind.IDENT, "参数名或 '...'")
                    while (match(TokenKind.COMMA)) {
                        if (match(TokenKind.VARARG)) break
                        expect(TokenKind.IDENT, "参数名或 '...'")
                    }
                }
            }
            expect(TokenKind.RPAREN, "')'")
            parseBlock()
            if (!match(TokenKind.KW_END)) {
                fail("缺少与第 $startLine 行 'function' 匹配的 'end'")
            }
        }

        private fun parseExprOrAssignStat() {
            val startTok = cur()
            val kind = parseSuffixedExp()
            if (kind == PrefixKind.CALL) {
                return
            }
            if (kind == PrefixKind.VAR && (cur().kind == TokenKind.ASSIGN || cur().kind == TokenKind.COMMA)) {
                while (match(TokenKind.COMMA)) {
                    val varTok = cur()
                    val nextKind = parseSuffixedExp()
                    if (nextKind != PrefixKind.VAR) {
                        fail("赋值目标必须是变量或表字段", varTok)
                    }
                }
                expect(TokenKind.ASSIGN, "'='")
                parseExpList()
                return
            }
            fail("不完整的语句，期望赋值 '=' 或函数调用", startTok)
        }

        private fun parseExpList() {
            parseExp()
            while (match(TokenKind.COMMA)) {
                parseExp()
            }
        }

        private fun parseExp() = withDepth { parseSubExp(0) }

        private fun unaryPriority(kind: TokenKind): Int = when (kind) {
            TokenKind.KW_NOT, TokenKind.HASH, TokenKind.MINUS, TokenKind.TILDE -> 12
            else -> 0
        }

        /** 返回二元运算符的 (左优先级, 右优先级)；非二元运算符返回 null。 */
        private fun binaryPriority(kind: TokenKind): Pair<Int, Int>? = when (kind) {
            TokenKind.KW_OR -> 1 to 1
            TokenKind.KW_AND -> 2 to 2
            TokenKind.LT, TokenKind.GT, TokenKind.LE, TokenKind.GE, TokenKind.NE, TokenKind.EQ -> 3 to 3
            TokenKind.PIPE -> 4 to 4
            TokenKind.TILDE -> 5 to 5
            TokenKind.AMP -> 6 to 6
            TokenKind.SHL, TokenKind.SHR -> 7 to 7
            TokenKind.CONCAT -> 9 to 8 // right-associative
            TokenKind.PLUS, TokenKind.MINUS -> 10 to 10
            TokenKind.STAR, TokenKind.PERCENT, TokenKind.SLASH, TokenKind.IDIV -> 11 to 11
            TokenKind.CARET -> 14 to 13 // right-associative
            else -> null
        }

        private fun parseSubExp(minPriority: Int) {
            val uPri = unaryPriority(cur().kind)
            if (uPri > 0) {
                advance()
                parseSubExp(uPri)
            } else {
                parseSimpleExp()
            }

            while (true) {
                val pri = binaryPriority(cur().kind) ?: break
                if (pri.first <= minPriority) break
                advance()
                parseSubExp(pri.second)
            }
        }

        private fun parseSimpleExp() {
            when (cur().kind) {
                TokenKind.NUMBER, TokenKind.STRING, TokenKind.KW_NIL,
                TokenKind.KW_TRUE, TokenKind.KW_FALSE, TokenKind.VARARG,
                -> advance()
                TokenKind.LBRACE -> parseTableConstructor()
                TokenKind.KW_FUNCTION -> {
                    val startTok = advance()
                    parseFuncBody(startTok.line)
                }
                else -> parseSuffixedExp()
            }
        }

        private fun parseSuffixedExp(): PrefixKind {
            var kind: PrefixKind = when (cur().kind) {
                TokenKind.IDENT -> {
                    advance()
                    PrefixKind.VAR
                }
                TokenKind.LPAREN -> {
                    val startTok = advance()
                    parseExp()
                    if (!match(TokenKind.RPAREN)) {
                        fail("缺少与第 ${startTok.line} 行 '(' 匹配的 ')'")
                    }
                    PrefixKind.EXPR
                }
                else -> fail("期望表达式，但遇到 '${cur().text}'")
            }

            while (true) {
                when (cur().kind) {
                    TokenKind.DOT -> {
                        advance()
                        expect(TokenKind.IDENT, "字段名")
                        kind = PrefixKind.VAR
                    }
                    TokenKind.LBRACKET -> {
                        val startTok = advance()
                        parseExp()
                        if (!match(TokenKind.RBRACKET)) {
                            fail("缺少与第 ${startTok.line} 行 '[' 匹配的 ']'")
                        }
                        kind = PrefixKind.VAR
                    }
                    TokenKind.COLON -> {
                        advance()
                        expect(TokenKind.IDENT, "方法名")
                        parseFuncArgs()
                        kind = PrefixKind.CALL
                    }
                    TokenKind.LPAREN, TokenKind.LBRACE, TokenKind.STRING -> {
                        parseFuncArgs()
                        kind = PrefixKind.CALL
                    }
                    else -> break
                }
            }
            return kind
        }

        private fun parseFuncArgs() {
            when (cur().kind) {
                TokenKind.LPAREN -> {
                    val startTok = advance()
                    if (cur().kind != TokenKind.RPAREN) {
                        parseExpList()
                    }
                    if (!match(TokenKind.RPAREN)) {
                        fail("缺少与第 ${startTok.line} 行 '(' 匹配的 ')'")
                    }
                }
                TokenKind.LBRACE -> parseTableConstructor()
                TokenKind.STRING -> advance()
                else -> fail("期望函数调用参数")
            }
        }

        private fun parseTableConstructor() = withDepth {
            val startTok = expect(TokenKind.LBRACE, "'{'")
            while (cur().kind != TokenKind.RBRACE) {
                if (cur().kind == TokenKind.EOF) {
                    fail("缺少与第 ${startTok.line} 行 '{' 匹配的 '}'")
                }
                when {
                    cur().kind == TokenKind.LBRACKET -> {
                        val bracketTok = advance()
                        parseExp()
                        if (!match(TokenKind.RBRACKET)) {
                            fail("缺少与第 ${bracketTok.line} 行 '[' 匹配的 ']'")
                        }
                        expect(TokenKind.ASSIGN, "'='")
                        parseExp()
                    }
                    cur().kind == TokenKind.IDENT && peek().kind == TokenKind.ASSIGN -> {
                        advance()
                        advance()
                        parseExp()
                    }
                    else -> parseExp()
                }
                if (!match(TokenKind.COMMA) && !match(TokenKind.SEMI)) {
                    break
                }
            }
            if (!match(TokenKind.RBRACE)) {
                fail("缺少与第 ${startTok.line} 行 '{' 匹配的 '}'")
            }
        }
    }
}
