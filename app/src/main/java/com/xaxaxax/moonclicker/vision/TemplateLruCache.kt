package com.xaxaxax.moonclicker.vision

import java.io.File
import java.io.IOException
import timber.log.Timber

/**
 * 模板 LRU 缓存可观测快照（用于监控内存占用、命中率与淘汰计数）。
 */
data class TemplateCacheStats(
    val entries: Int,
    val totalBytes: Long,
    val maxEntries: Int,
    val maxBytes: Long,
    val hits: Long,
    val misses: Long,
    val evictions: Long,
    val invalidations: Long,
    val oversizedSkips: Long,
) {
    val hitRate: Double
        get() {
            val total = hits + misses
            return if (total <= 0L) 0.0 else hits.toDouble() / total.toDouble()
        }
}

/**
 * 线程安全的 O(1) 模板 LRU 缓存：
 * - 同时受条目上限 ([maxEntries]) 与总字节预算 ([maxBytes]) 双重约束，避免高频切换脚本导致内存膨胀或 OOM；
 * - 支持文件修改时间与长度指纹校验，模板被覆写后自动失效重读；
 * - 单个条目体积超过 [maxBytes] 时直接跳过缓存，避免误清空已热身的缓存条目；
 * - 提供对称的 [invalidate]、[invalidateByPrefix]、[trimToSize] 与 [clear] 生命周期清理接口。
 */
class TemplateLruCache<V : Any>(
    maxEntries: Int = DEFAULT_MAX_ENTRIES,
    maxBytes: Long = DEFAULT_MAX_BYTES,
) {
    companion object {
        const val DEFAULT_MAX_ENTRIES: Int = 128
        const val DEFAULT_MAX_BYTES: Long = 32L * 1024L * 1024L
    }

    data class LoadedEntry<V : Any>(
        val value: V,
        val sizeBytes: Long,
        val fileModifiedMs: Long = 0L,
        val fileLength: Long = -1L,
    )

    private data class CacheNode<V : Any>(
        val value: V,
        val sizeBytes: Long,
        val fileModifiedMs: Long,
        val fileLength: Long,
    )

    val maxEntries: Int = maxEntries.coerceAtLeast(1)
    val maxBytes: Long = maxBytes.coerceAtLeast(1L)

    private val lock = Any()
    private val map = LinkedHashMap<String, CacheNode<V>>(16, 0.75f, true)
    private var totalBytes: Long = 0L
    private var hits: Long = 0L
    private var misses: Long = 0L
    private var evictions: Long = 0L
    private var invalidations: Long = 0L
    private var oversizedSkips: Long = 0L

    /**
     * 按键读取缓存。若传入了 [expectedModifiedMs] 或 [expectedFileLength] 且与缓存指纹不符，
     * 则自动失效该陈旧条目并返回 `null`。
     */
    fun get(
        key: String,
        expectedModifiedMs: Long? = null,
        expectedFileLength: Long? = null,
    ): V? = synchronized(lock) {
        if (key.isEmpty()) {
            misses++
            return null
        }
        val node = map[key]
        if (node == null) {
            misses++
            return null
        }
        val staleModified = expectedModifiedMs != null && node.fileModifiedMs != expectedModifiedMs
        val staleLength = expectedFileLength != null && node.fileLength != expectedFileLength
        if (staleModified || staleLength) {
            removeNodeLocked(key, countInvalidation = true)
            misses++
            return null
        }
        hits++
        node.value
    }

    /**
     * 写入条目并按 LRU 规则淘汰最久未使用项直至满足 [maxEntries] 与 [maxBytes]。
     * 若单条体积超过 [maxBytes]，则跳过入池并返回 `false`（不驱逐既有热缓存）。
     */
    fun put(
        key: String,
        value: V,
        sizeBytes: Long,
        fileModifiedMs: Long = 0L,
        fileLength: Long = -1L,
    ): Boolean = synchronized(lock) {
        if (key.isEmpty()) return false
        val safeSize = sizeBytes.coerceAtLeast(0L)
        if (safeSize > maxBytes) {
            oversizedSkips++
            // 若该 key 之前存在旧版本，需显式移除避免返回过期数据
            if (map.containsKey(key)) {
                removeNodeLocked(key, countInvalidation = true)
            }
            return false
        }
        val existing = map.remove(key)
        if (existing != null) {
            totalBytes = (totalBytes - existing.sizeBytes).coerceAtLeast(0L)
        }
        map[key] = CacheNode(
            value = value,
            sizeBytes = safeSize,
            fileModifiedMs = fileModifiedMs,
            fileLength = fileLength,
        )
        totalBytes += safeSize
        evictLocked(targetMaxEntries = maxEntries, targetMaxBytes = maxBytes)
        true
    }

    /**
     * 命中则直接返回；未命中或指纹过期时在锁外执行 [loader] 加载并尝试入池。
     */
    fun getOrPut(
        key: String,
        expectedModifiedMs: Long? = null,
        expectedFileLength: Long? = null,
        loader: () -> LoadedEntry<V>?,
    ): V? {
        get(key, expectedModifiedMs, expectedFileLength)?.let { return it }
        val loaded = loader() ?: return null
        put(
            key = key,
            value = loaded.value,
            sizeBytes = loaded.sizeBytes,
            fileModifiedMs = loaded.fileModifiedMs,
            fileLength = loaded.fileLength,
        )
        return loaded.value
    }

    /** 精确失效单个缓存键。 */
    fun invalidate(key: String): Boolean = synchronized(lock) {
        if (key.isEmpty()) return false
        removeNodeLocked(key, countInvalidation = true)
    }

    /** 按前缀批量失效（如删除或更新整个脚本目录时调用）。 */
    fun invalidateByPrefix(prefix: String): Int = synchronized(lock) {
        if (prefix.isEmpty()) return 0
        val keys = map.keys.filter { it.startsWith(prefix) }
        var removed = 0
        for (k in keys) {
            if (removeNodeLocked(k, countInvalidation = true)) {
                removed++
            }
        }
        removed
    }

    /** 主动收缩缓存至不超过 [targetBytes]（响应系统低内存回调）。 */
    fun trimToSize(targetBytes: Long): Int = synchronized(lock) {
        val safeTarget = targetBytes.coerceAtLeast(0L)
        evictLocked(targetMaxEntries = maxEntries, targetMaxBytes = safeTarget)
    }

    /** 对称清空全部缓存条目并归零字节占用（保留统计计数便于观测）。 */
    fun clear(): Int = synchronized(lock) {
        val count = map.size
        if (count > 0) {
            map.clear()
            totalBytes = 0L
            invalidations += count
        }
        count
    }

    fun stats(): TemplateCacheStats = synchronized(lock) {
        TemplateCacheStats(
            entries = map.size,
            totalBytes = totalBytes,
            maxEntries = maxEntries,
            maxBytes = maxBytes,
            hits = hits,
            misses = misses,
            evictions = evictions,
            invalidations = invalidations,
            oversizedSkips = oversizedSkips,
        )
    }

    private fun removeNodeLocked(key: String, countInvalidation: Boolean): Boolean {
        val removed = map.remove(key) ?: return false
        totalBytes = (totalBytes - removed.sizeBytes).coerceAtLeast(0L)
        if (countInvalidation) {
            invalidations++
        }
        return true
    }

    private fun evictLocked(targetMaxEntries: Int, targetMaxBytes: Long): Int {
        var evicted = 0
        val iterator = map.entries.iterator()
        while (iterator.hasNext() && (map.size > targetMaxEntries || totalBytes > targetMaxBytes)) {
            val eldest = iterator.next()
            iterator.remove()
            totalBytes = (totalBytes - eldest.value.sizeBytes).coerceAtLeast(0L)
            evictions++
            evicted++
        }
        return evicted
    }
}

