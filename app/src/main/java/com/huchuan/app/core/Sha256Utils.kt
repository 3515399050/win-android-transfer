package com.huchuan.app.core

import java.security.MessageDigest
import java.util.Locale

object Sha256Utils {
    private const val HEX_CHARS = "0123456789abcdef"

    fun newDigest(): MessageDigest = MessageDigest.getInstance("SHA-256")

    fun sha256Hex(bytes: ByteArray): String {
        val digest = newDigest().digest(bytes)
        return toHex(digest)
    }

    fun toHex(bytes: ByteArray): String {
        val out = CharArray(bytes.size * 2)
        for (i in bytes.indices) {
            val v = bytes[i].toInt() and 0xFF
            out[i * 2] = HEX_CHARS[v ushr 4]
            out[i * 2 + 1] = HEX_CHARS[v and 0x0F]
        }
        return String(out)
    }

    fun verify(expected: String?, actual: String): Boolean {
        val trimmed = expected?.trim().orEmpty()
        if (trimmed.isEmpty()) return true
        return trimmed.lowercase(Locale.ROOT) == actual.trim().lowercase(Locale.ROOT)
    }
}
