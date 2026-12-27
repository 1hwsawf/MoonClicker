package com.xaxaxax.moonclicker.ui.component

import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.xaxaxax.moonclicker.adb.AdbPairingResult
import com.xaxaxax.moonclicker.adb.WirelessAdbBootstrapResult
import com.xaxaxax.moonclicker.adb.WirelessAdbConnectionStatus
import com.xaxaxax.moonclicker.adb.WirelessAdbOemGuide
import com.xaxaxax.moonclicker.adb.WirelessAdbOemGuideCatalog
import com.xaxaxax.moonclicker.adb.WirelessAdbPairingCodeParser
import com.xaxaxax.moonclicker.adb.WirelessAdbPairingService
import com.xaxaxax.moonclicker.adb.WirelessAdbPairingUiState
import com.xaxaxax.moonclicker.adb.WirelessAdbStatusSnapshot
import com.xaxaxax.moonclicker.shizuku.ShizukuManager
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import jakarta.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber

@HiltViewModel
class WirelessAdbSetupViewModel @Inject constructor(
    @param:ApplicationContext private val context: Context,
    private val shizukuManager: ShizukuManager,
) : ViewModel() {

    val statusFlow: StateFlow<WirelessAdbStatusSnapshot> = shizukuManager.wirelessAdbStatusFlow
    val pairingServiceState: StateFlow<WirelessAdbPairingUiState> = WirelessAdbPairingService.liveState

    private val _busy = MutableStateFlow(false)
    val busy: StateFlow<Boolean> = _busy.asStateFlow()

    private val _feedback = MutableStateFlow<String?>(null)
    val feedback: StateFlow<String?> = _feedback.asStateFlow()

    fun startNotificationPairing() {
        val started = WirelessAdbPairingService.startPairing(context)
        _feedback.value = if (started) {
            "已开启通知栏配对监听：请打开「开发者选项 → 无线调试 → 使用配对码配对设备」，下拉通知栏输入 6 位配对码"
        } else {
            "启动通知栏配对服务失败，请检查通知权限后重试"
        }
    }

    fun stopNotificationPairing() {
        WirelessAdbPairingService.stopPairing(context)
        _feedback.value = "已停止通知栏配对监听"
    }

    fun pairManually(rawCode: String, rawPort: String) {
        val parsed = WirelessAdbPairingCodeParser.parse(rawCode)
        val explicitPort = parsed?.explicitPort
            ?: rawPort.trim().toIntOrNull()?.takeIf { it in 1..65535 }
            ?: pairingServiceState.value.pairingPort.takeIf { it in 1..65535 }
        if (parsed == null) {
            _feedback.value = "请输入 6 位数字配对码（或「配对码:端口」）"
            return
        }
        if (explicitPort == null) {
            _feedback.value = "请填写无线配对端口，或先开启通知栏监听自动发现端口"
            return
        }
        val host = pairingServiceState.value.pairingHost?.takeIf { it.isNotBlank() } ?: "127.0.0.1"
        viewModelScope.launch {
            _busy.value = true
            try {
                val res = withContext(Dispatchers.IO) {
                    shizukuManager.wirelessAdbManager.pair(
                        host = host,
                        port = explicitPort,
                        pairingCode = parsed.pairingCode,
                    )
                }
                when (res) {
                    is AdbPairingResult.Success -> {
                        shizukuManager.refreshAccess()
                        _feedback.value = "配对成功！请点击「一键免重配重连」连接无线调试服务"
                    }
                    is AdbPairingResult.Failed -> {
                        _feedback.value = "配对失败：${res.reason}"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "WirelessAdbSetupViewModel.pairManually failed")
                _feedback.value = "配对异常：${t.message ?: t.javaClass.simpleName}"
            } finally {
                _busy.value = false
            }
        }
    }

    fun reconnect(rawConnectPort: String) {
        val manualPort = rawConnectPort.trim().toIntOrNull()?.takeIf { it in 1..65535 }
        val discoveredPort = pairingServiceState.value.connectPort.takeIf { it in 1..65535 }
        val lastPort = statusFlow.value.lastPort.takeIf { it in 1..65535 }
        val port = manualPort ?: discoveredPort ?: lastPort
        if (port == null) {
            _feedback.value = "未发现无线调试端口：请开启「无线调试」后填写连接端口，或开启通知栏监听自动发现"
            return
        }
        val host = pairingServiceState.value.connectHost?.takeIf { it.isNotBlank() }
            ?: statusFlow.value.lastHost?.takeIf { it.isNotBlank() }
            ?: "127.0.0.1"
        val apkPath = context.applicationInfo?.sourceDir.orEmpty()
        if (apkPath.isBlank()) {
            _feedback.value = "无法读取应用 APK 路径"
            return
        }

        viewModelScope.launch {
            _busy.value = true
            try {
                val res = withContext(Dispatchers.IO) {
                    shizukuManager.wirelessAdbManager.connect(
                        apkPath = apkPath,
                        appPackage = context.packageName,
                        host = host,
                        port = port,
                        useTls = true,
                    )
                }
                when (res) {
                    is WirelessAdbBootstrapResult.Success -> {
                        shizukuManager.refreshAccess()
                        WirelessAdbPairingService.stopPairing(context)
                        _feedback.value = "已通过内置无线 ADB 连接后台服务 ($host:$port)"
                    }
                    is WirelessAdbBootstrapResult.Failed -> {
                        _feedback.value = "连接失败：${res.reason}"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "WirelessAdbSetupViewModel.reconnect failed")
                _feedback.value = "连接异常：${t.message ?: t.javaClass.simpleName}"
            } finally {
                _busy.value = false
            }
        }
    }

    fun disconnect() {
        viewModelScope.launch {
            _busy.value = true
            try {
                shizukuManager.wirelessAdbManager.disconnect(stopRemote = true)
                shizukuManager.refreshAccess()
                _feedback.value = "已断开无线 ADB 常驻服务"
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                Timber.w(t, "WirelessAdbSetupViewModel.disconnect failed")
                _feedback.value = "断开异常：${t.message ?: t.javaClass.simpleName}"
            } finally {
                _busy.value = false
            }
        }
    }
}

@Composable
fun WirelessAdbSetupDialog(
    onDismiss: () -> Unit,
    viewModel: WirelessAdbSetupViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val status by viewModel.statusFlow.collectAsState()
    val pairingState by viewModel.pairingServiceState.collectAsState()
    val busy by viewModel.busy.collectAsState()
    val feedback by viewModel.feedback.collectAsState()

    val detectedGuide = remember { WirelessAdbOemGuideCatalog.forDevice() }
    var selectedGuide by remember { mutableStateOf(detectedGuide) }
    var pairingCodeInput by remember { mutableStateOf("") }
    var pairingPortInput by remember { mutableStateOf("") }
    var connectPortInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("内置无线 ADB 配对与免重配重连") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val statusLabel = when (status.status) {
                    WirelessAdbConnectionStatus.CONNECTED -> "当前状态：已连接（${status.lastHost ?: "127.0.0.1"}:${status.lastPort}）"
                    WirelessAdbConnectionStatus.CONNECTING -> "当前状态：正在自举连接..."
                    WirelessAdbConnectionStatus.PAIRED_DISCONNECTED -> "当前状态：已配对密钥，待连接"
                    WirelessAdbConnectionStatus.UNPAIRED -> "当前状态：尚未完成无线调试配对"
                }
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )

                val displayMessage = feedback ?: pairingState.message.takeIf { it.isNotBlank() } ?: status.lastError
                if (!displayMessage.isNullOrBlank()) {
                    Text(
                        text = displayMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }

                // 1. 通知栏 RemoteInput 6 位配对码直填（免电脑）
                ElevatedCard(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.elevatedCardColors(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "1. 免电脑 6 位配对码配对",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (pairingState.isServiceActive) {
                                OutlinedButton(
                                    onClick = viewModel::stopNotificationPairing,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("停止配对监听")
                                }
                            } else {
                                Button(
                                    onClick = viewModel::startNotificationPairing,
                                    modifier = Modifier.weight(1f),
                                ) {
                                    Text("开启通知栏配对")
                                }
                            }
                            FilledTonalButton(
                                onClick = { openDeveloperOptions(context) },
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("开发者选项")
                            }
                        }
                        if (pairingState.pairingPort > 0) {
                            Text(
                                text = "已发现配对端口：${pairingState.pairingHost ?: "127.0.0.1"}:${pairingState.pairingPort}",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = pairingCodeInput,
                                onValueChange = { pairingCodeInput = it },
                                label = { Text("6位配对码") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f),
                            )
                            OutlinedTextField(
                                value = pairingPortInput,
                                onValueChange = { pairingPortInput = it },
                                label = { Text("配对端口(选填)") },
                                singleLine = true,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f),
                            )
                        }
                        FilledTonalButton(
                            onClick = { viewModel.pairManually(pairingCodeInput, pairingPortInput) },
                            enabled = !busy && pairingCodeInput.isNotBlank(),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("立即配对")
                        }
                    }
                }

                // 2. 重启后一键免重配重连
                ElevatedCard(
                    modifier = Modifier.fillMaxWidth(),
                    colors = CardDefaults.elevatedCardColors(),
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text(
                            text = "2. 重启后免重配一键重连",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Medium,
                        )
                        OutlinedTextField(
                            value = connectPortInput,
                            onValueChange = { connectPortInput = it },
                            label = {
                                val hintPort = pairingState.connectPort.takeIf { it > 0 }
                                    ?: status.lastPort.takeIf { it > 0 }
                                Text(if (hintPort != null) "无线调试端口（自动：$hintPort）" else "无线调试端口（留空自动发现）")
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Button(
                                onClick = { viewModel.reconnect(connectPortInput) },
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("一键免重配重连")
                            }
                            if (status.connected) {
                                OutlinedButton(
                                    onClick = viewModel::disconnect,
                                    enabled = !busy,
                                ) {
                                    Text("断开")
                                }
                            }
                        }
                    }
                }

                // 3. 厂商模拟点击安全开关指引（小米/HyperOS、OPPO、vivo）
                OemSafetySwitchGuideCard(
                    selectedGuide = selectedGuide,
                    onSelectGuide = { selectedGuide = it },
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("完成")
            }
        },
    )
}