/**
 * 全局共享的脚本模板文件字节 LRU 缓存（供模板读取、预览与视觉匹配复用）：
 * - 上限 128 项 / 32 MB；
 * - 与 `TemplateStore` 写/删/孤儿清理及 `MoonClickerApplication.onTrimMemory` 对称联动。
 */
object TemplateByteCache {
    const val MAX_SINGLE_TEMPLATE_BYTES: Long = 16L * 1024L * 1024L

    private val cache = TemplateLruCache<ByteArray>(
        maxEntries = TemplateLruCache.DEFAULT_MAX_ENTRIES,
        maxBytes = TemplateLruCache.DEFAULT_MAX_BYTES,
    )

    fun canonicalKey(file: File): String = runCatching {
        file.canonicalPath
    }.getOrElse { file.absolutePath }

    /**
     * 读取模板文件字节并走 LRU 缓存（带 `lastModified`/`length` 新鲜度校验与单文件 16MB 上限）。
     */
    fun readFile(file: File): ByteArray? {
        if (!file.isFile) return null
        val len = file.length()
        if (len <= 0L || len > MAX_SINGLE_TEMPLATE_BYTES) return null
        val key = canonicalKey(file)
        val mtime = file.lastModified()
        return cache.getOrPut(
            key = key,
            expectedModifiedMs = mtime,
            expectedFileLength = len,
        ) {
            try {
                val bytes = file.readBytes()
                if (bytes.size.toLong() > MAX_SINGLE_TEMPLATE_BYTES) {
                    null
                } else {
                    TemplateLruCache.LoadedEntry(
                        value = bytes,
                        sizeBytes = bytes.size.toLong(),
                        fileModifiedMs = mtime,
                        fileLength = bytes.size.toLong(),
                    )
                }
            } catch (e: IOException) {
                Timber.w(e, "TemplateByteCache failed to read template file: %s", file.name)
                null
            }
        }
    }

    fun invalidateFile(file: File): Boolean = cache.invalidate(canonicalKey(file))

    fun invalidateDir(dir: File): Int {
        val base = canonicalKey(dir).trimEnd(File.separatorChar) + File.separatorChar
        return cache.invalidateByPrefix(base)
    }

    fun trimToHalf(): Int {
        val current = cache.stats().totalBytes
        return cache.trimToSize(current / 2L)
    }

    fun clear(): Int = cache.clear()

    fun stats(): TemplateCacheStats = cache.stats()
}
