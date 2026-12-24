package com.huchuan.app.remote

import android.content.Context
import com.huchuan.app.core.FileRecord
import com.huchuan.app.service.ServiceStateHolder
import com.huchuan.app.storage.MediaStoreFileSinkFactory
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.JsonElement
import java.util.concurrent.atomic.AtomicLong

data class RemoteUiState(
    val active: Boolean = false,
    val connected: Boolean = false,
    val serverUrl: String = RemoteProtocol.DEFAULT_SIGNALING_SERVER_URL,
    val roomCode: String = "",
    val shareUrl: String = "",
    val peerName: String? = null,
    val statusLabel: String = "未开启",
    val error: String? = null,
)

object RemoteSessionManager {
    private const val PREFS_NAME = "remote_prefs"
    private const val KEY_SERVER_URL = "server_url"

    private val _state = MutableStateFlow(RemoteUiState())
    val state: StateFlow<RemoteUiState> = _state.asStateFlow()

    @Volatile
    private var signalingClient: SignalingClient? = null

    @Volatile
    private var peerSession: WebRtcPeerSession? = null

    @Volatile
    private var currentIceServers: List<IceServerDto> = emptyList()

    private val sessionGen = AtomicLong(0L)

    fun loadSavedServerUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_SERVER_URL, null)
            ?.takeIf { it.isNotBlank() }
            ?: RemoteProtocol.DEFAULT_SIGNALING_SERVER_URL
        _state.value = _state.value.copy(serverUrl = url)
        return url
    }

    fun start(context: Context, rawServerUrl: String) {
        stop()
        val trimmed = rawServerUrl.trim()
        val normalizedWs = runCatching { RemoteProtocol.normalizeServerWsUrl(trimmed) }
            .getOrElse {
                _state.value = _state.value.copy(
                    active = false,
                    error = it.message ?: "信令服务器地址无效",
                )
                return
            }

        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVER_URL, trimmed)
            .apply()

        _state.value = RemoteUiState(
            active = true,
            serverUrl = trimmed,
            statusLabel = "连接信令中...",
        )

        val myGen = sessionGen.incrementAndGet()
        val appCtx = context.applicationContext
        val client = SignalingClient(
            object : SignalingListener {
                override fun onRoomCreated(roomCode: String, iceServers: List<IceServerDto>) {
                    if (sessionGen.get() != myGen) return
                    currentIceServers = iceServers
                    val shareUrl = RemoteProtocol.buildShareRoomUrl(trimmed, roomCode)
                    _state.value = _state.value.copy(
                        active = true,
                        roomCode = roomCode,
                        shareUrl = shareUrl,
                        statusLabel = "等待电脑输入房间码",
                        error = null,
                    )
                }

                override fun onPeerJoined(deviceName: String) {
                    if (sessionGen.get() != myGen) return
                    val room = _state.value.roomCode
                    val session = ensurePeerSession(appCtx, room)
                    session.startOffer(currentIceServers, deviceName)
                }

                override fun onSignal(payload: JsonElement) {
                    if (sessionGen.get() != myGen) return
                    peerSession?.handleSignal(payload)
                }

                override fun onPeerLeft() {
                    if (sessionGen.get() != myGen) return
                    peerSession?.closePeer()
                    _state.value = _state.value.copy(
                        connected = false,
                        peerName = null,
                        statusLabel = "等待电脑重新连接",
                    )
                }

                override fun onError(message: String) {
                    if (sessionGen.get() != myGen) return
                    _state.value = _state.value.copy(error = message)
                }

                override fun onClosed(reason: String) {
                    if (sessionGen.get() != myGen) return
                    if (_state.value.active && !_state.value.connected) {
                        _state.value = _state.value.copy(
                            active = false,
                            statusLabel = reason,
                        )
                    }
                }
            },
        )
        signalingClient = client
        client.connectAndCreateRoom(normalizedWs, ServiceStateHolder.store.deviceName)
    }

    private fun ensurePeerSession(appCtx: Context, roomCode: String): WebRtcPeerSession {
        peerSession?.release()
        return WebRtcPeerSession(
            context = appCtx,
            store = ServiceStateHolder.store,
            sinkFactory = MediaStoreFileSinkFactory(appCtx),
            sendSignal = { payload -> signalingClient?.sendSignal(roomCode, payload) },
            onStatusChange = { connected, label, peerName ->
                _state.value = _state.value.copy(
                    connected = connected,
                    statusLabel = label,
                    peerName = peerName,
                )
            },
        ).also { peerSession = it }
    }

    fun isConnected(): Boolean = peerSession?.isChannelOpen() == true

    fun sendMessage(content: String): Boolean {
        val session = peerSession ?: return false
        if (!session.isChannelOpen()) return false
        session.sendMessage(content)
        return true
    }

    fun sendFileIfConnected(record: FileRecord): Boolean {
        val session = peerSession ?: return false
        if (!session.isChannelOpen()) return false
        session.sendFile(record)
        return true
    }

    fun stop() {
        sessionGen.incrementAndGet()
        signalingClient?.close()
        signalingClient = null
        peerSession?.release()
        peerSession = null
        currentIceServers = emptyList()
        _state.value = RemoteUiState(serverUrl = _state.value.serverUrl)
    }
}
