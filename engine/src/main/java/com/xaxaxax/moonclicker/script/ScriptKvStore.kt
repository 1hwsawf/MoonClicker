package com.xaxaxax.moonclicker.script

import com.xaxaxax.moonclicker.security.KeystoreSecretCipher
import com.xaxaxax.moonclicker.security.SecretCipher
import com.xaxaxax.moonclicker.security.SensitiveKeyDetector
import timber.log.Timber
import java.io.File

/**
 * 面向 Lua `data.*` 的本地持久化 KV 存储。
 *
 * - 默认命名空间按脚本目录隔离（`<scriptDir>/.moonclicker_kv.json`），重启脚本或设备后自动恢复。
 * - 显式指定命名空间时写入全局目录（`<globalBaseDir>/kv/<namespace>.json`），支持多脚本共享状态。
 * - 采用临时文件写完后原子替换（`.tmp` -> `.json`）+ 写时复制（写盘失败不污染内存缓存、自动清理 `.tmp`）。
 * - 缓存绑定磁盘文件元信息（exists/lastModified/length），悬浮窗调参或生命周期钩子修改磁盘后自动热感知重载。
 * - 纯 Kotlin 零第三方依赖实现顶层 JSON 对象编解码，所有值均为 Lua `cjson.encode` 产出的标准 JSON 片段，
 *   可无损持久化 string / number / boolean / table，同时兼容 JVM 单元测试与 Android 运行时。
 */
