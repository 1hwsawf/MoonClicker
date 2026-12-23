package com.xaxaxax.moonclicker.ui.setting

import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.OcrCalibrationState
import com.xaxaxax.moonclicker.core.OcrManager
import com.xaxaxax.moonclicker.ocr.OcrCalibrator
import com.xaxaxax.moonclicker.ocr.OcrPackState
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.ui.component.Section
import com.xaxaxax.moonclicker.ui.component.SingleChoiceDialog
import com.xaxaxax.moonclicker.ui.theme.MonoFontFamily
import com.xaxaxax.moonclicker.ui.theme.SuccessColor
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

data class OcrSettingsUiState(
    val pack: OcrPackState = OcrPackState.NotInstalled,
    val calibration: OcrCalibrationState = OcrCalibrationState.Idle,
    /** 0 表示自動。 */
    val threads: Int = 0,
    val calibratedThreads: Int = 0,
    val isScriptRunning: Boolean = false,
    val storageDirPath: String = "",
    val customDownloadUrl: String = "",
)

@HiltViewModel
class OcrSettingsViewModel @Inject constructor(
    @param:ApplicationContext private val context: android.content.Context,
    private val ocrManager: OcrManager,
    private val appSettings: AppSettings,
    scriptSession: ScriptSession,
) : ViewModel() {

    private val _message = MutableStateFlow<String?>(null)
    val message: StateFlow<String?> = _message.asStateFlow()

    private val baseFlow = combine(
        ocrManager.packState,
        ocrManager.calibration,
        appSettings.ocrThreads,
        appSettings.ocrCalibratedThreads,
        scriptSession.isAnyRunning,
    ) { pack, calibration, threads, calibrated, running ->
        OcrSettingsUiState(
            pack = pack,
            calibration = calibration,
            threads = threads,
            calibratedThreads = calibrated,
            isScriptRunning = running,
            storageDirPath = ocrManager.storageDirPath,
        )
    }

    val uiState: StateFlow<OcrSettingsUiState> = combine(
        baseFlow,
        appSettings.ocrCustomDownloadUrl,
    ) { base, customUrl ->
        base.copy(
            storageDirPath = ocrManager.storageDirPath,
            customDownloadUrl = customUrl,
        )
    }.stateIn(
        viewModelScope,
        SharingStarted.WhileSubscribed(5000),
        OcrSettingsUiState(storageDirPath = ocrManager.storageDirPath),
    )

    fun download(overrideUrl: String? = null) = ocrManager.download(overrideUrl)
    fun cancelDownload() = ocrManager.cancelDownload()
    fun uninstall() = ocrManager.uninstall()
    fun recalibrate() = ocrManager.recalibrate()
    fun setThreads(threads: Int) = appSettings.setOcrThreads(threads)

    fun setCustomDownloadUrl(url: String) {
        appSettings.setOcrCustomDownloadUrl(url)
        _message.value = if (url.isBlank()) "已清空 OCR 第三方下载地址" else "已保存 OCR 第三方下载地址"
    }

    fun importZipUri(uri: Uri) {
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                val tmp = File(context.cacheDir, "ocr_import_${System.currentTimeMillis()}.zip")
                try {
                    val copied = context.contentResolver.openInputStream(uri)?.use { input ->
                        tmp.outputStream().use { out -> input.copyTo(out) }
                        true
                    } ?: false
                    if (!copied) return@withContext Result.failure<Unit>(IllegalStateException("无法读取所选 ZIP 文件"))
                    ocrManager.importFromZip(tmp)
                } finally {
                    tmp.delete()
                }
            }
            _message.value = result.fold(
                onSuccess = { "OCR 套件导入成功，正在自动校准线程数" },
                onFailure = { "OCR 套件导入失败：${it.message ?: "校验未通过"}" },
            )
        }
    }

    fun exportZipUri(uri: Uri) {
        viewModelScope.launch {
            val ok = withContext(Dispatchers.IO) {
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    ocrManager.exportToZip(out)
                } ?: false
            }
            _message.value = if (ok) "已导出 OCR 套件 ZIP 备份" else "导出 OCR 套件失败"
        }
    }

    fun consumeMessage() {
        _message.value = null
    }
}

