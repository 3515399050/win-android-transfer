package com.huchuan.app.remote

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.util.concurrent.TimeUnit

interface SignalingListener {
    fun onRoomCreated(roomCode: String, iceServers: List<IceServerDto>)
    fun onJoined(roomCode: String, iceServers: List<IceServerDto>) {}
    fun onBoundJoined(paired: Boolean, peerDeviceName: String, iceServers: List<IceServerDto>) {}
    fun onPeerOnline(deviceName: String, iceServers: List<IceServerDto>) {}
    fun onPeerJoined(deviceName: String)
    fun onSignal(payload: JsonElement)
    fun onPeerLeft()
    fun onError(message: String)
    fun onClosed(reason: String)
}

class SignalingClient(
    private val listener: SignalingListener,
) {
    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }

    private val client = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .build()

    @Volatile
    private var webSocket: WebSocket? = null

    fun connectAndCreateRoom(rawServerUrl: String, deviceName: String) {
        openSocket(rawServerUrl) {
            SignalEnvelope(type = "create_room", deviceName = deviceName)
        }
    }

    fun connectAndJoinRoom(rawServerUrl: String, roomCode: String, deviceName: String) {
        openSocket(rawServerUrl) {
            SignalEnvelope(type = "join_room", room = roomCode, deviceName = deviceName)
        }
    }

    fun connectAndJoinBound(rawServerUrl: String, pairKey: String, deviceName: String) {
        openSocket(rawServerUrl) {
            SignalEnvelope(type = "join_bound", pairKey = pairKey, role = "phone", deviceName = deviceName)
        }
    }

    private fun openSocket(rawServerUrl: String, onOpenEnvelope: () -> SignalEnvelope) {
        close()
        val wsUrl = RemoteProtocol.normalizeServerWsUrl(rawServerUrl)
        val request = Request.Builder().url(wsUrl).build()
        webSocket = client.newWebSocket(
            request,
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    sendEnvelope(onOpenEnvelope())
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val env = runCatching { json.decodeFromString<SignalEnvelope>(text) }.getOrNull() ?: return
                    when (env.type) {
                        "room_created" -> listener.onRoomCreated(
                            roomCode = env.room.orEmpty(),
                            iceServers = env.iceServers.orEmpty(),
                        )
                        "joined" -> listener.onJoined(
                            roomCode = env.room.orEmpty(),
                            iceServers = env.iceServers.orEmpty(),
                        )
                        "bound_joined" -> listener.onBoundJoined(
                            paired = env.paired == true,
                            peerDeviceName = env.peerDeviceName.orEmpty().ifBlank { "Windows 浏览器" },
                            iceServers = env.iceServers.orEmpty(),
                        )
                        "peer_online" -> listener.onPeerOnline(
                            deviceName = env.deviceName.orEmpty().ifBlank { "Windows 浏览器" },
                            iceServers = env.iceServers.orEmpty(),
                        )
                        "peer_joined" -> listener.onPeerJoined(env.deviceName.orEmpty().ifBlank { "Windows 浏览器" })
                        "signal" -> env.payload?.let { listener.onSignal(it) }
                        "peer_left" -> listener.onPeerLeft()
                        "error" -> listener.onError(env.error ?: "信令错误")
                    }
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    listener.onError(t.message ?: "无法连接信令服务器")
                    listener.onClosed("信令连接中断")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    listener.onClosed(reason.ifBlank { "信令已断开" })
                }
            },
        )
    }

    fun sendSignal(roomCode: String?, payload: JsonElement) {
        sendEnvelope(
            SignalEnvelope(
                type = "signal",
                room = roomCode?.takeIf { it.isNotBlank() },
                payload = payload,
            ),
        )
    }

    fun leaveRoom() {
        sendEnvelope(SignalEnvelope(type = "leave_room"))
    }

    fun close() {
        webSocket?.let {
            runCatching { it.send(json.encodeToString(SignalEnvelope(type = "leave_room"))) }
            runCatching { it.close(1000, "closed") }
        }
        webSocket = null
    }

    private fun sendEnvelope(env: SignalEnvelope) {
        webSocket?.send(json.encodeToString(env))
    }
}
