package com.huchuan.app.storage

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.huchuan.app.core.FileNameUtils
import com.huchuan.app.core.OutgoingFileSource
import com.huchuan.app.core.Sha256Utils
import java.io.BufferedInputStream
import java.io.IOException

data class OutgoingFileMeta(
    val name: String,
    val mimeType: String,
    val sizeBytes: Long,
    val sha256: String?,
    val source: OutgoingFileSource,
)

object AndroidOutgoingFileReader {
    private const val BUFFER_SIZE = 256 * 1024
    private const val MAX_PREHASH_BYTES = 128L * 1024L * 1024L

    fun read(context: Context, uri: Uri): OutgoingFileMeta {
        val resolver = context.contentResolver
        var rawName = uri.lastPathSegment.orEmpty()
        var queriedSize = -1L

        resolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
            null,
            null,
            null,
        )?.use { cursor ->
            if (cursor.moveToFirst()) {
                val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                    rawName = cursor.getString(nameIdx)
                }
                if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                    queriedSize = cursor.getLong(sizeIdx)
                }
            }
        }

        val mimeType = resolver.getType(uri).orEmpty().ifBlank { "application/octet-stream" }
        var sha256: String? = null
        var total = 0L

        if (queriedSize in 0L..MAX_PREHASH_BYTES || queriedSize < 0L) {
            val digest = Sha256Utils.newDigest()
            var exceeded = false
            resolver.openInputStream(uri)?.use { raw ->
                BufferedInputStream(raw, BUFFER_SIZE).use { input ->
                    val buffer = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        total += read
                        if (total > MAX_PREHASH_BYTES) {
                            exceeded = true
                            break
                        }
                        digest.update(buffer, 0, read)
                    }
                }
            } ?: throw IOException("无法读取所选文件")
            if (!exceeded) {
                sha256 = Sha256Utils.toHex(digest.digest())
            }
        }

        val sizeBytes = if (queriedSize >= 0L) queriedSize else total
        val safeName = FileNameUtils.sanitize(rawName)
        val source = OutgoingFileSource {
            resolver.openInputStream(uri) ?: throw IOException("文件已失效或无读取权限")
        }
        return OutgoingFileMeta(
            name = safeName,
            mimeType = mimeType,
            sizeBytes = sizeBytes,
            sha256 = sha256,
            source = source,
        )
    }
}
