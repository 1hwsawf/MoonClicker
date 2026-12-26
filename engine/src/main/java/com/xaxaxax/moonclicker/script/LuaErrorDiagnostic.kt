package com.xaxaxax.moonclicker.script

import timber.log.Timber
import java.io.File

/**
 * 结构化 Lua 脚本异常诊断信息，用于精准定位出错文件、行号、前后 3 行源码上下文及调用栈。
 */
data class LuaErrorDiagnostic(
    val file: String?,
    val line: Int?,
    val functionName: String?,
    val reason: String,
    val contextLines: List<SourceContextLine>,
    val stackFrames: List<String>,
    val rawMessage: String,
) {
    data class SourceContextLine(
        val lineNumber: Int,
        val text: String,
        val isErrorLine: Boolean,
    )

    val locationLabel: String?
        get() = when {
            file != null && line != null -> "$file:$line"
            file != null -> file
            else -> null
        }

    fun toDisplayText(): String = buildString {
        if (locationLabel != null) {
            append("[定位] ").append(locationLabel)
            if (!functionName.isNullOrBlank()) {
                append(" (").append(functionName).append(')')
            }
            append('\n')
        }
        append("[原因] ").append(reason)
        if (contextLines.isNotEmpty()) {
            append("\n[源码上下文]\n")
            val width = contextLines.maxOf { it.lineNumber }.toString().length.coerceAtLeast(3)
            contextLines.forEachIndexed { idx, item ->
                if (idx > 0) append('\n')
                val prefix = if (item.isErrorLine) ">>" else "  "
                append(prefix)
                append(item.lineNumber.toString().padStart(width, ' '))
                append(" | ")
                append(item.text)
            }
        }
        if (stackFrames.isNotEmpty()) {
            append("\n[调用栈]\n")
            stackFrames.forEachIndexed { idx, frame ->
                if (idx > 0) append('\n')
                append("  #").append(idx + 1).append(' ').append(frame)
            }
        }
    }
}

object LuaErrorFormatter {
    const val MAX_CONTEXT_FILE_BYTES: Long = 4L * 1024L * 1024L
    const val MAX_CONTEXT_RADIUS: Int = 50

    private val STRUCTURED_LOC_REGEX = Regex("""^\[定位]\s+(.+?):(\d+)(?:\s+\((.+)\))?$""")
    private val STRUCTURED_CONTEXT_REGEX = Regex("""^(>>|\s{2})\s*(\d+)\s\|\s?(.*)$""")
    private val STRUCTURED_STACK_REGEX = Regex("""^\s*#\d+\s+(.+)$""")
    private val RAW_LUA_LOC_REGEX = Regex("""^(?:\.\.\.)?([^\s:]+\.lua):(\d+):\s*(.+)$""")

    /**
     * 解析 C++ 运行时产出的结构化诊断文本，或将传统 Lua 原始报错解析并补全源码上下文。
     */
    fun parse(raw: String, scriptDir: File? = null, contextRadius: Int = 3): LuaErrorDiagnostic {
        val trimmed = raw.trim()
        if (trimmed.startsWith("[定位]") || trimmed.startsWith("[原因]")) {
            return parseStructured(trimmed)
        }
        return parseRawLuaError(trimmed, scriptDir, contextRadius)
    }

    /**
     * 读取指定 Lua 文件目标行前后 [radius] 行源码上下文（1-based 行号）。
     */
    fun readSourceContext(file: File, targetLine: Int, radius: Int = 3): List<LuaErrorDiagnostic.SourceContextLine> {
        if (targetLine <= 0 || !file.isFile) return emptyList()
        val fileLength = runCatching { file.length() }.getOrElse {
            Timber.w(it, "readSourceContext stat failed: %s", file.path)
            return emptyList()
        }
        if (fileLength > MAX_CONTEXT_FILE_BYTES) {
            Timber.w("readSourceContext skipped oversized file (%d bytes): %s", fileLength, file.path)
            return emptyList()
        }
        val safeRadius = radius.coerceIn(0, MAX_CONTEXT_RADIUS)
        val lines = runCatching { file.readLines(Charsets.UTF_8) }
            .onFailure { Timber.w(it, "readSourceContext read failed: %s", file.path) }
            .getOrNull() ?: return emptyList()
        if (lines.isEmpty()) return emptyList()
        val start = (targetLine - safeRadius).coerceAtLeast(1)
        val end = (targetLine + safeRadius).coerceAtMost(lines.size)
        if (start > end) return emptyList()
        return (start..end).map { ln ->
            LuaErrorDiagnostic.SourceContextLine(
                lineNumber = ln,
                text = lines[ln - 1].trimEnd('\r'),
                isErrorLine = ln == targetLine,
            )
        }
    }

