package com.huchuan.app.remote

import android.content.Context
import com.huchuan.app.core.Direction
import com.huchuan.app.core.FileRecord
import com.huchuan.app.core.Sha256Utils
import com.huchuan.app.core.TransferSessionStore
import com.huchuan.app.server.IncomingFileSink
import com.huchuan.app.server.IncomingFileSinkFactory
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class WebRtcPeerSession(
    context: Context,
    private val store: TransferSessionStore,
    private val sinkFactory: IncomingFileSinkFactory,
    private val sendSignal: (JsonElement) -> Unit,
    private val onStatusChange: (connected: Boolean, label: String, peerName: String?) -> Unit,
) {
    companion object {
        private val initialized = AtomicBoolean(false)

        private fun ensureFactoryInitialized(context: Context) {
            if (initialized.compareAndSet(false, true)) {
                val options = PeerConnectionFactory.InitializationOptions
                    .builder(context.applicationContext)
                    .createInitializationOptions()
                PeerConnectionFactory.initialize(options)
            }
        }
    }

    private val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = false
    }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val factory: PeerConnectionFactory
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null
    private val incomingByTag = ConcurrentHashMap<String, IncomingEntry>()
    private val bufferMonitor = Object()

    @Volatile
    private var peerName: String? = null

    private data class IncomingEntry(
        val id: String,
        val tag: String,
        val expectedSha256: String?,
        val sink: IncomingFileSink,
        val output: OutputStream,
        val digest: MessageDigest,
        var receivedBytes: Long = 0L,
        val startNs: Long = System.nanoTime(),
        var lastEmitMs: Long = 0L,
        @Volatile var cancelled: Boolean = false,
    )

    init {
        ensureFactoryInitialized(context)
        factory = PeerConnectionFactory.builder().createPeerConnectionFactory()
    }

    fun startOffer(iceServers: List<IceServerDto>, remotePeerName: String) {
        closePeer()
        peerName = remotePeerName
        onStatusChange(false, "P2P 打洞中...", peerName)

        val webrtcIce = iceServers.mapNotNull { dto ->
            if (dto.urls.isEmpty()) return@mapNotNull null
            val builder = PeerConnection.IceServer.builder(dto.urls)
            if (!dto.username.isNullOrBlank() && !dto.credential.isNullOrBlank()) {
                builder.setUsername(dto.username).setPassword(dto.credential)
            }
            builder.createIceServer()
        }.ifEmpty {
            listOf(PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer())
        }

        val config = PeerConnection.RTCConfiguration(webrtcIce).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }

        val pc = factory.createPeerConnection(
            config,
            object : PeerConnection.Observer {
                override fun onSignalingChange(newState: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(newState: PeerConnection.IceConnectionState?) {
                    when (newState) {
                        PeerConnection.IceConnectionState.CONNECTED,
                        PeerConnection.IceConnectionState.COMPLETED,
                        -> reportTransportType()
                        PeerConnection.IceConnectionState.FAILED -> onStatusChange(false, "打洞失败，可配置 TURN 兜底", peerName)
                        PeerConnection.IceConnectionState.DISCONNECTED,
                        PeerConnection.IceConnectionState.CLOSED,
                        -> onStatusChange(false, "连接已断开", peerName)
                        else -> {}
                    }
                }
                override fun onIceConnectionReceivingChange(receiving: Boolean) {}
                override fun onIceGatheringChange(newState: PeerConnection.IceGatheringState?) {}
                override fun onIceCandidate(candidate: IceCandidate?) {
                    if (candidate == null) return
                    val payload = buildJsonObject {
                        put("type", "ice")
                        put(
                            "candidate",
                            buildJsonObject {
                                put("candidate", candidate.sdp)
                                put("sdpMid", candidate.sdpMid)
                                put("sdpMLineIndex", candidate.sdpMLineIndex)
                            },
                        )
                    }
                    sendSignal(payload)
                }
                override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
                override fun onAddStream(stream: MediaStream?) {}
                override fun onRemoveStream(stream: MediaStream?) {}
                override fun onDataChannel(dc: DataChannel?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(receiver: RtpReceiver?, streams: Array<out MediaStream>?) {}
            },
        ) ?: run {
            onStatusChange(false, "初始化 WebRTC 失败", peerName)
            return
        }

        peerConnection = pc
        val init = DataChannel.Init().apply {
            ordered = true
            maxRetransmits = -1
        }
        val dc = pc.createDataChannel("transfer", init)
        dataChannel = dc
        dc.registerObserver(createChannelObserver(dc))

        pc.createOffer(
            object : SdpObserver {
                override fun onCreateSuccess(sdp: SessionDescription?) {
                    if (sdp == null) return
                    pc.setLocalDescription(simpleSdpObserver(), sdp)
                    val payload = buildJsonObject {
                        put("type", "offer")
                        put("sdp", sdp.description)
                    }
                    sendSignal(payload)
                }
                override fun onSetSuccess() {}
                override fun onCreateFailure(err: String?) {
                    onStatusChange(false, "创建连接失败: ${err.orEmpty()}", peerName)
                }
                override fun onSetFailure(err: String?) {}
            },
            MediaConstraints(),
        )
    }

    fun handleSignal(payload: JsonElement) {
        val pc = peerConnection ?: return
        val obj = runCatching { payload.jsonObject }.getOrNull() ?: return
        val type = obj["type"]?.jsonPrimitive?.content ?: return
        when (type) {
            "answer" -> {
                val sdp = obj["sdp"]?.jsonPrimitive?.content ?: return
                pc.setRemoteDescription(simpleSdpObserver(), SessionDescription(SessionDescription.Type.ANSWER, sdp))
            }
            "ice" -> {
                val candObj = obj["candidate"]?.jsonObject ?: return
                val cand = candObj["candidate"]?.jsonPrimitive?.content ?: return
                val mid = candObj["sdpMid"]?.jsonPrimitive?.content ?: ""
                val idx = candObj["sdpMLineIndex"]?.jsonPrimitive?.intOrNull ?: 0
                pc.addIceCandidate(IceCandidate(mid, idx, cand))
            }
        }
    }

    fun isChannelOpen(): Boolean = dataChannel?.state() == DataChannel.State.OPEN

    fun sendMessage(content: String) {
        val msg = store.addMessage(Direction.PHONE_TO_PC, content)
        sendControl(
            RemoteControlMessage(
                type = "message",
                id = msg.id,
                content = msg.content,
                timestampMs = msg.timestampMs,
            ),
        )
    }

    fun sendFile(record: FileRecord) {
        val source = store.getOutgoingSource(record.id) ?: return
        val dc = dataChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return

        val cancelFlag = store.registerActiveTransfer(record.id) {
            sendControl(RemoteControlMessage(type = "file_cancel", id = record.id))
        }
        val tag = RemoteProtocol.fileTagFromId(record.id)

        scope.launch {
            sendControl(
                RemoteControlMessage(
                    type = "file_offer",
                    id = record.id,
                    fileTag = tag,
                    name = record.name,
                    mimeType = record.mimeType,
                    sizeBytes = record.sizeBytes,
                    sha256 = record.sha256,
                ),
            )
            val startNs = System.nanoTime()
            var offset = 0L
            var lastEmitMs = 0L
            try {
                source.openStream().use { input ->
                    val chunkBuf = ByteArray(RemoteProtocol.CHUNK_SIZE)
                    while (true) {
                        if (cancelFlag.get() || dc.state() != DataChannel.State.OPEN) {
                            store.cancelTransfer(record.id)
                            return@launch
                        }
                        val read = input.read(chunkBuf)
                        if (read <= 0) break
                        waitForBuffer(dc)
                        val frame = RemoteProtocol.encodeChunkFrame(tag, offset, chunkBuf, read)
                        dc.send(DataChannel.Buffer(ByteBuffer.wrap(frame), true))
                        offset += read

                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastEmitMs >= 120L) {
                            store.updateProgress(record.id, offset, calcSpeed(offset, startNs))
                            lastEmitMs = nowMs
                        }
                    }
                }
                sendControl(
                    RemoteControlMessage(
                        type = "file_done",
                        id = record.id,
                        sizeBytes = offset,
                        sha256 = record.sha256,
                    ),
                )
                store.completeFile(record.id, sizeBytes = offset, sha256 = record.sha256)
            } catch (e: Exception) {
                val msg = e.message ?: "发送失败"
                store.failFile(record.id, msg)
                sendControl(RemoteControlMessage(type = "file_error", id = record.id, error = msg))
            } finally {
                store.finishActiveTransfer(record.id)
            }
        }
    }

    private fun waitForBuffer(dc: DataChannel) {
        synchronized(bufferMonitor) {
            while (dc.state() == DataChannel.State.OPEN && dc.bufferedAmount() > RemoteProtocol.HIGH_WATER_MARK) {
                bufferMonitor.wait(50L)
            }
        }
    }

    private fun createChannelObserver(dc: DataChannel) = object : DataChannel.Observer {
        override fun onBufferedAmountChange(previousAmount: Long) {
            if (dc.bufferedAmount() <= RemoteProtocol.LOW_WATER_MARK) {
                synchronized(bufferMonitor) { bufferMonitor.notifyAll() }
            }
        }

        override fun onStateChange() {
            when (dc.state()) {
                DataChannel.State.OPEN -> {
                    sendControl(RemoteControlMessage(type = "hello", deviceName = store.deviceName))
                    reportTransportType()
                }
                DataChannel.State.CLOSED -> {
                    synchronized(bufferMonitor) { bufferMonitor.notifyAll() }
                    onStatusChange(false, "P2P 通道已关闭", peerName)
                }
                else -> {}
            }
        }

        override fun onMessage(buffer: DataChannel.Buffer) {
            val data = buffer.data
            val bytes = ByteArray(data.remaining())
            data.get(bytes)
            if (buffer.binary) {
                handleBinaryChunk(bytes)
            } else {
                handleControlText(String(bytes, StandardCharsets.UTF_8))
            }
        }
    }

    private fun handleControlText(raw: String) {
        val msg = runCatching { json.decodeFromString<RemoteControlMessage>(raw) }.getOrNull() ?: return
        when (msg.type) {
            "hello" -> {
                peerName = msg.deviceName?.ifBlank { null } ?: peerName
                reportTransportType()
            }
            "message" -> {
                val text = msg.content?.trim().orEmpty()
                if (text.isNotEmpty()) {
                    store.addMessage(Direction.PC_TO_PHONE, text)
                }
            }
            "file_offer" -> {
                val id = msg.id?.takeIf { it.isNotBlank() } ?: UUID.randomUUID().toString()
                val tag = msg.fileTag?.takeIf { it.length == 16 } ?: RemoteProtocol.fileTagFromId(id)
                ioExecutor.execute {
                    runCatching {
                        val sink = sinkFactory.create(
                            desiredName = msg.name.orEmpty().ifBlank { "unnamed_file" },
                            mimeType = msg.mimeType.orEmpty().ifBlank { "application/octet-stream" },
                            existingNames = store.existingIncomingNames(),
                        )
                        val out = sink.openOutputStream()
                        val entry = IncomingEntry(
                            id = id,
                            tag = tag,
                            expectedSha256 = msg.sha256,
                            sink = sink,
                            output = out,
                            digest = Sha256Utils.newDigest(),
                        )
                        incomingByTag[tag] = entry
                        store.registerIncomingFile(
                            id = id,
                            name = sink.finalName,
                            mimeType = msg.mimeType.orEmpty().ifBlank { "application/octet-stream" },
                            sizeBytes = msg.sizeBytes ?: 0L,
                        )
                        store.registerActiveTransfer(id) {
                            entry.cancelled = true
                            sendControl(RemoteControlMessage(type = "file_cancel", id = id))
                        }
                    }.onFailure { err ->
                        sendControl(RemoteControlMessage(type = "file_error", id = id, error = err.message ?: "无法创建文件"))
                    }
                }
            }
            "file_done" -> {
                val id = msg.id ?: return
                ioExecutor.execute { finalizeIncoming(id, msg.sha256) }
            }
            "file_cancel" -> {
                val id = msg.id ?: return
                ioExecutor.execute { abortIncoming(id, "对方已取消") }
            }
        }
    }

    private fun handleBinaryChunk(bytes: ByteArray) {
        val decoded = runCatching { RemoteProtocol.decodeChunkFrame(bytes) }.getOrNull() ?: return
        ioExecutor.execute {
            val entry = incomingByTag[decoded.fileTagHex] ?: return@execute
            if (entry.cancelled) return@execute
            runCatching {
                entry.output.write(decoded.payload)
                entry.digest.update(decoded.payload)
                entry.receivedBytes += decoded.payload.size
                val nowMs = System.currentTimeMillis()
                if (nowMs - entry.lastEmitMs >= 120L) {
                    store.updateProgress(entry.id, entry.receivedBytes, calcSpeed(entry.receivedBytes, entry.startNs))
                    entry.lastEmitMs = nowMs
                }
            }.onFailure {
                abortIncoming(entry.id, it.message ?: "写入失败")
            }
        }
    }

    private fun finalizeIncoming(id: String, remoteSha: String?) {
        val entry = incomingByTag.values.find { it.id == id } ?: return
        incomingByTag.remove(entry.tag)
        runCatching { entry.output.flush(); entry.output.close() }
        if (entry.cancelled) {
            entry.sink.abort()
            store.finishActiveTransfer(id)
            return
        }
        val actualSha = Sha256Utils.toHex(entry.digest.digest())
        val expected = entry.expectedSha256 ?: remoteSha
        if (!Sha256Utils.verify(expected, actualSha)) {
            entry.sink.abort()
            store.failFile(id, "SHA-256 校验失败")
        } else {
            entry.sink.commit()
            store.completeFile(id, finalName = entry.sink.finalName, sizeBytes = entry.receivedBytes, sha256 = actualSha)
        }
        store.finishActiveTransfer(id)
    }

    private fun abortIncoming(id: String, reason: String) {
        val entry = incomingByTag.values.find { it.id == id }
        if (entry != null) {
            entry.cancelled = true
            incomingByTag.remove(entry.tag)
            runCatching { entry.output.close() }
            entry.sink.abort()
        }
        store.cancelTransfer(id)
        store.finishActiveTransfer(id)
    }

    private fun reportTransportType() {
        val pc = peerConnection ?: return
        pc.getStats { report ->
            val stats = report.statsMap.values
            val selected = stats.firstOrNull { st ->
                st.type == "candidate-pair" &&
                    st.members["state"] == "succeeded" &&
                    (st.members["nominated"] == true || st.members["selected"] == true)
            }
            val localId = selected?.members?.get("localCandidateId") as? String
            val remoteId = selected?.members?.get("remoteCandidateId") as? String
            val localType = stats.firstOrNull { it.id == localId }?.members?.get("candidateType") as? String
            val remoteType = stats.firstOrNull { it.id == remoteId }?.members?.get("candidateType") as? String
            val isRelay = localType == "relay" || remoteType == "relay"
            val label = if (isRelay) "已连接 · TURN 中继" else "已连接 · P2P 直连"
            onStatusChange(isChannelOpen(), label, peerName)
        }
    }

    private fun sendControl(msg: RemoteControlMessage) {
        val dc = dataChannel ?: return
        if (dc.state() != DataChannel.State.OPEN) return
        val bytes = json.encodeToString(msg).toByteArray(StandardCharsets.UTF_8)
        dc.send(DataChannel.Buffer(ByteBuffer.wrap(bytes), false))
    }

    private fun calcSpeed(bytes: Long, startNs: Long): Long {
        val sec = (System.nanoTime() - startNs) / 1_000_000_000.0
        return if (sec <= 0.001) bytes else (bytes / sec).toLong().coerceAtLeast(0L)
    }

    private fun simpleSdpObserver() = object : SdpObserver {
        override fun onCreateSuccess(sdp: SessionDescription?) {}
        override fun onSetSuccess() {}
        override fun onCreateFailure(err: String?) {}
        override fun onSetFailure(err: String?) {}
    }

    fun closePeer() {
        incomingByTag.values.forEach {
            it.cancelled = true
            runCatching { it.output.close() }
            it.sink.abort()
            store.finishActiveTransfer(it.id)
        }
        incomingByTag.clear()
        synchronized(bufferMonitor) { bufferMonitor.notifyAll() }
        runCatching { dataChannel?.dispose() }
        runCatching { peerConnection?.dispose() }
        dataChannel = null
        peerConnection = null
    }

    fun release() {
        closePeer()
        scope.cancel()
        ioExecutor.shutdownNow()
        runCatching { factory.dispose() }
    }
}
