package com.zulip.webview.background

import android.content.Context
import com.zulip.webview.ChromiumCookieHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.zip.GZIPInputStream

data class ZulipMessage(
    val id: Int,
    val senderId: Int,
    val senderFullName: String,
    val avatarUrl: String?,
    val timestampSeconds: Long,
    val type: String, // "stream" or "private"
    val contentHtml: String,
    val streamId: Int?,
    val streamName: String?,
    val topic: String?,
    val recipientIds: List<Int>,
    val flags: Set<String>,
)

data class ServerSettingsInfo(
    val realmName: String?,
    val zulipFeatureLevel: Int,
)

data class UserProfileInfo(
    val userId: Int,
    val email: String?,
    val fullName: String?,
)

sealed class RegisterResult {
    data class Success(
        val queueId: String,
        val lastEventId: Int,
        val realmName: String?,
        val realmPushNotificationsEnabled: Boolean,
        val userSettings: CachedUserNotifSettings,
        val subscriptions: List<CachedStreamRule>,
        val userTopics: Map<String, Int>,
        val mutedUserIds: Set<Int>,
        val alertWords: Set<String>,
    ) : RegisterResult()

    data object Unauthorized : RegisterResult()
    data class Error(val message: String) : RegisterResult()
}

sealed class EventsResult {
    data class Success(val events: List<JSONObject>) : EventsResult()
    data object QueueExpired : EventsResult()
    data object Unauthorized : EventsResult()
    data class Error(val message: String) : EventsResult()
}

sealed class MessagesResult {
    data class Success(val messages: List<ZulipMessage>, val foundNewest: Boolean) : MessagesResult()
    data object Unauthorized : MessagesResult()
    data class Error(val message: String) : MessagesResult()
}

class ZulipSessionApiClient(private val context: Context) {
    companion object {
        private const val CONNECT_TIMEOUT_MS = 8_000
        private const val READ_TIMEOUT_MS = 10_000
        private const val USER_AGENT = "ZulipWebAndroid/1.3.5 (Android; Chromium/160)"

        private val CSRF_INPUT_REGEX_1 = Regex(
            """<input[^>]*name=["']csrfmiddlewaretoken["'][^>]*value=["']([^"']+)["']""",
            RegexOption.IGNORE_CASE,
        )
        private val CSRF_INPUT_REGEX_2 = Regex(
            """<input[^>]*value=["']([^"']+)["'][^>]*name=["']csrfmiddlewaretoken["']""",
            RegexOption.IGNORE_CASE,
        )

        fun extractCookieValue(cookieHeader: String?, vararg names: String): String? {
            if (cookieHeader.isNullOrBlank()) return null
            val parts = cookieHeader.split(';')
            for (name in names) {
                for (part in parts) {
                    val trimmed = part.trim()
                    if (trimmed.startsWith("$name=")) {
                        val v = trimmed.substring(name.length + 1).trim()
                        if (v.isNotEmpty()) return v
                    }
                }
            }
            return null
        }

        fun hasSessionCookie(cookieHeader: String?): Boolean {
            return extractCookieValue(
                cookieHeader,
                "__Host-sessionid",
                "sessionid",
            ) != null
        }
    }

    fun getWebViewCookieHeader(serverUrl: String): String? {
        val stored = BackgroundSyncPrefs.getCookieHeader(context)
        if (hasSessionCookie(stored)) return stored
        val fromVault = ChromiumCookieHelper.readCookiesFromVault(context, serverUrl)
        if (fromVault != null && hasSessionCookie(fromVault.cookieHeader)) {
            BackgroundSyncPrefs.setCookieHeader(context, fromVault.cookieHeader)
            if (fromVault.csrfCookie.isNotBlank()) {
                BackgroundSyncPrefs.updateCsrfAndUser(context, csrfToken = fromVault.csrfCookie)
            }
            return fromVault.cookieHeader
        }
        val fromSqlite = ChromiumCookieHelper.readCookiesFromSqlite(context, serverUrl)
        if (fromSqlite != null && hasSessionCookie(fromSqlite.cookieHeader)) {
            BackgroundSyncPrefs.setCookieHeader(context, fromSqlite.cookieHeader)
            if (fromSqlite.csrfCookie.isNotBlank()) {
                BackgroundSyncPrefs.updateCsrfAndUser(context, csrfToken = fromSqlite.csrfCookie)
            }
            return fromSqlite.cookieHeader
        }
        return stored
    }

