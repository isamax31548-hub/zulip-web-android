package com.zulip.webview

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.Uri
import android.util.Base64
import androidx.core.net.toUri
import com.zulip.webview.background.BackgroundSyncPrefs
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.OutputStream
import java.security.SecureRandom
import java.util.Locale

object ChromiumCookieHelper {
    private const val CDP_TIMEOUT_MS = 1_500
    // Chromium stores expires_utc in microseconds since 1601-01-01 00:00:00 UTC.
    private const val CHROME_EPOCH_OFFSET_MICROSECONDS = 11_644_473_600_000_000L

    data class CookieSyncResult(
        val cookieHeader: String,
        val csrfCookie: String,
    )

    data class SimpleCookie(
        val domain: String,
        val name: String,
        val value: String,
        val path: String,
        val secure: Boolean,
        val expiresUnixSeconds: Double, // <= 0 means session cookie (never expired while alive)
    )

    fun profileDir(context: Context): File {
        return File(context.applicationContext.filesDir, "chromium_profile").apply { mkdirs() }
    }

    fun downloadsDir(context: Context): File {
        return File(profileDir(context), "Downloads")
    }

    fun devtoolsSocketName(context: Context): String {
        return "zulip_web_${context.applicationContext.packageName}_devtools"
    }

    fun syncCookiesViaCdp(context: Context, serverUrl: String): CookieSyncResult? {
        val target = serverUrl.trimEnd('/')
        if (target.isBlank()) return null

        val response = sendCdpCommand(context, "Storage.getCookies", null) ?: return null
        val cookiesArr = response.optJSONObject("result")?.optJSONArray("cookies") ?: return null
        val parsed = parseCdpCookies(cookiesArr)
        val result = formatMatchingCookies(parsed, target) ?: return null

        BackgroundSyncPrefs.setCookieHeader(context, result.cookieHeader)
        if (result.csrfCookie.isNotBlank()) {
            BackgroundSyncPrefs.updateCsrfAndUser(context, csrfToken = result.csrfCookie)
        }
        return result
    }

    fun clearBrowserCacheViaCdp(context: Context): Boolean {
        return sendCdpCommand(context, "Network.clearBrowserCache", null) != null
    }

    fun clearAllCookiesViaCdp(context: Context): Boolean {
        return sendCdpCommand(context, "Storage.clearCookies", null) != null
    }

    fun applyColorSchemeViaCdp(context: Context, isDark: Boolean): Boolean {
        val socketName = devtoolsSocketName(context)
        val pageWsPaths = fetchPageWsPaths(socketName)
        if (pageWsPaths.isEmpty()) return false
        val value = if (isDark) "dark" else "light"
        val params = JSONObject().apply {
            put(
                "features",
                JSONArray().apply {
                    put(
                        JSONObject().apply {
                            put("name", "prefers-color-scheme")
                            put("value", value)
                        },
                    )
                },
            )
        }
        var applied = false
        for (wsPath in pageWsPaths) {
            if (sendCdpCommandToPath(socketName, wsPath, "Emulation.setEmulatedMedia", params) != null) {
                applied = true
            }
        }
        return applied
    }

    fun readCookiesFromSqlite(context: Context, serverUrl: String): CookieSyncResult? {
        val target = serverUrl.trimEnd('/')
        if (target.isBlank()) return null

        val baseDir = profileDir(context)
        val candidates = listOf(
            File(baseDir, "Default/Network/Cookies"),
            File(baseDir, "Network/Cookies"),
            File(baseDir, "Default/Cookies"),
            File(baseDir, "Cookies"),
        )
        val dbFile = candidates.firstOrNull { it.isFile && it.length() > 0 } ?: return null
        return readCookiesFromSqliteFile(dbFile, target)
    }

    internal fun readCookiesFromSqliteFile(dbFile: File, serverUrl: String): CookieSyncResult? {
        var db: SQLiteDatabase? = null
        return try {
            db = SQLiteDatabase.openDatabase(dbFile.absolutePath, null, SQLiteDatabase.OPEN_READONLY)
            val list = mutableListOf<SimpleCookie>()
            db.rawQuery(
                "SELECT host_key, name, value, path, is_secure, expires_utc FROM cookies",
                null,
            ).use { cursor ->
                while (cursor.moveToNext()) {
                    val hostKey = cursor.getString(0) ?: continue
                    val name = cursor.getString(1) ?: continue
                    val value = cursor.getString(2) ?: continue
                    if (value.isEmpty()) continue
                    val path = cursor.getString(3) ?: "/"
                    val secure = cursor.getInt(4) != 0
                    val expiresUtcMicros = cursor.getLong(5)
                    val expiresUnixSec = if (expiresUtcMicros <= 0L) {
                        0.0
                    } else {
                        (expiresUtcMicros - CHROME_EPOCH_OFFSET_MICROSECONDS).toDouble() / 1_000_000.0
                    }
                    list.add(SimpleCookie(hostKey, name, value, path, secure, expiresUnixSec))
                }
            }
            formatMatchingCookies(list, serverUrl)
        } catch (_: Throwable) {
            null
        } finally {
            try {
                db?.close()
            } catch (_: Throwable) {
            }
        }
    }

