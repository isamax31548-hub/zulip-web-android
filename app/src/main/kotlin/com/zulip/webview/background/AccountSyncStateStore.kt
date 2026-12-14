package com.zulip.webview.background

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class CachedUserNotifSettings(
    val enableOfflinePushNotifications: Boolean = true,
    val enableDesktopNotifications: Boolean = true,
    val enableStreamPushNotifications: Boolean = false,
    val enableStreamDesktopNotifications: Boolean = false,
    val wildcardMentionsNotify: Boolean = true,
    val enableFollowedTopicPushNotifications: Boolean = true,
    val enableFollowedTopicDesktopNotifications: Boolean = true,
    val enableFollowedTopicWildcardMentionsNotify: Boolean = true,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("enable_offline_push_notifications", enableOfflinePushNotifications)
        put("enable_desktop_notifications", enableDesktopNotifications)
        put("enable_stream_push_notifications", enableStreamPushNotifications)
        put("enable_stream_desktop_notifications", enableStreamDesktopNotifications)
        put("wildcard_mentions_notify", wildcardMentionsNotify)
        put("enable_followed_topic_push_notifications", enableFollowedTopicPushNotifications)
        put("enable_followed_topic_desktop_notifications", enableFollowedTopicDesktopNotifications)
        put("enable_followed_topic_wildcard_mentions_notify", enableFollowedTopicWildcardMentionsNotify)
    }

    companion object {
        fun fromJson(obj: JSONObject?): CachedUserNotifSettings {
            if (obj == null) return CachedUserNotifSettings()
            return CachedUserNotifSettings(
                enableOfflinePushNotifications = obj.optBoolean("enable_offline_push_notifications", true),
                enableDesktopNotifications = obj.optBoolean("enable_desktop_notifications", true),
                enableStreamPushNotifications = obj.optBoolean("enable_stream_push_notifications", false),
                enableStreamDesktopNotifications = obj.optBoolean("enable_stream_desktop_notifications", false),
                wildcardMentionsNotify = obj.optBoolean("wildcard_mentions_notify", true),
                enableFollowedTopicPushNotifications = obj.optBoolean("enable_followed_topic_push_notifications", true),
                enableFollowedTopicDesktopNotifications = obj.optBoolean("enable_followed_topic_desktop_notifications", true),
                enableFollowedTopicWildcardMentionsNotify = obj.optBoolean("enable_followed_topic_wildcard_mentions_notify", true),
            )
        }
    }
}

data class CachedStreamRule(
    val streamId: Int,
    val name: String,
    val isMuted: Boolean,
    val pushNotifications: Boolean?,
    val desktopNotifications: Boolean?,
    val wildcardMentionsNotify: Boolean?,
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("stream_id", streamId)
        put("name", name)
        put("is_muted", isMuted)
        put("push_notifications", pushNotifications ?: JSONObject.NULL)
        put("desktop_notifications", desktopNotifications ?: JSONObject.NULL)
        put("wildcard_mentions_notify", wildcardMentionsNotify ?: JSONObject.NULL)
    }

    companion object {
        fun optNullableBoolean(obj: JSONObject, key: String): Boolean? {
            if (!obj.has(key) || obj.isNull(key)) return null
            val raw = obj.opt(key)
            return if (raw is Boolean) raw else null
        }

        fun fromJson(obj: JSONObject): CachedStreamRule {
            return CachedStreamRule(
                streamId = obj.getInt("stream_id"),
                name = obj.optString("name", ""),
                isMuted = obj.optBoolean("is_muted", false),
                pushNotifications = optNullableBoolean(obj, "push_notifications"),
                desktopNotifications = optNullableBoolean(obj, "desktop_notifications"),
                wildcardMentionsNotify = optNullableBoolean(obj, "wildcard_mentions_notify"),
            )
        }
    }
}

