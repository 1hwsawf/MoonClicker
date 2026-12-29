package com.xaxaxax.moonclicker.vision

import com.xaxaxax.moonclicker.script.TemplateRoi
import com.xaxaxax.moonclicker.script.TemplateStore
import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * M1-8 模板缓存 LRU 上限淘汰、字节预算、文件新鲜度校验与 TemplateStore 对称失效契约测试。
 */
class TemplateLruCacheTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun entryCapEvictsLeastRecentlyUsedAndTracksStats() {
        val cache = TemplateLruCache<ByteArray>(maxEntries = 2, maxBytes = 1024L)
        assertTrue(cache.put("a", byteArrayOf(1), sizeBytes = 10))
        assertTrue(cache.put("b", byteArrayOf(2), sizeBytes = 10))

        // 访问 "a" 刷新其活跃度，此时 "b" 成为最久未使用项
        assertArrayEquals(byteArrayOf(1), cache.get("a"))

        // 写入 "c" 触发条目上限淘汰，应驱逐 "b" 而保留 "a"
        assertTrue(cache.put("c", byteArrayOf(3), sizeBytes = 10))
        assertNull(cache.get("b"))
        assertArrayEquals(byteArrayOf(1), cache.get("a"))
        assertArrayEquals(byteArrayOf(3), cache.get("c"))

        val stats = cache.stats()
        assertEquals(2, stats.entries)
        assertEquals(20L, stats.totalBytes)
        assertEquals(3L, stats.hits)
        assertEquals(1L, stats.misses)
        assertEquals(1L, stats.evictions)
    }

    @Test
    fun byteBudgetEvictsOldEntriesAndSkipsOversizedWithoutWipingCache() {
        val cache = TemplateLruCache<ByteArray>(maxEntries = 10, maxBytes = 100L)
        assertTrue(cache.put("k1", ByteArray(40), sizeBytes = 40L))
        assertTrue(cache.put("k2", ByteArray(40), sizeBytes = 40L))
        assertTrue(cache.put("k3", ByteArray(40), sizeBytes = 40L))

        // 40+40+40=120 > 100，应淘汰最老的 k1
        assertNull(cache.get("k1"))
        assertNotNull(cache.get("k2"))
        assertNotNull(cache.get("k3"))
        assertEquals(80L, cache.stats().totalBytes)

        // 单个超大条目（120B > 100B）不应清空 k2/k3
        assertFalse(cache.put("huge", ByteArray(120), sizeBytes = 120L))
        assertNotNull(cache.get("k2"))
        assertNotNull(cache.get("k3"))
        assertEquals(1L, cache.stats().oversizedSkips)

        // trimToSize 主动收缩至 40B，仅保留最新访问项
        val trimmed = cache.trimToSize(40L)
        assertEquals(1, trimmed)
        assertEquals(40L, cache.stats().totalBytes)
    }

    @Test
    fun fileFreshnessMismatchAutoInvalidatesAndPrefixClearWorks() {
        val cache = TemplateLruCache<String>(maxEntries = 8, maxBytes = 1024L)
        cache.put("s1/btn.png", "v1", sizeBytes = 16, fileModifiedMs = 1000L, fileLength = 100L)
        cache.put("s1/icon.png", "v1", sizeBytes = 16, fileModifiedMs = 1000L, fileLength = 100L)
        cache.put("s2/btn.png", "v1", sizeBytes = 16, fileModifiedMs = 1000L, fileLength = 100L)

        // 指纹匹配 -> 命中
        assertEquals("v1", cache.get("s1/btn.png", expectedModifiedMs = 1000L, expectedFileLength = 100L))
        // 文件被改写（mtime 或 length 变化）-> 自动失效返回 null
        assertNull(cache.get("s1/btn.png", expectedModifiedMs = 2000L, expectedFileLength = 100L))
        assertEquals(2, cache.stats().entries)

        // 按脚本前缀批量失效
        assertEquals(1, cache.invalidateByPrefix("s1/"))
        assertNull(cache.get("s1/icon.png"))
        assertEquals("v1", cache.get("s2/btn.png"))

        // 对称全量清空
        assertEquals(1, cache.clear())
        assertEquals(0, cache.stats().entries)
        assertEquals(0L, cache.stats().totalBytes)
    }

    @Test
    fun templateStoreWriteDeleteAndOrphanCleanupInvalidateSharedByteCache() {
        TemplateByteCache.clear()
        val scriptDir = tempFolder.newFolder("script_cache_test")
        val pngV1 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val pngV2 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 9, 8, 7, 6, 5)
        val roi = TemplateRoi(10, 20, 30, 40)

        val write1 = TemplateStore.write(scriptDir, "play.png", roi, pngV1)
        assertTrue(write1 is TemplateStore.WriteResult.Written)
        val imgFile = File(scriptDir, "play.png")

        // 首次读取走缓存
        assertArrayEquals(pngV1, TemplateByteCache.readFile(imgFile))
        val hitsBefore = TemplateByteCache.stats().hits
        assertArrayEquals(pngV1, TemplateByteCache.readFile(imgFile))
        assertEquals(hitsBefore + 1L, TemplateByteCache.stats().hits)

        // 覆写模板 -> TemplateStore 自动失效共享缓存，读取到最新内容
        val write2 = TemplateStore.write(scriptDir, "play.png", roi, pngV2, overwrite = true)
        assertTrue(write2 is TemplateStore.WriteResult.Written)
        assertArrayEquals(pngV2, TemplateByteCache.readFile(imgFile))

        // 删除模板 -> 自动失效共享缓存且文件不再可读
        assertEquals(TemplateStore.DeleteResult.Deleted, TemplateStore.delete(scriptDir, "play.png"))
        assertNull(TemplateByteCache.readFile(imgFile))

        // 孤儿图片清理 -> 自动失效共享缓存
        val orphanFile = File(scriptDir, "orphan.png")
        orphanFile.writeBytes(pngV1)
        assertArrayEquals(pngV1, TemplateByteCache.readFile(orphanFile))
        val cleanup = TemplateStore.cleanupOrphans(scriptDir, dryRun = false).getOrThrow()
        assertTrue("orphan.png" in cleanup.deletedFiles)
        assertNull(TemplateByteCache.readFile(orphanFile))

        TemplateByteCache.clear()
    }

    @Test
    fun concurrentAccessMaintainsConsistentByteAccounting() {
        val cache = TemplateLruCache<ByteArray>(maxEntries = 16, maxBytes = 1024L)
        val pool = Executors.newFixedThreadPool(4)
        try {
            val tasks = (0 until 4).map { worker ->
                Callable {
                    for (i in 0 until 200) {
                        val key = "w${worker}_k${i % 24}"
                        cache.put(key, ByteArray(32), sizeBytes = 32L)
                        cache.get(key)
                        if (i % 25 == 0) {
                            cache.invalidate("w${worker}_k${(i + 1) % 24}")
                        }
                        if (i % 80 == 0) {
                            cache.trimToSize(512L)
                        }
                    }
                }
            }
            pool.invokeAll(tasks).forEach { it.get() }
            val stats = cache.stats()
            assertTrue(stats.entries in 0..16)
            assertTrue(stats.totalBytes in 0L..1024L)
        } finally {
            pool.shutdownNow()
        }
    }
}