@Composable
private fun OemSafetySwitchGuideCard(
    selectedGuide: WirelessAdbOemGuide,
    onSelectGuide: (WirelessAdbOemGuide) -> Unit,
) {
    ElevatedCard(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.elevatedCardColors(),
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = "3. 机型模拟点击安全开关指引",
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.Medium,
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                WirelessAdbOemGuideCatalog.ALL.forEach { guide ->
                    val label = when (guide.id) {
                        "xiaomi" -> "小米"
                        "oppo" -> "OPPO"
                        "vivo" -> "vivo"
                        else -> "通用"
                    }
                    val selected = guide.id == selectedGuide.id
                    if (selected) {
                        FilledTonalButton(
                            onClick = { onSelectGuide(guide) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(label, maxLines = 1)
                        }
                    } else {
                        OutlinedButton(
                            onClick = { onSelectGuide(guide) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(label, maxLines = 1)
                        }
                    }
                }
            }
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = "${selectedGuide.brandLabel} · ${selectedGuide.criticalSwitchTitle}",
                style = MaterialTheme.typography.bodySmall,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.primary,
            )
            selectedGuide.steps.forEachIndexed { idx, step ->
                Text(
                    text = "${idx + 1}. $step",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

private fun openDeveloperOptions(context: Context) {
    val candidates = listOf(
        Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS),
        Intent(Settings.ACTION_SETTINGS),
    )
    for (intent in candidates) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching {
            context.startActivity(intent)
            true
        }.getOrDefault(false)
        if (ok) return
    }
}