data class AccountSyncState(
    val realmUrl: String,
    val userId: Int,
    var queueId: String? = null,
    var lastEventId: Int = -1,
    var lastSeenMessageId: Int? = null,
    var realmName: String? = null,
    var realmPushNotificationsEnabled: Boolean = false,
    var userSettings: CachedUserNotifSettings = CachedUserNotifSettings(),
    val subscriptions: MutableMap<Int, CachedStreamRule> = mutableMapOf(),
    val userTopics: MutableMap<String, Int> = mutableMapOf(),
    val mutedUserIds: MutableSet<Int> = mutableSetOf(),
    val alertWords: MutableSet<String> = mutableSetOf(),
) {
    fun topicVisibilityPolicy(streamId: Int, topic: String): Int =
        userTopics[topicKey(streamId, topic)] ?: 0

    fun toJson(): JSONObject = JSONObject().apply {
        put("realm_url", realmUrl)
        put("user_id", userId)
        put("queue_id", queueId ?: JSONObject.NULL)
        put("last_event_id", lastEventId)
        put("last_seen_message_id", lastSeenMessageId ?: JSONObject.NULL)
        put("realm_name", realmName ?: JSONObject.NULL)
        put("realm_push_notifications_enabled", realmPushNotificationsEnabled)
        put("user_settings", userSettings.toJson())

        val subsArr = JSONArray()
        subscriptions.values.forEach { subsArr.put(it.toJson()) }
        put("subscriptions", subsArr)

        val topicsObj = JSONObject()
        userTopics.forEach { (k, v) -> topicsObj.put(k, v) }
        put("user_topics", topicsObj)

        val mutedArr = JSONArray()
        mutedUserIds.forEach { mutedArr.put(it) }
        put("muted_users", mutedArr)

        val alertArr = JSONArray()
        alertWords.forEach { alertArr.put(it) }
        put("alert_words", alertArr)
    }

    companion object {
        fun topicKey(streamId: Int, topic: String): String =
            "$streamId:${topic.lowercase(Locale.ROOT)}"

        fun fromJson(obj: JSONObject): AccountSyncState {
            val state = AccountSyncState(
                realmUrl = obj.getString("realm_url"),
                userId = obj.getInt("user_id"),
                queueId = if (obj.isNull("queue_id")) null else obj.optString("queue_id", "").ifEmpty { null },
                lastEventId = obj.optInt("last_event_id", -1),
                lastSeenMessageId = if (obj.isNull("last_seen_message_id")) null else obj.optInt("last_seen_message_id"),
                realmName = if (obj.isNull("realm_name")) null else obj.optString("realm_name", "").ifEmpty { null },
                realmPushNotificationsEnabled = obj.optBoolean("realm_push_notifications_enabled", false),
                userSettings = CachedUserNotifSettings.fromJson(obj.optJSONObject("user_settings")),
            )

            val subsArr = obj.optJSONArray("subscriptions")
            if (subsArr != null) {
                for (i in 0 until subsArr.length()) {
                    val sub = CachedStreamRule.fromJson(subsArr.getJSONObject(i))
                    state.subscriptions[sub.streamId] = sub
                }
            }

            val topicsObj = obj.optJSONObject("user_topics")
            if (topicsObj != null) {
                val keys = topicsObj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    state.userTopics[k] = topicsObj.getInt(k)
                }
            }

            val mutedArr = obj.optJSONArray("muted_users")
            if (mutedArr != null) {
                for (i in 0 until mutedArr.length()) {
                    state.mutedUserIds.add(mutedArr.getInt(i))
                }
            }

            val alertArr = obj.optJSONArray("alert_words")
            if (alertArr != null) {
                for (i in 0 until alertArr.length()) {
                    state.alertWords.add(alertArr.getString(i))
                }
            }

            return state
        }
    }
}

class AccountSyncStateStore(private val stateFile: File) {
    constructor(context: Context) : this(
        File(context.applicationContext.noBackupFilesDir, "zulip_webview_sync_state.json")
    )

    fun load(): AccountSyncState? {
        if (!stateFile.exists() || !stateFile.isFile) return null
        return try {
            val raw = stateFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) null else AccountSyncState.fromJson(JSONObject(raw))
        } catch (_: Exception) {
            null
        }
    }

    fun save(state: AccountSyncState?) {
        if (state == null) {
            stateFile.delete()
            return
        }
        stateFile.parentFile?.mkdirs()
        val tmpFile = File(stateFile.parentFile, "${stateFile.name}.tmp")
        tmpFile.writeText(state.toJson().toString(), Charsets.UTF_8)
        if (!tmpFile.renameTo(stateFile)) {
            stateFile.writeText(state.toJson().toString(), Charsets.UTF_8)
            tmpFile.delete()
        }
    }
}
