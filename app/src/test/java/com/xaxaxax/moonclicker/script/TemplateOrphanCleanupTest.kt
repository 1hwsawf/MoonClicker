package com.xaxaxax.moonclicker.script

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class TemplateOrphanCleanupTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun scanAndCleanupOrphans_preservesRegisteredAndLuaReferencedImages() {
        val scriptsRoot = tempFolder.newFolder("scripts")
        val scriptDir = File(scriptsRoot, "demo_script").apply { mkdirs() }

        // 1. 合法注册模板 (templates.json + PNG)
        val writeRes = TemplateStore.write(
            scriptDir = scriptDir,
            name = "registered_btn.png",
            roi = TemplateRoi(10, 20, 40, 40),
            pngBytes = byteArrayOf(1, 2, 3, 4),
        )
        assertTrue(writeRes is TemplateStore.WriteResult.Written)

        // 2. 未在 templates.json 登记但被 Lua 代码引用的图片 -> 应受保护不误删
        File(scriptDir, "lua_ref.png").writeBytes(byteArrayOf(5, 6, 7))
        File(scriptDir, "main.lua").writeText("""local p = vision.find_image("lua_ref.png", 0.85)""")

        // 3. 真正的孤儿图片（既不在 templates.json 也不在任何 Lua 中）
        val orphan1 = File(scriptDir, "unused_old.png").apply { writeBytes(ByteArray(128) { 9 }) }
        val subDir = File(scriptDir, "assets").apply { mkdirs() }
        val orphan2 = File(subDir, "stray.jpg").apply { writeBytes(ByteArray(64) { 8 }) }

        // 4. 失效的 templates.json 条目（磁盘文件已丢失）
        TemplateStore.write(
            scriptDir = scriptDir,
            name = "ghost_tpl.png",
            roi = TemplateRoi(0, 0, 10, 10),
            pngBytes = byteArrayOf(1, 1),
        )
        assertTrue(File(scriptDir, "ghost_tpl.png").delete())

        // Dry-run 扫描：只报告，不删除任何文件
        val dryReport = ScriptAssetRepository.cleanupOrphanTemplates(
            scriptsRoot = scriptsRoot,
            scriptId = "demo_script",
            dryRun = true,
            pruneStaleMeta = true,
        ).getOrThrow()

        assertTrue(dryReport.dryRun)
        assertEquals(listOf("assets/stray.jpg", "unused_old.png"), dryReport.orphanFiles.map { it.name })
        assertEquals(listOf("ghost_tpl.png"), dryReport.staleMetaEntries)
        assertTrue(dryReport.deletedFiles.isEmpty())
        assertTrue(orphan1.exists())
        assertTrue(orphan2.exists())

        // 正式清理：删除孤儿图 + 修剪失效 templates.json 条目，保留合法模板和 Lua 引用图
        val cleanReport = ScriptAssetRepository.cleanupOrphanTemplates(
            scriptsRoot = scriptsRoot,
            scriptId = "demo_script",
            dryRun = false,
            pruneStaleMeta = true,
        ).getOrThrow()

        assertFalse(cleanReport.dryRun)
        assertEquals(listOf("assets/stray.jpg", "unused_old.png"), cleanReport.deletedFiles)
        assertEquals(192L, cleanReport.reclaimedBytes)
        assertEquals(listOf("ghost_tpl.png"), cleanReport.prunedStaleEntries)
        assertTrue(cleanReport.failedFiles.isEmpty())

        assertFalse(orphan1.exists())
        assertFalse(orphan2.exists())
        assertTrue(File(scriptDir, "registered_btn.png").exists())
        assertTrue(File(scriptDir, "lua_ref.png").exists())

        // 校验 templates.json 仅剩合法模板
        val remainingMeta = TemplateStore.list(scriptDir)
        assertEquals(setOf("registered_btn.png"), remainingMeta.keys)

        // 二次扫描应全部归零
        val afterScan = ScriptAssetRepository.scanOrphanTemplates(scriptsRoot, "demo_script").getOrThrow()
        assertTrue(afterScan.orphanFiles.isEmpty())
        assertTrue(afterScan.staleMetaEntries.isEmpty())
    }

    @Test
    fun cleanupOrphans_failsLoudlyOnCorruptedMetaAndRejectsPathTraversal() {
        val scriptsRoot = tempFolder.newFolder("scripts_bad")
        val scriptDir = File(scriptsRoot, "bad_script").apply { mkdirs() }
        val img = File(scriptDir, "keep_me.png").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        File(scriptDir, TemplateStore.META_FILE).writeText("{ corrupted json !!!")

        val res = TemplateStore.cleanupOrphans(scriptDir, dryRun = false)
        assertTrue(res.isFailure)
        assertTrue("损坏的 templates.json 下绝不能误删图片", img.exists())

        val traversal = ScriptAssetRepository.cleanupOrphanTemplates(scriptsRoot, "../escape", dryRun = false)
        assertTrue(traversal.isFailure)
    }
}
