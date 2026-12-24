package com.xaxaxax.moonclicker.ui.setting

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.outlined.Extension
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedCard
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.ComponentOpState
import com.xaxaxax.moonclicker.core.CustomComponent
import com.xaxaxax.moonclicker.core.CustomComponentManager
import com.xaxaxax.moonclicker.core.DownloadMirrorMode
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import javax.inject.Inject

data class CustomComponentUiState(
    val mirrorMode: DownloadMirrorMode = DownloadMirrorMode.AUTO_MIRROR,
    val rootDirPath: String = "",
    val components: List<CustomComponent> = emptyList(),
    val opState: ComponentOpState = ComponentOpState.Idle,
)

@HiltViewModel
class CustomComponentViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val appSettings: AppSettings,
    private val manager: CustomComponentManager,
) : ViewModel() {

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    val uiState: StateFlow<CustomComponentUiState> = combine(
        appSettings.componentMirrorMode,
        manager.components,
        manager.opState,
    ) { mode, list, op ->
        CustomComponentUiState(
            mirrorMode = mode,
            rootDirPath = manager.rootDir.absolutePath,
            components = list,
            opState = op,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5_000),
        CustomComponentUiState(rootDirPath = manager.rootDir.absolutePath),
    )

    fun setMirrorMode(mode: DownloadMirrorMode) {
        appSettings.setComponentMirrorMode(mode)
        _message.value = "已切换下载线路：${mode.label}"
    }

    fun importZipUri(uri: Uri) {
        viewModelScope.launch {
            val displayName = resolveDisplayName(uri) ?: "custom_plugin.zip"
            val result = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    manager.importFromZip(stream, displayName)
                } ?: Result.failure(IllegalStateException("无法读取所选 ZIP 文件"))
            }
            _message.value = result.fold(
                onSuccess = { "已导入组件「${it.name}」（${it.fileCount} 个文件）" },
                onFailure = { "ZIP 导入失败：${it.message ?: "未知错误"}" },
            )
        }
    }

    fun importFileUri(uri: Uri) {
        viewModelScope.launch {
            val displayName = resolveDisplayName(uri) ?: "component.bin"
            val result = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    manager.importSingleFile(stream, displayName)
                } ?: Result.failure(IllegalStateException("无法读取所选文件"))
            }
            _message.value = result.fold(
                onSuccess = { "已导入文件组件「${it.name}」" },
                onFailure = { "文件导入失败：${it.message ?: "未知错误"}" },
            )
        }
    }

    fun importFromUrl(url: String, customName: String, useMirror: Boolean) {
        viewModelScope.launch {
            val result = manager.importFromUrl(url, customName, useMirror)
            _message.value = result.fold(
                onSuccess = { "已下载并导入组件「${it.name}」" },
                onFailure = { "URL 导入失败：${it.message ?: "未知错误"}" },
            )
        }
    }

    fun exportComponentToUri(component: CustomComponent, uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    manager.exportToZip(component.id, out)
                } ?: Result.failure(IllegalStateException("无法写入导出目标文件"))
            }
            _message.value = result.fold(
                onSuccess = { count -> "已导出组件「${component.name}」（共 $count 个文件）" },
                onFailure = { "导出失败：${it.message ?: "未知错误"}" },
            )
        }
    }

    fun deleteComponent(component: CustomComponent) {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = manager.delete(component.id)
            _message.value = if (ok) "已删除组件「${component.name}」" else "删除组件失败"
        }
    }

    fun consumeMessage() {
        _message.value = null
    }

    private fun resolveDisplayName(uri: Uri): String? {
        return runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            }
        }.getOrNull() ?: uri.lastPathSegment?.substringAfterLast('/')
    }
}