    internal fun parseCdpCookies(arr: JSONArray): List<SimpleCookie> {
        val out = ArrayList<SimpleCookie>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val domain = obj.optString("domain", "")
            val name = obj.optString("name", "")
            val value = obj.optString("value", "")
            if (domain.isEmpty() || name.isEmpty()) continue
            val path = obj.optString("path", "/")
            val secure = obj.optBoolean("secure", false)
            val expires = obj.optDouble("expires", -1.0)
            out.add(SimpleCookie(domain, name, value, path, secure, expires))
        }
        return out
    }

    internal fun formatMatchingCookies(
        cookies: List<SimpleCookie>,
        serverUrl: String,
        nowUnixSeconds: Double = System.currentTimeMillis() / 1000.0,
    ): CookieSyncResult? {
        val uri: Uri = runCatching { serverUrl.toUri() }.getOrNull() ?: return null
        val host = uri.host?.lowercase(Locale.ROOT) ?: return null
        val isHttps = uri.scheme.equals("https", ignoreCase = true)

        val matched = LinkedHashMap<String, String>()
        var csrfCookie = ""

        for (c in cookies) {
            if (c.secure && !isHttps) continue
            if (c.expiresUnixSeconds > 0.0 && c.expiresUnixSeconds < nowUnixSeconds) continue
            if (!domainMatches(host, c.domain)) continue
            if (c.path.isNotEmpty() && c.path != "/" && !(uri.path ?: "/").startsWith(c.path)) continue

            matched[c.name] = c.value
            if (c.name == "__Host-csrftoken" && c.value.isNotEmpty()) {
                csrfCookie = c.value
            } else if (c.name == "csrftoken" && csrfCookie.isEmpty() && c.value.isNotEmpty()) {
                csrfCookie = c.value
            }
        }

        if (matched.isEmpty()) return null
        val header = matched.entries.joinToString("; ") { (k, v) -> "$k=$v" }
        return CookieSyncResult(header, csrfCookie)
    }

    internal fun domainMatches(requestHost: String, cookieDomain: String): Boolean {
        val cleanDomain = cookieDomain.trim().lowercase(Locale.ROOT)
        if (cleanDomain.isEmpty()) return false
        return if (cleanDomain.startsWith(".")) {
            val bare = cleanDomain.substring(1)
            requestHost == bare || requestHost.endsWith(cleanDomain)
        } else {
            requestHost == cleanDomain
        }
    }

    private fun sendCdpCommand(context: Context, method: String, params: JSONObject?): JSONObject? {
        val socketName = devtoolsSocketName(context)
        val wsPath = fetchBrowserWsPath(socketName) ?: return null
        return sendCdpCommandToPath(socketName, wsPath, method, params)
    }

    private fun sendCdpCommandToPath(
        socketName: String,
        wsPath: String,
        method: String,
        params: JSONObject?,
    ): JSONObject? {
        val sock = LocalSocket()
        return try {
            sock.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            sock.soTimeout = CDP_TIMEOUT_MS
            val out = sock.outputStream
            val input = DataInputStream(BufferedInputStream(sock.inputStream))

            val keyBytes = ByteArray(16)
            SecureRandom().nextBytes(keyBytes)
            val wsKey = Base64.encodeToString(keyBytes, Base64.NO_WRAP)
            val handshake = "GET $wsPath HTTP/1.1\r\n" +
                "Host: localhost\r\n" +
                "Upgrade: websocket\r\n" +
                "Connection: Upgrade\r\n" +
                "Sec-WebSocket-Key: $wsKey\r\n" +
                "Sec-WebSocket-Version: 13\r\n\r\n"
            out.write(handshake.toByteArray(Charsets.US_ASCII))
            out.flush()

            val headerLine = readHttpHeaders(input) ?: return null
            if (!headerLine.contains("101")) return null

            val payload = JSONObject().apply {
                put("id", 1)
                put("method", method)
                if (params != null) put("params", params)
            }.toString().toByteArray(Charsets.UTF_8)

            writeMaskedTextFrame(out, payload)

            // Read frames until we receive the response matching id == 1.
            for (attempt in 0 until 8) {
                val frame = readTextFrame(input) ?: return null
                val json = runCatching { JSONObject(frame) }.getOrNull() ?: continue
                if (json.optInt("id", -1) == 1) {
                    return json
                }
            }
            null
        } catch (_: Throwable) {
            null
        } finally {
            try {
                sock.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun fetchPageWsPaths(socketName: String): List<String> {
        val sock = LocalSocket()
        return try {
            sock.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            sock.soTimeout = CDP_TIMEOUT_MS
            val req = "GET /json/list HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
            sock.outputStream.write(req.toByteArray(Charsets.US_ASCII))
            sock.outputStream.flush()

            val raw = sock.inputStream.readBytes().toString(Charsets.UTF_8)
            val bodyIdx = raw.indexOf("\r\n\r\n")
            if (bodyIdx < 0) return emptyList()
            val body = raw.substring(bodyIdx + 4).trim()
            val arr = JSONArray(body)
            val out = mutableListOf<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                if (obj.optString("type", "") != "page") continue
                val wsUrl = obj.optString("webSocketDebuggerUrl", "")
                val pathIdx = wsUrl.indexOf("/devtools/")
                if (pathIdx >= 0) {
                    out.add(wsUrl.substring(pathIdx))
                }
            }
            out
        } catch (_: Throwable) {
            emptyList()
        } finally {
            try {
                sock.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun fetchBrowserWsPath(socketName: String): String? {
        val sock = LocalSocket()
        return try {
            sock.connect(LocalSocketAddress(socketName, LocalSocketAddress.Namespace.ABSTRACT))
            sock.soTimeout = CDP_TIMEOUT_MS
            val req = "GET /json/version HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n\r\n"
            sock.outputStream.write(req.toByteArray(Charsets.US_ASCII))
            sock.outputStream.flush()

            val raw = sock.inputStream.readBytes().toString(Charsets.UTF_8)
            val bodyIdx = raw.indexOf("\r\n\r\n")
            if (bodyIdx < 0) return null
            val body = raw.substring(bodyIdx + 4).trim()
            val wsUrl = JSONObject(body).optString("webSocketDebuggerUrl", "")
            if (wsUrl.isBlank()) return null
            val pathIdx = wsUrl.indexOf("/devtools/")
            if (pathIdx >= 0) wsUrl.substring(pathIdx) else null
        } catch (_: Throwable) {
            null
        } finally {
            try {
                sock.close()
            } catch (_: Throwable) {
            }
        }
    }

    private fun readHttpHeaders(input: DataInputStream): String? {
        val buf = ByteArrayOutputStream()
        var prev3 = 0
        var prev2 = 0
        var prev1 = 0
        while (true) {
            val b = input.read()
            if (b == -1) return null
            buf.write(b)
            if (prev3 == '\r'.code && prev2 == '\n'.code && prev1 == '\r'.code && b == '\n'.code) {
                return buf.toString(Charsets.US_ASCII.name())
            }
            prev3 = prev2
            prev2 = prev1
            prev1 = b
            if (buf.size() > 16_384) return null
        }
    }

    private fun writeMaskedTextFrame(out: OutputStream, payload: ByteArray) {
        val mask = ByteArray(4)
        SecureRandom().nextBytes(mask)
        val header = ByteArrayOutputStream()
        header.write(0x81) // FIN + text frame
        val len = payload.size
        when {
            len <= 125 -> header.write(0x80 or len)
            len <= 65_535 -> {
                header.write(0x80 or 126)
                header.write((len shr 8) and 0xFF)
                header.write(len and 0xFF)
            }
            else -> {
                header.write(0x80 or 127)
                for (shift in 56 downTo 0 step 8) {
                    header.write(((len.toLong() shr shift) and 0xFFL).toInt())
                }
            }
        }
        header.write(mask)
        val masked = ByteArray(len)
        for (i in 0 until len) {
            masked[i] = (payload[i].toInt() xor mask[i and 3].toInt()).toByte()
        }
        out.write(header.toByteArray())
        out.write(masked)
        out.flush()
    }

    private fun readTextFrame(input: DataInputStream): String? {
        val b0 = input.readUnsignedByte()
        val b1 = input.readUnsignedByte()
        val opcode = b0 and 0x0F
        if (opcode == 0x08) return null // close frame
        val masked = (b1 and 0x80) != 0
        var len = (b1 and 0x7F).toLong()
        if (len == 126L) {
            len = input.readUnsignedShort().toLong()
        } else if (len == 127L) {
            len = input.readLong()
        }
        if (len < 0 || len > 8 * 1024 * 1024) return null
        val maskKey = if (masked) ByteArray(4).also { input.readFully(it) } else null
        val data = ByteArray(len.toInt())
        input.readFully(data)
        if (maskKey != null) {
            for (i in data.indices) {
                data[i] = (data[i].toInt() xor maskKey[i and 3].toInt()).toByte()
            }
        }
        return String(data, Charsets.UTF_8)
    }
}
