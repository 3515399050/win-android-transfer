package com.huchuan.app.remote

import android.content.Context
import com.huchuan.app.core.FileRecord
import com.huchuan.app.service.ServiceStateHolder
import com.huchuan.app.service.TransferForegroundService
import com.huchuan.app.storage.MediaStoreFileSinkFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.concurrent.atomic.AtomicLong

data class RemoteUiState(
    val active: Boolean = false,
    val connected: Boolean = false,
    val serverUrl: String = RemoteProtocol.DEFAULT_SIGNALING_SERVER_URL,
    val isBound: Boolean = false,
    val boundPcName: String? = null,
    val roomCode: String = "",
    val shareUrl: String = "",
    val peerName: String? = null,
    val statusLabel: String = "未开启",
    val error: String? = null,
)

object RemoteSessionManager {
    private const val PREFS_NAME = "remote_prefs"
    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_BOUND_SERVER_URL = "bound_server_url"
    private const val KEY_BOUND_PAIR_KEY = "bound_pair_key"
    private const val KEY_BOUND_PC_NAME = "bound_pc_name"

    private val _state = MutableStateFlow(RemoteUiState())
    val state: StateFlow<RemoteUiState> = _state.asStateFlow()

    @Volatile
    private var signalingClient: SignalingClient? = null

    @Volatile
    private var peerSession: WebRtcPeerSession? = null

    @Volatile
    private var currentIceServers: List<IceServerDto> = emptyList()

