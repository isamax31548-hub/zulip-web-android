package com.zulip.webview.background

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

object BackgroundSyncPrefs {
    private const val PREFS_NAME = "zulip_webview_prefs"

    private const val KEY_SERVER_URL = "server_url"
    private const val KEY_REALM_NAME = "realm_name"
    private const val KEY_FEATURE_LEVEL = "zulip_feature_level"
    private const val KEY_USER_ID = "user_id"
    private const val KEY_USER_EMAIL = "user_email"
    private const val KEY_USER_FULL_NAME = "user_full_name"
    private const val KEY_CSRF_TOKEN = "csrf_token"
    private const val KEY_COOKIE_HEADER = "cookie_header"

    private const val KEY_ENABLED = "enabled"
    private const val KEY_POWER_MODE = "power_mode"
    private const val KEY_CUSTOM_INTERVAL_MIN = "custom_interval_minutes"
    private const val KEY_NOTIF_FILTER_MODE = "notif_filter_mode"
    private const val KEY_WIFI_ONLY = "wifi_only"
    private const val KEY_DOWNLOAD_AVATARS = "download_avatars"
    private const val KEY_WEB_FONT_SIZE_PX = "web_font_size_px"

    const val DEFAULT_WEB_FONT_SIZE_PX = 16

    private const val KEY_APP_IN_FOREGROUND = "app_in_foreground"
    private const val KEY_CONSECUTIVE_IDLE_CHECKS = "consecutive_idle_checks"
    private const val KEY_LAST_CHECK_EPOCH_MS = "last_check_epoch_ms"
    private const val KEY_LAST_RESULT_SUMMARY = "last_result_summary"
    private const val KEY_LAST_NOTIFIED_COUNT = "last_notified_count"
    private const val KEY_AUTO_UPDATE_ENABLED = "auto_update_enabled"
    private const val KEY_GITHUB_REPO = "github_repo"
    private const val KEY_LAST_UPDATE_CHECK_MS = "last_update_check_ms"
    private const val KEY_SKIPPED_UPDATE_TAG = "skipped_update_tag"
    private const val KEY_LAST_NOTIFIED_UPDATE_TAG = "last_notified_update_tag"
    private const val KEY_PENDING_UPDATE_RELEASE_JSON = "pending_update_release_json"

    const val DEFAULT_GITHUB_REPO = "isamax31548-hub/zulip-web-android"

    const val MODE_ADAPTIVE = "adaptive"
    const val MODE_ULTRA_SAVER = "ultra_saver"
    const val MODE_CUSTOM = "custom"

    const val FILTER_SERVER_AUTO = "server_auto"
    const val FILTER_MENTIONS_AND_DMS = "mentions_and_dms"
    const val FILTER_ALL_UNMUTED = "all_unmuted"

    data class SessionInfo(
        val serverUrl: String?,
        val realmName: String?,
        val zulipFeatureLevel: Int,
        val userId: Int,
        val userEmail: String?,
        val userFullName: String?,
        val csrfToken: String?,
    )

    data class Settings(
        val enabled: Boolean,
        val powerMode: String,
        val customIntervalMinutes: Int,
        val notifFilterMode: String,
        val wifiOnly: Boolean,
        val downloadAvatars: Boolean,
        val webFontSizePx: Int = DEFAULT_WEB_FONT_SIZE_PX,
    )

    data class Status(
        val isAppInForeground: Boolean,
        val consecutiveIdleChecks: Int,
        val lastCheckEpochMs: Long,
        val lastResultSummary: String,
        val lastNotifiedCount: Int,
    )

    data class UpdatePrefs(
        val autoCheckEnabled: Boolean,
        val githubRepo: String,
        val lastCheckEpochMs: Long,
        val skippedTag: String?,
        val lastNotifiedTag: String? = null,
        val pendingReleaseJson: String? = null,
    )

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun getSession(context: Context): SessionInfo {
        val p = prefs(context)
        return SessionInfo(
            serverUrl = p.getString(KEY_SERVER_URL, null),
            realmName = p.getString(KEY_REALM_NAME, null),
            zulipFeatureLevel = p.getInt(KEY_FEATURE_LEVEL, 0),
            userId = p.getInt(KEY_USER_ID, -1),
            userEmail = p.getString(KEY_USER_EMAIL, null),
            userFullName = p.getString(KEY_USER_FULL_NAME, null),
            csrfToken = p.getString(KEY_CSRF_TOKEN, null),
        )
    }

    fun setServerConfig(
        context: Context,
        serverUrl: String,
        realmName: String?,
        zulipFeatureLevel: Int,
    ) {
        prefs(context).edit {
            putString(KEY_SERVER_URL, serverUrl)
            putString(KEY_REALM_NAME, realmName)
            putInt(KEY_FEATURE_LEVEL, zulipFeatureLevel)
            remove(KEY_USER_ID)
            remove(KEY_USER_EMAIL)
            remove(KEY_USER_FULL_NAME)
            remove(KEY_CSRF_TOKEN)
            remove(KEY_COOKIE_HEADER)
        }
    }

