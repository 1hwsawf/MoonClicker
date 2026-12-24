package com.xaxaxax.moonclicker.ui.developer

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.shizuku.ShizukuConnectionStatus
import com.xaxaxax.moonclicker.ui.component.Section
import com.xaxaxax.moonclicker.ui.component.ToggleSettingItem
import com.xaxaxax.moonclicker.ui.setting.SettingsUiState
import com.xaxaxax.moonclicker.ui.setting.SettingsViewModel
import com.xaxaxax.moonclicker.workbench.QrCodeEncoder

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DeveloperOptionsScreen(
    onNavigateBack: () -> Unit,
    viewModel: SettingsViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsState()
    // 重啟會連帶銷毀虛擬顯示，值得先問一句。
    var confirmRestart by remember { mutableStateOf(false) }

    if (confirmRestart) {
        RestartUserServiceDialog(
            onConfirm = {
                confirmRestart = false
                viewModel.restartUserService()
            },
            onDismiss = { confirmRestart = false },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.developer_options_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
            )
        }
    ) { innerPadding ->
        LazyColumn(modifier = Modifier.padding(innerPadding).fillMaxWidth()) {
            item {
                Section(name = stringResource(R.string.settings_workbench)) {
                    ToggleSettingItem(
                        name = stringResource(R.string.settings_workbench),
                        description = stringResource(R.string.settings_workbench_note),
                        checked = uiState.workbenchEnabled,
                        onCheckedChange = viewModel::setWorkbenchEnabled,
                    )
                    if (uiState.workbenchEnabled) {
                        WorkbenchAddressInfo(
                            address = uiState.workbenchAddress,
                            httpsAddress = uiState.workbenchHttpsAddress,
                            tlsFingerprint = uiState.workbenchTlsFingerprint,
                        )
                        WorkbenchPairingModeSection(
                            uiState = uiState,
                            onStartPairingMode = viewModel::startPairingMode,
                            onStopPairingMode = viewModel::stopPairingMode,
                            onSetBruteForceProtection = viewModel::setBruteForceProtectionEnabled,
                        )
                    }
                    // 配對憑證是持久資料，跟 server 現在有沒有在跑無關；關掉 Workbench 使用者
                    // 還是要能看到、能清除已配對過的裝置。
                    HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
                    WorkbenchTokensRow(
                        authorizedTokensCount = uiState.authorizedTokensCount,
                        onRevokeAllTokens = viewModel::revokeAllTokens,
                    )
                }
            }

            item {
                Section(name = stringResource(R.string.developer_options_displays)) {
                    ToggleSettingItem(
                        name = stringResource(R.string.developer_options_show_external_displays),
                        description = stringResource(R.string.developer_options_show_external_displays_note),
                        checked = uiState.showExternalDisplays,
                        onCheckedChange = viewModel::setShowExternalDisplays,
                    )
                }
            }

            item {
                Section(name = stringResource(R.string.developer_options_user_service)) {
                    UserServiceRow(
                        uiState = uiState,
                        onRequestRestart = { confirmRestart = true },
                    )
                }
            }

            item {
                Button(
                    onClick = {
                        viewModel.disableDeveloperOptions()
                        onNavigateBack()
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                ) {
                    Text(stringResource(R.string.developer_options_disable))
                }
            }
        }
    }
}

