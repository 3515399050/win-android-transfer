package com.huchuan.app.core

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

data class OutgoingFileSource(
    val openStream: () -> InputStream,
)

class TransferSessionStore(
    val deviceName: String,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val messages = mutableListOf<TextMessage>()
    private val files = mutableListOf<FileRecord>()
    private val outgoingSources = ConcurrentHashMap<String, OutgoingFileSource>()
    private val cancelFlags = ConcurrentHashMap<String, AtomicBoolean>()
    private val cancelCallbacks = ConcurrentHashMap<String, () -> Unit>()

    private val _snapshot = MutableStateFlow(SessionSnapshot(deviceName = deviceName))
    val snapshot: StateFlow<SessionSnapshot> = _snapshot.asStateFlow()

    private val _events = MutableSharedFlow<WsEvent>(extraBufferCapacity = 256)
    val events: SharedFlow<WsEvent> = _events.asSharedFlow()

    fun addMessage(direction: Direction, content: String): TextMessage {
        val msg = TextMessage(
            id = UUID.randomUUID().toString(),
            direction = direction,
            content = content,
            timestampMs = clockMs(),
        )
        synchronized(lock) {
            messages.add(msg)
            publishSnapshotLocked()
        }
        _events.tryEmit(WsEvent(type = "message", message = msg))
        return msg
    }

    fun registerIncomingFile(
        id: String,
        name: String,
        mimeType: String,
        sizeBytes: Long,
    ): FileRecord {
        val record = FileRecord(
            id = id,
            direction = Direction.PC_TO_PHONE,
            name = name,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            status = TransferStatus.TRANSFERRING,
            timestampMs = clockMs(),
        )
        synchronized(lock) {
            files.add(record)
            publishSnapshotLocked()
        }
        _events.tryEmit(WsEvent(type = "file_added", file = record))
        return record
    }

    fun registerOutgoingFile(
        name: String,
        mimeType: String,
        sizeBytes: Long,
        sha256: String?,
        source: OutgoingFileSource,
    ): FileRecord {
        val id = UUID.randomUUID().toString()
        val safeName = FileNameUtils.sanitize(name)
        val record = FileRecord(
            id = id,
            direction = Direction.PHONE_TO_PC,
            name = safeName,
            mimeType = mimeType.ifBlank { "application/octet-stream" },
            sizeBytes = sizeBytes.coerceAtLeast(0L),
            sha256 = sha256,
            status = TransferStatus.QUEUED,
            timestampMs = clockMs(),
        )
        outgoingSources[id] = source
        synchronized(lock) {
            files.add(record)
            publishSnapshotLocked()
        }
        _events.tryEmit(WsEvent(type = "file_added", file = record))
        return record
    }

    fun getFile(id: String): FileRecord? = synchronized(lock) {
        files.find { it.id == id }
    }

    fun getOutgoingSource(id: String): OutgoingFileSource? = outgoingSources[id]

    fun existingIncomingNames(): Set<String> = synchronized(lock) {
        files.filter { it.direction == Direction.PC_TO_PHONE }.map { it.name }.toSet()
    }

    fun registerActiveTransfer(id: String, onCancel: () -> Unit): AtomicBoolean {
        val flag = AtomicBoolean(false)
        cancelFlags[id] = flag
        cancelCallbacks[id] = onCancel
        return flag
    }

    fun finishActiveTransfer(id: String) {
        cancelFlags.remove(id)
        cancelCallbacks.remove(id)
    }

    fun isCancelled(id: String): Boolean = cancelFlags[id]?.get() == true

    fun cancelTransfer(id: String): Boolean {
        val flag = cancelFlags[id]
        val existed = synchronized(lock) { files.any { it.id == id } }
        if (!existed && flag == null) return false

        flag?.set(true)
        cancelCallbacks[id]?.invoke()
        updateFileStatus(id, TransferStatus.CANCELLED, error = "已取消")
        return true
    }

    fun updateProgress(id: String, transferredBytes: Long, speedBytesPerSec: Long) {
        synchronized(lock) {
            val idx = files.indexOfFirst { it.id == id }
            if (idx < 0) return
            val current = files[idx]
            if (current.status == TransferStatus.CANCELLED || current.status == TransferStatus.FAILED) {
                return
            }
            files[idx] = current.copy(
                status = TransferStatus.TRANSFERRING,
                transferredBytes = transferredBytes,
                speedBytesPerSec = speedBytesPerSec,
            )
            publishSnapshotLocked()
        }
        _events.tryEmit(
            WsEvent(
                type = "progress",
                transferId = id,
                transferredBytes = transferredBytes,
                speedBytesPerSec = speedBytesPerSec,
                status = TransferStatus.TRANSFERRING,
            ),
        )
    }

    fun completeFile(
        id: String,
        finalName: String? = null,
        sizeBytes: Long? = null,
        sha256: String? = null,
    ) {
        val updated = synchronized(lock) {
            val idx = files.indexOfFirst { it.id == id }
            if (idx < 0) return
            val current = files[idx]
            if (current.status == TransferStatus.CANCELLED) return
            val finalSize = sizeBytes ?: current.sizeBytes
            val next = current.copy(
                name = finalName ?: current.name,
                sizeBytes = finalSize,
                sha256 = sha256 ?: current.sha256,
                status = TransferStatus.COMPLETED,
                transferredBytes = finalSize,
                speedBytesPerSec = 0L,
                error = null,
            )
            files[idx] = next
            publishSnapshotLocked()
            next
        }
        _events.tryEmit(
            WsEvent(
                type = "completed",
                transferId = id,
                file = updated,
                transferredBytes = updated.sizeBytes,
                speedBytesPerSec = 0L,
                status = TransferStatus.COMPLETED,
                sha256 = updated.sha256,
            ),
        )
    }

    fun failFile(id: String, error: String) {
        updateFileStatus(id, TransferStatus.FAILED, error = error)
    }

    fun clear() {
        cancelFlags.values.forEach { it.set(true) }
        cancelCallbacks.values.forEach { runCatching { it.invoke() } }
        cancelFlags.clear()
        cancelCallbacks.clear()
        outgoingSources.clear()
        synchronized(lock) {
            messages.clear()
            files.clear()
            publishSnapshotLocked()
        }
        _events.tryEmit(WsEvent(type = "cleared"))
    }

    private fun updateFileStatus(id: String, status: TransferStatus, error: String?) {
        val updated = synchronized(lock) {
            val idx = files.indexOfFirst { it.id == id }
            if (idx < 0) return
            val current = files[idx]
            val next = current.copy(
                status = status,
                speedBytesPerSec = 0L,
                error = error,
            )
            files[idx] = next
            publishSnapshotLocked()
            next
        }
        _events.tryEmit(
            WsEvent(
                type = if (status == TransferStatus.CANCELLED) "cancelled" else "failed",
                transferId = id,
                file = updated,
                status = status,
                error = error,
            ),
        )
    }

    private fun publishSnapshotLocked() {
        _snapshot.value = SessionSnapshot(
            deviceName = deviceName,
            messages = messages.toList(),
            files = files.toList(),
        )
    }
}
