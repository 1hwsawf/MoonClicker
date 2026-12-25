package com.xaxaxax.moonclicker.script

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import timber.log.Timber
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * M3-12 脚本生命周期钩子事件类型（对称覆盖暂停/恢复与停止/异常退出）。
 */
enum class LifecycleHookEvent(val token: String, val stateValue: String) {
    ON_PAUSE("on_pause", "paused"),
    ON_RESUME("on_resume", "running"),
    ON_STOP("on_stop", "stopped"),
    ON_ERROR("on_error", "error");

    companion object {
        fun fromToken(token: String): LifecycleHookEvent? =
            entries.firstOrNull { it.token.equals(token.trim(), ignoreCase = true) }
    }
}

/**
 * 生命周期钩子支持的原子动作。
 */
enum class LifecycleHookAction(val token: String) {
    NOTIFY("notify"),
    WEBHOOK("webhook"),
    KV_SET("kv_set"),
    KV_CLEAR("kv_clear"),
    LOG("log");

    companion object {
        fun fromToken(token: String): LifecycleHookAction? =
            entries.firstOrNull { it.token.equals(token.trim(), ignoreCase = true) }
    }
}

data class LifecycleHookRule(
    val event: LifecycleHookEvent,
    val action: LifecycleHookAction,
    val params: Map<String, String> = emptyMap(),
)

data class LifecycleHookContext(
    val scriptId: String,
    val scriptName: String,
    val scriptDir: File,
    val event: LifecycleHookEvent,
    val reason: String = "",
    val errorMessage: String = "",
    val durationMs: Long = 0L,
    val timestampMs: Long = System.currentTimeMillis(),
)

data class LifecycleHookDispatchReport(
    val event: LifecycleHookEvent,
    val matchedRules: Int,
    val succeeded: Int,
    val failed: Int,
    val kvSynced: Boolean,
)

/**
 * 从脚本 `main.lua` 解析声明式生命周期钩子规则：
 * - 完整写法：`-- @hook on_stop notify title="{{script}} 已停止" text="原因: {{reason}}"`
 * - 快捷写法：`-- @on_error webhook url="https://example.com/hook" message="异常: {{error}}"`
 * - 清理写法：`-- @on_stop kv_clear keys="session_lock,temp_flag"`
 */
object ScriptLifecycleHookParser {
    private val FULL_HOOK_REGEX =
        Regex("""^\s*--\s*@hook\s+(on_pause|on_resume|on_stop|on_error)\s+([A-Za-z_]+)(.*)$""", RegexOption.IGNORE_CASE)
    private val SHORT_HOOK_REGEX =
        Regex("""^\s*--\s*@(on_pause|on_resume|on_stop|on_error)\s+([A-Za-z_]+)(.*)$""", RegexOption.IGNORE_CASE)
    private val ATTR_REGEX = Regex("""([A-Za-z_][A-Za-z0-9_]*)=(?:"([^"]*)"|'([^']*)'|(\S+))""")

    fun parse(source: String): List<LifecycleHookRule> {
        val rules = ArrayList<LifecycleHookRule>()
        for (line in source.lines()) {
            val match = FULL_HOOK_REGEX.matchEntire(line) ?: SHORT_HOOK_REGEX.matchEntire(line) ?: continue
            val event = LifecycleHookEvent.fromToken(match.groupValues[1]) ?: continue
            val action = LifecycleHookAction.fromToken(match.groupValues[2]) ?: continue
            val attrs = LinkedHashMap<String, String>()
            for (m in ATTR_REGEX.findAll(match.groupValues[3])) {
                val key = m.groupValues[1].lowercase()
                val value = m.groupValues[2].ifEmpty { m.groupValues[3].ifEmpty { m.groupValues[4] } }
                attrs[key] = value
            }
            rules += LifecycleHookRule(event = event, action = action, params = attrs)
        }
        return rules
    }

    fun renderTemplate(template: String, ctx: LifecycleHookContext): String {
        val durationSec = (ctx.durationMs / 1000L).coerceAtLeast(0L).toString()
        return template
            .replace("{{script}}", ctx.scriptName)
            .replace("{{script_id}}", ctx.scriptId)
            .replace("{{event}}", ctx.event.token)
            .replace("{{reason}}", ctx.reason)
            .replace("{{error}}", ctx.errorMessage)
            .replace("{{duration_s}}", durationSec)
    }
}

