package com.xaxaxax.moonclicker.overlay

import com.xaxaxax.moonclicker.script.PersistentLogStore
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.xaxaxax.moonclicker.script.ScriptVariableRule
import com.xaxaxax.moonclicker.script.VarRuleType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FloatingParamFormControllerTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsesUiFormAndVarRulesWithTypeAliases() {
        val lua = """
            -- @var move_time number min=100 max=5000 step=100 label="思考时间"
            local move_time = 1000

            ui.form({
                { name = "auto_heal", type = "switch", label = "自动补血", default = true },
                { name = "retry_limit", type = "slider", label = "重试次数", min = 1, max = 10, step = 1, default = 3 },
                { name = "target_mode", type = "dropdown", label = "目标模式", options = {"boss", "mob", "all"}, default = "boss" },
                { name = "notify_tag", type = "text", label = "通知标签", default = "daily" },
            })
        """.trimIndent()

        val parsed = ScriptVariableRule.parse(lua)
        assertEquals(5, parsed.size)

        val byName = parsed.associateBy { it.name }
        assertEquals(VarRuleType.NUMBER, byName["move_time"]?.type)
        assertEquals(VarRuleType.BOOLEAN, byName["auto_heal"]?.type)
        assertEquals("true", byName["auto_heal"]?.value)
        assertEquals(VarRuleType.NUMBER, byName["retry_limit"]?.type)
        assertEquals(1.0, byName["retry_limit"]?.min)
        assertEquals(10.0, byName["retry_limit"]?.max)
        assertEquals("3", byName["retry_limit"]?.value)
        assertEquals(VarRuleType.SELECT, byName["target_mode"]?.type)
        assertEquals(listOf("boss", "mob", "all"), byName["target_mode"]?.options)
        assertEquals("boss", byName["target_mode"]?.value)
        assertEquals(VarRuleType.STRING, byName["notify_tag"]?.type)
        assertEquals("daily", byName["notify_tag"]?.value)
    }

    @Test
    fun editResetAndSavePersistsToLuaKvAndAuditLog() {
        val scriptsRoot = tempFolder.newFolder("scripts")
        val logsRoot = tempFolder.newFolder("logs")
        val scriptDir = File(scriptsRoot, "demo_form").apply { mkdirs() }
        val mainLua = File(scriptDir, "main.lua")
        mainLua.writeText(
            """
            -- @var speed slider min=1 max=5 step=1 label="速度档位"
            local speed = 2
            ui.form({
                { name = "auto_loot", type = "switch", label = "自动拾取", default = false },
                { name = "route", type = "dropdown", label = "路线", options = {"A", "B", "C"}, default = "A" },
            })
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val logStore = PersistentLogStore.forDirectory(logsRoot)
        val controller = FloatingParamFormController(scriptsRoot, logStore)
        assertTrue(controller.load("demo_form").isSuccess)
        assertEquals(3, controller.items.size)
        assertFalse(controller.hasUnsavedChanges())

        // 修改并验证钳位与草稿重置对称性
        controller.stepNumber("speed", +10)
        assertEquals("5", controller.items.first { it.name == "speed" }.value)
        controller.toggleBoolean("auto_loot")
        controller.cycleSelect("route")
        assertTrue(controller.hasUnsavedChanges())
        assertEquals(3, controller.dirtyCount())

        assertEquals(3, controller.resetDraft())
        assertFalse(controller.hasUnsavedChanges())
        assertEquals("2", controller.items.first { it.name == "speed" }.value)

        // 重新修改并落盘保存
        controller.stepNumber("speed", +2)
        controller.toggleBoolean("auto_loot")
        controller.cycleSelect("route")
        val saveRes = controller.saveAll()
        assertTrue(saveRes.isSuccess)
        assertEquals(3, saveRes.getOrNull())
        assertFalse(controller.hasUnsavedChanges())

        // 重新加载验证 main.lua 持久化
        val reloaded = FloatingParamFormController(scriptsRoot, logStore)
        assertTrue(reloaded.load("demo_form").isSuccess)
        val map = reloaded.items.associateBy { it.name }
        assertEquals("4", map["speed"]?.value)
        assertEquals("true", map["auto_loot"]?.value)
        assertEquals("B", map["route"]?.value)

        // 验证脚本私有 KV 实时同步，供运行中脚本 data.get 读取
        val kvFile = File(scriptDir, FloatingParamFormController.KV_FILE_NAME)
        assertTrue(kvFile.isFile)
        val kvObj = Json.parseToJsonElement(kvFile.readText(Charsets.UTF_8)).jsonObject
        assertEquals("4", kvObj["ui_param.speed"]?.jsonPrimitive?.content)
        assertEquals("true", kvObj["ui_param.auto_loot"]?.jsonPrimitive?.content)
        assertEquals("B", kvObj["ui_param.route"]?.jsonPrimitive?.content)

        // 验证落盘审计日志
        val logs = logStore.readLines("demo_form", 20)
        assertTrue(logs.any { it.contains("[floating] variable updated: speed=4") })
        assertTrue(logs.any { it.contains("[floating] variable updated: auto_loot=true") })
    }

    @Test
    fun rejectsTraversalScriptId() {
        val scriptsRoot = tempFolder.newFolder("scripts_bad")
        val controller = FloatingParamFormController(scriptsRoot)
        assertTrue(controller.load("../escape").isFailure)
    }
}
