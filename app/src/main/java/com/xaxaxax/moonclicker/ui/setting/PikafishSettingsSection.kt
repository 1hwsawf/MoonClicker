package com.xaxaxax.moonclicker.ui.setting

import android.content.Context
import android.net.Uri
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
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.PikafishNnueManager
import com.xaxaxax.moonclicker.core.PikafishNnueState
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.ui.component.Section
import com.xaxaxax.moonclicker.ui.theme.MonoFontFamily
import com.xaxaxax.moonclicker.ui.theme.SuccessColor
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

data class PikafishSettingsUiState(
    val nnue: PikafishNnueState = PikafishNnueState.NotInstalled,
    val hasNativeEngine: Boolean = false,
    val isScriptRunning: Boolean = false,
    val targetFilePath: String = "",
    val customDownloadUrl: String = "",
)

@HiltViewModel
class PikafishSettingsViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val nnueManager: PikafishNnueManager,
    private val appSettings: AppSettings,
    scriptSession: ScriptSession,
) : ViewModel() {

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    val uiState: StateFlow<PikafishSettingsUiState> = combine(
        nnueManager.state,
        scriptSession.isAnyRunning,
        appSettings.pikafishCustomDownloadUrl,
    ) { nnue, running, customUrl ->
        PikafishSettingsUiState(
            nnue = nnue,
            hasNativeEngine = nnueManager.hasNativeEngine,
            isScriptRunning = running,
            targetFilePath = nnueManager.targetFile.absolutePath,
            customDownloadUrl = customUrl,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        PikafishSettingsUiState(
            hasNativeEngine = nnueManager.hasNativeEngine,
            targetFilePath = nnueManager.targetFile.absolutePath,
        ),
    )

    fun refresh() = nnueManager.refresh()
    fun download(overrideUrl: String? = null) = nnueManager.download(overrideUrl)
    fun cancelDownload() = nnueManager.cancelDownload()
    fun uninstall() = nnueManager.uninstall()

    fun setCustomDownloadUrl(url: String) {
        appSettings.setPikafishCustomDownloadUrl(url)
        _message.value = if (url.isBlank()) "已清空皮卡鱼第三方下载地址" else "已保存皮卡鱼第三方下载地址"
    }

    fun importFromUri(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    nnueManager.importFromStream(stream)
                } ?: Result.failure(IllegalStateException("无法读取所选权重文件"))
            }
            _message.value = result.fold(
                onSuccess = { "皮卡鱼权重导入成功（${Formatter.formatShortFileSize(context, it.sizeBytes)}）" },
                onFailure = { "权重导入失败：${it.message ?: "文件无效"}" },
            )
        }
    }

    fun exportToUri(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    nnueManager.exportToStream(out)
                } ?: Result.failure(IllegalStateException("无法写入导出文件"))
            }
            _message.value = result.fold(
                onSuccess = { bytes -> "已导出 pikafish.nnue（${Formatter.formatShortFileSize(context, bytes)}）" },
                onFailure = { "导出失败：${it.message ?: "未知错误"}" },
            )
        }
    }

    fun consumeMessage() {
        _message.value = null
    }
}

