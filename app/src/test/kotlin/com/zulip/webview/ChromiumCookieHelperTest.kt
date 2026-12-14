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
import java.io.File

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
}
