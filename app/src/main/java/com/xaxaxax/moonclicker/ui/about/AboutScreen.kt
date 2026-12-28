package com.xaxaxax.moonclicker.ui.about

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import com.xaxaxax.moonclicker.core.CrashLogEntry
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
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
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import coil3.compose.AsyncImage
import com.xaxaxax.moonclicker.BuildConfig
import com.xaxaxax.moonclicker.R
import com.xaxaxax.moonclicker.portal.PortalRepository
import com.xaxaxax.moonclicker.ui.setting.UpdateRow
import com.xaxaxax.moonclicker.ui.setting.UpdateSettingsHost
import com.xaxaxax.moonclicker.ui.setting.UpdateSettingsViewModel
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

private const val OFFICIAL_WEBSITE_URL = PortalRepository.DEFAULT_PORTAL_BASE_URL
private const val OFFICIAL_RELEASES_URL = "$OFFICIAL_WEBSITE_URL/releases"
private const val LICENSE_URL = "https://www.gnu.org/licenses/gpl-3.0.html"
private const val QQ_GROUP_NUMBER = "399688980"
private const val QQ_GROUP_URL =
    "https://qun.qq.com/universal-share/share?ac=1&authKey=kPrYLOUT/mGtxqZ8twDS0daxJaQi78RYYYkTrdxnTTgT6LLX%2BLQcm5G/IRXZN/Oj&busi_data=eyJncm91cENvZGUiOiIzOTk2ODg5ODAiLCJ0b2tlbiI6IjhaQXkvcXBFRXVFdmZsMG9kWmN6eTJCMlVqOHRKbEVOSmFNMGFMNWhwQnN4SUp2cHQxQWpaWGZQUDdtMDNRN2kiLCJ1aW4iOiIyODk3MDcyNjQ4In0=&data=WCkCa1rmHZ0DT263e0YNQKOfJQy0oFJa-bN3FvWq0xpyEwisVmzo_UhJPnx5Uo68PwQAp25wlmxYmJN6DGebQeCGwVczMT0M9xi7PClGApE&from=tim&svctype=5&tempid=h5_group_info"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    onNavigateBack: () -> Unit,
    viewModel: AboutViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val message by viewModel.message.collectAsState()
    val updateViewModel: UpdateSettingsViewModel = hiltViewModel()
    UpdateSettingsHost(updateViewModel)
    val crashLogs by viewModel.crashLogs.collectAsState()
    var showCrashDialog by remember { mutableStateOf(false) }
    var selectedCrashContent by remember { mutableStateOf<Pair<String, String>?>(null) }

    var activeToast by remember { mutableStateOf<Toast?>(null) }
    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        activeToast?.cancel()
        activeToast = Toast.makeText(context, text, Toast.LENGTH_SHORT).apply { show() }
        delay(2000.milliseconds)
        viewModel.consumeMessage()
    }

    fun openUrl(url: String) {
        runCatching {
            context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
        }.onFailure {
            Toast.makeText(context, "无法打开链接", Toast.LENGTH_SHORT).show()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.about_title)) },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = stringResource(R.string.common_back))
                    }
                },
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .fillMaxWidth()
                .padding(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            AsyncImage(
                model = R.mipmap.ic_launcher,
                contentDescription = null,
                modifier = Modifier.size(72.dp),
            )
            Text(
                text = "${stringResource(R.string.app_name)} · 二次开发版",
                style = MaterialTheme.typography.headlineSmall,
                modifier = Modifier.padding(top = 8.dp),
            )
            Text(
                text = stringResource(R.string.about_version, BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.clickable(onClick = viewModel::onVersionTapped),
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 16.dp))

            AboutLinkRow(
                label = "二次开发说明",
                value = "基于开源 MoonClicker 二次开发（集成皮卡鱼 UCI 引擎、定时运行、变量规则编辑与精灵悬浮球）",
                onClick = {},
            )
            AboutLinkRow(
                label = "官方网站（点击访问）",
                value = OFFICIAL_WEBSITE_URL,
                onClick = { openUrl(OFFICIAL_WEBSITE_URL) },
            )
            AboutLinkRow(
                label = "交流 Q 群（点击加群）",
                value = QQ_GROUP_NUMBER,
                onClick = { openUrl(QQ_GROUP_URL) },
            )
            UpdateRow(updateViewModel)
            AboutLinkRow(
                label = "崩溃日志（本地持久化）",
                value = if (crashLogs.isEmpty()) "暂无崩溃记录" else "共 ${crashLogs.size} 份记录（点击查看或复制）",
                onClick = {
                    viewModel.refreshCrashLogs()
                    showCrashDialog = true
                },
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            AboutLinkRow(
                label = "官方版本发布页",
                value = OFFICIAL_RELEASES_URL,
                onClick = { openUrl(OFFICIAL_RELEASES_URL) },
            )
            AboutLinkRow(
                label = stringResource(R.string.about_license),
                value = stringResource(R.string.about_license_value),
                onClick = { openUrl(LICENSE_URL) },
            )
        }
    }

    if (showCrashDialog) {
        CrashLogsDialog(
            entries = crashLogs,
            selected = selectedCrashContent,
            onSelect = { entry ->
                val text = viewModel.readCrashLog(entry.fileName) ?: "无法读取该日志"
                selectedCrashContent = entry.fileName to text
            },
            onCopy = { text ->
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("MoonClicker CrashLog", text))
                Toast.makeText(context, "已复制崩溃日志", Toast.LENGTH_SHORT).show()
            },
            onClearAll = {
                selectedCrashContent = null
                viewModel.clearCrashLogs()
            },
            onDismiss = {
                showCrashDialog = false
                selectedCrashContent = null
            },
        )
    }
}

@Composable
private fun CrashLogsDialog(
    entries: List<CrashLogEntry>,
    selected: Pair<String, String>?,
    onSelect: (CrashLogEntry) -> Unit,
    onCopy: (String) -> Unit,
    onClearAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(selected?.first ?: "本地崩溃日志 (${entries.size})") },
        text = {
            if (selected != null) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .background(
                            MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                            RoundedCornerShape(8.dp),
                        )
                        .verticalScroll(rememberScrollState())
                        .horizontalScroll(rememberScrollState())
                        .padding(8.dp),
                ) {
                    Text(
                        text = selected.second,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    )
                }
            } else if (entries.isEmpty()) {
                Text("暂无崩溃日志记录，应用运行稳定。", style = MaterialTheme.typography.bodyMedium)
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    entries.forEach { entry ->
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(
                                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                                    RoundedCornerShape(8.dp),
                                )
                                .clickable { onSelect(entry) }
                                .padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            Text(
                                text = entry.fileName,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Text(
                                text = entry.summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error,
                                maxLines = 2,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (selected != null) {
                    TextButton(onClick = { onCopy(selected.second) }) { Text("复制") }
                } else if (entries.isNotEmpty()) {
                    TextButton(onClick = onClearAll) { Text("清空") }
                }
                TextButton(onClick = onDismiss) { Text("关闭") }
            }
        },
    )
}

@Composable
private fun AboutLinkRow(label: String, value: String, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick)
            .padding(vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp),
    ) {
        Text(text = label, style = MaterialTheme.typography.bodyLarge)
        Text(text = value, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
    }
}
