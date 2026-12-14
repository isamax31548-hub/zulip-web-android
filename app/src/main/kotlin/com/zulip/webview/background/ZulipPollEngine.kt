package com.zulip.webview.background

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

data class PollOutcome(
    val summary: String,
    val notifiedCount: Int,
)

object ZulipPollEngine {
    private val lock = ReentrantLock()

    fun runPoll(context: Context, force: Boolean = false): PollOutcome = lock.withLock {
        val appContext = context.applicationContext
        val settings = BackgroundSyncPrefs.getSettings(appContext)
        val status = BackgroundSyncPrefs.getStatus(appContext)

        if (!force) {
            if (!settings.enabled) {
                ZulipBackgroundScheduler.cancelAll(appContext)
                return PollOutcome("disabled", 0)
            }
            if (status.isAppInForeground) {
                return PollOutcome("foreground_skip", 0)
            }
        }

        val session = BackgroundSyncPrefs.getSession(appContext)
        val serverUrl = session.serverUrl
        if (serverUrl.isNullOrBlank()) {
            ZulipBackgroundScheduler.cancelAll(appContext)
            BackgroundSyncPrefs.recordPollResult(appContext, "no_server", 0, hadActivity = false)
            return PollOutcome("no_server", 0)
        }

        val networkCheck = checkNetwork(appContext, settings.wifiOnly)
        if (networkCheck != null) {
            if (!force) {
                ZulipBackgroundScheduler.scheduleNext(appContext)
            }
            return PollOutcome(networkCheck, 0)
        }

        val api = ZulipSessionApiClient(appContext)
        val renderer = NativeNotificationRenderer(appContext)
        val stateStore = AccountSyncStateStore(appContext)

        val cookie = api.getWebViewCookieHeader(serverUrl)
        if (!ZulipSessionApiClient.hasSessionCookie(cookie)) {
            handleLoggedOut(appContext, stateStore, renderer)
            return PollOutcome("logged_out", 0)
        }

        var selfUserId = session.userId
        if (selfUserId <= 0) {
            val profile = api.fetchCurrentUser(serverUrl)
            if (profile == null) {
                handleLoggedOut(appContext, stateStore, renderer)
                return PollOutcome("logged_out", 0)
            }
            selfUserId = profile.userId
            BackgroundSyncPrefs.updateCsrfAndUser(
                appContext,
                userId = profile.userId,
                userEmail = profile.email,
                userFullName = profile.fullName,
            )
        }

        var state = stateStore.load()
        if (state == null || state.realmUrl != serverUrl || state.userId != selfUserId) {
            state = AccountSyncState(
                realmUrl = serverUrl,
                userId = selfUserId,
                realmName = session.realmName,
            )
        } else if (!session.realmName.isNullOrEmpty()) {
            state.realmName = session.realmName
        }

        if (state.lastSeenMessageId == null) {
            when (val latestRes = api.fetchLatestMessageId(serverUrl, selfUserId)) {
                is MessagesResult.Success -> {
                    state.lastSeenMessageId = latestRes.messages.maxOfOrNull { it.id } ?: 0
                }
                is MessagesResult.Unauthorized -> {
                    handleLoggedOut(appContext, stateStore, renderer)
                    return PollOutcome("logged_out", 0)
                }
                is MessagesResult.Error -> {
                    BackgroundSyncPrefs.recordPollResult(appContext, "network_error", 0, hadActivity = false)
                    if (!force) ZulipBackgroundScheduler.scheduleNext(appContext)
                    return PollOutcome("network_error", 0)
                }
            }
        }

        var queueId = state.queueId
        if (queueId == null) {
            when (val reg = api.registerQueue(BackgroundSyncPrefs.getSession(appContext))) {
                is RegisterResult.Success -> {
                    applySnapshot(state, reg)
                    queueId = reg.queueId
                }
                is RegisterResult.Unauthorized -> {
                    handleLoggedOut(appContext, stateStore, renderer)
                    return PollOutcome("logged_out", 0)
                }
                is RegisterResult.Error -> {
                    stateStore.save(state)
                    BackgroundSyncPrefs.recordPollResult(appContext, "network_error", 0, hadActivity = false)
                    if (!force) ZulipBackgroundScheduler.scheduleNext(appContext)
                    return PollOutcome("network_error", 0)
                }
            }
        }

        var totalNotified = 0
        var anyActivity = false
        var summary = "ok"

        when (val eventsRes = api.getEvents(serverUrl, queueId, state.lastEventId)) {
            is EventsResult.Success -> {
                val outcome = processEvents(
                    serverUrl = serverUrl,
                    selfUserId = selfUserId,
                    state = state,
                    events = eventsRes.events,
                    settings = settings,
                    cookieHeader = cookie,
                    api = api,
                    renderer = renderer,
                )
                totalNotified = outcome.first
                anyActivity = outcome.second
                summary = if (totalNotified > 0) "notified:$totalNotified" else "ok"
            }

            is EventsResult.QueueExpired -> {
                state.queueId = null
                when (val reg = api.registerQueue(BackgroundSyncPrefs.getSession(appContext))) {
                    is RegisterResult.Success -> {
                        applySnapshot(state, reg)
                        val outcome = recoverMissedAfterQueueExpiry(
                            serverUrl = serverUrl,
                            selfUserId = selfUserId,
                            state = state,
                            settings = settings,
                            cookieHeader = cookie,
                            api = api,
                            renderer = renderer,
                        )
                        totalNotified = outcome.first
                        anyActivity = outcome.second
                        summary = if (totalNotified > 0) "notified:$totalNotified" else "ok"
                    }
                    is RegisterResult.Unauthorized -> {
                        handleLoggedOut(appContext, stateStore, renderer)
                        return PollOutcome("logged_out", 0)
                    }
                    is RegisterResult.Error -> {
                        summary = "network_error"
                    }
                }
            }

            is EventsResult.Unauthorized -> {
                handleLoggedOut(appContext, stateStore, renderer)
                return PollOutcome("logged_out", 0)
            }

            is EventsResult.Error -> {
                summary = "network_error"
            }
        }

        stateStore.save(state)
        BackgroundSyncPrefs.recordPollResult(
            appContext,
            summary = summary,
            notifiedCount = totalNotified,
            hadActivity = anyActivity,
        )

        if (!force) {
            ZulipBackgroundScheduler.scheduleNext(appContext)
        }
        return PollOutcome(summary, totalNotified)
    }

