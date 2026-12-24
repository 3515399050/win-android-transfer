package com.huchuan.app.remote

import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

sealed interface ScannedQrTarget {
    data class BindComputer(
        val serverUrl: String,
        val pairKey: String,
    ) : ScannedQrTarget

    data class SignalingRoom(
        val serverUrl: String,
        val roomCode: String,
    ) : ScannedQrTarget

    data class Invalid(val reason: String) : ScannedQrTarget
}

object QrScanParser {
    fun parse(raw: String): ScannedQrTarget {
        val text = raw.trim()
        if (text.isEmpty()) {
            return ScannedQrTarget.Invalid("二维码内容为空")
        }

        val uri = runCatching { URI(text) }.getOrNull()
            ?: return ScannedQrTarget.Invalid("无法识别的二维码格式")
        val scheme = uri.scheme?.lowercase().orEmpty()
        val params = parseQueryParams(uri.rawQuery)

        return when (scheme) {
            "huchuan" -> {
                val host = uri.host?.lowercase().orEmpty()
                if (host == "bind") {
                    val key = params["key"]?.trim().orEmpty()
                    if (!RemoteProtocol.isValidPairKey(key)) {
                        return ScannedQrTarget.Invalid("绑定二维码凭证无效")
                    }
                    val server = params["server"]?.trim()?.trimEnd('/')
                        ?.takeIf { isAllowedServerScheme(it) }
                        ?: return ScannedQrTarget.Invalid("二维码缺少有效的信令服务器地址")
                    return ScannedQrTarget.BindComputer(serverUrl = server, pairKey = key)
                }
                val room = cleanRoomCode(params["room"])
                    ?: return ScannedQrTarget.Invalid("二维码缺少有效的 6 位房间码")
                val server = params["server"]?.trim()?.trimEnd('/')
                    ?.takeIf { isAllowedServerScheme(it) }
                    ?: return ScannedQrTarget.Invalid("二维码缺少有效的信令服务器地址")
                ScannedQrTarget.SignalingRoom(serverUrl = server, roomCode = room)
            }
            "http", "https" -> {
                val authority = uri.rawAuthority?.takeIf { it.isNotBlank() }
                    ?: return ScannedQrTarget.Invalid("二维码缺少服务器地址")
                val bindKey = params["bind"]?.trim().orEmpty()
                if (bindKey.isNotEmpty()) {
                    return if (RemoteProtocol.isValidPairKey(bindKey)) {
                        ScannedQrTarget.BindComputer(serverUrl = "$scheme://$authority", pairKey = bindKey)
                    } else {
                        ScannedQrTarget.Invalid("绑定二维码凭证无效")
                    }
                }
                val room = cleanRoomCode(params["room"])
                    ?: return ScannedQrTarget.Invalid("这不是有效的电脑配对二维码（缺少 bind 或 room 参数）")
                ScannedQrTarget.SignalingRoom(serverUrl = "$scheme://$authority", roomCode = room)
            }
            else -> ScannedQrTarget.Invalid("不支持的二维码协议：$scheme")
        }
    }

    private fun cleanRoomCode(raw: String?): String? {
        if (raw.isNullOrBlank()) return null
        val digits = raw.filter { it in '0'..'9' }
        return digits.takeIf { it.length == 6 && raw.trim().all { ch -> ch in '0'..'9' || ch.isWhitespace() } }
    }

    private fun isAllowedServerScheme(url: String): Boolean {
        return url.startsWith("http://", ignoreCase = true) ||
            url.startsWith("https://", ignoreCase = true) ||
            url.startsWith("ws://", ignoreCase = true) ||
            url.startsWith("wss://", ignoreCase = true)
    }

    private fun parseQueryParams(rawQuery: String?): Map<String, String> {
        if (rawQuery.isNullOrBlank()) return emptyMap()
        val map = linkedMapOf<String, String>()
        for (pair in rawQuery.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val key = decodeQueryComponent(pair.substring(0, idx))
            val value = decodeQueryComponent(pair.substring(idx + 1))
            if (key.isNotBlank()) {
                map[key] = value
            }
        }
        return map
    }

    private fun decodeQueryComponent(raw: String): String {
        return runCatching {
            URLDecoder.decode(raw, StandardCharsets.UTF_8.name())
        }.getOrDefault(raw)
    }
}