/**
 * 脚本生命周期钩子执行器（纯 JVM 可测）：
 * 1. 每次生命周期变更均原子写入 `<scriptDir>/.moonclicker_kv.json` 中的 `_lifecycle.*` 状态快照，
 *    供脚本在恢复或下次启动时通过 `data.get("_lifecycle.last_reason")` 感知历史状态；
 * 2. 逐条执行匹配的 `notify` / `webhook` / `kv_set` / `kv_clear` / `log` 钩子，单条失败严格隔离，
 *    并向 [PersistentLogStore] 落盘审计记录。
 */
class ScriptLifecycleHookDispatcher(
    private val logStore: PersistentLogStore? = null,
    private val onNotify: (title: String, text: String) -> Unit = { _, _ -> },
    private val webhookSender: (url: String, jsonBody: String) -> Result<Int> = ::defaultWebhookPost,
) {
    fun dispatch(ctx: LifecycleHookContext): LifecycleHookDispatchReport {
        val kvSynced = syncLifecycleSnapshot(ctx)
        val mainFile = File(ctx.scriptDir, "main.lua")
        val source = if (mainFile.isFile) {
            runCatching { mainFile.readText(Charsets.UTF_8) }
                .onFailure { Timber.w(it, "Failed to read main.lua for lifecycle hooks: %s", ctx.scriptId) }
                .getOrDefault("")
        } else {
            ""
        }
        val matched = ScriptLifecycleHookParser.parse(source).filter { it.event == ctx.event }
        if (matched.isEmpty()) {
            return LifecycleHookDispatchReport(
                event = ctx.event,
                matchedRules = 0,
                succeeded = 0,
                failed = 0,
                kvSynced = kvSynced,
            )
        }

        var succeeded = 0
        var failed = 0
        for (rule in matched) {
            val result = executeRule(rule, ctx)
            if (result.isSuccess) {
                succeeded++
            } else {
                failed++
                val err = result.exceptionOrNull()?.message ?: "unknown error"
                Timber.w("Lifecycle hook failed: script=%s event=%s action=%s err=%s", ctx.scriptId, ctx.event.token, rule.action.token, err)
                logStore?.appendSystem(ctx.scriptId, "HOOK", "${ctx.event.token}/${rule.action.token} 失败: $err")
            }
        }
        logStore?.appendSystem(
            ctx.scriptId,
            "HOOK",
            "执行 ${ctx.event.token} 钩子完成 (成功=$succeeded, 失败=$failed)",
        )
        return LifecycleHookDispatchReport(
            event = ctx.event,
            matchedRules = matched.size,
            succeeded = succeeded,
            failed = failed,
            kvSynced = kvSynced,
        )
    }

    private fun executeRule(rule: LifecycleHookRule, ctx: LifecycleHookContext): Result<Unit> = runCatching {
        when (rule.action) {
            LifecycleHookAction.NOTIFY -> {
                val title = ScriptLifecycleHookParser.renderTemplate(
                    rule.params["title"] ?: "${ctx.scriptName} (${ctx.event.token})",
                    ctx,
                )
                val text = ScriptLifecycleHookParser.renderTemplate(
                    rule.params["text"] ?: rule.params["message"] ?: ctx.errorMessage.ifBlank { ctx.reason.ifBlank { ctx.event.token } },
                    ctx,
                )
                onNotify(title, text)
            }

            LifecycleHookAction.WEBHOOK -> {
                val rawUrl = rule.params["url"]?.trim().orEmpty()
                if (!rawUrl.startsWith("http://", ignoreCase = true) && !rawUrl.startsWith("https://", ignoreCase = true)) {
                    throw IllegalArgumentException("Webhook URL 仅允许 http/https 协议: $rawUrl")
                }
                val msg = ScriptLifecycleHookParser.renderTemplate(
                    rule.params["message"] ?: rule.params["text"] ?: "${ctx.scriptName}: ${ctx.event.token}",
                    ctx,
                )
                val payload = JsonObject(
                    mapOf(
                        "script_id" to JsonPrimitive(ctx.scriptId),
                        "script_name" to JsonPrimitive(ctx.scriptName),
                        "event" to JsonPrimitive(ctx.event.token),
                        "reason" to JsonPrimitive(ctx.reason),
                        "error" to JsonPrimitive(ctx.errorMessage),
                        "duration_ms" to JsonPrimitive(ctx.durationMs),
                        "message" to JsonPrimitive(msg),
                        "timestamp_ms" to JsonPrimitive(ctx.timestampMs),
                    ),
                ).toString()
                val res = webhookSender(rawUrl, payload)
                if (res.isFailure) {
                    throw res.exceptionOrNull() ?: IllegalStateException("Webhook 请求失败")
                }
            }

            LifecycleHookAction.KV_SET -> {
                val key = rule.params["key"]?.trim().orEmpty()
                if (key.isEmpty()) throw IllegalArgumentException("kv_set 缺少 key 参数")
                val value = ScriptLifecycleHookParser.renderTemplate(rule.params["value"].orEmpty(), ctx)
                mutateKv(ctx.scriptDir) { map ->
                    map[key] = JsonPrimitive(value)
                }
            }

            LifecycleHookAction.KV_CLEAR -> {
                val keysRaw = rule.params["keys"] ?: rule.params["key"] ?: ""
                val keys = keysRaw.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                if (keys.isEmpty()) throw IllegalArgumentException("kv_clear 缺少 key/keys 参数")
                mutateKv(ctx.scriptDir) { map ->
                    keys.forEach { map.remove(it) }
                }
            }

            LifecycleHookAction.LOG -> {
                val msg = ScriptLifecycleHookParser.renderTemplate(
                    rule.params["message"] ?: rule.params["text"] ?: "${ctx.event.token}: ${ctx.reason}",
                    ctx,
                )
                logStore?.appendSystem(ctx.scriptId, "HOOK", msg)
            }
        }
    }

    private fun syncLifecycleSnapshot(ctx: LifecycleHookContext): Boolean {
        if (!ctx.scriptDir.isDirectory) return false
        return runCatching {
            mutateKv(ctx.scriptDir) { map ->
                map["_lifecycle.state"] = JsonPrimitive(ctx.event.stateValue)
                map["_lifecycle.last_event"] = JsonPrimitive(ctx.event.token)
                map["_lifecycle.last_reason"] = JsonPrimitive(ctx.reason)
                map["_lifecycle.last_error"] = JsonPrimitive(ctx.errorMessage)
                map["_lifecycle.last_timestamp_ms"] = JsonPrimitive(ctx.timestampMs)
            }
            true
        }.onFailure {
            Timber.w(it, "Failed to sync lifecycle KV snapshot for %s", ctx.scriptId)
        }.getOrDefault(false)
    }

    private fun mutateKv(scriptDir: File, mutator: (LinkedHashMap<String, JsonElement>) -> Unit) {
        synchronized(kvLockFor(scriptDir)) {
            val kvFile = File(scriptDir, KV_FILE_NAME)
            val merged = LinkedHashMap<String, JsonElement>()
            if (kvFile.isFile) {
                runCatching {
                    val parsed = Json.parseToJsonElement(kvFile.readText(Charsets.UTF_8)).jsonObject
                    merged.putAll(parsed)
                }.onFailure {
                    Timber.w(it, "Corrupted script KV file %s, rebuilding clean snapshot", kvFile.path)
                }
            }
            mutator(merged)
            val encoded = JsonObject(merged).toString()
            val tmp = File(scriptDir, "$KV_FILE_NAME.tmp")
            try {
                tmp.writeText(encoded, Charsets.UTF_8)
                if (!tmp.renameTo(kvFile)) {
                    kvFile.writeText(encoded, Charsets.UTF_8)
                    tmp.delete()
                }
            } catch (e: IOException) {
                runCatching { tmp.delete() }
                    .onFailure { Timber.w(it, "Failed to cleanup temp KV file %s", tmp.name) }
                throw e
            }
        }
    }

    companion object {
        const val KV_FILE_NAME = ".moonclicker_kv.json"
        private const val WEBHOOK_TIMEOUT_MS = 3_000
        private val kvLocks = ConcurrentHashMap<String, Any>()

        private fun kvLockFor(scriptDir: File): Any {
            val key = runCatching { scriptDir.canonicalPath }.getOrDefault(scriptDir.absolutePath)
            return kvLocks.computeIfAbsent(key) { Any() }
        }

        /** 回收异常中断遗留的 `.moonclicker_kv.json.tmp` 孤儿临时文件。 */
        fun cleanupOrphanTemps(scriptDir: File): Int {
            if (!scriptDir.isDirectory) return 0
            synchronized(kvLockFor(scriptDir)) {
                val tmp = File(scriptDir, "$KV_FILE_NAME.tmp")
                if (!tmp.isFile) return 0
                return if (runCatching { tmp.delete() }.getOrDefault(false)) 1 else 0
            }
        }

        fun defaultWebhookPost(url: String, jsonBody: String): Result<Int> = runCatching {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = WEBHOOK_TIMEOUT_MS
                readTimeout = WEBHOOK_TIMEOUT_MS
                instanceFollowRedirects = false
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=utf-8")
            }
            try {
                conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                if (code !in 200..299) {
                    throw IllegalStateException("HTTP $code")
                }
                code
            } finally {
                conn.disconnect()
            }
        }
    }
}
