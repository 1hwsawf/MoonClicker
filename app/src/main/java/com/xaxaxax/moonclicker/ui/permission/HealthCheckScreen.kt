package com.xaxaxax.moonclicker.ui.permission

import android.Manifest
import android.os.Build
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.xaxaxax.moonclicker.permission.HealthCheckItem
import com.xaxaxax.moonclicker.permission.HealthFixAction
import com.xaxaxax.moonclicker.permission.HealthStatus
import com.xaxaxax.moonclicker.ui.component.ShizukuSetupDialog
import com.xaxaxax.moonclicker.ui.component.WirelessAdbSetupDialog
import com.xaxaxax.moonclicker.ui.theme.SuccessColor

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HealthCheckScreen(
    onNavigateBack: () -> Unit,
    viewModel: HealthCheckViewModel = hiltViewModel(),
) {
    val report by viewModel.report.collectAsState()
    val isChecking by viewModel.isChecking.collectAsState()
    val message by viewModel.message.collectAsState()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var showShizukuDialog by remember { mutableStateOf(false) }
    var showWirelessAdbDialog by remember { mutableStateOf(false) }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        viewModel.refresh()
        if (!granted) {
            // 若系统不再弹窗（永久拒绝），自动降级打开系统通知设置页
            viewModel.executeFix(HealthFixAction.OPEN_NOTIFICATION_SETTINGS)
        }
    }

    fun triggerFixAction(action: HealthFixAction) {
        when (action) {
            HealthFixAction.OPEN_SHIZUKU_GUIDE -> showShizukuDialog = true
            HealthFixAction.OPEN_WIRELESS_ADB_GUIDE -> showWirelessAdbDialog = true
            HealthFixAction.OPEN_NOTIFICATION_SETTINGS -> {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    viewModel.executeFix(action)
                }
            }
            else -> viewModel.executeFix(action)
        }
    }

    // 待获取的权限列表：优先必需项，再引导保活/通知等可选项
    val pendingItems = remember(report.items) {
        report.items
            .filter { it.status != HealthStatus.OK && it.fixAction != null }
            .sortedByDescending { it.required }
    }
    val nextPendingItem = pendingItems.firstOrNull()

    // 从系统设置页返回时自动刷新权限状态，立即体现已授权结果
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
        viewModel.consumeMessage()
    }

    if (showShizukuDialog) {
        ShizukuSetupDialog(onDismiss = {
            showShizukuDialog = false
            viewModel.refresh()
        })
    }

    if (showWirelessAdbDialog) {
        WirelessAdbSetupDialog(onDismiss = {
            showWirelessAdbDialog = false
            viewModel.refresh()
        })
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("一键权限获取与保活引导") },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = {
                    IconButton(onClick = { viewModel.refresh() }, enabled = !isChecking) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新权限状态")
                    }
                },
            )
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Spacer(modifier = Modifier.height(4.dp))
                ElevatedCard(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.elevatedCardColors(
                        containerColor = if (report.readyForBackgroundRun) {
                            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                        } else {
                            MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f)
                        },
                    ),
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
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.weight(1f),
                            ) {
                                Icon(
                                    imageVector = Icons.Default.Shield,
                                    contentDescription = null,
                                    tint = if (report.readyForBackgroundRun) SuccessColor else MaterialTheme.colorScheme.error,
                                    modifier = Modifier.size(28.dp),
                                )
                                Spacer(modifier = Modifier.width(10.dp))
                                Column {
                                    Text(
                                        text = if (pendingItems.isEmpty()) "所有权限已就绪" else if (report.readyForBackgroundRun) "后台保活就绪" else "存在待授权项",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                    Text(
                                        text = report.summaryText,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = "${report.scorePercent}%",
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (report.readyForBackgroundRun) SuccessColor else MaterialTheme.colorScheme.error,
                            )
                        }

                        LinearProgressIndicator(
                            progress = { report.scorePercent / 100f },
                            modifier = Modifier.fillMaxWidth(),
                        )

                        Button(
                            onClick = {
                                val nextAction = nextPendingItem?.fixAction
                                if (nextAction != null) {
                                    Toast.makeText(
                                        context,
                                        "正在获取：${nextPendingItem.title}",
                                        Toast.LENGTH_SHORT,
                                    ).show()
                                    triggerFixAction(nextAction)
                                } else {
                                    viewModel.refresh()
                                    Toast.makeText(context, "所有权限已全部就绪", Toast.LENGTH_SHORT).show()
                                }
                            },
                            enabled = !isChecking,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                when {
                                    isChecking -> "正在检测权限状态..."
                                    nextPendingItem != null -> "一键获取权限（待获取 ${pendingItems.size} 项）"
                                    else -> "权限已全部就绪"
                                }
                            )
                        }
                    }
                }
            }

            item {
                Text(
                    text = "权限与保活清单",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            items(report.items, key = { it.id }) { item ->
                HealthCheckItemCard(
                    item = item,
                    onFixClick = ::triggerFixAction,
                )
            }

            item {
                ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                    Column(
                        modifier = Modifier.padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = report.oemTitle,
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = report.oemHint,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            FilledTonalButton(
                                onClick = { viewModel.executeFix(HealthFixAction.OPEN_OEM_AUTOSTART) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("自启动管理")
                            }
                            OutlinedButton(
                                onClick = { viewModel.executeFix(HealthFixAction.OPEN_APP_DETAILS) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("应用详情")
                            }
                        }
                    }
                }
                Spacer(modifier = Modifier.height(20.dp))
            }
        }
    }
}

@Composable
private fun HealthCheckItemCard(
    item: HealthCheckItem,
    onFixClick: (HealthFixAction) -> Unit,
) {
    val (icon, tint) = when (item.status) {
        HealthStatus.OK -> Icons.Default.CheckCircle to SuccessColor
        HealthStatus.WARNING -> Icons.Default.Warning to Color(0xFFE69500)
        HealthStatus.MISSING -> Icons.Default.Error to MaterialTheme.colorScheme.error
    }

    ElevatedCard(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(24.dp),
            )
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = item.title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Medium,
                    )
                    if (item.required) {
                        Text(
                            text = "必需",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = item.subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            val action = item.fixAction
            val label = item.actionLabel
            if (action != null && label != null) {
                Spacer(modifier = Modifier.width(8.dp))
                FilledTonalButton(onClick = { onFixClick(action) }) {
                    Text(label)
                }
            }
        }
    }
}
