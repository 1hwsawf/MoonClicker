package com.xaxaxax.moonclicker.ui.scripts

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xaxaxax.moonclicker.BuildConfig
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.backend.AccessibilityHealthMonitor
import com.xaxaxax.moonclicker.backend.AccessibilityHealthState
import com.xaxaxax.moonclicker.backend.MoonClickerAccessibilityService
import com.xaxaxax.moonclicker.backend.WorkMode
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.CustomComponentManager
import com.xaxaxax.moonclicker.core.OcrManager
import com.xaxaxax.moonclicker.core.PikafishNnueManager
import com.xaxaxax.moonclicker.portal.PortalExtensionItem
import com.xaxaxax.moonclicker.portal.PortalRepository
import com.xaxaxax.moonclicker.portal.PortalScriptItem
import com.xaxaxax.moonclicker.portal.PortalShareItem
import com.xaxaxax.moonclicker.portal.PortalShareLookupResult
import com.xaxaxax.moonclicker.script.BundledExamples
import com.xaxaxax.moonclicker.script.LuaSyntaxChecker
import com.xaxaxax.moonclicker.script.RemoteZipItem
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.ScriptArchive
import com.xaxaxax.moonclicker.script.ScriptOrganizationEntry
import com.xaxaxax.moonclicker.script.BackupImportMode
import com.xaxaxax.moonclicker.script.BackupImportResult
import com.xaxaxax.moonclicker.script.BackupInspectResult
import com.xaxaxax.moonclicker.script.BackupManifest
import com.xaxaxax.moonclicker.script.FullBackupArchive
import com.xaxaxax.moonclicker.script.PersistentLogStore
import com.xaxaxax.moonclicker.script.ScriptOrganizationStore
import com.xaxaxax.moonclicker.script.ScriptScheduler
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.script.ScriptSessionState
import com.xaxaxax.moonclicker.script.ScriptStore
import com.xaxaxax.moonclicker.script.ScriptRollbackSnapshot
import com.xaxaxax.moonclicker.script.ScriptSubscription
import com.xaxaxax.moonclicker.script.ScriptSubscriptionManager
import com.xaxaxax.moonclicker.script.ScriptTarget
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import com.xaxaxax.moonclicker.ui.common.copyStreamWithLimit
import com.xaxaxax.moonclicker.ui.common.runCatchingNonCancellation
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.util.UUID
import javax.inject.Inject

data class RemoteZipPickerState(
    val subscriptionId: String,
    val repoName: String,
    val zips: List<RemoteZipItem>,
    val downloadingPath: String? = null,
    val downloadedPaths: Set<String> = emptySet(),
)

data class PendingBackupRestore(
    val manifest: BackupManifest,
    val conflictingScriptIds: List<String>,
    val stagedFile: File,
)

data class ScriptsUiState(
    val scripts: List<Script> = emptyList(),
    val allScriptsCount: Int = 0,
    val searchQuery: String = "",
    val selectedTag: String? = null,
    val pinnedOnly: Boolean = false,
    val availableTags: List<String> = emptyList(),
    val organization: Map<String, ScriptOrganizationEntry> = emptyMap(),
    /** 以脚本 id 为键；不在里面的脚本没执行过。 */
    val sessions: Map<String, ScriptSessionState> = emptyMap(),
    val shizukuStatus: ShizukuConnectionStatus = ShizukuConnectionStatus.NOT_RUNNING,
    val workMode: WorkMode = WorkMode.SHIZUKU,
    val accessibilityHealth: AccessibilityHealthState = AccessibilityHealthState.NOT_ENABLED,
    val scriptsPath: String = "",
    /** 导入的 zip 撞了设备上既有脚本的 uniqueId，等用户选覆盖还是取消。 */
    val importConflict: ScriptArchive.ImportResult.Conflict? = null,
    /** [importConflict] 来自加入内置范例而不是导入 zip：对话框要说明覆盖会盖掉用户的修改。 */
    val importConflictIsExample: Boolean = false,
    /** null 代表范例清单没开。 */
    val examples: List<ExampleItem>? = null,
    val subscriptions: List<ScriptSubscription> = emptyList(),
    val isSyncingSubscriptions: Boolean = false,
    /** 点击仓库订阅更新时扫描到的 .zip 压缩包弹窗状态。 */
    val remoteZipPicker: RemoteZipPickerState? = null,
    val isBackupBusy: Boolean = false,
    val pendingBackupRestore: PendingBackupRestore? = null,
    val rollbackSnapshots: Map<String, List<ScriptRollbackSnapshot>> = emptyMap(),
    val portalBaseUrl: String = PortalRepository.DEFAULT_PORTAL_BASE_URL,
    val portalShareDialog: PortalShareDialogState? = null,
    val portalMarketDialog: PortalMarketDialogState? = null,
)

data class ExampleItem(val example: BundledExamples.Example, val installed: Boolean)