    private fun handleLoggedOut(
        context: Context,
        stateStore: AccountSyncStateStore,
        renderer: NativeNotificationRenderer,
    ) {
        stateStore.save(null)
        BackgroundSyncPrefs.clearUserSessionOnly(context)
        renderer.removeAllNotifications()
        ZulipBackgroundScheduler.cancelAll(context)
        BackgroundSyncPrefs.recordPollResult(context, "logged_out", 0, hadActivity = false)
    }

    private fun checkNetwork(context: Context, wifiOnly: Boolean): String? {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return "offline"
        val network = cm.activeNetwork ?: return "offline"
        val caps = cm.getNetworkCapabilities(network) ?: return "offline"
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) {
            return "offline"
        }
        if (wifiOnly && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) {
            return "waiting_wifi"
        }
        return null
    }

    private fun applySnapshot(state: AccountSyncState, reg: RegisterResult.Success) {
        state.queueId = reg.queueId
        state.lastEventId = reg.lastEventId
        if (!reg.realmName.isNullOrEmpty()) {
            state.realmName = reg.realmName
        }
        state.realmPushNotificationsEnabled = reg.realmPushNotificationsEnabled
        state.userSettings = reg.userSettings

        state.subscriptions.clear()
        reg.subscriptions.forEach { state.subscriptions[it.streamId] = it }

        state.userTopics.clear()
        state.userTopics.putAll(reg.userTopics)

        state.mutedUserIds.clear()
        state.mutedUserIds.addAll(reg.mutedUserIds)

        state.alertWords.clear()
        state.alertWords.addAll(reg.alertWords)
    }

    private fun processEvents(
        serverUrl: String,
        selfUserId: Int,
        state: AccountSyncState,
        events: List<JSONObject>,
        settings: BackgroundSyncPrefs.Settings,
        cookieHeader: String?,
        api: ZulipSessionApiClient,
        renderer: NativeNotificationRenderer,
    ): Pair<Int, Boolean> {
        var notified = 0
        var activity = false
        val readIdsToCancel = mutableSetOf<Int>()
        var readAll = false

        for (event in events) {
            val eventId = event.optInt("id", state.lastEventId)
            if (eventId > state.lastEventId) {
                state.lastEventId = eventId
            }

            when (event.optString("type")) {
                "message" -> {
                    val msg = api.parseMessageFromEvent(event, selfUserId)
                    val prevLastSeen = state.lastSeenMessageId ?: 0
                    if (msg.id > prevLastSeen) {
                        state.lastSeenMessageId = msg.id
                    }
                    if (ZulipNotificationFilter.shouldNotify(msg, state, settings.notifFilterMode)) {
                        if (renderer.showMessageNotification(
                                serverUrl = serverUrl,
                                selfUserId = selfUserId,
                                state = state,
                                message = msg,
                                cookieHeader = cookieHeader,
                                downloadAvatars = settings.downloadAvatars,
                            )
                        ) {
                            notified++
                            activity = true
                        }
                    }
                }

                "update_message_flags" -> {
                    if (event.optString("op") == "add" && event.optString("flag") == "read") {
                        if (event.optBoolean("all", false)) {
                            readAll = true
                            activity = true
                        } else {
                            val arr = event.optJSONArray("messages")
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    readIdsToCancel.add(arr.getInt(i))
                                }
                                if (arr.length() > 0) activity = true
                            }
                        }
                    }
                }

                "user_settings" -> applyUserSettingsEvent(state, event)
                "subscription" -> applySubscriptionEvent(state, event)
                "user_topic" -> applyUserTopicEvent(state, event)
                "muted_users" -> applyMutedUsersEvent(state, event)
                "alert_words" -> applyAlertWordsEvent(state, event)
                "realm" -> applyRealmEvent(state, event)
            }
        }

        if (readAll || readIdsToCancel.isNotEmpty()) {
            renderer.removeReadNotifications(
                realmUrl = serverUrl,
                userId = selfUserId,
                readMessageIds = readIdsToCancel,
                readAll = readAll,
            )
        }

        return notified to activity
    }

    private fun recoverMissedAfterQueueExpiry(
        serverUrl: String,
        selfUserId: Int,
        state: AccountSyncState,
        settings: BackgroundSyncPrefs.Settings,
        cookieHeader: String?,
        api: ZulipSessionApiClient,
        renderer: NativeNotificationRenderer,
    ): Pair<Int, Boolean> {
        val activeLastIds = renderer.getActiveLastMessageIdsForAccount(serverUrl, selfUserId)
        val lastSeen = state.lastSeenMessageId ?: return 0 to false
        val anchor = (activeLastIds.values + listOf(lastSeen)).minOrNull() ?: lastSeen

        val res = api.fetchUnreadMessagesAfter(serverUrl, anchor, selfUserId)
        if (res !is MessagesResult.Success) return 0 to false

        val unreadIds = res.messages.map { it.id }.toSet()
        val maxReturnedId = res.messages.maxOfOrNull { it.id } ?: anchor

        if (activeLastIds.isNotEmpty()) {
            val readActiveIds = activeLastIds.values.filter { activeId ->
                activeId !in unreadIds && (res.foundNewest || activeId <= maxReturnedId)
            }.toSet()
            if (readActiveIds.isNotEmpty()) {
                renderer.removeReadNotifications(
                    realmUrl = serverUrl,
                    userId = selfUserId,
                    readMessageIds = readActiveIds,
                    readAll = false,
                )
            }
        }

        var notified = 0
        var activity = false
        for (msg in res.messages) {
            if (msg.id <= lastSeen) continue
            if (msg.id > (state.lastSeenMessageId ?: 0)) {
                state.lastSeenMessageId = msg.id
            }
            if (ZulipNotificationFilter.shouldNotify(msg, state, settings.notifFilterMode)) {
                if (renderer.showMessageNotification(
                        serverUrl = serverUrl,
                        selfUserId = selfUserId,
                        state = state,
                        message = msg,
                        cookieHeader = cookieHeader,
                        downloadAvatars = settings.downloadAvatars,
                    )
                ) {
                    notified++
                    activity = true
                }
            }
        }
        return notified to activity
    }

    private fun applyUserSettingsEvent(state: AccountSyncState, event: JSONObject) {
        if (event.optString("op") != "update") return
        val prop = event.optString("property", "")
        val us = state.userSettings
        val raw = event.opt("value") as? Boolean ?: return
        state.userSettings = when (prop) {
            "enable_offline_push_notifications" -> us.copy(enableOfflinePushNotifications = raw)
            "enable_desktop_notifications" -> us.copy(enableDesktopNotifications = raw)
            "enable_stream_push_notifications" -> us.copy(enableStreamPushNotifications = raw)
            "enable_stream_desktop_notifications" -> us.copy(enableStreamDesktopNotifications = raw)
            "wildcard_mentions_notify" -> us.copy(wildcardMentionsNotify = raw)
            "enable_followed_topic_push_notifications" -> us.copy(enableFollowedTopicPushNotifications = raw)
            "enable_followed_topic_desktop_notifications" -> us.copy(enableFollowedTopicDesktopNotifications = raw)
            "enable_followed_topic_wildcard_mentions_notify" -> us.copy(enableFollowedTopicWildcardMentionsNotify = raw)
            else -> us
        }
    }

    private fun applySubscriptionEvent(state: AccountSyncState, event: JSONObject) {
        when (event.optString("op")) {
            "add" -> {
                val arr = event.optJSONArray("subscriptions") ?: return
                for (i in 0 until arr.length()) {
                    val sub = CachedStreamRule.fromJson(arr.getJSONObject(i))
                    state.subscriptions[sub.streamId] = sub
                }
            }
            "remove" -> {
                val arr = event.optJSONArray("subscriptions") ?: return
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    if (obj.has("stream_id")) {
                        state.subscriptions.remove(obj.getInt("stream_id"))
                    }
                }
            }
            "update" -> {
                val streamId = event.optInt("stream_id", -1)
                if (streamId < 0) return
                val existing = state.subscriptions[streamId] ?: return
                val prop = event.optString("property", "")
                val updated = when (prop) {
                    "name" -> existing.copy(name = event.optString("value", existing.name))
                    "is_muted" -> existing.copy(isMuted = event.optBoolean("value", existing.isMuted))
                    "push_notifications" -> existing.copy(
                        pushNotifications = CachedStreamRule.optNullableBoolean(event, "value"),
                    )
                    "desktop_notifications" -> existing.copy(
                        desktopNotifications = CachedStreamRule.optNullableBoolean(event, "value"),
                    )
                    "wildcard_mentions_notify" -> existing.copy(
                        wildcardMentionsNotify = CachedStreamRule.optNullableBoolean(event, "value"),
                    )
                    else -> existing
                }
                state.subscriptions[streamId] = updated
            }
        }
    }

    private fun applyUserTopicEvent(state: AccountSyncState, event: JSONObject) {
        val streamId = event.optInt("stream_id", -1)
        if (streamId < 0) return
        val topicName = event.optString("topic_name", "")
        val policy = event.optInt("visibility_policy", 0)
        val key = AccountSyncState.topicKey(streamId, topicName)
        if (policy == 0) {
            state.userTopics.remove(key)
        } else {
            state.userTopics[key] = policy
        }
    }

    private fun applyMutedUsersEvent(state: AccountSyncState, event: JSONObject) {
        val arr: JSONArray = event.optJSONArray("muted_users") ?: return
        state.mutedUserIds.clear()
        for (i in 0 until arr.length()) {
            val item = arr.opt(i)
            when (item) {
                is Int -> state.mutedUserIds.add(item)
                is Number -> state.mutedUserIds.add(item.toInt())
                is JSONObject -> if (item.has("id")) state.mutedUserIds.add(item.getInt("id"))
                else -> Unit
            }
        }
    }

    private fun applyAlertWordsEvent(state: AccountSyncState, event: JSONObject) {
        val arr = event.optJSONArray("alert_words") ?: return
        state.alertWords.clear()
        for (i in 0 until arr.length()) {
            val w = arr.optString(i, "")
            if (w.isNotEmpty()) state.alertWords.add(w)
        }
    }

    private fun applyRealmEvent(state: AccountSyncState, event: JSONObject) {
        when (event.optString("op")) {
            "update_dict" -> {
                val data = event.optJSONObject("data") ?: return
                if (data.has("name") && !data.isNull("name")) {
                    state.realmName = data.optString("name", state.realmName ?: "")
                }
                if (data.has("push_notifications_enabled")) {
                    state.realmPushNotificationsEnabled = data.optBoolean(
                        "push_notifications_enabled",
                        state.realmPushNotificationsEnabled,
                    )
                }
            }
            "update" -> {
                val prop = event.optString("property", "")
                if (prop == "name") {
                    state.realmName = event.optString("value", state.realmName ?: "")
                } else if (prop == "push_notifications_enabled") {
                    state.realmPushNotificationsEnabled = event.optBoolean(
                        "value",
                        state.realmPushNotificationsEnabled,
                    )
                }
            }
        }
    }
}
