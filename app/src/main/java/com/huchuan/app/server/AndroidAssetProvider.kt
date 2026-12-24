package com.huchuan.app.server

import android.content.Context
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap

class AndroidAssetProvider(
    private val context: Context,
    private val rootDir: String = "web",
) : StaticAssetProvider {
    private val cache = ConcurrentHashMap<String, StaticAsset>()
    private val mimeTypes = mapOf(
        "html" to "text/html; charset=utf-8",
        "css" to "text/css; charset=utf-8",
        "js" to "application/javascript; charset=utf-8",
        "mjs" to "application/javascript; charset=utf-8",
        "json" to "application/json; charset=utf-8",
        "svg" to "image/svg+xml",
        "png" to "image/png",
        "ico" to "image/x-icon",
    )

    override fun load(relativePath: String): StaticAsset? {
        val clean = relativePath.trimStart('/')
        if (clean.contains("..") || clean.contains('\\')) return null
        cache[clean]?.let { return it }
        val assetPath = "$rootDir/$clean"
        return try {
            val bytes = context.assets.open(assetPath).use { it.readBytes() }
            val ext = clean.substringAfterLast('.', "").lowercase()
            val contentType = mimeTypes[ext] ?: "application/octet-stream"
            StaticAsset(bytes = bytes, contentType = contentType).also { cache[clean] = it }
        } catch (_: IOException) {
            null
        }
    }
}
