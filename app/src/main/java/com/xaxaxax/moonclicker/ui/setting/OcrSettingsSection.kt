package com.xaxaxax.moonclicker.ui.setting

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
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.outlined.DocumentScanner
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
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.core.AppSettings
import com.xaxaxax.moonclicker.core.OcrCalibrationState
import com.xaxaxax.moonclicker.core.OcrManager
import com.xaxaxax.moonclicker.ocr.OcrCalibrator
import com.xaxaxax.moonclicker.ocr.OcrExecutionProvider
import com.xaxaxax.moonclicker.ocr.OcrPackState
import com.xaxaxax.moonclicker.ocr.OcrPreset
import com.xaxaxax.moonclicker.ocr.OcrPresetAvailability
import com.xaxaxax.moonclicker.script.ScriptSession
import com.xaxaxax.moonclicker.ui.component.SingleChoiceDialog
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
    val preset: OcrPreset = OcrPreset.FAST,
    val presetAvailability: OcrPresetAvailability = OcrPreset.inspectAvailability(OcrPreset.FAST, null),
    val executionProvider: OcrExecutionProvider = OcrExecutionProvider.AUTO,
    val acceleratorSummary: String = "",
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
        appSettings.ocrPreset,
        ocrManager.presetAvailability,
        appSettings.ocrExecutionProvider,
    ) { base, customUrl, preset, availability, provider ->
        val effectiveAvail = if (availability.preset == preset && base.pack is OcrPackState.Installed) {
            ocrManager.inspectPreset(preset)
        } else {
            availability
        }
        val plan = ocrManager.resolveAcceleratorPlan()
        base.copy(
            storageDirPath = ocrManager.storageDirPath,
            customDownloadUrl = customUrl,
            preset = preset,
            presetAvailability = effectiveAvail,
            executionProvider = provider,
            acceleratorSummary = "${plan.summary}（${plan.reason}）",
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

    fun setPreset(preset: OcrPreset) {
        val status = ocrManager.switchPreset(preset)
        _message.value = if (status.ready) {
            "已热重载 OCR 档位：${preset.displayName}（${status.modelSummary}）"
        } else {
            "已切换至 ${preset.displayName}，${status.missingSummary()}，请点击下载或导入模型"
        }
    }

    fun setExecutionProvider(provider: OcrExecutionProvider) {
        val plan = ocrManager.switchExecutionProvider(provider)
        _message.value = "已切换 OCR 加速：${plan.summary}（${plan.reason}）"
    }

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

/** 紧凑卡片式「文字识别 (OCR)」区块：严格沿用应用主题配色与无彩色单色图标。 */
@Composable
fun OcrSettingsSection(viewModel: OcrSettingsViewModel = hiltViewModel()) {
    val state by viewModel.uiState.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current
    val resources = LocalResources.current

    var confirmUninstall by remember { mutableStateOf(false) }
    var showCustomUrlDialog by remember { mutableStateOf(false) }
    var showThreadsDialog by remember { mutableStateOf(false) }
    var showPresetDialog by remember { mutableStateOf(false) }
    var showProviderDialog by remember { mutableStateOf(false) }
    var showManageMenu by remember { mutableStateOf(false) }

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

    val threadAutoLabel = if (state.calibratedThreads > 0) {
        stringResource(R.string.settings_ocr_threads_auto_value, state.calibratedThreads)
    } else {
        stringResource(R.string.settings_ocr_threads_auto)
    }
    val threadChipLabel = if (state.threads == 0) {
        if (state.calibratedThreads > 0) "线程数: ${state.calibratedThreads}" else "线程数: 自动"
    } else {
        "线程数: ${state.threads}"
    }

    CompactEngineCard {
        when (val pack = state.pack) {
            is OcrPackState.Installed -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MonochromeEngineIcon(icon = Icons.Outlined.DocumentScanner)
                    Row(
                        modifier = Modifier.weight(1f),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.settings_ocr),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        EngineStatusBadge(
                            text = "已安装 v${pack.version}",
                            color = SuccessColor,
                        )
                        Text(
                            text = "39 MB",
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
                        CompactPillControl(
                            text = "档位: ${state.preset.id}",
                            trailingIcon = Icons.Default.ArrowDropDown,
                            onClick = { showPresetDialog = true },
                        )
                        CompactPillControl(
                            text = threadChipLabel,
                            trailingIcon = Icons.Default.ArrowDropDown,
                            onClick = { showThreadsDialog = true },
                        )
                        CompactPillControl(
                            text = "加速: ${state.executionProvider.id}",
                            trailingIcon = Icons.Default.ArrowDropDown,
                            onClick = { showProviderDialog = true },
                        )
                        TextButton(
                            onClick = {
                                copyTextToClipboard(context, "OCR Path", state.storageDirPath, "已复制 OCR 保存路径")
                            },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text("复制路径", style = MaterialTheme.typography.labelLarge)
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
                            val isCalibrating = state.calibration == OcrCalibrationState.Running
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.settings_ocr_recalibrate)) },
                                enabled = !isCalibrating && !state.isScriptRunning,
                                onClick = {
                                    showManageMenu = false
                                    viewModel.recalibrate()
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("导出 ZIP") },
                                onClick = {
                                    showManageMenu = false
                                    exportZipLauncher.launch("ocr-pack-arm64-v8a.zip")
                                },
                            )
                            DropdownMenuItem(
                                text = { Text("重新导入") },
                                enabled = !state.isScriptRunning,
                                onClick = {
                                    showManageMenu = false
                                    importZipLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
                                },
                            )
                            DropdownMenuItem(
                                text = {
                                    Text(if (state.customDownloadUrl.isNotBlank()) "第三方地址（已配置）" else "第三方地址")
                                },
                                onClick = {
                                    showManageMenu = false
                                    showCustomUrlDialog = true
                                },
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        text = stringResource(R.string.settings_ocr_uninstall),
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                },
                                enabled = !state.isScriptRunning,
                                onClick = {
                                    showManageMenu = false
                                    confirmUninstall = true
                                },
                            )
                        }
                    }
                }

                if (!state.presetAvailability.ready) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(
                            text = "${state.preset.displayName} ${state.presetAvailability.missingSummary()}（不会静默回退）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(
                            onClick = { viewModel.download() },
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
                        ) {
                            Text("下载模型", style = MaterialTheme.typography.labelLarge)
                        }
                    }
                }

                if (state.acceleratorSummary.isNotBlank()) {
                    Text(
                        text = "硬件加速：${state.acceleratorSummary}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                if (state.customDownloadUrl.isNotBlank()) {
                    Text(
                        text = "第三方源：${state.customDownloadUrl}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                val calRunning = state.calibration == OcrCalibrationState.Running
                val calNote = when (val calibration = state.calibration) {
                    OcrCalibrationState.Running -> stringResource(R.string.settings_ocr_calibrating)
                    is OcrCalibrationState.Done -> calibration.results.joinToString(" · ") {
                        resources.getString(R.string.settings_ocr_calibration_result, it.threads, it.millis.toInt())
                    }
                    is OcrCalibrationState.Failed -> stringResource(R.string.settings_ocr_calibration_failed, calibration.reason)
                    OcrCalibrationState.Idle -> null
                }
                if (calRunning) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (calNote != null) {
                    Text(
                        text = calNote,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (state.calibration is OcrCalibrationState.Failed) {
                            MaterialTheme.colorScheme.error
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                    )
                }
            }

            OcrPackState.NotInstalled,
            is OcrPackState.Failed,
            is OcrPackState.Unsupported -> {
                val isFailed = pack is OcrPackState.Failed
                val isUnsupported = pack is OcrPackState.Unsupported
                val subtitle = when (pack) {
                    is OcrPackState.Failed -> stringResource(R.string.settings_ocr_failed, pack.reason)
                    is OcrPackState.Unsupported -> stringResource(R.string.settings_ocr_unsupported, pack.abi)
                    else -> "未下载 · 约 39 MB"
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
                        MonochromeEngineIcon(icon = Icons.Outlined.DocumentScanner)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.settings_ocr),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                text = subtitle,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isFailed || isUnsupported) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }

                    if (!isUnsupported) {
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
                                    text = if (isFailed) "重试" else "下载",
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
                                        text = { Text("导入 ZIP") },
                                        onClick = {
                                            showManageMenu = false
                                            importZipLauncher.launch(arrayOf("application/zip", "application/x-zip-compressed", "*/*"))
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = {
                                            Text(if (state.customDownloadUrl.isNotBlank()) "第三方地址（已配置）" else "第三方地址")
                                        },
                                        onClick = {
                                            showManageMenu = false
                                            showCustomUrlDialog = true
                                        },
                                    )
                                    DropdownMenuItem(
                                        text = { Text("复制路径") },
                                        onClick = {
                                            showManageMenu = false
                                            copyTextToClipboard(context, "OCR Path", state.storageDirPath, "已复制 OCR 保存路径")
                                        },
                                    )
                                }
                            }
                        }
                    }
                }
            }

            is OcrPackState.Downloading -> {
                val downloaded = Formatter.formatShortFileSize(context, pack.bytes)
                val statusLabel = if (pack.total > 0) {
                    stringResource(
                        R.string.settings_ocr_downloading_of,
                        downloaded,
                        Formatter.formatShortFileSize(context, pack.total),
                    )
                } else {
                    stringResource(R.string.settings_ocr_downloading, downloaded)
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
                        MonochromeEngineIcon(icon = Icons.Outlined.DocumentScanner)
                        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = stringResource(R.string.settings_ocr),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Medium,
                            )
                            Text(
                                text = statusLabel,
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
                        Text(stringResource(R.string.common_cancel), style = MaterialTheme.typography.labelMedium)
                    }
                }
                if (pack.total > 0) {
                    LinearProgressIndicator(
                        progress = { (pack.bytes.toFloat() / pack.total).coerceIn(0f, 1f) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            OcrPackState.Verifying -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    MonochromeEngineIcon(icon = Icons.Outlined.DocumentScanner)
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = stringResource(R.string.settings_ocr),
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Medium,
                        )
                        Text(
                            text = stringResource(R.string.settings_ocr_verifying),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }
        }
    }

    if (showProviderDialog) {
        SingleChoiceDialog(
            title = "OCR 硬件加速后端",
            values = OcrExecutionProvider.entries,
            selected = state.executionProvider,
            transform = { ep -> "${ep.displayName} — ${ep.description}" },
            onSelect = { ep ->
                showProviderDialog = false
                viewModel.setExecutionProvider(ep)
            },
            onDismiss = { showProviderDialog = false },
        )
    }

    if (showPresetDialog) {
        SingleChoiceDialog(
            title = "OCR 模型档位（热重载生效）",
            values = OcrPreset.entries,
            selected = state.preset,
            transform = { preset -> "${preset.displayName} — ${preset.description}" },
            onSelect = { preset ->
                showPresetDialog = false
                viewModel.setPreset(preset)
            },
            onDismiss = { showPresetDialog = false },
        )
    }

    if (showThreadsDialog) {
        val options = listOf(0) + OcrCalibrator.CANDIDATES
        SingleChoiceDialog(
            title = stringResource(R.string.settings_ocr_threads),
            values = options,
            selected = state.threads,
            transform = { threads -> if (threads == 0) threadAutoLabel else threads.toString() },
            onSelect = viewModel::setThreads,
            onDismiss = { showThreadsDialog = false },
        )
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