@Composable
private fun WorkbenchAddressInfo(
    address: String?,
    httpsAddress: String?,
    tlsFingerprint: String?,
) {
    val context = LocalContext.current
    fun copyText(label: String, value: String, toast: String) {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(context, toast, Toast.LENGTH_SHORT).show()
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        if (address != null) {
            val httpMcpUrl = "http://$address/mcp"
            Text(
                text = stringResource(R.string.settings_workbench_address, address),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = "MCP (HTTP)：$httpMcpUrl",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.primary,
            )
            if (httpsAddress != null) {
                val httpsMcpUrl = "https://$httpsAddress/mcp"
                Text(
                    text = "MCP (HTTPS)：$httpsMcpUrl",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = "Web 调试面板：http://$address/web",
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                TextButton(onClick = { copyText("MoonClicker MCP HTTP", httpMcpUrl, "已复制 HTTP MCP 地址") }) {
                    Text("复制 HTTP MCP")
                }
                if (httpsAddress != null) {
                    val httpsMcpUrl = "https://$httpsAddress/mcp"
                    TextButton(onClick = { copyText("MoonClicker MCP HTTPS", httpsMcpUrl, "已复制 HTTPS MCP 地址") }) {
                        Text("复制 HTTPS MCP")
                    }
                }
            }
            if (httpsAddress != null && !tlsFingerprint.isNullOrBlank()) {
                val certUrl = "http://$address/tls/cert"
                Text(
                    text = "自签名 TLS 证书下载：$certUrl",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Text(
                    text = "SHA-256 指纹：$tlsFingerprint",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        } else {
            Text(
                text = stringResource(R.string.settings_workbench_pending),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** PIN 配對需要 server 在跑才有意義，只在 Workbench 開啟時顯示。 */
@Composable
private fun WorkbenchPairingModeSection(
    uiState: SettingsUiState,
    onStartPairingMode: () -> Unit,
    onStopPairingMode: () -> Unit,
    onSetBruteForceProtection: (Boolean) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 8.dp),
    ) {
        HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(text = stringResource(R.string.settings_pairing_title), style = MaterialTheme.typography.titleMedium)
                Text(
                    text = if (uiState.isPairingActive) stringResource(R.string.settings_pairing_desc_active) else stringResource(R.string.settings_pairing_desc_inactive),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (uiState.isPairingActive) {
                OutlinedButton(onClick = onStopPairingMode) {
                    Text(stringResource(R.string.settings_pairing_action_stop))
                }
            } else {
                Button(onClick = onStartPairingMode) {
                    Text(stringResource(R.string.settings_pairing_action_start))
                }
            }
        }

        if (uiState.isPairingActive && uiState.pairingPin != null) {
            val context = LocalContext.current
            ElevatedCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    val pairingUrl = uiState.pairingUrl
                    if (pairingUrl != null) {
                        Text(
                            text = "扫码打开 Web 调试面板（一次性令牌，5 分钟有效）",
                            style = MaterialTheme.typography.labelMedium,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        WorkbenchPairingQrCode(content = pairingUrl)
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = pairingUrl,
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        TextButton(
                            onClick = {
                                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("MoonClicker Web Panel", pairingUrl))
                                Toast.makeText(context, "已复制扫码配对链接", Toast.LENGTH_SHORT).show()
                            },
                        ) {
                            Text("复制一次性配对链接")
                        }
                        HorizontalDivider(modifier = Modifier.padding(vertical = 6.dp))
                    }
                    Text(text = stringResource(R.string.settings_pairing_pin_prompt), style = MaterialTheme.typography.labelMedium)
                    Text(
                        text = uiState.pairingPin,
                        style = MaterialTheme.typography.displayMedium,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(vertical = 4.dp),
                    )
                }
            }
        }

        ToggleSettingItem(
            name = stringResource(R.string.settings_pairing_brute_force_title),
            description = stringResource(R.string.settings_pairing_brute_force_desc),
            checked = uiState.bruteForceProtectionEnabled,
            onCheckedChange = onSetBruteForceProtection,
        )
    }
}

/** 已配對憑證是持久資料，跟 Workbench 現在有沒有開都無關，所以獨立於上面那塊，隨時都顯示。 */
@Composable
private fun WorkbenchTokensRow(
    authorizedTokensCount: Int,
    onRevokeAllTokens: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.settings_pairing_tokens_count, authorizedTokensCount),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        TextButton(
            onClick = onRevokeAllTokens,
            enabled = authorizedTokensCount > 0,
        ) {
            Text(stringResource(R.string.settings_pairing_revoke_tokens))
        }
    }
}

@Composable
private fun UserServiceRow(
    uiState: SettingsUiState,
    onRequestRestart: () -> Unit,
) {
    val statusText = stringResource(
        when (uiState.shizukuStatus) {
            ShizukuConnectionStatus.CONNECTED -> R.string.shizuku_status_connected
            ShizukuConnectionStatus.CONNECTING -> R.string.shizuku_status_connecting
            else -> R.string.shizuku_status_disconnected
        }
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = statusText, style = MaterialTheme.typography.bodyLarge)
            OutlinedButton(
                onClick = onRequestRestart,
                enabled = uiState.canStopUserService,
            ) {
                Text(stringResource(R.string.settings_user_service_restart))
            }
        }
        Text(
            text = stringResource(
                if (uiState.isScriptRunning) R.string.settings_user_service_script_running
                else R.string.developer_options_user_service_note
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun RestartUserServiceDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.settings_user_service_restart_title)) },
        text = { Text(stringResource(R.string.settings_user_service_restart_message)) },
        confirmButton = {
            TextButton(onClick = onConfirm) {
                Text(stringResource(R.string.settings_user_service_confirm))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.settings_user_service_cancel))
            }
        },
    )
}

@Composable
private fun WorkbenchPairingQrCode(content: String, modifier: Modifier = Modifier) {
    val matrix = remember(content) { runCatching { QrCodeEncoder.encode(content) }.getOrNull() }
    if (matrix == null) return
    Box(
        modifier = modifier
            .size(196.dp)
            .background(Color.White)
            .padding(8.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(180.dp)) {
            val quietZone = 2
            val totalModules = matrix.size + quietZone * 2
            val cellSize = size.minDimension / totalModules.toFloat()
            for (y in 0 until matrix.size) {
                for (x in 0 until matrix.size) {
                    if (matrix[x, y]) {
                        drawRect(
                            color = Color.Black,
                            topLeft = Offset((x + quietZone) * cellSize, (y + quietZone) * cellSize),
                            size = Size(cellSize + 0.5f, cellSize + 0.5f),
                        )
                    }
                }
            }
        }
    }
}