/** 扩展组件与引擎的统一国内镜像 / 第三方源切换行（紧凑单行布局，严格沿用应用主题配色）。 */
@Composable
fun ComponentMirrorSettingsSection(
    viewModel: CustomComponentViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current

    var showMirrorMenu by remember { mutableStateOf(false) }
    var showMirrorInfoDialog by remember { mutableStateOf(false) }

    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        viewModel.consumeMessage()
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = "下载源",
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface,
            )
            IconButton(
                onClick = { showMirrorInfoDialog = true },
                modifier = Modifier.size(28.dp),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Info,
                    contentDescription = "下载源说明",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(18.dp),
                )
            }
        }

        Box {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier
                    .clip(RoundedCornerShape(20.dp))
                    .clickable { showMirrorMenu = true },
            ) {
                Row(
                    modifier = Modifier.padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    Text(
                        text = state.mirrorMode.label,
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.onSecondaryContainer,
                    )
                    Icon(
                        imageVector = Icons.Default.ArrowDropDown,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSecondaryContainer,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            DropdownMenu(
                expanded = showMirrorMenu,
                onDismissRequest = { showMirrorMenu = false },
            ) {
                DownloadMirrorMode.entries.forEach { mode ->
                    DropdownMenuItem(
                        text = {
                            Column {
                                Text(
                                    text = mode.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (state.mirrorMode == mode) FontWeight.SemiBold else FontWeight.Normal,
                                )
                                Text(
                                    text = mode.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        },
                        trailingIcon = if (state.mirrorMode == mode) {
                            {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        } else {
                            null
                        },
                        onClick = {
                            showMirrorMenu = false
                            viewModel.setMirrorMode(mode)
                        },
                    )
                }
            }
        }
    }

    if (showMirrorInfoDialog) {
        AlertDialog(
            onDismissRequest = { showMirrorInfoDialog = false },
            title = { Text("下载源与国内加速线路") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "国内网络直连 GitHub 常出现超时，默认优先通过国内加速镜像拉取，也可在下方为 OCR 或皮卡鱼引擎单独填写第三方直链地址。",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Text(
                        text = "当前线路：${state.mirrorMode.label}\n${state.mirrorMode.description}",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showMirrorInfoDialog = false }) {
                    Text("知道了")
                }
            },
        )
    }
}

/** 自定义插件与扩展组件紧凑卡片：支持 ZIP / URL / 单文件导入、复制路径、导出与删除。 */
@Composable
fun CustomComponentSection(
    viewModel: CustomComponentViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

    var showImportMenu by remember { mutableStateOf(false) }
    var showUrlImportDialog by remember { mutableStateOf(false) }
    var pendingExportComponent by remember { mutableStateOf<CustomComponent?>(null) }
    var pendingDeleteComponent by remember { mutableStateOf<CustomComponent?>(null) }

    val zipImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(viewModel::importZipUri) }

    val fileImportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(viewModel::importFileUri) }

    val exportZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri ->
        val comp = pendingExportComponent
        pendingExportComponent = null
        if (uri != null && comp != null) {
            viewModel.exportComponentToUri(comp, uri)
        }
    }

    val isBusy = state.opState is ComponentOpState.Working

    CompactEngineCard {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable(enabled = !isBusy) { showImportMenu = true },
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.weight(1f),
            ) {
                MonochromeEngineIcon(icon = Icons.Outlined.Extension)
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = "自定义组件与插件",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        if (state.components.isNotEmpty()) {
                            EngineStatusBadge(
                                text = "${state.components.size}",
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                    if (state.components.isNotEmpty()) {
                        Text(
                            text = "已导入 ${state.components.size} 项扩展",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }

            Box {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 8.dp, top = 4.dp, bottom = 4.dp),
                ) {
                    Text(
                        text = "导入",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = "导入组件",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp),
                    )
                }

                DropdownMenu(
                    expanded = showImportMenu,
                    onDismissRequest = { showImportMenu = false },
                ) {
                    DropdownMenuItem(
                        text = { Text("ZIP 压缩包导入") },
                        enabled = !isBusy,
                        onClick = {
                            showImportMenu = false
                            zipImportLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("URL 链接导入") },
                        enabled = !isBusy,
                        onClick = {
                            showImportMenu = false
                            showUrlImportDialog = true
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("单文件导入") },
                        enabled = !isBusy,
                        onClick = {
                            showImportMenu = false
                            fileImportLauncher.launch(arrayOf("*/*"))
                        },
                    )
                    HorizontalDivider()
                    DropdownMenuItem(
                        text = { Text("复制组件目录路径") },
                        onClick = {
                            showImportMenu = false
                            copyTextToClipboard(context, "Components Dir", state.rootDirPath, "已复制组件目录路径")
                        },
                    )
                }
            }
        }

        when (val op = state.opState) {
            is ComponentOpState.Working -> {
                val progressText = if (op.total > 0L) {
                    "${op.message} (${Formatter.formatShortFileSize(context, op.bytes)} / ${Formatter.formatShortFileSize(context, op.total)})"
                } else if (op.bytes > 0L) {
                    "${op.message} (${Formatter.formatShortFileSize(context, op.bytes)})"
                } else {
                    op.message
                }
                Text(
                    text = progressText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (op.total > 0L) {
                    LinearProgressIndicator(
                        progress = { (op.bytes.toFloat() / op.total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }
            is ComponentOpState.Failed -> {
                Text(
                    text = "操作失败：${op.reason}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            ComponentOpState.Idle -> {}
        }

        if (state.components.isNotEmpty()) {
            state.components.forEach { comp ->
                var showItemMenu by remember(comp.id) { mutableStateOf(false) }
                HorizontalDivider(color = MaterialTheme.colorScheme.outline.copy(alpha = 0.16f))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = "${comp.name}  v${comp.version}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "${comp.fileCount} 个文件 · ${Formatter.formatShortFileSize(context, comp.sizeBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Box {
                        IconButton(
                            onClick = { showItemMenu = true },
                            modifier = Modifier.size(32.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Default.MoreHoriz,
                                contentDescription = "管理组件",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        DropdownMenu(
                            expanded = showItemMenu,
                            onDismissRequest = { showItemMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text("复制路径") },
                                onClick = {
                                    showItemMenu = false
                                    copyTextToClipboard(context, comp.name, comp.dirPath, "已复制组件目录路径")
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("导出 ZIP") },
                                enabled = !isBusy,
                                onClick = {
                                    showItemMenu = false
                                    pendingExportComponent = comp
                                    exportZipLauncher.launch("${comp.id}.zip")
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                                enabled = !isBusy,
                                onClick = {
                                    showItemMenu = false
                                    pendingDeleteComponent = comp
                                },
                            )
                        }
                    }
                }
            }
        }
    }

    if (showUrlImportDialog) {
        var urlInput by remember { mutableStateOf("") }
        var nameInput by remember { mutableStateOf("") }
        var useMirror by remember { mutableStateOf(state.mirrorMode != DownloadMirrorMode.DIRECT) }
        AlertDialog(
            onDismissRequest = { showUrlImportDialog = false },
            title = { Text("通过 URL 导入组件/插件") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "支持任意第三方直链（网盘直链、自建服务、OSS、Gitee、GitHub 等），ZIP 压缩包将自动解压安装。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = urlInput,
                        onValueChange = { urlInput = it },
                        label = { Text("下载地址 (http/https)") },
                        placeholder = { Text("https://example.com/my-plugin.zip") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = nameInput,
                        onValueChange = { nameInput = it },
                        label = { Text("组件名称（可选）") },
                        placeholder = { Text("留空则自动使用文件名") },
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
                TextButton(
                    enabled = urlInput.trim().startsWith("http", ignoreCase = true),
                    onClick = {
                        val u = urlInput.trim()
                        val n = nameInput.trim()
                        showUrlImportDialog = false
                        viewModel.importFromUrl(u, n, useMirror)
                    },
                ) { Text("开始下载并导入") }
            },
            dismissButton = {
                TextButton(onClick = { showUrlImportDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    val delComp = pendingDeleteComponent
    if (delComp != null) {
        AlertDialog(
            onDismissRequest = { pendingDeleteComponent = null },
            title = { Text("删除组件？") },
            text = { Text("确定要永久删除自定义组件「${delComp.name}」及其目录内所有文件吗？") },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDeleteComponent = null
                        viewModel.deleteComponent(delComp)
                    },
                ) { Text("确定删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeleteComponent = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

/** 扩展组件与引擎页共享的紧凑描边卡片，严格沿用当前主题 surface/outline 配色。 */
@Composable
internal fun CompactEngineCard(
    content: @Composable ColumnScope.() -> Unit,
) {
    OutlinedCard(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.outlinedCardColors(
            containerColor = MaterialTheme.colorScheme.surface,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.22f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

/** 无彩色单色图标容器：仅使用中性表面底色与 onSurfaceVariant 图标色，不引入额外彩色。 */
@Composable
internal fun MonochromeEngineIcon(icon: ImageVector) {
    Box(
        modifier = Modifier
            .size(34.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        contentAlignment = Alignment.Center,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

/** 紧凑圆角胶囊操作按钮（如「线程数: 4 ▾」「管理 ⋯」），完全使用主题色。 */
@Composable
internal fun CompactPillControl(
    text: String,
    trailingIcon: ImageVector,
    onClick: () -> Unit,
    enabled: Boolean = true,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f)),
        modifier = Modifier
            .clip(RoundedCornerShape(20.dp))
            .clickable(enabled = enabled, onClick = onClick),
    ) {
        Row(
            modifier = Modifier.padding(start = 12.dp, end = 8.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = text,
                style = MaterialTheme.typography.labelLarge,
                color = if (enabled) {
                    MaterialTheme.colorScheme.onSurface
                } else {
                    MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f)
                },
            )
            Icon(
                imageVector = trailingIcon,
                contentDescription = null,
                tint = if (enabled) {
                    MaterialTheme.colorScheme.onSurfaceVariant
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                },
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

/** 紧凑状态徽标（如「已安装 v1」），自动使用传入语义色的 14% 浅底与原色文字。 */
@Composable
internal fun EngineStatusBadge(
    text: String,
    color: Color,
) {
    Surface(
        shape = RoundedCornerShape(6.dp),
        color = color.copy(alpha = 0.14f),
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = color,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

internal val CompactPrimaryButtonPadding = PaddingValues(horizontal = 16.dp, vertical = 0.dp)

internal fun copyTextToClipboard(context: Context, label: String, value: String, toastText: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText(label, value))
    Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
}
