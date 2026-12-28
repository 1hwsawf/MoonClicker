package com.xaxaxax.moonclicker.ui.scripts

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.automirrored.filled.Label
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Storefront
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.AssistChip
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Checkbox
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.engine.state.EngineRunState
import com.xaxaxax.moonclicker.script.Script
import com.xaxaxax.moonclicker.script.BackupImportMode
import com.xaxaxax.moonclicker.script.FullBackupArchive
import com.xaxaxax.moonclicker.script.ScriptOrganizationEntry
import com.xaxaxax.moonclicker.script.ScriptSessionState
import com.xaxaxax.moonclicker.script.RemoteZipItem
import com.xaxaxax.moonclicker.script.ScriptRollbackSnapshot
import com.xaxaxax.moonclicker.portal.PortalExtensionItem
import com.xaxaxax.moonclicker.portal.PortalScriptItem
import com.xaxaxax.moonclicker.portal.PortalShareItem
import com.xaxaxax.moonclicker.script.ScriptSubscription
import com.xaxaxax.moonclicker.ui.component.ShizukuSetupDialog
import com.xaxaxax.moonclicker.ui.component.ShizukuStatusBar
import com.xaxaxax.moonclicker.backend.AccessibilityHealthMonitor
import com.xaxaxax.moonclicker.backend.AccessibilityHealthState
import com.xaxaxax.moonclicker.ui.theme.MoonClickerTheme
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ScriptsScreen(
    onNavigateToDetail: (String) -> Unit,
    viewModel: ScriptsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    val message by viewModel.message.collectAsState()
    val addedScriptId by viewModel.addedScriptId.collectAsState()
    val context = LocalContext.current

    // 使用者可能剛從檔案管理員丟了資料夾進來，回到這頁時重掃一次才看得到。
    LaunchedEffect(Unit) { viewModel.refresh() }

    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        viewModel.consumeMessage()
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(viewModel::import) }

    val exportBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/octet-stream")
    ) { uri -> uri?.let(viewModel::exportFullBackup) }

    val importBackupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri -> uri?.let(viewModel::prepareRestoreBackup) }

    var showShizukuSetup by rememberSaveable { mutableStateOf(false) }

    if (showShizukuSetup) {
        ShizukuSetupDialog(onDismiss = { showShizukuSetup = false })
    }

    ScriptsScreenContent(
        uiState = uiState,
        onShizukuAction = { showShizukuSetup = true },
        onOpenAccessibilitySettings = { AccessibilityHealthMonitor.openAccessibilitySettings(context) },
        onRefresh = viewModel::refresh,
        onImport = { importLauncher.launch(arrayOf("application/zip", "application/octet-stream")) },
        onPlay = { viewModel.run(it) },
        onStop = viewModel::stop,
        onOpen = { onNavigateToDetail(it.id) },
        onResolveImportConflict = viewModel::resolveImportConflict,
        onShowExamples = viewModel::showExamples,
        onDismissExamples = viewModel::dismissExamples,
        onAddExample = { viewModel.addExample(it.example) },
        addedScriptId = addedScriptId,
        onAddedScriptShown = viewModel::consumeAddedScript,
        onImportFromUrl = viewModel::importFromUrl,
        onSyncSubscription = viewModel::syncSubscription,
        onSyncAllSubscriptions = viewModel::syncAllSubscriptions,
        onRemoveSubscription = viewModel::removeSubscription,
        onRollbackScript = viewModel::rollbackScript,
        onDownloadRemoteZip = viewModel::downloadRemoteZip,
        onDismissRemoteZipPicker = viewModel::dismissRemoteZipPicker,
        onSearchQueryChange = viewModel::setSearchQuery,
        onSelectTag = viewModel::selectTag,
        onTogglePinnedOnly = viewModel::togglePinnedOnly,
        onClearFilters = viewModel::clearFilters,
        onTogglePin = viewModel::togglePin,
        onUpdateTags = viewModel::updateTags,
        onExportFullBackup = {
            val stamp = SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date())
            exportBackupLauncher.launch("MoonClicker_${stamp}${FullBackupArchive.FILE_EXTENSION}")
        },
        onImportFullBackup = {
            importBackupLauncher.launch(arrayOf("application/octet-stream", "application/zip", "*/*"))
        },
        onConfirmRestoreBackup = viewModel::confirmRestoreBackup,
        onDismissRestoreBackup = viewModel::dismissRestoreBackup,
        onOpenShareCode = { viewModel.openShareCodeDialog() },
        onShareCodeInputChange = viewModel::updateShareCodeInput,
        onLookupShareCode = viewModel::lookupShareCode,
        onDownloadShareItem = viewModel::downloadShareItem,
        onDismissShareCode = viewModel::dismissShareCodeDialog,
        onOpenPortalMarket = viewModel::openPortalMarket,
        onSearchPortalMarket = viewModel::searchPortalMarket,
        onRefreshPortalMarket = { viewModel.refreshPortalMarket() },
        onUpdatePortalBaseUrl = viewModel::updatePortalBaseUrl,
        onDownloadPortalScript = viewModel::downloadPortalScript,
        onSubscribePortalScript = viewModel::subscribePortalScript,
        onSubscribePortalFeed = viewModel::subscribePortalFeed,
        onDownloadPortalExtension = viewModel::downloadPortalExtension,
        onDismissPortalMarket = viewModel::dismissPortalMarket,
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ScriptsScreenContent(
    uiState: ScriptsUiState = ScriptsUiState(),
    onShizukuAction: () -> Unit = {},
    onOpenAccessibilitySettings: () -> Unit = {},
    onRefresh: () -> Unit = {},
    onImport: () -> Unit = {},
    onPlay: (Script) -> Unit = {},
    onStop: (Script) -> Unit = {},
    onOpen: (Script) -> Unit = {},
    onResolveImportConflict: (overwrite: Boolean) -> Unit = {},
    onShowExamples: () -> Unit = {},
    onDismissExamples: () -> Unit = {},
    onAddExample: (ExampleItem) -> Unit = {},
    addedScriptId: String? = null,
    onAddedScriptShown: () -> Unit = {},
    onImportFromUrl: (url: String, saveAsSubscription: Boolean, name: String) -> Unit = { _, _, _ -> },
    onSyncSubscription: (String) -> Unit = {},
    onSyncAllSubscriptions: () -> Unit = {},
    onRemoveSubscription: (String) -> Unit = {},
    onRollbackScript: (scriptId: String, snapshotId: String?) -> Unit = { _, _ -> },
    onDownloadRemoteZip: (RemoteZipItem) -> Unit = {},
    onDismissRemoteZipPicker: () -> Unit = {},
    onSearchQueryChange: (String) -> Unit = {},
    onSelectTag: (String?) -> Unit = {},
    onTogglePinnedOnly: () -> Unit = {},
    onClearFilters: () -> Unit = {},
    onTogglePin: (Script) -> Unit = {},
    onUpdateTags: (Script, List<String>) -> Unit = { _, _ -> },
    onExportFullBackup: () -> Unit = {},
    onImportFullBackup: () -> Unit = {},
    onConfirmRestoreBackup: (BackupImportMode) -> Unit = {},
    onDismissRestoreBackup: () -> Unit = {},
    onOpenShareCode: () -> Unit = {},
    onShareCodeInputChange: (String) -> Unit = {},
    onLookupShareCode: (String) -> Unit = {},
    onDownloadShareItem: (PortalShareItem) -> Unit = {},
    onDismissShareCode: () -> Unit = {},
    onOpenPortalMarket: () -> Unit = {},
    onSearchPortalMarket: (String) -> Unit = {},
    onRefreshPortalMarket: () -> Unit = {},
    onUpdatePortalBaseUrl: (String) -> Unit = {},
    onDownloadPortalScript: (PortalScriptItem) -> Unit = {},
    onSubscribePortalScript: (PortalScriptItem) -> Unit = {},
    onSubscribePortalFeed: () -> Unit = {},
    onDownloadPortalExtension: (PortalExtensionItem) -> Unit = {},
    onDismissPortalMarket: () -> Unit = {},
) {
    uiState.importConflict?.let { conflict ->
        ImportConflictDialog(
            existingName = conflict.existingDir.name,
            isExample = uiState.importConflictIsExample,
            onOverwrite = { onResolveImportConflict(true) },
            onCancel = { onResolveImportConflict(false) },
        )
    }
    uiState.examples?.let { examples ->
        ExamplesDialog(examples = examples, onAdd = onAddExample, onDismiss = onDismissExamples)
    }
    uiState.remoteZipPicker?.let { picker ->
        RemoteZipPickerDialog(
            state = picker,
            onDownload = onDownloadRemoteZip,
            onDismiss = onDismissRemoteZipPicker,
        )
    }
    uiState.pendingBackupRestore?.let { pending ->
        RestoreBackupDialog(
            pending = pending,
            isBusy = uiState.isBackupBusy,
            onMerge = { onConfirmRestoreBackup(BackupImportMode.MERGE_SKIP_EXISTING) },
            onOverwrite = { onConfirmRestoreBackup(BackupImportMode.OVERWRITE_EXISTING) },
            onDismiss = onDismissRestoreBackup,
        )
    }
    uiState.portalShareDialog?.let { shareState ->
        PortalShareCodeDialog(
            portalBaseUrl = uiState.portalBaseUrl,
            state = shareState,
            onInputChange = onShareCodeInputChange,
            onLookup = onLookupShareCode,
            onDownload = onDownloadShareItem,
            onDismiss = onDismissShareCode,
        )
    }
    uiState.portalMarketDialog?.let { marketState ->
        PortalMarketDialog(
            state = marketState,
            initialTab = 0,
            onSearch = onSearchPortalMarket,
            onRefresh = onRefreshPortalMarket,
            onUpdateBaseUrl = onUpdatePortalBaseUrl,
            onOpenShareCode = {
                onDismissPortalMarket()
                onOpenShareCode()
            },
            onDownloadScript = onDownloadPortalScript,
            onSubscribeScript = onSubscribePortalScript,
            onSubscribeFeed = onSubscribePortalFeed,
            onDownloadExtension = onDownloadPortalExtension,
            onDismiss = onDismissPortalMarket,
        )
    }

    val listState = rememberLazyListState()
    LaunchedEffect(addedScriptId, uiState.scripts) {
        val id = addedScriptId ?: return@LaunchedEffect
        val index = uiState.scripts.indexOfFirst { it.id == id }
        if (index < 0) return@LaunchedEffect
        listState.animateScrollToItem(index)
        onAddedScriptShown()
    }
    var addMenuOpen by remember { mutableStateOf(false) }
    var backupMenuOpen by remember { mutableStateOf(false) }
    var showImportUrlDialog by remember { mutableStateOf(false) }
    var showSubscriptionsDialog by remember { mutableStateOf(false) }
    var editingTagsForScript by remember { mutableStateOf<Script?>(null) }

    editingTagsForScript?.let { target ->
        EditScriptTagsDialog(
            scriptName = target.name,
            initialTags = uiState.organization[target.id]?.tags.orEmpty(),
            suggestedTags = uiState.availableTags,
            onSave = { tags ->
                onUpdateTags(target, tags)
                editingTagsForScript = null
            },
            onDismiss = { editingTagsForScript = null },
        )
    }

    if (showImportUrlDialog) {
        ImportUrlDialog(
            isBusy = uiState.isSyncingSubscriptions,
            onConfirm = { url, saveSub, name ->
                showImportUrlDialog = false
                onImportFromUrl(url, saveSub, name)
            },
            onDismiss = { showImportUrlDialog = false },
        )
    }
    if (showSubscriptionsDialog) {
        SubscriptionsDialog(
            subscriptions = uiState.subscriptions,
            rollbackSnapshots = uiState.rollbackSnapshots,
            isSyncing = uiState.isSyncingSubscriptions,
            onSyncOne = onSyncSubscription,
            onSyncAll = onSyncAllSubscriptions,
            onRemove = onRemoveSubscription,
            onRollbackScript = onRollbackScript,
            onAddNew = {
                showSubscriptionsDialog = false
                showImportUrlDialog = true
            },
            onDismiss = { showSubscriptionsDialog = false },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.scripts_title)) },
                actions = {
                    Box {
                        IconButton(
                            onClick = { backupMenuOpen = true },
                            enabled = !uiState.isBackupBusy,
                        ) {
                            Icon(
                                Icons.Default.SwapVert,
                                contentDescription = "整机备份与迁移",
                            )
                        }
                        DropdownMenu(
                            expanded = backupMenuOpen,
                            onDismissRequest = { backupMenuOpen = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("导出整机备份 (.mcbackup)") },
                                onClick = {
                                    backupMenuOpen = false
                                    onExportFullBackup()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("导入整机备份 (.mcbackup)") },
                                onClick = {
                                    backupMenuOpen = false
                                    onImportFullBackup()
                                },
                            )
                        }
                    }
                    IconButton(onClick = onOpenPortalMarket) {
                        Icon(
                            Icons.Default.Storefront,
                            contentDescription = "资源站下载",
                        )
                    }
                    IconButton(onClick = onOpenShareCode) {
                        Icon(
                            Icons.Default.Share,
                            contentDescription = "分享码下载",
                        )
                    }
                    IconButton(onClick = { showSubscriptionsDialog = true }) {
                        Icon(
                            Icons.Default.CloudDownload,
                            contentDescription = stringResource(R.string.scripts_subscriptions),
                        )
                    }
                    IconButton(onClick = onRefresh) {
                        Icon(
                            Icons.Default.Refresh,
                            contentDescription = stringResource(R.string.scripts_refresh),
                        )
                    }
                },
            )
        },
        floatingActionButton = {
            Box {
                FloatingActionButton(onClick = { addMenuOpen = true }) {
                    Icon(Icons.Default.Add, contentDescription = stringResource(R.string.scripts_add))
                }
                DropdownMenu(expanded = addMenuOpen, onDismissRequest = { addMenuOpen = false }) {
                    DropdownMenuItem(
                        text = { Text("输入分享码下载") },
                        onClick = {
                            addMenuOpen = false
                            onOpenShareCode()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("从资源站下载 (脚本/插件)") },
                        onClick = {
                            addMenuOpen = false
                            onOpenPortalMarket()
                        },
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.scripts_import)) },
                        onClick = {
                            addMenuOpen = false
                            onImport()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.scripts_import_url)) },
                        onClick = {
                            addMenuOpen = false
                            showImportUrlDialog = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.scripts_subscriptions)) },
                        onClick = {
                            addMenuOpen = false
                            showSubscriptionsDialog = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.scripts_examples_title)) },
                        onClick = {
                            addMenuOpen = false
                            onShowExamples()
                        },
                    )
                }
            }
        },
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            ShizukuStatusBar(status = uiState.shizukuStatus, onActionClick = onShizukuAction)

            if (AccessibilityHealthMonitor.shouldShowRecoveryBanner(uiState.workMode, uiState.accessibilityHealth)) {
                AccessibilityRecoveryBanner(
                    state = uiState.accessibilityHealth,
                    onRecover = onOpenAccessibilitySettings,
                )
            }

            val hasAnyScripts = uiState.allScriptsCount > 0 || uiState.scripts.isNotEmpty()
            if (!hasAnyScripts) {
                EmptyState(uiState.scriptsPath, onShowExamples)
            } else {
                ScriptSearchAndFilterBar(
                    query = uiState.searchQuery,
                    selectedTag = uiState.selectedTag,
                    pinnedOnly = uiState.pinnedOnly,
                    availableTags = uiState.availableTags,
                    onQueryChange = onSearchQueryChange,
                    onSelectTag = onSelectTag,
                    onTogglePinnedOnly = onTogglePinnedOnly,
                )
                if (uiState.scripts.isEmpty()) {
                    EmptyFilterState(onClearFilters = onClearFilters)
                } else {
                    LazyColumn(modifier = Modifier.fillMaxSize(), state = listState) {
                        items(uiState.scripts, key = { it.id }) { script ->
                            val org = uiState.organization[script.id] ?: ScriptOrganizationEntry()
                            ScriptItem(
                                script = script,
                                session = uiState.sessions[script.id] ?: ScriptSessionState(),
                                pinned = org.pinned,
                                tags = org.tags,
                                onClick = { onOpen(script) },
                                onPlay = { onPlay(script) },
                                onStop = { onStop(script) },
                                onTogglePin = { onTogglePin(script) },
                                onEditTags = { editingTagsForScript = script },
                                onTagClick = { tag -> onSelectTag(tag) },
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 空狀態不是裝飾：沒有內建編輯器，所以「腳本要放哪裡」就是使用者第一個、也是唯一需要
 * 知道的事，路徑必須直接寫在這裡而且可以複製。
 */
@Composable
private fun EmptyState(scriptsPath: String, onShowExamples: () -> Unit) {
    val context = LocalContext.current
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Spacer(modifier = Modifier.size(48.dp))
        Text(
            text = stringResource(R.string.scripts_empty_title),
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = stringResource(R.string.scripts_empty_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Card(modifier = Modifier.fillMaxWidth()) {
            Text(
                text = scriptsPath,
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(12.dp),
            )
        }
        OutlinedButton(onClick = { copyPath(context, scriptsPath) }) {
            Text(stringResource(R.string.scripts_copy_path))
        }
        Spacer(modifier = Modifier.size(12.dp))
        Button(onClick = onShowExamples) {
            Text(stringResource(R.string.scripts_add_example))
        }
    }
}

@Composable
private fun ExamplesDialog(examples: List<ExampleItem>, onAdd: (ExampleItem) -> Unit, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.scripts_examples_title)) },
        text = {
            if (examples.isEmpty()) {
                Text(stringResource(R.string.scripts_examples_empty))
            } else {
                LazyColumn {
                    items(examples, key = { it.example.assetName }) { item ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable { onAdd(item) }
                                .padding(vertical = 12.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = item.example.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    modifier = Modifier.weight(1f),
                                )
                                if (item.installed) {
                                    Text(
                                        text = stringResource(R.string.scripts_examples_added),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            item.example.description?.let {
                                Text(
                                    text = it,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

private fun copyPath(context: Context, path: String) {
    val clipboard = context.getSystemService(ClipboardManager::class.java) ?: return
    clipboard.setPrimaryClip(ClipData.newPlainText("scripts", path))
    Toast.makeText(context, R.string.scripts_path_copied, Toast.LENGTH_SHORT).show()
}

@Composable
fun ScriptItem(
    script: Script,
    session: ScriptSessionState,
    pinned: Boolean = false,
    tags: List<String> = emptyList(),
    onClick: () -> Unit,
    onPlay: () -> Unit,
    onStop: () -> Unit,
    onTogglePin: () -> Unit = {},
    onEditTags: () -> Unit = {},
    onTagClick: (String) -> Unit = {},
) {
    val isThisRunning = session.isRunning
    var menuExpanded by remember(script.id) { mutableStateOf(false) }

    val metaLine = buildString {
        append(targetSummary(script))
        if (tags.isNotEmpty()) {
            append(" · ")
            append(tags.joinToString(" ") { "#$it" })
        }
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 4.dp)
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(
            containerColor = if (isThisRunning) {
                MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.42f)
            } else {
                MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)
            },
        ),
        border = if (isThisRunning) {
            BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f))
        } else {
            null
        },
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (pinned) {
                        Icon(
                            imageVector = Icons.Default.Star,
                            contentDescription = "已置顶",
                            tint = Color(0xFFE6A200),
                            modifier = Modifier.size(14.dp),
                        )
                    }
                    Text(
                        text = script.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    if (isThisRunning) {
                        RunningBadge()
                    }
                    if (script.uniqueId == null) {
                        MissingUniqueIdBadge()
                    }
                }
                Text(
                    text = metaLine,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (!isThisRunning) {
                    (session.startFailure ?: session.runState.summary())?.let { err ->
                        Text(
                            text = err,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // 方案 #07：折叠次要图标至「⋯」菜单，仅保留「⋯」与主启停按钮，释放标题与元信息宽度
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box {
                    IconButton(
                        onClick = { menuExpanded = true },
                        modifier = Modifier.size(34.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.MoreVert,
                            contentDescription = "更多操作",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                    DropdownMenu(
                        expanded = menuExpanded,
                        onDismissRequest = { menuExpanded = false },
                    ) {
                        DropdownMenuItem(
                            text = { Text(if (pinned) "取消置顶收藏" else "置顶收藏") },
                            leadingIcon = {
                                Icon(
                                    imageVector = if (pinned) Icons.Default.Star else Icons.Outlined.StarBorder,
                                    contentDescription = null,
                                    tint = if (pinned) Color(0xFFE6A200) else MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onTogglePin()
                            },
                        )
                        DropdownMenuItem(
                            text = { Text("编辑分组标签") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.Label,
                                    contentDescription = null,
                                )
                            },
                            onClick = {
                                menuExpanded = false
                                onEditTags()
                            },
                        )
                        tags.forEach { tag ->
                            DropdownMenuItem(
                                text = { Text("筛选标签 #$tag") },
                                onClick = {
                                    menuExpanded = false
                                    onTagClick(tag)
                                },
                            )
                        }
                    }
                }

                val actionEnabled = isThisRunning || script.uniqueId != null
                Surface(
                    onClick = { if (isThisRunning) onStop() else onPlay() },
                    enabled = actionEnabled,
                    shape = RoundedCornerShape(10.dp),
                    color = if (isThisRunning) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                    modifier = Modifier.size(36.dp),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        if (isThisRunning) {
                            Icon(
                                imageVector = Icons.Default.Stop,
                                contentDescription = stringResource(R.string.script_detail_stop),
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(18.dp),
                            )
                        } else {
                            Icon(
                                imageVector = Icons.Default.PlayArrow,
                                contentDescription = stringResource(R.string.script_detail_run),
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun targetSummary(script: Script): String = script.display?.let {
    stringResource(R.string.scripts_target_summary_virtual, it.width, it.height)
} ?: stringResource(R.string.script_target_physical)

@Composable
private fun EngineRunState.summary(): String? = when (this) {
    is EngineRunState.Error -> message
    is EngineRunState.Finished -> stringResource(R.string.scripts_status_finished_short)
    is EngineRunState.Stopped -> stringResource(R.string.scripts_status_stopped_short)
    else -> null
}

/**
 * Marks a script as currently executing. With the overlay window gone this list and the
 * status notification are the only places a run is visible.
 */
@Composable
private fun RunningBadge() {
    Row(
        modifier = Modifier
            .background(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = RoundedCornerShape(50),
            )
            .padding(horizontal = 7.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(10.dp),
            strokeWidth = 1.8.dp,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
        )
        Spacer(modifier = Modifier.width(4.dp))
        Text(
            text = stringResource(R.string.script_running_badge),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onPrimaryContainer,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun ImportConflictDialog(existingName: String, isExample: Boolean, onOverwrite: () -> Unit, onCancel: () -> Unit) {
    AlertDialog(
        onDismissRequest = onCancel,
        title = {
            Text(stringResource(if (isExample) R.string.scripts_example_conflict_title else R.string.scripts_import_conflict_title))
        },
        text = {
            Text(
                stringResource(
                    if (isExample) R.string.scripts_example_conflict_message else R.string.scripts_import_conflict_message,
                    existingName,
                )
            )
        },
        confirmButton = {
            TextButton(onClick = onOverwrite) {
                Text(stringResource(if (isExample) R.string.scripts_example_conflict_overwrite else R.string.scripts_import_conflict_overwrite))
            }
        },
        dismissButton = {
            TextButton(onClick = onCancel) { Text(stringResource(R.string.scripts_import_conflict_cancel)) }
        },
    )
}

/** 缺 `uniqueId` 的腳本：可見但不可執行（見 issue #103）。 */
@Composable
private fun MissingUniqueIdBadge() {
    Row(
        modifier = Modifier
            .background(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.small
            )
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = stringResource(R.string.scripts_missing_unique_id_badge),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onErrorContainer
        )
    }
}

@Preview(showBackground = true)
@Composable
fun ScriptsScreenPreview() {
    MoonClickerTheme {
        ScriptsScreenContent(
            uiState = ScriptsUiState(
                scripts = listOf(
                    Script("daily", File("/tmp/daily"), "Daily Check-in", "Open app daily for reward", null, "daily"),
                    Script("legacy", File("/tmp/legacy"), "legacy", "", null, null),
                ),
                scriptsPath = "/storage/emulated/0/Android/data/com.xaxaxax/files/scripts",
            )
        )
    }
}


@Composable
private fun ImportUrlDialog(
    isBusy: Boolean,
    onConfirm: (url: String, saveAsSubscription: Boolean, name: String) -> Unit,
    onDismiss: () -> Unit,
) {
    var url by remember { mutableStateOf("") }
    var saveAsSubscription by remember { mutableStateOf(true) }
    var name by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.scripts_import_url)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it },
                    label = { Text(stringResource(R.string.scripts_import_url_hint)) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.clickable { saveAsSubscription = !saveAsSubscription },
                ) {
                    Checkbox(
                        checked = saveAsSubscription,
                        onCheckedChange = { saveAsSubscription = it },
                    )
                    Text(
                        text = stringResource(R.string.scripts_save_as_subscription),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (saveAsSubscription) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it },
                        label = { Text(stringResource(R.string.scripts_subscription_name_hint)) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                enabled = url.isNotBlank() && !isBusy,
                onClick = { onConfirm(url.trim(), saveAsSubscription, name.trim()) },
            ) {
                Text(stringResource(R.string.scripts_import))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}

@Composable
private fun SubscriptionsDialog(
    subscriptions: List<ScriptSubscription>,
    rollbackSnapshots: Map<String, List<ScriptRollbackSnapshot>>,
    isSyncing: Boolean,
    onSyncOne: (String) -> Unit,
    onSyncAll: () -> Unit,
    onRemove: (String) -> Unit,
    onRollbackScript: (scriptId: String, snapshotId: String?) -> Unit,
    onAddNew: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(stringResource(R.string.scripts_subscriptions))
                if (isSyncing) {
                    CircularProgressIndicator(modifier = Modifier.size(20.dp), strokeWidth = 2.dp)
                }
            }
        },
        text = {
            if (subscriptions.isEmpty()) {
                Text(
                    text = stringResource(R.string.scripts_subscription_empty),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else {
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(subscriptions, key = { it.id }) { sub ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = sub.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    Text(
                                        text = sub.url,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val statusText = sub.lastError?.let { "错误: $it" }
                                        ?: if (sub.lastUpdatedMs == 0L) {
                                            "点击右侧更新按钮查看仓库脚本包"
                                        } else if (sub.lastSkippedCount > 0) {
                                            "已更新 ${sub.scriptCount} 个 · 无变化跳过 ${sub.lastSkippedCount} 个"
                                        } else {
                                            "已同步 ${sub.scriptCount} 个脚本"
                                        }
                                    Text(
                                        text = statusText,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (sub.lastError != null) {
                                            MaterialTheme.colorScheme.error
                                        } else {
                                            MaterialTheme.colorScheme.primary
                                        },
                                    )
                                    sub.lastChangelog?.takeIf { it.isNotBlank() }?.let { changelog ->
                                        Text(
                                            text = "变更：$changelog",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                }
                                IconButton(enabled = !isSyncing, onClick = { onSyncOne(sub.id) }) {
                                    Icon(Icons.Default.Refresh, contentDescription = "更新")
                                }
                                IconButton(enabled = !isSyncing, onClick = { onRemove(sub.id) }) {
                                    Icon(Icons.Default.Delete, contentDescription = "删除")
                                }
                            }
                        }
                    }
                    if (rollbackSnapshots.isNotEmpty()) {
                        item(key = "rollback_header") {
                            Text(
                                text = "历史快照（支持一键回滚）",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.padding(top = 6.dp),
                            )
                        }
                        items(rollbackSnapshots.entries.toList(), key = { "rb_${it.key}" }) { (scriptId, snaps) ->
                            val latest = snaps.firstOrNull() ?: return@items
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = "$scriptId（共 ${snaps.size} 份快照）",
                                            style = MaterialTheme.typography.labelLarge,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        latest.changelog?.takeIf { it.isNotBlank() }?.let { note ->
                                            Text(
                                                text = note,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                    TextButton(
                                        enabled = !isSyncing,
                                        onClick = { onRollbackScript(scriptId, latest.snapshotId) },
                                    ) {
                                        Text("一键回滚")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (subscriptions.isNotEmpty()) {
                    OutlinedButton(enabled = !isSyncing, onClick = onSyncAll) {
                        Text(stringResource(R.string.scripts_subscription_update_all))
                    }
                }
                Button(enabled = !isSyncing, onClick = onAddNew) {
                    Text(stringResource(R.string.scripts_subscription_add))
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.common_cancel))
            }
        },
    )
}


@Composable
private fun RemoteZipPickerDialog(
    state: RemoteZipPickerState,
    onDownload: (RemoteZipItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val isDownloading = state.downloadingPath != null
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("${state.repoName} · 选择脚本包") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "点击下方仓库中的 zip 文件即可直接下载并导入：",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items(state.zips, key = { it.path }) { zip ->
                        val downloadingThis = state.downloadingPath == zip.path
                        val installedThis = zip.path in state.downloadedPaths
                        Card(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable(enabled = !isDownloading) { onDownload(zip) },
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = zip.name,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                    val sizeText = if (zip.sizeBytes > 0L) {
                                        Formatter.formatShortFileSize(context, zip.sizeBytes)
                                    } else {
                                        "ZIP 压缩包"
                                    }
                                    val subLine = if (zip.path != zip.name) "${zip.path} · $sizeText" else sizeText
                                    Text(
                                        text = subLine,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                when {
                                    downloadingThis -> CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp,
                                    )
                                    installedThis -> Text(
                                        text = "已导入",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    else -> Icon(
                                        imageVector = Icons.Default.CloudDownload,
                                        contentDescription = "下载",
                                        tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = !isDownloading, onClick = onDismiss) {
                Text("关闭")
            }
        },
    )
}


@Composable
private fun AccessibilityRecoveryBanner(
    state: AccessibilityHealthState,
    onRecover: () -> Unit,
) {
    val isUrgent = state == AccessibilityHealthState.DISCONNECTED_ZOMBIE ||
        state == AccessibilityHealthState.INTERRUPTED
    val containerColor = if (isUrgent) {
        MaterialTheme.colorScheme.errorContainer
    } else {
        MaterialTheme.colorScheme.tertiaryContainer
    }
    val contentColor = if (isUrgent) {
        MaterialTheme.colorScheme.onErrorContainer
    } else {
        MaterialTheme.colorScheme.onTertiaryContainer
    }
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = containerColor),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = AccessibilityHealthMonitor.bannerTitle(state),
                    style = MaterialTheme.typography.titleSmall,
                    color = contentColor,
                )
                Text(
                    text = AccessibilityHealthMonitor.bannerDescription(state),
                    style = MaterialTheme.typography.bodySmall,
                    color = contentColor.copy(alpha = 0.9f),
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            FilledTonalButton(onClick = onRecover) {
                Text(AccessibilityHealthMonitor.bannerActionLabel(state))
            }
        }
    }
}


@Composable
private fun ScriptSearchAndFilterBar(
    query: String,
    selectedTag: String?,
    pinnedOnly: Boolean,
    availableTags: List<String>,
    onQueryChange: (String) -> Unit,
    onSelectTag: (String?) -> Unit,
    onTogglePinnedOnly: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        OutlinedTextField(
            value = query,
            onValueChange = onQueryChange,
            modifier = Modifier.fillMaxWidth(),
            singleLine = true,
            placeholder = { Text("搜索脚本名称、ID 或标签...") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = "搜索") },
            trailingIcon = {
                if (query.isNotEmpty()) {
                    IconButton(onClick = { onQueryChange("") }) {
                        Icon(Icons.Default.Clear, contentDescription = "清空搜索")
                    }
                }
            },
        )
        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(vertical = 2.dp),
        ) {
            item(key = "_all") {
                FilterChip(
                    selected = !pinnedOnly && selectedTag == null,
                    onClick = {
                        if (pinnedOnly) onTogglePinnedOnly()
                        if (selectedTag != null) onSelectTag(null)
                    },
                    label = { Text("全部") },
                )
            }
            item(key = "_pinned") {
                FilterChip(
                    selected = pinnedOnly,
                    onClick = onTogglePinnedOnly,
                    label = { Text("置顶收藏") },
                    leadingIcon = {
                        Icon(
                            imageVector = if (pinnedOnly) Icons.Default.Star else Icons.Outlined.StarBorder,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                )
            }
            items(availableTags, key = { "tag_$it" }) { tag ->
                FilterChip(
                    selected = selectedTag.equals(tag, ignoreCase = true),
                    onClick = { onSelectTag(tag) },
                    label = { Text("#$tag") },
                )
            }
        }
    }
}

@Composable
private fun EmptyFilterState(onClearFilters: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text = "没有匹配当前条件的脚本", style = MaterialTheme.typography.titleMedium)
        OutlinedButton(onClick = onClearFilters) {
            Text("重置搜索与筛选")
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EditScriptTagsDialog(
    scriptName: String,
    initialTags: List<String>,
    suggestedTags: List<String>,
    onSave: (List<String>) -> Unit,
    onDismiss: () -> Unit,
) {
    var tags by remember(initialTags) { mutableStateOf(initialTags) }
    var input by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("编辑标签 · $scriptName") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = input,
                        onValueChange = { input = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text("输入分组标签（如：游戏、日常）") },
                    )
                    FilledTonalButton(
                        onClick = {
                            val parts = input.split(",", "，", ";", "；").map { it.trim() }.filter { it.isNotEmpty() }
                            if (parts.isNotEmpty()) {
                                tags = com.xaxaxax.moonclicker.script.ScriptOrganizationStore.normalizeTags(tags + parts)
                                input = ""
                            }
                        },
                        enabled = input.isNotBlank(),
                    ) {
                        Text("添加")
                    }
                }
                if (tags.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        tags.forEach { tag ->
                            InputChip(
                                selected = true,
                                onClick = { tags = tags.filterNot { it.equals(tag, ignoreCase = true) } },
                                label = { Text("#$tag") },
                                trailingIcon = {
                                    Icon(Icons.Default.Clear, contentDescription = "移除标签", modifier = Modifier.size(16.dp))
                                },
                            )
                        }
                    }
                } else {
                    Text(
                        text = "暂无标签，可输入新增或点击下方已有标签快速复用",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                val candidates = suggestedTags.filter { s -> tags.none { it.equals(s, ignoreCase = true) } }
                if (candidates.isNotEmpty()) {
                    Text("已有标签", style = MaterialTheme.typography.labelMedium)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        candidates.forEach { cand ->
                            AssistChip(
                                onClick = {
                                    tags = com.xaxaxax.moonclicker.script.ScriptOrganizationStore.normalizeTags(tags + cand)
                                },
                                label = { Text("+#$cand") },
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(tags) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.common_cancel)) }
        },
    )
}

@Composable
private fun RestoreBackupDialog(
    pending: PendingBackupRestore,
    isBusy: Boolean,
    onMerge: () -> Unit,
    onOverwrite: () -> Unit,
    onDismiss: () -> Unit,
) {
    val manifest = pending.manifest
    AlertDialog(
        onDismissRequest = { if (!isBusy) onDismiss() },
        title = { Text("确认导入整机备份 (.mcbackup)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (manifest.appVersionName.isNotBlank()) {
                    Text(
                        text = "来源版本：v${manifest.appVersionName}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Text(
                    text = "包含 ${manifest.scriptCount} 个脚本、${manifest.templateFileCount} 个模板图片、${manifest.globalKvCount} 组全局持久化变量",
                    style = MaterialTheme.typography.bodyMedium,
                )
                val extras = buildList {
                    if (manifest.hasOrganization) add("分组与置顶")
                    if (manifest.hasSubscriptions) add("订阅源")
                    if (manifest.hasSchedules) add("定时任务")
                }
                if (extras.isNotEmpty()) {
                    Text(
                        text = "附带配置：${extras.joinToString("、")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (pending.conflictingScriptIds.isNotEmpty()) {
                    Text(
                        text = "检测到 ${pending.conflictingScriptIds.size} 个与本机重名或同 ID 的脚本（${pending.conflictingScriptIds.take(3).joinToString("、")}${if (pending.conflictingScriptIds.size > 3) " 等" else ""}）。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                    )
                }
                Text(
                    text = "导入前将对全部脚本执行 Lua 5.4 静态语法预检，若存在语法错误将自动中止且不改动现有数据。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = onOverwrite, enabled = !isBusy) {
                    Text("覆盖导入", color = MaterialTheme.colorScheme.error)
                }
                Button(onClick = onMerge, enabled = !isBusy) {
                    Text("合并导入")
                }
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss, enabled = !isBusy) {
                Text("取消")
            }
        },
    )
}
