package com.xaxaxax.moonclicker.overlay

import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.workbench.DisplayScreenshot
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * AUD-B14 契约测试：覆盖 FloatingScreenshotStore 磁盘重启恢复、对称单条/全量删除与
 * 路径穿越拦截，以及 PersistentLogStore 残留临时文件清理与孤儿脚本日志回收（保护系统通道）。
 */
class StorageObservabilityAndSymmetryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun `floatingScreenshotStore reloads persisted screenshots after restart and cleans orphan temps`() {
        val dir = tmp.newFolder("shots_restart")
        val shotBytes = ByteArray(128) { i -> (i + 7).toByte() }
        val store1 = FloatingScreenshotStore.forDirectory(dir)
        val saved = store1.record(
            displayId = 2,
            shot = DisplayScreenshot(
                png = shotBytes,
                width = 1080,
                height = 1920,
                imageWidth = 540,
                imageHeight = 960,
            ),
        )
        // 制造一个中断残留的 .tmp 文件
        val orphanTmp = File(dir, "shot_20260101_000000_000_d0.png.tmp").apply { writeText("partial") }
        assertTrue(orphanTmp.exists())

        // 模拟 App 重启：创建新实例应自动清理 .tmp 并从磁盘恢复历史截屏
        val store2 = FloatingScreenshotStore.forDirectory(dir)
        assertFalse(orphanTmp.exists())
        assertEquals(1, store2.list().size)
        val restored = store2.getById(saved.id)
        assertNotNull(restored)
        assertEquals(2, restored!!.displayId)
        assertArrayEquals(shotBytes, restored.png)
        assertEquals(shotBytes.size.toLong(), store2.memoryBytes())
    }

    @Test
    fun `floatingScreenshotStore deleteById and clearAll symmetrically remove memory and disk`() {
        val dir = tmp.newFolder("shots_delete")
        val store = FloatingScreenshotStore.forDirectory(dir)
        val s1 = store.record(0, DisplayScreenshot(ByteArray(64) { 1 }, 100, 100, 100, 100))
        Thread.sleep(5L)
        val s2 = store.record(1, DisplayScreenshot(ByteArray(96) { 2 }, 100, 100, 100, 100))

        // 拦截非法路径穿越 ID
        assertFalse(store.deleteById("../escape"))
        assertFalse(store.deleteById("a/b"))
        assertFalse(store.deleteById(""))

        // 单条删除同步释放内存与磁盘
        assertTrue(store.deleteById(s1.id))
        assertNull(store.getById(s1.id))
        assertFalse(File(s1.filePath).exists())
        assertEquals(96L, store.memoryBytes())
        assertEquals(1, store.list().size)

        // 全量清空同步移除剩余内存与磁盘文件
        val clearedDisk = store.clearAll()
        assertEquals(1, clearedDisk)
        assertEquals(0, store.list().size)
        assertEquals(0L, store.memoryBytes())
        assertFalse(File(s2.filePath).exists())
    }

    @Test
    fun `persistentLogStore clear removes tmp and pruneOrphans preserves system channels`() {
        val dir = tmp.newFolder("logs_symmetry")
        val store = PersistentLogStore.forDirectory(dir)

        store.append("active_script", "hello active")
        store.append("deleted_script", "hello deleted")
        store.appendSystem("_system_boot", "BOOT", "boot ok")
        store.appendSystem("_system_components", "COMPONENT", "comp ok")

        val clearTmp = File(dir, "active_script.log.tmp").apply { writeText("partial") }
        val orphanTmp = File(dir, "stale.log.tmp").apply { writeText("stale") }

        // pruneOrphans 应删除 deleted_script.log 和 stale.log.tmp，保留 active_script 与 _system_*
        val pruned = store.pruneOrphans(setOf("active_script"))
        assertEquals(2, pruned)
        assertFalse(File(dir, "deleted_script.log").exists())
        assertFalse(orphanTmp.exists())
        assertEquals(1, store.readLines("active_script").size)
        assertEquals(1, store.readLines("_system_boot").size)
        assertEquals(1, store.readLines("_system_components").size)

        // clear(active_script) 应同步清理 .log 和 .log.tmp
        assertTrue(clearTmp.exists())
        store.clear("active_script")
        assertFalse(clearTmp.exists())
        assertTrue(store.readLines("active_script").isEmpty())

        // cleanupOrphanTemps 精准清理遗留 .tmp
        val extraTmp = File(dir, "_system_boot.log.tmp").apply { writeText("leftover") }
        assertEquals(1, store.cleanupOrphanTemps())
        assertFalse(extraTmp.exists())
        assertEquals(1, store.readLines("_system_boot").size)
    }
}
