package com.xaxaxax.moonclicker.script

/** 脚本可视化变量规则类型。 */
enum class VarRuleType(val token: String, val displayName: String) {
    NUMBER("number", "数值"),
    BOOLEAN("boolean", "开关"),
    STRING("string", "文本"),
    SELECT("select", "选项");

    companion object {
        fun fromToken(token: String): VarRuleType = when (token.trim().lowercase()) {
            "number", "slider", "int", "float" -> NUMBER
            "boolean", "bool", "switch", "toggle" -> BOOLEAN
            "select", "dropdown", "choice" -> SELECT
            "string", "text" -> STRING
            else -> entries.firstOrNull { it.token.equals(token, ignoreCase = true) } ?: STRING
        }
    }
}

/**
 * 脚本顶层可编辑变量及其校验规则。
 *
 * 支持在 `main.lua` 中以如下注释声明规则，也支持自动识别未加注释的简单 `local name = value`：
 * ```lua
 * -- @var move_time number min=100 max=5000 step=100 label="思考时间(ms)"
 * local move_time = 1000
 * -- @var side select options="auto,red,black" label="执子阵营"
 * local side = "auto"
 * ```
 */
data class ScriptVariable(
    val name: String,
    val type: VarRuleType,
    val value: String,
    val label: String = "",
    val min: Double? = null,
    val max: Double? = null,
    val step: Double? = null,
    val options: List<String> = emptyList(),
    val hasRuleComment: Boolean = true,
)

object ScriptVariableRule {

    private val IDENT_REGEX = Regex("""^[A-Za-z_][A-Za-z0-9_]*$""")
    private val LUA_KEYWORDS = setOf(
        "and", "break", "do", "else", "elseif", "end", "false", "for",
        "function", "goto", "if", "in", "local", "nil", "not", "or",
        "repeat", "return", "then", "true", "until", "while",
    )
    private val RULE_COMMENT_REGEX = Regex("""^\s*--\s*@var\s+([A-Za-z_][A-Za-z0-9_]*)\s+([A-Za-z]+)(.*)$""")
    private val ASSIGN_REGEX = Regex("""^(\s*(?:local\s+)?)([A-Za-z_][A-Za-z0-9_]*)(\s*=\s*)(.+?)(\s*(?:--.*)?)$""")
    private val ATTR_REGEX = Regex("""([A-Za-z_][A-Za-z0-9_]*)=(?:"([^"]*)"|(\S+))""")
    private const val AUTO_DETECT_SCAN_LINES = 80

    fun parse(source: String): List<ScriptVariable> {
        val lines = source.lines()
        val result = ArrayList<ScriptVariable>()
        val seen = HashSet<String>()

        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val ruleMatch = RULE_COMMENT_REGEX.matchEntire(line)
            if (ruleMatch != null) {
                val name = ruleMatch.groupValues[1]
                val type = VarRuleType.fromToken(ruleMatch.groupValues[2])
                val attrs = parseAttrs(ruleMatch.groupValues[3])
                val nextLine = lines.getOrNull(i + 1)
                val assignMatch = nextLine?.let { ASSIGN_REGEX.matchEntire(it) }
                if (assignMatch != null && assignMatch.groupValues[2] == name) {
                    val rawVal = assignMatch.groupValues[4].trim()
                    val cleanVal = unquoteLuaValue(rawVal, type)
                    if (seen.add(name)) {
                        result.add(
                            ScriptVariable(
                                name = name,
                                type = type,
                                value = cleanVal,
                                label = attrs["label"].orEmpty(),
                                min = attrs["min"]?.toDoubleOrNull()?.takeIf { it.isFinite() },
                                max = attrs["max"]?.toDoubleOrNull()?.takeIf { it.isFinite() },
                                step = attrs["step"]?.toDoubleOrNull()?.takeIf { it.isFinite() },
                                options = attrs["options"]
                                    ?.split(",")
                                    ?.map { it.trim() }
                                    ?.filter { it.isNotEmpty() }
                                    .orEmpty(),
                                hasRuleComment = true,
                            )
                        )
                    }
                    i += 2
                    continue
                }
            }

            // 未标注 @var 的简单顶层变量（仅扫描前 80 行，避免误改函数体内的局部变量）
            if (i < AUTO_DETECT_SCAN_LINES && !line.startsWith(" ") && !line.startsWith("\t")) {
                val assignMatch = ASSIGN_REGEX.matchEntire(line)
                if (assignMatch != null) {
                    val name = assignMatch.groupValues[2]
                    val rawVal = assignMatch.groupValues[4].trim()
                    val inferred = inferSimpleLiteral(rawVal)
                    if (inferred != null && name !in LUA_KEYWORDS && seen.add(name)) {
                        result.add(
                            ScriptVariable(
                                name = name,
                                type = inferred.first,
                                value = inferred.second,
                                hasRuleComment = false,
                            )
                        )
                    }
                }
            }
            i++
        }

