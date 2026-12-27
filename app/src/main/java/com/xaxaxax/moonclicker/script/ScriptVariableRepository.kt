package com.xaxaxax.moonclicker.script

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import timber.log.Timber

/**
 * 统一的脚本配置变量仓储层，收口 UI 详情页与 MCP 路由的读写、校验与落盘审计。
 *
 * - 路径解析严格经由 [SafePath]，阻止脚本 ID 路径穿越。
 * - 写入前强制通过 [ScriptVariableRule.validate] 校验类型与范围约束。
 * - 读写改写周期通过互斥锁 + 原子临时文件落盘保护，避免并发覆盖或中断截断 `main.lua`。
 * - 每次变量新增、修改或删除均记录至 [PersistentLogStore]，保证跨重启可观测。
 */
object ScriptVariableRepository {
    const val MAX_MAIN_LUA_BYTES: Long = 8L * 1024 * 1024
    private const val TMP_SUFFIX = ".tmp"
    private val ioLock = Any()

    /** 读取并解析指定脚本 `main.lua` 中的可编辑变量列表。 */
    fun listVariables(scriptsRoot: File, scriptId: String): Result<List<ScriptVariable>> = synchronized(ioLock) {
        val mainFile = resolveMainFile(scriptsRoot, scriptId)
            ?: return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        val source = readMainLuaBounded(mainFile).getOrElse { err ->
            Timber.w(err, "Failed to read main.lua for script %s", scriptId)
            return Result.failure(err)
        }
        return runCatching {
            ScriptVariableRule.parse(source)
        }.onFailure { err ->
            Timber.w(err, "Failed to list variables for script %s", scriptId)
        }
    }

    /**
     * 更新已有变量或新增 `-- @var` 变量并写回 `main.lua`。
     *
     * 若变量已存在且未显式传入 `type`/`label`/`min`/`max`/`step`/`options`，将完整保留既有规则约束。
     */
    fun setVariable(
        scriptsRoot: File,
        scriptId: String,
        name: String,
        value: String,
        type: VarRuleType? = null,
        label: String? = null,
        min: Double? = null,
        max: Double? = null,
        step: Double? = null,
        options: List<String>? = null,
        logStore: PersistentLogStore? = null,
        sourceTag: String = "mcp",
    ): Result<ScriptVariable> = synchronized(ioLock) {
        val mainFile = resolveMainFile(scriptsRoot, scriptId)
            ?: return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) {
            return Result.failure(IllegalArgumentException("Variable name is blank"))
        }

        val source = readMainLuaBounded(mainFile)
            .getOrElse {
                Timber.w(it, "Failed to read main.lua before setVariable for script %s", scriptId)
                return Result.failure(it)
            }
        val existingList = ScriptVariableRule.parse(source)
        val existing = existingList.firstOrNull { it.name == trimmedName }

        val resolvedType = type ?: existing?.type ?: inferType(value)
        val normalizedValue = normalizeValue(value, resolvedType)
        val updated = if (existing != null) {
            val hasExplicitMeta = type != null || label != null || min != null || max != null || step != null || options != null
            existing.copy(
                type = resolvedType,
                value = normalizedValue,
                label = label ?: existing.label,
                min = min ?: existing.min,
                max = max ?: existing.max,
                step = step ?: existing.step,
                options = options ?: existing.options,
                hasRuleComment = existing.hasRuleComment || hasExplicitMeta,
            )
        } else {
            ScriptVariable(
                name = trimmedName,
                type = resolvedType,
                value = normalizedValue,
                label = label.orEmpty(),
                min = min,
                max = max,
                step = step,
                options = options.orEmpty(),
                hasRuleComment = true,
            )
        }

        val validationError = ScriptVariableRule.validate(updated)
        if (validationError != null) {
            return Result.failure(IllegalArgumentException(validationError))
        }

