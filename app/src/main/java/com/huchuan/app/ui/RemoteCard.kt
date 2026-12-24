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
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.huchuan.app.core.FormatUtils
import com.huchuan.app.remote.RemoteUiState

@Composable
fun RemoteConnectionCard(
    state: RemoteUiState,
    onStart: (String) -> Unit,
    onStop: () -> Unit,
    onCopyUrl: (String) -> Unit,
) {
    var urlDraft by remember(state.serverUrl) { mutableStateOf(state.serverUrl) }
    val qrBitmap = remember(state.shareUrl) {
        if (state.shareUrl.isNotBlank()) QrCodeGenerator.generate(state.shareUrl, 480) else null
    }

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
                Text("跨网 P2P 连接", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    state.statusLabel,
                    style = MaterialTheme.typography.labelMedium,
                    color = if (state.connected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            OutlinedTextField(
                value = urlDraft,
                onValueChange = { urlDraft = it },
                enabled = !state.active,
                label = { Text("信令服务器地址") },
                placeholder = { Text("http://8.137.99.122:8787") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )

            if (!state.error.isNullOrBlank()) {
                Text(state.error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }

            Button(
                onClick = { if (state.active) onStop() else onStart(urlDraft) },
                enabled = state.active || urlDraft.isNotBlank(),
                colors = if (state.active) {
                    ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                } else {
                    ButtonDefaults.buttonColors()
                },
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(if (state.active) "关闭跨网房间" else "创建跨网房间")
            }

            if (state.roomCode.isNotBlank()) {
                Column {
                    Text("6 位房间码", style = MaterialTheme.typography.labelMedium)
                    Text(
                        FormatUtils.formatPin(state.roomCode),
                        style = MaterialTheme.typography.headlineMedium.copy(
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.Bold,
                        ),
                    )
                }
            }

            if (state.shareUrl.isNotBlank()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("电脑浏览器访问链接", style = MaterialTheme.typography.labelMedium)
                        Text(
                            state.shareUrl,
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                    OutlinedButton(onClick = { onCopyUrl(state.shareUrl) }) { Text("复制") }
                }
            }

            state.peerName?.let { name ->
                Text("对端设备：$name", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }

            if (qrBitmap != null) {
                Column(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Image(
                        bitmap = qrBitmap.asImageBitmap(),
                        contentDescription = "跨网房间二维码",
                        modifier = Modifier.size(160.dp),
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "握手后走 WebRTC P2P 直连，不占云服务器带宽",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}
