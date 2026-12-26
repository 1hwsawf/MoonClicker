package com.xaxaxax.moonclicker.script

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import timber.log.Timber
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class ScriptOrganizationEntry(
    val pinned: Boolean = false,
    val tags: List<String> = emptyList(),
    val pinnedAtMs: Long = 0L,
)

@Serializable
private data class ScriptOrganizationSnapshot(
    val entries: Map<String, ScriptOrganizationEntry> = emptyMap(),
)

/**
 * 脚本分组标签与置顶收藏持久化仓库。
 *
 * 独立落盘至 `script_organization.json`（原子 `.tmp -> .json` 替换），不侵入脚本目录内的
 * `script.json`，确保与 ZIP 导入导出、订阅同步及 VS Code Workbench 同步 100% 向后兼容。
 */
@Singleton
class ScriptOrganizationStore private constructor(
    private val storageFile: File,
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        File(context.filesDir, FILE_NAME),
    )

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
        prettyPrint = false
    }

    private val lock = Any()
    private val _entries = MutableStateFlow(loadLocked())
    val entries: StateFlow<Map<String, ScriptOrganizationEntry>> = _entries.asStateFlow()

    /** 从磁盘重新加载分组与置顶数据（用于整机备份恢复后立即刷新内存态），同时回收遗留临时文件。 */
    fun reload() {
        synchronized(lock) {
            cleanupOrphanTempsLocked()
            _entries.value = loadLocked()
        }
    }

    /** 清理异常中断遗留的 `script_organization.json.tmp` 临时文件，返回清理个数。 */
    fun cleanupOrphanTemps(): Int = synchronized(lock) {
        cleanupOrphanTempsLocked()
    }

    private fun cleanupOrphanTempsLocked(): Int {
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        return if (tmp.isFile && tmp.delete()) 1 else 0
    }

    fun getEntry(scriptId: String): ScriptOrganizationEntry =
        _entries.value[scriptId] ?: ScriptOrganizationEntry()

    /** 切换置顶收藏状态并返回新状态。 */
    fun togglePin(scriptId: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        if (scriptId.isBlank()) return false
        var newPinned = false
        mutate(scriptId) { current ->
            newPinned = !current.pinned
            current.copy(
                pinned = newPinned,
                pinnedAtMs = if (newPinned) nowMs else 0L,
            )
        }
        return newPinned
    }

    fun setPinned(scriptId: String, pinned: Boolean, nowMs: Long = System.currentTimeMillis()) {
        if (scriptId.isBlank()) return
        mutate(scriptId) { current ->
            current.copy(
                pinned = pinned,
                pinnedAtMs = if (pinned) (if (current.pinned && current.pinnedAtMs > 0L) current.pinnedAtMs else nowMs) else 0L,
            )
        }
    }

    fun setTags(scriptId: String, rawTags: List<String>): List<String> {
        if (scriptId.isBlank()) return emptyList()
        val normalized = normalizeTags(rawTags)
        mutate(scriptId) { current ->
            current.copy(tags = normalized)
        }
        return normalized
    }

    /** 在互斥锁内原子追加标签，消除并发 addTag 读改写丢标签竞态。 */
    fun addTag(scriptId: String, rawTag: String): List<String> {
        if (scriptId.isBlank()) return emptyList()
        var result = emptyList<String>()
        mutate(scriptId) { current ->
            val normalized = normalizeTags(current.tags + rawTag)
            result = normalized
            current.copy(tags = normalized)
        }
        return result
    }

    /** 在互斥锁内原子移除标签，消除并发 removeTag 读改写竞态。 */
    fun removeTag(scriptId: String, rawTag: String): List<String> {
        if (scriptId.isBlank()) return emptyList()
        val target = stripControlChars(rawTag).trim()
        var result = emptyList<String>()
        mutate(scriptId) { current ->
            val filtered = current.tags.filterNot { it.equals(target, ignoreCase = true) }
            val normalized = normalizeTags(filtered)
            result = normalized
            current.copy(tags = normalized)
        }
        return result
    }

    fun removeScript(scriptId: String): Boolean {
        if (scriptId.isBlank()) return false
        synchronized(lock) {
            val current = _entries.value
            if (scriptId !in current) return false
            val updated = current.toMutableMap().apply { remove(scriptId) }
            persistLocked(updated)
            _entries.value = updated
            return true
        }
    }

    /** 清理已不存在脚本的孤儿置顶与标签记录，返回移除条数。 */
    fun pruneOrphans(existingScriptIds: Set<String>): Int {
        synchronized(lock) {
            val current = _entries.value
            val updated = current.filterKeys { it in existingScriptIds }
            val removed = current.size - updated.size
            if (removed <= 0) return 0
            persistLocked(updated)
            _entries.value = updated
            return removed
        }
    }

    /** 汇总当前所有标签（去重排序）；传入 [existingScriptIds] 时仅统计仍存在的脚本。 */
    fun allTags(existingScriptIds: Set<String>? = null): List<String> =
        collectAvailableTags(_entries.value, existingScriptIds)

    private fun mutate(scriptId: String, transform: (ScriptOrganizationEntry) -> ScriptOrganizationEntry) {
        synchronized(lock) {
            val updated = _entries.value.toMutableMap()
            val next = transform(updated[scriptId] ?: ScriptOrganizationEntry())
            if (!next.pinned && next.tags.isEmpty()) {
                updated.remove(scriptId)
            } else {
                updated[scriptId] = next
            }
            persistLocked(updated)
            _entries.value = updated
        }
    }

    private fun loadLocked(): Map<String, ScriptOrganizationEntry> {
        if (!storageFile.isFile) return emptyMap()
        val length = storageFile.length()
        if (length > MAX_STORAGE_FILE_BYTES) {
            Timber.w(
                "script_organization.json exceeds %d bytes (%d bytes); falling back to empty",
                MAX_STORAGE_FILE_BYTES,
                length,
            )
            return emptyMap()
        }
        return runCatching {
            val text = storageFile.readText(Charsets.UTF_8)
            if (text.isBlank()) return emptyMap()
            json.decodeFromString<ScriptOrganizationSnapshot>(text).entries
        }.getOrElse { err ->
            Timber.w(err, "Failed to load script_organization.json; falling back to empty")
            emptyMap()
        }
    }

    private fun persistLocked(map: Map<String, ScriptOrganizationEntry>) {
        val tmp = File(storageFile.parentFile, "${storageFile.name}.tmp")
        runCatching {
            storageFile.parentFile?.mkdirs()
            val payload = json.encodeToString(ScriptOrganizationSnapshot(map))
            tmp.writeText(payload, Charsets.UTF_8)
            if (!tmp.renameTo(storageFile)) {
                storageFile.writeText(payload, Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure { err ->
            tmp.delete()
            Timber.e(err, "Failed to persist script_organization.json")
        }
    }

    companion object {
        const val FILE_NAME = "script_organization.json"
        const val MAX_TAGS_PER_SCRIPT = 10
        const val MAX_TAG_LENGTH = 24
        internal const val MAX_STORAGE_FILE_BYTES = 2L * 1024L * 1024L

        fun forFile(file: File): ScriptOrganizationStore = ScriptOrganizationStore(file)

        private fun stripControlChars(raw: String): String =
            raw.filter { ch -> ch == '\t' || ch == '\n' || ch == '\r' || (ch.code >= 0x20 && ch.code != 0x7F) }

        fun normalizeTags(rawTags: List<String>): List<String> {
            val seen = HashSet<String>()
            val out = ArrayList<String>()
            for (raw in rawTags) {
                val cleaned = stripControlChars(raw).trim().replace(Regex("\\s+"), " ").take(MAX_TAG_LENGTH)
                if (cleaned.isEmpty()) continue
                val key = cleaned.lowercase()
                if (seen.add(key)) {
                    out.add(cleaned)
                    if (out.size >= MAX_TAGS_PER_SCRIPT) break
                }
            }
            return out
        }

        fun collectAvailableTags(
            entries: Map<String, ScriptOrganizationEntry>,
            existingScriptIds: Set<String>? = null,
        ): List<String> {
            val tags = LinkedHashSet<String>()
            for ((scriptId, entry) in entries) {
                if (existingScriptIds != null && scriptId !in existingScriptIds) continue
                tags.addAll(entry.tags)
            }
            return tags.sortedWith(String.CASE_INSENSITIVE_ORDER)
        }

        /**
         * 依据置顶状态、分组标签与关键词进行筛选，并保持置顶脚本优先（按置顶时间倒序）排序。
         */
        fun filterAndSort(
            scripts: List<Script>,
            entries: Map<String, ScriptOrganizationEntry>,
            query: String = "",
            selectedTag: String? = null,
            pinnedOnly: Boolean = false,
        ): List<Script> {
            val trimmedQuery = query.trim()
            val trimmedTag = selectedTag?.trim()?.takeIf { it.isNotEmpty() }

            val filtered = scripts.filter { script ->
                val org = entries[script.id]
                if (pinnedOnly && org?.pinned != true) return@filter false
                if (trimmedTag != null) {
                    val tags = org?.tags.orEmpty()
                    if (tags.none { it.equals(trimmedTag, ignoreCase = true) }) return@filter false
                }
                if (trimmedQuery.isNotEmpty()) {
                    val matchesName = script.name.contains(trimmedQuery, ignoreCase = true)
                    val matchesId = script.id.contains(trimmedQuery, ignoreCase = true)
                    val matchesDesc = script.description.contains(trimmedQuery, ignoreCase = true)
                    val matchesTag = org?.tags.orEmpty().any { it.contains(trimmedQuery, ignoreCase = true) }
                    if (!matchesName && !matchesId && !matchesDesc && !matchesTag) return@filter false
                }
                true
            }

            val indexMap = filtered.withIndex().associate { it.value.id to it.index }
            return filtered.sortedWith(
                compareByDescending<Script> { entries[it.id]?.pinned == true }
                    .thenByDescending { if (entries[it.id]?.pinned == true) entries[it.id]?.pinnedAtMs ?: 0L else 0L }
                    .thenBy { indexMap[it.id] ?: Int.MAX_VALUE },
            )
        }
    }
}
