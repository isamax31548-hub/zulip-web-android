package com.zulip.webview.background

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ZulipNotificationFilterTest {
    private fun baseState(realmPushEnabled: Boolean = false): AccountSyncState {
        return AccountSyncState(
            realmUrl = "https://chat.example.com",
            userId = 10,
            realmName = "Example",
            realmPushNotificationsEnabled = realmPushEnabled,
            userSettings = CachedUserNotifSettings(
                enableOfflinePushNotifications = false,
                enableDesktopNotifications = true,
                enableStreamPushNotifications = false,
                enableStreamDesktopNotifications = false,
                wildcardMentionsNotify = true,
                enableFollowedTopicPushNotifications = false,
                enableFollowedTopicDesktopNotifications = true,
                enableFollowedTopicWildcardMentionsNotify = true,
            ),
        )
    }

    @Test
    fun desktopFallbackAndMuteRulesWorkCorrectly() {
        val state = baseState(realmPushEnabled = false)
        state.subscriptions[5] = CachedStreamRule(
            streamId = 5,
            name = "dev",
            isMuted = false,
            pushNotifications = false,
            desktopNotifications = true,
            wildcardMentionsNotify = null,
        )
        state.userTopics[AccountSyncState.topicKey(5, "noisy")] = 1 // MUTED

        val normalStream = ZulipMessage(
            id = 1, senderId = 20, senderFullName = "Alice", avatarUrl = null,
            timestampSeconds = 1700000000L, type = "stream", contentHtml = "<p>Hi</p>",
            streamId = 5, streamName = "dev", topic = "general",
            recipientIds = emptyList(), flags = emptySet(),
        )
        assertTrue(ZulipNotificationFilter.shouldNotify(normalStream, state, BackgroundSyncPrefs.FILTER_SERVER_AUTO))

        val mutedTopic = normalStream.copy(id = 2, topic = "Noisy")
        assertFalse(ZulipNotificationFilter.shouldNotify(mutedTopic, state, BackgroundSyncPrefs.FILTER_SERVER_AUTO))

        val directMentionInMutedTopic = mutedTopic.copy(id = 3, flags = setOf("mentioned"))
        assertTrue(ZulipNotificationFilter.shouldNotify(directMentionInMutedTopic, state, BackgroundSyncPrefs.FILTER_SERVER_AUTO))
    }

    @Test
    fun adaptiveScheduleAndHtmlPlaintextWork() {
        assertNull(
            BackgroundSyncPrefs.computeNextAlarmDelayMinutes(
                BackgroundSyncPrefs.MODE_ULTRA_SAVER, 5, isInteractive = true, isPowerSaveMode = false, consecutiveIdleChecks = 0,
            )
        )
        assertEquals(
            3,
            BackgroundSyncPrefs.computeNextAlarmDelayMinutes(
                BackgroundSyncPrefs.MODE_ADAPTIVE, 5, isInteractive = true, isPowerSaveMode = false, consecutiveIdleChecks = 0,
            )
        )
        assertEquals(
            15,
            BackgroundSyncPrefs.computeNextAlarmDelayMinutes(
                BackgroundSyncPrefs.MODE_ADAPTIVE, 5, isInteractive = false, isPowerSaveMode = false, consecutiveIdleChecks = 9,
            )
        )
        assertEquals("Line 1\nLine 2", ZulipNotificationFilter.htmlToPlaintext("<p>Line 1<br>Line 2</p>"))
    }
}
