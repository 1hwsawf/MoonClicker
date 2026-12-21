package com.xaxaxax.moonclicker.ui.setting

import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import com.xaxaxax.moonclicker.core.PikafishNnueManager
import com.xaxaxax.moonclicker.core.PikafishNnueState
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.ui.component.Section
import com.xaxaxax.moonclicker.ui.theme.SuccessColor
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import javax.inject.Inject

data class PikafishSettingsUiState(
    val nnue: PikafishNnueState = PikafishNnueState.NotInstalled,
    val hasNativeEngine: Boolean = false,
    val isScriptRunning: Boolean = false,
)

@HiltViewModel
class PikafishSettingsViewModel @Inject constructor(
    private val nnueManager: PikafishNnueManager,
    scriptSession: ScriptSession,
) : ViewModel() {

    val uiState: StateFlow<PikafishSettingsUiState> = combine(
        nnueManager.state,
        scriptSession.isAnyRunning,
    ) { nnue, running ->
        PikafishSettingsUiState(
            nnue = nnue,
            hasNativeEngine = nnueManager.hasNativeEngine,
            isScriptRunning = running,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        PikafishSettingsUiState(hasNativeEngine = nnueManager.hasNativeEngine),
    )

    fun refresh() = nnueManager.refresh()
    fun download() = nnueManager.download()
    fun cancelDownload() = nnueManager.cancelDownload()
    fun uninstall() = nnueManager.uninstall()
}

/** 设置页的「皮卡鱼象棋引擎」区块：参考文字识别（OCR）样式，提供一键下载/删除 pikafish.nnue 权重。 */
@Composable
fun PikafishSettingsSection(viewModel: PikafishSettingsViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsState()
    var confirmUninstall by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) { viewModel.refresh() }

    Section(name = "皮卡鱼象棋引擎 (Pikafish)") {
        Text(
            text = "内置 arm64 原生皮卡鱼 UCI 引擎，下载 pikafish.nnue 权重后即可在 Lua 脚本中通过 uci.start() / uci.bestmove() 直接调用。",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = if (state.hasNativeEngine) "原生引擎：已内置 (libpikafish.so)" else "原生引擎：未检测到 arm64 引擎文件",
            style = MaterialTheme.typography.bodySmall,
            color = if (state.hasNativeEngine) SuccessColor else MaterialTheme.colorScheme.error,
            modifier = Modifier.padding(top = 6.dp),
        )
        PikafishNnueStatus(
            state = state,
            onDownload = viewModel::download,
            onCancel = viewModel::cancelDownload,
            onUninstall = { confirmUninstall = true },
        )
    }

    if (confirmUninstall) {
        AlertDialog(
            onDismissRequest = { confirmUninstall = false },
            title = { Text("删除皮卡鱼权重？") },
            text = { Text("删除后将释放约 48 MB 空间，后续可随时在设置页重新下载 pikafish.nnue。") },
            confirmButton = {
                TextButton(onClick = {
                    confirmUninstall = false
                    viewModel.uninstall()
                }) { Text("删除") }
            },
            dismissButton = {
                TextButton(onClick = { confirmUninstall = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun PikafishNnueStatus(
    state: PikafishSettingsUiState,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onUninstall: () -> Unit,
) {
    val context = LocalContext.current
    Column(modifier = Modifier.padding(vertical = 12.dp)) {
        when (val nnue = state.nnue) {
            PikafishNnueState.NotInstalled -> {
                PikafishStatusText(
                    "权重文件：未安装（约 48 MB）",
                    MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Button(onClick = onDownload, modifier = Modifier.padding(top = 8.dp)) {
                    Text("下载 pikafish.nnue")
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
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                    )
                } else {
                    LinearProgressIndicator(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 8.dp),
                    )
                }
                OutlinedButton(onClick = onCancel) {
                    Text(stringResource(R.string.common_cancel))
                }
            }

            is PikafishNnueState.Installed -> {
                val sizeLabel = Formatter.formatShortFileSize(context, nnue.sizeBytes)
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        PikafishStatusText("权重已安装（$sizeLabel）", SuccessColor)
                        Text(
                            text = nnue.filePath,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 2.dp),
                        )
                    }
                    OutlinedButton(onClick = onUninstall, enabled = !state.isScriptRunning) {
                        Text("卸载")
                    }
                }
            }

            is PikafishNnueState.Failed -> {
                PikafishStatusText("下载失败：${nnue.reason}", MaterialTheme.colorScheme.error)
                Button(onClick = onDownload, modifier = Modifier.padding(top = 8.dp)) {
                    Text("重试下载")
                }
            }
        }
    }
}

@Composable
private fun PikafishStatusText(text: String, color: Color) {
    Text(text = text, style = MaterialTheme.typography.bodyLarge, color = color)
}
