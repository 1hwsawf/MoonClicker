package com.xaxaxax.moonclicker.overlay

import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.SafePath
import com.xaxaxax.moonclicker.script.ScriptStore
import com.xaxaxax.moonclicker.script.ScriptVariable
import com.xaxaxax.moonclicker.script.ScriptVariableRepository
import com.xaxaxax.moonclicker.script.ScriptVariableRule
import com.xaxaxax.moonclicker.script.VarRuleType
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import timber.log.Timber
import java.io.File
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * M3-13 悬浮窗即时调参表单控制器（纯 JVM 可测）：
 * - 统一复用 [ScriptVariableRepository] 与 [ScriptVariableRule]，同时支持 `-- @var` 与 `ui.form({...})` 声明；
 * - 支持开关（switch/boolean）、滑块/步进数值（slider/number）、下拉选项（select/dropdown）与文本即时修改；
 * - 对称支持草稿重置（[resetDraft]）与持久化落盘（[saveAll]），落盘时同步写入 [PersistentLogStore] 审计日志
 *   及脚本私有 KV（`<scriptDir>/.moonclicker_kv.json` 中的 `ui_param.<name>`），供运行中脚本通过
 *   `data.get("ui_param.<name>")` 实时感知调参变化。
 */
class FloatingParamFormController(
    private val scriptsRoot: File,
    private val logStore: PersistentLogStore? = null,
) {
    var currentScriptId: String? = null
        private set

    private var savedItems: List<ScriptVariable> = emptyList()
    private var draftItems: MutableList<ScriptVariable> = ArrayList()

    val items: List<ScriptVariable>
        get() = draftItems.toList()

    fun load(scriptId: String): Result<List<ScriptVariable>> {
        val loaded = ScriptVariableRepository.listVariables(scriptsRoot, scriptId)
        loaded.onSuccess { list ->
            currentScriptId = scriptId
            savedItems = list
            draftItems = list.toMutableList()
        }
        return loaded
    }

    fun hasUnsavedChanges(): Boolean {
        if (savedItems.size != draftItems.size) return true
        return savedItems.zip(draftItems).any { (a, b) -> a.value != b.value }
    }

    fun dirtyCount(): Int {
        val savedMap = savedItems.associateBy { it.name }
        return draftItems.count { savedMap[it.name]?.value != it.value }
    }

    fun toggleBoolean(name: String): ScriptVariable? {
        val idx = draftItems.indexOfFirst { it.name == name && it.type == VarRuleType.BOOLEAN }
        if (idx < 0) return null
        val cur = draftItems[idx]
        val nextVal = if (cur.value.equals("true", ignoreCase = true)) "false" else "true"
        val updated = cur.copy(value = nextVal)
        draftItems[idx] = updated
        return updated
    }

    fun stepNumber(name: String, deltaSteps: Int): ScriptVariable? {
        val idx = draftItems.indexOfFirst { it.name == name && it.type == VarRuleType.NUMBER }
        if (idx < 0) return null
        val cur = draftItems[idx]
        val base = cur.value.toDoubleOrNull()?.takeIf { it.isFinite() }
            ?: cur.min?.takeIf { it.isFinite() }
            ?: 0.0
        val step = cur.step?.takeIf { it.isFinite() && it > 0.0 } ?: 1.0
        val next = base + step * deltaSteps
        if (!next.isFinite()) return null
        return setNumber(name, next)
    }

    fun setNumber(name: String, rawValue: Double): ScriptVariable? {
        if (!rawValue.isFinite()) return null
        val idx = draftItems.indexOfFirst { it.name == name && it.type == VarRuleType.NUMBER }
        if (idx < 0) return null
        val cur = draftItems[idx]
        var clamped = rawValue
        cur.min?.takeIf { it.isFinite() }?.let { if (clamped < it) clamped = it }
        cur.max?.takeIf { it.isFinite() }?.let { if (clamped > it) clamped = it }
        val formatted = formatNumber(clamped)
        val updated = cur.copy(value = formatted)
        draftItems[idx] = updated
        return updated
    }

    fun cycleSelect(name: String): ScriptVariable? {
        val idx = draftItems.indexOfFirst { it.name == name && it.type == VarRuleType.SELECT }
        if (idx < 0) return null
        val cur = draftItems[idx]
        if (cur.options.isEmpty()) return cur
        val pos = cur.options.indexOf(cur.value)
        val nextOpt = cur.options[(pos + 1) % cur.options.size]
        val updated = cur.copy(value = nextOpt)
        draftItems[idx] = updated
        return updated
    }

    fun selectOption(name: String, option: String): ScriptVariable? {
        val idx = draftItems.indexOfFirst { it.name == name && it.type == VarRuleType.SELECT }
        if (idx < 0) return null
        val cur = draftItems[idx]
        if (cur.options.isNotEmpty() && option !in cur.options) return null
        val updated = cur.copy(value = option)
        draftItems[idx] = updated
        return updated
    }

    fun setString(name: String, value: String): ScriptVariable? {
        val idx = draftItems.indexOfFirst { it.name == name && it.type == VarRuleType.STRING }
        if (idx < 0) return null
        val updated = draftItems[idx].copy(value = value)
        draftItems[idx] = updated
        return updated
    }

    /** 对称撤销未保存草稿，恢复为最近一次已落盘参数快照。 */
    fun resetDraft(): Int {
        val reverted = dirtyCount()
        draftItems = savedItems.toMutableList()
        return reverted
    }

    /**
     * 校验并将所有变更项落盘写回 `main.lua`，同时同步写入脚本私有 KV（`ui_param.<name>`）
     * 与 [PersistentLogStore] 审计日志。
     */
    fun saveAll(): Result<Int> {
        val scriptId = currentScriptId
            ?: return Result.failure(IllegalStateException("尚未加载脚本参数"))
        val savedMap = savedItems.associateBy { it.name }
        val changed = draftItems.filter { savedMap[it.name]?.value != it.value }
        if (changed.isEmpty()) return Result.success(0)

        for (v in changed) {
            val err = ScriptVariableRule.validate(v)
            if (err != null) {
                return Result.failure(IllegalArgumentException(err))
            }
        }

        val scriptDir = SafePath.resolve(scriptsRoot, scriptId)?.takeIf { it.isDirectory }
        var savedCount = 0
        for (v in changed) {
            val res = ScriptVariableRepository.setVariable(
                scriptsRoot = scriptsRoot,
                scriptId = scriptId,
                name = v.name,
                value = v.value,
                type = v.type,
                label = v.label,
                min = v.min,
                max = v.max,
                step = v.step,
                options = v.options,
                logStore = logStore,
                sourceTag = "floating",
            )
            if (res.isFailure) {
                return Result.failure(res.exceptionOrNull() ?: IllegalStateException("保存变量 ${v.name} 失败"))
            }
            savedCount++
        }

        if (scriptDir != null) {
            syncParamsToScriptKv(scriptDir, changed)
        }

        savedItems = draftItems.toList()
        return Result.success(savedCount)
    }

    private fun syncParamsToScriptKv(scriptDir: File, changed: List<ScriptVariable>) {
        val kvFile = File(scriptDir, KV_FILE_NAME)
        val merged = LinkedHashMap<String, JsonElement>()
        if (kvFile.isFile) {
            val raw = ScriptStore.readUtf8Bounded(kvFile, MAX_KV_BYTES)
            if (raw != null) {
                runCatching {
                    val parsed = Json.parseToJsonElement(raw).jsonObject
                    merged.putAll(parsed)
                }.onFailure {
                    Timber.w(it, "FloatingParamForm failed to parse existing KV file %s", kvFile.name)
                }
            } else {
                Timber.w("FloatingParamForm skipped oversized/unreadable KV file %s", kvFile.name)
            }
        }
        changed.forEach { v ->
            val elem: JsonElement = when (v.type) {
                VarRuleType.BOOLEAN -> JsonPrimitive(v.value.equals("true", ignoreCase = true))
                VarRuleType.NUMBER -> {
                    val d = v.value.toDoubleOrNull()?.takeIf { it.isFinite() }
                    if (d != null && abs(d - d.roundToLong().toDouble()) < 1e-9) {
                        JsonPrimitive(d.roundToLong())
                    } else if (d != null) {
                        JsonPrimitive(d)
                    } else {
                        JsonPrimitive(v.value)
                    }
                }
                VarRuleType.SELECT, VarRuleType.STRING -> JsonPrimitive(v.value)
            }
            merged["ui_param.${v.name}"] = elem
        }
        val tmp = File(scriptDir, "$KV_FILE_NAME.tmp")
        runCatching {
            tmp.writeText(JsonObject(merged).toString(), Charsets.UTF_8)
            if (!tmp.renameTo(kvFile)) {
                kvFile.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
                tmp.delete()
            }
        }.onFailure {
            tmp.delete()
            Timber.w(it, "FloatingParamForm failed to sync KV file %s", kvFile.name)
        }
    }

    private fun formatNumber(d: Double): String {
        val rounded = d.roundToLong()
        return if (abs(d - rounded.toDouble()) < 1e-9) {
            rounded.toString()
        } else {
            String.format(java.util.Locale.US, "%.2f", d).trimEnd('0').trimEnd('.')
        }
    }

    companion object {
        const val KV_FILE_NAME = ".moonclicker_kv.json"
        const val MAX_KV_BYTES = 2L * 1024L * 1024L

        /** 对称清理遗留的 `.moonclicker_kv.json.tmp` 临时文件。 */
        fun cleanupOrphanTemps(scriptDir: File): Boolean {
            val tmp = File(scriptDir, "$KV_FILE_NAME.tmp")
            return tmp.isFile && tmp.delete()
        }
    }
}
