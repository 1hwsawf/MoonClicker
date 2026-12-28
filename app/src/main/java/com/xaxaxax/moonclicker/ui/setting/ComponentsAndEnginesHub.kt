package com.xaxaxax.moonclicker.ui.setting

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Link
import androidx.compose.material.icons.outlined.MoreHoriz
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.core.ComponentOpState
import com.xaxaxax.moonclicker.core.CustomComponent
import com.xaxaxax.moonclicker.core.DownloadMirrorMode
import com.xaxaxax.moonclicker.core.DownloadMirrorResolver
import com.xaxaxax.moonclicker.ui.scripts.PortalMarketDialog
import com.xaxaxax.moonclicker.ui.scripts.PortalShareCodeDialog
import com.xaxaxax.moonclicker.ocr.OcrCalibrator
import com.xaxaxax.moonclicker.ocr.OcrPackState
import com.xaxaxax.moonclicker.core.PikafishNnueState
import com.xaxaxax.moonclicker.ui.component.SingleChoiceDialog
import com.xaxaxax.moonclicker.ui.theme.SuccessColor

/**
 * 模块化风格的「扩展组件与引擎」页面：
 * - 严格沿用应用现有的 MoonClickerTheme 配色与单色图标，不引入额外彩色；
 * - 主列表仅展示已安装或正在下载中的组件/引擎卡片（顶部标题/版本/来源，中部简介，底部分隔线 + 左侧操作胶囊 + 右侧卸载胶囊）；
 * - 未下载的内置组件（OCR、皮卡鱼引擎）与本地/URL 导入入口统一收进右下角「+」悬浮按钮弹出的底部面板。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ComponentsAndEnginesHubScreen(
    onNavigateBack: () -> Unit,
    ocrViewModel: OcrSettingsViewModel = hiltViewModel(),
    pikafishViewModel: PikafishSettingsViewModel = hiltViewModel(),
    customViewModel: CustomComponentViewModel = hiltViewModel(),
) {
    val ocrState by ocrViewModel.uiState.collectAsState()
    val ocrMessage by ocrViewModel.message.collectAsState()
    val pikafishState by pikafishViewModel.uiState.collectAsState()
    val pikafishMessage by pikafishViewModel.message.collectAsState()
    val customState by customViewModel.uiState.collectAsState()
    val customMessage by customViewModel.message.collectAsState()

    val context = LocalContext.current
    var searchQuery by remember { mutableStateOf("") }
    var showAddSheet by remember { mutableStateOf(false) }
    var showSourceMenu by remember { mutableStateOf(false) }
    var showSourceInfoDialog by remember { mutableStateOf(false) }

    // OCR 弹窗状态
    var showOcrThreadsDialog by remember { mutableStateOf(false) }
    var showOcrCustomUrlDialog by remember { mutableStateOf(false) }
    var confirmOcrUninstall by remember { mutableStateOf(false) }

    // 皮卡鱼弹窗状态
    var showPikafishCustomUrlDialog by remember { mutableStateOf(false) }
    var confirmPikafishUninstall by remember { mutableStateOf(false) }

    // 自定义组件弹窗状态
    var showUrlImportDialog by remember { mutableStateOf(false) }
    var pendingExportComponent by remember { mutableStateOf<CustomComponent?>(null) }
    var pendingDeleteComponent by remember { mutableStateOf<CustomComponent?>(null) }

    LaunchedEffect(Unit) { pikafishViewModel.refresh() }
    LaunchedEffect(ocrMessage) {
        val m = ocrMessage ?: return@LaunchedEffect
        Toast.makeText(context, m, Toast.LENGTH_LONG).show()
        ocrViewModel.consumeMessage()
    }
    LaunchedEffect(pikafishMessage) {
        val m = pikafishMessage ?: return@LaunchedEffect
        Toast.makeText(context, m, Toast.LENGTH_LONG).show()
        pikafishViewModel.consumeMessage()
    }
    LaunchedEffect(customMessage) {
        val m = customMessage ?: return@LaunchedEffect
        Toast.makeText(context, m, Toast.LENGTH_LONG).show()
        customViewModel.consumeMessage()
    }

    // 文件选择器
    val ocrImportZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(ocrViewModel::importZipUri) }
    val ocrExportZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri -> uri?.let(ocrViewModel::exportZipUri) }

    val pikafishImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(pikafishViewModel::importFromUri) }
    val pikafishExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri -> uri?.let(pikafishViewModel::exportToUri) }

    val customImportZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(customViewModel::importZipUri) }
    val customImportFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(customViewModel::importFileUri) }
    val customExportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val target = pendingExportComponent
        pendingExportComponent = null
        if (uri != null && target != null) {
            customViewModel.exportComponentToUri(target, uri)
        }
    }

    val ocrInMainList = ocrState.pack !is OcrPackState.NotInstalled
    val pikafishInMainList = pikafishState.nnue !is PikafishNnueState.NotInstalled
    val q = searchQuery.trim().lowercase()
    val showOcrCard = ocrInMainList && (q.isEmpty() || "文字识别 ocr paddle".contains(q))
    val showPikafishCard = pikafishInMainList && (q.isEmpty() || "皮卡鱼 象棋 pikafish nnue".contains(q))
    val filteredCustom = customState.components.filter { c ->
        q.isEmpty() || c.name.lowercase().contains(q) || c.description.lowercase().contains(q)
    }
    val hasAnyMainItem = showOcrCard || showPikafishCard || filteredCustom.isNotEmpty()

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = "扩展组件与引擎",
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = "返回",
                        )
                    }
                },
                actions = {
                    Box {
                        IconButton(onClick = { showSourceMenu = true }) {
                            Icon(
                                imageVector = Icons.Filled.MoreVert,
                                contentDescription = "下载源与更多选项",
                            )
                        }
                        DropdownMenu(
                            expanded = showSourceMenu,
                            onDismissRequest = { showSourceMenu = false },
                        ) {
                            DownloadMirrorMode.entries.forEach { mode ->
                                DropdownMenuItem(
                                    text = { Text(mode.label) },
                                    trailingIcon = {
                                        if (customState.mirrorMode == mode) {
                                            Icon(
                                                imageVector = Icons.Filled.Check,
                                                contentDescription = null,
                                                modifier = Modifier.size(18.dp),
                                            )
                                        }
                                    },
                                    onClick = {
                                        showSourceMenu = false
                                        customViewModel.setMirrorMode(mode)
                                    },
                                )
                            }
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("查看官方源地址") },
                                onClick = {
                                    showSourceMenu = false
                                    showSourceInfoDialog = true
                                },
                            )
                        }
                    }
                },
            )
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { showAddSheet = true },
                containerColor = MaterialTheme.colorScheme.primaryContainer,
                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
            ) {
                Icon(
                    imageVector = Icons.Filled.Add,
                    contentDescription = "添加组件与引擎",
                )
            }
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 88.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 顶部紧凑搜索栏（对齐参考图样式，严格使用当前主题色）
            item(key = "search_bar") {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    placeholder = {
                        Text(
                            text = "搜索已安装组件与引擎",
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(
                                    imageVector = Icons.Filled.Close,
                                    contentDescription = "清除搜索",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                    shape = RoundedCornerShape(28.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerLow,
                        focusedBorderColor = MaterialTheme.colorScheme.outlineVariant,
                        unfocusedBorderColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
                    ),
                )
            }

            // 导入进度提示条
            val op = customState.opState
            if (op is ComponentOpState.Working) {
                item(key = "custom_op_progress") {
                    ModuleCardContainer {
                        Text(
                            text = op.message,
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Spacer(Modifier.height(8.dp))
                        if (op.total > 0L) {
                            LinearProgressIndicator(
                                progress = { (op.bytes.toFloat() / op.total.toFloat()).coerceIn(0f, 1f) },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                        }
                    }
                }
            }

            // 1. 文字识别 (OCR) 模块卡片（仅已安装 / 下载中 / 失败待重试时显示）
            if (showOcrCard) {
                item(key = "module_ocr") {
                    OcrModuleCard(
                        state = ocrState,
                        onOpenThreads = { showOcrThreadsDialog = true },
                        onRecalibrate = ocrViewModel::recalibrate,
                        onCopyPath = { copyTextToClipboard(context, "OCR 路径", ocrState.storageDirPath) },
                        onExportZip = { ocrExportZipLauncher.launch("moonclicker-ocr-pack.zip") },
                        onReimportZip = { ocrImportZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) },
                        onCustomUrl = { showOcrCustomUrlDialog = true },
                        onRetryDownload = { ocrViewModel.download() },
                        onCancelDownload = ocrViewModel::cancelDownload,
                        onUninstall = { confirmOcrUninstall = true },
                    )
                }
            }

            // 2. 皮卡鱼引擎模块卡片（仅已安装 / 下载中 / 失败待重试时显示）
            if (showPikafishCard) {
                item(key = "module_pikafish") {
                    PikafishModuleCard(
                        state = pikafishState,
                        onVerify = pikafishViewModel::verifyIntegrity,
                        onCopyPath = { copyTextToClipboard(context, "皮卡鱼权重路径", pikafishState.targetFilePath) },
                        onExport = { pikafishExportLauncher.launch("pikafish.nnue") },
                        onReimport = { pikafishImportLauncher.launch(arrayOf("application/octet-stream", "application/zip", "*/*")) },
                        onCustomUrl = { showPikafishCustomUrlDialog = true },
                        onRetryDownload = { pikafishViewModel.download() },
                        onCancelDownload = pikafishViewModel::cancelDownload,
                        onClearPartial = pikafishViewModel::clearPartialDownload,
                        onUninstall = { confirmPikafishUninstall = true },
                    )
                }
            }

            // 3. 已安装的自定义组件与插件
            items(filteredCustom, key = { "custom_${it.id}" }) { component ->
                CustomModuleCard(
                    component = component,
                    onCopyPath = { copyTextToClipboard(context, component.name, component.dirPath) },
                    onExport = {
                        pendingExportComponent = component
                        customExportLauncher.launch("${component.id}.zip")
                    },
                    onUninstall = { pendingDeleteComponent = component },
                )
            }

            // 空状态引导
            if (!hasAnyMainItem) {
                item(key = "empty_modules") {
                    ModuleCardContainer {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = if (q.isNotEmpty()) "未找到匹配的已安装组件" else "暂无已安装的组件或引擎",
                                style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.onSurface,
                            )
                            Text(
                                text = if (q.isNotEmpty()) {
                                    "请更换搜索关键词"
                                } else {
                                    "点击右下角「+」按钮下载 OCR、皮卡鱼引擎或导入本地插件"
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }
            }
        }
    }

    // 右下角「+」弹出的添加组件底部面板（未下载项 + 本地/URL导入）
    if (showAddSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showAddSheet = false },
            sheetState = sheetState,
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 20.dp)
                    .padding(bottom = 28.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(
                    text = "添加组件与引擎",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "当前下载线路：${customState.mirrorMode.label}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                val ocrAvailableToAdd = ocrState.pack is OcrPackState.NotInstalled
                val pikafishAvailableToAdd = pikafishState.nnue is PikafishNnueState.NotInstalled

                if (ocrAvailableToAdd || pikafishAvailableToAdd) {
                    Text(
                        text = "可下载的官方组件",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                if (ocrAvailableToAdd) {
                    AddableComponentRow(
                        title = stringResource(R.string.settings_ocr),
                        subtitle = "约 39 MB · 优先从 AutoLua 官方源下载",
                        onDownload = {
                            showAddSheet = false
                            ocrViewModel.download()
                        },
                        onCustomUrl = {
                            showAddSheet = false
                            showOcrCustomUrlDialog = true
                        },
                    )
                }

                if (pikafishAvailableToAdd) {
                    AddableComponentRow(
                        title = "皮卡鱼引擎 (NNUE)",
                        subtitle = "约 48 MB · 优先从 AutoLua 官方源下载",
                        onDownload = {
                            showAddSheet = false
                            pikafishViewModel.download()
                        },
                        onCustomUrl = {
                            showAddSheet = false
                            showPikafishCustomUrlDialog = true
                        },
                    )
                }

                if (!ocrAvailableToAdd && !pikafishAvailableToAdd) {
                    Text(
                        text = "内置组件（OCR、皮卡鱼引擎）均已安装或正在下载。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))

                Text(
                    text = "本地与链接导入",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = {
                            showAddSheet = false
                            customImportZipLauncher.launch(arrayOf("application/zip", "application/octet-stream", "*/*"))
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("导入 ZIP", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    FilledTonalButton(
                        onClick = {
                            showAddSheet = false
                            customImportFileLauncher.launch(arrayOf("*/*"))
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Outlined.FolderOpen, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("导入单文件", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }

                FilledTonalButton(
                    onClick = {
                        showAddSheet = false
                        customViewModel.openPortalExtensions()
                    },
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("从资源站订购 (${customState.portalBaseUrl.removePrefix("https://").removePrefix("http://")})")
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilledTonalButton(
                        onClick = {
                            showAddSheet = false
                            customViewModel.openShareCodeDialog()
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("分享码导入", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    FilledTonalButton(
                        onClick = {
                            showAddSheet = false
                            showUrlImportDialog = true
                        },
                        modifier = Modifier.weight(1f),
                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 10.dp),
                    ) {
                        Icon(Icons.Outlined.Link, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("URL 导入", maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
        }
    }

    // 下载源详情弹窗
    if (showSourceInfoDialog) {
        AlertDialog(
            onDismissRequest = { showSourceInfoDialog = false },
            title = { Text("扩展组件官方源") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = "当前模式：${customState.mirrorMode.label}",
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Medium,
                    )
                    Text(
                        text = customState.mirrorMode.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        text = "资源站扩展源：\n${customState.portalBaseUrl}/api/v1/extensions",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showSourceInfoDialog = false }) { Text("知道了") }
            },
        )
    }

    // 资源站扩展插件/引擎订购弹窗
    customState.portalMarketDialog?.let { marketState ->
        PortalMarketDialog(
            state = marketState,
            initialTab = 1,
            onSearch = customViewModel::searchPortalExtensions,
            onRefresh = { customViewModel.refreshPortalExtensions() },
            onUpdateBaseUrl = customViewModel::updatePortalBaseUrl,
            onOpenShareCode = {
                customViewModel.dismissPortalExtensions()
                customViewModel.openShareCodeDialog()
            },
            onDownloadScript = { _ -> },
            onSubscribeScript = { _ -> },
            onSubscribeFeed = {},
            onDownloadExtension = customViewModel::downloadPortalExtension,
            onDismiss = customViewModel::dismissPortalExtensions,
        )
    }

    // 资源站分享码导入弹窗
    customState.portalShareDialog?.let { shareState ->
        PortalShareCodeDialog(
            portalBaseUrl = customState.portalBaseUrl,
            state = shareState,
            onInputChange = customViewModel::updateShareCodeInput,
            onLookup = customViewModel::lookupShareCode,
            onDownload = customViewModel::downloadShareExtension,
            onDismiss = customViewModel::dismissShareCodeDialog,
        )
    }

    // OCR 线程数选择弹窗
    if (showOcrThreadsDialog) {
        val autoLabel = if (ocrState.calibratedThreads > 0) {
            stringResource(R.string.settings_ocr_threads_auto_value, ocrState.calibratedThreads)
        } else {
            stringResource(R.string.settings_ocr_threads_auto)
        }
        val options = listOf(0) + OcrCalibrator.CANDIDATES
        SingleChoiceDialog(
            title = stringResource(R.string.settings_ocr_threads),
            values = options,
            selected = ocrState.threads,
            transform = { threads -> if (threads == 0) autoLabel else threads.toString() },
            onSelect = { threads ->
                ocrViewModel.setThreads(threads)
                showOcrThreadsDialog = false
            },
            onDismiss = { showOcrThreadsDialog = false },
        )
    }

    // OCR 自定义地址弹窗
    if (showOcrCustomUrlDialog) {
        var inputUrl by remember(ocrState.customDownloadUrl) { mutableStateOf(ocrState.customDownloadUrl) }
        AlertDialog(
            onDismissRequest = { showOcrCustomUrlDialog = false },
            title = { Text("OCR 第三方下载地址") },
            text = {
                OutlinedTextField(
                    value = inputUrl,
                    onValueChange = { inputUrl = it },
                    label = { Text("ZIP 直链地址（留空恢复默认源）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                Button(onClick = {
                    ocrViewModel.setCustomDownloadUrl(inputUrl)
                    showOcrCustomUrlDialog = false
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showOcrCustomUrlDialog = false }) { Text("取消") }
            },
        )
    }

    // OCR 卸载确认弹窗
    if (confirmOcrUninstall) {
        AlertDialog(
            onDismissRequest = { confirmOcrUninstall = false },
            title = { Text("卸载文字识别 (OCR)") },
            text = { Text("卸载后脚本将无法调用 OCR 识别，可在右下角「+」重新下载。") },
            confirmButton = {
                Button(onClick = {
                    confirmOcrUninstall = false
                    ocrViewModel.uninstall()
                }) { Text("卸载") }
            },
            dismissButton = {
                TextButton(onClick = { confirmOcrUninstall = false }) { Text("取消") }
            },
        )
    }

    // 皮卡鱼自定义地址弹窗
    if (showPikafishCustomUrlDialog) {
        var inputUrl by remember(pikafishState.customDownloadUrl) { mutableStateOf(pikafishState.customDownloadUrl) }
        var inputSha by remember(pikafishState.expectedSha256) { mutableStateOf(pikafishState.expectedSha256) }
        AlertDialog(
            onDismissRequest = { showPikafishCustomUrlDialog = false },
            title = { Text("皮卡鱼引擎第三方地址") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = inputUrl,
                        onValueChange = { inputUrl = it },
                        label = { Text("NNUE / ZIP 直链地址（留空恢复默认源）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = inputSha,
                        onValueChange = { inputSha = it },
                        label = { Text("期望 SHA-256（可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                Button(onClick = {
                    pikafishViewModel.setCustomDownloadConfig(inputUrl, inputSha)
                    showPikafishCustomUrlDialog = false
                }) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showPikafishCustomUrlDialog = false }) { Text("取消") }
            },
        )
    }

    // 皮卡鱼卸载确认弹窗
    if (confirmPikafishUninstall) {
        AlertDialog(
            onDismissRequest = { confirmPikafishUninstall = false },
            title = { Text("卸载皮卡鱼引擎权重") },
            text = { Text("卸载后象棋脚本将无法加载 NNUE 权重，可在右下角「+」重新下载。") },
            confirmButton = {
                Button(onClick = {
                    confirmPikafishUninstall = false
                    pikafishViewModel.uninstall()
                }) { Text("卸载") }
            },
            dismissButton = {
                TextButton(onClick = { confirmPikafishUninstall = false }) { Text("取消") }
            },
        )
    }

    // URL 导入自定义组件弹窗
    if (showUrlImportDialog) {
        var inputUrl by remember { mutableStateOf("") }
        var inputName by remember { mutableStateOf("") }
        var useMirror by remember { mutableStateOf(customState.mirrorMode != DownloadMirrorMode.DIRECT) }
        AlertDialog(
            onDismissRequest = { showUrlImportDialog = false },
            title = { Text("从 URL 下载导入组件") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = inputUrl,
                        onValueChange = { inputUrl = it },
                        label = { Text("下载地址 (http/https)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = inputName,
                        onValueChange = { inputName = it },
                        label = { Text("组件名称（可选）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text("GitHub 链接启用国内加速", style = MaterialTheme.typography.bodySmall)
                        Switch(checked = useMirror, onCheckedChange = { useMirror = it })
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = inputUrl.isNotBlank(),
                    onClick = {
                        customViewModel.importFromUrl(inputUrl.trim(), inputName.trim(), useMirror)
                        showUrlImportDialog = false
                    },
                ) { Text("下载导入") }
            },
            dismissButton = {
                TextButton(onClick = { showUrlImportDialog = false }) { Text("取消") }
            },
        )
    }

    // 自定义组件卸载确认弹窗
    pendingDeleteComponent?.let { target ->
        AlertDialog(
            onDismissRequest = { pendingDeleteComponent = null },
            title = { Text("卸载「${target.name}」") },
            text = { Text("将删除该组件目录及全部文件，无法撤销。") },
            confirmButton = {
                Button(onClick = {
                    customViewModel.deleteComponent(target)
                    pendingDeleteComponent = null
                }) { Text("卸载") }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteComponent = null }) { Text("取消") }
            },
        )
    }
}

@Composable
private fun ModuleCardContainer(
    content: @Composable () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceContainerLow,
        ),
        border = BorderStroke(
            width = 1.dp,
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
        ) {
            content()
        }
    }
}

@Composable
private fun OcrModuleCard(
    state: OcrSettingsUiState,
    onOpenThreads: () -> Unit,
    onRecalibrate: () -> Unit,
    onCopyPath: () -> Unit,
    onExportZip: () -> Unit,
    onReimportZip: () -> Unit,
    onCustomUrl: () -> Unit,
    onRetryDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onUninstall: () -> Unit,
) {
    val context = LocalContext.current
    var showMenu by remember { mutableStateOf(false) }

    val threadLabel = if (state.threads == 0) {
        if (state.calibratedThreads > 0) "线程: ${state.calibratedThreads}" else "线程: 自动"
    } else {
        "线程: ${state.threads}"
    }

    ModuleCardContainer {
        when (val pack = state.pack) {
            is OcrPackState.Installed -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.settings_ocr),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "版本: v${pack.version} · 39 MB",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "来源: AutoLua / PaddleOCR",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    EngineStatusBadge(text = "已启用", color = SuccessColor)
                }

                Spacer(Modifier.height(8.dp))
                Text(
                    text = "让 Lua 脚本离线读取、定位和等待画面中的文字。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ModuleActionPill(
                            text = threadLabel,
                            icon = Icons.Outlined.Tune,
                            onClick = onOpenThreads,
                        )
                        Box {
                            ModuleActionPill(
                                text = "管理",
                                icon = Icons.Outlined.MoreHoriz,
                                onClick = { showMenu = true },
                            )
                            DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("重新校准线程") },
                                    onClick = { showMenu = false; onRecalibrate() },
                                )
                                DropdownMenuItem(
                                    text = { Text("复制路径") },
                                    onClick = { showMenu = false; onCopyPath() },
                                )
                                DropdownMenuItem(
                                    text = { Text("导出 ZIP") },
                                    onClick = { showMenu = false; onExportZip() },
                                )
                                DropdownMenuItem(
                                    text = { Text("重新导入 ZIP") },
                                    onClick = { showMenu = false; onReimportZip() },
                                )
                                DropdownMenuItem(
                                    text = { Text("第三方地址") },
                                    onClick = { showMenu = false; onCustomUrl() },
                                )
                            }
                        }
                    }
                    ModuleActionPill(
                        text = "卸载",
                        icon = Icons.Outlined.Delete,
                        enabled = !state.isScriptRunning,
                        onClick = onUninstall,
                    )
                }
            }

            is OcrPackState.Downloading, OcrPackState.Verifying -> {
                Text(
                    text = stringResource(R.string.settings_ocr),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                val progressText = if (pack is OcrPackState.Downloading) {
                    val dl = Formatter.formatShortFileSize(context, pack.bytes)
                    if (pack.total > 0L) "正在下载 $dl / ${Formatter.formatShortFileSize(context, pack.total)}"
                    else "正在下载 $dl"
                } else {
                    "正在校验并解压安装…"
                }
                Text(
                    text = progressText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                if (pack is OcrPackState.Downloading && pack.total > 0L) {
                    LinearProgressIndicator(
                        progress = { (pack.bytes.toFloat() / pack.total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(10.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    ModuleActionPill(text = "取消", icon = Icons.Filled.Close, onClick = onCancelDownload)
                }
            }

            is OcrPackState.Failed -> {
                Text(
                    text = stringResource(R.string.settings_ocr),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "下载失败：${pack.reason}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    ModuleActionPill(text = "重试下载", icon = Icons.Outlined.Refresh, onClick = onRetryDownload)
                    ModuleActionPill(text = "本地导入", icon = Icons.Outlined.FolderOpen, onClick = onReimportZip)
                }
            }

            is OcrPackState.Unsupported -> {
                Text(
                    text = stringResource(R.string.settings_ocr),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = "当前设备架构 (${pack.abi}) 暂不支持内置 OCR 套件",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            OcrPackState.NotInstalled -> Unit
        }
    }
}

@Composable
private fun PikafishModuleCard(
    state: PikafishSettingsUiState,
    onVerify: () -> Unit,
    onCopyPath: () -> Unit,
    onExport: () -> Unit,
    onReimport: () -> Unit,
    onCustomUrl: () -> Unit,
    onRetryDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onClearPartial: () -> Unit,
    onUninstall: () -> Unit,
) {
    val context = LocalContext.current
    var showMenu by remember { mutableStateOf(false) }

    ModuleCardContainer {
        when (val nnue = state.nnue) {
            is PikafishNnueState.Installed -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "皮卡鱼引擎 (NNUE)",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "大小: ${Formatter.formatShortFileSize(context, nnue.sizeBytes)}" +
                                if (nnue.verified) " · 已校验" else "",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = "来源: Pikafish / AutoLua",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    EngineStatusBadge(text = "已就绪", color = SuccessColor)
                }

                Spacer(Modifier.height(8.dp))
                Text(
                    text = "中国象棋 UCI 引擎神经网络权重文件，供象棋自动化脚本调用。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                Spacer(Modifier.height(10.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ModuleActionPill(
                            text = if (state.isVerifying) "校验中" else "校验",
                            icon = Icons.Outlined.VerifiedUser,
                            enabled = !state.isVerifying,
                            onClick = onVerify,
                        )
                        Box {
                            ModuleActionPill(
                                text = "管理",
                                icon = Icons.Outlined.MoreHoriz,
                                onClick = { showMenu = true },
                            )
                            DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                                DropdownMenuItem(
                                    text = { Text("复制路径") },
                                    onClick = { showMenu = false; onCopyPath() },
                                )
                                DropdownMenuItem(
                                    text = { Text("导出权重") },
                                    onClick = { showMenu = false; onExport() },
                                )
                                DropdownMenuItem(
                                    text = { Text("重新导入") },
                                    onClick = { showMenu = false; onReimport() },
                                )
                                DropdownMenuItem(
                                    text = { Text("第三方地址与 SHA-256") },
                                    onClick = { showMenu = false; onCustomUrl() },
                                )
                            }
                        }
                    }
                    ModuleActionPill(
                        text = "卸载",
                        icon = Icons.Outlined.Delete,
                        enabled = !state.isScriptRunning,
                        onClick = onUninstall,
                    )
                }
            }

            is PikafishNnueState.Downloading -> {
                Text(
                    text = "皮卡鱼引擎 (NNUE)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                val dl = Formatter.formatShortFileSize(context, nnue.bytes)
                val totalStr = if (nnue.total > 0L) " / ${Formatter.formatShortFileSize(context, nnue.total)}" else ""
                val hostPart = if (nnue.mirrorHost.isNotBlank()) " · ${nnue.mirrorHost}" else ""
                Text(
                    text = "正在下载 $dl$totalStr$hostPart",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(10.dp))
                if (nnue.total > 0L) {
                    LinearProgressIndicator(
                        progress = { (nnue.bytes.toFloat() / nnue.total.toFloat()).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(10.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    ModuleActionPill(text = "取消", icon = Icons.Filled.Close, onClick = onCancelDownload)
                }
            }

            is PikafishNnueState.Failed -> {
                Text(
                    text = "皮卡鱼引擎 (NNUE)",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "下载失败：${nnue.reason}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
                Spacer(Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    ModuleActionPill(text = "继续/重试", icon = Icons.Outlined.Refresh, onClick = onRetryDownload)
                    if (nnue.partialBytes > 0L) {
                        ModuleActionPill(text = "清理缓存", icon = Icons.Outlined.Delete, onClick = onClearPartial)
                    } else {
                        ModuleActionPill(text = "本地导入", icon = Icons.Outlined.FolderOpen, onClick = onReimport)
                    }
                }
            }

            PikafishNnueState.NotInstalled -> Unit
        }
    }
}

@Composable
private fun CustomModuleCard(
    component: CustomComponent,
    onCopyPath: () -> Unit,
    onExport: () -> Unit,
    onUninstall: () -> Unit,
) {
    val context = LocalContext.current
    var showMenu by remember { mutableStateOf(false) }

    ModuleCardContainer {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.Top,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = component.name,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = "版本: v${component.version} · ${Formatter.formatShortFileSize(context, component.sizeBytes)} (${component.fileCount} 文件)",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "类型: ${component.sourceType}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            EngineStatusBadge(text = "已安装", color = SuccessColor)
        }

        if (component.description.isNotBlank()) {
            Spacer(Modifier.height(8.dp))
            Text(
                text = component.description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Spacer(Modifier.height(12.dp))
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f))
        Spacer(Modifier.height(10.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                ModuleActionPill(
                    text = "管理",
                    icon = Icons.Outlined.MoreHoriz,
                    onClick = { showMenu = true },
                )
                DropdownMenu(expanded = showMenu, onDismissRequest = { showMenu = false }) {
                    DropdownMenuItem(
                        text = { Text("复制目录路径") },
                        onClick = { showMenu = false; onCopyPath() },
                    )
                    DropdownMenuItem(
                        text = { Text("导出 ZIP") },
                        onClick = { showMenu = false; onExport() },
                    )
                }
            }
            ModuleActionPill(
                text = "卸载",
                icon = Icons.Outlined.Delete,
                onClick = onUninstall,
            )
        }
    }
}

@Composable
private fun AddableComponentRow(
    title: String,
    subtitle: String,
    onDownload: () -> Unit,
    onCustomUrl: () -> Unit,
) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(8.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(
                    onClick = onCustomUrl,
                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                ) {
                    Text("自定义", style = MaterialTheme.typography.labelMedium)
                }
                Button(
                    onClick = onDownload,
                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
                ) {
                    Icon(Icons.Outlined.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("下载")
                }
            }
        }
    }
}

@Composable
private fun ModuleActionPill(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    FilledTonalButton(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(50),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 6.dp),
        modifier = Modifier.height(34.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            modifier = Modifier.size(15.dp),
        )
        Spacer(Modifier.width(5.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
        )
    }
}

private fun copyTextToClipboard(context: Context, label: String, text: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
    cm.setPrimaryClip(ClipData.newPlainText(label, text))
    Toast.makeText(context, "已复制$label", Toast.LENGTH_SHORT).show()
}
