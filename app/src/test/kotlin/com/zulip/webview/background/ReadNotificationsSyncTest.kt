package com.zulip.webview.background

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import androidx.core.app.NotificationCompat
import androidx.test.core.app.ApplicationProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class ReadNotificationsSyncTest {
    private lateinit var context: Context
    private lateinit var renderer: NativeNotificationRenderer
    private lateinit var api: ZulipSessionApiClient
    private val serverUrl = "https://chat.example.com"
    private val selfUserId = 10

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        renderer = NativeNotificationRenderer(context)
        renderer.removeAllNotifications()
        api = ZulipSessionApiClient(context)
    }

    private fun defaultState(): AccountSyncState = AccountSyncState(
        realmUrl = serverUrl,
        userId = selfUserId,
        realmName = "Example Org",
        realmPushNotificationsEnabled = true,
    ).apply {
        subscriptions[7] = CachedStreamRule(
            streamId = 7,
            name = "backend",
            isMuted = false,
            pushNotifications = true,
            desktopNotifications = true,
            wildcardMentionsNotify = true,
        )
    }

    private fun defaultSettings(): BackgroundSyncPrefs.Settings = BackgroundSyncPrefs.Settings(
        enabled = true,
        powerMode = BackgroundSyncPrefs.MODE_ADAPTIVE,
        customIntervalMinutes = 5,
        notifFilterMode = BackgroundSyncPrefs.FILTER_ALL_UNMUTED,
        wifiOnly = false,
        downloadAvatars = false,
    )

    private fun sampleStreamMessage(id: Int, text: String): ZulipMessage = ZulipMessage(
        id = id,
        senderId = 42,
        senderFullName = "Alice",
        avatarUrl = null,
        timestampSeconds = 1_700_000_000L + id,
        type = "stream",
        contentHtml = "<p>$text</p>",
        streamId = 7,
        streamName = "backend",
        topic = "deploy",
        recipientIds = emptyList(),
        flags = setOf("mentioned"),
    )

    private fun messageEventJson(
        eventId: Int,
        messageId: Int,
        text: String,
        timestampSeconds: Long = 1_700_000_000L + messageId,
    ): JSONObject =
        JSONObject().apply {
            put("id", eventId)
            put("type", "message")
            put("flags", JSONArray().put("mentioned"))
            put(
                "message",
                JSONObject().apply {
                    put("id", messageId)
                    put("sender_id", 42)
                    put("sender_full_name", "Alice")
                    put("timestamp", timestampSeconds)
                    put("type", "stream")
                    put("stream_id", 7)
                    put("display_recipient", "backend")
                    put("subject", "deploy")
                    put("content", "<p>$text</p>")
                },
            )
        }

    @Test
    fun partialAndFullReadUpdatesAndCancelsConversationAndSummary() {
        val state = defaultState()
        assertTrue(renderer.showMessageNotification(serverUrl, selfUserId, state, sampleStreamMessage(101, "Первое"), null, false))
        assertTrue(renderer.showMessageNotification(serverUrl, selfUserId, state, sampleStreamMessage(102, "Второе"), null, false))
        assertTrue(renderer.showMessageNotification(serverUrl, selfUserId, state, sampleStreamMessage(103, "Третье"), null, false))

        assertEquals(setOf(101, 102, 103), renderer.getActiveMessageIdsForAccount(serverUrl, selfUserId))

        // Partial read on another device: 101 and 102 read, 103 still unread
        renderer.removeReadNotifications(
            realmUrl = serverUrl,
            userId = selfUserId,
            readMessageIds = setOf(101, 102),
            readAll = false,
        )

        assertEquals(setOf(103), renderer.getActiveMessageIdsForAccount(serverUrl, selfUserId))
        val nm = context.getSystemService(NotificationManager::class.java)!!
        val convTag = NativeNotificationRenderer.conversationKeyForMessage(
            serverUrl,
            selfUserId,
            sampleStreamMessage(103, "Третье"),
        )
        val convNotif = Shadows.shadowOf(nm).allNotifications.firstOrNull {
            val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it)
            style != null
        }
        assertTrue(convNotif != null)
        val updatedStyle = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(convNotif!!)!!
        assertEquals(1, updatedStyle.messages.size)
        assertEquals("Третье", updatedStyle.messages.single().text.toString())

        // Now read 103 on another device -> both conversation and summary notifications disappear
        renderer.removeReadNotifications(
            realmUrl = serverUrl,
            userId = selfUserId,
            readMessageIds = setOf(103),
            readAll = false,
        )
        assertTrue(renderer.getActiveMessageIdsForAccount(serverUrl, selfUserId).isEmpty())
        assertFalse(renderer.hasActiveNotificationsForAccount(serverUrl, selfUserId))
        assertTrue(
            nm.activeNotifications.none {
                it.tag == convTag || it.tag == NativeNotificationRenderer.accountKeyForNotif(serverUrl, selfUserId)
            },
        )
    }

    @Test
    fun processEventsSuppressesMessageReadOrDeletedInSamePollBatch() {
        val state = defaultState()
        val settings = defaultSettings()

        val events = listOf(
            messageEventJson(eventId = 1, messageId = 201, text = "Уже прочитано на ПК"),
            JSONObject().apply {
                put("id", 2)
                put("type", "update_message_flags")
                put("op", "add")
                put("flag", "read")
                put("all", false)
                put("messages", JSONArray().put(201))
            },
            messageEventJson(eventId = 3, messageId = 202, text = "Удалено автором"),
            JSONObject().apply {
                put("id", 4)
                put("type", "delete_message")
                put("message_ids", JSONArray().put(202))
            },
        )

        val (notified, hadActivity) = ZulipPollEngine.processEvents(
            serverUrl = serverUrl,
            selfUserId = selfUserId,
            state = state,
            events = events,
            settings = settings,
            cookieHeader = null,
            api = api,
            renderer = renderer,
        )

        assertEquals(0, notified)
        assertTrue(hadActivity)
        assertTrue(renderer.getActiveMessageIdsForAccount(serverUrl, selfUserId).isEmpty())
    }

    @Test
    fun processEventsRemovesExistingNotificationOnDeleteOrReadAll() {
        val state = defaultState()
        val settings = defaultSettings()

        assertTrue(renderer.showMessageNotification(serverUrl, selfUserId, state, sampleStreamMessage(301, "Старое 1"), null, false))
        assertTrue(
            renderer.showMessageNotification(
                serverUrl,
                selfUserId,
                state,
                sampleStreamMessage(302, "Старое 2").copy(topic = "other-topic"),
                null,
                false,
            ),
        )
        assertEquals(setOf(301, 302), renderer.getActiveMessageIdsForAccount(serverUrl, selfUserId))

        // Delete 301
        ZulipPollEngine.processEvents(
            serverUrl = serverUrl,
            selfUserId = selfUserId,
            state = state,
            events = listOf(
                JSONObject().apply {
                    put("id", 10)
                    put("type", "delete_message")
                    put("message_ids", JSONArray().put(301))
                },
            ),
            settings = settings,
            cookieHeader = null,
            api = api,
            renderer = renderer,
        )
        assertEquals(setOf(302), renderer.getActiveMessageIdsForAccount(serverUrl, selfUserId))

        // Mark all as read on another device
        ZulipPollEngine.processEvents(
            serverUrl = serverUrl,
            selfUserId = selfUserId,
            state = state,
            events = listOf(
                JSONObject().apply {
                    put("id", 11)
                    put("type", "update_message_flags")
                    put("op", "add")
                    put("flag", "read")
                    put("all", true)
                },
            ),
            settings = settings,
            cookieHeader = null,
            api = api,
            renderer = renderer,
        )
        assertTrue(renderer.getActiveMessageIdsForAccount(serverUrl, selfUserId).isEmpty())
    }

    @Test
    fun adaptiveAlarmIntervalStaysFastWhileActiveNotificationsExist() {
        val fastWithNotifs = BackgroundSyncPrefs.computeNextAlarmDelayMinutes(
            powerMode = BackgroundSyncPrefs.MODE_ADAPTIVE,
            customIntervalMinutes = 5,
            isInteractive = false,
            isPowerSaveMode = false,
            consecutiveIdleChecks = 10,
            hasActiveNotifications = true,
        )
        val slowWithoutNotifs = BackgroundSyncPrefs.computeNextAlarmDelayMinutes(
            powerMode = BackgroundSyncPrefs.MODE_ADAPTIVE,
            customIntervalMinutes = 5,
            isInteractive = false,
            isPowerSaveMode = false,
            consecutiveIdleChecks = 10,
            hasActiveNotifications = false,
        )
        assertEquals(5, fastWithNotifs)
        assertEquals(15, slowWithoutNotifs)
    }

    @Test
    fun notificationsUseGroupAlertChildrenAndSilentSummary() {
        val state = defaultState()
        assertTrue(renderer.showMessageNotification(serverUrl, selfUserId, state, sampleStreamMessage(401, "Привет"), null, false))

        val nm = context.getSystemService(NotificationManager::class.java)!!
        val groupKey = NativeNotificationRenderer.accountKeyForNotif(serverUrl, selfUserId)
        val convTag = NativeNotificationRenderer.conversationKeyForMessage(
            serverUrl,
            selfUserId,
            sampleStreamMessage(401, "Привет"),
        )

        val convSbn = nm.activeNotifications.firstOrNull { it.tag == convTag }
        val summarySbn = nm.activeNotifications.firstOrNull { it.tag == groupKey }
        assertTrue(convSbn != null)
        assertTrue(summarySbn != null)

        assertEquals(
            NotificationCompat.GROUP_ALERT_CHILDREN,
            NotificationCompat.getGroupAlertBehavior(convSbn!!.notification),
        )
        assertEquals(
            NotificationCompat.GROUP_ALERT_CHILDREN,
            NotificationCompat.getGroupAlertBehavior(summarySbn!!.notification),
        )
        assertTrue(
            (summarySbn.notification.flags and Notification.FLAG_ONLY_ALERT_ONCE) != 0,
        )
    }

    @Test
    fun processEventsSkipsShowingWhenAppEntersForegroundMidPoll() {
        val state = defaultState()
        val settings = defaultSettings()

        val (notified, _) = ZulipPollEngine.processEvents(
            serverUrl = serverUrl,
            selfUserId = selfUserId,
            state = state,
            events = listOf(messageEventJson(eventId = 20, messageId = 501, text = "Уже открыто")),
            settings = settings,
            cookieHeader = null,
            api = api,
            renderer = renderer,
            shouldSuppressShow = { true },
        )

        assertEquals(0, notified)
        assertEquals(20, state.lastEventId)
        assertEquals(501, state.lastSeenMessageId)
        val nm = context.getSystemService(NotificationManager::class.java)!!
        assertTrue(nm.activeNotifications.isEmpty())
    }

    @Test
    fun processEventsSettleCheckSuppressesMessageReadOnDesktopImmediately() {
        val state = defaultState()
        val settings = defaultSettings()
        val nowSec = System.currentTimeMillis() / 1000L

        val (notified, hadActivity) = ZulipPollEngine.processEvents(
            serverUrl = serverUrl,
            selfUserId = selfUserId,
            state = state,
            events = listOf(
                messageEventJson(
                    eventId = 30,
                    messageId = 601,
                    text = "Прочитано на ПК за 0.5 сек",
                    timestampSeconds = nowSec,
                ),
            ),
            settings = settings,
            cookieHeader = null,
            api = api,
            renderer = renderer,
            queueIdForSettleCheck = "q-1",
            freshMessageSettleDelayMs = 0L,
            fetchFollowUpEvents = {
                EventsResult.Success(
                    listOf(
                        JSONObject().apply {
                            put("id", 31)
                            put("type", "update_message_flags")
                            put("op", "add")
                            put("flag", "read")
                            put("all", false)
                            put("messages", JSONArray().put(601))
                        },
                    ),
                )
            },
        )

        assertEquals(0, notified)
        assertTrue(hadActivity)
        assertEquals(31, state.lastEventId)
        assertEquals(601, state.lastSeenMessageId)
        val nm = context.getSystemService(NotificationManager::class.java)!!
        assertTrue(nm.activeNotifications.isEmpty())
    }
}
