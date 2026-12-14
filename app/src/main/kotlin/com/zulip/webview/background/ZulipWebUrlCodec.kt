package com.zulip.webview.background

import java.net.URI

object ZulipWebUrlCodec {
    private const val HEX_DIGITS = "0123456789ABCDEF"

    /**
     * Encodes a URL hash component matching Zulip Web's `encodeHashComponent`:
     * UTF-8 percent-encoding where `%` is replaced by `.` and `! ' ( ) * .`
     * are also encoded as `.XX`.
     */
    fun encodeHashComponent(input: String): String {
        val bytes = input.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size * 2)
        for (raw in bytes) {
            val b = raw.toInt() and 0xFF
            val isSafe = (b in 'A'.code..'Z'.code) ||
                (b in 'a'.code..'z'.code) ||
                (b in '0'.code..'9'.code) ||
                b == '-'.code ||
                b == '_'.code ||
                b == '~'.code
            if (isSafe) {
                sb.append(b.toChar())
            } else {
                sb.append('.')
                sb.append(HEX_DIGITS[b ushr 4])
                sb.append(HEX_DIGITS[b and 0x0F])
            }
        }
        return sb.toString()
    }

    fun buildNarrowHash(message: ZulipMessage, selfUserId: Int): String {
        if (message.type == "stream" && message.streamId != null) {
            val encodedTopic = encodeHashComponent(message.topic ?: "")
            return "#narrow/stream/${message.streamId}/topic/$encodedTopic/near/${message.id}"
        }
        val sortedIds = (message.recipientIds + selfUserId).toSortedSet().toList()
        val suffix = if (sortedIds.size >= 3) "group" else "dm"
        return "#narrow/dm/${sortedIds.joinToString(",")}-$suffix/near/${message.id}"
    }

    fun normalizeServerUrl(rawInput: String): String? {
        val trimmed = rawInput.trim()
        if (trimmed.isEmpty()) return null
        val withScheme = if (trimmed.contains("://")) {
            if (trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
            ) {
                trimmed
            } else {
                return null
            }
        } else {
            "https://$trimmed"
        }
        return try {
            val uri = URI(withScheme)
            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "https" && scheme != "http") return null
            val host = uri.host ?: return null
            if (host.isBlank()) return null
            val portPart = if (uri.port != -1) ":${uri.port}" else ""
            "$scheme://$host$portPart"
        } catch (_: Exception) {
            null
        }
    }
}
