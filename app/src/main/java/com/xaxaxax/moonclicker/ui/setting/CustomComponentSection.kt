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
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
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
import com.xaxaxax.moonclicker.ui.component.Section
import com.xaxaxax.moonclicker.ui.theme.MonoFontFamily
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

/** 扩展组件与引擎的统一国内镜像 / 第三方源切换区块。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ComponentMirrorSettingsSection(
    viewModel: CustomComponentViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current

    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        viewModel.consumeMessage()
    }

    Section(name = "下载源与国内加速线路") {
        Text(
            text = "国内网络直连 GitHub 常出现超时，默认优先通过国内加速镜像拉取，也可在下方为 OCR 或皮卡鱼引擎单独填写第三方直链地址。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        FlowRow(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            DownloadMirrorMode.entries.forEach { mode ->
                FilterChip(
                    selected = state.mirrorMode == mode,
                    onClick = { viewModel.setMirrorMode(mode) },
                    label = { Text(mode.label) },
                )
            }
        }
        Text(
            text = state.mirrorMode.description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.padding(top = 4.dp),
        )
    }
}

/** 自定义插件与扩展组件区块：支持 ZIP / URL / 单文件导入、查看位置、导出与删除。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CustomComponentSection(
    viewModel: CustomComponentViewModel = hiltViewModel(),
) {
    val state by viewModel.uiState.collectAsState()
    val context = LocalContext.current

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

    Section(name = "自定义插件与扩展组件 (${state.components.size})") {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(
                text = "支持导入自定义 Lua 扩展库、模型文件、资源包或第三方插件，所有文件保存在独立目录中，可随时查看路径、导出备份或删除。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "保存目录：${state.rootDirPath}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f),
                )
                TextButton(
                    onClick = {
                        copyTextToClipboard(context, "Components Dir", state.rootDirPath, "已复制组件目录路径")
                    },
                ) { Text("复制路径") }
            }

            FlowRow(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Button(
                    enabled = !isBusy,
                    onClick = { zipImportLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*")) },
                ) { Text("ZIP 导入") }
                OutlinedButton(
                    enabled = !isBusy,
                    onClick = { showUrlImportDialog = true },
                ) { Text("URL 导入") }
                OutlinedButton(
                    enabled = !isBusy,
                    onClick = { fileImportLauncher.launch(arrayOf("*/*")) },
                ) { Text("单文件导入") }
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
                    Text(text = progressText, style = MaterialTheme.typography.bodySmall)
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

            if (state.components.isEmpty()) {
                Text(
                    text = "暂无自定义插件或扩展组件，可点击上方按钮通过 ZIP、URL 或单文件导入。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 4.dp),
                )
            } else {
                state.components.forEach { comp ->
                    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = "${comp.name}  v${comp.version}",
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(
                                    text = "${comp.fileCount} 个文件 · ${Formatter.formatShortFileSize(context, comp.sizeBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (comp.description.isNotBlank()) {
                                Text(
                                    text = comp.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Text(
                                text = "位置：${comp.dirPath}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = MonoFontFamily,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                            FlowRow(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                TextButton(
                                    onClick = {
                                        copyTextToClipboard(context, comp.name, comp.dirPath, "已复制组件目录路径")
                                    },
                                ) { Text("复制路径") }
                                TextButton(
                                    enabled = !isBusy,
                                    onClick = {
                                        pendingExportComponent = comp
                                        exportZipLauncher.launch("${comp.id}.zip")
                                    },
                                ) { Text("导出 ZIP") }
                                TextButton(
                                    enabled = !isBusy,
                                    onClick = { pendingDeleteComponent = comp },
                                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
                            }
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

internal fun copyTextToClipboard(context: Context, label: String, value: String, toastText: String) {
    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
    cm?.setPrimaryClip(ClipData.newPlainText(label, value))
    Toast.makeText(context, toastText, Toast.LENGTH_SHORT).show()
}