/** 设置页的「皮卡鱼象棋引擎」区块：支持国内加速镜像、第三方直链下载、本地导入(.nnue/.zip)、导出备份、路径查看与删除。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PikafishSettingsSection(viewModel: PikafishSettingsViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current
    var confirmUninstall by remember { mutableStateOf(false) }
    var showCustomUrlDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { viewModel.refresh() }
    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        viewModel.consumeMessage()
    }

    val importLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(viewModel::importFromUri) }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/octet-stream"),
    ) { uri -> uri?.let(viewModel::exportToUri) }

    Section(name = "皮卡鱼象棋引擎 (Pikafish)") {
        Text(
            text = "内置 arm64 原生皮卡鱼 UCI 引擎，下载或导入 pikafish.nnue 权重后即可在 Lua 脚本中通过 uci.start() / uci.bestmove() 直接调用。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = if (state.hasNativeEngine) "原生引擎：已内置 (libpikafish.so)" else "原生引擎：未检测到 arm64 引擎文件",
            style = MaterialTheme.typography.bodySmall,
            color = if (state.hasNativeEngine) SuccessColor else MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 6.dp),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "保存位置：${state.targetFilePath}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = MonoFontFamily,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    copyTextToClipboard(context, "Pikafish Path", state.targetFilePath, "已复制皮卡鱼权重路径")
                },
            ) { Text("复制路径") }
        }
        if (state.customDownloadUrl.isNotBlank()) {
            Text(
                text = "第三方下载地址：${state.customDownloadUrl}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
        }
        PikafishNnueStatus(
            state = state,
            onDownload = { viewModel.download() },
            onCancel = viewModel::cancelDownload,
            onImport = { importLauncher.launch(arrayOf("*/*")) },
            onExport = { exportLauncher.launch("pikafish.nnue") },
            onEditCustomUrl = { showCustomUrlDialog = true },
            onUninstall = { confirmUninstall = true },
        )
    }

    if (showCustomUrlDialog) {
        var urlDraft by remember(state.customDownloadUrl) { mutableStateOf(state.customDownloadUrl) }
        AlertDialog(
            onDismissRequest = { showCustomUrlDialog = false },
            title = { Text("皮卡鱼第三方下载地址") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "可填写国内网盘直链、自建服务器或第三方镜像的 pikafish.nnue（或内含 .nnue 的 .zip）地址；留空则使用默认国内加速镜像。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = urlDraft,
                        onValueChange = { urlDraft = it },
                        label = { Text("权重直链地址") },
                        placeholder = { Text("https://.../pikafish.nnue") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmed = urlDraft.trim()
                        viewModel.setCustomDownloadUrl(trimmed)
                        showCustomUrlDialog = false
                        if (trimmed.startsWith("http", ignoreCase = true) && state.nnue !is PikafishNnueState.Installed) {
                            viewModel.download(overrideUrl = trimmed)
                        }
                    },
                ) { Text("保存") }
            },
            dismissButton = {
                TextButton(onClick = { showCustomUrlDialog = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    if (confirmUninstall) {
        AlertDialog(
            onDismissRequest = { confirmUninstall = false },
            title = { Text("删除皮卡鱼权重？") },
            text = { Text("删除后将释放约 48 MB 空间，后续可随时重新下载或本地导入 pikafish.nnue。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmUninstall = false
                    viewModel.uninstall()
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmUninstall = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PikafishNnueStatus(
    state: PikafishSettingsUiState,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onImport: () -> Unit,
    onExport: () -> Unit,
    onEditCustomUrl: () -> Unit,
    onUninstall: () -> Unit,
) {
    val context = LocalContext.current
    Column(modifier = Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (val nnue = state.nnue) {
            PikafishNnueState.NotInstalled -> {
                PikafishStatusText(
                    "权重文件：未安装（约 48 MB）",
                    MaterialTheme.colorScheme.onSurfaceVariant,
                )
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(onClick = onDownload) {
                        Text("下载 pikafish.nnue")
                    }
                    OutlinedButton(onClick = onImport) {
                        Text("本地导入")
                    }
                    OutlinedButton(onClick = onEditCustomUrl) {
                        Text("第三方地址")
                    }
                }
            }

            is PikafishNnueState.Downloading -> {
                val downloaded = Formatter.formatShortFileSize(context, nnue.bytes)
                val label = if (nnue.total > 0L) {
                    "正在下载 pikafish.nnue（$downloaded / ${Formatter.formatShortFileSize(context, nnue.total)}）"
                } else {
                    "正在下载 pikafish.nnue（$downloaded）"
                }
                PikafishStatusText(label, MaterialTheme.colorScheme.onSurfaceVariant)
                if (nnue.total > 0L) {
                    LinearProgressIndicator(
                        progress = { (nnue.bytes.toFloat() / nnue.total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                OutlinedButton(onClick = onCancel) {
                    Text(stringResource(R.string.common_cancel))
                }
            }

            is PikafishNnueState.Installed -> {
                val sizeLabel = Formatter.formatShortFileSize(context, nnue.sizeBytes)
                PikafishStatusText("权重已安装（$sizeLabel）", SuccessColor)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(onClick = onExport) {
                        Text("导出权重")
                    }
                    OutlinedButton(onClick = onImport, enabled = !state.isScriptRunning) {
                        Text("替换导入")
                    }
                    OutlinedButton(onClick = onEditCustomUrl) {
                        Text("第三方地址")
                    }
                    OutlinedButton(onClick = onUninstall, enabled = !state.isScriptRunning) {
                        Text("删除")
                    }
                }
            }

            is PikafishNnueState.Failed -> {
                PikafishStatusText("下载失败：${nnue.reason}", MaterialTheme.colorScheme.error)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(onClick = onDownload) {
                        Text("重试下载")
                    }
                    OutlinedButton(onClick = onImport) {
                        Text("本地导入")
                    }
                    OutlinedButton(onClick = onEditCustomUrl) {
                        Text("第三方地址")
                    }
                }
            }
        }
    }
}

@Composable
private fun PikafishStatusText(text: String, color: Color) {
    Text(text = text, style = MaterialTheme.typography.bodyLarge, color = color)
}
