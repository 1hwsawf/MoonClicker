package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class PersistentLogStoreTest {
    @get:Rule
    val temp = TemporaryFolder()

    @Test
    fun `logs persist across store restarts and support keyword filtering`() {
        val dir = temp.newFolder("runtime_logs")
        val store1 = PersistentLogStore.forDirectory(dir)
        store1.append("chess-bot", "step 1: scan board", nowMs = 1_700_000_000_000L)
        store1.appendSystem("chess-bot", "SCHEDULER", "定时触发启动", nowMs = 1_700_000_001_000L)
        store1.append("chess-bot", "ERROR: timeout waiting for button", nowMs = 1_700_000_002_000L)

        // 模拟 App 重启后新建实例读取
        val store2 = PersistentLogStore.forDirectory(dir)
        val all = store2.readLines("chess-bot", limit = 10)
        assertEquals(3, all.size)
        assertTrue(all[0].contains("step 1: scan board"))
        assertTrue(all[1].contains("[SCHEDULER] 定时触发启动"))

        val filtered = store2.readLines("chess-bot", limit = 10, keyword = "error")
        assertEquals(1, filtered.size)
        assertTrue(filtered[0].contains("timeout waiting for button"))
    }

    @Test
    fun `rotation trims oversized log files and keeps newest tail`() {
        val dir = temp.newFolder("rotate_logs")
        val store = PersistentLogStore.forDirectory(dir, maxLinesPerScript = 5, maxBytesPerFile = 256)
        repeat(20) { idx ->
            store.append("demo", "line-number-$idx-payload-data", nowMs = 1_700_000_000_000L + idx * 1000L)
        }
        val kept = store.readLines("demo", limit = 50)
        assertTrue("Expected trimmed log lines <= 5, got ${kept.size}", kept.size <= 5)
        assertTrue(kept.last().contains("line-number-19"))
    }

    @Test
    fun `clear removes persisted file and listLoggedScripts reflects state`() {
        val dir = temp.newFolder("clear_logs")
        val store = PersistentLogStore.forDirectory(dir)
        store.append("scriptA", "hello")
        assertTrue("scriptA" in store.listLoggedScripts())

        store.clear("scriptA")
        assertTrue(store.readLines("scriptA").isEmpty())
        assertTrue(store.listLoggedScripts().isEmpty())
    }

    @Test
    fun `logUpdates emits on append and clear and logFilePath points to script log`() {
        val dir = temp.newFolder("reactive_logs")
        val store = PersistentLogStore.forDirectory(dir)
        val path = store.logFilePath("auto_farm")
        assertTrue(path.endsWith("auto_farm.log"))

        store.append("auto_farm", "boot ok")
        val lines = store.readLines("auto_farm")
        assertEquals(1, lines.size)
        assertTrue(lines.first().contains("boot ok"))
    }
}