    fun fetchServerSettings(serverUrl: String): ServerSettingsInfo? {
        val resp = rawRequest(
            serverUrl = serverUrl,
            method = "GET",
            pathAndQuery = "api/v1/server_settings",
            cookieHeader = null,
            csrfToken = null,
            formParams = null,
        )
        if (resp.statusCode != 200 || resp.json == null) return null
        val json = resp.json
        val realmName = if (json.isNull("realm_name")) null else json.optString("realm_name", "").ifEmpty { null }
        val fl = json.optInt("zulip_feature_level", 0)
        return ServerSettingsInfo(realmName, fl)
    }

    fun fetchCurrentUser(serverUrl: String): UserProfileInfo? {
        val cookie = getWebViewCookieHeader(serverUrl) ?: return null
        if (!hasSessionCookie(cookie)) return null
        val resp = rawRequest(
            serverUrl = serverUrl,
            method = "GET",
            pathAndQuery = "json/users/me",
            cookieHeader = cookie,
            csrfToken = resolveCsrfToken(serverUrl, cookie),
            formParams = null,
        )
        if (resp.statusCode != 200 || resp.json == null) return null
        val json = resp.json
        val userId = json.optInt("user_id", -1)
        if (userId <= 0) return null
        return UserProfileInfo(
            userId = userId,
            email = json.optString("email", "").ifEmpty { null },
            fullName = json.optString("full_name", "").ifEmpty { null },
        )
    }

    fun registerQueue(session: BackgroundSyncPrefs.SessionInfo): RegisterResult {
        val serverUrl = session.serverUrl ?: return RegisterResult.Unauthorized
        val cookie = getWebViewCookieHeader(serverUrl)
        if (!hasSessionCookie(cookie)) return RegisterResult.Unauthorized

        val params = linkedMapOf(
            "apply_markdown" to "true",
            "client_gravatar" to "true",
            "slim_presence" to "true",
            "include_subscribers" to "false",
            "event_types" to """["message","update_message_flags","delete_message","user_settings","subscription","user_topic","muted_users","alert_words","realm"]""",
            "fetch_event_types" to """["realm","user_settings","subscription","user_topic","muted_users","alert_words"]""",
            "client_capabilities" to """{"notification_settings_null":true,"bulk_message_deletion":true,"user_settings_object":true,"empty_topic_name":true}""",
        )
        if (session.zulipFeatureLevel >= 481) {
            params["idle_queue_timeout"] = "\"mobile\""
        }

        var csrf = resolveCsrfToken(serverUrl, cookie)
        var resp = rawRequest(serverUrl, "POST", "json/register", cookie, csrf, params)
        if (resp.statusCode == 403) {
            val refreshed = refreshCsrfFromHomePage(serverUrl, cookie)
            if (refreshed != null) {
                csrf = refreshed
                BackgroundSyncPrefs.updateCsrfAndUser(context, csrfToken = refreshed)
                resp = rawRequest(serverUrl, "POST", "json/register", cookie, csrf, params)
            }
        }

        if (resp.statusCode == 401 || resp.statusCode == 403) return RegisterResult.Unauthorized
        if (resp.statusCode != 200 || resp.json == null) {
            return RegisterResult.Error("register HTTP ${resp.statusCode}")
        }
        val json = resp.json
        val queueId = json.optString("queue_id", "")
        if (queueId.isEmpty()) return RegisterResult.Error("register missing queue_id")

        val lastEventId = json.optInt("last_event_id", -1)
        val realmName = if (json.isNull("realm_name")) null else json.optString("realm_name", "").ifEmpty { null }
        val realmPushEnabled = json.optBoolean("realm_push_notifications_enabled", false)
        val userSettings = CachedUserNotifSettings.fromJson(json.optJSONObject("user_settings"))

        val subs = mutableListOf<CachedStreamRule>()
        val subsArr = json.optJSONArray("subscriptions")
        if (subsArr != null) {
            for (i in 0 until subsArr.length()) {
                subs.add(CachedStreamRule.fromJson(subsArr.getJSONObject(i)))
            }
        }

        val topics = mutableMapOf<String, Int>()
        val topicsArr = json.optJSONArray("user_topics")
        if (topicsArr != null) {
            for (i in 0 until topicsArr.length()) {
                val item = topicsArr.getJSONObject(i)
                val streamId = item.getInt("stream_id")
                val topicName = item.optString("topic_name", "")
                val policy = item.optInt("visibility_policy", 0)
                if (policy != 0) {
                    topics[AccountSyncState.topicKey(streamId, topicName)] = policy
                }
            }
        }

        val mutedUsers = mutableSetOf<Int>()
        val mutedArr = json.optJSONArray("muted_users")
        if (mutedArr != null) {
            for (i in 0 until mutedArr.length()) {
                val item = mutedArr.opt(i)
                when (item) {
                    is Int -> mutedUsers.add(item)
                    is Number -> mutedUsers.add(item.toInt())
                    is JSONObject -> if (item.has("id")) mutedUsers.add(item.getInt("id"))
                    else -> Unit
                }
            }
        }

        val alertWords = mutableSetOf<String>()
        val alertArr = json.optJSONArray("alert_words")
        if (alertArr != null) {
            for (i in 0 until alertArr.length()) {
                val w = alertArr.optString(i, "")
                if (w.isNotEmpty()) alertWords.add(w)
            }
        }

        return RegisterResult.Success(
            queueId = queueId,
            lastEventId = lastEventId,
            realmName = realmName,
            realmPushNotificationsEnabled = realmPushEnabled,
            userSettings = userSettings,
            subscriptions = subs,
            userTopics = topics,
            mutedUserIds = mutedUsers,
            alertWords = alertWords,
        )
    }

