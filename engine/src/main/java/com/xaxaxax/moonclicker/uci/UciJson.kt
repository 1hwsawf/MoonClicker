package com.xaxaxax.moonclicker.uci

import timber.log.Timber

/**
 * 零外部依赖的轻量纯 Kotlin JSON 编解码工具（严格遵循 RFC 8259 转义与类型语义），
 * 用于 [UciEngineManager]，避免在纯 JVM 契约单测中受 Android `org.json` stub 限制。
 */
internal object UciJson {
    const val MAX_PARSE_DEPTH: Int = 64
    const val MAX_JSON_LENGTH: Int = 2 * 1024 * 1024

    fun parseObject(raw: String?): Map<String, Any?> {
        if (raw.isNullOrBlank()) return emptyMap()
        if (raw.length > MAX_JSON_LENGTH) {
            Timber.w("UciJson skipped oversized JSON (%d chars)", raw.length)
            return emptyMap()
        }
        return runCatching {
            val parser = Parser(raw)
            parser.skipWs()
            val v = parser.parseValue()
            parser.skipWs()
            if (!parser.eof()) emptyMap() else (v as? Map<*, *>)?.entries
                ?.associate { (k, value) -> k.toString() to value }
                ?: emptyMap()
        }.onFailure {
            Timber.w(it, "UciJson parseObject failed")
        }.getOrDefault(emptyMap())
    }

    fun parseArray(raw: String?): List<Any?> {
        if (raw.isNullOrBlank()) return emptyList()
        if (raw.length > MAX_JSON_LENGTH) {
            Timber.w("UciJson skipped oversized JSON array (%d chars)", raw.length)
            return emptyList()
        }
        return runCatching {
            val parser = Parser(raw)
            parser.skipWs()
            val v = parser.parseValue()
            parser.skipWs()
            if (!parser.eof()) emptyList<Any?>() else (v as? List<*>)?.map { it } ?: emptyList<Any?>()
        }.onFailure {
            Timber.w(it, "UciJson parseArray failed")
        }.getOrDefault(emptyList())
    }

    fun encode(value: Any?): String = buildString { appendValue(this, value) }

    fun obj(vararg pairs: Pair<String, Any?>): LinkedHashMap<String, Any?> =
        LinkedHashMap<String, Any?>(pairs.size).apply {
            for ((k, v) in pairs) put(k, v)
        }

    fun Map<String, Any?>.hasKey(key: String): Boolean = containsKey(key) && this[key] != null

    fun Map<String, Any?>.optString(key: String, default: String = ""): String =
        when (val v = this[key]) {
            null -> default
            is String -> v
            else -> v.toString()
        }

    fun Map<String, Any?>.optInt(key: String, default: Int = 0): Int =
        when (val v = this[key]) {
            is Number -> v.toInt()
            is String -> v.toIntOrNull() ?: default
            else -> default
        }

    fun Map<String, Any?>.optLong(key: String, default: Long = 0L): Long =
        when (val v = this[key]) {
            is Number -> v.toLong()
            is String -> v.toLongOrNull() ?: default
            else -> default
        }

    fun Map<String, Any?>.optDouble(key: String, default: Double = 0.0): Double =
        when (val v = this[key]) {
            is Number -> v.toDouble().takeIf { it.isFinite() } ?: default
            is String -> v.toDoubleOrNull()?.takeIf { it.isFinite() } ?: default
            else -> default
        }

    @Suppress("UNCHECKED_CAST")
    fun Map<String, Any?>.optObject(key: String): Map<String, Any?>? =
        this[key] as? Map<String, Any?>

