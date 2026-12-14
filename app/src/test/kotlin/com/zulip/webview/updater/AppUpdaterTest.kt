package com.zulip.webview.updater

import com.zulip.webview.background.BackgroundSyncPrefs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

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
    fun shouldAutoCheckNowRespectsEnableFlagAnd24hWindow() {
        val dayMs = 24L * 60L * 60L * 1000L
        val enabledRecent = BackgroundSyncPrefs.UpdatePrefs(
            autoCheckEnabled = true,
            githubRepo = BackgroundSyncPrefs.DEFAULT_GITHUB_REPO,
            lastCheckEpochMs = 1_000_000L,
            skippedTag = null,
        )
        assertFalse(AppUpdater.shouldAutoCheckNow(enabledRecent, nowMs = 1_000_000L + dayMs - 1_000L))
        assertTrue(AppUpdater.shouldAutoCheckNow(enabledRecent, nowMs = 1_000_000L + dayMs + 1_000L))

        val disabled = enabledRecent.copy(autoCheckEnabled = false)
        assertFalse(AppUpdater.shouldAutoCheckNow(disabled, nowMs = 1_000_000L + dayMs * 10))
    }
}