    fun getEvents(serverUrl: String, queueId: String, lastEventId: Int): EventsResult {
        val cookie = getWebViewCookieHeader(serverUrl)
        if (!hasSessionCookie(cookie)) return EventsResult.Unauthorized

        val query = "queue_id=${enc(queueId)}&last_event_id=$lastEventId&dont_block=true"
        val resp = rawRequest(serverUrl, "GET", "json/events?$query", cookie, null, null)
        if (resp.statusCode == 401 || resp.statusCode == 403) return EventsResult.Unauthorized
        if (resp.statusCode == 400 && resp.json?.optString("code") == "BAD_EVENT_QUEUE_ID") {
            return EventsResult.QueueExpired
        }
        if (resp.statusCode != 200 || resp.json == null) {
            return EventsResult.Error("events HTTP ${resp.statusCode}")
        }
        val arr = resp.json.optJSONArray("events") ?: JSONArray()
        val list = ArrayList<JSONObject>(arr.length())
        for (i in 0 until arr.length()) {
            list.add(arr.getJSONObject(i))
        }
        return EventsResult.Success(list)
    }

    fun fetchLatestMessageId(serverUrl: String, selfUserId: Int): MessagesResult {
        val cookie = getWebViewCookieHeader(serverUrl)
        if (!hasSessionCookie(cookie)) return MessagesResult.Unauthorized

        val path = "json/messages?anchor=newest&num_before=1&num_after=0&apply_markdown=false&allow_empty_topic_name=true"
        val resp = rawRequest(serverUrl, "GET", path, cookie, null, null)
        if (resp.statusCode == 401 || resp.statusCode == 403) return MessagesResult.Unauthorized
        if (resp.statusCode != 200 || resp.json == null) {
            return MessagesResult.Error("messages newest HTTP ${resp.statusCode}")
        }
        val messages = parseMessagesArray(resp.json.optJSONArray("messages"), selfUserId)
        return MessagesResult.Success(messages, resp.json.optBoolean("found_newest", true))
    }

