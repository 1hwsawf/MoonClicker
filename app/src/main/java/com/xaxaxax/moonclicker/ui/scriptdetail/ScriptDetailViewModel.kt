package com.xaxaxax.moonclicker.ui.scriptdetail

import android.content.Context
import android.content.res.Resources
import android.net.Uri
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import androidx.navigation.toRoute
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.ScriptDetailRoute
import com.xaxaxax.moonclicker.core.DisplayConfig
import com.xaxaxax.moonclicker.core.DisplayInfo
import com.xaxaxax.moonclicker.core.readDisplayInfo
import com.xaxaxax.moonclicker.script.CronExpression
import com.xaxaxax.moonclicker.script.ScheduleConflictPolicy
import com.xaxaxax.moonclicker.script.ScheduleMode
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptArchive
import com.xaxaxax.moonclicker.script.ScriptSchedule
import com.xaxaxax.moonclicker.script.ScriptLogExporter
import com.xaxaxax.moonclicker.script.ScriptScheduler
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.script.ScriptSessionState
import com.xaxaxax.moonclicker.script.LuaSyntaxChecker
import com.xaxaxax.moonclicker.script.LuaSyntaxResult
import com.xaxaxax.moonclicker.script.ScriptStore
import com.xaxaxax.moonclicker.script.ScriptTarget
import com.xaxaxax.moonclicker.script.ScriptVariable
import com.xaxaxax.moonclicker.script.OrphanTemplateImage
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.SafePath
import com.xaxaxax.moonclicker.script.TemplateStore
import com.xaxaxax.moonclicker.script.ScriptOrganizationStore
import com.xaxaxax.moonclicker.script.ScriptRunHistoryStore
import com.xaxaxax.moonclicker.script.ScriptSubscriptionManager
import com.xaxaxax.moonclicker.script.ScriptRunRecord
import com.xaxaxax.moonclicker.script.ScriptRunStats
import com.xaxaxax.moonclicker.script.ScriptVariableRepository
import com.xaxaxax.moonclicker.script.ScriptVariableRule
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import com.xaxaxax.moonclicker.ui.common.runCatchingNonCancellation
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import javax.inject.Inject

data class TemplateFileSummary(
    val file: File,
    val relativePath: String,
    val sizeKb: Long,
)

private data class ScriptDiskSnapshot(
    val script: Script?,
    val variables: List<ScriptVariable>,
    val schedule: ScriptSchedule?,
    val templates: List<File>,
    val templateSummaries: List<TemplateFileSummary>,
    val orphanTemplates: List<OrphanTemplateImage>,
    val staleTemplateEntries: List<String>,
)

data class ScriptDetailUiState(
    val script: Script? = null,
    val source: String? = null,
    val variables: List<ScriptVariable> = emptyList(),
    val schedule: ScriptSchedule? = null,
    val templates: List<File> = emptyList(),
    val templateSummaries: List<TemplateFileSummary> = emptyList(),
    val orphanTemplates: List<OrphanTemplateImage> = emptyList(),
    val staleTemplateEntries: List<String> = emptyList(),
    val sharedData: Map<String, Any> = emptyMap(),
    val session: ScriptSessionState = ScriptSessionState(),
    val virtualDisplays: List<DisplayInfo> = emptyList(),
    val logs: List<String> = emptyList(),
    val logFilePath: String = "",
    val runHistory: List<ScriptRunRecord> = emptyList(),
    val runStats: ScriptRunStats? = null,
)