    private fun appendValue(sb: StringBuilder, value: Any?) {
        when (value) {
            null -> sb.append("null")
            is Boolean -> sb.append(value)
            is Int, is Long -> sb.append(value)
            is Double -> if (value.isFinite()) sb.append(value) else sb.append("null")
            is Float -> if (value.isFinite()) sb.append(value) else sb.append("null")
            is String -> appendString(sb, value)
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, v) in value) {
                    if (!first) sb.append(',')
                    first = false
                    appendString(sb, k.toString())
                    sb.append(':')
                    appendValue(sb, v)
                }
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in value) {
                    if (!first) sb.append(',')
                    first = false
                    appendValue(sb, item)
                }
                sb.append(']')
            }
            else -> appendString(sb, value.toString())
        }
    }

    private fun appendString(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\b' -> sb.append("\\b")
                '\u000C' -> sb.append("\\f")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> {
                    if (c.code < 0x20) {
                        sb.append("\\u%04x".format(c.code))
                    } else {
                        sb.append(c)
                    }
                }
            }
        }
        sb.append('"')
    }

    private class Parser(private val s: String) {
        private var pos = 0
        private var depth = 0

        fun eof(): Boolean = pos >= s.length

        fun skipWs() {
            while (pos < s.length && s[pos].isWhitespace()) pos++
        }

        fun parseValue(): Any? {
            skipWs()
            if (eof()) throw IllegalArgumentException("Unexpected EOF")
            return when (val c = s[pos]) {
                '{' -> parseObject()
                '[' -> parseArray()
                '"' -> parseString()
                't' -> expect("true", true)
                'f' -> expect("false", false)
                'n' -> expect("null", null)
                '-', in '0'..'9' -> parseNumber()
                else -> throw IllegalArgumentException("Unexpected char '$c' at $pos")
            }
        }

        private fun expect(literal: String, result: Any?): Any? {
            if (!s.startsWith(literal, pos)) throw IllegalArgumentException("Expected $literal at $pos")
            pos += literal.length
            return result
        }

        private fun parseObject(): Map<String, Any?> {
            if (++depth > MAX_PARSE_DEPTH) throw IllegalArgumentException("JSON nesting exceeds $MAX_PARSE_DEPTH")
            try {
                pos++ // '{'
                skipWs()
                val out = LinkedHashMap<String, Any?>()
                if (!eof() && s[pos] == '}') {
                    pos++
                    return out
                }
                while (true) {
                    skipWs()
                    if (eof() || s[pos] != '"') throw IllegalArgumentException("Expected key string at $pos")
                    val key = parseString()
                    skipWs()
                    if (eof() || s[pos] != ':') throw IllegalArgumentException("Expected ':' at $pos")
                    pos++
                    out[key] = parseValue()
                    skipWs()
                    if (eof()) throw IllegalArgumentException("Unterminated object")
                    when (s[pos]) {
                        ',' -> pos++
                        '}' -> {
                            pos++
                            return out
                        }
                        else -> throw IllegalArgumentException("Expected ',' or '}' at $pos")
                    }
                }
            } finally {
                depth--
            }
        }

        private fun parseArray(): List<Any?> {
            if (++depth > MAX_PARSE_DEPTH) throw IllegalArgumentException("JSON nesting exceeds $MAX_PARSE_DEPTH")
            try {
                pos++ // '['
                skipWs()
                val out = ArrayList<Any?>()
                if (!eof() && s[pos] == ']') {
                    pos++
                    return out
                }
                while (true) {
                    out += parseValue()
                    skipWs()
                    if (eof()) throw IllegalArgumentException("Unterminated array")
                    when (s[pos]) {
                        ',' -> pos++
                        ']' -> {
                            pos++
                            return out
                        }
                        else -> throw IllegalArgumentException("Expected ',' or ']' at $pos")
                    }
                }
            } finally {
                depth--
            }
        }

        private fun parseString(): String {
            pos++ // '"'
            val sb = StringBuilder()
            while (!eof()) {
                val c = s[pos++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        if (eof()) throw IllegalArgumentException("Unterminated escape")
                        when (val e = s[pos++]) {
                            '"' -> sb.append('"')
                            '\\' -> sb.append('\\')
                            '/' -> sb.append('/')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000C')
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'u' -> {
                                if (pos + 4 > s.length) throw IllegalArgumentException("Bad unicode escape")
                                val hex = s.substring(pos, pos + 4)
                                pos += 4
                                sb.append(hex.toInt(16).toChar())
                            }
                            else -> throw IllegalArgumentException("Unknown escape \\$e")
                        }
                    }
                    else -> sb.append(c)
                }
            }
            throw IllegalArgumentException("Unterminated string")
        }

        private fun parseNumber(): Number {
            val start = pos
            if (s[pos] == '-') pos++
            while (!eof() && s[pos] in '0'..'9') pos++
            var isFloat = false
            if (!eof() && s[pos] == '.') {
                isFloat = true
                pos++
                while (!eof() && s[pos] in '0'..'9') pos++
            }
            if (!eof() && (s[pos] == 'e' || s[pos] == 'E')) {
                isFloat = true
                pos++
                if (!eof() && (s[pos] == '+' || s[pos] == '-')) pos++
                while (!eof() && s[pos] in '0'..'9') pos++
            }
            val token = s.substring(start, pos)
            return if (isFloat) {
                token.toDouble()
            } else {
                token.toLongOrNull() ?: token.toDouble()
            }
        }
    }
}
