package com.xaxaxax.moonclicker.script

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * 契约测试：验证 [ScriptVariableRepository] 的安全路径校验、规则校验、增删改查对称性与日志落盘。
 */
class ScriptVariableRepositoryTest {
    @get:Rule
    val temp = TemporaryFolder()

    private fun seedScript(root: File, id: String, source: String): File {
        val dir = File(root, id).apply { mkdirs() }
        File(dir, "script.json").writeText("""{"name":"$id","uniqueId":"$id-uid"}""")
        File(dir, "main.lua").writeText(source, Charsets.UTF_8)
        return dir
    }

    @Test
    fun `list set and remove variables round-trip with rule validation and audit logs`() {
        val root = temp.newFolder("scripts")
        val logStore = PersistentLogStore.forDirectory(temp.newFolder("logs"))
        seedScript(
            root,
            "afk",
            """
            -- @var move_time number min=100 max=5000 step=100 label="思考时间(ms)"
            local move_time = 1000
            -- @var side select options="auto,red,black" label="执子阵营"
            local side = "auto"
            log("start")
            """.trimIndent(),
        )

        val initial = ScriptVariableRepository.listVariables(root, "afk").getOrThrow()
        assertEquals(2, initial.size)
        assertEquals("1000", initial[0].value)

        // 原地更新，保留既有 min/max/label 约束
        val updated = ScriptVariableRepository.setVariable(
            scriptsRoot = root,
            scriptId = "afk",
            name = "move_time",
            value = "2500",
            logStore = logStore,
            sourceTag = "mcp",
        ).getOrThrow()
        assertEquals("2500", updated.value)
        assertEquals(100.0, updated.min!!, 0.001)
        assertEquals(5000.0, updated.max!!, 0.001)

        // 越界更新必须拦截且不污染文件
        val outOfRange = ScriptVariableRepository.setVariable(
            scriptsRoot = root,
            scriptId = "afk",
            name = "move_time",
            value = "9999",
            logStore = logStore,
        )
        assertTrue(outOfRange.isFailure)

        // 非法枚举项必须拦截
        val badOption = ScriptVariableRepository.setVariable(
            scriptsRoot = root,
            scriptId = "afk",
            name = "side",
            value = "blue",
            logStore = logStore,
        )
        assertTrue(badOption.isFailure)

        // 新增变量自动写入 @var 规则
        val created = ScriptVariableRepository.setVariable(
            scriptsRoot = root,
            scriptId = "afk",
            name = "auto_retry",
            value = "true",
            type = VarRuleType.BOOLEAN,
            label = "自动重试",
            logStore = logStore,
            sourceTag = "mcp",
        ).getOrThrow()
        assertEquals(VarRuleType.BOOLEAN, created.type)
        assertEquals("true", created.value)

        // 对称删除并验证持久回读
        val removed = ScriptVariableRepository.removeVariable(root, "afk", "auto_retry", logStore, "mcp")
        assertTrue(removed.isSuccess)
        val afterRemove = ScriptVariableRepository.listVariables(root, "afk").getOrThrow()
        assertEquals(listOf("move_time", "side"), afterRemove.map { it.name })
        assertEquals("2500", afterRemove.first { it.name == "move_time" }.value)

        // 删除不存在的变量返回明确错误
        assertTrue(ScriptVariableRepository.removeVariable(root, "afk", "non_existent", logStore).isFailure)

        // 校验审计日志落盘
        val logs = logStore.readLines("afk", limit = 20)
        assertTrue(logs.any { it.contains("[mcp] variable updated: move_time=2500") })
        assertTrue(logs.any { it.contains("[mcp] variable created: auto_retry=true") })
        assertTrue(logs.any { it.contains("[mcp] variable removed: auto_retry") })
    }

    @Test
    fun `rejects path traversal and unknown scripts`() {
        val root = temp.newFolder("scripts_sec")
        assertTrue(ScriptVariableRepository.listVariables(root, "../etc").isFailure)
        assertTrue(ScriptVariableRepository.setVariable(root, "../etc", "a", "1").isFailure)
        assertTrue(ScriptVariableRepository.removeVariable(root, "missing", "a").isFailure)
    }
}
