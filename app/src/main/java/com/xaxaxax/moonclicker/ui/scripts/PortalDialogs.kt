package com.xaxaxax.moonclicker.ui.scripts

import android.content.ClipboardManager
import android.content.Context
import android.text.format.Formatter
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Extension
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.xaxaxax.moonclicker.portal.PortalExtensionItem
import com.xaxaxax.moonclicker.portal.PortalRepository
import com.xaxaxax.moonclicker.portal.PortalScriptItem
import com.xaxaxax.moonclicker.portal.PortalShareItem

/** 分享码弹窗状态。 */
data class PortalShareDialogState(
    val inputCode: String = "",
    val isLookingUp: Boolean = false,
    val isDownloading: Boolean = false,
    val resolvedItem: PortalShareItem? = null,
    val error: String? = null,
)

/** 资源站在线脚本与扩展插件浏览器状态。 */
data class PortalMarketDialogState(
    val portalBaseUrl: String = PortalRepository.DEFAULT_PORTAL_BASE_URL,
    val searchQuery: String = "",
    val isLoading: Boolean = false,
    val busyItemKey: String? = null,
    val scripts: List<PortalScriptItem> = emptyList(),
    val extensions: List<PortalExtensionItem> = emptyList(),
    val error: String? = null,
)

@Composable
fun PortalShareCodeDialog(
    portalBaseUrl: String,
    state: PortalShareDialogState,
    onInputChange: (String) -> Unit,
    onLookup: (String) -> Unit,
    onDownload: (PortalShareItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val isBusy = state.isLookingUp || state.isDownloading

    AlertDialog(
        onDismissRequest = { if (!isBusy) onDismiss() },
        icon = { Icon(Icons.Default.Share, contentDescription = null) },
        title = { Text("通过分享码下载") },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = "当前站点：$portalBaseUrl（支持输入分享编号或完整 /s/ 链接，脚本与扩展插件均适用）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = state.inputCode,
                        onValueChange = onInputChange,
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        enabled = !isBusy,
                        label = { Text("分享码 / 链接") },
                        placeholder = { Text("例如 AB12CD34") },
                        trailingIcon = {
                            IconButton(
                                enabled = !isBusy,
                                onClick = {
                                    val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                                    val clip = cm?.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString()?.trim()
                                    if (!clip.isNullOrEmpty()) {
                                        onInputChange(clip)
                                    }
                                },
                            ) {
                                Icon(Icons.Default.ContentPaste, contentDescription = "粘贴")
                            }
                        },
                    )
                    FilledTonalButton(
                        enabled = !isBusy && state.inputCode.isNotBlank(),
                        onClick = { onLookup(state.inputCode) },
                    ) {
                        Text("查询")
                    }
                }

                if (state.isLookingUp || state.isDownloading) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                        Text(
                            text = if (state.isDownloading) "正在校验并下载导入..." else "正在向资源站查询分享码...",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }

                state.error?.let { err ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                state.resolvedItem?.let { item ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Surface(
                                    color = if (item.isExtension) {
                                        MaterialTheme.colorScheme.tertiaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.primaryContainer
                                    },
                                    shape = RoundedCornerShape(6.dp),
                                ) {
                                    Text(
                                        text = if (item.isExtension) "扩展插件" else "脚本",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = if (item.isExtension) {
                                            MaterialTheme.colorScheme.onTertiaryContainer
                                        } else {
                                            MaterialTheme.colorScheme.onPrimaryContainer
                                        },
                                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                    )
                                }
                                Text(
                                    text = item.name,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = buildString {
                                    append("v${item.version} · 作者 ${item.author}")
                                    if (item.sizeBytes > 0L) {
                                        append(" · ${Formatter.formatShortFileSize(context, item.sizeBytes)}")
                                    }
                                    item.remainingDownloads?.let { rem ->
                                        append(" · 剩余 $rem 次")
                                    }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                            if (item.description.isNotBlank()) {
                                Text(
                                    text = item.description,
                                    style = MaterialTheme.typography.bodySmall,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Text(
                                text = "分享码：${item.shareCode}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary,
                            )
                        }
                    }
                }
            }
        },
        confirmButton = {
            val item = state.resolvedItem
            if (item != null) {
                Button(
                    enabled = !isBusy,
                    onClick = { onDownload(item) },
                ) {
                    Text(if (item.isExtension) "下载并安装插件" else "下载并导入脚本")
                }
            } else {
                Button(
                    enabled = !isBusy && state.inputCode.isNotBlank(),
                    onClick = { onLookup(state.inputCode) },
                ) {
                    Text("查询分享码")
                }
            }
        },
        dismissButton = {
            TextButton(enabled = !isBusy, onClick = onDismiss) {
                Text("关闭")
            }
        },
    )
}