    fun clearServerConfig(context: Context) {
        prefs(context).edit {
            remove(KEY_SERVER_URL)
            remove(KEY_REALM_NAME)
            remove(KEY_FEATURE_LEVEL)
            remove(KEY_USER_ID)
            remove(KEY_USER_EMAIL)
            remove(KEY_USER_FULL_NAME)
            remove(KEY_CSRF_TOKEN)
            remove(KEY_COOKIE_HEADER)
            putInt(KEY_CONSECUTIVE_IDLE_CHECKS, 0)
            putString(KEY_LAST_RESULT_SUMMARY, "")
        }
    }

    fun getCookieHeader(context: Context): String? =
        prefs(context).getString(KEY_COOKIE_HEADER, null)?.takeIf { it.isNotBlank() }

    fun setCookieHeader(context: Context, cookieHeader: String?) {
        prefs(context).edit {
            if (cookieHeader.isNullOrBlank()) {
                remove(KEY_COOKIE_HEADER)
            } else {
                putString(KEY_COOKIE_HEADER, cookieHeader)
            }
        }
    }

    fun updateCsrfAndUser(
        context: Context,
        csrfToken: String? = null,
        userId: Int? = null,
        userEmail: String? = null,
        userFullName: String? = null,
    ) {
        prefs(context).edit {
            if (!csrfToken.isNullOrBlank()) {
                putString(KEY_CSRF_TOKEN, csrfToken)
            }
            if (userId != null && userId > 0) {
                putInt(KEY_USER_ID, userId)
            }
            if (!userEmail.isNullOrBlank()) {
                putString(KEY_USER_EMAIL, userEmail)
            }
            if (!userFullName.isNullOrBlank()) {
                putString(KEY_USER_FULL_NAME, userFullName)
            }
        }
    }

    fun clearUserSessionOnly(context: Context) {
        prefs(context).edit {
            remove(KEY_USER_ID)
            remove(KEY_USER_EMAIL)
            remove(KEY_USER_FULL_NAME)
            remove(KEY_CSRF_TOKEN)
        }
    }

    fun getSettings(context: Context): Settings {
        val p = prefs(context)
        val rawFont = p.getInt(KEY_WEB_FONT_SIZE_PX, DEFAULT_WEB_FONT_SIZE_PX)
        return Settings(
            enabled = p.getBoolean(KEY_ENABLED, true),
            powerMode = p.getString(KEY_POWER_MODE, MODE_ADAPTIVE) ?: MODE_ADAPTIVE,
            customIntervalMinutes = p.getInt(KEY_CUSTOM_INTERVAL_MIN, 5).coerceIn(1, 60),
            notifFilterMode = p.getString(KEY_NOTIF_FILTER_MODE, FILTER_SERVER_AUTO) ?: FILTER_SERVER_AUTO,
            wifiOnly = p.getBoolean(KEY_WIFI_ONLY, false),
            downloadAvatars = p.getBoolean(KEY_DOWNLOAD_AVATARS, true),
            webFontSizePx = if (rawFont == 0) 0 else rawFont.coerceIn(12, 24),
        )
    }

    fun saveSettings(context: Context, settings: Settings) {
        prefs(context).edit {
            putBoolean(KEY_ENABLED, settings.enabled)
            putString(KEY_POWER_MODE, settings.powerMode)
            putInt(KEY_CUSTOM_INTERVAL_MIN, settings.customIntervalMinutes.coerceIn(1, 60))
            putString(KEY_NOTIF_FILTER_MODE, settings.notifFilterMode)
            putBoolean(KEY_WIFI_ONLY, settings.wifiOnly)
            putBoolean(KEY_DOWNLOAD_AVATARS, settings.downloadAvatars)
            putInt(
                KEY_WEB_FONT_SIZE_PX,
                if (settings.webFontSizePx == 0) 0 else settings.webFontSizePx.coerceIn(12, 24),
            )
        }
    }

    fun getStatus(context: Context): Status {
        val p = prefs(context)
        return Status(
            isAppInForeground = p.getBoolean(KEY_APP_IN_FOREGROUND, false),
            consecutiveIdleChecks = p.getInt(KEY_CONSECUTIVE_IDLE_CHECKS, 0),
            lastCheckEpochMs = p.getLong(KEY_LAST_CHECK_EPOCH_MS, 0L),
            lastResultSummary = p.getString(KEY_LAST_RESULT_SUMMARY, "") ?: "",
            lastNotifiedCount = p.getInt(KEY_LAST_NOTIFIED_COUNT, 0),
        )
    }

    fun setAppInForeground(context: Context, inForeground: Boolean) {
        prefs(context).edit {
            putBoolean(KEY_APP_IN_FOREGROUND, inForeground)
        }
    }