        val newSource = ScriptVariableRule.apply(source, listOf(updated))
        return runCatching {
            writeUtf8Atomically(mainFile, newSource)
            val action = if (existing != null) "updated" else "created"
            logStore?.append(
                scriptId,
                "[$sourceTag] variable $action: ${updated.name}=${updated.value} (${updated.type.token})",
            )
            updated
        }.onFailure { err ->
            Timber.w(err, "Failed to persist variable %s for script %s", trimmedName, scriptId)
        }
    }

    /** 对称删除指定变量及其 `-- @var` 规则注释；若变量不存在返回失败。 */
    fun removeVariable(
        scriptsRoot: File,
        scriptId: String,
        name: String,
        logStore: PersistentLogStore? = null,
        sourceTag: String = "mcp",
    ): Result<String> = synchronized(ioLock) {
        val mainFile = resolveMainFile(scriptsRoot, scriptId)
            ?: return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        val trimmedName = name.trim()
        if (trimmedName.isEmpty()) {
            return Result.failure(IllegalArgumentException("Variable name is blank"))
        }

        val source = readMainLuaBounded(mainFile)
            .getOrElse {
                Timber.w(it, "Failed to read main.lua before removeVariable for script %s", scriptId)
                return Result.failure(it)
            }
        val existing = ScriptVariableRule.parse(source).firstOrNull { it.name == trimmedName }
            ?: return Result.failure(NoSuchElementException("Variable not found: $trimmedName"))

        val newSource = ScriptVariableRule.remove(source, trimmedName)
        return runCatching {
            writeUtf8Atomically(mainFile, newSource)
            logStore?.append(
                scriptId,
                "[$sourceTag] variable removed: ${existing.name} (was ${existing.value})",
            )
            existing.name
        }.onFailure { err ->
            Timber.w(err, "Failed to remove variable %s for script %s", trimmedName, scriptId)
        }
    }

    /** 批量校验并保存脚本变量（含新增、更新、删除），供 UI 详情页与外部调用共用。 */
    fun saveAll(
        scriptsRoot: File,
        scriptId: String,
        variables: List<ScriptVariable>,
        removedNames: Set<String> = emptySet(),
        logStore: PersistentLogStore? = null,
        sourceTag: String = "ui",
    ): Result<String> = synchronized(ioLock) {
        val mainFile = resolveMainFile(scriptsRoot, scriptId)
            ?: return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        for (v in variables) {
            val err = ScriptVariableRule.validate(v)
            if (err != null) return Result.failure(IllegalArgumentException(err))
        }
        val source = readMainLuaBounded(mainFile)
            .getOrElse {
                Timber.w(it, "Failed to read main.lua before saveAll for script %s", scriptId)
                return Result.failure(it)
            }
        val updatedSource = ScriptVariableRule.apply(source, variables, removedNames)
        return runCatching {
            writeUtf8Atomically(mainFile, updatedSource)
            logStore?.append(
                scriptId,
                "[$sourceTag] variables saved: count=${variables.size}, removed=${removedNames.size}",
            )
            updatedSource
        }.onFailure { err ->
            Timber.w(err, "Failed to save variables for script %s", scriptId)
        }
    }

    /** 清理指定脚本目录下可能因中断残留的 `main.lua.tmp` 临时文件，返回清理数量。 */
    fun cleanupOrphanTemps(scriptsRoot: File, scriptId: String): Result<Int> = synchronized(ioLock) {
        if (scriptId.isBlank() || '/' in scriptId || '\\' in scriptId || scriptId.any { it.code < 0x20 }) {
            return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        }
        val scriptDir = SafePath.resolve(scriptsRoot, scriptId)
            ?.takeIf { it.isDirectory }
            ?: return Result.failure(IllegalArgumentException("Script not found: $scriptId"))
        val tmp = File(scriptDir, "${Script.MAIN_FILE}$TMP_SUFFIX")
        if (!tmp.isFile) return Result.success(0)
        return if (tmp.delete()) {
            Result.success(1)
        } else {
            Timber.w("Failed to delete orphan variable tmp file: %s", tmp.path)
            Result.success(0)
        }
    }

    private fun resolveMainFile(scriptsRoot: File, scriptId: String): File? {
        if (scriptId.isBlank() || '/' in scriptId || '\\' in scriptId || scriptId.any { it.code < 0x20 }) return null
        val scriptDir = SafePath.resolve(scriptsRoot, scriptId) ?: return null
        if (!scriptDir.isDirectory) return null
        val mainFile = File(scriptDir, Script.MAIN_FILE)
        return mainFile.takeIf { it.isFile }
    }

    private fun inferType(value: String): VarRuleType {
        val trimmed = value.trim()
        if (trimmed.equals("true", ignoreCase = true) || trimmed.equals("false", ignoreCase = true)) {
            return VarRuleType.BOOLEAN
        }
        if (trimmed.toDoubleOrNull()?.isFinite() == true) {
            return VarRuleType.NUMBER
        }
        return VarRuleType.STRING
    }

    private fun normalizeValue(value: String, type: VarRuleType): String = when (type) {
        VarRuleType.BOOLEAN -> value.trim().lowercase()
        VarRuleType.NUMBER -> value.trim()
        VarRuleType.STRING, VarRuleType.SELECT -> value
    }

    private fun readMainLuaBounded(mainFile: File): Result<String> = runCatching {
        if (mainFile.length() > MAX_MAIN_LUA_BYTES) {
            throw IOException("main.lua exceeds ${MAX_MAIN_LUA_BYTES / (1024 * 1024)}MB limit")
        }
        mainFile.inputStream().use { input ->
            val out = ByteArrayOutputStream()
            val buf = ByteArray(8192)
            var total = 0L
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > MAX_MAIN_LUA_BYTES) {
                    throw IOException("main.lua exceeds ${MAX_MAIN_LUA_BYTES / (1024 * 1024)}MB limit")
                }
                out.write(buf, 0, read)
            }
            out.toString(Charsets.UTF_8.name())
        }
    }

    private fun writeUtf8Atomically(target: File, content: String) {
        val parent = target.parentFile ?: throw IOException("Missing parent directory for ${target.path}")
        parent.mkdirs()
        val tmp = File(parent, "${target.name}$TMP_SUFFIX")
        try {
            tmp.writeText(content, Charsets.UTF_8)
            if (tmp.renameTo(target)) return
            if (target.exists() && !target.delete()) {
                throw IOException("Failed to replace ${target.name}")
            }
            if (!tmp.renameTo(target)) {
                tmp.copyTo(target, overwrite = true)
                if (!tmp.delete()) {
                    Timber.w("Failed to delete tmp file after fallback copy: %s", tmp.name)
                }
            }
        } catch (e: IOException) {
            if (tmp.exists() && !tmp.delete()) {
                Timber.w("Failed to delete leftover tmp file: %s", tmp.name)
            }
            throw e
        }
    }
}
