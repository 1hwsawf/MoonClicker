package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScriptOrganizationStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private fun fakeScript(id: String, name: String, description: String = ""): Script {
        val dir = File(tempFolder.root, id).apply { mkdirs() }
        return Script(
            id = id,
            name = name,
            description = description,
            dir = dir,
            display = null,
            uniqueId = id,
        )
    }

    @Test
    fun `pin, unpin, tag CRUD and persistence survive reload`() {
        val file = File(tempFolder.newFolder("org"), ScriptOrganizationStore.FILE_NAME)
        val store = ScriptOrganizationStore.forFile(file)

        // Pin & unpin symmetry
        assertTrue(store.togglePin("sgs", nowMs = 1000L))
        assertTrue(store.getEntry("sgs").pinned)
        assertEquals(1000L, store.getEntry("sgs").pinnedAtMs)

        // Tag normalization: trim, dedupe case-insensitively, collapse spaces
        val savedTags = store.setTags("sgs", listOf("  游戏 ", "日常", "游戏", "  ", "三国  杀"))
        assertEquals(listOf("游戏", "日常", "三国 杀"), savedTags)
        assertEquals(listOf("游戏", "日常", "三国 杀", "签到"), store.addTag("sgs", "签到"))
        assertEquals(listOf("游戏", "三国 杀", "签到"), store.removeTag("sgs", "日常"))

        // Reload from disk verifies atomic persistence
        val reloaded = ScriptOrganizationStore.forFile(file)
        assertTrue(reloaded.getEntry("sgs").pinned)
        assertEquals(1000L, reloaded.getEntry("sgs").pinnedAtMs)
        assertEquals(listOf("游戏", "三国 杀", "签到"), reloaded.getEntry("sgs").tags)

        // Unpin + remove all tags cleans up entry completely
        assertFalse(reloaded.togglePin("sgs"))
        assertEquals(emptyList<String>(), reloaded.setTags("sgs", emptyList()))
        assertFalse("sgs" in reloaded.entries.value)
        assertFalse(reloaded.removeScript("sgs"))
    }

    @Test
    fun `corrupt json file recovers cleanly to empty state and remains writable`() {
        val file = File(tempFolder.newFolder("corrupt"), ScriptOrganizationStore.FILE_NAME)
        file.writeText("{not valid json!!!", Charsets.UTF_8)

        val store = ScriptOrganizationStore.forFile(file)
        assertTrue(store.entries.value.isEmpty())

        store.setPinned("chess", true, nowMs = 2000L)
        val reloaded = ScriptOrganizationStore.forFile(file)
        assertTrue(reloaded.getEntry("chess").pinned)
    }

    @Test
    fun `filterAndSort prioritizes pinned scripts and matches name, id, description and tags`() {
        val file = File(tempFolder.newFolder("filter"), ScriptOrganizationStore.FILE_NAME)
        val store = ScriptOrganizationStore.forFile(file)

        val s1 = fakeScript("alpha_bot", "三国杀日常", "自动领取每日签到奖励")
        val s2 = fakeScript("chess_ai", "天天象棋皮卡鱼", "UCI 象棋引擎自动对弈")
        val s3 = fakeScript("video_tool", "短视频助手", "定时刷新脚本")
        val all = listOf(s1, s2, s3)

        store.setTags("alpha_bot", listOf("游戏", "签到"))
        store.setTags("chess_ai", listOf("游戏", "棋类"))
        store.setTags("video_tool", listOf("工具"))
        store.setPinned("alpha_bot", true, nowMs = 1000L)
        store.setPinned("video_tool", true, nowMs = 2000L)

        // Default order: most recently pinned first, then older pinned, then unpinned
        val sorted = ScriptOrganizationStore.filterAndSort(all, store.entries.value)
        assertEquals(listOf("video_tool", "alpha_bot", "chess_ai"), sorted.map { it.id })

        // Pinned only
        val pinnedOnly = ScriptOrganizationStore.filterAndSort(all, store.entries.value, pinnedOnly = true)
        assertEquals(listOf("video_tool", "alpha_bot"), pinnedOnly.map { it.id })

        // Tag filter
        val gameTagged = ScriptOrganizationStore.filterAndSort(all, store.entries.value, selectedTag = "游戏")
        assertEquals(listOf("alpha_bot", "chess_ai"), gameTagged.map { it.id })

        // Combined tag + pinnedOnly
        val pinnedGame = ScriptOrganizationStore.filterAndSort(all, store.entries.value, selectedTag = "游戏", pinnedOnly = true)
        assertEquals(listOf("alpha_bot"), pinnedGame.map { it.id })

        // Keyword search matches name, id, description, and tags
        assertEquals(listOf("chess_ai"), ScriptOrganizationStore.filterAndSort(all, store.entries.value, query = "皮卡鱼").map { it.id })
        assertEquals(listOf("chess_ai"), ScriptOrganizationStore.filterAndSort(all, store.entries.value, query = "CHESS_AI").map { it.id })
        assertEquals(listOf("alpha_bot"), ScriptOrganizationStore.filterAndSort(all, store.entries.value, query = "每日签到").map { it.id })
        assertEquals(listOf("chess_ai"), ScriptOrganizationStore.filterAndSort(all, store.entries.value, query = "棋类").map { it.id })

        // Available tags scoped to existing scripts
        assertEquals(listOf("工具", "棋类", "游戏", "签到"), store.allTags(setOf("alpha_bot", "chess_ai", "video_tool")))
        assertEquals(listOf("工具"), store.allTags(setOf("video_tool")))
    }
}
