package com.xaxaxax.moonclicker.ui.scriptdetail

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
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
import com.xaxaxax.moonclicker.engine.state.EngineRunState
import com.xaxaxax.moonclicker.script.ScheduleMode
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

/**
 * 脚本详情与编辑页：支持运行/停止、定时运行配置、可视化变量规则与参数修改、以及内嵌 Lua 源码编辑。
 */
@OptIn(ExperimentalMaterial3Api::class)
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

    // 源码编辑状态
    var isEditingSource by remember { mutableStateOf(false) }
    var sourceDraft by remember(uiState.source) { mutableStateOf(uiState.source.orEmpty()) }

    // 变量规则编辑状态
    val varDrafts = remember { mutableStateListOf<ScriptVariable>() }
    LaunchedEffect(uiState.variables) {
        varDrafts.clear()
        varDrafts.addAll(uiState.variables)
    }
    var editingRuleIndex by remember { mutableStateOf<Int?>(null) }
    var showAddVarDialog by remember { mutableStateOf(false) }
    var deletingVariable by remember { mutableStateOf<ScriptVariable?>(null) }

    // 定时任务编辑状态
    var schedEnabled by remember(uiState.schedule) { mutableStateOf(uiState.schedule?.enabled ?: false) }
    var schedMode by remember(uiState.schedule) { mutableStateOf(uiState.schedule?.mode ?: ScheduleMode.DAILY_TIME) }
    var schedHour by remember(uiState.schedule) { mutableStateOf((uiState.schedule?.hour ?: 8).toString()) }
    var schedMinute by remember(uiState.schedule) { mutableStateOf((uiState.schedule?.minute ?: 0).toString().padStart(2, '0')) }
    var schedInterval by remember(uiState.schedule) { mutableStateOf((uiState.schedule?.intervalMinutes ?: 30).toString()) }
    var schedRepeat by remember(uiState.schedule) { mutableStateOf(uiState.schedule?.repeat ?: true) }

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

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            item {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (isThisRunning) {
                        OutlinedButton(onClick = viewModel::stop) {
                            Icon(Icons.Default.Stop, contentDescription = null)
                            Text(stringResource(R.string.script_detail_stop))
                        }
                    } else {
                        val canRun = script.uniqueId != null
                        OutlinedButton(onClick = { viewModel.run() }, enabled = canRun) {
                            Icon(Icons.Default.PlayArrow, contentDescription = null)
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
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
            }

            item {
                Section(stringResource(R.string.common_status)) {
                    Text(
                        text = statusText(uiState),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }

            // 定时运行模块
            item {
                Section("定时运行") {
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
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (schedMode == ScheduleMode.DAILY_TIME) {
                                Button(onClick = { schedMode = ScheduleMode.DAILY_TIME }) { Text("每日定时") }
                                OutlinedButton(onClick = { schedMode = ScheduleMode.INTERVAL }) { Text("间隔循环") }
                            } else {
                                OutlinedButton(onClick = { schedMode = ScheduleMode.DAILY_TIME }) { Text("每日定时") }
                                Button(onClick = { schedMode = ScheduleMode.INTERVAL }) { Text("间隔循环") }
                            }
                        }
                        if (schedMode == ScheduleMode.DAILY_TIME) {
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                OutlinedTextField(
                                    value = schedHour,
                                    onValueChange = { schedHour = it.filter(Char::isDigit).take(2) },
                                    label = { Text("时 (0-23)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                                Text(":")
                                OutlinedTextField(
                                    value = schedMinute,
                                    onValueChange = { schedMinute = it.filter(Char::isDigit).take(2) },
                                    label = { Text("分 (0-59)") },
                                    singleLine = true,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        } else {
                            OutlinedTextField(
                                value = schedInterval,
                                onValueChange = { schedInterval = it.filter(Char::isDigit).take(4) },
                                label = { Text("间隔分钟 (1-1440)") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text("重复执行", style = MaterialTheme.typography.bodyMedium)
                            Switch(checked = schedRepeat, onCheckedChange = { schedRepeat = it })
                        }
                        uiState.schedule?.takeIf { it.enabled && it.nextTriggerAtMs > 0L }?.let { active ->
                            val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                            Text(
                                text = "下次触发：${fmt.format(Date(active.nextTriggerAtMs))}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(
                                onClick = {
                                    viewModel.saveSchedule(
                                        enabled = schedEnabled,
                                        mode = schedMode,
                                        hour = schedHour.toIntOrNull() ?: 8,
                                        minute = schedMinute.toIntOrNull() ?: 0,
                                        intervalMinutes = schedInterval.toIntOrNull() ?: 30,
                                        repeat = schedRepeat,
                                    )
                                }
                            ) {
                                Text("保存定时")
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

            // 可视化变量规则与参数修改模块
            item {
                Section("变量规则与参数") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text(
                            text = "自动识别脚本顶部变量与 -- @var 规则，修改后点击保存即可同步写回 main.lua。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        if (varDrafts.isEmpty()) {
                            Text(
                                text = "当前脚本尚未检测到顶层简单变量，可点击下方「新增变量规则」添加。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        } else {
                            varDrafts.forEachIndexed { idx, variable ->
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
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(onClick = { showAddVarDialog = true }) {
                                Icon(Icons.Default.Add, contentDescription = null)
                                Text("新增变量规则")
                            }
                            if (varDrafts.isNotEmpty() || uiState.variables.isNotEmpty()) {
                                Button(onClick = { viewModel.saveVariables(varDrafts.toList()) }) {
                                    Text("保存参数")
                                }
                            }
                        }
                    }
                }
            }

            if (uiState.sharedData.isNotEmpty()) {
                item {
                    Section(stringResource(R.string.script_detail_shared_data)) {
                        Column {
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

            item {
                Section(stringResource(R.string.script_detail_templates)) {
                    if (uiState.templates.isEmpty()) {
                        Text(
                            text = stringResource(R.string.script_detail_no_templates),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    } else {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            uiState.templates.forEach { file ->
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    modifier = Modifier.fillMaxWidth(),
                                ) {
                                    AsyncImage(
                                        model = file,
                                        contentDescription = file.name,
                                        modifier = Modifier.size(48.dp),
                                    )
                                    Text(
                                        text = file.toRelativeString(script.dir),
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = MonoFontFamily,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            item {
                Section(stringResource(R.string.script_detail_source)) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!isEditingSource) {
                                OutlinedButton(
                                    onClick = {
                                        sourceDraft = uiState.source.orEmpty()
                                        isEditingSource = true
                                    }
                                ) {
                                    Icon(Icons.Default.Edit, contentDescription = null)
                                    Text("编辑源码")
                                }
                            } else {
                                Button(
                                    onClick = {
                                        viewModel.saveSource(sourceDraft)
                                        isEditingSource = false
                                    }
                                ) {
                                    Text("保存源码")
                                }
                                OutlinedButton(
                                    onClick = {
                                        sourceDraft = uiState.source.orEmpty()
                                        isEditingSource = false
                                    }
                                ) {
                                    Text("取消")
                                }
                            }
                        }
                        if (isEditingSource) {
                            OutlinedTextField(
                                value = sourceDraft,
                                onValueChange = { sourceDraft = it },
                                textStyle = TextStyle(fontFamily = MonoFontFamily),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .heightIn(min = 240.dp, max = 520.dp),
                            )
                        } else {
                            Card(modifier = Modifier.fillMaxWidth()) {
                                Text(
                                    text = uiState.source
                                        ?: stringResource(R.string.script_detail_missing_source),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontFamily = MonoFontFamily,
                                    modifier = Modifier
                                        .horizontalScroll(rememberScrollState())
                                        .padding(12.dp),
                                )
                            }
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