        // M3-13: 额外解析 `ui.form({ ... })` / `ui.config({ ... })` 动态表单声明（不覆盖已有 @var 项）
        for (formVar in parseUiForm(source)) {
            if (seen.add(formVar.name)) {
                result.add(formVar)
            }
        }
        return result
    }

    /**
     * 解析 Lua 源码中 `ui.form({ ... })` 或 `ui.config({ ... })` 声明的动态表单控件。
     */
    fun parseUiForm(source: String): List<ScriptVariable> {
        val out = ArrayList<ScriptVariable>()
        val seen = HashSet<String>()
        val formCallRegex = Regex("""\bui\.(?:form|config)\s*\(\s*\{""")
        for (match in formCallRegex.findAll(source)) {
            val openBrace = match.range.last
            val closeBrace = findMatchingBrace(source, openBrace) ?: continue
            val body = source.substring(openBrace + 1, closeBrace)
            var cursor = 0
            while (cursor < body.length) {
                val itemStart = body.indexOf('{', cursor)
                if (itemStart < 0) break
                val itemEnd = findMatchingBrace(body, itemStart) ?: break
                val itemBody = body.substring(itemStart + 1, itemEnd)
                cursor = itemEnd + 1
                parseUiFormEntry(itemBody)?.let { v ->
                    if (seen.add(v.name)) out.add(v)
                }
            }
        }
        return out
    }

    private fun findMatchingBrace(text: String, openIndex: Int): Int? {
        var depth = 0
        var inQuote: Char? = null
        var escaped = false
        for (idx in openIndex until text.length) {
            val ch = text[idx]
            if (inQuote != null) {
                if (escaped) {
                    escaped = false
                } else if (ch == '\\') {
                    escaped = true
                } else if (ch == inQuote) {
                    inQuote = null
                }
                continue
            }
            when (ch) {
                '"', '\'' -> inQuote = ch
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return idx
                }
            }
        }
        return null
    }

    private fun parseUiFormEntry(entryBody: String): ScriptVariable? {
        val name = extractQuotedField(entryBody, "name")
            ?: extractQuotedField(entryBody, "key")
            ?: return null
        if (!IDENT_REGEX.matches(name) || name in LUA_KEYWORDS) return null
        val typeToken = extractQuotedField(entryBody, "type") ?: "string"
        val type = VarRuleType.fromToken(typeToken)
        val label = extractQuotedField(entryBody, "label").orEmpty()
        val min = extractNumberField(entryBody, "min")
        val max = extractNumberField(entryBody, "max")
        val step = extractNumberField(entryBody, "step")
        val options = extractOptionsList(entryBody)
        val rawDefault = extractDefaultField(entryBody)
        val value = when (type) {
            VarRuleType.BOOLEAN -> if (rawDefault.equals("true", ignoreCase = true)) "true" else "false"
            VarRuleType.NUMBER -> rawDefault.toDoubleOrNull()?.takeIf { it.isFinite() }?.let { formatNumber(it) }
                ?: (min?.let { formatNumber(it) } ?: "0")
            VarRuleType.SELECT -> {
                val unquoted = unquoteLuaValue(rawDefault, VarRuleType.SELECT)
                if (unquoted.isNotEmpty()) unquoted else options.firstOrNull().orEmpty()
            }
            VarRuleType.STRING -> unquoteLuaValue(rawDefault, VarRuleType.STRING)
        }
        return ScriptVariable(
            name = name,
            type = type,
            value = value,
            label = label,
            min = min,
            max = max,
            step = step,
            options = options,
            hasRuleComment = false,
        )
    }

    private fun extractQuotedField(text: String, key: String): String? {
        val r = Regex("""\b$key\s*=\s*(?:"([^"]*)"|'([^']*)')""")
        val m = r.find(text) ?: return null
        return m.groupValues[1].ifEmpty { m.groupValues[2] }
    }

    private fun extractNumberField(text: String, key: String): Double? {
        val r = Regex("""\b$key\s*=\s*(-?\d+(?:\.\d+)?)""")
        return r.find(text)?.groupValues?.get(1)?.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    private fun extractDefaultField(text: String): String {
        val r = Regex("""\bdefault\s*=\s*("[^"]*"|'[^']*'|true|false|-?\d+(?:\.\d+)?)""")
        return r.find(text)?.groupValues?.get(1)?.trim().orEmpty()
    }

    private fun extractOptionsList(text: String): List<String> {
        val r = Regex("""\boptions\s*=\s*\{([^}]*)\}""")
        val inner = r.find(text)?.groupValues?.get(1) ?: return emptyList()
        val itemRegex = Regex(""""([^"]*)"|'([^']*)'""")
        return itemRegex.findAll(inner)
            .map { m -> m.groupValues[1].ifEmpty { m.groupValues[2] }.trim() }
            .filter { it.isNotEmpty() }
            .toList()
    }

    /** 校验变量名与值是否满足规则，合法返回 null，不合法返回中文错误提示。 */
    fun validate(v: ScriptVariable): String? {
        if (!IDENT_REGEX.matches(v.name)) {
            return "变量名「${v.name}」不合法，仅允许字母、数字和下划线且不能以数字开头"
        }
        if (v.name in LUA_KEYWORDS) {
            return "变量名「${v.name}」是 Lua 保留关键字，不能作为变量名"
        }
        return when (v.type) {
            VarRuleType.NUMBER -> {
                val num = v.value.toDoubleOrNull()
                    ?: return "变量「${v.name}」必须为有效数字"
                if (!num.isFinite()) {
                    return "变量「${v.name}」必须为有限数字（不支持 NaN 或 Infinity）"
                }
                if (v.min != null && v.min.isFinite() && num < v.min) {
                    return "变量「${v.name}」不能小于 ${formatNumber(v.min)}"
                }
                if (v.max != null && v.max.isFinite() && num > v.max) {
                    return "变量「${v.name}」不能大于 ${formatNumber(v.max)}"
                }
                null
            }
            VarRuleType.BOOLEAN -> {
                if (v.value != "true" && v.value != "false") {
                    "变量「${v.name}」只能是 true 或 false"
                } else null
            }
            VarRuleType.SELECT -> {
                if (v.options.isNotEmpty() && v.value !in v.options) {
                    "变量「${v.name}」的值必须是可选项之一：${v.options.joinToString("/")}"
                } else null
            }
            VarRuleType.STRING -> null
        }
    }

    /** 从 Lua 源码中删除指定名称的顶层变量（含对应的 `-- @var` 规则注释）。 */
    fun remove(source: String, name: String): String =
        apply(source, emptyList(), setOf(name))

    /**
     * 将修改后的变量列表写回 Lua 源码：
     * - 已有变量原地更新其赋值行与 `-- @var` 规则注释；
     * - 在 [removedNames] 中且未出现在 [variables] 中的变量将连同规则注释一并移除；
     * - 新增变量自动插入到脚本顶部（跳过开头的连续注释行）。
     */
    fun apply(
        source: String,
        variables: List<ScriptVariable>,
        removedNames: Set<String> = emptySet(),
    ): String {
        val lines = source.lines().toMutableList()
        val byName = variables.associateBy { it.name }
        val updatedNames = HashSet<String>()

        var i = 0
        var scannedOriginalLines = 0
        while (i < lines.size) {
            val line = lines[i]
            val ruleMatch = RULE_COMMENT_REGEX.matchEntire(line)
            if (ruleMatch != null) {
                val name = ruleMatch.groupValues[1]
                val nextLine = lines.getOrNull(i + 1)
                val assignMatch = nextLine?.let { ASSIGN_REGEX.matchEntire(it) }
                if (assignMatch != null && assignMatch.groupValues[2] == name) {
                    val v = byName[name]
                    if (v != null) {
                        lines[i] = formatRuleComment(v)
                        lines[i + 1] = "${assignMatch.groupValues[1]}${v.name}${assignMatch.groupValues[3]}${formatLuaLiteral(v)}${assignMatch.groupValues[5]}"
                        updatedNames.add(name)
                        i += 2
                        scannedOriginalLines += 2
                        continue
                    } else if (name in removedNames) {
                        lines.removeAt(i + 1)
                        lines.removeAt(i)
                        scannedOriginalLines += 2
                        continue
                    }
                    i += 2
                    scannedOriginalLines += 2
                    continue
                }
            }

            if (scannedOriginalLines < AUTO_DETECT_SCAN_LINES && !line.startsWith(" ") && !line.startsWith("\t")) {
                val assignMatch = ASSIGN_REGEX.matchEntire(line)
                if (assignMatch != null) {
                    val name = assignMatch.groupValues[2]
                    val rawVal = assignMatch.groupValues[4].trim()
                    val v = byName[name]
                    if (v != null && name !in updatedNames) {
                        lines[i] = "${assignMatch.groupValues[1]}${v.name}${assignMatch.groupValues[3]}${formatLuaLiteral(v)}${assignMatch.groupValues[5]}"
                        if (v.hasRuleComment) {
                            lines.add(i, formatRuleComment(v))
                            i += 1
                        }
                        updatedNames.add(name)
                    } else if (v == null && name in removedNames && inferSimpleLiteral(rawVal) != null) {
                        lines.removeAt(i)
                        scannedOriginalLines += 1
                        continue
                    }
                }
            }
            i++
            scannedOriginalLines++
        }

        // M3-13: 优先原地更新 `ui.form`/`ui.config` 声明项中的 default 值，避免重复插入顶层变量
        var joined = lines.joinToString("\n")
        for (v in variables) {
            if (v.name in updatedNames) continue
            val replaced = replaceUiFormDefault(joined, v)
            if (replaced != null) {
                joined = replaced
                updatedNames.add(v.name)
            }
        }
        val finalLines = joined.lines().toMutableList()

        // 新增变量插入顶部
        val newVars = variables.filter { it.name !in updatedNames }
        if (newVars.isNotEmpty()) {
            var insertIdx = 0
            while (insertIdx < finalLines.size && finalLines[insertIdx].trimStart().startsWith("--")) {
                if (RULE_COMMENT_REGEX.matches(finalLines[insertIdx])) break
                insertIdx++
            }
            val block = ArrayList<String>()
            newVars.forEach { v ->
                block.add(formatRuleComment(v))
                block.add("local ${v.name} = ${formatLuaLiteral(v)}")
            }
            finalLines.addAll(insertIdx, block)
        }

        return finalLines.joinToString("\n")
    }

    private fun replaceUiFormDefault(source: String, v: ScriptVariable): String? {
        val formCallRegex = Regex("""\bui\.(?:form|config)\s*\(\s*\{""")
        for (match in formCallRegex.findAll(source)) {
            val openBrace = match.range.last
            val closeBrace = findMatchingBrace(source, openBrace) ?: continue
            var cursor = openBrace + 1
            while (cursor < closeBrace) {
                val itemStart = source.indexOf('{', cursor)
                if (itemStart < 0 || itemStart >= closeBrace) break
                val itemEnd = findMatchingBrace(source, itemStart) ?: break
                val itemBody = source.substring(itemStart + 1, itemEnd)
                cursor = itemEnd + 1
                val name = extractQuotedField(itemBody, "name") ?: extractQuotedField(itemBody, "key")
                if (name == v.name) {
                    val literal = formatLuaLiteral(v)
                    val defRegex = Regex("""(\bdefault\s*=\s*)("[^"]*"|'[^']*'|true|false|-?\d+(?:\.\d+)?)""")
                    val defMatch = defRegex.find(itemBody)
                    val newItemBody = if (defMatch != null) {
                        itemBody.replaceRange(defMatch.range, "${defMatch.groupValues[1]}$literal")
                    } else {
                        "${itemBody.trimEnd().removeSuffix(",")}, default = $literal "
                    }
                    return source.substring(0, itemStart + 1) + newItemBody + source.substring(itemEnd)
                }
            }
        }
        return null
    }

    private fun sanitizeCommentAttr(raw: String): String =
        raw.replace('\r', ' ')
            .replace('\n', ' ')
            .replace("\"", "'")
            .filter { it.code >= 0x20 && it.code != 0x7F }

    fun formatRuleComment(v: ScriptVariable): String = buildString {
        append("-- @var ").append(v.name).append(' ').append(v.type.token)
        if (v.type == VarRuleType.NUMBER) {
            v.min?.takeIf { it.isFinite() }?.let { append(" min=").append(formatNumber(it)) }
            v.max?.takeIf { it.isFinite() }?.let { append(" max=").append(formatNumber(it)) }
            v.step?.takeIf { it.isFinite() }?.let { append(" step=").append(formatNumber(it)) }
        }
        if (v.type == VarRuleType.SELECT && v.options.isNotEmpty()) {
            val safeOptions = v.options.map { sanitizeCommentAttr(it).replace(",", " ") }
                .filter { it.isNotBlank() }
            if (safeOptions.isNotEmpty()) {
                append(" options=\"").append(safeOptions.joinToString(",")).append('"')
            }
        }
        val safeLabel = sanitizeCommentAttr(v.label)
        if (safeLabel.isNotBlank()) {
            append(" label=\"").append(safeLabel).append('"')
        }
    }

    fun formatLuaLiteral(v: ScriptVariable): String = when (v.type) {
        VarRuleType.NUMBER -> {
            val d = v.value.toDoubleOrNull()
            if (d != null && d.isFinite()) formatNumber(d) else "0"
        }
        VarRuleType.BOOLEAN -> if (v.value == "true") "true" else "false"
        VarRuleType.STRING, VarRuleType.SELECT -> {
            val escaped = v.value
                .replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\r", "\\r")
                .replace("\n", "\\n")
                .replace("\u0000", "\\0")
            "\"$escaped\""
        }
    }

    fun formatNumber(d: Double): String {
        if (!d.isFinite()) return "0"
        val asLong = d.toLong()
        return if (d == asLong.toDouble()) asLong.toString() else d.toString()
    }

    private fun parseAttrs(raw: String): Map<String, String> {
        val map = LinkedHashMap<String, String>()
        ATTR_REGEX.findAll(raw).forEach { m ->
            val key = m.groupValues[1]
            val quoted = m.groupValues[2]
            val bare = m.groupValues[3]
            map[key] = if (quoted.isNotEmpty() || m.groups[2] != null) quoted else bare
        }
        return map
    }

    private fun inferSimpleLiteral(raw: String): Pair<VarRuleType, String>? {
        if (raw == "true" || raw == "false") return VarRuleType.BOOLEAN to raw
        val parsedNum = raw.toDoubleOrNull()
        if (parsedNum != null && parsedNum.isFinite()) return VarRuleType.NUMBER to raw
        if ((raw.startsWith("\"") && raw.endsWith("\"") && raw.length >= 2) ||
            (raw.startsWith("'") && raw.endsWith("'") && raw.length >= 2)
        ) {
            return VarRuleType.STRING to unquoteLuaValue(raw, VarRuleType.STRING)
        }
        return null
    }

    private fun unquoteLuaValue(raw: String, type: VarRuleType): String {
        if (type == VarRuleType.NUMBER || type == VarRuleType.BOOLEAN) return raw
        if (raw.length >= 2 && ((raw.startsWith("\"") && raw.endsWith("\"")) || (raw.startsWith("'") && raw.endsWith("'")))) {
            val inner = raw.substring(1, raw.length - 1)
            val sb = StringBuilder(inner.length)
            var idx = 0
            while (idx < inner.length) {
                val ch = inner[idx]
                if (ch == '\\' && idx + 1 < inner.length) {
                    when (val next = inner[idx + 1]) {
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        '0' -> sb.append('\u0000')
                        '"' -> sb.append('"')
                        '\'' -> sb.append('\'')
                        '\\' -> sb.append('\\')
                        else -> {
                            sb.append('\\').append(next)
                        }
                    }
                    idx += 2
                } else {
                    sb.append(ch)
                    idx++
                }
            }
            return sb.toString()
        }
        return raw
    }
}
