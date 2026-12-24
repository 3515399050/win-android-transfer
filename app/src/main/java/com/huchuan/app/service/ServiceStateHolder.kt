package com.huchuan.app.service

import android.content.Context
import android.os.Build
import com.huchuan.app.core.LanAddressSelector
import com.huchuan.app.core.PairingManager
import com.huchuan.app.core.SessionHashStore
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
    val trustedBrowserCount: Int = 0,
    val error: String? = null,
) {
    fun buildUrl(ip: String, includeToken: Boolean = false): String {
        val base = "http://$ip:$port"
        return if (includeToken && qrToken.isNotBlank()) "$base/?token=$qrToken" else base
    }
}

object ServiceStateHolder {
    private const val PREFS_NAME = "pairing_prefs"
    private const val KEY_TRUSTED_HASHES = "trusted_session_hashes"

    @Volatile
    private var persistenceInitialized = false

    val store: TransferSessionStore by lazy {
        val model = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android 设备"
        TransferSessionStore(deviceName = model)
    }

    val pairingManager: PairingManager by lazy { PairingManager() }

    private val _serverState = MutableStateFlow(ServerUiState())
    val serverState: StateFlow<ServerUiState> = _serverState.asStateFlow()

    fun initPersistence(context: Context) {
        if (persistenceInitialized) return
        synchronized(this) {
            if (persistenceInitialized) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            pairingManager.attachStore(
                object : SessionHashStore {
                    override fun load(): Set<String> {
                        return prefs.getStringSet(KEY_TRUSTED_HASHES, emptySet())?.toSet().orEmpty()
                    }

                    override fun save(hashes: Set<String>) {
                        prefs.edit().putStringSet(KEY_TRUSTED_HASHES, HashSet(hashes)).apply()
                    }
                },
            )
            persistenceInitialized = true
            refreshTrustedBrowsers()
        }
    }

    fun setRunning(port: Int) {
        val ips = LanAddressSelector.discoverCandidateIpv4()
        _serverState.value = ServerUiState(
            running = true,
            port = port,
            candidateIps = ips,
            pinCode = pairingManager.pinCode,
            qrToken = pairingManager.qrToken,
            trustedBrowserCount = pairingManager.trustedSessionCount(),
            error = null,
        )
    }

    fun refreshIps() {
        val current = _serverState.value
        _serverState.value = current.copy(candidateIps = LanAddressSelector.discoverCandidateIpv4())
    }

    fun refreshTrustedBrowsers() {
        val current = _serverState.value
        _serverState.value = current.copy(trustedBrowserCount = pairingManager.trustedSessionCount())
    }

    fun resetLanPairing() {
        pairingManager.reset()
        val current = _serverState.value
        _serverState.value = current.copy(
            pinCode = pairingManager.pinCode,
            qrToken = pairingManager.qrToken,
            trustedBrowserCount = 0,
        )
    }

    fun setStopped(error: String? = null) {
        _serverState.value = ServerUiState(
            running = false,
            trustedBrowserCount = pairingManager.trustedSessionCount(),
            error = error,
        )
    }
}