    private fun parseStructured(text: String): LuaErrorDiagnostic {
        var file: String? = null
        var line: Int? = null
        var fn: String? = null
        val reasonLines = mutableListOf<String>()
        val context = mutableListOf<LuaErrorDiagnostic.SourceContextLine>()
        val stack = mutableListOf<String>()

        var section = ""
        for (rawLine in text.lines()) {
            when {
                rawLine.startsWith("[定位]") -> {
                    section = "loc"
                    STRUCTURED_LOC_REGEX.matchEntire(rawLine.trim())?.let { m ->
                        file = m.groupValues[1]
                        line = m.groupValues[2].toIntOrNull()
                        fn = m.groupValues[3].takeIf { it.isNotBlank() }
                    }
                }
                rawLine.startsWith("[原因]") -> {
                    section = "reason"
                    reasonLines += rawLine.removePrefix("[原因]").trim()
                }
                rawLine.startsWith("[源码上下文]") -> section = "context"
                rawLine.startsWith("[调用栈]") -> section = "stack"
                section == "reason" -> reasonLines += rawLine
                section == "context" -> {
                    STRUCTURED_CONTEXT_REGEX.matchEntire(rawLine)?.let { m ->
                        val ln = m.groupValues[2].toIntOrNull()
                        if (ln != null) {
                            context += LuaErrorDiagnostic.SourceContextLine(
                                lineNumber = ln,
                                text = m.groupValues[3],
                                isErrorLine = m.groupValues[1] == ">>",
                            )
                        }
                    }
                }
                section == "stack" -> {
                    val m = STRUCTURED_STACK_REGEX.matchEntire(rawLine)
                    if (m != null) {
                        stack += m.groupValues[1].trim()
                    } else if (rawLine.isNotBlank()) {
                        stack += rawLine.trim()
                    }
                }
            }
        }
        return LuaErrorDiagnostic(
            file = file,
            line = line,
            functionName = fn,
            reason = reasonLines.joinToString("\n").ifBlank { text },
            contextLines = context,
            stackFrames = stack,
            rawMessage = text,
        )
    }

    private fun resolveSafeScriptFile(
        scriptDir: File?,
        rawPath: String?,
        normalizedFile: String?,
    ): File? {
        if (scriptDir == null) {
            return rawPath?.let { File(it) }?.takeIf { it.isFile }
        }
        val canonicalDir = runCatching { scriptDir.canonicalFile }
            .onFailure { Timber.w(it, "resolveSafeScriptFile canonicalDir failed: %s", scriptDir.path) }
            .getOrNull() ?: return null
        val dirPrefix = if (canonicalDir.path.endsWith(File.separator)) {
            canonicalDir.path
        } else {
            canonicalDir.path + File.separator
        }

        fun isContainedFile(candidate: File): Boolean {
            val canonical = runCatching { candidate.canonicalFile }
                .onFailure { Timber.w(it, "resolveSafeScriptFile canonical failed: %s", candidate.path) }
                .getOrNull() ?: return false
            return canonical.path.startsWith(dirPrefix) && canonical.isFile
        }

        if (!normalizedFile.isNullOrBlank()) {
            val relativeCandidate = File(canonicalDir, normalizedFile)
            if (isContainedFile(relativeCandidate)) return relativeCandidate
        }
        if (!rawPath.isNullOrBlank()) {
            val rawCandidate = File(rawPath)
            if (isContainedFile(rawCandidate)) return rawCandidate
        }
        return null
    }

    private fun parseRawLuaError(text: String, scriptDir: File?, contextRadius: Int): LuaErrorDiagnostic {
        val lines = text.lines()
        val firstLine = lines.firstOrNull().orEmpty()
        val locMatch = RAW_LUA_LOC_REGEX.find(firstLine)
        val rawPath = locMatch?.groupValues?.getOrNull(1)
        val lineNum = locMatch?.groupValues?.getOrNull(2)?.toIntOrNull()
        val reason = locMatch?.groupValues?.getOrNull(3)?.trim() ?: firstLine

        val normalizedFile = rawPath?.let { path ->
            val dirPath = scriptDir?.absolutePath?.trimEnd('/')?.plus("/")
            if (dirPath != null && path.startsWith(dirPath)) {
                path.removePrefix(dirPath)
            } else {
                path.substringAfterLast('/')
            }
        }

        val resolvedFile = resolveSafeScriptFile(scriptDir, rawPath, normalizedFile)

        val contextLines = if (resolvedFile != null && lineNum != null) {
            readSourceContext(resolvedFile, lineNum, contextRadius)
        } else {
            emptyList()
        }

        val stackIdx = lines.indexOfFirst { it.trim().equals("stack traceback:", ignoreCase = true) }
        val stackFrames = if (stackIdx >= 0) {
            lines.drop(stackIdx + 1).map { it.trim() }.filter { it.isNotEmpty() }
        } else {
            emptyList()
        }

        return LuaErrorDiagnostic(
            file = normalizedFile,
            line = lineNum,
            functionName = null,
            reason = reason,
            contextLines = contextLines,
            stackFrames = stackFrames,
            rawMessage = text,
        )
    }
}