@HiltViewModel
class ScriptDetailViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    savedStateHandle: SavedStateHandle,
    private val store: ScriptStore,
    private val session: ScriptSession,
    private val scheduler: ScriptScheduler,
    private val logStore: PersistentLogStore,
    private val runHistoryStore: ScriptRunHistoryStore,
    private val organizationStore: ScriptOrganizationStore,
    private val subscriptionManager: ScriptSubscriptionManager,
    private val shizukuManager: ShizukuManager,
) : ViewModel() {

    private val scriptId: String = savedStateHandle.toRoute<ScriptDetailRoute>().id

    private val virtualDisplays = MutableStateFlow<List<DisplayInfo>>(emptyList())
    private var refreshDisplaysJob: Job? = null
    private val templateRevision = MutableStateFlow(0)
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    // 所有磁盘读取、变量解析、模板扫描与孤儿检测全部隔离到 Dispatchers.IO，
    // 彻底避免日志刷新或页面滚动时阻塞主线程引发卡顿/ANR。
    private val scriptDiskFlow = combine(
        store.scripts,
        store.sourceRevision,
        templateRevision,
        scheduler.scheduleOf(scriptId),
    ) { scripts, _, _, schedule ->
        val script = scripts.firstOrNull { it.id == scriptId }
        val source = script?.let(store::readSource)
        val variables = source?.let(ScriptVariableRule::parse).orEmpty()
        val templates = script?.let(store::templates).orEmpty()
        val summaries = if (script == null) {
            emptyList()
        } else {
            templates.map { file ->
                TemplateFileSummary(
                    file = file,
                    relativePath = runCatching { file.toRelativeString(script.dir) }.getOrDefault(file.name),
                    sizeKb = (file.length() / 1024L).coerceAtLeast(1L),
                )
            }
        }
        val orphanReport = script?.let { TemplateStore.scanOrphans(it.dir).getOrNull() }
        ScriptDiskSnapshot(
            script = script,
            variables = variables,
            schedule = schedule,
            templates = templates,
            templateSummaries = summaries,
            orphanTemplates = orphanReport?.orphanFiles.orEmpty(),
            staleTemplateEntries = orphanReport?.staleMetaEntries.orEmpty(),
        )
    }.flowOn(Dispatchers.IO)

    private val historyPairFlow = combine(
        runHistoryStore.historyFlow(scriptId, limit = 20),
        runHistoryStore.statsFlow(scriptId),
    ) { history, stats -> history to stats }

    private val runtimePairFlow = combine(
        session.logsOf(scriptId),
        historyPairFlow,
    ) { logs, (history, stats) -> Triple(logs, history, stats) }

    val uiState: StateFlow<ScriptDetailUiState> = combine(
        scriptDiskFlow,
        session.stateOf(scriptId),
        session.sharedData(scriptId),
        virtualDisplays,
        runtimePairFlow,
    ) { disk, sessionState, sharedData, displays, (logs, history, stats) ->
        ScriptDetailUiState(
            script = disk.script,
            source = null,
            variables = disk.variables,
            schedule = disk.schedule,
            templates = disk.templates,
            templateSummaries = disk.templateSummaries,
            orphanTemplates = disk.orphanTemplates,
            staleTemplateEntries = disk.staleTemplateEntries,
            sharedData = sharedData,
            session = sessionState,
            virtualDisplays = displays,
            logs = logs,
            logFilePath = session.logFilePath(scriptId),
            runHistory = history,
            runStats = stats,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ScriptDetailUiState(),
    )

    /** 建新顯示器時的預設尺寸：腳本自己說了就用它的，沒說就跟著本機螢幕。 */
    val newDisplayConfig: DisplayConfig
        get() = (uiState.value.script?.display ?: DisplayConfig(
            name = "MoonClicker",
            width = Resources.getSystem().displayMetrics.widthPixels,
            height = Resources.getSystem().displayMetrics.heightPixels,
            densityDpi = Resources.getSystem().displayMetrics.densityDpi,
        )).sanitized()

    init {
        refreshDisplays()
    }

    fun refreshDisplays() {
        refreshDisplaysJob?.cancel()
        refreshDisplaysJob = viewModelScope.launch {
            shizukuManager.withService { service ->
                val ids = service.virtualDisplays.toList()
                virtualDisplays.value = withContext(Dispatchers.Default) {
                    ids.mapNotNull { context.readDisplayInfo(it) }
                }
            }.onFailure { Timber.w(it, "Could not list virtual displays") }
        }
    }

    fun run(target: ScriptTarget? = null) {
        val script = uiState.value.script ?: return
        session.start(script, target ?: session.defaultTargetFor(script))
    }

    fun stop() = session.stop(scriptId)

    fun clearRunHistory() {
        runHistoryStore.clear(scriptId)
        _message.value = "已清空运行历史记录"
    }

    /** 保存修改后的 Lua 源码。 */
    fun saveSource(newSource: String) {
        val script = uiState.value.script ?: return
        viewModelScope.launch {
            val (ok, syntax) = withContext(Dispatchers.IO) {
                runCatchingNonCancellation {
                    val checked = LuaSyntaxChecker.checkSource(newSource, Script.MAIN_FILE)
                    val saved = store.writeSource(script, newSource)
                    saved to checked
                }.onFailure { err ->
                    Timber.w(err, "saveSource failed for %s", script.id)
                }.getOrElse { false to null }
            }
            _message.value = when {
                !ok -> "保存源码失败"
                syntax is LuaSyntaxResult.Invalid -> "源码已保存，但存在语法错误：${syntax.firstError.format()}"
                else -> "源码已保存（语法预检通过）"
            }
        }
    }

    /** 校验变量规则并将参数修改（含新增、修改、删除）通过统一仓储写回 `main.lua` 并落盘审计。 */
    fun saveVariables(variables: List<ScriptVariable>) {
        val script = uiState.value.script ?: return
        val existingNames = uiState.value.variables.map { it.name }.toSet()
        val keptNames = variables.map { it.name }.toSet()
        val removedNames = existingNames - keptNames
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonCancellation {
                    ScriptVariableRepository.saveAll(
                        scriptsRoot = store.root,
                        scriptId = script.id,
                        variables = variables,
                        removedNames = removedNames,
                        logStore = logStore,
                        sourceTag = "ui",
                    )
                }.fold(
                    onSuccess = { it },
                    onFailure = { err ->
                        Timber.w(err, "saveVariables failed for %s", script.id)
                        Result.failure(err)
                    },
                )
            }
            if (result.isSuccess) {
                store.notifySourceChanged()
                _message.value = "变量规则已保存并同步到脚本"
            } else {
                _message.value = result.exceptionOrNull()?.message ?: "写入脚本失败"
            }
        }
    }

    /** 通过统一仓储从 `main.lua` 直接删除指定变量声明与规则注释。 */
    fun deleteVariable(name: String) {
        val trimmed = name.trim()
        if (trimmed.isEmpty()) return
        val script = uiState.value.script ?: return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonCancellation {
                    ScriptVariableRepository.removeVariable(
                        scriptsRoot = store.root,
                        scriptId = script.id,
                        name = trimmed,
                        logStore = logStore,
                        sourceTag = "ui",
                    )
                }.fold(
                    onSuccess = { it },
                    onFailure = { err ->
                        Timber.w(err, "deleteVariable(%s) failed for %s", trimmed, script.id)
                        Result.failure(err)
                    },
                )
            }
            if (result.isSuccess) {
                store.notifySourceChanged()
                _message.value = "已删除变量「$trimmed」并同步到脚本"
            } else {
                _message.value = result.exceptionOrNull()?.message ?: "删除变量失败"
            }
        }
    }

    /** 保存或更新该脚本的 Cronjob 定时任务（支持定时启动、定时停止与最长运行时长上限）。 */
    fun saveCronSchedule(
        enabled: Boolean,
        cronExpression: String,
        repeat: Boolean,
        stopEnabled: Boolean = false,
        stopCronExpression: String = "",
        maxDurationMinutes: Int = 0,
        conflictPolicy: ScheduleConflictPolicy = ScheduleConflictPolicy.SKIP,
        queueTimeoutMinutes: Int = ScriptSchedule.DEFAULT_QUEUE_TIMEOUT_MINUTES,
        triggerOnWifiConnected: Boolean = false,
        triggerOnBluetoothConnected: Boolean = false,
        triggerOnPowerConnected: Boolean = false,
        requireCharging: Boolean = false,
        requireWifi: Boolean = false,
        maxRetryCount: Int = 0,
        retryDelaySeconds: Int = ScriptSchedule.DEFAULT_RETRY_DELAY_SECONDS,
        notifyOnResult: Boolean = false,
    ) {
        val trimmedStart = cronExpression.trim().ifBlank { ScriptSchedule.DEFAULT_CRON }
        if (enabled) {
            val parsed = CronExpression.parse(trimmedStart)
            if (parsed.isFailure) {
                _message.value = parsed.exceptionOrNull()?.message ?: "启动 Cron 表达式格式错误"
                return
            }
        }
        val trimmedStop = stopCronExpression.trim()
        if (stopEnabled) {
            val parsedStop = CronExpression.parse(trimmedStop)
            if (parsedStop.isFailure) {
                _message.value = parsedStop.exceptionOrNull()?.message ?: "停止 Cron 表达式格式错误"
                return
            }
        }
        val safeDuration = maxDurationMinutes.coerceIn(0, ScriptSchedule.MAX_DURATION_LIMIT_MINUTES)
        val hasEventTriggers = triggerOnWifiConnected || triggerOnBluetoothConnected || triggerOnPowerConnected
        scheduler.upsert(
            ScriptSchedule(
                scriptId = scriptId,
                enabled = enabled,
                mode = ScheduleMode.CRON,
                cronExpression = trimmedStart,
                repeat = repeat,
                stopEnabled = stopEnabled,
                stopCronExpression = trimmedStop,
                maxDurationMinutes = safeDuration,
                conflictPolicy = conflictPolicy,
                queueTimeoutMinutes = queueTimeoutMinutes.coerceIn(1, ScriptSchedule.MAX_DURATION_LIMIT_MINUTES),
                triggerOnWifiConnected = triggerOnWifiConnected,
                triggerOnBluetoothConnected = triggerOnBluetoothConnected,
                triggerOnPowerConnected = triggerOnPowerConnected,
                requireCharging = requireCharging,
                requireWifi = requireWifi,
                maxRetryCount = maxRetryCount.coerceIn(0, ScriptSchedule.MAX_RETRY_COUNT),
                retryDelaySeconds = retryDelaySeconds.coerceIn(
                    ScriptSchedule.MIN_RETRY_DELAY_SECONDS,
                    ScriptSchedule.MAX_RETRY_DELAY_SECONDS,
                ),
                notifyOnResult = notifyOnResult,
            )
        )
        _message.value = when {
            (enabled || stopEnabled) && hasEventTriggers -> "定时任务与事件自启动已保存并开启"
            enabled && stopEnabled -> "定时启停任务已保存并开启"
            enabled -> "Cron 定时启动已保存并开启"
            stopEnabled -> "定时停止已保存并开启"
            hasEventTriggers -> "事件自启动开关已保存并开启"
            else -> "定时任务与自启动已暂停"
        }
    }

    fun removeSchedule() {
        scheduler.remove(scriptId)
        _message.value = "已清除该脚本的定时任务"
    }

    fun export(uri: Uri) {
        val script = uiState.value.script ?: return
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonCancellation {
                    context.contentResolver.openOutputStream(uri)?.use {
                        ScriptArchive.export(script, it)
                    } ?: error(context.getString(R.string.scripts_cannot_write_target))
                }.onFailure { Timber.w(it, "Failed to export script %s", script.id) }
            }
            _message.value = result.fold(
                { context.getString(R.string.scripts_exported_success, script.name) },
                { context.getString(R.string.scripts_exported_failed, it.message ?: "") }
            )
        }
    }

    /** @return true 表示刪掉了，呼叫端該離開這一頁。 */
    fun delete(): Boolean {
        val script = uiState.value.script ?: return false
        if (session.isRunning(script.id)) {
            _message.value = context.getString(R.string.scripts_running_cannot_operate)
            return false
        }
        val deleted = runCatching { store.delete(script) }
            .onFailure { Timber.w(it, "Failed to delete script dir %s", script.id) }
            .getOrDefault(false)
        if (deleted) {
            cleanupDeletedScriptResources(
                scriptId = script.id,
                scheduler = scheduler,
                organizationStore = organizationStore,
                runHistoryStore = runHistoryStore,
                session = session,
                subscriptionManager = subscriptionManager,
            )
        }
        return deleted
    }

    fun clearLogs() {
        session.clearLogs(scriptId)
        _message.value = "已清空运行日志"
    }

    fun exportLogs(filteredLines: List<String>? = null) {
        val state = uiState.value
        val lines = filteredLines ?: state.logs
        if (lines.isEmpty()) {
            _message.value = "暂无可导出的运行日志"
            return
        }
        viewModelScope.launch {
            val file = withContext(Dispatchers.IO) {
                runCatchingNonCancellation {
                    ScriptLogExporter.forContext(context).exportToFile(
                        scriptName = state.script?.name ?: scriptId,
                        scriptId = scriptId,
                        lines = lines,
                    )
                }.onFailure { Timber.w(it, "exportLogs failed for %s", scriptId) }
                    .getOrNull()
            }
            _message.value = if (file != null) {
                "已导出日志：${file.name}"
            } else {
                "导出日志失败"
            }
        }
    }

    fun deleteTemplateImage(file: File) {
        val script = uiState.value.script ?: return
        viewModelScope.launch {
            val resultMsg = withContext(Dispatchers.IO) {
                val rel = runCatchingNonCancellation {
                    script.dir.canonicalFile.toPath()
                        .relativize(file.canonicalFile.toPath())
                        .toString()
                        .replace('\\', '/')
                }.onFailure { Timber.w(it, "Failed to resolve template image path %s", file.name) }
                    .getOrNull() ?: return@withContext "无效的图片路径"
                when (val res = TemplateStore.delete(script.dir, rel)) {
                    is TemplateStore.DeleteResult.Deleted -> {
                        logStore.appendSystem(scriptId, "TEMPLATE_DELETE", "删除模板图片 $rel")
                        "已删除模板：$rel"
                    }
                    TemplateStore.DeleteResult.NotFound -> {
                        val safe = SafePath.resolve(script.dir, rel)
                        if (safe != null && safe.isFile && safe.delete()) {
                            logStore.appendSystem(scriptId, "TEMPLATE_DELETE", "删除孤儿图片 $rel")
                            "已删除图片：$rel"
                        } else {
                            "删除图片失败：$rel"
                        }
                    }
                    is TemplateStore.DeleteResult.Failed -> "删除失败：${res.reason}"
                }
            }
            templateRevision.value += 1
            _message.value = resultMsg
        }
    }

    fun cleanupOrphanTemplates() {
        val script = uiState.value.script ?: return
        viewModelScope.launch {
            val reportRes = withContext(Dispatchers.IO) {
                runCatchingNonCancellation {
                    TemplateStore.cleanupOrphans(script.dir, dryRun = false, pruneStaleMeta = true)
                }.fold(
                    onSuccess = { it },
                    onFailure = { err ->
                        Timber.w(err, "cleanupOrphanTemplates failed for %s", script.id)
                        Result.failure(err)
                    },
                )
            }
            templateRevision.value += 1
            _message.value = reportRes.fold(
                onSuccess = { r ->
                    val kb = (r.reclaimedBytes / 1024L).coerceAtLeast(if (r.reclaimedBytes > 0) 1L else 0L)
                    if (r.deletedFiles.isNotEmpty() || r.prunedStaleEntries.isNotEmpty()) {
                        logStore.appendSystem(
                            scriptId,
                            "TEMPLATE_CLEANUP",
                            "清理孤儿图片 ${r.deletedFiles.size} 个（释放 ${kb} KB），移除失效登记 ${r.prunedStaleEntries.size} 条",
                        )
                    }
                    "已清理 ${r.deletedFiles.size} 个孤儿图片（释放 ${kb} KB），修剪 ${r.prunedStaleEntries.size} 条失效记录"
                },
                onFailure = { err -> "清理失败：${err.message ?: "未知错误"}" },
            )
        }
    }

    fun consumeMessage() {
        _message.value = null
    }
}

internal fun cleanupDeletedScriptResources(
    scriptId: String,
    scheduler: ScriptScheduler,
    organizationStore: ScriptOrganizationStore,
    runHistoryStore: ScriptRunHistoryStore,
    session: ScriptSession,
    subscriptionManager: ScriptSubscriptionManager,
) {
    runCatching { scheduler.remove(scriptId) }
        .onFailure { Timber.w(it, "Failed to remove schedule for deleted script %s", scriptId) }
    runCatching { organizationStore.removeScript(scriptId) }
        .onFailure { Timber.w(it, "Failed to remove organization entry for deleted script %s", scriptId) }
    runCatching { runHistoryStore.clear(scriptId) }
        .onFailure { Timber.w(it, "Failed to clear run history for deleted script %s", scriptId) }
    runCatching { session.clearLogs(scriptId) }
        .onFailure { Timber.w(it, "Failed to clear logs for deleted script %s", scriptId) }
    runCatching { subscriptionManager.deleteRollbackSnapshots(scriptId) }
        .onFailure { Timber.w(it, "Failed to delete rollback snapshots for deleted script %s", scriptId) }
}
