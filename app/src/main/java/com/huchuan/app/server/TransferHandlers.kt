package com.huchuan.app.server

import com.huchuan.app.core.ErrorResponse
import com.huchuan.app.core.FileNameUtils
import com.huchuan.app.core.Sha256Utils
import com.huchuan.app.core.TransferSessionStore
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.contentLength
import io.ktor.server.request.header
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondOutputStream
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.IOException
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.util.UUID

internal object TransferHandlers {
    private const val CHUNK_SIZE = 256 * 1024
    private const val PROGRESS_INTERVAL_MS = 120L
    private val uploadCreateLock = Any()

    suspend fun handleUpload(
        call: ApplicationCall,
        store: TransferSessionStore,
        sinkFactory: IncomingFileSinkFactory,
    ) {
        val rawName = decodeHeaderValue(call.request.header("X-File-Name")).ifBlank { "unnamed_file" }
        val mimeType = call.request.header("X-Mime-Type")
            ?.takeIf { it.isNotBlank() }
            ?: "application/octet-stream"
        val declaredSize = call.request.header("X-File-Size")?.toLongOrNull()
            ?: call.request.contentLength()
            ?: 0L
        val expectedSha256 = call.request.header("X-Sha256")
        val transferId = call.request.header("X-Transfer-Id")
            ?.takeIf { it.isNotBlank() && it.length <= 64 }
            ?: UUID.randomUUID().toString()

        val (sink, record) = withContext(Dispatchers.IO) {
            synchronized(uploadCreateLock) {
                val createdSink = sinkFactory.create(
                    desiredName = rawName,
                    mimeType = mimeType,
                    existingNames = store.existingIncomingNames(),
                )
                val createdRecord = store.registerIncomingFile(
                    id = transferId,
                    name = createdSink.finalName,
                    mimeType = mimeType,
                    sizeBytes = declaredSize.coerceAtLeast(0L),
                )
                createdSink to createdRecord
            }
        }

        val currentJob = currentCoroutineContext()[Job]
        val cancelFlag = store.registerActiveTransfer(record.id) { currentJob?.cancel() }
        val channel = call.receiveChannel()
        val digest = Sha256Utils.newDigest()
        val buffer = ByteArray(CHUNK_SIZE)
        var total = 0L
        var committed = false
        val startNs = System.nanoTime()
        var lastEmitMs = 0L

        try {
            withContext(Dispatchers.IO) {
                BufferedOutputStream(sink.openOutputStream(), CHUNK_SIZE).use { out ->
                    while (true) {
                        if (cancelFlag.get()) {
                            throw CancellationException("transfer cancelled")
                        }
                        val read = channel.readAvailable(buffer, 0, buffer.size)
                        if (read == -1) break
                        if (read == 0) continue
                        out.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        total += read

                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastEmitMs >= PROGRESS_INTERVAL_MS) {
                            store.updateProgress(record.id, total, calcSpeed(total, startNs))
                            lastEmitMs = nowMs
                        }
                    }
                    out.flush()
                }
            }

            currentCoroutineContext().ensureActive()
            if (cancelFlag.get()) {
                throw CancellationException("transfer cancelled")
            }

            val actualSha = Sha256Utils.toHex(digest.digest())
            if (!Sha256Utils.verify(expectedSha256, actualSha)) {
                sink.abort()
                store.failFile(record.id, "SHA-256 校验失败")
                call.respond(
                    HttpStatusCode.UnprocessableEntity,
                    ErrorResponse("文件完整性校验失败（SHA-256 不匹配）"),
                )
                return
            }

            withContext(Dispatchers.IO) {
                sink.commit()
            }
            committed = true
            store.completeFile(
                id = record.id,
                finalName = sink.finalName,
                sizeBytes = total,
                sha256 = actualSha,
            )
            call.respond(HttpStatusCode.Created, store.getFile(record.id) ?: record)
        } catch (_: CancellationException) {
            if (!committed) sink.abort()
            if (!store.isCancelled(record.id)) {
                store.cancelTransfer(record.id)
            }
            runCatching { call.respond(HttpStatusCode.Conflict, ErrorResponse("传输已取消")) }
        } catch (e: IOException) {
            if (!committed) sink.abort()
            val msg = e.message ?: "写入失败"
            store.failFile(record.id, msg)
            call.respond(HttpStatusCode.InternalServerError, ErrorResponse(msg))
        } finally {
            if (!committed) sink.abort()
            store.finishActiveTransfer(record.id)
        }
    }

    suspend fun handleDownload(
        call: ApplicationCall,
        store: TransferSessionStore,
        id: String,
    ) {
        val record = store.getFile(id)
        val source = store.getOutgoingSource(id)
        if (record == null || source == null) {
            call.respond(HttpStatusCode.NotFound, ErrorResponse("文件不存在或已失效"))
            return
        }

        val currentJob = currentCoroutineContext()[Job]
        val cancelFlag = store.registerActiveTransfer(record.id) { currentJob?.cancel() }
        val startNs = System.nanoTime()
        var lastEmitMs = 0L
        var total = 0L

        call.response.header(HttpHeaders.ContentDisposition, FileNameUtils.contentDisposition(record.name))
        call.response.header("X-Content-Type-Options", "nosniff")
        record.sha256?.let { call.response.header("X-Sha256", it) }

        val contentType = runCatching { ContentType.parse(record.mimeType) }
            .getOrDefault(ContentType.Application.OctetStream)
        val length = record.sizeBytes.takeIf { it >= 0L }

        try {
            call.respondOutputStream(
                contentType = contentType,
                status = HttpStatusCode.OK,
                contentLength = length,
            ) {
                withContext(Dispatchers.IO) {
                    val out = BufferedOutputStream(this@respondOutputStream, CHUNK_SIZE)
                    BufferedInputStream(source.openStream(), CHUNK_SIZE).use { input ->
                        val buffer = ByteArray(CHUNK_SIZE)
                        while (true) {
                            if (cancelFlag.get()) {
                                throw CancellationException("download cancelled")
                            }
                            val read = input.read(buffer)
                            if (read <= 0) break
                            out.write(buffer, 0, read)
                            total += read

                            val nowMs = System.currentTimeMillis()
                            if (nowMs - lastEmitMs >= PROGRESS_INTERVAL_MS) {
                                store.updateProgress(record.id, total, calcSpeed(total, startNs))
                                lastEmitMs = nowMs
                            }
                        }
                        out.flush()
                    }
                }
            }
            if (!cancelFlag.get()) {
                store.completeFile(record.id, sizeBytes = total)
            }
        } catch (_: CancellationException) {
            if (!store.isCancelled(record.id)) {
                store.cancelTransfer(record.id)
            }
        } catch (e: IOException) {
            store.failFile(record.id, e.message ?: "读取失败")
        } finally {
            store.finishActiveTransfer(record.id)
        }
    }

    private fun decodeHeaderValue(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return runCatching {
            URLDecoder.decode(raw.replace("+", "%2B"), StandardCharsets.UTF_8.name())
        }.getOrDefault(raw)
    }

    private fun calcSpeed(bytes: Long, startNs: Long): Long {
        val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
        if (elapsedSec <= 0.001) return bytes
        return (bytes / elapsedSec).toLong().coerceAtLeast(0L)
    }
}