@Composable
fun PortalMarketDialog(
    state: PortalMarketDialogState,
    initialTab: Int = 0,
    onSearch: (String) -> Unit,
    onRefresh: () -> Unit,
    onUpdateBaseUrl: (String) -> Unit,
    onOpenShareCode: () -> Unit,
    onDownloadScript: (PortalScriptItem) -> Unit,
    onSubscribeScript: (PortalScriptItem) -> Unit,
    onSubscribeFeed: () -> Unit,
    onDownloadExtension: (PortalExtensionItem) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    var selectedTab by remember(initialTab) { mutableIntStateOf(initialTab.coerceIn(0, 1)) }
    var searchInput by remember(state.searchQuery) { mutableStateOf(state.searchQuery) }
    var editingDomain by remember { mutableStateOf(false) }
    var domainInput by remember(state.portalBaseUrl) { mutableStateOf(state.portalBaseUrl) }

    AlertDialog(
        onDismissRequest = { if (state.busyItemKey == null) onDismiss() },
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("资源站仓库", style = MaterialTheme.typography.titleLarge)
                    Text(
                        text = state.portalBaseUrl,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row {
                    IconButton(onClick = { editingDomain = !editingDomain }) {
                        Icon(Icons.Default.Edit, contentDescription = "修改站点域名", modifier = Modifier.size(20.dp))
                    }
                    IconButton(enabled = !state.isLoading, onClick = onRefresh) {
                        Icon(Icons.Default.Refresh, contentDescription = "刷新", modifier = Modifier.size(20.dp))
                    }
                }
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (editingDomain) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        OutlinedTextField(
                            value = domainInput,
                            onValueChange = { domainInput = it },
                            modifier = Modifier.weight(1f),
                            singleLine = true,
                            label = { Text("站点域名") },
                            placeholder = { Text("https://hwsawf.asia") },
                        )
                        FilledTonalButton(
                            onClick = {
                                onUpdateBaseUrl(domainInput)
                                editingDomain = false
                            },
                        ) {
                            Text("保存")
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FilterChip(
                        selected = selectedTab == 0,
                        onClick = { selectedTab = 0 },
                        label = { Text("脚本库 (${state.scripts.size})") },
                    )
                    FilterChip(
                        selected = selectedTab == 1,
                        onClick = { selectedTab = 1 },
                        label = { Text("扩展插件 (${state.extensions.size})") },
                    )
                    Spacer(Modifier.weight(1f))
                    TextButton(onClick = onOpenShareCode) {
                        Icon(Icons.Default.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(4.dp))
                        Text("分享码")
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    OutlinedTextField(
                        value = searchInput,
                        onValueChange = { searchInput = it },
                        modifier = Modifier.weight(1f),
                        singleLine = true,
                        placeholder = { Text(if (selectedTab == 0) "搜索脚本名称/说明..." else "搜索扩展插件...") },
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                    )
                    FilledTonalButton(
                        enabled = !state.isLoading,
                        onClick = { onSearch(searchInput) },
                    ) {
                        Text("搜")
                    }
                }

                if (selectedTab == 0) {
                    OutlinedButton(
                        onClick = onSubscribeFeed,
                        enabled = state.busyItemKey == null,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("一键订阅全站脚本更新源 (feed.xml)")
                    }
                }

                state.error?.let { err ->
                    Surface(
                        color = MaterialTheme.colorScheme.errorContainer,
                        shape = RoundedCornerShape(8.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = err,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.padding(10.dp),
                        )
                    }
                }

                if (state.isLoading) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(140.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator()
                    }
                } else if (selectedTab == 0) {
                    if (state.scripts.isEmpty()) {
                        Text(
                            text = "暂无匹配的公开脚本",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 24.dp),
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(state.scripts, key = { it.id }) { item ->
                                val busy = state.busyItemKey == "script:${item.id}"
                                PortalScriptCard(
                                    item = item,
                                    sizeText = Formatter.formatShortFileSize(context, item.sizeBytes),
                                    isBusy = busy,
                                    anyBusy = state.busyItemKey != null,
                                    onDownload = { onDownloadScript(item) },
                                    onSubscribe = { onSubscribeScript(item) },
                                )
                            }
                        }
                    }
                } else {
                    if (state.extensions.isEmpty()) {
                        Text(
                            text = "暂无匹配的扩展插件",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 24.dp),
                        )
                    } else {
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            items(state.extensions, key = { it.slug }) { item ->
                                val busy = state.busyItemKey == "ext:${item.slug}"
                                PortalExtensionCard(
                                    item = item,
                                    sizeText = Formatter.formatShortFileSize(context, item.sizeBytes),
                                    isBusy = busy,
                                    anyBusy = state.busyItemKey != null,
                                    onDownload = { onDownloadExtension(item) },
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = state.busyItemKey == null, onClick = onDismiss) {
                Text("完成")
            }
        },
    )
}

@Composable
private fun PortalScriptCard(
    item: PortalScriptItem,
    sizeText: String,
    isBusy: Boolean,
    anyBusy: Boolean,
    onDownload: () -> Unit,
    onSubscribe: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = item.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(
                    text = "v${item.version}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = "${item.category} · ${item.platformLabel} · ${item.author} · $sizeText · ${item.downloads} 次下载",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (item.description.isNotBlank()) {
                Text(
                    text = item.description,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 2.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextButton(enabled = !anyBusy, onClick = onSubscribe) {
                    Text("订阅同步")
                }
                Spacer(Modifier.width(6.dp))
                FilledTonalButton(enabled = !anyBusy, onClick = onDownload) {
                    if (isBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (isBusy) "导入中..." else "下载导入")
                }
            }
        }
    }
}

@Composable
private fun PortalExtensionCard(
    item: PortalExtensionItem,
    sizeText: String,
    isBusy: Boolean,
    anyBusy: Boolean,
    onDownload: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(
                        Icons.Default.Extension,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp),
                    )
                    Text(
                        text = item.name,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(
                    text = "v${item.version}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            Text(
                text = "${item.slug} · $sizeText · ${item.downloads} 次下载",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (item.description.isNotBlank()) {
                Text(
                    text = item.description,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                FilledTonalButton(enabled = !anyBusy, onClick = onDownload) {
                    if (isBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(6.dp))
                    }
                    Text(if (isBusy) "安装中..." else "下载安装")
                }
            }
        }
    }
}
