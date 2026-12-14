package com.zulip.webview.background

object ZulipNotificationFilter {
    private const val VISIBILITY_MUTED = 1
    private const val VISIBILITY_UNMUTED = 2
    private const val VISIBILITY_FOLLOWED = 3

    fun shouldNotify(
        message: ZulipMessage,
        state: AccountSyncState,
        filterMode: String,
    ): Boolean {
        if (message.senderId == state.userId) return false
        if ("read" in message.flags) return false
        if (message.senderId in state.mutedUserIds) return false

        val isDm = message.type == "private"
        val isMentioned = "mentioned" in message.flags
        val isWildcard = "stream_wildcard_mentioned" in message.flags ||
            "topic_wildcard_mentioned" in message.flags
        val hasAlertWord = "has_alert_word" in message.flags

        val streamId = message.streamId
        val topic = message.topic ?: ""
        val sub = if (streamId != null) state.subscriptions[streamId] else null
        val topicPolicy = if (streamId != null) state.topicVisibilityPolicy(streamId, topic) else 0
        val isTopicMuted = topicPolicy == VISIBILITY_MUTED
        val isTopicFollowed = topicPolicy == VISIBILITY_FOLLOWED
        val isStreamMuted = sub?.isMuted == true

        return when (filterMode) {
            BackgroundSyncPrefs.FILTER_ALL_UNMUTED -> {
                if (isDm || isMentioned || hasAlertWord || isTopicFollowed) return true
                if (isTopicMuted) return false
                if (isStreamMuted && topicPolicy != VISIBILITY_UNMUTED) return false
                true
            }

            BackgroundSyncPrefs.FILTER_MENTIONS_AND_DMS -> {
                if (isDm || isMentioned || hasAlertWord) return true
                if (isTopicFollowed) return true
                isWildcard && !isTopicMuted && !(isStreamMuted && topicPolicy != VISIBILITY_UNMUTED)
            }

            else -> shouldNotifyServerAuto(
                isDm = isDm,
                isMentioned = isMentioned,
                isWildcard = isWildcard,
                hasAlertWord = hasAlertWord,
                isTopicMuted = isTopicMuted,
                isTopicFollowed = isTopicFollowed,
                topicPolicy = topicPolicy,
                isStreamMuted = isStreamMuted,
                sub = sub,
                state = state,
            )
        }
    }

    private fun shouldNotifyServerAuto(
        isDm: Boolean,
        isMentioned: Boolean,
        isWildcard: Boolean,
        hasAlertWord: Boolean,
        isTopicMuted: Boolean,
        isTopicFollowed: Boolean,
        topicPolicy: Int,
        isStreamMuted: Boolean,
        sub: CachedStreamRule?,
        state: AccountSyncState,
    ): Boolean {
        val us = state.userSettings
        val usePushSettings = state.realmPushNotificationsEnabled

        val dmMentionEnabled = if (usePushSettings) {
            us.enableOfflinePushNotifications
        } else {
            us.enableDesktopNotifications
        }

        if ((isDm || isMentioned || hasAlertWord) && dmMentionEnabled) return true

        if (isWildcard && dmMentionEnabled && !isTopicMuted) {
            if (isTopicFollowed) {
                if (us.enableFollowedTopicWildcardMentionsNotify) return true
            } else {
                val allowed = userAllowsInStreamTopic(
                    streamIsMuted = isStreamMuted,
                    visibilityPolicy = topicPolicy,
                    streamSpecificSetting = sub?.wildcardMentionsNotify,
                    globalSetting = us.wildcardMentionsNotify,
                    channelSpecificOverridesMute = true,
                )
                if (allowed) return true
            }
        }

        if (isTopicFollowed) {
            val followedEnabled = if (usePushSettings) {
                us.enableFollowedTopicPushNotifications
            } else {
                us.enableFollowedTopicDesktopNotifications
            }
            if (followedEnabled) return true
        }

        val streamSpecific = if (usePushSettings) {
            sub?.pushNotifications
        } else {
            sub?.desktopNotifications ?: sub?.pushNotifications
        }
        val streamGlobal = if (usePushSettings) {
            us.enableStreamPushNotifications
        } else {
            us.enableStreamDesktopNotifications
        }

        return userAllowsInStreamTopic(
            streamIsMuted = isStreamMuted,
            visibilityPolicy = topicPolicy,
            streamSpecificSetting = streamSpecific,
            globalSetting = streamGlobal,
            channelSpecificOverridesMute = false,
        )
    }

    fun userAllowsInStreamTopic(
        streamIsMuted: Boolean,
        visibilityPolicy: Int,
        streamSpecificSetting: Boolean?,
        globalSetting: Boolean,
        channelSpecificOverridesMute: Boolean,
    ): Boolean {
        if (visibilityPolicy == VISIBILITY_MUTED) return false
        if (streamIsMuted && visibilityPolicy != VISIBILITY_UNMUTED && visibilityPolicy != VISIBILITY_FOLLOWED) {
            if (channelSpecificOverridesMute && streamSpecificSetting != null) {
                return streamSpecificSetting
            }
            return false
        }
        if (streamSpecificSetting != null) return streamSpecificSetting
        return globalSetting
    }

    fun htmlToPlaintext(html: String): String {
        if (html.isEmpty()) return ""
        var text = html
            .replace(Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""</(p|div|li|blockquote|pre|h[1-6])>""", RegexOption.IGNORE_CASE), "\n")
            .replace(Regex("""<li\b[^>]*>""", RegexOption.IGNORE_CASE), "• ")
            .replace(Regex("""<[^>]+>"""), "")

        text = decodeHtmlEntities(text)
        return text
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
            .trim()
    }

    private fun decodeHtmlEntities(input: String): String {
        val basic = input
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")

        return Regex("""&#(x?[0-9a-fA-F]+);""").replace(basic) { match ->
            val raw = match.groupValues[1]
            val codePoint = if (raw.startsWith("x", ignoreCase = true)) {
                raw.substring(1).toIntOrNull(16)
            } else {
                raw.toIntOrNull(10)
            }
            if (codePoint != null && Character.isValidCodePoint(codePoint)) {
                String(Character.toChars(codePoint))
            } else {
                match.value
            }
        }
    }
}
