package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScriptKvStoreTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun `persists typed JSON values across store restarts`() {
        val scriptDir = tempFolder.newFolder("script_xq")
        val globalDir = tempFolder.newFolder("global_files")

        val store1 = ScriptKvStore(scriptDir = scriptDir, globalBaseDir = globalDir)
        store1.setRaw(null, "count", "42")
        store1.setRaw(null, "ratio", "0.75")
        store1.setRaw(null, "enabled", "true")
        store1.setRaw(null, "name", "\"皮卡鱼 \\\"v2\\\"\"")
        store1.setRaw(null, "cfg", """{"depth":18,"tags":["fast","safe"]}""")

        // 模拟脚本重启：使用新实例从磁盘重新加载
        val store2 = ScriptKvStore(scriptDir = scriptDir, globalBaseDir = globalDir)
        assertEquals("42", store2.getRaw(null, "count"))
        assertEquals("0.75", store2.getRaw(null, "ratio"))
        assertEquals("true", store2.getRaw(null, "enabled"))
        assertEquals("\"皮卡鱼 \\\"v2\\\"\"", store2.getRaw(null, "name"))
        assertEquals("""{"depth":18,"tags":["fast","safe"]}""", store2.getRaw(null, "cfg"))
        assertTrue(store2.has(null, "cfg"))
        assertFalse(store2.has(null, "missing"))
        assertEquals(listOf("cfg", "count", "enabled", "name", "ratio"), store2.keys(null))
        // 确认无残留 .tmp 文件
        assertFalse(File(scriptDir, ".moonclicker_kv.json.tmp").exists())
    }

    @Test
    fun `isolates namespaces and sanitizes path traversal`() {
        val scriptDir = tempFolder.newFolder("script_a")
        val globalDir = tempFolder.newFolder("global_files")

        val store = ScriptKvStore(scriptDir = scriptDir, globalBaseDir = globalDir)
        store.setRaw(null, "token", "\"local_val\"")
        store.setRaw("shared_pool", "token", "\"shared_val\"")
        store.setRaw("../escape/evil", "k", "123")

        assertEquals("\"local_val\"", store.getRaw(null, "token"))
        assertEquals("\"shared_val\"", store.getRaw("shared_pool", "token"))
        assertEquals("123", store.getRaw("../escape/evil", "k"))

        // 验证路径被安全限制在 globalDir/kv 下
        val resolved = store.resolveFile("../escape/evil")!!
        assertTrue(resolved.canonicalPath.startsWith(File(globalDir, "kv").canonicalPath))
    }

    @Test
    fun `dispatch supports set get has remove keys all clear and callbacks`() {
        val scriptDir = tempFolder.newFolder("script_b")
        val globalDir = tempFolder.newFolder("global_files")
        val store = ScriptKvStore(scriptDir = scriptDir, globalBaseDir = globalDir)
        val removedNotified = mutableListOf<String>()

        val setResp = store.dispatch("set", null, "score", "100".toByteArray()).decodeToString()
        assertEquals("""{"ok":true}""", setResp)
        store.dispatch("set", null, "title", "\"hi\"".toByteArray())

        val getHit = store.dispatch("get", null, "score", null).decodeToString()
        assertEquals("""{"ok":true,"found":true,"value":100}""", getHit)

        val getMiss = store.dispatch("get", null, "none", null).decodeToString()
        assertEquals("""{"ok":true,"found":false}""", getMiss)

        val hasResp = store.dispatch("has", null, "score", null).decodeToString()
        assertEquals("""{"ok":true,"exists":true}""", hasResp)

        val keysResp = store.dispatch("keys", null, null, null).decodeToString()
        assertEquals("""{"ok":true,"keys":["score","title"]}""", keysResp)

        val allResp = store.dispatch("all", null, null, null).decodeToString()
        assertEquals("""{"ok":true,"data":{"score":100,"title":"hi"}}""", allResp)

        val rmResp = store.dispatch("remove", null, "score", null) { removedNotified += it }.decodeToString()
        assertEquals("""{"ok":true,"removed":true}""", rmResp)
        assertEquals(listOf("score"), removedNotified)
        assertNull(store.getRaw(null, "score"))

        val clearResp = store.dispatch("clear", null, null, null) { removedNotified += it }.decodeToString()
        assertEquals("""{"ok":true,"removed":1}""", clearResp)
        assertEquals(listOf("score", "title"), removedNotified)
        assertEquals(emptyList<String>(), store.keys(null))
    }

    @Test
    fun `recovers gracefully from corrupt json file`() {
        val scriptDir = tempFolder.newFolder("script_corrupt")
        File(scriptDir, ".moonclicker_kv.json").writeText("{corrupted-json", Charsets.UTF_8)

        val store = ScriptKvStore(scriptDir = scriptDir, globalBaseDir = null)
        assertEquals(emptyList<String>(), store.keys(null))
        store.setRaw(null, "fresh", "true")
        assertEquals("true", store.getRaw(null, "fresh"))
    }
}
