package com.huchuan.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.huchuan.app.core.SessionSnapshot
import com.huchuan.app.remote.RemoteUiState
import com.huchuan.app.service.ServerUiState
import kotlinx.coroutines.launch

enum class TransferMode {
    LAN,
    REMOTE,
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TransferScreen(
    serverState: ServerUiState,
    remoteState: RemoteUiState,
    snapshot: SessionSnapshot,
    isPreparingFiles: Boolean,
    errorBanner: String?,
    onToggleServer: () -> Unit,
    onRefreshIp: () -> Unit,
    onResetLanPairing: () -> Unit,
    onStartRemote: (String) -> Unit,
    onStopRemote: () -> Unit,
    onScanQrClick: (preferLan: Boolean) -> Unit,
    onReconnectBound: (preferLan: Boolean) -> Unit,
    onUnbindPc: () -> Unit,
    onPickFiles: () -> Unit,
    onSendText: (String) -> Unit,
    onCancelTransfer: (String) -> Unit,
) {
    val clipboard = LocalClipboardManager.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var mode by remember { mutableStateOf(TransferMode.LAN) }
    var selectedIp by remember(serverState.candidateIps) {
        mutableStateOf(serverState.candidateIps.firstOrNull().orEmpty())
    }
    var textDraft by remember { mutableStateOf("") }

    fun copyWithToast(value: String, label: String) {
        clipboard.setText(AnnotatedString(value))
        scope.launch { snackbarHostState.showSnackbar("已复制$label") }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("win-Android互传", fontWeight = FontWeight.Bold)
                        Text(
                            if (serverState.running) "局域网服务运行中" else "服务已停止",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (serverState.running) {
                                MaterialTheme.colorScheme.primary
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            },
                        )
                    }
                },
                actions = {
                    if (mode == TransferMode.LAN) {
                        Button(
                            onClick = onToggleServer,
                            colors = if (serverState.running) {
                                ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                            } else {
                                ButtonDefaults.buttonColors()
                            },
                            modifier = Modifier.padding(end = 12.dp),
                        ) {
                            Text(if (serverState.running) "停止服务" else "开启服务")
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbarHostState) },
    ) { padding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(
                            selected = mode == TransferMode.LAN,
                            onClick = { mode = TransferMode.LAN },
                            label = { Text("局域网直连") },
                        )
                        FilterChip(
                            selected = mode == TransferMode.REMOTE,
                            onClick = { mode = TransferMode.REMOTE },
                            label = { Text("跨网 P2P") },
                        )
                    }
                    OutlinedButton(
                        onClick = { onScanQrClick(mode == TransferMode.LAN) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (remoteState.isBound) "重新扫码绑定电脑" else "扫码绑定电脑（只需一次）")
                    }
                }
            }

            if (remoteState.isBound) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text(
                                "已绑定电脑：${remoteState.boundPcName ?: "Windows 浏览器"}",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                            )
                            Text(
                                remoteState.error ?: remoteState.statusLabel,
                                color = MaterialTheme.colorScheme.onSecondaryContainer,
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                Button(onClick = { onReconnectBound(mode == TransferMode.LAN) }) {
                                    Text("一键连接电脑")
                                }
                                OutlinedButton(onClick = onUnbindPc) {
                                    Text("解除绑定")
                                }
                            }
                        }
                    }
                }
            } else if (mode == TransferMode.LAN && remoteState.active) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            remoteState.error ?: remoteState.statusLabel,
                            modifier = Modifier.padding(12.dp),
                            color = MaterialTheme.colorScheme.onSecondaryContainer,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            val activeError = errorBanner ?: if (mode == TransferMode.LAN) serverState.error else null
            if (!activeError.isNullOrBlank()) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            activeError,
                            modifier = Modifier.padding(12.dp),
                            color = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    }
                }
            }

            if (mode == TransferMode.REMOTE) {
                item {
                    RemoteConnectionCard(
                        state = remoteState,
                        onStart = onStartRemote,
                        onStop = onStopRemote,
                        onCopyUrl = { copyWithToast(it, "跨网链接") },
                    )
                }
            } else if (serverState.running) {
                item {
                    ConnectionCard(
                        state = serverState,
                        selectedIp = selectedIp,
                        onSelectIp = { selectedIp = it },
                        onRefreshIp = onRefreshIp,
                        onCopyUrl = { copyWithToast(it, "访问地址") },
                        onResetPairing = {
                            onResetLanPairing()
                            scope.launch { snackbarHostState.showSnackbar("已清除局域网配对记录并刷新配对码") }
                        },
                    )
                }
            } else {
                item {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    ) {
                        Row(
                            modifier = Modifier.padding(16.dp).fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text("点击右上角“开启服务”", style = MaterialTheme.typography.titleMedium)
                                Text(
                                    "与电脑处于同一 Wi-Fi 或手机热点下，打开页面输入配对码即可互传。接收文件保存至 Download/互传。",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }
            }

            item {
                SendPanelCard(
                    textDraft = textDraft,
                    isPreparingFiles = isPreparingFiles,
                    onTextChange = { textDraft = it },
                    onSendText = {
                        val trimmed = textDraft.trim()
                        if (trimmed.isNotEmpty()) {
                            onSendText(trimmed)
                            textDraft = ""
                        }
                    },
                    onPickFiles = onPickFiles,
                )
            }

            item {
                Text(
                    "文件记录 (${snapshot.files.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (snapshot.files.isEmpty()) {
                item {
                    Text(
                        "暂无文件传输记录",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(snapshot.files.asReversed(), key = { it.id }) { file ->
                    FileRecordCard(file = file, onCancel = onCancelTransfer)
                }
            }

            item {
                Text(
                    "文本消息 (${snapshot.messages.size})",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (snapshot.messages.isEmpty()) {
                item {
                    Text(
                        "暂无文本消息",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            } else {
                items(snapshot.messages.asReversed(), key = { it.id }) { msg ->
                    MessageRecordCard(message = msg, onCopy = { copyWithToast(it, "文本内容") })
                }
            }
        }
    }
}