    fun fetchUnreadMessagesAfter(serverUrl: String, anchorMessageId: Int, selfUserId: Int): MessagesResult {
        val cookie = getWebViewCookieHeader(serverUrl)
        if (!hasSessionCookie(cookie)) return MessagesResult.Unauthorized

        val narrow = enc("""[{"operator":"is","operand":"unread"}]""")
        val path = "json/messages?anchor=$anchorMessageId&include_anchor=true&num_before=0&num_after=100&narrow=$narrow&apply_markdown=true&client_gravatar=true&allow_empty_topic_name=true"
        val resp = rawRequest(serverUrl, "GET", path, cookie, null, null)
        if (resp.statusCode == 401 || resp.statusCode == 403) return MessagesResult.Unauthorized
        if (resp.statusCode != 200 || resp.json == null) {
            return MessagesResult.Error("messages unread HTTP ${resp.statusCode}")
        }
        val messages = parseMessagesArray(resp.json.optJSONArray("messages"), selfUserId)
        return MessagesResult.Success(messages, resp.json.optBoolean("found_newest", true))
    }

    fun findReadOrDeletedMessageIds(serverUrl: String, candidateIds: Set<Int>): Set<Int>? {
        if (candidateIds.isEmpty()) return emptySet()
        val cookie = getWebViewCookieHeader(serverUrl)
        if (!hasSessionCookie(cookie)) return null

        val narrow = enc("""[{"operator":"is","operand":"unread"}]""")
        val remaining = candidateIds.toSortedSet()
        val readOrDeleted = LinkedHashSet<Int>()

        for (page in 0 until 3) {
            if (remaining.isEmpty()) break
            val anchor = remaining.first()
            val path = "json/messages?anchor=$anchor&include_anchor=true&num_before=0&num_after=200&narrow=$narrow&apply_markdown=false&allow_empty_topic_name=true"
            val resp = rawRequest(serverUrl, "GET", path, cookie, null, null)
            if (resp.statusCode != 200 || resp.json == null) return null

            val arr = resp.json.optJSONArray("messages")
            val unreadIds = HashSet<Int>(arr?.length() ?: 0)
            var maxReturnedId = anchor
            if (arr != null) {
                for (i in 0 until arr.length()) {
                    val id = arr.optJSONObject(i)?.optInt("id", -1) ?: -1
                    if (id > 0) {
                        unreadIds.add(id)
                        if (id > maxReturnedId) maxReturnedId = id
                    }
                }
            }
            val foundNewest = resp.json.optBoolean("found_newest", true)

            val snapshot = remaining.toList()
            for (id in snapshot) {
                if (foundNewest || id <= maxReturnedId) {
                    if (id !in unreadIds) {
                        readOrDeleted.add(id)
                    }
                    remaining.remove(id)
                }
            }
            if (foundNewest || maxReturnedId <= anchor) break
        }
        return readOrDeleted
    }

    fun parseMessageFromEvent(event: JSONObject, selfUserId: Int): ZulipMessage {
        val msgObj = event.getJSONObject("message")
        val flagsArr = event.optJSONArray("flags") ?: msgObj.optJSONArray("flags")
        return parseMessage(msgObj, flagsArr, selfUserId)
    }

    private fun resolveCsrfToken(serverUrl: String, cookieHeader: String?): String? {
        val stored = BackgroundSyncPrefs.getSession(context).csrfToken
        if (!stored.isNullOrBlank()) return stored
        return extractCookieValue(cookieHeader, "__Host-csrftoken", "csrftoken")
            ?: extractCookieValue(getWebViewCookieHeader(serverUrl), "__Host-csrftoken", "csrftoken")
    }

    private fun refreshCsrfFromHomePage(serverUrl: String, cookieHeader: String?): String? {
        val resp = rawRequest(serverUrl, "GET", "", cookieHeader, null, null)
        if (resp.statusCode != 200 || resp.bodyText.isNullOrBlank()) return null
        val m1 = CSRF_INPUT_REGEX_1.find(resp.bodyText)
        if (m1 != null) return m1.groupValues[1]
        val m2 = CSRF_INPUT_REGEX_2.find(resp.bodyText)
        if (m2 != null) return m2.groupValues[1]
        return extractCookieValue(getWebViewCookieHeader(serverUrl), "__Host-csrftoken", "csrftoken")
    }

