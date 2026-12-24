package com.huchuan.app.core

import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale

object FileNameUtils {
    private const val MAX_LENGTH = 180
    private val INVALID_CHARS = Regex("[\\\\/:*?\"<>|\\u0000-\\u001F\\u007F]")
    private val RESERVED_NAMES = setOf(
        "CON", "PRN", "AUX", "NUL",
        "COM1", "COM2", "COM3", "COM4", "COM5", "COM6", "COM7", "COM8", "COM9",
        "LPT1", "LPT2", "LPT3", "LPT4", "LPT5", "LPT6", "LPT7", "LPT8", "LPT9",
    )

    fun sanitize(raw: String): String {
        val baseName = raw
            .replace('\\', '/')
            .substringAfterLast('/')
            .trim()

        var cleaned = INVALID_CHARS.replace(baseName, "_")
            .trim()
            .trimEnd('.', ' ')

        if (cleaned.isEmpty() || cleaned == "." || cleaned == "..") {
            return "unnamed_file"
        }

        val (stem, ext) = splitName(cleaned)
        val safeStem = if (stem.uppercase(Locale.ROOT) in RESERVED_NAMES) {
            "_$stem"
        } else {
            stem
        }
        cleaned = safeStem + ext

        if (cleaned.length > MAX_LENGTH) {
            val safeExt = if (ext.length < 32) ext else ""
            val maxStem = (MAX_LENGTH - safeExt.length).coerceAtLeast(1)
            cleaned = safeStem.take(maxStem).trimEnd('.', ' ') + safeExt
            if (cleaned.isEmpty()) return "unnamed_file"
        }
        return cleaned
    }

    fun deduplicate(fileName: String, existingNames: Set<String>): String {
        val sanitized = sanitize(fileName)
        val lowerExisting = existingNames.map { it.lowercase(Locale.ROOT) }.toSet()
        if (sanitized.lowercase(Locale.ROOT) !in lowerExisting) {
            return sanitized
        }

        val (stem, ext) = splitName(sanitized)
        var counter = 1
        while (true) {
            val candidate = "$stem ($counter)$ext"
            if (candidate.lowercase(Locale.ROOT) !in lowerExisting) {
                return candidate
            }
            counter++
        }
    }

    fun contentDisposition(fileName: String): String {
        val safe = sanitize(fileName)
        val asciiFallback = safe.map { ch ->
            if (ch.code in 0x20..0x7E && ch != '"' && ch != '\\' && ch != ';') ch else '_'
        }.joinToString("").ifBlank { "download" }

        val encoded = URLEncoder.encode(safe, StandardCharsets.UTF_8.name())
            .replace("+", "%20")
        return "attachment; filename=\"$asciiFallback\"; filename*=UTF-8''$encoded"
    }

    private fun splitName(name: String): Pair<String, String> {
        val dot = name.lastIndexOf('.')
        return if (dot > 0 && dot < name.length - 1) {
            name.substring(0, dot) to name.substring(dot)
        } else {
            name to ""
        }
    }
}
