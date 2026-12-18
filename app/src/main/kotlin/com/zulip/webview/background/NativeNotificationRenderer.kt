package com.zulip.webview.background

import android.Manifest
import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.net.toUri
import com.zulip.webview.MainActivity
import com.zulip.webview.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class NativeNotificationRenderer(private val context: Context) {
    private enum class PartialUpdateOutcome {
        UPDATED,
        CANCELLED,
        FAILED,
    }

    companion object {
        const val CHANNEL_ID = "messages-4"
        const val NOTIFICATION_ID = 0x00C0FFEE
        const val EXTRA_ACCOUNT_KEY = "zulipAccountKey"
        const val EXTRA_LAST_MESSAGE_ID = "lastZulipMessageId"
        const val EXTRA_MESSAGE_IDS = "zulipMessageIds"
        const val EXTRA_ZULIP_MESSAGE_ID = "zulipMessageId"
        const val EXTRA_NARROW_HASH = "zulipNarrowHash"
        const val ZULIP_BRAND_COLOR = 0xFF6492FE.toInt()
        val VIBRATION_PATTERN = longArrayOf(0, 125, 100, 450)
        private const val AVATAR_TTL_MS = 24L * 60L * 60L * 1000L
        private const val ACTIVE_REGISTRY_FILE = "zulip_active_notifications.json"
        private const val RECENT_POST_GRACE_MS = 5_000L
        private val registryLock = ReentrantLock()
        private val recentlyPostedAtMs = ConcurrentHashMap<String, Long>()

        fun accountKeyForNotif(realmUrl: String, userId: Int): String = "$realmUrl|$userId"

        fun isConversationTagForAccount(tag: String?, groupKey: String): Boolean {
            if (tag.isNullOrEmpty() || tag == groupKey) return false
            return tag.startsWith("$groupKey|")
        }

        fun conversationKeyForMessage(
            realmUrl: String,
            userId: Int,
            message: ZulipMessage,
        ): String {
            val groupKey = accountKeyForNotif(realmUrl, userId)
            val conv = if (message.type == "stream" && message.streamId != null) {
                val canonicalTopic = (message.topic ?: "").lowercase(Locale.ROOT)
                "stream:${message.streamId}:$canonicalTopic"
            } else {
                val sortedRecipients = (message.recipientIds + userId).toSortedSet().joinToString(",")
                "dm:$sortedRecipients"
            }
            return "$groupKey|$conv"
        }

        fun buildDeepLinkUri(narrowHash: String): Uri {
            return Uri.Builder()
                .scheme("zulipweb")
                .authority("narrow")
                .appendQueryParameter("hash", narrowHash)
                .build()
        }

        internal fun parseMessageIdsCsv(raw: String?): List<Int> {
            if (raw.isNullOrBlank()) return emptyList()
            return raw.split(',').mapNotNull { it.trim().toIntOrNull() }
        }
    }

    private fun registryFile(): File =
        File(context.applicationContext.noBackupFilesDir, ACTIVE_REGISTRY_FILE)

    private fun loadRegistryLocked(): MutableMap<String, List<Int>> {
        val file = registryFile()
        if (!file.exists() || !file.isFile) return LinkedHashMap()
        return try {
            val text = file.readText(Charsets.UTF_8)
            if (text.isBlank()) return LinkedHashMap()
            val obj = JSONObject(text)
            val map = LinkedHashMap<String, List<Int>>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val tag = keys.next()
                val arr = obj.optJSONArray(tag) ?: continue
                val ids = ArrayList<Int>(arr.length())
                for (i in 0 until arr.length()) {
                    val id = arr.optInt(i, -1)
                    if (id > 0) ids.add(id)
                }
                if (ids.isNotEmpty()) {
                    map[tag] = ids
                }
            }
            map
        } catch (_: Exception) {
            LinkedHashMap()
        }
    }

    private fun saveRegistryLocked(map: Map<String, List<Int>>) {
        val file = registryFile()
        try {
            if (map.isEmpty()) {
                file.delete()
                return
            }
            file.parentFile?.mkdirs()
            val obj = JSONObject()
            for ((tag, ids) in map) {
                if (ids.isNotEmpty()) {
                    val arr = JSONArray()
                    ids.forEach { arr.put(it) }
                    obj.put(tag, arr)
                }
            }
            val tmp = File(file.parentFile, "${file.name}.tmp")
            tmp.writeText(obj.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) {
                file.writeText(obj.toString(), Charsets.UTF_8)
                tmp.delete()
            }
        } catch (_: Exception) {
        }
    }

    private fun recordConversationIds(conversationKey: String, messageIds: List<Int>) {
        registryLock.withLock {
            val map = loadRegistryLocked()
            if (messageIds.isEmpty()) {
                map.remove(conversationKey)
                recentlyPostedAtMs.remove(conversationKey)
            } else {
                map[conversationKey] = messageIds.distinct()
                recentlyPostedAtMs[conversationKey] = System.currentTimeMillis()
            }
            saveRegistryLocked(map)
        }
    }

    private fun isMatchingAccountConversationSbn(
        sbn: StatusBarNotification,
        groupKey: String,
    ): Boolean {
        if (sbn.id != NOTIFICATION_ID) return false
        val tag = sbn.tag ?: return false
        if (tag == groupKey) return false
        if (isConversationTagForAccount(tag, groupKey)) return true
        val extrasAccount = sbn.notification.extras?.getString(EXTRA_ACCOUNT_KEY)
        if (extrasAccount == groupKey) return true
        return sbn.notification.group == groupKey
    }

    private fun extractMessageIdsFromSbn(
        sbn: StatusBarNotification,
        registryFallback: List<Int>?,
    ): List<Int> {
        val style = try {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(sbn.notification)
        } catch (_: Throwable) {
            null
        }
        val fromStyle = style?.messages
            ?.mapNotNull { it.extras.getString(EXTRA_ZULIP_MESSAGE_ID)?.toIntOrNull() }
            .orEmpty()
        if (fromStyle.isNotEmpty()) return fromStyle.distinct()

        val fromCsv = parseMessageIdsCsv(sbn.notification.extras?.getString(EXTRA_MESSAGE_IDS))
        if (fromCsv.isNotEmpty()) return fromCsv.distinct()

        val lastId = sbn.notification.extras?.getString(EXTRA_LAST_MESSAGE_ID)?.toIntOrNull()
        if (lastId != null) {
            return if (!registryFallback.isNullOrEmpty()) {
                (registryFallback + lastId).distinct()
            } else {
                listOf(lastId)
            }
        }
        return registryFallback.orEmpty()
    }

    fun hasNotificationPermission(): Boolean {
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            return ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS,
            ) == PackageManager.PERMISSION_GRANTED
        }
        return true
    }

    fun ensureChannel() {
        val manager = NotificationManagerCompat.from(context)
        if (manager.getNotificationChannelCompat(CHANNEL_ID) != null) return

        val soundUri = "android.resource://${context.packageName}/raw/chime3".toUri()
        val channel = NotificationChannelCompat.Builder(CHANNEL_ID, NotificationManagerCompat.IMPORTANCE_HIGH)
            .setName("Сообщения")
            .setLightsEnabled(true)
            .setSound(
                soundUri,
                AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).build(),
            )
            .setVibrationPattern(VIBRATION_PATTERN)
            .build()
        manager.createNotificationChannel(channel)
    }

    fun getActiveMessageIdsForAccount(realmUrl: String, userId: Int): Set<Int> {
        val groupKey = accountKeyForNotif(realmUrl, userId)
        val manager = NotificationManagerCompat.from(context)
        val activeList = try {
            manager.activeNotifications
        } catch (_: Throwable) {
            null
        }

        return registryLock.withLock {
            val registry = loadRegistryLocked()
            if (activeList == null) {
                return@withLock registry.entries
                    .filter { isConversationTagForAccount(it.key, groupKey) }
                    .flatMap { it.value }
                    .toSet()
            }

            val seenTags = HashSet<String>()
            val ids = LinkedHashSet<Int>()
            var registryChanged = false

            for (sbn in activeList) {
                if (!isMatchingAccountConversationSbn(sbn, groupKey)) continue
                val tag = sbn.tag ?: continue
                seenTags.add(tag)
                val extracted = extractMessageIdsFromSbn(sbn, registry[tag])
                ids.addAll(extracted)
                if (extracted.isNotEmpty() && registry[tag] != extracted) {
                    registry[tag] = extracted
                    registryChanged = true
                }
            }

            val now = System.currentTimeMillis()
            val missingTags = registry.keys.filter {
                isConversationTagForAccount(it, groupKey) && it !in seenTags
            }
            for (tag in missingTags) {
                val postedAt = recentlyPostedAtMs[tag] ?: 0L
                if (now - postedAt < RECENT_POST_GRACE_MS) {
                    ids.addAll(registry[tag].orEmpty())
                } else {
                    registry.remove(tag)
                    recentlyPostedAtMs.remove(tag)
                    registryChanged = true
                }
            }
            if (registryChanged) {
                saveRegistryLocked(registry)
            }
            if (ids.isEmpty() && activeList.any { it.id == NOTIFICATION_ID && it.tag == groupKey }) {
                try {
                    manager.cancel(groupKey, NOTIFICATION_ID)
                } catch (_: Throwable) {
                }
            }
            ids
        }
    }

    fun hasActiveNotificationsForAccount(realmUrl: String, userId: Int): Boolean =
        getActiveMessageIdsForAccount(realmUrl, userId).isNotEmpty()

    fun getActiveLastMessageIdsForAccount(realmUrl: String, userId: Int): Map<String, Int> {
        val groupKey = accountKeyForNotif(realmUrl, userId)
        val manager = NotificationManagerCompat.from(context)
        val result = mutableMapOf<String, Int>()
        val active = try {
            manager.activeNotifications
        } catch (_: Throwable) {
            null
        }
        val registrySnapshot = registryLock.withLock { loadRegistryLocked() }
        if (active != null) {
            for (sbn in active) {
                if (!isMatchingAccountConversationSbn(sbn, groupKey)) continue
                val tag = sbn.tag ?: continue
                val ids = extractMessageIdsFromSbn(sbn, registrySnapshot[tag])
                val lastId = ids.lastOrNull() ?: continue
                result[tag] = lastId
            }
        } else {
            for ((tag, ids) in registrySnapshot) {
                if (!isConversationTagForAccount(tag, groupKey)) continue
                val lastId = ids.lastOrNull() ?: continue
                result[tag] = lastId
            }
        }
        return result
    }

    private fun buildSummaryPendingIntent(groupKey: String): PendingIntent {
        return PendingIntent.getActivity(
            context,
            groupKey.hashCode(),
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun buildConversationPendingIntent(
        conversationKey: String,
        narrowHash: String,
    ): PendingIntent {
        val intentUri = buildDeepLinkUri(narrowHash)
        return PendingIntent.getActivity(
            context,
            conversationKey.hashCode(),
            Intent(Intent.ACTION_VIEW, intentUri, context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                putExtra(EXTRA_NARROW_HASH, narrowHash)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    @SuppressLint("MissingPermission")
    fun showMessageNotification(
        serverUrl: String,
        selfUserId: Int,
        state: AccountSyncState,
        message: ZulipMessage,
        cookieHeader: String?,
        downloadAvatars: Boolean,
    ): Boolean {
        if (!hasNotificationPermission()) return false
        ensureChannel()

        val manager = NotificationManagerCompat.from(context)
        val groupKey = accountKeyForNotif(serverUrl, selfUserId)
        val conversationKey = conversationKeyForMessage(serverUrl, selfUserId, message)

        val existingSbn = try {
            manager.activeNotifications.firstOrNull {
                it.id == NOTIFICATION_ID && it.tag == conversationKey
            }
        } catch (_: Throwable) {
            null
        }
        val existingStyle = existingSbn?.let {
            try {
                NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification)
            } catch (_: Throwable) {
                null
            }
        }

        if (existingStyle != null) {
            val alreadyShown = existingStyle.messages.any {
                it.extras.getString(EXTRA_ZULIP_MESSAGE_ID)?.toIntOrNull() == message.id
            }
            if (alreadyShown) return false
        }

        val firstMessageId = existingStyle?.messages?.firstOrNull()
            ?.extras?.getString(EXTRA_ZULIP_MESSAGE_ID)?.toIntOrNull()
            ?: message.id

        val selfPerson = Person.Builder()
            .setKey("$serverUrl|$selfUserId")
            .setName("Вы")
            .build()

        val isGroupConversation = if (message.type == "stream") {
            true
        } else {
            (message.recipientIds + selfUserId).toSet().size > 2
        }

        val title = if (message.type == "stream") {
            val channelName = message.streamName
                ?: message.streamId?.let { state.subscriptions[it]?.name }
                ?: "канал"
            val topicDisplay = if (message.topic.isNullOrEmpty()) "(без темы)" else message.topic
            "#$channelName > $topicDisplay"
        } else {
            val distinctCount = (message.recipientIds + selfUserId).toSet().size
            if (distinctCount > 2) {
                "${message.senderFullName} + ${distinctCount - 2}"
            } else {
                message.senderFullName
            }
        }

        val style = NotificationCompat.MessagingStyle(selfPerson)
            .setConversationTitle(title)
            .setGroupConversation(isGroupConversation)

        existingStyle?.messages?.forEach { oldMsg ->
            style.addMessage(oldMsg)
        }

        val avatarBytes = if (downloadAvatars && !isPowerSaveMode()) {
            fetchAvatarCached(serverUrl, message.avatarUrl, cookieHeader)
        } else {
            null
        }
        val senderPerson = Person.Builder().apply {
            setKey("$serverUrl|${message.senderId}")
            setName(message.senderFullName.ifEmpty { "Zulip" })
            if (avatarBytes != null) {
                setIcon(IconCompat.createWithData(avatarBytes, 0, avatarBytes.size))
            }
        }.build()

        val plainText = ZulipNotificationFilter.htmlToPlaintext(message.contentHtml)
            .ifEmpty { "Новое сообщение" }
        val messageNarrowHash = ZulipWebUrlCodec.buildNarrowHash(message, selfUserId)

        val newStyleMsg = NotificationCompat.MessagingStyle.Message(
            plainText,
            message.timestampSeconds * 1000L,
            senderPerson,
        ).apply {
            extras.putString(EXTRA_ZULIP_MESSAGE_ID, message.id.toString())
            extras.putString(EXTRA_NARROW_HASH, messageNarrowHash)
        }
        style.addMessage(newStyleMsg)

        val allMessageIds = style.messages
            .mapNotNull { it.extras.getString(EXTRA_ZULIP_MESSAGE_ID)?.toIntOrNull() }
            .ifEmpty { listOf(message.id) }
            .distinct()

        val anchorMsg = message.copy(id = firstMessageId)
        val narrowHash = existingStyle?.messages?.firstOrNull()
            ?.extras?.getString(EXTRA_NARROW_HASH)
            ?.takeIf { it.isNotBlank() }
            ?: ZulipWebUrlCodec.buildNarrowHash(anchorMsg, selfUserId)
        val contentIntent = buildConversationPendingIntent(conversationKey, narrowHash)

        val extras = Bundle().apply {
            putString(EXTRA_ACCOUNT_KEY, groupKey)
            putString(EXTRA_LAST_MESSAGE_ID, message.id.toString())
            putString(EXTRA_MESSAGE_IDS, allMessageIds.joinToString(","))
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setAutoCancel(true)
            .setColor(ZULIP_BRAND_COLOR)
            .setSmallIcon(R.drawable.zulip_notification)
            .setGroup(groupKey)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setStyle(style)
            .setNumber(style.messages.size)
            .addExtras(extras)
            .setContentIntent(contentIntent)
            .build()

        return try {
            manager.notify(conversationKey, NOTIFICATION_ID, notification)
            recordConversationIds(conversationKey, allMessageIds)

            val realmDisplay = state.realmName ?: serverUrl
            val summaryNotification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setColor(ZULIP_BRAND_COLOR)
                .setSmallIcon(R.drawable.zulip_notification)
                .setGroup(groupKey)
                .setGroupSummary(true)
                .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
                .setStyle(NotificationCompat.InboxStyle().setSummaryText(realmDisplay))
                .setContentIntent(buildSummaryPendingIntent(groupKey))
                .addExtras(Bundle().apply { putString(EXTRA_ACCOUNT_KEY, groupKey) })
                .build()

            manager.notify(groupKey, NOTIFICATION_ID, summaryNotification)
            true
        } catch (_: Throwable) {
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun removeReadNotifications(
        realmUrl: String,
        userId: Int,
        readMessageIds: Set<Int>,
        readAll: Boolean,
    ) {
        if (!readAll && readMessageIds.isEmpty()) return
        val groupKey = accountKeyForNotif(realmUrl, userId)
        val manager = NotificationManagerCompat.from(context)

        val activeList = try {
            manager.activeNotifications
        } catch (_: Throwable) {
            null
        }

        registryLock.withLock {
            val registry = loadRegistryLocked()
            var registryChanged = false
            var haveRemaining = false
            val handledTags = HashSet<String>()

            if (activeList != null) {
                for (sbn in activeList) {
                    if (!isMatchingAccountConversationSbn(sbn, groupKey)) continue
                    val tag = sbn.tag ?: continue
                    handledTags.add(tag)

                    if (readAll) {
                        try {
                            manager.cancel(tag, sbn.id)
                        } catch (_: Throwable) {
                        }
                        recentlyPostedAtMs.remove(tag)
                        if (registry.remove(tag) != null) registryChanged = true
                        continue
                    }

                    val currentIds = extractMessageIdsFromSbn(sbn, registry[tag])
                    if (currentIds.isEmpty()) {
                        haveRemaining = true
                        continue
                    }

                    val remainingIds = currentIds.filterNot { it in readMessageIds }
                    if (remainingIds.isEmpty()) {
                        try {
                            manager.cancel(tag, sbn.id)
                        } catch (_: Throwable) {
                        }
                        recentlyPostedAtMs.remove(tag)
                        if (registry.remove(tag) != null) registryChanged = true
                        continue
                    }

                    if (remainingIds.size < currentIds.size) {
                        when (
                            updatePartiallyReadNotification(
                                manager = manager,
                                groupKey = groupKey,
                                tag = tag,
                                sbn = sbn,
                                readMessageIds = readMessageIds,
                                remainingIds = remainingIds,
                            )
                        ) {
                            PartialUpdateOutcome.UPDATED -> {
                                registry[tag] = remainingIds
                                registryChanged = true
                                haveRemaining = true
                            }
                            PartialUpdateOutcome.CANCELLED -> {
                                recentlyPostedAtMs.remove(tag)
                                if (registry.remove(tag) != null) registryChanged = true
                            }
                            PartialUpdateOutcome.FAILED -> {
                                haveRemaining = true
                            }
                        }
                    } else {
                        if (registry[tag] != currentIds) {
                            registry[tag] = currentIds
                            registryChanged = true
                        }
                        haveRemaining = true
                    }
                }

                // Prune registry entries already dismissed by user swipe, or cancel if activeList missed them
                val orphanTags = registry.keys.filter {
                    isConversationTagForAccount(it, groupKey) && it !in handledTags
                }
                for (tag in orphanTags) {
                    recentlyPostedAtMs.remove(tag)
                    registry.remove(tag)
                    registryChanged = true
                }
            } else {
                // Fallback when OEM NotificationManager throws on activeNotifications
                val accountTags = registry.keys.filter { isConversationTagForAccount(it, groupKey) }
                for (tag in accountTags) {
                    if (readAll) {
                        try {
                            manager.cancel(tag, NOTIFICATION_ID)
                        } catch (_: Throwable) {
                        }
                        recentlyPostedAtMs.remove(tag)
                        registry.remove(tag)
                        registryChanged = true
                        continue
                    }
                    val currentIds = registry[tag].orEmpty()
                    val remainingIds = currentIds.filterNot { it in readMessageIds }
                    if (remainingIds.isEmpty()) {
                        try {
                            manager.cancel(tag, NOTIFICATION_ID)
                        } catch (_: Throwable) {
                        }
                        recentlyPostedAtMs.remove(tag)
                        registry.remove(tag)
                        registryChanged = true
                    } else {
                        if (remainingIds.size != currentIds.size) {
                            registry[tag] = remainingIds
                            registryChanged = true
                        }
                        haveRemaining = true
                    }
                }
            }

            if (registryChanged) {
                saveRegistryLocked(registry)
            }

            if (!haveRemaining) {
                try {
                    manager.cancel(groupKey, NOTIFICATION_ID)
                } catch (_: Throwable) {
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun updatePartiallyReadNotification(
        manager: NotificationManagerCompat,
        groupKey: String,
        tag: String,
        sbn: StatusBarNotification,
        readMessageIds: Set<Int>,
        remainingIds: List<Int>,
    ): PartialUpdateOutcome {
        if (!hasNotificationPermission()) return PartialUpdateOutcome.FAILED
        val existingStyle = try {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(sbn.notification)
        } catch (_: Throwable) {
            null
        } ?: return PartialUpdateOutcome.FAILED

        val keptMessages = existingStyle.messages.filter { msg ->
            val id = msg.extras.getString(EXTRA_ZULIP_MESSAGE_ID)?.toIntOrNull()
            id == null || id !in readMessageIds
        }
        if (keptMessages.isEmpty()) {
            try {
                manager.cancel(tag, sbn.id)
            } catch (_: Throwable) {
            }
            return PartialUpdateOutcome.CANCELLED
        }

        val rebuiltStyle = NotificationCompat.MessagingStyle(existingStyle.user)
            .setConversationTitle(existingStyle.conversationTitle)
            .setGroupConversation(existingStyle.isGroupConversation)
        keptMessages.forEach { rebuiltStyle.addMessage(it) }

        val firstNarrowHash = keptMessages.firstOrNull()
            ?.extras?.getString(EXTRA_NARROW_HASH)
            ?.takeIf { it.isNotBlank() }
        val contentIntent = if (firstNarrowHash != null) {
            buildConversationPendingIntent(tag, firstNarrowHash)
        } else {
            sbn.notification.contentIntent
        }

        val lastRemainingId = remainingIds.last()
        val extras = Bundle().apply {
            putString(EXTRA_ACCOUNT_KEY, groupKey)
            putString(EXTRA_LAST_MESSAGE_ID, lastRemainingId.toString())
            putString(EXTRA_MESSAGE_IDS, remainingIds.joinToString(","))
        }

        val updatedBuilder = NotificationCompat.Builder(context, CHANNEL_ID)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setColor(ZULIP_BRAND_COLOR)
            .setSmallIcon(R.drawable.zulip_notification)
            .setGroup(groupKey)
            .setGroupAlertBehavior(NotificationCompat.GROUP_ALERT_CHILDREN)
            .setStyle(rebuiltStyle)
            .setNumber(keptMessages.size)
            .addExtras(extras)
        if (contentIntent != null) {
            updatedBuilder.setContentIntent(contentIntent)
        }

        return try {
            manager.notify(tag, sbn.id, updatedBuilder.build())
            PartialUpdateOutcome.UPDATED
        } catch (_: Throwable) {
            PartialUpdateOutcome.FAILED
        }
    }

    fun removeAllNotifications() {
        registryLock.withLock {
            recentlyPostedAtMs.clear()
            saveRegistryLocked(emptyMap())
        }
        try {
            val manager = NotificationManagerCompat.from(context)
            val active = try {
                manager.activeNotifications
            } catch (_: Throwable) {
                null
            }
            if (active != null) {
                for (sbn in active) {
                    if (sbn.id == NOTIFICATION_ID) {
                        manager.cancel(sbn.tag, sbn.id)
                    }
                }
            } else {
                manager.cancelAll()
            }
        } catch (_: Throwable) {
        }
    }

    private fun isPowerSaveMode(): Boolean {
        val pm = context.getSystemService(PowerManager::class.java)
        return pm?.isPowerSaveMode == true
    }

    private fun fetchAvatarCached(
        serverUrl: String,
        avatarUrl: String?,
        cookieHeader: String?,
    ): ByteArray? {
        if (avatarUrl.isNullOrBlank()) return null
        val resolvedUrl = try {
            if (avatarUrl.startsWith("http://") || avatarUrl.startsWith("https://")) {
                avatarUrl
            } else {
                URL(URL(serverUrl), avatarUrl).toString()
            }
        } catch (_: Exception) {
            return null
        }

        val cacheDir = File(context.cacheDir, "notif_avatars").apply { mkdirs() }
        val cacheFile = File(cacheDir, sha256Hex(resolvedUrl))
        val now = System.currentTimeMillis()
        if (cacheFile.exists() && (now - cacheFile.lastModified()) < AVATAR_TTL_MS) {
            return try {
                cacheFile.readBytes()
            } catch (_: Exception) {
                null
            }
        }

        return try {
            val conn = (URL(resolvedUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 4_000
                readTimeout = 4_000
                if (!cookieHeader.isNullOrBlank() && resolvedUrl.startsWith(serverUrl)) {
                    setRequestProperty("Cookie", cookieHeader)
                }
            }
            try {
                if (conn.responseCode != 200) return null
                val out = ByteArrayOutputStream()
                val buf = ByteArray(4096)
                conn.inputStream.use { input ->
                    while (true) {
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (out.size() + n > 512 * 1024) return null
                        out.write(buf, 0, n)
                    }
                }
                val bytes = out.toByteArray()
                cacheFile.writeBytes(bytes)
                bytes
            } finally {
                conn.disconnect()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun sha256Hex(value: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
