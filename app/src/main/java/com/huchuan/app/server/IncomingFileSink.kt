package com.huchuan.app.server

import java.io.OutputStream

interface IncomingFileSink {
    val finalName: String
    fun openOutputStream(): OutputStream
    fun commit()
    fun abort()
}

interface IncomingFileSinkFactory {
    fun create(
        desiredName: String,
        mimeType: String,
        existingNames: Set<String>,
    ): IncomingFileSink
}

data class StaticAsset(
    val bytes: ByteArray,
    val contentType: String,
)

fun interface StaticAssetProvider {
    fun load(relativePath: String): StaticAsset?
}
