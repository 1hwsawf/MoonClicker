package com.xaxaxax.moonclicker.script

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ScriptLifecycleHooksTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    @Test
    fun parsesFullAndShorthandHooksAndRendersTemplates() {
        val lua = """
            -- @hook on_pause log message="已暂停 {{script}}"
            -- @on_stop notify title="{{script}} 停止" text="原因={{reason}} 耗时={{duration_s}}s"
            -- @on_error webhook url="https://example.com/alert" message="出错: {{error}}"
            -- @on_stop kv_clear keys="lock_key, temp_key"
            log("hello")
        """.trimIndent()

        val rules = ScriptLifecycleHookParser.parse(lua)
        assertEquals(4, rules.size)
        assertEquals(LifecycleHookEvent.ON_PAUSE, rules[0].event)
        assertEquals(LifecycleHookAction.LOG, rules[0].action)
        assertEquals(LifecycleHookEvent.ON_STOP, rules[1].event)
        assertEquals(LifecycleHookAction.NOTIFY, rules[1].action)
        assertEquals(LifecycleHookEvent.ON_ERROR, rules[2].event)
        assertEquals(LifecycleHookAction.WEBHOOK, rules[2].action)
        assertEquals(LifecycleHookEvent.ON_STOP, rules[3].event)
        assertEquals(LifecycleHookAction.KV_CLEAR, rules[3].action)

        val rendered = ScriptLifecycleHookParser.renderTemplate(
            "{{script}}({{event}}): {{reason}} / {{error}} / {{duration_s}}s",
            LifecycleHookContext(
                scriptId = "demo",
                scriptName = "日常脚本",
                scriptDir = tempFolder.root,
                event = LifecycleHookEvent.ON_ERROR,
                reason = "异常崩溃",
                errorMessage = "nil value",
                durationMs = 12_400L,
            ),
        )
        assertEquals("日常脚本(on_error): 异常崩溃 / nil value / 12s", rendered)
    }

    @Test
    fun dispatchesStopErrorAndPauseHooksWithKvCleanupAndIsolation() {
        val scriptDir = tempFolder.newFolder("script_hooks")
        val logsDir = tempFolder.newFolder("logs_hooks")
        File(scriptDir, "main.lua").writeText(
            """
            -- @on_pause kv_set key="session_lock" value="held"
            -- @on_stop kv_clear keys="session_lock"
            -- @on_stop notify title="{{script}} 已结束" text="原因:{{reason}}"
            -- @on_error webhook url="file:///etc/passwd" message="bad"
            -- @on_error webhook url="https://hooks.example.com/notify" message="崩溃:{{error}}"
            """.trimIndent(),
            Charsets.UTF_8,
        )

        val notifications = mutableListOf<Pair<String, String>>()
        val webhooks = mutableListOf<Pair<String, String>>()
        val logStore = PersistentLogStore.forDirectory(logsDir)
        val dispatcher = ScriptLifecycleHookDispatcher(
            logStore = logStore,
            onNotify = { title, text -> notifications += title to text },
            webhookSender = { url, body ->
                webhooks += url to body
                Result.success(200)
            },
        )

        // 1. 触发 on_pause：写入 session_lock
        val pauseReport = dispatcher.dispatch(
            LifecycleHookContext(
                scriptId = "s1",
                scriptName = "挂机任务",
                scriptDir = scriptDir,
                event = LifecycleHookEvent.ON_PAUSE,
                reason = "手动暂停",
            ),
        )
        assertTrue(pauseReport.kvSynced)
        assertEquals(1, pauseReport.succeeded)
        val kvAfterPause = Json.parseToJsonElement(File(scriptDir, ScriptLifecycleHookDispatcher.KV_FILE_NAME).readText()).jsonObject
        assertEquals("held", kvAfterPause["session_lock"]?.jsonPrimitive?.content)
        assertEquals("paused", kvAfterPause["_lifecycle.state"]?.jsonPrimitive?.content)

        // 2. 触发 on_error：非法 file:// 协议被拦截但不阻断后续 https webhook
        val errReport = dispatcher.dispatch(
            LifecycleHookContext(
                scriptId = "s1",
                scriptName = "挂机任务",
                scriptDir = scriptDir,
                event = LifecycleHookEvent.ON_ERROR,
                reason = "异常崩溃",
                errorMessage = "stack overflow",
            ),
        )
        assertEquals(2, errReport.matchedRules)
        assertEquals(1, errReport.succeeded)
        assertEquals(1, errReport.failed)
        assertEquals(1, webhooks.size)
        assertEquals("https://hooks.example.com/notify", webhooks[0].first)
        assertTrue(webhooks[0].second.contains("stack overflow"))

        // 3. 触发 on_stop：对称清理 session_lock 并发送系统通知
        val stopReport = dispatcher.dispatch(
            LifecycleHookContext(
                scriptId = "s1",
                scriptName = "挂机任务",
                scriptDir = scriptDir,
                event = LifecycleHookEvent.ON_STOP,
                reason = "手动停止",
                durationMs = 5_000L,
            ),
        )
        assertEquals(2, stopReport.succeeded)
        assertEquals(0, stopReport.failed)
        assertEquals(listOf("挂机任务 已结束" to "原因:手动停止"), notifications)

        val kvAfterStop = Json.parseToJsonElement(File(scriptDir, ScriptLifecycleHookDispatcher.KV_FILE_NAME).readText()).jsonObject
        assertFalse("on_stop 应已对称清理 session_lock", kvAfterStop.containsKey("session_lock"))
        assertEquals("stopped", kvAfterStop["_lifecycle.state"]?.jsonPrimitive?.content)
        assertEquals("手动停止", kvAfterStop["_lifecycle.last_reason"]?.jsonPrimitive?.content)

        val logs = logStore.readLines("s1", 30)
        assertTrue(logs.any { it.contains("[HOOK]") && it.contains("仅允许 http/https 协议") })
        assertTrue(logs.any { it.contains("[HOOK]") && it.contains("执行 on_stop 钩子完成") })
    }
}
