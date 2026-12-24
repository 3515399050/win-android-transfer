package com.huchuan.app.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.huchuan.app.core.Direction
import com.huchuan.app.core.FileRecord
import com.huchuan.app.core.FormatUtils
import com.huchuan.app.core.TextMessage
import com.huchuan.app.core.TransferStatus
import com.huchuan.app.service.ServerUiState

@Composable
fun ConnectionCard(
    state: ServerUiState,
    selectedIp: String,
    onSelectIp: (String) -> Unit,
    onRefreshIp: () -> Unit,
    onCopyUrl: (String) -> Unit,
    onResetPairing: () -> Unit,
) {
    val activeIp = selectedIp.ifBlank { state.candidateIps.firstOrNull().orEmpty() }
    val shortUrl = if (activeIp.isNotBlank()) state.buildUrl(activeIp, includeToken = false) else ""
    val qrUrl = if (activeIp.isNotBlank()) state.buildUrl(activeIp, includeToken = true) else ""
    val qrBitmap = remember(qrUrl) { if (qrUrl.isNotBlank()) QrCodeGenerator.generate(qrUrl, 480) else null }

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("连接信息", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                TextButton(onClick = onRefreshIp) { Text("刷新地址") }
            }

            if (state.candidateIps.isEmpty()) {
                Text(
                    "未检测到局域网 IPv4 地址，请连接 Wi-Fi 或开启热点后点击“刷新地址”。",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error,
                )
            } else {
                if (state.candidateIps.size > 1) {
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(state.candidateIps) { ip ->
                            FilterChip(
                                selected = ip == activeIp,
                                onClick = { onSelectIp(ip) },
                                label = { Text(ip) },
                            )
                        }
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("电脑浏览器访问地址", style = MaterialTheme.typography.labelMedium)
                        Text(
                            shortUrl,
                            style = MaterialTheme.typography.titleMedium.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    OutlinedButton(onClick = { onCopyUrl(shortUrl) }) { Text("复制") }
                }

                Column {
                    Text("6 位数字配对码（首次输入后自动记住浏览器）", style = MaterialTheme.typography.labelMedium)
                    Text(
                        FormatUtils.formatPin(state.pinCode),
                        style = MaterialTheme.typography.headlineMedium.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }

                if (state.trustedBrowserCount > 0) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            "已记住 ${state.trustedBrowserCount} 个电脑会话（30 天免输配对码）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f),
                        )
                        TextButton(onClick = onResetPairing) {
                            Text("重置配对")
                        }
                    }
                }

                if (qrBitmap != null) {
                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Image(
                            bitmap = qrBitmap.asImageBitmap(),
                            contentDescription = "带令牌的配对二维码",
                            modifier = Modifier.size(168.dp),
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            "二维码已包含临时令牌，也可在电脑直接输入地址与配对码",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun SendPanelCard(
    textDraft: String,
    isPreparingFiles: Boolean,
    onTextChange: (String) -> Unit,
    onSendText: () -> Unit,
    onPickFiles: () -> Unit,
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text("发送给电脑", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Button(
                onClick = onPickFiles,
                enabled = !isPreparingFiles,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (isPreparingFiles) "正在计算校验值..." else "选择文件（支持多选）")
            }
            OutlinedTextField(
                value = textDraft,
                onValueChange = onTextChange,
                label = { Text("发送文本消息") },
                placeholder = { Text("输入链接或文字发送给电脑...") },
                modifier = Modifier.fillMaxWidth(),
                maxLines = 4,
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Button(onClick = onSendText, enabled = textDraft.isNotBlank()) {
                    Text("发送文本")
                }
            }
        }
    }
}

@Composable
fun FileRecordCard(
    file: FileRecord,
    onCancel: (String) -> Unit,
) {
    val directionLabel = if (file.direction == Direction.PC_TO_PHONE) "电脑 → 手机" else "手机 → 电脑"
    val statusLabel = when (file.status) {
        TransferStatus.QUEUED -> "等待电脑下载"
        TransferStatus.TRANSFERRING -> "传输中"
        TransferStatus.COMPLETED -> "已完成"
        TransferStatus.FAILED -> "失败"
        TransferStatus.CANCELLED -> "已取消"
    }
    val progress = if (file.sizeBytes > 0L) {
        (file.transferredBytes.toFloat() / file.sizeBytes.toFloat()).coerceIn(0f, 1f)
    } else if (file.status == TransferStatus.COMPLETED) {
        1f
    } else {
        0f
    }
    val speed = FormatUtils.formatSpeed(file.speedBytesPerSec)

    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    file.name,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Text(statusLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
            }
            Text(
                listOf(directionLabel, FormatUtils.formatBytes(file.sizeBytes), speed)
                    .filter { it.isNotBlank() }
                    .joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            if (file.status == TransferStatus.TRANSFERRING) {
                LinearProgressIndicator(progress = { progress }, modifier = Modifier.fillMaxWidth())
            }
            file.sha256?.take(16)?.let { prefix ->
                Text(
                    "SHA-256: $prefix...",
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            file.error?.let { err ->
                Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
            if (file.status == TransferStatus.TRANSFERRING || file.status == TransferStatus.QUEUED) {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TextButton(onClick = { onCancel(file.id) }) { Text("取消") }
                }
            }
        }
    }
}

@Composable
fun MessageRecordCard(
    message: TextMessage,
    onCopy: (String) -> Unit,
) {
    val directionLabel = if (message.direction == Direction.PC_TO_PHONE) "来自电脑" else "发给电脑"
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
    ) {
        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(directionLabel, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.primary)
                TextButton(onClick = { onCopy(message.content) }) { Text("复制") }
            }
            Text(message.content, style = MaterialTheme.typography.bodyMedium)
        }
    }
}
