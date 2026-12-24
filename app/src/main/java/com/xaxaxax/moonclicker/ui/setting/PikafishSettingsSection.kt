package com.xaxaxax.moonclicker.ui.setting

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import com.xaxaxax.moonclicker.core.PikafishNnueManager
import com.xaxaxax.moonclicker.core.PikafishNnueState
import com.xaxaxax.moonclicker.core.ResumableMirrorDownloader
import com.xaxaxax.moonclicker.script.ScriptSession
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
    val expectedSha256: String = "",
    val partialBytes: Long = 0L,
    val isVerifying: Boolean = false,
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

    private val _isVerifying = MutableStateFlow(false)

    val uiState: StateFlow<PikafishSettingsUiState> = combine(
        nnueManager.state,
        scriptSession.isAnyRunning,
        appSettings.pikafishCustomDownloadUrl,
        appSettings.pikafishExpectedSha256,
        _isVerifying,
    ) { nnue, running, customUrl, expectedSha, verifying ->
        PikafishSettingsUiState(
            nnue = nnue,
            hasNativeEngine = nnueManager.hasNativeEngine,
            isScriptRunning = running,
            targetFilePath = nnueManager.targetFile.absolutePath,
            customDownloadUrl = customUrl,
            expectedSha256 = expectedSha,
            partialBytes = nnueManager.partialDownloadBytes(),
            isVerifying = verifying,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        PikafishSettingsUiState(
            hasNativeEngine = nnueManager.hasNativeEngine,
            targetFilePath = nnueManager.targetFile.absolutePath,
            partialBytes = nnueManager.partialDownloadBytes(),
        ),
    )

    fun refresh() = nnueManager.refresh()
    fun download(overrideUrl: String? = null) = nnueManager.download(overrideUrl)
    fun cancelDownload() = nnueManager.cancelDownload()
    fun clearPartialDownload() {
        nnueManager.clearPartialDownload()
        _message.value = "已清理断点续传缓存"
    }

    fun uninstall() = nnueManager.uninstall()

    fun setCustomDownloadConfig(url: String, sha256: String) {
        val cleanSha = sha256.trim()
        if (cleanSha.isNotEmpty() && ResumableMirrorDownloader.normalizeSha256(cleanSha) == null) {
            _message.value = "SHA-256 格式无效：需为 64 位十六进制字符（留空可跳过）"
            return
        }
        appSettings.setPikafishCustomDownloadUrl(url)
        appSettings.setPikafishExpectedSha256(cleanSha)
        _message.value = when {
            url.isBlank() && cleanSha.isBlank() -> "已清空第三方地址与 SHA-256 配置"
            else -> "已保存皮卡鱼下载源与校验配置"
        }
    }

    fun verifyIntegrity() {
        if (_isVerifying.value) return
        viewModelScope.launch {
            _isVerifying.value = true
            try {
                val res = nnueManager.verifyInstalledIntegrity()
                _message.value = res.fold(
                    onSuccess = { it.message },
                    onFailure = { "校验失败：${it.message ?: "未知错误"}" },
                )
            } finally {
                _isVerifying.value = false
            }
        }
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

/** 紧凑卡片式「皮卡鱼引擎」区块：支持多镜像断点续传、SHA-256 校验、第三方直链、本地导入/导出与删除。 */
@Composable
fun PikafishSettingsSection(viewModel: PikafishSettingsViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current

    var confirmUninstall by remember { mutableStateOf(false) }
    var showCustomUrlDialog by remember { mutableStateOf(false) }
    var showManageMenu by remember { mutableStateOf(false) }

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

    CompactEngineCard {
        when (val nnue = state.nnue) {
            PikafishNnueState.NotInstalled,
            is PikafishNnueState.Failed -> {
                val isFailed = nnue is PikafishNnueState.Failed
                val partialBytes = if (nnue is PikafishNnueState.Failed) nnue.partialBytes else state.partialBytes
                val hasPartial = partialBytes > 0L
                val subtitle = when {
                    nnue is PikafishNnueState.Failed -> {
                        val hint = if (hasPartial) "（断点 ${Formatter.formatShortFileSize(context, partialBytes)}）" else ""
                        "下载失败：${nnue.reason}$hint"
                    }
                    hasPartial -> "未完成 · 已缓存 ${Formatter.formatShortFileSize(context, partialBytes)}"
                    !state.hasNativeEngine -> "未检测到 arm64 原生引擎"
                    else -> "未下载 · 约 48 MB"
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        MonochromeEngineIcon(icon = Icons.Outlined.Memory)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "皮卡鱼引擎",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isFailed || !state.hasNativeEngine) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Button(
                            onClick = { viewModel.download() },
                            contentPadding = CompactPrimaryButtonPadding,
                            modifier = Modifier.height(34.dp),
                        ) {
                            Text(
                                text = when {
                                    hasPartial -> "续传"
                                    isFailed -> "重试"
                                    else -> "下载"
                                },
                                style = MaterialTheme.typography.labelLarge,
                            )
                        }
                        Box {
                            IconButton(
                                onClick = { showManageMenu = true },
                                modifier = Modifier.size(32.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.MoreHoriz,
                                    contentDescription = "更多选项",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                            DropdownMenu(
                                expanded = showManageMenu,
                                onDismissRequest = { showManageMenu = false },
                            ) {
                                DropdownMenuItem(
                                    text = { Text("本地导入权重") },
                                    onClick = {
                                        showManageMenu = false
                                        importLauncher.launch(arrayOf("*/*"))
                                    },
                                )
                                DropdownMenuItem(
                                    text = {
                                        Text(
                                            if (state.customDownloadUrl.isNotBlank() || state.expectedSha256.isNotBlank()) {
                                                "第三方地址/校验（已配置）"
                                            } else {
                                                "第三方地址/校验"
                                            },
                                        )
                                    },
                                    onClick = {
                                        showManageMenu = false
                                        showCustomUrlDialog = true
                                    },
                                )
                                if (hasPartial) {
                                    DropdownMenuItem(
                                        text = { Text("清理断点缓存") },
                                        onClick = {
                                            showManageMenu = false
                                            viewModel.clearPartialDownload()
                                        },
                                    )
                                }
                                DropdownMenuItem(
                                    text = { Text("复制路径") },
                                    onClick = {
                                        showManageMenu = false
                                        copyTextToClipboard(context, "Pikafish Path", state.targetFilePath, "已复制皮卡鱼权重路径")
                                    },
                                )
                            }
                        }
                    }
                }
            }

            is PikafishNnueState.Downloading -> {
                val downloaded = Formatter.formatShortFileSize(context, nnue.bytes)
                val sizePart = if (nnue.total > 0L) {
                    "$downloaded / ${Formatter.formatShortFileSize(context, nnue.total)}"
                } else {
                    downloaded
                }
                val mirrorPart = if (nnue.mirrorHost.isNotBlank()) {
                    " · 线路 ${nnue.mirrorIndex}/${nnue.mirrorCount}"
                } else {
                    ""
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.weight(1f),
                    ) {
                        MonochromeEngineIcon(icon = Icons.Outlined.Memory)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = "皮卡鱼引擎",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = "正在下载 $sizePart$mirrorPart",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                    OutlinedButton(
                        onClick = viewModel::cancelDownload,
                        contentPadding = CompactPrimaryButtonPadding,
                        modifier = Modifier.height(32.dp),
                    ) {
                        Text("暂停", style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (nnue.total > 0L) {
                    LinearProgressIndicator(
                        progress = { (nnue.bytes.toFloat() / nnue.total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            is PikafishNnueState.Installed -> {
                val sizeLabel = Formatter.formatShortFileSize(context, nnue.sizeBytes)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MonochromeEngineIcon(icon = Icons.Outlined.Memory)
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "皮卡鱼引擎",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        EngineStatusBadge(
                            text = if (state.hasNativeEngine) "已安装" else "缺原生库",
                            color = if (state.hasNativeEngine) SuccessColor else MaterialTheme.colorScheme.error,
                        )
                        Text(
                            text = sizeLabel,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        TextButton(
                            onClick = {
                                copyTextToClipboard(context, "Pikafish Path", state.targetFilePath, "已复制皮卡鱼权重路径")
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text("复制路径", style = MaterialTheme.typography.labelLarge)
                        }
                        if (nnue.sha256.isNotBlank()) {
                            Text(
                                text = "SHA256 ${nnue.sha256.take(8)}…",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                            )
                        }
                    }

                    Box {
                        CompactPillControl(
                            text = "管理",
                            trailingIcon = Icons.Default.MoreHoriz,
                            onClick = { showManageMenu = true },
                        )
                        DropdownMenu(
                            expanded = showManageMenu,
                            onDismissRequest = { showManageMenu = false },
                        ) {
                            DropdownMenuItem(
                                text = { Text(if (state.isVerifying) "校验中…" else "校验 SHA256") },
                                enabled = !state.isVerifying,
                                onClick = {
                                    showManageMenu = false
                                    viewModel.verifyIntegrity()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("导出权重") },
                                onClick = {
                                    showManageMenu = false
                                    exportLauncher.launch("pikafish.nnue")
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("替换导入") },
                                enabled = !state.isScriptRunning,
                                onClick = {
                                    showManageMenu = false
                                    importLauncher.launch(arrayOf("*/*"))
                                },
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        if (state.customDownloadUrl.isNotBlank() || state.expectedSha256.isNotBlank()) {
                                            "第三方地址/校验（已配置）"
                                        } else {
                                            "第三方地址/校验"
                                        },
                                    )
                                },
                                onClick = {
                                    showManageMenu = false
                                    showCustomUrlDialog = true
                                },
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text("删除", color = MaterialTheme.colorScheme.error) },
                                enabled = !state.isScriptRunning,
                                onClick = {
                                    showManageMenu = false
                                    confirmUninstall = true
                                },
                            )
                        }
                    }
                }
            }
        }

        if (state.customDownloadUrl.isNotBlank() && state.nnue !is PikafishNnueState.Downloading) {
            Text(
                text = "第三方源：${state.customDownloadUrl}",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.primary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }

    if (showCustomUrlDialog) {
        var urlDraft by remember(state.customDownloadUrl) { mutableStateOf(state.customDownloadUrl) }
        var shaDraft by remember(state.expectedSha256) { mutableStateOf(state.expectedSha256) }
        AlertDialog(
            onDismissRequest = { showCustomUrlDialog = false },
            title = { Text("皮卡鱼下载源与 SHA-256 校验") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "可填写国内网盘直链、自建服务器或第三方镜像的 pikafish.nnue（或内含 .nnue 的 .zip）地址；可选填 64 位 SHA-256 校验值以防镜像损坏。",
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
                    OutlinedTextField(
                        value = shaDraft,
                        onValueChange = { shaDraft = it },
                        label = { Text("期望 SHA-256（可选）") },
                        placeholder = { Text("64 位十六进制校验值，留空跳过") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val trimmedUrl = urlDraft.trim()
                        val trimmedSha = shaDraft.trim()
                        if (trimmedSha.isNotEmpty() && ResumableMirrorDownloader.normalizeSha256(trimmedSha) == null) {
                            viewModel.setCustomDownloadConfig(trimmedUrl, trimmedSha)
                            return@TextButton
                        }
                        viewModel.setCustomDownloadConfig(trimmedUrl, trimmedSha)
                        showCustomUrlDialog = false
                        if (trimmedUrl.startsWith("http", ignoreCase = true) && state.nnue !is PikafishNnueState.Installed) {
                            viewModel.download(overrideUrl = trimmedUrl)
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