/** 設定頁的「文字辨識」區塊：支持国内镜像/第三方 URL 下载、本地 ZIP 导入、导出备份、路径查看与删除。 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OcrSettingsSection(viewModel: OcrSettingsViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current
    var confirmUninstall by remember { mutableStateOf(false) }
    var showCustomUrlDialog by remember { mutableStateOf(false) }

    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        viewModel.consumeMessage()
    }

    val importZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri -> uri?.let(viewModel::importZipUri) }

    val exportZipLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/zip"),
    ) { uri -> uri?.let(viewModel::exportZipUri) }

    Section(name = stringResource(R.string.settings_ocr)) {
        Text(
            text = stringResource(R.string.settings_ocr_desc),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                text = "保存位置：${state.storageDirPath}",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = MonoFontFamily,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            TextButton(
                onClick = {
                    copyTextToClipboard(context, "OCR Path", state.storageDirPath, "已复制 OCR 保存路径")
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
        OcrPackStatus(
            state = state,
            onDownload = { viewModel.download() },
            onCancel = viewModel::cancelDownload,
            onImportZip = { importZipLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*")) },
            onExportZip = { exportZipLauncher.launch("ocr-pack-arm64-v8a.zip") },
            onEditCustomUrl = { showCustomUrlDialog = true },
            onUninstall = { confirmUninstall = true },
        )
        if (state.pack is OcrPackState.Installed) {
            OcrThreadsSettingItem(state = state, onChange = viewModel::setThreads)
            OcrCalibration(state = state, onRecalibrate = viewModel::recalibrate)
        }
    }

    if (showCustomUrlDialog) {
        var urlDraft by remember(state.customDownloadUrl) { mutableStateOf(state.customDownloadUrl) }
        AlertDialog(
            onDismissRequest = { showCustomUrlDialog = false },
            title = { Text("OCR 第三方下载地址") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        text = "可填写国内网盘直链、自建服务器或代理镜像中的 ocr-pack-arm64-v8a.zip 地址；留空则使用默认国内加速镜像。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    OutlinedTextField(
                        value = urlDraft,
                        onValueChange = { urlDraft = it },
                        label = { Text("ZIP 直链地址") },
                        placeholder = { Text("https://.../ocr-pack-arm64-v8a.zip") },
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
                        if (trimmed.startsWith("http", ignoreCase = true) && state.pack !is OcrPackState.Installed) {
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
            title = { Text(stringResource(R.string.settings_ocr_uninstall_title)) },
            text = { Text(stringResource(R.string.settings_ocr_uninstall_desc)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmUninstall = false
                    viewModel.uninstall()
                }) { Text(stringResource(R.string.settings_ocr_uninstall), color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { confirmUninstall = false }) { Text(stringResource(R.string.common_cancel)) }
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OcrPackStatus(
    state: OcrSettingsUiState,
    onDownload: () -> Unit,
    onCancel: () -> Unit,
    onImportZip: () -> Unit,
    onExportZip: () -> Unit,
    onEditCustomUrl: () -> Unit,
    onUninstall: () -> Unit,
) {
    val context = LocalContext.current
    Column(modifier = Modifier.padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        when (val pack = state.pack) {
            is OcrPackState.Unsupported -> StatusText(
                stringResource(R.string.settings_ocr_unsupported, pack.abi), MaterialTheme.colorScheme.error,
            )

            OcrPackState.NotInstalled -> {
                StatusText(stringResource(R.string.settings_ocr_not_installed), MaterialTheme.colorScheme.onSurfaceVariant)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(onClick = onDownload) {
                        Text(stringResource(R.string.settings_ocr_download))
                    }
                    OutlinedButton(onClick = onImportZip) {
                        Text("导入 ZIP")
                    }
                    OutlinedButton(onClick = onEditCustomUrl) {
                        Text("第三方地址")
                    }
                }
            }

            is OcrPackState.Downloading -> {
                val downloaded = Formatter.formatShortFileSize(context, pack.bytes)
                StatusText(
                    if (pack.total > 0) {
                        stringResource(
                            R.string.settings_ocr_downloading_of, downloaded,
                            Formatter.formatShortFileSize(context, pack.total),
                        )
                    } else {
                        stringResource(R.string.settings_ocr_downloading, downloaded)
                    },
                    MaterialTheme.colorScheme.onSurfaceVariant,
                )
                if (pack.total > 0) {
                    LinearProgressIndicator(
                        progress = { (pack.bytes.toFloat() / pack.total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                OutlinedButton(onClick = onCancel) { Text(stringResource(R.string.common_cancel)) }
            }

            OcrPackState.Verifying -> {
                StatusText(stringResource(R.string.settings_ocr_verifying), MaterialTheme.colorScheme.onSurfaceVariant)
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            is OcrPackState.Installed -> {
                StatusText(stringResource(R.string.settings_ocr_installed, pack.version), SuccessColor)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedButton(onClick = onExportZip) {
                        Text("导出 ZIP")
                    }
                    OutlinedButton(onClick = onImportZip, enabled = !state.isScriptRunning) {
                        Text("重新导入")
                    }
                    OutlinedButton(onClick = onEditCustomUrl) {
                        Text("第三方地址")
                    }
                    OutlinedButton(onClick = onUninstall, enabled = !state.isScriptRunning) {
                        Text(stringResource(R.string.settings_ocr_uninstall))
                    }
                }
            }

            is OcrPackState.Failed -> {
                StatusText(stringResource(R.string.settings_ocr_failed, pack.reason), MaterialTheme.colorScheme.error)
                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Button(onClick = onDownload) {
                        Text(stringResource(R.string.settings_ocr_retry))
                    }
                    OutlinedButton(onClick = onImportZip) {
                        Text("导入 ZIP")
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
private fun StatusText(text: String, color: androidx.compose.ui.graphics.Color) {
    Text(text = text, style = MaterialTheme.typography.bodyLarge, color = color)
}

@Composable
private fun OcrThreadsSettingItem(state: OcrSettingsUiState, onChange: (Int) -> Unit) {
    val auto = if (state.calibratedThreads > 0) {
        stringResource(R.string.settings_ocr_threads_auto_value, state.calibratedThreads)
    } else {
        stringResource(R.string.settings_ocr_threads_auto)
    }
    val options = listOf(0) + OcrCalibrator.CANDIDATES
    val label = { threads: Int -> if (threads == 0) auto else threads.toString() }
    var showDialog by remember { mutableStateOf(false) }
    val title = stringResource(R.string.settings_ocr_threads)

    if (showDialog) {
        SingleChoiceDialog(
            title = title,
            values = options,
            selected = state.threads,
            transform = label,
            onSelect = onChange,
            onDismiss = { showDialog = false },
        )
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { showDialog = true }
            .padding(vertical = 12.dp),
    ) {
        Text(text = title, style = MaterialTheme.typography.bodyLarge)
        Text(
            text = label(state.threads),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun OcrCalibration(state: OcrSettingsUiState, onRecalibrate: () -> Unit) {
    val resources = LocalResources.current
    val running = state.calibration == OcrCalibrationState.Running
    Column(modifier = Modifier.padding(vertical = 8.dp)) {
        OutlinedButton(onClick = onRecalibrate, enabled = !running && !state.isScriptRunning) {
            Text(stringResource(R.string.settings_ocr_recalibrate))
        }
        val note = when (val calibration = state.calibration) {
            OcrCalibrationState.Running -> stringResource(R.string.settings_ocr_calibrating)
            is OcrCalibrationState.Done -> calibration.results.joinToString("\n") {
                resources.getString(R.string.settings_ocr_calibration_result, it.threads, it.millis.toInt())
            }
            is OcrCalibrationState.Failed -> stringResource(R.string.settings_ocr_calibration_failed, calibration.reason)
            OcrCalibrationState.Idle -> if (state.isScriptRunning) stringResource(R.string.settings_ocr_calibration_script_running) else null
        }
        if (running) LinearProgressIndicator(modifier = Modifier.fillMaxWidth().padding(top = 8.dp))
        if (note != null) {
            Text(
                text = note,
                style = MaterialTheme.typography.bodySmall,
                color = if (state.calibration is OcrCalibrationState.Failed) MaterialTheme.colorScheme.error
                else MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp),
            )
        }
    }
}
