package com.huchuan.app.remote

import com.huchuan.app.core.Sha256Utils
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

data class DecodedChunk(
    val fileTagHex: String,
    val offset: Long,
    val payload: ByteArray,
)

@Serializable
data class IceServerDto(
    val urls: List<String> = emptyList(),
    val username: String? = null,
    val credential: String? = null,
)

@Serializable
data class SignalEnvelope(
    val type: String,
    val room: String? = null,
    val pairKey: String? = null,
    val role: String? = null,
    val deviceName: String? = null,
    val peerDeviceName: String? = null,
    val paired: Boolean? = null,
    val payload: JsonElement? = null,
    val iceServers: List<IceServerDto>? = null,
    val error: String? = null,
    val retryAfterSec: Int? = null,
)

@Serializable
data class RemoteControlMessage(
    val type: String,
    val id: String? = null,
    val fileTag: String? = null,
    val name: String? = null,
    val mimeType: String? = null,
    val sizeBytes: Long? = null,
    val sha256: String? = null,
    val content: String? = null,
    val deviceName: String? = null,
    val error: String? = null,
    val timestampMs: Long? = null,
)

object RemoteProtocol {
    const val DEFAULT_SIGNALING_SERVER_URL = "http://8.137.99.122:8787"
    const val FRAME_HEADER_SIZE = 16
    const val CHUNK_SIZE = 16 * 1024
    const val HIGH_WATER_MARK = 1024 * 1024L
    const val LOW_WATER_MARK = 256 * 1024L

    fun fileTagFromId(fileId: String): String {
        val hex = Sha256Utils.sha256Hex(fileId.toByteArray(StandardCharsets.UTF_8))
        return hex.substring(0, 16)
    }

    fun encodeChunkFrame(
        fileTagHex: String,
        offset: Long,
        payload: ByteArray,
        length: Int = payload.size,
    ): ByteArray {
        require(fileTagHex.length == 16) { "fileTagHex must be 16 hex chars" }
        require(offset >= 0L) { "offset must be non-negative" }
        require(length in 0..payload.size) { "invalid payload length" }

        val frame = ByteArray(FRAME_HEADER_SIZE + length)
        for (i in 0 until 8) {
            frame[i] = fileTagHex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
        ByteBuffer.wrap(frame, 8, 8).order(ByteOrder.BIG_ENDIAN).putLong(offset)
        if (length > 0) {
            System.arraycopy(payload, 0, frame, FRAME_HEADER_SIZE, length)
        }
        return frame
    }

    fun decodeChunkFrame(bytes: ByteArray): DecodedChunk {
        require(bytes.size >= FRAME_HEADER_SIZE) { "Chunk frame too short: ${bytes.size}" }
        val tagBytes = bytes.copyOfRange(0, 8)
        val fileTagHex = Sha256Utils.toHex(tagBytes)
        val offset = ByteBuffer.wrap(bytes, 8, 8).order(ByteOrder.BIG_ENDIAN).long
        val payload = bytes.copyOfRange(FRAME_HEADER_SIZE, bytes.size)
        return DecodedChunk(fileTagHex = fileTagHex, offset = offset, payload = payload)
    }

    fun normalizeServerWsUrl(raw: String): String {
        val trimmed = raw.trim().trimEnd('/')
        require(trimmed.isNotEmpty()) { "信令服务器地址不能为空" }
        val base = when {
            trimmed.startsWith("https://", ignoreCase = true) -> "wss://" + trimmed.substring(8)
            trimmed.startsWith("http://", ignoreCase = true) -> "ws://" + trimmed.substring(7)
            trimmed.startsWith("wss://", ignoreCase = true) || trimmed.startsWith("ws://", ignoreCase = true) -> trimmed
            else -> "wss://$trimmed"
        }
        return if (base.endsWith("/ws", ignoreCase = true)) base else "$base/ws"
    }

    fun isValidPairKey(key: String): Boolean {
        if (key.length !in 24..128) return false
        return key.all { ch ->
            ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' || ch == '_'
        }
    }

    fun buildShareRoomUrl(rawServerUrl: String, roomCode: String): String {
        val trimmed = rawServerUrl.trim().trimEnd('/').removeSuffix("/ws")
        val httpBase = when {
            trimmed.startsWith("wss://", ignoreCase = true) -> "https://" + trimmed.substring(6)
            trimmed.startsWith("ws://", ignoreCase = true) -> "http://" + trimmed.substring(5)
            trimmed.startsWith("https://", ignoreCase = true) || trimmed.startsWith("http://", ignoreCase = true) -> trimmed
            else -> "https://$trimmed"
        }
        return "$httpBase/?room=$roomCode"
    }
}
