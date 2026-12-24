package com.huchuan.app.service

import android.os.Build
import com.huchuan.app.core.LanAddressSelector
import com.huchuan.app.core.PairingManager
import com.huchuan.app.core.TransferSessionStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class ServerUiState(
    val running: Boolean = false,
    val port: Int = 8080,
    val candidateIps: List<String> = emptyList(),
    val pinCode: String = "",
    val qrToken: String = "",
    val error: String? = null,
) {
    fun buildUrl(ip: String, includeToken: Boolean = false): String {
        val base = "http://$ip:$port"
        return if (includeToken && qrToken.isNotBlank()) "$base/?token=$qrToken" else base
    }
}

object ServiceStateHolder {
    val store: TransferSessionStore by lazy {
        val model = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android 设备"
        TransferSessionStore(deviceName = model)
    }

    val pairingManager: PairingManager by lazy { PairingManager() }

    private val _serverState = MutableStateFlow(ServerUiState())
    val serverState: StateFlow<ServerUiState> = _serverState.asStateFlow()

    fun setRunning(port: Int) {
        val ips = LanAddressSelector.discoverCandidateIpv4()
        _serverState.value = ServerUiState(
            running = true,
            port = port,
            candidateIps = ips,
            pinCode = pairingManager.pinCode,
            qrToken = pairingManager.qrToken,
            error = null,
        )
    }

    fun refreshIps() {
        val current = _serverState.value
        _serverState.value = current.copy(candidateIps = LanAddressSelector.discoverCandidateIpv4())
    }

    fun setStopped(error: String? = null) {
        _serverState.value = ServerUiState(
            running = false,
            error = error,
        )
    }
}
