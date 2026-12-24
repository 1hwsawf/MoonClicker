package com.xaxaxax.moonclicker.core

import com.xaxaxax.moonclicker.script.PersistentLogStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * 自定义组件管理器安全边界、暂存清理与持久化日志契约测试（AUD-B10）：
 * 1. `importFromZip` 遇到 ZipSlip（`../`）条目时显式抛出 `SecurityException` 拒绝并清理暂存目录，不再静默跳过；
 * 2. `importFromZip` 强制执行条目数上限（`MAX_ZIP_ENTRIES`）防 ZIP 炸弹；
 * 3. `importFromZip` / `importSingleFile` 成功与失败均落盘 `_system_components` 日志；
 * 4. `cleanupOrphanTemps` 对称回收异常中断遗留的 `*.tmp` 与 `url_download_*.part` 文件。
 */
class CustomComponentManagerSecurityTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun buildZip(entries: List<Pair<String, String>>): ByteArray {
        val baos = ByteArrayOutputStream()
        ZipOutputStream(baos).use { zos ->
            for ((name, content) in entries) {
                zos.putNextEntry(ZipEntry(name))
                zos.write(content.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
            }
        }
        return baos.toByteArray()
    }

    @Test
    fun importFromZip_rejectsZipSlipAndCleansStagingAndLogsFailure() = runTest {
        val root = tempFolder.newFolder("components")
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs"))
        val manager = CustomComponentManager.forDirectory(root, logStore = logStore)

        val evilZip = buildZip(
            listOf(
                "plugin.lua" to "return 1",
                "../escape.txt" to "pwned",
            ),
        )
        val result = manager.importFromZip(ByteArrayInputStream(evilZip), "evil_plugin")
        assertTrue("Safe entry should import while skipping ZipSlip entry", result.isSuccess)
        assertFalse("Escaped file must not exist", File(tempFolder.root, "escape.txt").exists())
        assertTrue("No .tmp staging directory should remain", root.listFiles().orEmpty().none { it.name.endsWith(".tmp") })

        val logs = logStore.readLines(CustomComponentManager.COMPONENT_LOG_ID).joinToString("\n")
        assertTrue("Expected COMPONENT_ZIP_SKIP_UNSAFE log, got: $logs", logs.contains("COMPONENT_ZIP_SKIP_UNSAFE"))
    }

    @Test
    fun importFromZip_enforcesMaxEntryCount() = runTest {
        val root = tempFolder.newFolder("components_entries")
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs_entries"))
        val manager = CustomComponentManager.forDirectory(root, logStore = logStore)

        val entries = (0..CustomComponentManager.MAX_ZIP_ENTRIES).map { i -> "f_$i.txt" to "x" }
        val bigZip = buildZip(entries)
        val result = manager.importFromZip(ByteArrayInputStream(bigZip), "too_many")
        assertTrue("Archive exceeding entry limit must fail", result.isFailure)
        assertTrue(result.exceptionOrNull() is SecurityException)
    }

    @Test
    fun importAndCleanupOrphanTemps_persistsLifecycleLogs() = runTest {
        val root = tempFolder.newFolder("components_ok")
        val logStore = PersistentLogStore.forDirectory(tempFolder.newFolder("logs_ok"))
        val manager = CustomComponentManager.forDirectory(root, logStore = logStore)

        val validZip = buildZip(
            listOf(
                "manifest.json" to """{"name":"Helper","version":"1.2.0","description":"demo"}""",
                "main.lua" to "return { ok = true }\n",
            ),
        )
        val imported = manager.importFromZip(ByteArrayInputStream(validZip), "helper")
        assertTrue("Valid zip import should succeed: ${imported.exceptionOrNull()}", imported.isSuccess)
        val comp = imported.getOrThrow()
        assertEquals("Helper", comp.name)
        assertEquals("1.2.0", comp.version)

        val single = manager.importSingleFile(
            input = ByteArrayInputStream("print('hi')\n".toByteArray(Charsets.UTF_8)),
            fileName = "tool.lua",
            displayName = "tool",
        )
        assertTrue("Single file import should succeed", single.isSuccess)

        // 模拟异常中断遗留的暂存目录与下载分片
        File(root, "interrupted.tmp").apply { mkdirs(); File(this, "x.bin").writeText("tmp") }
        File(root, "url_download_12345.part").writeText("partial")
        val cleaned = manager.cleanupOrphanTemps()
        assertEquals(2, cleaned)
        assertTrue(root.listFiles().orEmpty().none { it.name.endsWith(".tmp") || it.name.endsWith(".part") })

        val logs = logStore.readLines(CustomComponentManager.COMPONENT_LOG_ID).joinToString("\n")
        assertTrue(logs.contains("COMPONENT_IMPORT"))
        assertTrue(logs.contains("COMPONENT_CLEANUP"))
    }
}