@HiltViewModel
class ScriptsViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val store: ScriptStore,
    private val session: ScriptSession,
    private val shizukuManager: ShizukuManager,
    private val bundledExamples: BundledExamples,
    private val subscriptionManager: ScriptSubscriptionManager,
    private val appSettings: AppSettings,
    private val organizationStore: ScriptOrganizationStore,
    private val scriptScheduler: ScriptScheduler,
    private val persistentLogStore: PersistentLogStore,
    private val portalRepository: PortalRepository,
    private val customComponentManager: CustomComponentManager,
    private val pikafishNnueManager: PikafishNnueManager,
    private val ocrManager: OcrManager,
) : ViewModel() {

    /** 导入结果之类的一次性讯息。 */
    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private data class PendingConflict(val conflict: ScriptArchive.ImportResult.Conflict, val isExample: Boolean)

    private val _importConflict = MutableStateFlow<PendingConflict?>(null)
    private val _examples = MutableStateFlow<List<BundledExamples.Example>?>(null)
    private val _isSyncingSubscriptions = MutableStateFlow(false)
    private val _remoteZipPicker = MutableStateFlow<RemoteZipPickerState?>(null)
    private val _isBackupBusy = MutableStateFlow(false)
    private val _pendingBackupRestore = MutableStateFlow<PendingBackupRestore?>(null)
    private val _portalShareDialog = MutableStateFlow<PortalShareDialogState?>(null)
    private val _portalMarketDialog = MutableStateFlow<PortalMarketDialogState?>(null)

    /** 刚加入或导入的脚本文件夹名，画面滚到它之后呼叫 [consumeAddedScript]。 */
    private val _addedScriptId = MutableStateFlow<String?>(null)
    val addedScriptId: StateFlow<String?> = _addedScriptId.asStateFlow()

    private data class SubscriptionBundle(
        val subscriptions: List<ScriptSubscription>,
        val isSyncing: Boolean,
        val zipPicker: RemoteZipPickerState?,
        val rollbackSnapshots: Map<String, List<ScriptRollbackSnapshot>>,
    )

    private val subscriptionState = combine(
        subscriptionManager.subscriptions,
        _isSyncingSubscriptions,
        _remoteZipPicker,
        subscriptionManager.rollbackSnapshots,
    ) { subs, syncing, zipPicker, snapshots ->
        SubscriptionBundle(subs, syncing, zipPicker, snapshots)
    }

    private val _healthRefreshTick = MutableStateFlow(0)

    private val accessibilityHealthFlow = combine(
        appSettings.workMode,
        MoonClickerAccessibilityService.instanceFlow,
        MoonClickerAccessibilityService.lifecycleEventFlow,
        _healthRefreshTick,
    ) { mode, _, _, _ ->
        mode to AccessibilityHealthMonitor.inspectCurrentHealth(context)
    }

    private val _searchQuery = MutableStateFlow("")
    private val _selectedTag = MutableStateFlow<String?>(null)
    private val _pinnedOnly = MutableStateFlow(false)

    private data class OrganizationFilterState(
        val entries: Map<String, ScriptOrganizationEntry>,
        val query: String,
        val selectedTag: String?,
        val pinnedOnly: Boolean,
    )

    private val organizationFilterState = combine(
        organizationStore.entries,
        _searchQuery,
        _selectedTag,
        _pinnedOnly,
    ) { entries, query, tag, pinnedOnly ->
        OrganizationFilterState(entries, query, tag, pinnedOnly)
    }

    private val scriptListState = combine(store.scripts, organizationFilterState) { scripts, orgFilter ->
        scripts to orgFilter
    }

    private data class PortalBundle(
        val baseUrl: String,
        val shareDialog: PortalShareDialogState?,
        val marketDialog: PortalMarketDialogState?,
    )

    private val portalState = combine(
        appSettings.portalBaseUrl,
        _portalShareDialog,
        _portalMarketDialog,
    ) { baseUrl, share, market ->
        PortalBundle(baseUrl, share, market?.copy(portalBaseUrl = baseUrl))
    }

    private data class DialogBundle(
        val conflict: PendingConflict?,
        val examples: List<BundledExamples.Example>?,
        val subscriptions: SubscriptionBundle,
        val isBackupBusy: Boolean,
        val pendingBackupRestore: PendingBackupRestore?,
        val portal: PortalBundle,
    )

    private val backupState = combine(_isBackupBusy, _pendingBackupRestore) { busy, restore ->
        busy to restore
    }

    private val dialogState = combine(
        _importConflict,
        _examples,
        subscriptionState,
        backupState,
        portalState,
    ) { pending, examples, subs, (backupBusy, backupRestore), portal ->
        DialogBundle(pending, examples, subs, backupBusy, backupRestore, portal)
    }

    val uiState: StateFlow<ScriptsUiState> = combine(
        scriptListState,
        session.states,
        shizukuManager.statusFlow,
        accessibilityHealthFlow,
        dialogState,
    ) { (scripts, orgFilter), sessionState, shizuku, (mode, a11yHealth), dialogs ->
        val pending = dialogs.conflict
        val examples = dialogs.examples
        val subTriple = dialogs.subscriptions
        val installedIds = scripts.mapNotNullTo(HashSet()) { it.uniqueId }
        val existingScriptIds = scripts.mapTo(HashSet()) { it.id }
        val availableTags = ScriptOrganizationStore.collectAvailableTags(orgFilter.entries, existingScriptIds)
        val effectiveTag = orgFilter.selectedTag?.takeIf { tag -> availableTags.any { it.equals(tag, ignoreCase = true) } }
        val filteredScripts = ScriptOrganizationStore.filterAndSort(
            scripts = scripts,
            entries = orgFilter.entries,
            query = orgFilter.query,
            selectedTag = effectiveTag,
            pinnedOnly = orgFilter.pinnedOnly,
        )
        ScriptsUiState(
            scripts = filteredScripts,
            allScriptsCount = scripts.size,
            searchQuery = orgFilter.query,
            selectedTag = effectiveTag,
            pinnedOnly = orgFilter.pinnedOnly,
            availableTags = availableTags,
            organization = orgFilter.entries,
            sessions = sessionState,
            shizukuStatus = shizuku,
            workMode = mode,
            accessibilityHealth = a11yHealth,
            scriptsPath = store.root.absolutePath,
            importConflict = pending?.conflict,
            importConflictIsExample = pending?.isExample == true,
            examples = examples?.map { ExampleItem(it, it.uniqueId != null && it.uniqueId in installedIds) },
            subscriptions = subTriple.subscriptions,
            isSyncingSubscriptions = subTriple.isSyncing,
            remoteZipPicker = subTriple.zipPicker,
            isBackupBusy = dialogs.isBackupBusy,
            pendingBackupRestore = dialogs.pendingBackupRestore,
            rollbackSnapshots = subTriple.rollbackSnapshots,
            portalBaseUrl = dialogs.portal.baseUrl,
            portalShareDialog = dialogs.portal.shareDialog,
            portalMarketDialog = dialogs.portal.marketDialog,
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = ScriptsUiState(scriptsPath = store.root.absolutePath),
    )

    /** 用户可能刚从文件管理器丢了文件夹进来，所以扫描是随时可触发的动作。 */
    fun refresh() {
        runCatching { store.refresh() }
            .onFailure { Timber.w(it, "Failed to refresh ScriptStore") }
        _healthRefreshTick.value += 1
    }

    fun setSearchQuery(query: String) {
        _searchQuery.value = query
    }

    fun selectTag(tag: String?) {
        _selectedTag.value = if (_selectedTag.value.equals(tag, ignoreCase = true)) null else tag
    }

    fun togglePinnedOnly() {
        _pinnedOnly.value = !_pinnedOnly.value
    }

    fun clearFilters() {
        _searchQuery.value = ""
        _selectedTag.value = null
        _pinnedOnly.value = false
    }

    fun togglePin(script: Script) {
        runCatching { organizationStore.togglePin(script.id) }
            .onSuccess { pinned ->
                _message.value = if (pinned) "已置顶收藏「${script.name}」" else "已取消置顶「${script.name}」"
            }
            .onFailure { err ->
                Timber.w(err, "togglePin failed for %s", script.id)
                _message.value = "更新置顶状态失败"
            }
    }

    fun updateTags(script: Script, tags: List<String>) {
        runCatching { organizationStore.setTags(script.id, tags) }
            .onSuccess { _message.value = "已更新「${script.name}」标签" }
            .onFailure { err ->
                Timber.w(err, "updateTags failed for %s", script.id)
                _message.value = "更新标签失败"
            }
    }

    fun run(script: Script, target: ScriptTarget? = null) {
        session.start(script, target ?: session.defaultTargetFor(script))
    }

    fun stop(script: Script) = session.stop(script.id)

    fun import(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonCancellation {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        ScriptArchive.import(input, store.root, displayName(uri))
                    } ?: ScriptArchive.ImportResult.Failed(context.getString(R.string.scripts_cannot_read_file))
                }.getOrElse {
                    Timber.e(it, "import failed")
                    ScriptArchive.ImportResult.Failed(it.message ?: context.getString(R.string.scripts_imported_failed, ""))
                }
            }
            applyImportResult(result, isExample = false)
        }
    }

    fun showExamples() {
        viewModelScope.launch {
            _examples.value = withContext(Dispatchers.IO) {
                runCatchingNonCancellation { bundledExamples.list() }
                    .onFailure { Timber.w(it, "Failed to list bundled examples") }
                    .getOrDefault(emptyList())
            }
        }
    }

    fun dismissExamples() {
        _examples.value = null
    }

    fun addExample(example: BundledExamples.Example) {
        _examples.value = null
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonCancellation { bundledExamples.install(example, store.root) }.getOrElse {
                    Timber.e(it, "installing example %s failed", example.assetName)
                    ScriptArchive.ImportResult.Failed(it.message ?: example.assetName)
                }
            }
            applyImportResult(result, isExample = true)
        }
    }

    /** 用户对 [ScriptsUiState.importConflict] 的决定。 */
    fun resolveImportConflict(overwrite: Boolean) {
        val pending = _importConflict.value ?: return
        _importConflict.value = null
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingNonCancellation {
                    ScriptArchive.resolveConflict(pending.conflict, overwrite)
                }.getOrElse { err ->
                    Timber.w(err, "resolveImportConflict(overwrite=%s) failed", overwrite)
                    ScriptArchive.ImportResult.Failed(err.message ?: "处理导入冲突失败")
                }
            }
            applyImportResult(result, pending.isExample)
        }
    }

    private fun applyImportResult(result: ScriptArchive.ImportResult, isExample: Boolean) {
        when (result) {
            is ScriptArchive.ImportResult.Imported -> {
                store.refresh()
                _addedScriptId.value = result.dir.name
                _message.value = context.getString(R.string.scripts_imported_success, result.dir.name)
            }
            is ScriptArchive.ImportResult.Failed ->
                _message.value = context.getString(R.string.scripts_imported_failed, result.reason)
            is ScriptArchive.ImportResult.Conflict -> {
                val previous = _importConflict.value
                if (previous != null) {
                    runCatching { ScriptArchive.resolveConflict(previous.conflict, overwrite = false) }
                        .onFailure { Timber.w(it, "Failed to clean up replaced import conflict staging dir") }
                }
                _importConflict.value = PendingConflict(result, isExample)
            }
        }
    }

    fun importFromUrl(url: String, saveAsSubscription: Boolean, subscriptionName: String) {
        if (url.isBlank() || _isSyncingSubscriptions.value) return
        viewModelScope.launch {
            _isSyncingSubscriptions.value = true
            try {
                val summary = if (saveAsSubscription) {
                    subscriptionManager.addSubscription(subscriptionName, url).second
                } else {
                    subscriptionManager.importFromUrl(url, overwrite = true)
                }
                val rollbackNote = if (summary.rolledBackIds.isNotEmpty()) "，已回滚 ${summary.rolledBackIds.size} 个失败更新" else ""
                if (summary.count > 0) {
                    _addedScriptId.value = summary.importedIds.first()
                    val errNote = if (summary.errors.isNotEmpty()) "（${summary.errors.size} 个失败$rollbackNote）" else ""
                    _message.value = "已导入/更新 ${summary.count} 个脚本$errNote"
                } else {
                    _message.value = "导入失败: ${summary.errors.firstOrNull() ?: "未找到脚本"}$rollbackNote"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.e(t, "importFromUrl failed for %s", url)
                _message.value = "导入失败: ${t.message ?: "未知错误"}"
            } finally {
                _isSyncingSubscriptions.value = false
            }
        }
    }

    fun syncSubscription(id: String) {
        if (_isSyncingSubscriptions.value) return
        viewModelScope.launch {
            _isSyncingSubscriptions.value = true
            try {
                val sub = subscriptionManager.subscriptions.value.firstOrNull { it.id == id }
                if (sub != null) {
                    val zips = runCatchingNonCancellation { subscriptionManager.listGitHubZipFiles(sub.url) }
                        .onFailure { Timber.w(it, "listGitHubZipFiles failed for %s", sub.url) }
                        .getOrNull()
                        .orEmpty()
                    if (zips.isNotEmpty()) {
                        _remoteZipPicker.value = RemoteZipPickerState(
                            subscriptionId = sub.id,
                            repoName = sub.name,
                            zips = zips,
                        )
                        return@launch
                    }
                }
                val summary = subscriptionManager.syncSubscription(id)
                val rollbackNote = if (summary.rolledBackIds.isNotEmpty()) "（已回滚 ${summary.rolledBackIds.size} 个失败更新）" else ""
                val skipNote = if (summary.skippedCount > 0) "，无变化跳过 ${summary.skippedCount} 个" else ""
                _message.value = when {
                    summary.count > 0 -> "订阅增量更新完成：更新 ${summary.count} 个$skipNote$rollbackNote"
                    summary.skippedCount > 0 && summary.errors.isEmpty() -> "已是最新版本（${summary.skippedCount} 个脚本无变化）"
                    else -> "订阅更新失败: ${summary.errors.firstOrNull() ?: "未知错误"}$rollbackNote"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.e(t, "syncSubscription failed for %s", id)
                _message.value = "订阅更新失败: ${t.message ?: "未知错误"}"
            } finally {
                _isSyncingSubscriptions.value = false
            }
        }
    }

    fun syncAllSubscriptions() {
        if (_isSyncingSubscriptions.value) return
        val subs = subscriptionManager.subscriptions.value
        if (subs.size == 1) {
            syncSubscription(subs.first().id)
            return
        }
        viewModelScope.launch {
            _isSyncingSubscriptions.value = true
            try {
                val summary = subscriptionManager.syncAllSubscriptions()
                val skipNote = if (summary.skippedCount > 0) "，无变化跳过 ${summary.skippedCount} 个" else ""
                _message.value = when {
                    summary.count > 0 -> "全部订阅增量更新完成：更新 ${summary.count} 个$skipNote"
                    summary.skippedCount > 0 && summary.errors.isEmpty() -> "全部订阅均为最新版本（${summary.skippedCount} 个无变化）"
                    else -> summary.errors.firstOrNull() ?: "暂无可更新的订阅"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.e(t, "syncAllSubscriptions failed")
                _message.value = "全部订阅更新失败: ${t.message ?: "未知错误"}"
            } finally {
                _isSyncingSubscriptions.value = false
            }
        }
    }

    fun downloadRemoteZip(zip: RemoteZipItem) {
        val current = _remoteZipPicker.value ?: return
        if (current.downloadingPath != null) return
        viewModelScope.launch {
            _remoteZipPicker.value = current.copy(downloadingPath = zip.path)
            try {
                val summary = subscriptionManager.importFromUrl(zip.downloadUrl, overwrite = true)
                subscriptionManager.markSubscriptionUpdated(
                    id = current.subscriptionId,
                    count = summary.count,
                    error = summary.errors.firstOrNull(),
                    rollbackCount = summary.rolledBackIds.size,
                )
                if (summary.count > 0) {
                    _addedScriptId.value = summary.importedIds.first()
                    _message.value = "已下载并导入 ${zip.name}"
                    val latest = _remoteZipPicker.value
                    if (latest != null) {
                        _remoteZipPicker.value = latest.copy(
                            downloadingPath = null,
                            downloadedPaths = latest.downloadedPaths + zip.path,
                        )
                    }
                } else {
                    _message.value = "下载失败: ${summary.errors.firstOrNull() ?: "未知错误"}"
                    _remoteZipPicker.value = _remoteZipPicker.value?.copy(downloadingPath = null)
                }
            } catch (ce: CancellationException) {
                _remoteZipPicker.value = _remoteZipPicker.value?.copy(downloadingPath = null)
                throw ce
            } catch (t: Throwable) {
                Timber.e(t, "downloadRemoteZip failed for %s", zip.downloadUrl)
                _message.value = "下载失败: ${t.message ?: "未知错误"}"
                _remoteZipPicker.value = _remoteZipPicker.value?.copy(downloadingPath = null)
            }
        }
    }

    fun dismissRemoteZipPicker() {
        if (_remoteZipPicker.value?.downloadingPath != null) return
        _remoteZipPicker.value = null
    }

    fun removeSubscription(id: String) {
        runCatching { subscriptionManager.removeSubscription(id) }
            .onFailure { Timber.w(it, "removeSubscription failed for %s", id) }
    }

    fun rollbackScript(scriptId: String, snapshotId: String? = null) {
        if (_isSyncingSubscriptions.value) return
        viewModelScope.launch {
            _isSyncingSubscriptions.value = true
            try {
                val res = subscriptionManager.rollbackScript(scriptId, snapshotId)
                res.onSuccess { rb ->
                    _message.value = "已回滚「${rb.scriptId}」至历史快照（恢复 ${rb.restoredFileCount} 个文件）"
                }.onFailure { err ->
                    _message.value = "回滚失败: ${err.message ?: "未知错误"}"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.e(t, "rollbackScript failed for %s", scriptId)
                _message.value = "回滚失败: ${t.message ?: "未知错误"}"
            } finally {
                _isSyncingSubscriptions.value = false
            }
        }
    }

    fun consumeAddedScript() {
        _addedScriptId.value = null
    }

    fun consumeMessage() {
        _message.value = null
    }

    fun exportFullBackup(uri: Uri) {
        if (_isBackupBusy.value) return
        viewModelScope.launch {
            _isBackupBusy.value = true
            try {
                val result = withContext(Dispatchers.IO) {
                    val out = context.contentResolver.openOutputStream(uri)
                        ?: return@withContext Result.failure(IllegalStateException("无法打开目标导出文件"))
                    out.use { stream ->
                        FullBackupArchive.export(
                            scriptsRoot = store.root,
                            globalKvDir = context.getExternalFilesDir(null)?.let { File(it, "kv") },
                            organizationFile = File(context.filesDir, ScriptOrganizationStore.FILE_NAME),
                            subscriptionsFile = File(context.filesDir, "script_subscriptions.json"),
                            schedulesJson = scriptScheduler.exportSchedulesJson(),
                            appVersionName = BuildConfig.VERSION_NAME,
                            output = stream,
                            logStore = persistentLogStore,
                        )
                    }
                }
                result.onSuccess { summary ->
                    val m = summary.manifest
                    _message.value = "整机备份导出成功：${m.scriptCount} 个脚本、${m.templateFileCount} 个模板、${m.globalKvCount} 组全局变量"
                }.onFailure { err ->
                    _message.value = "整机备份导出失败：${err.message ?: "未知错误"}"
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.e(t, "exportFullBackup failed")
                _message.value = "整机备份导出失败：${t.message ?: "未知错误"}"
            } finally {
                _isBackupBusy.value = false
            }
        }
    }

    fun prepareRestoreBackup(uri: Uri) {
        if (_isBackupBusy.value) return
        val stagedFile = File(context.cacheDir, "mcbackup-preview-${UUID.randomUUID()}.mcbackup")
        viewModelScope.launch {
            _isBackupBusy.value = true
            try {
                val inspectResult = withContext(Dispatchers.IO) {
                    val copied = runCatchingNonCancellation {
                        val input = context.contentResolver.openInputStream(uri)
                            ?: error("无法读取所选备份文件")
                        input.use { src ->
                            stagedFile.outputStream().use { dst ->
                                copyStreamWithLimit(src, dst, MAX_BACKUP_STAGE_BYTES)
                            }
                        }
                    }
                    if (copied.isFailure) {
                        stagedFile.delete()
                        return@withContext BackupInspectResult.Failed(
                            copied.exceptionOrNull()?.message ?: "读取备份文件失败",
                        )
                    }
                    stagedFile.inputStream().use { FullBackupArchive.inspect(it, store.root) }
                }
                when (inspectResult) {
                    is BackupInspectResult.Success -> {
                        _pendingBackupRestore.value?.stagedFile?.delete()
                        _pendingBackupRestore.value = PendingBackupRestore(
                            manifest = inspectResult.manifest,
                            conflictingScriptIds = inspectResult.conflictingScriptIds,
                            stagedFile = stagedFile,
                        )
                    }
                    is BackupInspectResult.Failed -> {
                        stagedFile.delete()
                        _message.value = inspectResult.reason
                    }
                }
            } catch (ce: CancellationException) {
                if (_pendingBackupRestore.value?.stagedFile != stagedFile) {
                    stagedFile.delete()
                }
                throw ce
            } catch (t: Throwable) {
                if (_pendingBackupRestore.value?.stagedFile != stagedFile) {
                    stagedFile.delete()
                }
                Timber.e(t, "prepareRestoreBackup failed")
                _message.value = "读取备份文件失败：${t.message ?: "未知错误"}"
            } finally {
                _isBackupBusy.value = false
            }
        }
    }

    fun confirmRestoreBackup(mode: BackupImportMode) {
        val pending = _pendingBackupRestore.value ?: return
        if (_isBackupBusy.value) return
        _pendingBackupRestore.value = null
        viewModelScope.launch {
            _isBackupBusy.value = true
            try {
                val result = withContext(Dispatchers.IO) {
                    try {
                        pending.stagedFile.inputStream().use { stream ->
                            FullBackupArchive.import(
                                input = stream,
                                scriptsRoot = store.root,
                                globalKvDir = context.getExternalFilesDir(null)?.let { File(it, "kv") },
                                organizationFile = File(context.filesDir, ScriptOrganizationStore.FILE_NAME),
                                subscriptionsFile = File(context.filesDir, "script_subscriptions.json"),
                                onImportSchedules = { raw, overwrite ->
                                    scriptScheduler.importSchedulesJson(raw, overwrite)
                                },
                                mode = mode,
                                checkSyntax = true,
                                logStore = persistentLogStore,
                            )
                        }
                    } finally {
                        pending.stagedFile.delete()
                    }
                }
                when (result) {
                    is BackupImportResult.Success -> {
                        store.refresh()
                        organizationStore.reload()
                        subscriptionManager.reload()
                        val s = result.summary
                        _message.value = "恢复完成：新增 ${s.importedScripts.size}、覆盖 ${s.overwrittenScripts.size}、跳过 ${s.skippedScripts.size}，全局变量 ${s.restoredGlobalKvCount} 组，定时 ${s.restoredScheduleCount} 条"
                    }
                    is BackupImportResult.Failed -> {
                        _message.value = result.reason
                    }
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.e(t, "confirmRestoreBackup failed")
                _message.value = "恢复备份失败：${t.message ?: "未知错误"}"
            } finally {
                _isBackupBusy.value = false
            }
        }
    }

    fun dismissRestoreBackup() {
        val pending = _pendingBackupRestore.value ?: return
        _pendingBackupRestore.value = null
        pending.stagedFile.delete()
    }

    // ----------------- 资源站 (hwsawf.asia) 与分享码下载 -----------------

    fun openShareCodeDialog(initialInput: String = "") {
        _portalShareDialog.value = PortalShareDialogState(inputCode = initialInput)
    }

    fun updateShareCodeInput(input: String) {
        val cur = _portalShareDialog.value ?: PortalShareDialogState()
        _portalShareDialog.value = cur.copy(inputCode = input, error = null)
    }

    fun dismissShareCodeDialog() {
        val cur = _portalShareDialog.value
        if (cur?.isDownloading == true) return
        _portalShareDialog.value = null
    }

    fun lookupShareCode(rawInput: String) {
        val cur = _portalShareDialog.value ?: PortalShareDialogState(inputCode = rawInput)
        if (cur.isLookingUp || cur.isDownloading) return
        viewModelScope.launch {
            _portalShareDialog.value = cur.copy(
                inputCode = rawInput,
                isLookingUp = true,
                resolvedItem = null,
                error = null,
            )
            when (val res = portalRepository.lookupShareCode(rawInput)) {
                is PortalShareLookupResult.Found -> {
                    _portalShareDialog.value = _portalShareDialog.value?.copy(
                        isLookingUp = false,
                        resolvedItem = res.item,
                        error = null,
                    )
                }
                PortalShareLookupResult.NotFound -> {
                    _portalShareDialog.value = _portalShareDialog.value?.copy(
                        isLookingUp = false,
                        error = "未找到该分享码对应的脚本或扩展插件，请核对编号后重试",
                    )
                }
                is PortalShareLookupResult.Expired -> {
                    _portalShareDialog.value = _portalShareDialog.value?.copy(
                        isLookingUp = false,
                        error = res.message,
                    )
                }
                is PortalShareLookupResult.LimitReached -> {
                    _portalShareDialog.value = _portalShareDialog.value?.copy(
                        isLookingUp = false,
                        error = res.message,
                    )
                }
                is PortalShareLookupResult.Failed -> {
                    _portalShareDialog.value = _portalShareDialog.value?.copy(
                        isLookingUp = false,
                        error = res.reason,
                    )
                }
            }
        }
    }

    fun downloadShareItem(item: PortalShareItem) {
        val cur = _portalShareDialog.value ?: return
        if (cur.isDownloading) return
        viewModelScope.launch {
            _portalShareDialog.value = cur.copy(isDownloading = true, error = null)
            val tmpFile = File(context.cacheDir, "portal-share-${UUID.randomUUID()}.bin")
            try {
                val dl = portalRepository.downloadVerifiedToFile(
                    url = item.downloadUrl,
                    destFile = tmpFile,
                    expectedSha256 = item.sha256,
                )
                val downloaded = dl.getOrElse { err ->
                    _portalShareDialog.value = _portalShareDialog.value?.copy(
                        isDownloading = false,
                        error = err.message ?: "下载失败",
                    )
                    return@launch
                }
                if (item.isExtension) {
                    val installed = installExtensionFile(downloaded, item.name, item.downloadUrl)
                    installed.fold(
                        onSuccess = { msg ->
                            _portalShareDialog.value = null
                            _message.value = "已通过分享码 ${item.shareCode}：$msg"
                        },
                        onFailure = { err ->
                            _portalShareDialog.value = _portalShareDialog.value?.copy(
                                isDownloading = false,
                                error = "安装扩展插件失败：${err.message ?: "未知错误"}",
                            )
                        },
                    )
                } else {
                    val result = installDownloadedScriptFile(downloaded, item.name)
                    _portalShareDialog.value = null
                    applyImportResult(result, isExample = false)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "downloadShareItem(%s) failed", item.shareCode)
                _portalShareDialog.value = _portalShareDialog.value?.copy(
                    isDownloading = false,
                    error = "下载导入失败：${t.message ?: "未知错误"}",
                )
            } finally {
                tmpFile.delete()
            }
        }
    }

    fun openPortalMarket() {
        val existing = _portalMarketDialog.value
        if (existing == null) {
            _portalMarketDialog.value = PortalMarketDialogState(
                portalBaseUrl = appSettings.portalBaseUrl.value,
                isLoading = true,
            )
        }
        refreshPortalMarket()
    }

    fun dismissPortalMarket() {
        if (_portalMarketDialog.value?.busyItemKey != null) return
        _portalMarketDialog.value = null
    }

    fun searchPortalMarket(query: String) {
        val cur = _portalMarketDialog.value ?: PortalMarketDialogState(portalBaseUrl = appSettings.portalBaseUrl.value)
        _portalMarketDialog.value = cur.copy(searchQuery = query)
        refreshPortalMarket(queryOverride = query)
    }

    fun updatePortalBaseUrl(newUrl: String) {
        appSettings.setPortalBaseUrl(newUrl)
        _message.value = "资源站地址已更新为 ${appSettings.portalBaseUrl.value}"
        refreshPortalMarket()
    }

    fun refreshPortalMarket(queryOverride: String? = null) {
        val cur = _portalMarketDialog.value ?: PortalMarketDialogState(portalBaseUrl = appSettings.portalBaseUrl.value)
        val q = queryOverride ?: cur.searchQuery
        viewModelScope.launch {
            _portalMarketDialog.value = cur.copy(
                portalBaseUrl = appSettings.portalBaseUrl.value,
                searchQuery = q,
                isLoading = true,
                error = null,
            )
            val scriptsRes = portalRepository.fetchScripts(query = q, platform = "android")
            val extsRes = portalRepository.fetchExtensions(query = q)
            val errMsg = buildList {
                scriptsRes.exceptionOrNull()?.let { add(it.message ?: "加载脚本库失败") }
                extsRes.exceptionOrNull()?.let { add(it.message ?: "加载扩展插件失败") }
            }.joinToString("；").takeIf { it.isNotEmpty() }
            _portalMarketDialog.value = _portalMarketDialog.value?.copy(
                portalBaseUrl = appSettings.portalBaseUrl.value,
                isLoading = false,
                scripts = scriptsRes.getOrElse { _portalMarketDialog.value?.scripts.orEmpty() },
                extensions = extsRes.getOrElse { _portalMarketDialog.value?.extensions.orEmpty() },
                error = errMsg,
            )
        }
    }

    fun downloadPortalScript(item: PortalScriptItem) {
        val cur = _portalMarketDialog.value ?: return
        if (cur.busyItemKey != null) return
        val key = "script:${item.id}"
        viewModelScope.launch {
            _portalMarketDialog.value = cur.copy(busyItemKey = key, error = null)
            val tmpFile = File(context.cacheDir, "portal-script-${UUID.randomUUID()}.bin")
            try {
                val dl = portalRepository.downloadVerifiedToFile(
                    url = item.downloadUrl,
                    destFile = tmpFile,
                    expectedSha256 = item.sha256,
                )
                val downloaded = dl.getOrElse { err ->
                    _portalMarketDialog.value = _portalMarketDialog.value?.copy(
                        busyItemKey = null,
                        error = err.message ?: "下载脚本失败",
                    )
                    return@launch
                }
                val result = installDownloadedScriptFile(downloaded, item.name)
                _portalMarketDialog.value = _portalMarketDialog.value?.copy(busyItemKey = null)
                applyImportResult(result, isExample = false)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "downloadPortalScript(%d) failed", item.id)
                _portalMarketDialog.value = _portalMarketDialog.value?.copy(
                    busyItemKey = null,
                    error = "导入脚本失败：${t.message ?: "未知错误"}",
                )
            } finally {
                tmpFile.delete()
            }
        }
    }

    fun subscribePortalScript(item: PortalScriptItem) {
        _portalMarketDialog.value = null
        importFromUrl(
            url = item.downloadUrl,
            saveAsSubscription = true,
            subscriptionName = "${item.name} (${appSettings.portalBaseUrl.value.removePrefix("https://").removePrefix("http://")})",
        )
    }

    fun subscribePortalFeed() {
        val feedUrl = portalRepository.portalScriptsFeedUrl()
        _portalMarketDialog.value = null
        importFromUrl(
            url = feedUrl,
            saveAsSubscription = true,
            subscriptionName = "资源站脚本库 (${appSettings.portalBaseUrl.value.removePrefix("https://").removePrefix("http://")})",
        )
    }

    fun downloadPortalExtension(item: PortalExtensionItem) {
        val cur = _portalMarketDialog.value ?: return
        if (cur.busyItemKey != null) return
        val key = "ext:${item.slug}"
        viewModelScope.launch {
            _portalMarketDialog.value = cur.copy(busyItemKey = key, error = null)
            val tmpFile = File(context.cacheDir, "portal-ext-${UUID.randomUUID()}.bin")
            try {
                val dl = portalRepository.downloadVerifiedToFile(
                    url = item.downloadUrl,
                    destFile = tmpFile,
                    expectedSha256 = item.sha256,
                )
                val downloaded = dl.getOrElse { err ->
                    _portalMarketDialog.value = _portalMarketDialog.value?.copy(
                        busyItemKey = null,
                        error = err.message ?: "下载插件失败",
                    )
                    return@launch
                }
                val installed = installExtensionFile(downloaded, item.filename.ifBlank { item.name }, item.downloadUrl)
                _portalMarketDialog.value = _portalMarketDialog.value?.copy(busyItemKey = null)
                installed.fold(
                    onSuccess = { msg ->
                        _message.value = msg
                    },
                    onFailure = { err ->
                        _portalMarketDialog.value = _portalMarketDialog.value?.copy(
                            error = "安装扩展插件失败：${err.message ?: "未知错误"}",
                        )
                    },
                )
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                Timber.w(t, "downloadPortalExtension(%s) failed", item.slug)
                _portalMarketDialog.value = _portalMarketDialog.value?.copy(
                    busyItemKey = null,
                    error = "安装扩展插件失败：${t.message ?: "未知错误"}",
                )
            } finally {
                tmpFile.delete()
            }
        }
    }

    private suspend fun installDownloadedScriptFile(file: File, displayName: String): ScriptArchive.ImportResult =
        withContext(Dispatchers.IO) {
            if (isZipArchive(file)) {
                file.inputStream().use { input ->
                    ScriptArchive.import(input, store.root, suggestedName = displayName)
                }
            } else {
                // 兼容单文件 .lua 脚本直接导入：先执行静态语法预检再打包为标准脚本目录
                val source = file.readText(Charsets.UTF_8)
                val check = LuaSyntaxChecker.checkSource(source, "main.lua")
                if (check is com.xaxaxax.moonclicker.script.LuaSyntaxResult.Invalid) {
                    val issue = check.firstError
                    val detail = "第 ${issue.line} 行：${issue.message}"
                    return@withContext ScriptArchive.ImportResult.Failed("Lua 语法预检未通过（$detail）")
                }
                val safeFolder = sanitizeImportDisplayName(displayName.substringBeforeLast('.'))
                val targetDir = uniqueScriptDir(safeFolder)
                targetDir.mkdirs()
                File(targetDir, "main.lua").writeText(source, Charsets.UTF_8)
                ScriptArchive.ImportResult.Imported(targetDir)
            }
        }

    private suspend fun installExtensionFile(file: File, suggestedName: String, sourceUrl: String): Result<String> =
        withContext(Dispatchers.IO) {
            if (PikafishNnueManager.isPikafishNnuePayload(file, suggestedName)) {
                return@withContext pikafishNnueManager.installFromFile(
                    sourceFile = file,
                    sourceUrl = sourceUrl,
                ).map { "已解压并重命名为 pikafish.nnue，皮卡鱼引擎已就绪" }
            }
            val isZip = isZipArchive(file)
            val lower = suggestedName.lowercase()
            if (isZip && (lower.contains("ocr-pack") || lower.contains("paddleocr") || lower.contains("ocr"))) {
                val ocrRes = ocrManager.importFromZip(file)
                if (ocrRes.isSuccess) {
                    return@withContext Result.success("已下载并安装 OCR 文字识别模型包")
                }
            }
            val compRes = if (isZip) {
                file.inputStream().use { input ->
                    customComponentManager.importFromZip(
                        input = input,
                        suggestedName = suggestedName,
                        sourceType = "PORTAL",
                        sourceUrl = sourceUrl,
                    )
                }
            } else {
                file.inputStream().use { input ->
                    customComponentManager.importSingleFile(
                        input = input,
                        fileName = suggestedName,
                        sourceType = "PORTAL",
                        sourceUrl = sourceUrl,
                    )
                }
            }
            compRes.map { comp -> "已安装扩展插件「${comp.name}」（${comp.fileCount} 个文件）" }
        }

    private fun isZipArchive(file: File): Boolean {
        if (!file.isFile || file.length() < 4L) return false
        return runCatching {
            file.inputStream().use { inp ->
                val sig = ByteArray(4)
                inp.read(sig) == 4 && sig[0] == 0x50.toByte() && sig[1] == 0x4B.toByte()
            }
        }.getOrDefault(false)
    }

    private fun uniqueScriptDir(baseName: String): File {
        var candidate = File(store.root, baseName)
        var index = 2
        while (candidate.exists()) {
            candidate = File(store.root, "${baseName}_$index")
            index++
        }
        return candidate
    }

    override fun onCleared() {
        super.onCleared()
        _pendingBackupRestore.value?.stagedFile?.delete()
        _pendingBackupRestore.value = null
        _importConflict.value?.let { pending ->
            runCatching { ScriptArchive.resolveConflict(pending.conflict, overwrite = false) }
                .onFailure { Timber.w(it, "Failed to clean up pending import conflict onCleared") }
        }
        _importConflict.value = null
    }

    private fun displayName(uri: Uri): String =
        sanitizeImportDisplayName(uri.lastPathSegment)

    companion object {
        private const val MAX_BACKUP_STAGE_BYTES = 256L * 1024L * 1024L
    }
}

internal fun sanitizeImportDisplayName(rawSegment: String?): String {
    val leaf = rawSegment
        ?.substringAfterLast('/')
        ?.substringAfterLast('\\')
        ?.trim()
        .orEmpty()
    if (leaf.isEmpty() || leaf == "." || leaf == ".." || leaf.contains("..")) return "script"
    return leaf
}
