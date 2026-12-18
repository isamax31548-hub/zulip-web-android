package com.zulip.webview.background

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import com.zulip.webview.updater.AppUpdater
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
    private const val ACTIVE_RECONCILE_INTERVAL_MS = 3L * 60L * 1000L
    private const val FRESH_MESSAGE_MAX_AGE_SEC = 15L
    private const val FRESH_MESSAGE_SETTLE_DELAY_MS = 1_500L

    @Volatile
    private var lastActiveReconcileEpochMs: Long = 0L

    fun reconcileActiveNotifications(context: Context): Int {
        val appContext = context.applicationContext
        val session = BackgroundSyncPrefs.getSession(appContext)
        val serverUrl = session.serverUrl
        val userId = session.userId
        if (serverUrl.isNullOrBlank() || userId <= 0) return 0

        val fastCheckRenderer = NativeNotificationRenderer(appContext)
        if (!fastCheckRenderer.hasActiveNotificationsForAccount(serverUrl, userId)) {
            return 0
        }

        return lock.withLock {
            val settings = BackgroundSyncPrefs.getSettings(appContext)
            if (checkNetwork(appContext, settings.wifiOnly) != null) return@withLock 0

            val api = ZulipSessionApiClient(appContext)
            val cookie = api.getWebViewCookieHeader(serverUrl)
            if (!ZulipSessionApiClient.hasSessionCookie(cookie)) return@withLock 0

            val renderer = NativeNotificationRenderer(appContext)
            reconcileActiveWithApi(serverUrl, userId, api, renderer)
        }
    }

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
        var freshlyRegistered = false
        if (queueId == null) {
            when (val reg = api.registerQueue(BackgroundSyncPrefs.getSession(appContext))) {
                is RegisterResult.Success -> {
                    applySnapshot(state, reg)
                    queueId = reg.queueId
                    freshlyRegistered = true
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

        if (freshlyRegistered) {
            reconcileActiveWithApi(serverUrl, selfUserId, api, renderer)
        }

        var totalNotified = 0
        var anyActivity = false
        var summary = "ok"
        val shouldSuppressShow: () -> Boolean = {
            !force && BackgroundSyncPrefs.getStatus(appContext).isAppInForeground
        }
        val hadActiveBeforePoll = !freshlyRegistered &&
            renderer.hasActiveNotificationsForAccount(serverUrl, selfUserId)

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
                    shouldSuppressShow = shouldSuppressShow,
                    queueIdForSettleCheck = queueId,
                    freshMessageSettleDelayMs = if (force) 0L else FRESH_MESSAGE_SETTLE_DELAY_MS,
                    fetchFollowUpEvents = { qId -> api.getEvents(serverUrl, qId, state.lastEventId) },
                )
                totalNotified = outcome.first
                anyActivity = outcome.second
                summary = if (totalNotified > 0) "notified:$totalNotified" else "ok"

                val now = System.currentTimeMillis()
                if (hadActiveBeforePoll &&
                    totalNotified == 0 &&
                    now - lastActiveReconcileEpochMs >= ACTIVE_RECONCILE_INTERVAL_MS &&
                    renderer.hasActiveNotificationsForAccount(serverUrl, selfUserId)
                ) {
                    if (reconcileActiveWithApi(serverUrl, selfUserId, api, renderer) > 0) {
                        anyActivity = true
                    }
                }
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
                            shouldSuppressShow = shouldSuppressShow,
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
            AppUpdater.maybeRunBackgroundCheck(appContext)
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

    private fun reconcileActiveWithApi(
        serverUrl: String,
        selfUserId: Int,
        api: ZulipSessionApiClient,
        renderer: NativeNotificationRenderer,
    ): Int {
        val activeIds = renderer.getActiveMessageIdsForAccount(serverUrl, selfUserId)
        if (activeIds.isEmpty()) return 0
        val readOrDeleted = api.findReadOrDeletedMessageIds(serverUrl, activeIds) ?: return 0
        lastActiveReconcileEpochMs = System.currentTimeMillis()
        if (readOrDeleted.isNotEmpty()) {
            renderer.removeReadNotifications(
                realmUrl = serverUrl,
                userId = selfUserId,
                readMessageIds = readOrDeleted,
                readAll = false,
            )
        }
        return readOrDeleted.size
    }

    internal fun processEvents(
        serverUrl: String,
        selfUserId: Int,
        state: AccountSyncState,
        events: List<JSONObject>,
        settings: BackgroundSyncPrefs.Settings,
        cookieHeader: String?,
        api: ZulipSessionApiClient,
        renderer: NativeNotificationRenderer,
        shouldSuppressShow: () -> Boolean = { false },
        queueIdForSettleCheck: String? = null,
        freshMessageSettleDelayMs: Long = 0L,
        fetchFollowUpEvents: ((String) -> EventsResult)? = null,
    ): Pair<Int, Boolean> {
        var notified = 0
        var activity = false
        val readIdsToCancel = LinkedHashSet<Int>()
        val pendingMessages = LinkedHashMap<Int, ZulipMessage>()
        var readAll = false

        fun consumeBatch(batch: List<JSONObject>) {
            for (event in batch) {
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
                        if ("read" !in msg.flags) {
                            pendingMessages[msg.id] = msg
                        }
                    }

                    "update_message_flags" -> {
                        val op = event.optString("op")
                        val flag = event.optString("flag")
                        if (op == "add" && flag == "read") {
                            if (event.optBoolean("all", false)) {
                                readAll = true
                                pendingMessages.clear()
                                readIdsToCancel.clear()
                                activity = true
                            } else {
                                val arr = event.optJSONArray("messages")
                                if (arr != null) {
                                    for (i in 0 until arr.length()) {
                                        val id = arr.optInt(i, -1)
                                        if (id > 0) {
                                            pendingMessages.remove(id)
                                            readIdsToCancel.add(id)
                                        }
                                    }
                                    if (arr.length() > 0) activity = true
                                }
                            }
                        } else if (op == "remove" && flag == "read" && !readAll) {
                            val arr = event.optJSONArray("messages")
                            if (arr != null) {
                                for (i in 0 until arr.length()) {
                                    val id = arr.optInt(i, -1)
                                    if (id > 0) {
                                        readIdsToCancel.remove(id)
                                    }
                                }
                            }
                        }
                    }

                    "delete_message" -> {
                        val idsArr = event.optJSONArray("message_ids")
                        if (idsArr != null) {
                            for (i in 0 until idsArr.length()) {
                                val id = idsArr.optInt(i, -1)
                                if (id > 0) {
                                    pendingMessages.remove(id)
                                    readIdsToCancel.add(id)
                                    activity = true
                                }
                            }
                        }
                        val singleId = event.optInt("message_id", -1)
                        if (singleId > 0) {
                            pendingMessages.remove(singleId)
                            readIdsToCancel.add(singleId)
                            activity = true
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
        }

        consumeBatch(events)

        if (queueIdForSettleCheck != null && fetchFollowUpEvents != null && !shouldSuppressShow()) {
            val nowSec = System.currentTimeMillis() / 1000L
            val hasFreshNotifiable = pendingMessages.values.any { msg ->
                val ageSec = nowSec - msg.timestampSeconds
                ageSec in -30L..FRESH_MESSAGE_MAX_AGE_SEC &&
                    ZulipNotificationFilter.shouldNotify(msg, state, settings.notifFilterMode)
            }
            if (hasFreshNotifiable) {
                if (freshMessageSettleDelayMs > 0L) {
                    try {
                        Thread.sleep(freshMessageSettleDelayMs)
                    } catch (_: InterruptedException) {
                    }
                }
                if (!shouldSuppressShow()) {
                    val followUp = fetchFollowUpEvents(queueIdForSettleCheck)
                    if (followUp is EventsResult.Success && followUp.events.isNotEmpty()) {
                        consumeBatch(followUp.events)
                    }
                }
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

        for (msg in pendingMessages.values) {
            if (shouldSuppressShow()) break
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

    private fun recoverMissedAfterQueueExpiry(
        serverUrl: String,
        selfUserId: Int,
        state: AccountSyncState,
        settings: BackgroundSyncPrefs.Settings,
        cookieHeader: String?,
        api: ZulipSessionApiClient,
        renderer: NativeNotificationRenderer,
        shouldSuppressShow: () -> Boolean = { false },
    ): Pair<Int, Boolean> {
        var activity = false
        if (reconcileActiveWithApi(serverUrl, selfUserId, api, renderer) > 0) {
            activity = true
        }

        val lastSeen = state.lastSeenMessageId ?: return 0 to activity
        val res = api.fetchUnreadMessagesAfter(serverUrl, lastSeen + 1, selfUserId)
        if (res !is MessagesResult.Success) return 0 to activity

        var notified = 0
        for (msg in res.messages) {
            if (msg.id <= lastSeen) continue
            if (msg.id > (state.lastSeenMessageId ?: 0)) {
                state.lastSeenMessageId = msg.id
            }
            if (shouldSuppressShow()) continue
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
