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
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.Person
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.IconCompat
import androidx.core.net.toUri
import com.zulip.webview.MainActivity
import com.zulip.webview.R
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale

class NativeNotificationRenderer(private val context: Context) {
    companion object {
        const val CHANNEL_ID = "messages-4"
        const val NOTIFICATION_ID = 0x00C0FFEE
        const val EXTRA_LAST_MESSAGE_ID = "lastZulipMessageId"
        const val EXTRA_ZULIP_MESSAGE_ID = "zulipMessageId"
        const val EXTRA_NARROW_HASH = "zulipNarrowHash"
        const val ZULIP_BRAND_COLOR = 0xFF6492FE.toInt()
        val VIBRATION_PATTERN = longArrayOf(0, 125, 100, 450)
        private const val AVATAR_TTL_MS = 24L * 60L * 60L * 1000L

        fun accountKeyForNotif(realmUrl: String, userId: Int): String = "$realmUrl|$userId"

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

    fun getActiveLastMessageIdsForAccount(realmUrl: String, userId: Int): Map<String, Int> {
        val groupKey = accountKeyForNotif(realmUrl, userId)
        val manager = NotificationManagerCompat.from(context)
        val result = mutableMapOf<String, Int>()
        val active = try {
            manager.activeNotifications
        } catch (_: Throwable) {
            return emptyMap()
        }
        for (sbn in active) {
            val tag = sbn.tag ?: continue
            if (tag == groupKey) continue
            if (sbn.notification.group != groupKey) continue
            val lastIdStr = sbn.notification.extras?.getString(EXTRA_LAST_MESSAGE_ID) ?: continue
            val lastId = lastIdStr.toIntOrNull() ?: continue
            result[tag] = lastId
        }
        return result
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
            manager.activeNotifications.firstOrNull { it.tag == conversationKey }
        } catch (_: Throwable) {
            null
        }
        val existingStyle = existingSbn?.let {
            NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(it.notification)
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

        val newStyleMsg = NotificationCompat.MessagingStyle.Message(
            plainText,
            message.timestampSeconds * 1000L,
            senderPerson,
        ).apply {
            extras.putString(EXTRA_ZULIP_MESSAGE_ID, message.id.toString())
        }
        style.addMessage(newStyleMsg)

        val anchorMsg = message.copy(id = firstMessageId)
        val narrowHash = ZulipWebUrlCodec.buildNarrowHash(anchorMsg, selfUserId)
        val intentUri = buildDeepLinkUri(narrowHash)
        val contentIntent = PendingIntent.getActivity(
            context,
            conversationKey.hashCode(),
            Intent(Intent.ACTION_VIEW, intentUri, context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
                putExtra(EXTRA_NARROW_HASH, narrowHash)
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val extras = Bundle().apply {
            putString(EXTRA_LAST_MESSAGE_ID, message.id.toString())
        }

        val notification = NotificationCompat.Builder(context, CHANNEL_ID)
            .setAutoCancel(true)
            .setColor(ZULIP_BRAND_COLOR)
            .setSmallIcon(R.drawable.zulip_notification)
            .setGroup(groupKey)
            .setStyle(style)
            .setNumber(style.messages.size)
            .setExtras(extras)
            .setContentIntent(contentIntent)
            .build()

        return try {
            manager.notify(conversationKey, NOTIFICATION_ID, notification)

            val realmDisplay = state.realmName ?: serverUrl
            val summaryNotification = NotificationCompat.Builder(context, CHANNEL_ID)
                .setAutoCancel(true)
                .setColor(ZULIP_BRAND_COLOR)
                .setSmallIcon(R.drawable.zulip_notification)
                .setGroup(groupKey)
                .setGroupSummary(true)
                .setStyle(NotificationCompat.InboxStyle().setSummaryText(realmDisplay))
                .build()

            manager.notify(groupKey, NOTIFICATION_ID, summaryNotification)
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun removeReadNotifications(
        realmUrl: String,
        userId: Int,
        readMessageIds: Set<Int>,
        readAll: Boolean,
    ) {
        val groupKey = accountKeyForNotif(realmUrl, userId)
        val manager = NotificationManagerCompat.from(context)
        var haveRemaining = false

        val active = try {
            manager.activeNotifications
        } catch (_: Throwable) {
            return
        }

        for (sbn in active) {
            if (sbn.notification.group != groupKey) continue
            if (sbn.tag == groupKey) continue

            if (readAll) {
                try {
                    manager.cancel(sbn.tag, sbn.id)
                } catch (_: Throwable) {
                }
                continue
            }

            val lastId = sbn.notification.extras?.getString(EXTRA_LAST_MESSAGE_ID)?.toIntOrNull()
            if (lastId != null && lastId in readMessageIds) {
                try {
                    manager.cancel(sbn.tag, sbn.id)
                } catch (_: Throwable) {
                }
            } else {
                haveRemaining = true
            }
        }

        if (!haveRemaining) {
            try {
                manager.cancel(groupKey, NOTIFICATION_ID)
            } catch (_: Throwable) {
            }
        }
    }

    fun removeAllNotifications() {
        try {
            NotificationManagerCompat.from(context).cancelAll()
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
