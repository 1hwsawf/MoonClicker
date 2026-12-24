package com.xaxaxax.moonclicker.ui.scriptdetail

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import coil3.compose.AsyncImage
import com.xaxaxax.moonclicker.R
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material3.Surface
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import java.io.File
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.PrimaryTabRow
import androidx.compose.material3.Tab
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.xaxaxax.moonclicker.engine.state.EngineRunState
import com.xaxaxax.moonclicker.script.LuaErrorFormatter
import com.xaxaxax.moonclicker.script.CronExpression
import com.xaxaxax.moonclicker.script.ScheduleMode
import android.content.Intent
import com.xaxaxax.moonclicker.script.RunExitReason
import com.xaxaxax.moonclicker.script.ScriptLogExporter
import com.xaxaxax.moonclicker.script.ScriptRunHistoryFormatter
import com.xaxaxax.moonclicker.script.ScheduleConflictPolicy
import com.xaxaxax.moonclicker.script.ScriptSchedule
import com.xaxaxax.moonclicker.script.ScriptVariable
import com.xaxaxax.moonclicker.script.ScriptVariableRule
import com.xaxaxax.moonclicker.script.VarRuleType
import com.xaxaxax.moonclicker.ui.component.Section
import com.xaxaxax.moonclicker.ui.scripts.TargetPicker
import com.xaxaxax.moonclicker.ui.theme.MonoFontFamily
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private enum class ScriptDetailTab(val title: String) {
    OVERVIEW("运行与日志"),
    PARAMS("参数"),
    SCHEDULE("定时"),
    TEMPLATES("模板"),
}

