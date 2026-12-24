package com.huchuan.app.core

import kotlinx.serialization.Serializable

@Serializable
enum class Direction {
    PC_TO_PHONE,
    PHONE_TO_PC,
}

@Serializable
enum class TransferStatus {
    QUEUED,
    TRANSFERRING,
    COMPLETED,
    FAILED,
    CANCELLED,
}

@Serializable
data class TextMessage(
    val id: String,
    val direction: Direction,
    val content: String,
    val timestampMs: Long,
)

@Serializable
data class FileRecord(
    val id: String,
    val direction: Direction,
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sha256: String? = null,
    val status: TransferStatus = TransferStatus.QUEUED,
    val transferredBytes: Long = 0L,
    val speedBytesPerSec: Long = 0L,
    val error: String? = null,
    val timestampMs: Long,
)

@Serializable
data class SessionSnapshot(
    val deviceName: String,
    val messages: List<TextMessage> = emptyList(),
    val files: List<FileRecord> = emptyList(),
)

@Serializable
data class PairRequest(
    val code: String? = null,
    val token: String? = null,
)

@Serializable
data class PairResponse(
    val sessionToken: String,
    val deviceName: String,
)

@Serializable
data class SendMessageRequest(
    val content: String,
)

@Serializable
data class PingResponse(
    val ok: Boolean,
    val deviceName: String,
)

@Serializable
data class ErrorResponse(
    val error: String,
    val retryAfterSec: Int? = null,
)

@Serializable
data class WsEvent(
    val type: String,
    val message: TextMessage? = null,
    val file: FileRecord? = null,
    val transferId: String? = null,
    val transferredBytes: Long? = null,
    val speedBytesPerSec: Long? = null,
    val status: TransferStatus? = null,
    val sha256: String? = null,
    val error: String? = null,
)