    private fun parseMessagesArray(arr: JSONArray?, selfUserId: Int): List<ZulipMessage> {
        if (arr == null) return emptyList()
        val result = ArrayList<ZulipMessage>(arr.length())
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            result.add(parseMessage(obj, obj.optJSONArray("flags"), selfUserId))
        }
        return result
    }

    private fun parseMessage(obj: JSONObject, flagsArr: JSONArray?, selfUserId: Int): ZulipMessage {
        val flags = mutableSetOf<String>()
        if (flagsArr != null) {
            for (i in 0 until flagsArr.length()) {
                flags.add(flagsArr.getString(i))
            }
        }
        val type = obj.optString("type", "stream")
        val streamId = if (type == "stream" && obj.has("stream_id") && !obj.isNull("stream_id")) {
            obj.getInt("stream_id")
        } else {
            null
        }
        val topic = if (type == "stream") obj.optString("subject", "") else null

        var streamName: String? = null
        val recipientIds = sortedSetOf<Int>()
        val rawDisplayRecipient = obj.opt("display_recipient")
        if (type == "stream" && rawDisplayRecipient is String) {
            streamName = rawDisplayRecipient
        } else if (type == "private" && rawDisplayRecipient is JSONArray) {
            recipientIds.add(selfUserId)
            for (i in 0 until rawDisplayRecipient.length()) {
                val u = rawDisplayRecipient.optJSONObject(i) ?: continue
                if (u.has("id")) recipientIds.add(u.getInt("id"))
            }
        }

        val avatarUrl = if (obj.isNull("avatar_url")) null else obj.optString("avatar_url", "").ifEmpty { null }

        return ZulipMessage(
            id = obj.getInt("id"),
            senderId = obj.getInt("sender_id"),
            senderFullName = obj.optString("sender_full_name", ""),
            avatarUrl = avatarUrl,
            timestampSeconds = obj.optLong("timestamp", System.currentTimeMillis() / 1000L),
            type = type,
            contentHtml = obj.optString("content", ""),
            streamId = streamId,
            streamName = streamName,
            topic = topic,
            recipientIds = recipientIds.toList(),
            flags = flags,
        )
    }

    private data class HttpResponse(
        val statusCode: Int,
        val json: JSONObject?,
        val bodyText: String?,
    )

    private fun rawRequest(
        serverUrl: String,
        method: String,
        pathAndQuery: String,
        cookieHeader: String?,
        csrfToken: String?,
        formParams: Map<String, String>?,
    ): HttpResponse {
        val base = serverUrl.trimEnd('/')
        val fullUrl = if (pathAndQuery.isEmpty()) "$base/" else "$base/$pathAndQuery"
        val url = URL(fullUrl)
        val conn = (url.openConnection() as HttpURLConnection).apply {
            requestMethod = method
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            instanceFollowRedirects = false
            setRequestProperty("Accept-Encoding", "gzip")
            setRequestProperty("User-Agent", USER_AGENT)
            setRequestProperty("X-Requested-With", "XMLHttpRequest")
            if (!cookieHeader.isNullOrBlank()) {
                setRequestProperty("Cookie", cookieHeader)
            }
            if (!csrfToken.isNullOrBlank()) {
                setRequestProperty("X-CSRFToken", csrfToken)
            }
            setRequestProperty("Referer", "$base/")
            setRequestProperty("Origin", base)
        }
        return try {
            if (formParams != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                val body = formParams.entries.joinToString("&") { (k, v) -> "${enc(k)}=${enc(v)}" }
                conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream: InputStream? = if (code in 200..299) conn.inputStream else conn.errorStream
            val text = stream?.use { raw ->
                val decoded = if (conn.contentEncoding?.contains("gzip", ignoreCase = true) == true) {
                    GZIPInputStream(raw)
                } else {
                    raw
                }
                readUtf8(decoded)
            }
            val json = if (!text.isNullOrBlank()) {
                try {
                    JSONObject(text)
                } catch (_: Exception) {
                    null
                }
            } else {
                null
            }
            HttpResponse(code, json, text)
        } catch (_: Exception) {
            HttpResponse(-1, null, null)
        } finally {
            conn.disconnect()
        }
    }

    private fun readUtf8(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    private fun enc(value: String): String = URLEncoder.encode(value, "UTF-8")
}
