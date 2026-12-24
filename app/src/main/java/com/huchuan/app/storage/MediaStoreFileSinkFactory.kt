package com.huchuan.app.storage

import android.content.ContentResolver
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.huchuan.app.core.FileNameUtils
import com.huchuan.app.server.IncomingFileSink
import com.huchuan.app.server.IncomingFileSinkFactory
import java.io.IOException
import java.io.OutputStream

class MediaStoreFileSinkFactory(
    context: Context,
    private val subfolder: String = "互传",
) : IncomingFileSinkFactory {
    private val resolver: ContentResolver = context.contentResolver
    private val relativePath: String = "${Environment.DIRECTORY_DOWNLOADS}/$subfolder/"

    override fun create(
        desiredName: String,
        mimeType: String,
        existingNames: Set<String>,
    ): IncomingFileSink {
        val persistedNames = queryExistingNames()
        val finalName = FileNameUtils.deduplicate(desiredName, existingNames + persistedNames)

        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, finalName)
            put(MediaStore.Downloads.MIME_TYPE, mimeType.ifBlank { "application/octet-stream" })
            put(MediaStore.Downloads.RELATIVE_PATH, relativePath)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }

        val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("无法在 Download/$subfolder 创建文件")

        return MediaStoreSink(resolver, uri, finalName)
    }

    private fun queryExistingNames(): Set<String> {
        val names = mutableSetOf<String>()
        val projection = arrayOf(MediaStore.Downloads.DISPLAY_NAME)
        val selection = "${MediaStore.Downloads.RELATIVE_PATH} = ? OR ${MediaStore.Downloads.RELATIVE_PATH} = ?"
        val trimmed = relativePath.trimEnd('/')
        val args = arrayOf(relativePath, trimmed)

        runCatching {
            resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                null,
            )?.use { cursor ->
                val idx = cursor.getColumnIndexOrThrow(MediaStore.Downloads.DISPLAY_NAME)
                while (cursor.moveToNext()) {
                    cursor.getString(idx)?.let { names.add(it) }
                }
            }
        }
        return names
    }

    private class MediaStoreSink(
        private val resolver: ContentResolver,
        private val uri: Uri,
        override val finalName: String,
    ) : IncomingFileSink {
        @Volatile
        private var closedOrDone = false

        override fun openOutputStream(): OutputStream {
            return resolver.openOutputStream(uri, "w")
                ?: throw IOException("无法打开写入流: $finalName")
        }

        override fun commit() {
            if (closedOrDone) return
            closedOrDone = true
            val values = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }
            resolver.update(uri, values, null, null)
        }

        override fun abort() {
            if (closedOrDone) return
            closedOrDone = true
            runCatching { resolver.delete(uri, null, null) }
        }
    }
}