    private val sessionGen = AtomicLong(0L)
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun loadSavedServerUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val url = prefs.getString(KEY_SERVER_URL, null)
            ?.takeIf { it.isNotBlank() }
            ?: RemoteProtocol.DEFAULT_SIGNALING_SERVER_URL
        val boundKey = prefs.getString(KEY_BOUND_PAIR_KEY, null)?.takeIf { RemoteProtocol.isValidPairKey(it) }
        val boundPc = prefs.getString(KEY_BOUND_PC_NAME, null)?.takeIf { it.isNotBlank() }
        _state.value = _state.value.copy(
            serverUrl = url,
            isBound = boundKey != null,
            boundPcName = boundPc,
        )
        return url
    }

    fun bindByQr(context: Context, rawServerUrl: String, pairKey: String, preferLan: Boolean) {
        val trimmed = rawServerUrl.trim()
        if (!RemoteProtocol.isValidPairKey(pairKey)) {
            _state.value = _state.value.copy(error = "绑定凭证无效")
            return
        }
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVER_URL, trimmed)
            .putString(KEY_BOUND_SERVER_URL, trimmed)
            .putString(KEY_BOUND_PAIR_KEY, pairKey)
            .remove(KEY_BOUND_PC_NAME)
            .apply()
        connectBoundInternal(context, trimmed, pairKey, preferLan)
    }

    fun autoConnectIfBound(context: Context, preferLan: Boolean = true) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pairKey = prefs.getString(KEY_BOUND_PAIR_KEY, null)?.takeIf { RemoteProtocol.isValidPairKey(it) } ?: return
        val serverUrl = prefs.getString(KEY_BOUND_SERVER_URL, null)
            ?.takeIf { it.isNotBlank() }
            ?: prefs.getString(KEY_SERVER_URL, null)?.takeIf { it.isNotBlank() }
            ?: RemoteProtocol.DEFAULT_SIGNALING_SERVER_URL
        if (signalingClient != null && _state.value.active) return
        connectBoundInternal(context, serverUrl, pairKey, preferLan)
    }

    fun reconnectBound(context: Context, preferLan: Boolean = true) {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val pairKey = prefs.getString(KEY_BOUND_PAIR_KEY, null)?.takeIf { RemoteProtocol.isValidPairKey(it) } ?: return
        val serverUrl = prefs.getString(KEY_BOUND_SERVER_URL, null)
            ?.takeIf { it.isNotBlank() }
            ?: prefs.getString(KEY_SERVER_URL, null)?.takeIf { it.isNotBlank() }
            ?: RemoteProtocol.DEFAULT_SIGNALING_SERVER_URL
        connectBoundInternal(context, serverUrl, pairKey, preferLan)
    }

    fun unbind(context: Context) {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_BOUND_SERVER_URL)
            .remove(KEY_BOUND_PAIR_KEY)
            .remove(KEY_BOUND_PC_NAME)
            .apply()
        stop()
        _state.value = RemoteUiState(serverUrl = _state.value.serverUrl)
    }

    private fun connectBoundInternal(context: Context, rawServerUrl: String, pairKey: String, preferLan: Boolean) {
        stop()
        val trimmed = rawServerUrl.trim()
        val normalizedWs = runCatching { RemoteProtocol.normalizeServerWsUrl(trimmed) }
            .getOrElse {
                _state.value = _state.value.copy(
                    active = false,
                    isBound = true,
                    error = it.message ?: "服务器地址无效",
                )
                return
            }

        val appCtx = context.applicationContext
        val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val savedPcName = prefs.getString(KEY_BOUND_PC_NAME, null)?.takeIf { it.isNotBlank() }
        if (preferLan && !ServiceStateHolder.serverState.value.running) {
            TransferForegroundService.start(appCtx)
        }

        _state.value = RemoteUiState(
            active = true,
            serverUrl = trimmed,
            isBound = true,
            boundPcName = savedPcName,
            statusLabel = "正在连接已绑定电脑...",
        )

        val myGen = sessionGen.incrementAndGet()
        val client = SignalingClient(
            object : SignalingListener {
                override fun onRoomCreated(roomCode: String, iceServers: List<IceServerDto>) {}

                override fun onBoundJoined(paired: Boolean, peerDeviceName: String, iceServers: List<IceServerDto>) {
                    if (sessionGen.get() != myGen) return
                    currentIceServers = iceServers
                    if (paired && peerDeviceName.isNotBlank()) {
                        prefs.edit().putString(KEY_BOUND_PC_NAME, peerDeviceName).apply()
                    }
                    _state.value = _state.value.copy(
                        active = true,
                        isBound = true,
                        boundPcName = if (paired) peerDeviceName else _state.value.boundPcName,
                        statusLabel = if (paired) {
                            if (preferLan) "电脑在线，正在准备局域网直连..." else "电脑在线，正在建立 P2P..."
                        } else {
                            "等待电脑打开网页..."
                        },
                        error = null,
                    )
                }

                override fun onPeerOnline(deviceName: String, iceServers: List<IceServerDto>) {
                    if (sessionGen.get() != myGen) return
                    currentIceServers = iceServers
                    if (deviceName.isNotBlank()) {
                        prefs.edit().putString(KEY_BOUND_PC_NAME, deviceName).apply()
                    }
                    _state.value = _state.value.copy(
                        active = true,
                        isBound = true,
                        boundPcName = deviceName,
                        peerName = deviceName,
                        statusLabel = if (preferLan) "已上线，正在发送局域网直连地址..." else "正在建立 P2P 连接...",
                        error = null,
                    )
                    if (preferLan) {
                        sendLanOfferAsync(myGen, null)
                    } else {
                        ensurePeerSession(appCtx, null).startOffer(currentIceServers, deviceName)
                    }
                }

                override fun onPeerJoined(deviceName: String) {}

                override fun onSignal(payload: JsonElement) {
                    if (sessionGen.get() != myGen) return
                    val signalType = runCatching { payload.jsonObject["type"]?.jsonPrimitive?.content }.getOrNull()
                    if (signalType == "request_webrtc") {
                        val pcName = _state.value.boundPcName ?: "Windows 浏览器"
                        ensurePeerSession(appCtx, null).startOffer(currentIceServers, pcName)
                        return
                    }
                    peerSession?.handleSignal(payload)
                }

                override fun onPeerLeft() {
                    if (sessionGen.get() != myGen) return
                    peerSession?.closePeer()
                    _state.value = _state.value.copy(
                        connected = false,
                        statusLabel = "电脑网页已关闭或正在跳转",
                    )
                }

                override fun onError(message: String) {
                    if (sessionGen.get() != myGen) return
                    _state.value = _state.value.copy(error = message)
                }

                override fun onClosed(reason: String) {
                    if (sessionGen.get() != myGen) return
                    val label = _state.value.statusLabel
                    if (_state.value.active && !_state.value.connected && !label.contains("浏览器") && !label.contains("跳转")) {
                        _state.value = _state.value.copy(
                            active = false,
                            statusLabel = reason,
                        )
                    }
                }
            },
        )
        signalingClient = client
        client.connectAndJoinBound(normalizedWs, pairKey, ServiceStateHolder.store.deviceName)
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

    fun joinByQr(context: Context, rawServerUrl: String, roomCode: String, preferLan: Boolean) {
        stop()
        val trimmed = rawServerUrl.trim()
        val normalizedWs = runCatching { RemoteProtocol.normalizeServerWsUrl(trimmed) }
            .getOrElse {
                _state.value = _state.value.copy(
                    active = false,
                    error = it.message ?: "二维码里的服务器地址无效",
                )
                return
            }

        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_SERVER_URL, trimmed)
            .apply()

        val appCtx = context.applicationContext
        if (preferLan && !ServiceStateHolder.serverState.value.running) {
            TransferForegroundService.start(appCtx)
        }

        _state.value = RemoteUiState(
            active = true,
            serverUrl = trimmed,
            roomCode = roomCode,
            statusLabel = "正在连接电脑...",
        )

        val myGen = sessionGen.incrementAndGet()
        val client = SignalingClient(
            object : SignalingListener {
                override fun onRoomCreated(roomCode: String, iceServers: List<IceServerDto>) {}

                override fun onJoined(roomCode: String, iceServers: List<IceServerDto>) {
                    if (sessionGen.get() != myGen) return
                    currentIceServers = iceServers
                    val targetRoom = roomCode.ifBlank { _state.value.roomCode }
                    _state.value = _state.value.copy(
                        active = true,
                        roomCode = targetRoom,
                        statusLabel = if (preferLan) "正在准备局域网直连..." else "正在建立 P2P 连接...",
                        error = null,
                    )
                    if (preferLan) {
                        sendLanOfferAsync(myGen, targetRoom)
                    } else {
                        val session = ensurePeerSession(appCtx, targetRoom)
                        session.startOffer(currentIceServers, "Windows 浏览器")
                    }
                }

                override fun onPeerJoined(deviceName: String) {}

                override fun onSignal(payload: JsonElement) {
                    if (sessionGen.get() != myGen) return
                    val signalType = runCatching { payload.jsonObject["type"]?.jsonPrimitive?.content }.getOrNull()
                    if (signalType == "request_webrtc") {
                        val targetRoom = _state.value.roomCode
                        val session = ensurePeerSession(appCtx, targetRoom)
                        session.startOffer(currentIceServers, "Windows 浏览器")
                        return
                    }
                    peerSession?.handleSignal(payload)
                }

                override fun onPeerLeft() {
                    if (sessionGen.get() != myGen) return
                    peerSession?.closePeer()
                    _state.value = _state.value.copy(
                        connected = false,
                        peerName = null,
                        statusLabel = "电脑已离开",
                    )
                }

                override fun onError(message: String) {
                    if (sessionGen.get() != myGen) return
                    _state.value = _state.value.copy(error = message)
                }

                override fun onClosed(reason: String) {
                    if (sessionGen.get() != myGen) return
                    if (_state.value.active && !_state.value.connected && !_state.value.statusLabel.contains("浏览器")) {
                        _state.value = _state.value.copy(
                            active = false,
                            statusLabel = reason,
                        )
                    }
                }
            },
        )
        signalingClient = client
        client.connectAndJoinRoom(normalizedWs, roomCode, ServiceStateHolder.store.deviceName)
    }

    private fun sendLanOfferAsync(myGen: Long, roomCode: String?) {
        ioScope.launch {
            var server = ServiceStateHolder.serverState.value
            repeat(50) { attempt ->
                if (sessionGen.get() != myGen) return@launch
                if (server.running && server.candidateIps.isNotEmpty()) return@repeat
                if (attempt == 15 && server.running && server.candidateIps.isEmpty()) {
                    ServiceStateHolder.refreshIps()
                }
                delay(100L)
                server = ServiceStateHolder.serverState.value
            }
            if (sessionGen.get() != myGen) return@launch

            val urls = if (server.running) {
                server.candidateIps.map { ip -> server.buildUrl(ip, includeToken = true) }
            } else {
                emptyList()
            }
            val payload = buildJsonObject {
                put("type", "lan_offer")
                put("port", server.port)
                put("deviceName", ServiceStateHolder.store.deviceName)
                put(
                    "urls",
                    buildJsonArray {
                        urls.forEach { url -> add(JsonPrimitive(url)) }
                    },
                )
            }
            signalingClient?.sendSignal(roomCode, payload)
            _state.value = _state.value.copy(
                statusLabel = if (urls.isNotEmpty()) {
                    "已发送局域网地址，请在电脑浏览器查看"
                } else {
                    "未获取到局域网地址，正等待电脑切换 P2P"
                },
            )
        }
    }

    private fun ensurePeerSession(appCtx: Context, roomCode: String?): WebRtcPeerSession {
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
        _state.value = RemoteUiState(
            serverUrl = _state.value.serverUrl,
            isBound = _state.value.isBound,
            boundPcName = _state.value.boundPcName,
        )
    }
}