    fun recordPollResult(
        context: Context,
        summary: String,
        notifiedCount: Int,
        hadActivity: Boolean,
        nowMs: Long = System.currentTimeMillis(),
    ) {
        val p = prefs(context)
        val nextIdle = if (hadActivity) {
            0
        } else {
            (p.getInt(KEY_CONSECUTIVE_IDLE_CHECKS, 0) + 1).coerceAtMost(1000)
        }
        p.edit {
            putInt(KEY_CONSECUTIVE_IDLE_CHECKS, nextIdle)
            putLong(KEY_LAST_CHECK_EPOCH_MS, nowMs)
            putString(KEY_LAST_RESULT_SUMMARY, summary)
            putInt(KEY_LAST_NOTIFIED_COUNT, notifiedCount)
        }
    }

    fun computeNextAlarmDelayMinutes(
        powerMode: String,
        customIntervalMinutes: Int,
        isInteractive: Boolean,
        isPowerSaveMode: Boolean,
        consecutiveIdleChecks: Int,
        hasActiveNotifications: Boolean = false,
    ): Int? {
        return when (powerMode) {
            MODE_ULTRA_SAVER -> null
            MODE_CUSTOM -> {
                val base = customIntervalMinutes.coerceIn(1, 60)
                if (isPowerSaveMode) maxOf(base, 15) else base
            }
            else -> {
                if (isPowerSaveMode) {
                    30
                } else if (isInteractive) {
                    if (consecutiveIdleChecks >= 5) 5 else 3
                } else if (hasActiveNotifications) {
                    if (consecutiveIdleChecks < 6) 3 else 5
                } else {
                    when {
                        consecutiveIdleChecks < 3 -> 5
                        consecutiveIdleChecks < 8 -> 10
                        else -> 15
                    }
                }
            }
        }
    }

    fun getUpdatePrefs(context: Context): UpdatePrefs {
        val p = prefs(context)
        val repo = p.getString(KEY_GITHUB_REPO, null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_GITHUB_REPO
        return UpdatePrefs(
            autoCheckEnabled = p.getBoolean(KEY_AUTO_UPDATE_ENABLED, true),
            githubRepo = repo,
            lastCheckEpochMs = p.getLong(KEY_LAST_UPDATE_CHECK_MS, 0L),
            skippedTag = p.getString(KEY_SKIPPED_UPDATE_TAG, null)?.takeIf { it.isNotBlank() },
            lastNotifiedTag = p.getString(KEY_LAST_NOTIFIED_UPDATE_TAG, null)?.takeIf { it.isNotBlank() },
            pendingReleaseJson = p.getString(KEY_PENDING_UPDATE_RELEASE_JSON, null)?.takeIf { it.isNotBlank() },
        )
    }

    fun saveAutoUpdatePrefs(context: Context, autoCheckEnabled: Boolean, githubRepo: String) {
        val cleanedRepo = githubRepo.trim().ifEmpty { DEFAULT_GITHUB_REPO }
        val p = prefs(context)
        val prevRepo = p.getString(KEY_GITHUB_REPO, null)?.trim()?.takeIf { it.isNotEmpty() }
            ?: DEFAULT_GITHUB_REPO
        val repoChanged = cleanedRepo != prevRepo
        p.edit {
            putBoolean(KEY_AUTO_UPDATE_ENABLED, autoCheckEnabled)
            putString(KEY_GITHUB_REPO, cleanedRepo)
            if (repoChanged) {
                putLong(KEY_LAST_UPDATE_CHECK_MS, 0L)
                remove(KEY_PENDING_UPDATE_RELEASE_JSON)
                remove(KEY_LAST_NOTIFIED_UPDATE_TAG)
            }
        }
    }

    fun recordUpdateCheckTime(context: Context, nowMs: Long = System.currentTimeMillis()) {
        prefs(context).edit {
            putLong(KEY_LAST_UPDATE_CHECK_MS, nowMs)
        }
    }

    fun setSkippedUpdateTag(context: Context, tag: String?) {
        prefs(context).edit {
            if (tag.isNullOrBlank()) {
                remove(KEY_SKIPPED_UPDATE_TAG)
            } else {
                putString(KEY_SKIPPED_UPDATE_TAG, tag)
            }
        }
    }

    fun setLastNotifiedUpdateTag(context: Context, tag: String?) {
        prefs(context).edit {
            if (tag.isNullOrBlank()) {
                remove(KEY_LAST_NOTIFIED_UPDATE_TAG)
            } else {
                putString(KEY_LAST_NOTIFIED_UPDATE_TAG, tag)
            }
        }
    }

    fun setPendingUpdateReleaseJson(context: Context, releaseJson: String?) {
        prefs(context).edit {
            if (releaseJson.isNullOrBlank()) {
                remove(KEY_PENDING_UPDATE_RELEASE_JSON)
            } else {
                putString(KEY_PENDING_UPDATE_RELEASE_JSON, releaseJson)
            }
        }
    }
}
