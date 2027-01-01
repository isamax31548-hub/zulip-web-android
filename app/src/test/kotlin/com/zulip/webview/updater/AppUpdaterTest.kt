package com.zulip.webview.updater

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.zulip.webview.background.BackgroundSyncPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class AppUpdaterTest {
    @Test
    fun normalizeRepoSlugHandlesShortAndFullGithubUrls() {
        assertEquals("isamax31548-hub/zulip-web-android", AppUpdater.normalizeRepoSlug("isamax31548-hub/zulip-web-android"))
        assertEquals("isamax31548-hub/zulip-web-android", AppUpdater.normalizeRepoSlug(" https://github.com/isamax31548-hub/zulip-web-android "))
        assertEquals("isamax31548-hub/zulip-web-android", AppUpdater.normalizeRepoSlug("https://github.com/isamax31548-hub/zulip-web-android.git/"))
        assertEquals("isamax31548-hub/zulip-web-android", AppUpdater.normalizeRepoSlug("github.com/isamax31548-hub/zulip-web-android/releases"))
        assertNull(AppUpdater.normalizeRepoSlug(""))
        assertNull(AppUpdater.normalizeRepoSlug("only-owner"))
        assertNull(AppUpdater.normalizeRepoSlug("https://gitlab.unitcode.ru/m.isaev/repo"))
    }

    @Test
    fun isNewerVersionComparesVersionCodeAndSemver() {
        assertTrue(AppUpdater.isNewerVersion("1.2.0", 6, "v1.2.1", 7))
        assertFalse(AppUpdater.isNewerVersion("1.2.0", 6, "v1.2.0", 6))
        assertFalse(AppUpdater.isNewerVersion("1.2.0", 6, "v1.1.9", 5))
        assertTrue(AppUpdater.isNewerVersion("1.2.0", 6, "v1.10.0", null))
        assertFalse(AppUpdater.isNewerVersion("1.10.0", 10, "v1.2.0", null))
    }

    @Test
    fun parseReleaseJsonExtractsApkMetadataAndChecksums() {
        val sampleJson = """
            {
              "tag_name": "v1.2.1",
              "draft": false,
              "prerelease": false,
              "body": "Обновление GeckoView\nversionCode: 7\nsha256: A1B2C3D4E5F60718293A4B5C6D7E8F90A1B2C3D4E5F60718293A4B5C6D7E8F90",
              "assets": [
                {
                  "name": "checksums.txt",
                  "size": 120,
                  "browser_download_url": "https://github.com/isamax31548-hub/zulip-web-android/releases/download/v1.2.1/checksums.txt"
                },
                {
                  "name": "zulip-web-1.2.1.apk",
                  "size": 192937984,
                  "browser_download_url": "https://github.com/isamax31548-hub/zulip-web-android/releases/download/v1.2.1/zulip-web-1.2.1.apk"
                }
              ]
            }
        """.trimIndent()

        val info = AppUpdater.parseReleaseJson(sampleJson)
        assertNotNull(info)
        info!!
        assertEquals("v1.2.1", info.tagName)
        assertEquals("1.2.1", info.versionName)
        assertEquals(7, info.releaseVersionCode)
        assertEquals("zulip-web-1.2.1.apk", info.apkName)
        assertEquals(192937984L, info.apkSizeBytes)
        assertEquals(
            "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90",
            info.sha256Hex,
        )

        val draftJson = """{"tag_name":"v1.2.2","draft":true,"assets":[{"name":"app.apk","browser_download_url":"https://example.com/a.apk"}]}"""
        assertNull(AppUpdater.parseReleaseJson(draftJson))
    }

    @Test
    fun shouldAutoCheckNowRespectsEnableFlagAndIntervals() {
        val bgIntervalMs = AppUpdater.CHECK_INTERVAL_MS
        val fgIntervalMs = AppUpdater.FOREGROUND_CHECK_INTERVAL_MS
        assertEquals(15L * 60L * 1000L, bgIntervalMs)
        assertEquals(2L * 60L * 1000L, fgIntervalMs)

        val enabledRecent = BackgroundSyncPrefs.UpdatePrefs(
            autoCheckEnabled = true,
            githubRepo = BackgroundSyncPrefs.DEFAULT_GITHUB_REPO,
            lastCheckEpochMs = 1_000_000L,
            skippedTag = null,
        )
        assertFalse(AppUpdater.shouldAutoCheckNow(enabledRecent, nowMs = 1_000_000L + bgIntervalMs - 1_000L))
        assertTrue(AppUpdater.shouldAutoCheckNow(enabledRecent, nowMs = 1_000_000L + bgIntervalMs + 1_000L))

        assertFalse(
            AppUpdater.shouldAutoCheckNow(
                enabledRecent,
                nowMs = 1_000_000L + fgIntervalMs - 1_000L,
                intervalMs = fgIntervalMs,
            ),
        )
        assertTrue(
            AppUpdater.shouldAutoCheckNow(
                enabledRecent,
                nowMs = 1_000_000L + fgIntervalMs + 1_000L,
                intervalMs = fgIntervalMs,
            ),
        )

        val disabled = enabledRecent.copy(autoCheckEnabled = false)
        assertFalse(AppUpdater.shouldAutoCheckNow(disabled, nowMs = 1_000_000L + bgIntervalMs * 10))
        assertFalse(
            AppUpdater.shouldAutoCheckNow(
                disabled,
                nowMs = 1_000_000L + fgIntervalMs * 10,
                intervalMs = fgIntervalMs,
            ),
        )
    }

    @Test
    fun extractTagFromReleaseRedirectParsesValidAndInvalidLocations() {
        assertEquals(
            "v1.3.7",
            AppUpdater.extractTagFromReleaseRedirect(
                "https://github.com/isamax31548-hub/zulip-web-android/releases/tag/v1.3.7",
            ),
        )
        assertEquals(
            "v1.3.7",
            AppUpdater.extractTagFromReleaseRedirect(
                "/isamax31548-hub/zulip-web-android/releases/tag/v1.3.7?ref=latest#top",
            ),
        )
        assertEquals(
            "v1.3.7+1",
            AppUpdater.extractTagFromReleaseRedirect(
                "https://github.com/isamax31548-hub/zulip-web-android/releases/tag/v1.3.7%2B1",
            ),
        )
        assertNull(
            AppUpdater.extractTagFromReleaseRedirect(
                "https://github.com/isamax31548-hub/zulip-web-android/releases",
            ),
        )
        assertNull(AppUpdater.extractTagFromReleaseRedirect(""))
        assertNull(AppUpdater.extractTagFromReleaseRedirect(null))
    }

    @Test
    fun releaseInfoRoundTripAndDailyWorkScheduleSync() {
        val context: Context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)

        val release = AppUpdater.ReleaseInfo(
            tagName = "v9.9.9",
            versionName = "9.9.9",
            releaseVersionCode = 999,
            apkUrl = "https://github.com/isamax31548-hub/zulip-web-android/releases/download/v9.9.9/app.apk",
            apkName = "zulip-web-9.9.9.apk",
            apkSizeBytes = 105_000_000L,
            sha256Hex = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90",
            notes = "Новое обновление",
        )
        val restored = AppUpdater.ReleaseInfo.fromJson(release.toJson().toString())
        assertEquals(release, restored)

        BackgroundSyncPrefs.setPendingUpdateReleaseJson(context, release.toJson().toString())
        assertEquals(release, AppUpdater.getValidPendingRelease(context))

        BackgroundSyncPrefs.saveAutoUpdatePrefs(context, autoCheckEnabled = true, githubRepo = BackgroundSyncPrefs.DEFAULT_GITHUB_REPO)
        AppUpdateScheduler.syncSchedule(context)
        val wm = WorkManager.getInstance(context)
        val activeInfos = wm.getWorkInfosForUniqueWork(AppUpdateScheduler.DAILY_UPDATE_WORK_NAME).get()
        assertTrue(activeInfos.any { it.state == WorkInfo.State.ENQUEUED || it.state == WorkInfo.State.RUNNING })

        BackgroundSyncPrefs.saveAutoUpdatePrefs(context, autoCheckEnabled = false, githubRepo = BackgroundSyncPrefs.DEFAULT_GITHUB_REPO)
        AppUpdateScheduler.syncSchedule(context)
        val cancelledInfos = wm.getWorkInfosForUniqueWork(AppUpdateScheduler.DAILY_UPDATE_WORK_NAME).get()
        assertTrue(cancelledInfos.all { it.state == WorkInfo.State.CANCELLED })
    }
}
