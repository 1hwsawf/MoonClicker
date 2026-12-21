package com.xaxaxax.moonclicker.ui.about

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import kotlinx.coroutines.delay
import kotlin.time.Duration.Companion.milliseconds

private const val REPO_URL = "https://github.com/kuomartin/MoonClicker"
private const val ISSUES_URL = "$REPO_URL/issues"
private const val LICENSE_URL = "$REPO_URL/blob/master/LICENSE"
private const val QQ_GROUP_NUMBER = "399688980"

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AboutScreen(
    onNavigateBack: () -> Unit,
    viewModel: AboutViewModel = hiltViewModel(),
) {
    val context = LocalContext.current
    val message by viewModel.message.collectAsState()

    var activeToast by remember { mutableStateOf<Toast?>(null) }
    LaunchedEffect(message) {
        val text = message ?: return@LaunchedEffect
        activeToast?.cancel()
        activeToast = Toast.makeText(context, text, Toast.LENGTH_SHORT).apply { show() }
        delay(2000.milliseconds)
        viewModel.consumeMessage()
    }

    fun openUrl(url: String) {
        context.startActivity(Intent(Intent.ACTION_VIEW, url.toUri()))
    }

    fun copyQqGroup() {
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("QQ Group", QQ_GROUP_NUMBER))
        Toast.makeText(context, "已复制 Q 群号：$QQ_GROUP_NUMBER", Toast.LENGTH_SHORT).show()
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
                label = "交流 Q 群（点击复制）",
                value = QQ_GROUP_NUMBER,
                onClick = ::copyQqGroup,
            )
            AboutLinkRow(
                label = "版本更新",
                value = "暂未发布正式版",
                onClick = {
                    Toast.makeText(context, "当前为二次开发版本，暂未发布正式版", Toast.LENGTH_SHORT).show()
                },
            )

            HorizontalDivider(modifier = Modifier.padding(vertical = 8.dp))

            AboutLinkRow(
                label = stringResource(R.string.about_source_code),
                value = REPO_URL,
                onClick = { openUrl(REPO_URL) },
            )
            AboutLinkRow(
                label = stringResource(R.string.about_report_issue),
                value = ISSUES_URL,
                onClick = { openUrl(ISSUES_URL) },
            )
            AboutLinkRow(
                label = stringResource(R.string.about_license),
                value = stringResource(R.string.about_license_value),
                onClick = { openUrl(LICENSE_URL) },
            )
        }
    }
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
