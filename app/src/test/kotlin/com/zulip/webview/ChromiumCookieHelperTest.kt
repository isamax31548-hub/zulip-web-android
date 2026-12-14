package com.zulip.webview

import android.database.sqlite.SQLiteDatabase
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.DataInputStream
import java.io.File
import java.io.InputStream
import java.net.SocketTimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class ChromiumCookieHelperTest {
    @Test
    fun domainMatchingHandlesExactAndWildcardSubdomains() {
        assertTrue(ChromiumCookieHelper.domainMatches("chat.example.com", "chat.example.com"))
        assertTrue(ChromiumCookieHelper.domainMatches("chat.example.com", ".example.com"))
        assertTrue(ChromiumCookieHelper.domainMatches("example.com", ".example.com"))
        assertFalse(ChromiumCookieHelper.domainMatches("evil-example.com", ".example.com"))
        assertFalse(ChromiumCookieHelper.domainMatches("other.org", "chat.example.com"))
    }

    @Test
    fun formatMatchingCookiesFiltersExpiredSecureAndOtherDomains() {
        val now = 1_750_000_000.0
        val cookies = listOf(
            ChromiumCookieHelper.SimpleCookie("chat.example.com", "__Host-sessionid", "abc123", "/", true, now + 3600),
            ChromiumCookieHelper.SimpleCookie(".example.com", "__Host-csrftoken", "csrf999", "/", true, -1.0),
            ChromiumCookieHelper.SimpleCookie("chat.example.com", "expired_tok", "old", "/", true, now - 10),
            ChromiumCookieHelper.SimpleCookie("other.example.com", "other", "val", "/", true, now + 3600),
        )
        val res = ChromiumCookieHelper.formatMatchingCookies(cookies, "https://chat.example.com/", now)
        assertNotNull(res)
        assertEquals("__Host-sessionid=abc123; __Host-csrftoken=csrf999", res!!.cookieHeader)
        assertEquals("csrf999", res.csrfCookie)

        // Secure cookies must not be sent over plain HTTP.
        val httpRes = ChromiumCookieHelper.formatMatchingCookies(cookies, "http://chat.example.com/", now)
        assertNull(httpRes)
    }

    @Test
    fun parseCdpCookiesParsesStandardPayload() {
        val arr = JSONArray().apply {
            put(
                JSONObject().apply {
                    put("domain", "chat.example.com")
                    put("name", "__Host-sessionid")
                    put("value", "sess_xyz")
                    put("path", "/")
                    put("secure", true)
                    put("expires", 2_000_000_000.0)
                },
            )
        }
        val parsed = ChromiumCookieHelper.parseCdpCookies(arr)
        assertEquals(1, parsed.size)
        assertEquals("__Host-sessionid", parsed[0].name)
        assertEquals("sess_xyz", parsed[0].value)
    }

    @Test
    fun readCookiesFromSqliteFileReadsChromiumSchema() {
        val tmpFile = File.createTempFile("chromium_cookies_", ".db")
        try {
            val db = SQLiteDatabase.openOrCreateDatabase(tmpFile, null)
            db.execSQL(
                """
                CREATE TABLE cookies (
                    host_key TEXT NOT NULL,
                    name TEXT NOT NULL,
                    value TEXT NOT NULL,
                    path TEXT NOT NULL,
                    is_secure INTEGER NOT NULL,
                    expires_utc INTEGER NOT NULL
                )
                """.trimIndent(),
            )
            // 2035-01-01 in Chrome microseconds since 1601
            val futureMicros = (2_051_222_400L * 1_000_000L) + 11_644_473_600_000_000L
            db.execSQL(
                "INSERT INTO cookies VALUES ('chat.example.com', '__Host-sessionid', 'sq_sess', '/', 1, $futureMicros)",
            )
            db.execSQL(
                "INSERT INTO cookies VALUES ('chat.example.com', '__Host-csrftoken', 'sq_csrf', '/', 1, 0)",
            )
            db.close()

            val res = ChromiumCookieHelper.readCookiesFromSqliteFile(tmpFile, "https://chat.example.com/")
            assertNotNull(res)
            assertTrue(res!!.cookieHeader.contains("__Host-sessionid=sq_sess"))
            assertEquals("sq_csrf", res.csrfCookie)
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun sanitizeCdpCookieForRestoreHandlesHostSessionDomainAndExpired() {
        val now = 1_750_000_000.0

        val hostCookie = JSONObject().apply {
            put("name", "__Host-sessionid")
            put("value", "sess_secret")
            put("domain", "chat.company.ru")
            put("path", "/")
            put("secure", true)
            put("httpOnly", true)
            put("expires", now + 86400.0)
            put("sameSite", "Lax")
            put("priority", "High")
            put("sourceScheme", "Secure")
            put("sourcePort", 443)
            put("size", 30) // extra CDP field should be stripped
        }
        val cleanHost = ChromiumCookieHelper.sanitizeCdpCookieForRestore(hostCookie, now)
        assertNotNull(cleanHost)
        assertEquals("__Host-sessionid", cleanHost!!.getString("name"))
        assertEquals("chat.company.ru", cleanHost.getString("domain"))
        assertTrue(cleanHost.getBoolean("httpOnly"))
        assertTrue(cleanHost.getBoolean("secure"))
        assertEquals("Lax", cleanHost.getString("sameSite"))
        assertEquals(443, cleanHost.getInt("sourcePort"))
        assertFalse(cleanHost.has("size"))

        // Session cookie (expires <= 0) must be kept without an "expires" field.
        val sessionCookie = JSONObject().apply {
            put("name", "KC_RESTART")
            put("value", "abc")
            put("domain", ".company.ru")
            put("path", "/")
            put("secure", true)
            put("httpOnly", true)
            put("expires", -1.0)
            put("sameSite", "UnknownValue")
        }
        val cleanSession = ChromiumCookieHelper.sanitizeCdpCookieForRestore(sessionCookie, now)
        assertNotNull(cleanSession)
        assertEquals(".company.ru", cleanSession!!.getString("domain"))
        assertFalse(cleanSession.has("expires"))
        assertFalse(cleanSession.has("sameSite"))

        // Expired persistent cookie must be pruned.
        val expiredCookie = JSONObject().apply {
            put("name", "old_cookie")
            put("value", "dead")
            put("domain", "chat.company.ru")
            put("expires", now - 60.0)
        }
        assertNull(ChromiumCookieHelper.sanitizeCdpCookieForRestore(expiredCookie, now))
    }

    @Test
    fun saveAndLoadCookieVaultRoundTripsAndPrunesExpired() {
        val now = 1_750_000_000.0
        val tmpFile = File.createTempFile("chromium_vault_", ".json")
        try {
            val arr = JSONArray().apply {
                put(
                    JSONObject().apply {
                        put("name", "__Host-sessionid")
                        put("value", "vault_sess")
                        put("domain", "chat.company.ru")
                        put("path", "/")
                        put("secure", true)
                        put("httpOnly", true)
                        put("expires", now + 3600.0)
                    },
                )
                put(
                    JSONObject().apply {
                        put("name", "expired_one")
                        put("value", "gone")
                        put("domain", "chat.company.ru")
                        put("expires", now - 10.0)
                    },
                )
            }
            assertTrue(ChromiumCookieHelper.saveCookiesToVaultFile(tmpFile, arr, now))
            val loaded = ChromiumCookieHelper.loadRawCookiesFromVault(tmpFile)
            assertNotNull(loaded)
            assertEquals(1, loaded!!.length())
            assertEquals("__Host-sessionid", loaded.getJSONObject(0).getString("name"))
            assertEquals("vault_sess", loaded.getJSONObject(0).getString("value"))
        } finally {
            tmpFile.delete()
        }
    }

    @Test
    fun readHttpResponseBodyDoesNotWaitForEofWhenContentLengthPresent() {
        val body = """{"webSocketDebuggerUrl":"ws://127.0.0.1/dev"}"""
        val raw = ("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n" +
            "Content-Length: ${body.toByteArray(Charsets.UTF_8).size}\r\n\r\n$body")
            .toByteArray(Charsets.UTF_8)

        val keepAliveStream = object : InputStream() {
            private var pos = 0
            override fun read(): Int {
                if (pos >= raw.size) throw SocketTimeoutException("keep-alive socket did not close")
                return raw[pos++].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (pos >= raw.size) throw SocketTimeoutException("keep-alive socket did not close")
                val n = minOf(len, raw.size - pos)
                System.arraycopy(raw, pos, b, off, n)
                pos += n
                return n
            }
        }

        val parsed = ChromiumCookieHelper.readHttpResponseBody(DataInputStream(keepAliveStream))
        assertEquals(body, parsed)
    }
}