class ScriptKvStore(
    private val scriptDir: File?,
    private val globalBaseDir: File?,
    private val secretCipher: SecretCipher = KeystoreSecretCipher.defaultCipher(),
) {
    private data class CacheEntry(
        val map: LinkedHashMap<String, String>,
        val exists: Boolean,
        val lastModified: Long,
        val length: Long,
    )

    private val lock = Any()
    private val cache = HashMap<File, CacheEntry>()

    fun dispatch(
        action: String,
        namespace: String?,
        key: String?,
        valueJson: ByteArray?,
        onDefaultRemoved: ((String) -> Unit)? = null,
    ): ByteArray {
        val ns = namespace?.trim()?.takeIf { it.isNotEmpty() }
        val respJson = try {
            when (action) {
                "set" -> {
                    if (key.isNullOrEmpty()) {
                        """{"ok":false,"error":"key is empty"}"""
                    } else if (valueJson == null) {
                        val removed = remove(ns, key)
                        if (ns == null && removed) notifyDefaultRemoved(onDefaultRemoved, key)
                        """{"ok":true,"removed":$removed}"""
                    } else {
                        val raw = valueJson.decodeToString().trim()
                        if (raw.isEmpty() || raw == "null") {
                            val removed = remove(ns, key)
                            if (ns == null && removed) notifyDefaultRemoved(onDefaultRemoved, key)
                            """{"ok":true,"removed":$removed}"""
                        } else {
                            setRaw(ns, key, raw)
                            """{"ok":true}"""
                        }
                    }
                }
                "get" -> {
                    if (key.isNullOrEmpty()) {
                        """{"ok":true,"found":false}"""
                    } else {
                        val raw = getRaw(ns, key)
                        if (raw == null) {
                            """{"ok":true,"found":false}"""
                        } else {
                            """{"ok":true,"found":true,"value":$raw}"""
                        }
                    }
                }
                "remove" -> {
                    if (key.isNullOrEmpty()) {
                        """{"ok":true,"removed":false}"""
                    } else {
                        val removed = remove(ns, key)
                        if (ns == null && removed) notifyDefaultRemoved(onDefaultRemoved, key)
                        """{"ok":true,"removed":$removed}"""
                    }
                }
                "has" -> {
                    val exists = !key.isNullOrEmpty() && has(ns, key)
                    """{"ok":true,"exists":$exists}"""
                }
                "keys" -> {
                    val list = keys(ns)
                    val body = list.joinToString(",") { escapeJsonString(it) }
                    """{"ok":true,"keys":[$body]}"""
                }
                "all" -> {
                    val map = allRaw(ns)
                    val body = map.entries.joinToString(",") { (k, v) -> "${escapeJsonString(k)}:$v" }
                    """{"ok":true,"data":{$body}}"""
                }
                "clear" -> {
                    val removedKeys = clear(ns)
                    if (ns == null) {
                        removedKeys.forEach { notifyDefaultRemoved(onDefaultRemoved, it) }
                    }
                    """{"ok":true,"removed":${removedKeys.size}}"""
                }
                else -> """{"ok":false,"error":${escapeJsonString("unknown action: $action")}}"""
            }
        } catch (t: Throwable) {
            Timber.w(t, "ScriptKvStore dispatch failed: action=%s ns=%s", action, ns)
            """{"ok":false,"error":${escapeJsonString(t.message ?: t.javaClass.simpleName)}}"""
        }
        return respJson.toByteArray(Charsets.UTF_8)
    }

    private fun notifyDefaultRemoved(callback: ((String) -> Unit)?, key: String) {
        if (callback == null) return
        runCatching { callback(key) }
            .onFailure { Timber.w(it, "ScriptKvStore onDefaultRemoved callback failed for key=%s", key) }
    }

    fun setRaw(namespace: String?, key: String, rawJsonValue: String) {
        val valueBytes = rawJsonValue.toByteArray(Charsets.UTF_8).size
        if (valueBytes > MAX_VALUE_BYTES) {
            throw IllegalArgumentException("KV 值体积超过上限（$valueBytes > $MAX_VALUE_BYTES 字节）")
        }
        synchronized(lock) {
            val file = resolveFile(namespace) ?: return
            val updated = LinkedHashMap(loadLocked(file))
            updated[key] = encodeForStorage(key, rawJsonValue)
            saveLocked(file, updated)
            updateCacheLocked(file, updated)
        }
    }

    fun getRaw(namespace: String?, key: String): String? = synchronized(lock) {
        val file = resolveFile(namespace) ?: return null
        val stored = loadLocked(file)[key] ?: return null
        decodeFromStorage(stored)
    }

    fun has(namespace: String?, key: String): Boolean = synchronized(lock) {
        val file = resolveFile(namespace) ?: return false
        loadLocked(file).containsKey(key)
    }

    fun remove(namespace: String?, key: String): Boolean = synchronized(lock) {
        val file = resolveFile(namespace) ?: return false
        val current = loadLocked(file)
        if (!current.containsKey(key)) return false
        val updated = LinkedHashMap(current)
        updated.remove(key)
        saveLocked(file, updated)
        updateCacheLocked(file, updated)
        true
    }

    fun keys(namespace: String?): List<String> = synchronized(lock) {
        val file = resolveFile(namespace) ?: return emptyList()
        loadLocked(file).keys.sorted()
    }

    fun allRaw(namespace: String?): Map<String, String> = synchronized(lock) {
        val file = resolveFile(namespace) ?: return emptyMap()
        val rawMap = loadLocked(file)
        val out = LinkedHashMap<String, String>(rawMap.size)
        for ((k, v) in rawMap) {
            decodeFromStorage(v)?.let { out[k] = it }
        }
        out
    }

    /** 清理脚本目录及全局 kv 目录下残留的 `.json.tmp` 临时文件。 */
    fun cleanupOrphanTemps(): Int = synchronized(lock) {
        var removed = 0
        scriptDir?.takeIf { it.isDirectory }?.listFiles()?.forEach { f ->
            if (f.isFile && f.name.startsWith(".moonclicker_kv") && f.name.endsWith(".json.tmp")) {
                if (f.delete()) removed++
            }
        }
        globalBaseDir?.let { File(it, GLOBAL_KV_DIR) }
            ?.takeIf { it.isDirectory }
            ?.listFiles()
            ?.forEach { f ->
                if (f.isFile && f.name.endsWith(".json.tmp")) {
                    if (f.delete()) removed++
                }
            }
        removed
    }

    private fun encodeForStorage(key: String, rawJsonValue: String): String {
        if (!SensitiveKeyDetector.isSensitiveKey(key) || !secretCipher.isHardwareBackedOrActive) {
            return rawJsonValue
        }
        val encrypted = secretCipher.encrypt(rawJsonValue)
        return if (secretCipher.isEncrypted(encrypted)) escapeJsonString(encrypted) else rawJsonValue
    }

    private fun decodeFromStorage(storedJsonValue: String): String? {
        val trimmed = storedJsonValue.trim()
        if (trimmed.length >= 2 && trimmed.first() == '"' && trimmed.last() == '"') {
            val parsed = readJsonString(trimmed, 0)?.first
            if (parsed != null && secretCipher.isEncrypted(parsed)) {
                return secretCipher.decrypt(parsed)
            }
        }
        return storedJsonValue
    }

    fun clear(namespace: String?): List<String> = synchronized(lock) {
        val file = resolveFile(namespace) ?: return emptyList()
        val current = loadLocked(file)
        if (current.isEmpty()) return emptyList()
        val removed = current.keys.toList()
        val empty = LinkedHashMap<String, String>()
        saveLocked(file, empty)
        updateCacheLocked(file, empty)
        removed
    }

    fun resolveFile(namespace: String?): File? {
        val cleanNs = namespace?.trim()?.takeIf { it.isNotEmpty() }
        return if (cleanNs == null) {
            when {
                scriptDir != null -> File(scriptDir, DEFAULT_FILE_NAME)
                globalBaseDir != null -> File(File(globalBaseDir, GLOBAL_KV_DIR), "default.json")
                else -> null
            }
        } else {
            val safe = sanitizeNamespace(cleanNs)
            when {
                globalBaseDir != null -> File(File(globalBaseDir, GLOBAL_KV_DIR), "$safe.json")
                scriptDir != null -> File(scriptDir, ".moonclicker_kv_$safe.json")
                else -> null
            }
        }
    }

    private fun loadLocked(file: File): LinkedHashMap<String, String> {
        val existsNow = file.isFile
        val mtimeNow = if (existsNow) file.lastModified() else 0L
        val lenNow = if (existsNow) file.length() else 0L
        val cached = cache[file]
        if (cached != null &&
            cached.exists == existsNow &&
            cached.lastModified == mtimeNow &&
            cached.length == lenNow
        ) {
            return cached.map
        }

        val loaded = LinkedHashMap<String, String>()
        if (existsNow) {
            if (lenNow > MAX_KV_FILE_BYTES) {
                Timber.w("ScriptKvStore skipped oversized file (%d bytes): %s", lenNow, file.absolutePath)
            } else {
                runCatching {
                    val text = file.readText(Charsets.UTF_8)
                    val parsed = parseTopLevelJsonObject(text)
                    val trimmed = text.trim()
                    if (trimmed.isNotEmpty() && trimmed != "{}" && parsed.isEmpty()) {
                        Timber.w("ScriptKvStore ignored malformed JSON file: %s", file.absolutePath)
                    }
                    loaded.putAll(parsed)
                }.onFailure { t ->
                    Timber.w(t, "ScriptKvStore failed to load %s", file.absolutePath)
                }
            }
        }
        cache[file] = CacheEntry(
            map = loaded,
            exists = existsNow,
            lastModified = mtimeNow,
            length = lenNow,
        )
        return loaded
    }

    private fun updateCacheLocked(file: File, map: LinkedHashMap<String, String>) {
        val existsNow = file.isFile
        cache[file] = CacheEntry(
            map = map,
            exists = existsNow,
            lastModified = if (existsNow) file.lastModified() else 0L,
            length = if (existsNow) file.length() else 0L,
        )
    }

    private fun saveLocked(file: File, map: Map<String, String>) {
        val parent = file.parentFile
        if (parent != null && !parent.exists()) {
            parent.mkdirs()
        }
        val sb = StringBuilder(64)
        sb.append('{')
        var first = true
        for ((k, v) in map) {
            if (!first) sb.append(',')
            first = false
            sb.append(escapeJsonString(k)).append(':').append(v)
        }
        sb.append('}')
        val payload = sb.toString()

        val tmp = File(file.parentFile, "${file.name}.tmp")
        try {
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                // 部分文件系统跨目录或目标已存在时 renameTo 可能返回 false，回退覆盖写入并清理临时文件。
                file.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        } catch (t: Throwable) {
            if (tmp.exists()) {
                runCatching { tmp.delete() }
            }
            Timber.w(t, "ScriptKvStore failed to save %s", file.absolutePath)
            throw t
        }
    }

    companion object {
        const val MAX_KV_FILE_BYTES: Long = 8L * 1024L * 1024L
        const val MAX_VALUE_BYTES: Int = 2 * 1024 * 1024
        private const val DEFAULT_FILE_NAME = ".moonclicker_kv.json"
        private const val GLOBAL_KV_DIR = "kv"

        fun sanitizeNamespace(raw: String): String {
            val cleaned = raw.replace(Regex("[^a-zA-Z0-9_-]"), "_").trim('_')
            return cleaned.ifEmpty { "ns" }.take(64)
        }

        fun escapeJsonString(value: String): String {
            val sb = StringBuilder(value.length + 2)
            sb.append('"')
            for (ch in value) {
                when (ch) {
                    '"' -> sb.append("\\\"")
                    '\\' -> sb.append("\\\\")
                    '\b' -> sb.append("\\b")
                    '\u000C' -> sb.append("\\f")
                    '\n' -> sb.append("\\n")
                    '\r' -> sb.append("\\r")
                    '\t' -> sb.append("\\t")
                    else -> if (ch.code < 0x20) {
                        sb.append("\\u%04x".format(ch.code))
                    } else {
                        sb.append(ch)
                    }
                }
            }
            sb.append('"')
            return sb.toString()
        }

        /**
         * 解析顶层 JSON 对象，返回 key -> 原始 JSON 值子串。
         * 若文件损坏或不是合法 JSON 对象则返回空 Map（防崩溃自愈）。
         */
        fun parseTopLevelJsonObject(json: String): LinkedHashMap<String, String> {
            val result = LinkedHashMap<String, String>()
            val len = json.length
            var i = skipWs(json, 0)
            if (i >= len || json[i] != '{') return result
            i = skipWs(json, i + 1)
            if (i < len && json[i] == '}') return result

            while (i < len) {
                if (json[i] != '"') return LinkedHashMap()
                val (key, afterKey) = readJsonString(json, i) ?: return LinkedHashMap()
                i = skipWs(json, afterKey)
                if (i >= len || json[i] != ':') return LinkedHashMap()
                i = skipWs(json, i + 1)
                if (i >= len) return LinkedHashMap()

                val valStart = i
                val valEnd = skipJsonValue(json, valStart)
                if (valEnd <= valStart) return LinkedHashMap()
                result[key] = json.substring(valStart, valEnd).trim()

                i = skipWs(json, valEnd)
                if (i >= len) return LinkedHashMap()
                when (json[i]) {
                    ',' -> i = skipWs(json, i + 1)
                    '}' -> return result
                    else -> return LinkedHashMap()
                }
            }
            return LinkedHashMap()
        }

        private fun skipWs(s: String, start: Int): Int {
            var i = start
            while (i < s.length && s[i].isWhitespace()) i++
            return i
        }

        private fun readJsonString(s: String, start: Int): Pair<String, Int>? {
            if (start >= s.length || s[start] != '"') return null
            val sb = StringBuilder()
            var i = start + 1
            while (i < s.length) {
                val ch = s[i]
                if (ch == '"') return sb.toString() to (i + 1)
                if (ch == '\\') {
                    if (i + 1 >= s.length) return null
                    when (val esc = s[i + 1]) {
                        '"' -> { sb.append('"'); i += 2 }
                        '\\' -> { sb.append('\\'); i += 2 }
                        '/' -> { sb.append('/'); i += 2 }
                        'b' -> { sb.append('\b'); i += 2 }
                        'f' -> { sb.append('\u000C'); i += 2 }
                        'n' -> { sb.append('\n'); i += 2 }
                        'r' -> { sb.append('\r'); i += 2 }
                        't' -> { sb.append('\t'); i += 2 }
                        'u' -> {
                            if (i + 6 > s.length) return null
                            val code = s.substring(i + 2, i + 6).toIntOrNull(16) ?: return null
                            sb.append(code.toChar())
                            i += 6
                        }
                        else -> return null
                    }
                } else {
                    sb.append(ch)
                    i++
                }
            }
            return null
        }

        private fun skipJsonValue(s: String, start: Int): Int {
            val len = s.length
            if (start >= len) return -1
            return when (s[start]) {
                '"' -> readJsonString(s, start)?.second ?: -1
                '{', '[' -> {
                    var depth = 0
                    var i = start
                    var inStr = false
                    while (i < len) {
                        val c = s[i]
                        if (inStr) {
                            if (c == '\\') {
                                i += 2
                                continue
                            }
                            if (c == '"') inStr = false
                        } else {
                            when (c) {
                                '"' -> inStr = true
                                '{', '[' -> depth++
                                '}', ']' -> {
                                    depth--
                                    if (depth == 0) return i + 1
                                }
                            }
                        }
                        i++
                    }
                    -1
                }
                else -> {
                    var i = start
                    while (i < len && s[i] != ',' && s[i] != '}' && s[i] != ']' && !s[i].isWhitespace()) {
                        i++
                    }
                    i
                }
            }
        }
    }
}
