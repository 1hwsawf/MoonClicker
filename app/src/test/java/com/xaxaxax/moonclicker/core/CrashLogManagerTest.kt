package com.xaxaxax.moonclicker.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CrashLogManagerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `writes structured crash log and lists newest first`() {
        val dir = tempFolder.newFolder("crash_logs")
        val manager = CrashLogManager(dir, maxFiles = 5)

        val f1 = manager.writeCrash(
            threadName = "main (id=1)",
            throwable = IllegalStateException("first failure"),
            appVersionName = "1.1.22",
            appVersionCode = 24,
            deviceSummary = "TestPhone / Android 15 (API 35) / arm64-v8a",
            nowMs = 1_700_000_001_000L,
        )
        val f2 = manager.writeCrash(
            threadName = "ScriptThread (id=42)",
            throwable = NullPointerException("second boom"),
            appVersionName = "1.1.22",
            appVersionCode = 24,
            deviceSummary = "TestPhone / Android 15 (API 35) / arm64-v8a",
            nowMs = 1_700_000_002_000L,
        )
        assertNotNull(f1)
        assertNotNull(f2)

        val list = manager.listCrashLogs()
        assertEquals(2, list.size)
        assertEquals(f2!!.name, list[0].fileName)
        assertTrue(list[0].summary.contains("NullPointerException"))
        assertTrue(list[0].summary.contains("second boom"))

        val content = manager.readCrashLog(list[0].fileName)
        assertNotNull(content)
        assertTrue(content!!.contains("App: 1.1.22 (24)"))
        assertTrue(content.contains("Thread: ScriptThread (id=42)"))
        assertTrue(content.contains("second boom"))
    }

    @Test
    fun `prunes old logs beyond maxFiles and blocks path traversal`() {
        val dir = tempFolder.newFolder("crash_logs_prune")
        val manager = CrashLogManager(dir, maxFiles = 3)

        for (i in 1..5) {
            manager.writeCrash(
                threadName = "t$i",
                throwable = RuntimeException("err-$i"),
                appVersionName = "1.1.22",
                appVersionCode = 24,
                deviceSummary = "Dev",
                nowMs = 1_700_000_000_000L + i * 1000L,
            )
        }

        val list = manager.listCrashLogs()
        assertEquals(3, list.size)
        assertTrue(list[0].summary.contains("err-5"))
        assertTrue(list[2].summary.contains("err-3"))

        assertNull(manager.readCrashLog("../secret.txt"))
        assertNull(manager.readCrashLog("sub/file.log"))

        assertEquals(3, manager.clearAll())
        assertTrue(manager.listCrashLogs().isEmpty())
    }
}