/**
 * 脚本详情页：面向手机端日常运行与管理优化。
 * - 顶部固定状态与启停操作卡片，一键运行/停止/选屏运行；
 * - 下方采用「运行与日志 / 参数 / 定时 / 模板」四分页结构，彻底移除手机端源码编辑器与嵌套滚动容器，
 *   全部列表项原生虚拟化渲染，杜绝长脚本或大量日志/模板下滑卡死。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ScriptDetailScreen(
    onNavigateBack: () -> Unit,
    viewModel: ScriptDetailViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current
    var showTargetPicker by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }
    var showClearLogsConfirm by remember { mutableStateOf(false) }
    var previewImageFile by remember { mutableStateOf<File?>(null) }
    var selectedTab by remember { mutableStateOf(ScriptDetailTab.OVERVIEW) }
    var logFilter by remember { mutableStateOf("") }

    // 变量规则编辑状态
    val varDrafts = remember { mutableStateListOf<ScriptVariable>() }
    LaunchedEffect(uiState.variables) {
        varDrafts.clear()
        varDrafts.addAll(uiState.variables)
    }
    var editingRuleIndex by remember { mutableStateOf<Int?>(null) }
    var showAddVarDialog by remember { mutableStateOf(false) }
    var deletingVariable by remember { mutableStateOf<ScriptVariable?>(null) }

    // Cronjob 定时任务编辑状态
    var schedEnabled by remember(uiState.schedule) { mutableStateOf(uiState.schedule?.enabled ?: false) }
    var schedCron by remember(uiState.schedule) {
        mutableStateOf(uiState.schedule?.effectiveCron() ?: ScriptSchedule.DEFAULT_CRON)
    }
    var schedRepeat by remember(uiState.schedule) { mutableStateOf(uiState.schedule?.repeat ?: true) }
    var schedStopEnabled by remember(uiState.schedule) { mutableStateOf(uiState.schedule?.stopEnabled ?: false) }
    var schedStopCron by remember(uiState.schedule) {
        mutableStateOf(uiState.schedule?.stopCronExpression?.ifBlank { "0 22 * * *" } ?: "0 22 * * *")
    }
    var schedMaxDurationText by remember(uiState.schedule) {
        mutableStateOf((uiState.schedule?.maxDurationMinutes ?: 0).takeIf { it > 0 }?.toString() ?: "")
    }
    var schedConflictPolicy by remember(uiState.schedule) {
        mutableStateOf(uiState.schedule?.conflictPolicy ?: ScheduleConflictPolicy.SKIP)
    }
    var schedTriggerWifi by remember(uiState.schedule) {
        mutableStateOf(uiState.schedule?.triggerOnWifiConnected ?: false)
    }
    var schedTriggerBluetooth by remember(uiState.schedule) {
        mutableStateOf(uiState.schedule?.triggerOnBluetoothConnected ?: false)
    }
    var schedTriggerPower by remember(uiState.schedule) {
        mutableStateOf(uiState.schedule?.triggerOnPowerConnected ?: false)
    }
    var schedRequireCharging by remember(uiState.schedule) {
        mutableStateOf(uiState.schedule?.requireCharging ?: false)
    }
    var schedRequireWifi by remember(uiState.schedule) {
        mutableStateOf(uiState.schedule?.requireWifi ?: false)
    }
    var schedMaxRetryCount by remember(uiState.schedule) {
        mutableStateOf(uiState.schedule?.maxRetryCount ?: 0)
    }
    var schedRetryDelaySeconds by remember(uiState.schedule) {
        mutableStateOf(uiState.schedule?.retryDelaySeconds ?: ScriptSchedule.DEFAULT_RETRY_DELAY_SECONDS)
    }
    var schedNotifyOnResult by remember(uiState.schedule) {
        mutableStateOf(uiState.schedule?.notifyOnResult ?: false)
    }

    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        Toast.makeText(context, text, Toast.LENGTH_LONG).show()
        viewModel.consumeMessage()
    }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")
    ) { uri -> uri?.let(viewModel::export) }

    val script = uiState.script
    val isThisRunning = uiState.session.isRunning
    val filteredLogs = remember(uiState.logs, logFilter) {
        ScriptLogExporter.filterLines(uiState.logs, logFilter)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(script?.name ?: "") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
                actions = {
                    IconButton(onClick = { script?.let { exportLauncher.launch("${it.id}.zip") } }) {
                        Icon(
                            Icons.Default.Share,
                            contentDescription = stringResource(R.string.script_detail_export),
                        )
                    }
                    IconButton(onClick = { showDeleteConfirm = true }) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = stringResource(R.string.script_detail_delete),
                        )
                    }
                },
            )
        },
    ) { padding ->
        if (script == null) {
            Text(
                text = stringResource(R.string.script_detail_missing_source),
                modifier = Modifier.padding(padding).padding(16.dp),
            )
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
        ) {
            // 顶部紧凑操作与状态卡片（常驻可见，无需翻页即可启停）
            ElevatedCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    val runErr = (uiState.session.runState as? EngineRunState.Error)?.message
                        ?: uiState.session.startFailure?.takeIf { !uiState.session.isRunning }
                    val stats = uiState.runStats
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                text = statusText(uiState),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = when {
                                    isThisRunning -> MaterialTheme.colorScheme.primary
                                    runErr != null -> MaterialTheme.colorScheme.error
                                    else -> MaterialTheme.colorScheme.onSurface
                                },
                            )
                            if (stats != null && stats.totalRuns > 0) {
                                Text(
                                    text = "已运行 ${stats.totalRuns} 次 · 成功率 ${stats.successRatePercent}% · 均耗 ${ScriptRunHistoryFormatter.formatDuration(stats.averageDurationMs)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            } else if (uiState.schedule?.enabled == true) {
                                Text(
                                    text = "定时已开启：${uiState.schedule?.effectiveCron().orEmpty()}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary,
                                )
                            }
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        if (isThisRunning) {
                            Button(
                                onClick = viewModel::stop,
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Default.Stop, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.script_detail_stop))
                            }
                        } else {
                            val canRun = script.uniqueId != null
                            Button(
                                onClick = { viewModel.run() },
                                enabled = canRun,
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(Icons.Default.PlayArrow, contentDescription = null)
                                Spacer(Modifier.width(4.dp))
                                Text(stringResource(R.string.script_detail_run))
                            }
                            OutlinedButton(
                                onClick = {
                                    viewModel.refreshDisplays()
                                    showTargetPicker = true
                                },
                                enabled = canRun,
                            ) {
                                Text(stringResource(R.string.script_detail_run_on))
                            }
                        }
                    }

                    if (script.uniqueId == null) {
                        Text(
                            text = stringResource(R.string.scripts_missing_unique_id_badge),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }

                    if (runErr != null) {
                        LuaErrorDiagnosticCard(
                            rawError = runErr,
                            onCopy = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                cm?.setPrimaryClip(ClipData.newPlainText("MoonClicker Error", runErr))
                                Toast.makeText(context, "已复制错误堆栈与源码上下文", Toast.LENGTH_SHORT).show()
                            },
                        )
                    }
                }
            }

            // 四分页导航栏
            PrimaryTabRow(selectedTabIndex = selectedTab.ordinal) {
                ScriptDetailTab.entries.forEach { tab ->
                    val label = when (tab) {
                        ScriptDetailTab.OVERVIEW -> "日志"
                        ScriptDetailTab.PARAMS -> if (varDrafts.isNotEmpty()) "参数(${varDrafts.size})" else "参数"
                        ScriptDetailTab.SCHEDULE -> if (schedEnabled) "定时●" else "定时"
                        ScriptDetailTab.TEMPLATES -> if (uiState.templateSummaries.isNotEmpty()) "模板(${uiState.templateSummaries.size})" else "模板"
                    }
                    Tab(
                        selected = selectedTab == tab,
                        onClick = { selectedTab = tab },
                        text = { Text(label, maxLines = 1) },
                    )
                }
            }

            // 每个分页均使用独立扁平 LazyColumn（零嵌套 verticalScroll），丝滑无卡死
            when (selectedTab) {
                ScriptDetailTab.OVERVIEW -> {
                    val displayedLogs = remember(filteredLogs) { filteredLogs.asReversed() }
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    ) {
                        item(key = "log_controls") {
                            Section("运行日志 (${filteredLogs.size}/${uiState.logs.size})") {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    OutlinedTextField(
                                        value = logFilter,
                                        onValueChange = { logFilter = it },
                                        label = { Text("过滤日志关键词") },
                                        placeholder = { Text("输入关键词快速筛选...") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        OutlinedButton(
                                            enabled = filteredLogs.isNotEmpty(),
                                            onClick = {
                                                val exportText = ScriptLogExporter.formatExportText(
                                                    scriptName = uiState.script?.name ?: "",
                                                    scriptId = uiState.script?.id ?: "",
                                                    lines = filteredLogs,
                                                )
                                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                cm?.setPrimaryClip(ClipData.newPlainText("MoonClicker Script Log", exportText))
                                                Toast.makeText(context, "已复制 ${filteredLogs.size} 行日志", Toast.LENGTH_SHORT).show()
                                            },
                                        ) { Text("复制") }
                                        OutlinedButton(
                                            enabled = filteredLogs.isNotEmpty(),
                                            onClick = { viewModel.exportLogs(filteredLogs) },
                                        ) { Text("导出本地") }
                                        OutlinedButton(
                                            enabled = filteredLogs.isNotEmpty(),
                                            onClick = {
                                                val exportText = ScriptLogExporter.formatExportText(
                                                    scriptName = uiState.script?.name ?: "",
                                                    scriptId = uiState.script?.id ?: "",
                                                    lines = filteredLogs,
                                                )
                                                val sendIntent = Intent(Intent.ACTION_SEND).apply {
                                                    type = "text/plain"
                                                    putExtra(Intent.EXTRA_SUBJECT, "MoonClicker 日志 - ${uiState.script?.name ?: ""}")
                                                    putExtra(Intent.EXTRA_TEXT, exportText)
                                                }
                                                runCatching {
                                                    context.startActivity(Intent.createChooser(sendIntent, "分享脚本运行日志"))
                                                }.onFailure {
                                                    Toast.makeText(context, "无法唤起系统分享", Toast.LENGTH_SHORT).show()
                                                }
                                            },
                                        ) { Text("分享") }
                                        TextButton(
                                            enabled = uiState.logs.isNotEmpty(),
                                            onClick = { showClearLogsConfirm = true },
                                        ) { Text("清空") }
                                    }
                                    if (displayedLogs.isEmpty()) {
                                        Text(
                                            text = if (uiState.logs.isEmpty()) "脚本运行后将在此实时显示日志输出（最新在上）" else "无匹配该关键词的日志行",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }

                        // 原生虚拟化逐行渲染日志（无嵌套滚动，2000 行同样丝滑）
                        itemsIndexed(
                            items = displayedLogs,
                            key = { idx, _ -> "log_$idx" },
                        ) { _, line ->
                            val isErr = line.contains("[错误]") || line.contains("ERROR", ignoreCase = true)
                            Text(
                                text = line,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                                color = if (isErr) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 2.dp),
                            )
                        }

                        if (uiState.sharedData.isNotEmpty()) {
                            item(key = "shared_data") {
                                Section(stringResource(R.string.script_detail_shared_data)) {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        uiState.sharedData.forEach { (key, value) ->
                                            Text(
                                                text = "$key = $value",
                                                style = MaterialTheme.typography.bodySmall,
                                                fontFamily = MonoFontFamily,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        item(key = "history_header") {
                            val stats = uiState.runStats
                            Section("最近运行记录 (${stats?.totalRuns ?: 0})") {
                                if (stats == null || stats.totalRuns == 0) {
                                    Text(
                                        text = "暂无运行历史记录",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                } else {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = "成功 ${stats.successRatePercent}% · 异常 ${stats.crashCount} 次",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                        TextButton(onClick = viewModel::clearRunHistory) {
                                            Text("清空历史")
                                        }
                                    }
                                }
                            }
                        }

                        items(
                            items = uiState.runHistory.take(10),
                            key = { rec -> "hist_${rec.startedAtMs}_${rec.durationMs}" },
                        ) { rec ->
                            val isErr = rec.exitReason == RunExitReason.CRASH || rec.exitReason == RunExitReason.START_FAILED
                            val summary = buildString {
                                append(ScriptRunHistoryFormatter.formatTime(rec.startedAtMs))
                                append(" · ").append(rec.triggerSource.label)
                                append(" · ").append(rec.exitReason.label)
                                append(" · ").append(ScriptRunHistoryFormatter.formatDuration(rec.durationMs))
                                if (!rec.errorSummary.isNullOrBlank()) {
                                    append(" · ").append(rec.errorSummary)
                                }
                            }
                            Text(
                                text = summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isErr) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 3.dp),
                            )
                        }

                        item(key = "overview_spacer") {
                            Spacer(Modifier.height(24.dp))
                        }
                    }
                }

                ScriptDetailTab.PARAMS -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    ) {
                        item(key = "params_header") {
                            Section("脚本运行参数") {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Text(
                                        text = "自动识别脚本顶部可调参数与 -- @var 规则，修改后点击保存即可同步生效。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        OutlinedButton(onClick = { showAddVarDialog = true }) {
                                            Icon(Icons.Default.Add, contentDescription = null)
                                            Text("新增参数")
                                        }
                                        if (varDrafts.isNotEmpty() || uiState.variables.isNotEmpty()) {
                                            Button(onClick = { viewModel.saveVariables(varDrafts.toList()) }) {
                                                Text("保存参数")
                                            }
                                        }
                                    }
                                    if (varDrafts.isEmpty()) {
                                        Text(
                                            text = "当前脚本未检测到顶层可调参数。",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }

                        itemsIndexed(
                            items = varDrafts,
                            key = { _, v -> "var_${v.name}" },
                        ) { idx, variable ->
                            Box(modifier = Modifier.padding(horizontal = 16.dp, vertical = 5.dp)) {
                                VariableRuleCard(
                                    variable = variable,
                                    onValueChange = { newVal ->
                                        varDrafts[idx] = variable.copy(value = newVal)
                                    },
                                    onEditRule = { editingRuleIndex = idx },
                                    onDelete = { deletingVariable = variable },
                                )
                            }
                        }

                        item(key = "params_spacer") {
                            Spacer(Modifier.height(24.dp))
                        }
                    }
                }

                ScriptDetailTab.SCHEDULE -> {
                    val cronPreview = remember(schedCron) { CronExpression.parse(schedCron) }
                    val stopCronPreview = remember(schedStopCron) { CronExpression.parse(schedStopCron) }
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    ) {
                        item(key = "schedule_section") {
                            Section("定时运行与事件自启动") {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("开启定时自动运行", style = MaterialTheme.typography.bodyMedium)
                                        Switch(
                                            checked = schedEnabled,
                                            onCheckedChange = { schedEnabled = it },
                                        )
                                    }
                                    OutlinedTextField(
                                        value = schedCron,
                                        onValueChange = { schedCron = it },
                                        label = { Text("Cron 表达式（分 时 日 月 周）") },
                                        placeholder = { Text("0 8 * * *") },
                                        singleLine = true,
                                        isError = cronPreview.isFailure,
                                        textStyle = TextStyle(fontFamily = MonoFontFamily),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Text(
                                        text = "语法：分(0-59) 时(0-23) 日(1-31) 月(1-12) 周(0-6，0为周日)，支持 * / , -",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    ) {
                                        listOf(
                                            "每15分" to "*/15 * * * *",
                                            "每30分" to "*/30 * * * *",
                                            "每小时" to "0 * * * *",
                                            "每天8点" to "0 8 * * *",
                                            "工作日9点" to "0 9 * * 1-5",
                                        ).forEach { (label, expr) ->
                                            OutlinedButton(onClick = { schedCron = expr }) {
                                                Text(label)
                                            }
                                        }
                                    }
                                    if (cronPreview.isFailure) {
                                        Text(
                                            text = cronPreview.exceptionOrNull()?.message ?: "Cron 表达式无效",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    } else {
                                        val nextMs = remember(schedCron) {
                                            cronPreview.getOrNull()?.nextTriggerAfter(System.currentTimeMillis())
                                        }
                                        if (nextMs != null) {
                                            val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm (EEE)", Locale.getDefault()) }
                                            Text(
                                                text = "预计下次触发：${fmt.format(Date(nextMs))}",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("开启定时自动停止", style = MaterialTheme.typography.bodyMedium)
                                        Switch(checked = schedStopEnabled, onCheckedChange = { schedStopEnabled = it })
                                    }
                                    if (schedStopEnabled) {
                                        OutlinedTextField(
                                            value = schedStopCron,
                                            onValueChange = { schedStopCron = it },
                                            label = { Text("停止 Cron 表达式（分 时 日 月 周）") },
                                            placeholder = { Text("0 22 * * *") },
                                            singleLine = true,
                                            isError = stopCronPreview.isFailure,
                                            textStyle = TextStyle(fontFamily = MonoFontFamily),
                                            modifier = Modifier.fillMaxWidth(),
                                        )
                                        if (stopCronPreview.isFailure) {
                                            Text(
                                                text = stopCronPreview.exceptionOrNull()?.message ?: "停止 Cron 表达式无效",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.error,
                                            )
                                        } else {
                                            val nextStopMs = remember(schedStopCron) {
                                                stopCronPreview.getOrNull()?.nextTriggerAfter(System.currentTimeMillis())
                                            }
                                            if (nextStopMs != null) {
                                                val fmt = remember { SimpleDateFormat("yyyy-MM-dd HH:mm (EEE)", Locale.getDefault()) }
                                                Text(
                                                    text = "预计下次停止：${fmt.format(Date(nextStopMs))}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    color = MaterialTheme.colorScheme.secondary,
                                                )
                                            }
                                        }
                                    }
                                    OutlinedTextField(
                                        value = schedMaxDurationText,
                                        onValueChange = { input -> schedMaxDurationText = input.filter { it.isDigit() }.take(4) },
                                        label = { Text("单次最长运行时长（分钟，留空或 0 不限）") },
                                        placeholder = { Text("例如 60") },
                                        singleLine = true,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text("并发冲突策略（显示器忙或脚本已在运行）", style = MaterialTheme.typography.bodySmall)
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            ScheduleConflictPolicy.entries.forEach { policy ->
                                                FilterChip(
                                                    selected = schedConflictPolicy == policy,
                                                    onClick = { schedConflictPolicy = policy },
                                                    label = { Text(policy.label) },
                                                )
                                            }
                                        }
                                        if ((uiState.schedule?.queuedAtMs ?: 0L) > 0L) {
                                            Text(
                                                text = "当前有排队中的定时触发，等待目标空闲后自动执行",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.primary,
                                            )
                                        }
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("循环重复执行", style = MaterialTheme.typography.bodyMedium)
                                        Switch(checked = schedRepeat, onCheckedChange = { schedRepeat = it })
                                    }
                                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                    Text(
                                        text = "事件触发自启动开关",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Text(
                                        text = "无需依赖定时点，满足下方任一系统事件时即可自动启动本脚本。",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("连接 WiFi 时自动启动", style = MaterialTheme.typography.bodyMedium)
                                        Switch(checked = schedTriggerWifi, onCheckedChange = { schedTriggerWifi = it })
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("连接蓝牙设备时自动启动", style = MaterialTheme.typography.bodyMedium)
                                        Switch(checked = schedTriggerBluetooth, onCheckedChange = { schedTriggerBluetooth = it })
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("开始充电时自动启动", style = MaterialTheme.typography.bodyMedium)
                                        Switch(checked = schedTriggerPower, onCheckedChange = { schedTriggerPower = it })
                                    }
                                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                                    Text(
                                        text = "执行条件、失败重试与结果通知",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("仅在充电时允许定时触发", style = MaterialTheme.typography.bodyMedium)
                                        Switch(checked = schedRequireCharging, onCheckedChange = { schedRequireCharging = it })
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("仅在连接 Wi-Fi 时允许定时触发", style = MaterialTheme.typography.bodyMedium)
                                        Switch(checked = schedRequireWifi, onCheckedChange = { schedRequireWifi = it })
                                    }
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text("定时执行结果系统通知", style = MaterialTheme.typography.bodyMedium)
                                        Switch(checked = schedNotifyOnResult, onCheckedChange = { schedNotifyOnResult = it })
                                    }
                                    Text(
                                        text = "启动失败自动重试次数",
                                        style = MaterialTheme.typography.bodyMedium,
                                    )
                                    FlowRow(
                                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                                        verticalArrangement = Arrangement.spacedBy(4.dp),
                                    ) {
                                        listOf(0, 1, 2, 3, 5).forEach { count ->
                                            FilterChip(
                                                selected = schedMaxRetryCount == count,
                                                onClick = { schedMaxRetryCount = count },
                                                label = { Text(if (count == 0) "不重试" else "${count}次") },
                                            )
                                        }
                                    }
                                    if (schedMaxRetryCount > 0) {
                                        Text(
                                            text = "自动重试间隔",
                                            style = MaterialTheme.typography.bodyMedium,
                                        )
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp),
                                        ) {
                                            listOf(30 to "30秒", 60 to "1分钟", 180 to "3分钟", 300 to "5分钟").forEach { (sec, label) ->
                                                FilterChip(
                                                    selected = schedRetryDelaySeconds == sec,
                                                    onClick = { schedRetryDelaySeconds = sec },
                                                    label = { Text(label) },
                                                )
                                            }
                                        }
                                    }
                                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        Button(
                                            enabled = (!schedEnabled || cronPreview.isSuccess) && (!schedStopEnabled || stopCronPreview.isSuccess),
                                            onClick = {
                                                viewModel.saveCronSchedule(
                                                    enabled = schedEnabled,
                                                    cronExpression = schedCron,
                                                    repeat = schedRepeat,
                                                    stopEnabled = schedStopEnabled,
                                                    stopCronExpression = schedStopCron,
                                                    maxDurationMinutes = schedMaxDurationText.toIntOrNull() ?: 0,
                                                    conflictPolicy = schedConflictPolicy,
                                                    triggerOnWifiConnected = schedTriggerWifi,
                                                    triggerOnBluetoothConnected = schedTriggerBluetooth,
                                                    triggerOnPowerConnected = schedTriggerPower,
                                                    requireCharging = schedRequireCharging,
                                                    requireWifi = schedRequireWifi,
                                                    maxRetryCount = schedMaxRetryCount,
                                                    retryDelaySeconds = schedRetryDelaySeconds,
                                                    notifyOnResult = schedNotifyOnResult,
                                                )
                                            },
                                        ) {
                                            Text("保存定时与自启动")
                                        }
                                        if (uiState.schedule != null) {
                                            OutlinedButton(onClick = viewModel::removeSchedule) {
                                                Text("清除")
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        item(key = "schedule_spacer") {
                            Spacer(Modifier.height(24.dp))
                        }
                    }
                }

                ScriptDetailTab.TEMPLATES -> {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .weight(1f),
                    ) {
                        item(key = "templates_header") {
                            Section("${stringResource(R.string.script_detail_templates)} (${uiState.templateSummaries.size})") {
                                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = "目录：${script.dir.absolutePath}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(
                                            onClick = {
                                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                                cm?.setPrimaryClip(ClipData.newPlainText("Script Dir", script.dir.absolutePath))
                                                Toast.makeText(context, "已复制脚本截图目录路径", Toast.LENGTH_SHORT).show()
                                            },
                                        ) { Text("复制路径") }
                                    }
                                    if (uiState.orphanTemplates.isNotEmpty() || uiState.staleTemplateEntries.isNotEmpty()) {
                                        val orphanBytes = uiState.orphanTemplates.sumOf { it.sizeBytes }
                                        val orphanKb = (orphanBytes / 1024L).coerceAtLeast(if (orphanBytes > 0) 1L else 0L)
                                        Row(
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f))
                                                .padding(horizontal = 10.dp, vertical = 6.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                        ) {
                                            Text(
                                                text = "发现 ${uiState.orphanTemplates.size} 个未引用孤儿图（${orphanKb} KB）、${uiState.staleTemplateEntries.size} 条失效登记",
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                                modifier = Modifier.weight(1f),
                                            )
                                            TextButton(onClick = viewModel::cleanupOrphanTemplates) {
                                                Text("一键清理")
                                            }
                                        }
                                    }
                                    if (uiState.templateSummaries.isEmpty()) {
                                        Text(
                                            text = stringResource(R.string.script_detail_no_templates),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                            }
                        }

                        // 原生虚拟化逐项渲染模板图片，几十/上百张模板图下滑零卡顿
                        items(
                            items = uiState.templateSummaries,
                            key = { it.relativePath },
                        ) { summary ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 16.dp, vertical = 4.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { previewImageFile = summary.file }
                                    .padding(vertical = 4.dp, horizontal = 2.dp),
                            ) {
                                AsyncImage(
                                    model = summary.file,
                                    contentDescription = summary.file.name,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(56.dp)
                                        .clip(RoundedCornerShape(6.dp))
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                )
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = summary.relativePath,
                                        style = MaterialTheme.typography.bodyMedium,
                                        fontFamily = MonoFontFamily,
                                    )
                                    Text(
                                        text = "${summary.sizeKb} KB · 点击大图预览",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                                IconButton(
                                    onClick = { shareImageFile(context, summary.file) },
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Share,
                                        contentDescription = "分享图片",
                                    )
                                }
                                IconButton(
                                    onClick = { viewModel.deleteTemplateImage(summary.file) },
                                ) {
                                    Icon(
                                        imageVector = Icons.Default.Delete,
                                        contentDescription = "删除图片",
                                    )
                                }
                            }
                        }

                        item(key = "templates_spacer") {
                            Spacer(Modifier.height(24.dp))
                        }
                    }
                }
            }
        }
    }

    if (showAddVarDialog) {
        VariableRuleEditorDialog(
            title = "新增变量规则",
            initial = ScriptVariable(
                name = "param_${varDrafts.size + 1}",
                type = VarRuleType.NUMBER,
                value = "100",
                min = 0.0,
                max = 10000.0,
                step = 10.0,
                hasRuleComment = true,
            ),
            isNew = true,
            onDismiss = { showAddVarDialog = false },
            onConfirm = { newVar ->
                val err = ScriptVariableRule.validate(newVar)
                if (err != null) {
                    Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                } else {
                    val existingIdx = varDrafts.indexOfFirst { it.name == newVar.name }
                    if (existingIdx >= 0) varDrafts[existingIdx] = newVar else varDrafts.add(newVar)
                    showAddVarDialog = false
                }
            },
        )
    }

    val editIdx = editingRuleIndex
    if (editIdx != null && editIdx in varDrafts.indices) {
        VariableRuleEditorDialog(
            title = "修改变量规则：${varDrafts[editIdx].name}",
            initial = varDrafts[editIdx],
            isNew = false,
            onDismiss = { editingRuleIndex = null },
            onConfirm = { updated ->
                val err = ScriptVariableRule.validate(updated)
                if (err != null) {
                    Toast.makeText(context, err, Toast.LENGTH_SHORT).show()
                } else {
                    varDrafts[editIdx] = updated.copy(hasRuleComment = true)
                    editingRuleIndex = null
                }
            },
        )
    }

    val pendingDeleteVar = deletingVariable
    if (pendingDeleteVar != null) {
        val displayTitle = if (pendingDeleteVar.label.isNotBlank()) {
            "${pendingDeleteVar.label} (${pendingDeleteVar.name})"
        } else {
            pendingDeleteVar.name
        }
        AlertDialog(
            onDismissRequest = { deletingVariable = null },
            title = { Text("删除变量") },
            text = { Text("确定要删除变量「$displayTitle」吗？将同步从 main.lua 中移除对应的变量声明与规则注释。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        deletingVariable = null
                        varDrafts.removeAll { it.name == pendingDeleteVar.name }
                        if (uiState.variables.any { it.name == pendingDeleteVar.name }) {
                            viewModel.deleteVariable(pendingDeleteVar.name)
                        } else {
                            Toast.makeText(context, "已移除未保存的变量「${pendingDeleteVar.name}」", Toast.LENGTH_SHORT).show()
                        }
                    }
                ) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { deletingVariable = null }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    if (showClearLogsConfirm) {
        AlertDialog(
            onDismissRequest = { showClearLogsConfirm = false },
            title = { Text("清空运行日志") },
            text = { Text("确定要永久清空该脚本已保存的本地运行日志吗？清空后无法恢复。") },
            confirmButton = {
                TextButton(
                    onClick = {
                        showClearLogsConfirm = false
                        viewModel.clearLogs()
                    },
                ) { Text("确定清空", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = {
                TextButton(onClick = { showClearLogsConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }

    val currentPreviewFile = previewImageFile
    if (currentPreviewFile != null) {
        ImagePreviewDialog(
            file = currentPreviewFile,
            onDismiss = { previewImageFile = null },
            onShare = { shareImageFile(context, currentPreviewFile) },
            onCopyPath = {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("Image Path", currentPreviewFile.absolutePath))
                Toast.makeText(context, "已复制图片完整路径", Toast.LENGTH_SHORT).show()
            },
        )
    }

    if (showTargetPicker) {
        TargetPicker(
            displays = uiState.virtualDisplays,
            newDisplayConfig = viewModel.newDisplayConfig,
            onPick = {
                showTargetPicker = false
                viewModel.run(it)
            },
            onDismiss = { showTargetPicker = false },
        )
    }

    if (showDeleteConfirm) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            title = { Text(stringResource(R.string.script_detail_delete)) },
            text = { Text(stringResource(R.string.scripts_delete_confirm_message, script?.name.orEmpty())) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showDeleteConfirm = false
                        if (viewModel.delete()) onNavigateBack()
                    }
                ) { Text(stringResource(R.string.script_detail_delete)) }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text(stringResource(R.string.common_cancel))
                }
            },
        )
    }
}

@Composable
private fun VariableRuleCard(
    variable: ScriptVariable,
    onValueChange: (String) -> Unit,
    onEditRule: () -> Unit,
    onDelete: () -> Unit,
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (variable.label.isNotBlank()) "${variable.label} (${variable.name})" else variable.name,
                        style = MaterialTheme.typography.titleSmall,
                    )
                    val ruleSummary = buildString {
                        append(variable.type.displayName)
                        if (variable.type == VarRuleType.NUMBER && (variable.min != null || variable.max != null)) {
                            append(" · 范围: ")
                            append(variable.min?.let(ScriptVariableRule::formatNumber) ?: "-∞")
                            append("~")
                            append(variable.max?.let(ScriptVariableRule::formatNumber) ?: "+∞")
                        }
                        if (variable.type == VarRuleType.NUMBER && variable.step != null) {
                            append(" · 步长: ").append(ScriptVariableRule.formatNumber(variable.step))
                        }
                    }
                    Text(
                        text = ruleSummary,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = onEditRule) {
                        Icon(Icons.Default.Edit, contentDescription = "修改规则")
                    }
                    IconButton(onClick = onDelete) {
                        Icon(
                            Icons.Default.Delete,
                            contentDescription = "删除变量",
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }

            when (variable.type) {
                VarRuleType.BOOLEAN -> {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Text(if (variable.value == "true") "已开启 (true)" else "已关闭 (false)")
                        Switch(
                            checked = variable.value == "true",
                            onCheckedChange = { onValueChange(if (it) "true" else "false") },
                        )
                    }
                }
                VarRuleType.NUMBER -> {
                    val step = variable.step ?: 1.0
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedButton(
                            onClick = {
                                val cur = variable.value.toDoubleOrNull() ?: 0.0
                                val next = (cur - step).let { v -> variable.min?.let { maxOf(v, it) } ?: v }
                                onValueChange(ScriptVariableRule.formatNumber(next))
                            }
                        ) { Text("-") }
                        OutlinedTextField(
                            value = variable.value,
                            onValueChange = onValueChange,
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedButton(
                            onClick = {
                                val cur = variable.value.toDoubleOrNull() ?: 0.0
                                val next = (cur + step).let { v -> variable.max?.let { minOf(v, it) } ?: v }
                                onValueChange(ScriptVariableRule.formatNumber(next))
                            }
                        ) { Text("+") }
                    }
                }
                VarRuleType.SELECT -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        variable.options.forEach { opt ->
                            if (opt == variable.value) {
                                Button(onClick = { onValueChange(opt) }) { Text(opt) }
                            } else {
                                OutlinedButton(onClick = { onValueChange(opt) }) { Text(opt) }
                            }
                        }
                    }
                }
                VarRuleType.STRING -> {
                    OutlinedTextField(
                        value = variable.value,
                        onValueChange = onValueChange,
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun VariableRuleEditorDialog(
    title: String,
    initial: ScriptVariable,
    isNew: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (ScriptVariable) -> Unit,
) {
    var name by remember { mutableStateOf(initial.name) }
    var label by remember { mutableStateOf(initial.label) }
    var type by remember { mutableStateOf(initial.type) }
    var value by remember { mutableStateOf(initial.value) }
    var minText by remember { mutableStateOf(initial.min?.let(ScriptVariableRule::formatNumber).orEmpty()) }
    var maxText by remember { mutableStateOf(initial.max?.let(ScriptVariableRule::formatNumber).orEmpty()) }
    var stepText by remember { mutableStateOf(initial.step?.let(ScriptVariableRule::formatNumber).orEmpty()) }
    var optionsText by remember { mutableStateOf(initial.options.joinToString(",")) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (isNew) {
                    OutlinedTextField(
                        value = name,
                        onValueChange = { name = it.trim() },
                        label = { Text("变量名 (如 move_time)") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                OutlinedTextField(
                    value = label,
                    onValueChange = { label = it },
                    label = { Text("显示名称 (可选)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    VarRuleType.entries.forEach { t ->
                        if (t == type) {
                            Button(onClick = { type = t }) { Text(t.displayName) }
                        } else {
                            OutlinedButton(onClick = {
                                type = t
                                if (t == VarRuleType.BOOLEAN && value != "true" && value != "false") {
                                    value = "true"
                                }
                            }) { Text(t.displayName) }
                        }
                    }
                }
                OutlinedTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = { Text("当前值") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                if (type == VarRuleType.NUMBER) {
                    HorizontalDivider()
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        OutlinedTextField(
                            value = minText,
                            onValueChange = { minText = it },
                            label = { Text("最小值") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = maxText,
                            onValueChange = { maxText = it },
                            label = { Text("最大值") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = stepText,
                            onValueChange = { stepText = it },
                            label = { Text("步长") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                    }
                } else if (type == VarRuleType.SELECT) {
                    OutlinedTextField(
                        value = optionsText,
                        onValueChange = { optionsText = it },
                        label = { Text("可选项（英文逗号分隔，如 auto,red,black）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val opts = optionsText.split(",").map { it.trim() }.filter { it.isNotEmpty() }
                    onConfirm(
                        ScriptVariable(
                            name = name.trim(),
                            type = type,
                            value = value.trim(),
                            label = label.trim(),
                            min = minText.toDoubleOrNull(),
                            max = maxText.toDoubleOrNull(),
                            step = stepText.toDoubleOrNull(),
                            options = opts,
                            hasRuleComment = true,
                        )
                    )
                }
            ) { Text("确定") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}

@Composable
private fun statusText(uiState: ScriptDetailUiState): String {
    val failure = uiState.session.startFailure
    if (failure != null && !uiState.session.isRunning) return stringResource(R.string.scripts_status_error, failure)
    val target = uiState.session.displayId?.let {
        if (it == 0) stringResource(R.string.script_target_physical)
        else stringResource(R.string.script_target_virtual, it)
    }.orEmpty()
    return when (val state = uiState.session.runState) {
        is EngineRunState.Idle -> stringResource(R.string.scripts_status_idle)
        is EngineRunState.Starting -> stringResource(R.string.scripts_status_starting, target)
        is EngineRunState.Running -> stringResource(R.string.scripts_status_running, target)
        is EngineRunState.Finished -> stringResource(R.string.scripts_status_finished, target)
        is EngineRunState.Stopped -> stringResource(R.string.scripts_status_stopped, target)
        is EngineRunState.Error -> stringResource(R.string.scripts_status_error, state.message)
    }
}


@Composable
private fun LuaErrorDiagnosticCard(
    rawError: String,
    onCopy: () -> Unit,
) {
    val diag = remember(rawError) { LuaErrorFormatter.parse(rawError) }
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = diag.locationLabel?.let { "异常定位：$it" } ?: "脚本运行异常",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.error,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = onCopy) {
                    Text("复制报错")
                }
            }

            if (!diag.functionName.isNullOrBlank()) {
                Text(
                    text = diag.functionName!!,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Text(
                text = diag.reason,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onErrorContainer,
            )

            if (diag.contextLines.isNotEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            color = MaterialTheme.colorScheme.surface.copy(alpha = 0.9f),
                            shape = RoundedCornerShape(8.dp),
                        )
                        .horizontalScroll(rememberScrollState())
                        .padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    val width = diag.contextLines.maxOf { it.lineNumber }.toString().length.coerceAtLeast(3)
                    diag.contextLines.forEach { item ->
                        val prefix = if (item.isErrorLine) ">>" else "  "
                        val lineStr = "$prefix${item.lineNumber.toString().padStart(width, ' ')} | ${item.text}"
                        Text(
                            text = lineStr,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            fontWeight = if (item.isErrorLine) FontWeight.Bold else FontWeight.Normal,
                            color = if (item.isErrorLine) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                            modifier = if (item.isErrorLine) {
                                Modifier
                                    .fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f))
                            } else {
                                Modifier
                            },
                        )
                    }
                }
            }

            if (diag.stackFrames.isNotEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "调用栈",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    diag.stackFrames.forEachIndexed { idx, frame ->
                        Text(
                            text = "#${idx + 1} $frame",
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun shareImageFile(context: Context, file: File) {
    if (!file.exists()) {
        Toast.makeText(context, "图片文件不存在或已被移除", Toast.LENGTH_SHORT).show()
        return
    }
    runCatching {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", file)
        val mime = when (file.extension.lowercase(Locale.ROOT)) {
            "jpg", "jpeg" -> "image/jpeg"
            "webp" -> "image/webp"
            else -> "image/png"
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mime
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, file.name)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        context.startActivity(Intent.createChooser(intent, "分享脚本截图"))
    }.onFailure { err ->
        Toast.makeText(context, "分享图片失败：${err.message ?: "未知错误"}", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun ImagePreviewDialog(
    file: File,
    onDismiss: () -> Unit,
    onShare: () -> Unit,
    onCopyPath: () -> Unit,
) {
    val sizeKb = (file.length() / 1024L).coerceAtLeast(1L)
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth(0.94f)
                .padding(vertical = 24.dp),
            shape = RoundedCornerShape(16.dp),
            tonalElevation = 6.dp,
        ) {
            Column(
                modifier = Modifier.padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = file.name,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Default.Close, contentDescription = "关闭")
                    }
                }
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 200.dp, max = 420.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(MaterialTheme.colorScheme.surfaceVariant),
                    contentAlignment = Alignment.Center,
                ) {
                    AsyncImage(
                        model = file,
                        contentDescription = file.name,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                Text(
                    text = "路径：${file.absolutePath}",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "大小：${sizeKb} KB",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = onCopyPath,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("复制路径")
                    }
                    Button(
                        onClick = onShare,
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("分享图片")
                    }
                }
            }
        }
    }
}
