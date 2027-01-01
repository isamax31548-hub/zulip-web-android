package com.zulip.webview.updater

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import com.zulip.webview.MainActivity
import com.zulip.webview.R
import com.zulip.webview.background.BackgroundSyncPrefs
import com.zulip.webview.background.NativeNotificationRenderer
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

object AppUpdater {
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
    const val CHECK_INTERVAL_MS = 15L * 60L * 1000L
    const val FOREGROUND_CHECK_INTERVAL_MS = 2L * 60L * 1000L
    private const val MAX_REDIRECTS = 6

    const val UPDATE_CHANNEL_ID = "app-updates"
    const val UPDATE_NOTIFICATION_ID = 0x0050D47E
    const val UPDATE_NOTIFICATION_TAG = "zulip_app_update"
    const val EXTRA_OPEN_UPDATE_DIALOG = "openUpdateDialog"

    private val checkLock = ReentrantLock()

    private val SLUG_REGEX = Regex("""^[A-Za-z0-9_.-]+/[A-Za-z0-9_.-]+$""")
    private val SHA256_REGEX = Regex("""(?i)\bsha256\s*:\s*([0-9a-f]{64})\b""")
    private val VERSION_CODE_REGEX = Regex("""(?i)\bversionCode\s*:\s*(\d+)\b""")

    data class ReleaseInfo(
        val tagName: String,
        val versionName: String,
        val releaseVersionCode: Int?,
        val apkUrl: String,
        val apkName: String,
        val apkSizeBytes: Long,
        val sha256Hex: String?,
        val notes: String,
    ) {
        fun toJson(): JSONObject = JSONObject().apply {
            put("tagName", tagName)
            put("versionName", versionName)
            put("releaseVersionCode", releaseVersionCode ?: JSONObject.NULL)
            put("apkUrl", apkUrl)
            put("apkName", apkName)
            put("apkSizeBytes", apkSizeBytes)
            put("sha256Hex", sha256Hex ?: JSONObject.NULL)
            put("notes", notes)
        }

        companion object {
            fun fromJson(jsonText: String?): ReleaseInfo? {
                if (jsonText.isNullOrBlank()) return null
                return try {
                    val obj = JSONObject(jsonText)
                    val tagName = obj.optString("tagName", "").trim()
                    val apkUrl = obj.optString("apkUrl", "").trim()
                    val apkName = obj.optString("apkName", "").trim()
                    if (tagName.isEmpty() || apkUrl.isEmpty() || apkName.isEmpty()) return null
                    ReleaseInfo(
                        tagName = tagName,
                        versionName = obj.optString("versionName", cleanVersion(tagName)),
                        releaseVersionCode = if (obj.isNull("releaseVersionCode")) null else obj.optInt("releaseVersionCode").takeIf { it > 0 },
                        apkUrl = apkUrl,
                        apkName = apkName,
                        apkSizeBytes = obj.optLong("apkSizeBytes", 0L),
                        sha256Hex = if (obj.isNull("sha256Hex")) null else obj.optString("sha256Hex", "").ifEmpty { null },
                        notes = obj.optString("notes", ""),
                    )
                } catch (_: Exception) {
                    null
                }
            }
        }
    }

    sealed class CheckResult {
        data class UpdateAvailable(val release: ReleaseInfo) : CheckResult()
        data class UpToDate(val currentVersion: String) : CheckResult()
        data object NoReleasesYet : CheckResult()
        data class Error(val message: String) : CheckResult()
    }

    fun normalizeRepoSlug(input: String): String? {
        var s = input.trim()
        if (s.isEmpty()) return null
        if (s.contains("://")) {
            val isGithub = s.startsWith("https://github.com/") || s.startsWith("http://github.com/")
            if (!isGithub) return null
        }
        s = s.removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removePrefix("github.com/")
            .trim('/')
            .removeSuffix(".git")
        val parts = s.split('/')
        if (parts.size < 2) return null
        val slug = "${parts[0]}/${parts[1]}"
        return slug.takeIf { SLUG_REGEX.matches(it) }
    }

    fun cleanVersion(tag: String): String =
        tag.trim().removePrefix("v").removePrefix("V")

    fun isNewerVersion(
        installedVersionName: String,
        installedVersionCode: Int,
        candidateTag: String,
        candidateVersionCode: Int?,
    ): Boolean {
        if (candidateVersionCode != null && installedVersionCode > 0 && candidateVersionCode > 0) {
            return candidateVersionCode > installedVersionCode
        }
        val currentParts = parseVersionParts(cleanVersion(installedVersionName))
        val candidateParts = parseVersionParts(cleanVersion(candidateTag))
        if (currentParts.isEmpty() || candidateParts.isEmpty()) {
            return cleanVersion(candidateTag) != cleanVersion(installedVersionName)
        }
        val maxLen = maxOf(currentParts.size, candidateParts.size)
        for (i in 0 until maxLen) {
            val a = currentParts.getOrElse(i) { 0 }
            val b = candidateParts.getOrElse(i) { 0 }
            if (b != a) return b > a
        }
        return false
    }

    private fun parseVersionParts(version: String): List<Int> {
        val core = version.substringBefore('-').substringBefore('+')
        if (core.isBlank()) return emptyList()
        return core.split('.').mapNotNull { it.toIntOrNull() }
    }

    fun parseReleaseJson(jsonText: String): ReleaseInfo? {
        val obj = try {
            JSONObject(jsonText)
        } catch (_: Exception) {
            return null
        }
        if (obj.optBoolean("draft", false)) return null

        val tagName = obj.optString("tag_name", "").trim()
        if (tagName.isEmpty()) return null
        val versionName = cleanVersion(tagName)
        val body = if (obj.isNull("body")) "" else obj.optString("body", "")

        val assets = obj.optJSONArray("assets") ?: return null
        var apkUrl: String? = null
        var apkName: String? = null
        var apkSize = 0L
        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "")
            val url = asset.optString("browser_download_url", "")
            if (name.endsWith(".apk", ignoreCase = true) && url.startsWith("https://")) {
                apkUrl = url
                apkName = name
                apkSize = asset.optLong("size", 0L)
                break
            }
        }
        if (apkUrl == null || apkName == null) return null

        val sha256 = SHA256_REGEX.find(body)?.groupValues?.get(1)?.lowercase(Locale.ROOT)
        val releaseVersionCode = VERSION_CODE_REGEX.find(body)?.groupValues?.get(1)?.toIntOrNull()

        return ReleaseInfo(
            tagName = tagName,
            versionName = versionName,
            releaseVersionCode = releaseVersionCode,
            apkUrl = apkUrl,
            apkName = apkName,
            apkSizeBytes = apkSize,
            sha256Hex = sha256,
            notes = body.trim(),
        )
    }

    @Suppress("DEPRECATION")
    fun getInstalledVersion(context: Context): Pair<String, Int> {
        return try {
            val info = context.packageManager.getPackageInfo(context.packageName, 0)
            val name = info.versionName ?: "0.0.0"
            val code = PackageInfoCompat.getLongVersionCode(info).toInt()
            name to code
        } catch (_: Exception) {
            "0.0.0" to 0
        }
    }

    fun shouldAutoCheckNow(
        prefs: BackgroundSyncPrefs.UpdatePrefs,
        nowMs: Long = System.currentTimeMillis(),
        intervalMs: Long = CHECK_INTERVAL_MS,
    ): Boolean {
        if (!prefs.autoCheckEnabled) return false
        return nowMs - prefs.lastCheckEpochMs >= intervalMs
    }

    private sealed class ProbeTagResult {
        data class Tag(val tagName: String) : ProbeTagResult()
        data object NoReleases : ProbeTagResult()
        data object Unavailable : ProbeTagResult()
    }

    internal fun extractTagFromReleaseRedirect(locationHeader: String?): String? {
        val raw = locationHeader?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val clean = raw.substringBefore('?').substringBefore('#').trimEnd('/')
        val marker = "/releases/tag/"
        val idx = clean.indexOf(marker)
        if (idx == -1) return null
        val rawTag = clean.substring(idx + marker.length).substringBefore('/').trim()
        if (rawTag.isEmpty()) return null
        return try {
            URLDecoder.decode(rawTag, "UTF-8").trim().takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    private fun probeLatestReleaseTag(slug: String): ProbeTagResult {
        val probeUrl = "https://github.com/$slug/releases/latest"
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(probeUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = false
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("User-Agent", "ZulipWebAndroid-Updater")
            }
            val code = conn.responseCode
            when {
                code in 301..308 -> {
                    val location = conn.getHeaderField("Location")
                    val tag = extractTagFromReleaseRedirect(location)
                    when {
                        tag != null -> ProbeTagResult.Tag(tag)
                        location != null &&
                            location.substringBefore('?').substringBefore('#').trimEnd('/').endsWith("/releases") ->
                            ProbeTagResult.NoReleases
                        else -> ProbeTagResult.Unavailable
                    }
                }
                code == 404 -> ProbeTagResult.NoReleases
                else -> ProbeTagResult.Unavailable
            }
        } catch (_: Exception) {
            ProbeTagResult.Unavailable
        } finally {
            conn?.disconnect()
        }
    }

    fun checkLatestRelease(
        context: Context,
        repoOverride: String? = null,
        forceApiRefresh: Boolean = false,
    ): CheckResult = checkLock.withLock {
        val appContext = context.applicationContext
        val prefs = BackgroundSyncPrefs.getUpdatePrefs(appContext)
        val slug = normalizeRepoSlug(repoOverride ?: prefs.githubRepo)
            ?: return CheckResult.Error("Некорректный адрес GitHub-репозитория")
        val isDefaultConfiguredRepo = repoOverride == null ||
            normalizeRepoSlug(prefs.githubRepo).equals(slug, ignoreCase = true)
        val (installedName, installedCode) = getInstalledVersion(appContext)

        if (!forceApiRefresh) {
            when (val probe = probeLatestReleaseTag(slug)) {
                is ProbeTagResult.NoReleases -> {
                    BackgroundSyncPrefs.recordUpdateCheckTime(appContext)
                    if (isDefaultConfiguredRepo) {
                        clearPendingReleaseState(appContext)
                    }
                    return CheckResult.NoReleasesYet
                }
                is ProbeTagResult.Tag -> {
                    if (!isNewerVersion(installedName, installedCode, probe.tagName, null)) {
                        BackgroundSyncPrefs.recordUpdateCheckTime(appContext)
                        if (isDefaultConfiguredRepo) {
                            clearPendingReleaseState(appContext)
                        }
                        return CheckResult.UpToDate(installedName)
                    }
                    if (isDefaultConfiguredRepo) {
                        val cached = getValidPendingRelease(appContext)
                        if (cached != null && cached.tagName.equals(probe.tagName, ignoreCase = true)) {
                            BackgroundSyncPrefs.recordUpdateCheckTime(appContext)
                            return CheckResult.UpdateAvailable(cached)
                        }
                    }
                }
                is ProbeTagResult.Unavailable -> Unit
            }
        }

        val apiUrl = "https://api.github.com/repos/$slug/releases/latest"
        return try {
            val conn = (URL(apiUrl).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = CONNECT_TIMEOUT_MS
                readTimeout = READ_TIMEOUT_MS
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "ZulipWebAndroid-Updater")
            }
            try {
                val code = conn.responseCode
                if (code == 404) {
                    BackgroundSyncPrefs.recordUpdateCheckTime(appContext)
                    return CheckResult.NoReleasesYet
                }
                if (code !in 200..299) {
                    return CheckResult.Error("HTTP $code")
                }
                val bodyText = conn.inputStream.use { readUtf8(it) }
                BackgroundSyncPrefs.recordUpdateCheckTime(appContext)
                val release = parseReleaseJson(bodyText)
                    ?: return CheckResult.NoReleasesYet

                if (isNewerVersion(installedName, installedCode, release.tagName, release.releaseVersionCode)) {
                    BackgroundSyncPrefs.setPendingUpdateReleaseJson(appContext, release.toJson().toString())
                    CheckResult.UpdateAvailable(release)
                } else {
                    clearPendingReleaseState(appContext)
                    CheckResult.UpToDate(installedName)
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            CheckResult.Error(e.localizedMessage ?: e.javaClass.simpleName)
        }
    }

    fun getValidPendingRelease(context: Context): ReleaseInfo? {
        val appContext = context.applicationContext
        val prefs = BackgroundSyncPrefs.getUpdatePrefs(appContext)
        val pending = ReleaseInfo.fromJson(prefs.pendingReleaseJson) ?: return null
        val (installedName, installedCode) = getInstalledVersion(appContext)
        return if (isNewerVersion(installedName, installedCode, pending.tagName, pending.releaseVersionCode)) {
            pending
        } else {
            clearPendingReleaseState(appContext)
            null
        }
    }

    private fun clearPendingReleaseState(context: Context) {
        val appContext = context.applicationContext
        BackgroundSyncPrefs.setPendingUpdateReleaseJson(appContext, null)
        BackgroundSyncPrefs.setLastNotifiedUpdateTag(appContext, null)
        cancelUpdateNotification(appContext)
    }

    fun maybeRunBackgroundCheck(
        context: Context,
        nowMs: Long = System.currentTimeMillis(),
    ): CheckResult? {
        val appContext = context.applicationContext
        getValidPendingRelease(appContext)
        val prefs = BackgroundSyncPrefs.getUpdatePrefs(appContext)
        if (!shouldAutoCheckNow(prefs, nowMs)) return null
        if (!hasInternetConnection(appContext)) return null

        val result = checkLatestRelease(appContext)
        if (result is CheckResult.UpdateAvailable) {
            val latestPrefs = BackgroundSyncPrefs.getUpdatePrefs(appContext)
            val status = BackgroundSyncPrefs.getStatus(appContext)
            if (result.release.tagName != latestPrefs.skippedTag &&
                result.release.tagName != latestPrefs.lastNotifiedTag &&
                !status.isAppInForeground
            ) {
                if (showUpdateNotification(appContext, result.release)) {
                    BackgroundSyncPrefs.setLastNotifiedUpdateTag(appContext, result.release.tagName)
                }
            }
        }
        return result
    }

    private fun hasInternetConnection(context: Context): Boolean {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun ensureUpdateChannel(context: Context) {
        val manager = NotificationManagerCompat.from(context)
        if (manager.getNotificationChannelCompat(UPDATE_CHANNEL_ID) != null) return
        val channel = NotificationChannelCompat.Builder(
            UPDATE_CHANNEL_ID,
            NotificationManagerCompat.IMPORTANCE_DEFAULT,
        )
            .setName("Обновления приложения")
            .setDescription("Уведомления о выходе новых версий Zulip Web на GitHub")
            .build()
        manager.createNotificationChannel(channel)
    }

    @SuppressLint("MissingPermission")
    fun showUpdateNotification(context: Context, release: ReleaseInfo): Boolean {
        val appContext = context.applicationContext
        if (!NativeNotificationRenderer(appContext).hasNotificationPermission()) return false
        ensureUpdateChannel(appContext)

        val sizePart = if (release.apkSizeBytes > 0L) {
            String.format(Locale.getDefault(), " (%.1f МБ)", release.apkSizeBytes / (1024.0 * 1024.0))
        } else {
            ""
        }
        val shortText = "Нажмите, чтобы скачать и установить обновление$sizePart"
        val notesPreview = release.notes
            .lineSequence()
            .filterNot {
                it.trim().startsWith("sha256:", ignoreCase = true) ||
                    it.trim().startsWith("versionCode:", ignoreCase = true)
            }
            .joinToString("\n")
            .trim()
            .take(300)
        val bigText = if (notesPreview.isNotEmpty()) "$shortText\n\n$notesPreview" else shortText

        val openIntent = Intent(appContext, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
            putExtra(EXTRA_OPEN_UPDATE_DIALOG, true)
        }
        val contentIntent = PendingIntent.getActivity(
            appContext,
            UPDATE_NOTIFICATION_ID,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val notification = NotificationCompat.Builder(appContext, UPDATE_CHANNEL_ID)
            .setSmallIcon(R.drawable.zulip_notification)
            .setColor(NativeNotificationRenderer.ZULIP_BRAND_COLOR)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setContentTitle("Доступно обновление Zulip Web ${release.versionName}")
            .setContentText(shortText)
            .setStyle(NotificationCompat.BigTextStyle().bigText(bigText))
            .setContentIntent(contentIntent)
            .build()

        return try {
            NotificationManagerCompat.from(appContext).notify(
                UPDATE_NOTIFICATION_TAG,
                UPDATE_NOTIFICATION_ID,
                notification,
            )
            true
        } catch (_: Throwable) {
            false
        }
    }

    fun cancelUpdateNotification(context: Context) {
        try {
            NotificationManagerCompat.from(context.applicationContext).cancel(
                UPDATE_NOTIFICATION_TAG,
                UPDATE_NOTIFICATION_ID,
            )
        } catch (_: Throwable) {
        }
    }

    @Throws(IOException::class)
    fun downloadReleaseApk(
        context: Context,
        release: ReleaseInfo,
        isCancelled: () -> Boolean,
        onProgress: (downloadedBytes: Long, totalBytes: Long) -> Unit,
    ): File {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        updatesDir.listFiles()?.forEach { old ->
            try {
                old.delete()
            } catch (_: Exception) {
            }
        }

        val safeVersion = release.versionName.replace(Regex("""[^A-Za-z0-9._-]"""), "_")
        val partFile = File(updatesDir, "update-$safeVersion.apk.part")
        val finalFile = File(updatesDir, "zulip-web-$safeVersion.apk")

        var currentUrl = release.apkUrl
        var conn: HttpURLConnection? = null
        try {
            var hops = 0
            while (true) {
                val nextConn = (URL(currentUrl).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = CONNECT_TIMEOUT_MS
                    readTimeout = DOWNLOAD_READ_TIMEOUT_MS
                    instanceFollowRedirects = false
                    setRequestProperty("Accept", "application/octet-stream")
                    setRequestProperty("User-Agent", "ZulipWebAndroid-Updater")
                }
                val code = nextConn.responseCode
                if (code in 301..308 && hops < MAX_REDIRECTS) {
                    val location = nextConn.getHeaderField("Location")
                    nextConn.disconnect()
                    if (location.isNullOrBlank()) {
                        throw IOException("Empty redirect while downloading APK")
                    }
                    currentUrl = URL(URL(currentUrl), location).toString()
                    hops++
                    continue
                }
                if (code !in 200..299) {
                    nextConn.disconnect()
                    throw IOException("Download failed with HTTP $code")
                }
                conn = nextConn
                break
            }

            val totalBytes = conn.contentLengthLong.takeIf { it > 0 } ?: release.apkSizeBytes
            val digest = MessageDigest.getInstance("SHA-256")
            var downloaded = 0L
            var firstTwoBytesRead = 0
            var byte0: Byte = 0
            var byte1: Byte = 0

            conn.inputStream.use { input ->
                FileOutputStream(partFile).use { output ->
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        if (isCancelled()) {
                            throw IOException("Загрузка отменена")
                        }
                        val n = input.read(buf)
                        if (n <= 0) break
                        if (firstTwoBytesRead == 0 && n >= 1) {
                            byte0 = buf[0]
                            firstTwoBytesRead = 1
                            if (n >= 2) {
                                byte1 = buf[1]
                                firstTwoBytesRead = 2
                            }
                        } else if (firstTwoBytesRead == 1 && n >= 1) {
                            byte1 = buf[0]
                            firstTwoBytesRead = 2
                        }
                        output.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        downloaded += n
                        onProgress(downloaded, totalBytes)
                    }
                }
            }

            if (firstTwoBytesRead < 2 || byte0 != 0x50.toByte() || byte1 != 0x4B.toByte()) {
                throw IOException("Скачанный файл не является корректным APK")
            }

            val expectedSha = release.sha256Hex
            if (expectedSha != null) {
                val actualSha = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actualSha.equals(expectedSha, ignoreCase = true)) {
                    throw IOException("Контрольная сумма SHA-256 не совпала")
                }
            }

            if (finalFile.exists()) finalFile.delete()
            if (!partFile.renameTo(finalFile)) {
                partFile.copyTo(finalFile, overwrite = true)
                partFile.delete()
            }
            return finalFile
        } catch (t: Throwable) {
            try {
                partFile.delete()
            } catch (_: Exception) {
            }
            if (t is IOException) throw t
            throw IOException(t.localizedMessage ?: t.javaClass.simpleName, t)
        } finally {
            conn?.disconnect()
        }
    }

    fun canInstallPackages(context: Context): Boolean {
        return context.packageManager.canRequestPackageInstalls()
    }

    fun buildUnknownSourcesSettingsIntent(context: Context): Intent {
        return Intent(
            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
            "package:${context.packageName}".toUri(),
        )
    }

    fun launchApkInstaller(activity: Activity, apkFile: File) {
        val uri = FileProvider.getUriForFile(
            activity,
            "${activity.packageName}.fileprovider",
            apkFile,
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        activity.startActivity(intent)
    }

    private fun readUtf8(input: InputStream): String {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(4096)
        while (true) {
            val n = input.read(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        return out.toString(Charsets.UTF_8.name())
    }
}

object AppUpdateUi {
    private val downloadExecutor = Executors.newSingleThreadExecutor()

    fun showUpdateDialog(
        activity: AppCompatActivity,
        release: AppUpdater.ReleaseInfo,
        allowSkip: Boolean,
        onStartInstall: (File) -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val sizeMb = if (release.apkSizeBytes > 0L) {
            String.format(Locale.getDefault(), "%.1f МБ", release.apkSizeBytes / (1024.0 * 1024.0))
        } else {
            "размер неизвестен"
        }

        val notesPreview = release.notes
            .lineSequence()
            .filterNot { it.trim().startsWith("sha256:", ignoreCase = true) || it.trim().startsWith("versionCode:", ignoreCase = true) }
            .joinToString("\n")
            .trim()
            .take(500)

        val message = buildString {
            append("Доступна новая версия ${release.versionName} ($sizeMb).")
            if (notesPreview.isNotEmpty()) {
                append("\n\n")
                append(notesPreview)
            }
        }

        val builder = AlertDialog.Builder(activity)
            .setTitle("Обновление Zulip Web")
            .setMessage(message)
            .setPositiveButton("Обновить") { _, _ ->
                AppUpdater.cancelUpdateNotification(activity.applicationContext)
                startDownloadDialog(activity, release, onStartInstall)
            }
            .setNegativeButton("Позже", null)

        if (allowSkip) {
            builder.setNeutralButton("Пропустить") { _, _ ->
                val appCtx = activity.applicationContext
                BackgroundSyncPrefs.setSkippedUpdateTag(appCtx, release.tagName)
                AppUpdater.cancelUpdateNotification(appCtx)
            }
        }

        builder.show()
    }

    internal fun startDownloadDialog(
        activity: AppCompatActivity,
        release: AppUpdater.ReleaseInfo,
        onStartInstall: (File) -> Unit,
    ) {
        if (activity.isFinishing || activity.isDestroyed) return

        val d = activity.resources.displayMetrics.density
        val pad = (20 * d).toInt()
        val gap = (12 * d).toInt()

        val progressBar = ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = release.apkSizeBytes <= 0L
            max = 100
        }
        val statusView = TextView(activity).apply {
            text = "Загрузка обновления ${release.versionName}..."
            textSize = 14f
            gravity = Gravity.START
            setPadding(0, 0, 0, gap)
        }
        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad / 2, pad, pad / 2)
            addView(statusView)
            addView(progressBar)
        }

        val cancelled = AtomicBoolean(false)
        val dialog = AlertDialog.Builder(activity)
            .setTitle("Загрузка обновления")
            .setView(container)
            .setCancelable(false)
            .setNegativeButton("Отмена") { _, _ ->
                cancelled.set(true)
            }
            .create()
        dialog.show()

        downloadExecutor.execute {
            try {
                val apkFile = AppUpdater.downloadReleaseApk(
                    context = activity.applicationContext,
                    release = release,
                    isCancelled = { cancelled.get() },
                ) { downloaded, total ->
                    activity.runOnUiThread {
                        if (activity.isFinishing || activity.isDestroyed || !dialog.isShowing) {
                            return@runOnUiThread
                        }
                        if (total > 0L) {
                            progressBar.isIndeterminate = false
                            progressBar.progress = ((downloaded * 100L) / total).toInt().coerceIn(0, 100)
                            val dlMb = downloaded / (1024.0 * 1024.0)
                            val totMb = total / (1024.0 * 1024.0)
                            statusView.text = String.format(
                                Locale.getDefault(),
                                "Скачано %.1f из %.1f МБ",
                                dlMb,
                                totMb,
                            )
                        } else {
                            val dlMb = downloaded / (1024.0 * 1024.0)
                            statusView.text = String.format(Locale.getDefault(), "Скачано %.1f МБ", dlMb)
                        }
                    }
                }
                activity.runOnUiThread {
                    if (dialog.isShowing) dialog.dismiss()
                    if (!activity.isFinishing && !activity.isDestroyed && !cancelled.get()) {
                        onStartInstall(apkFile)
                    }
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    if (dialog.isShowing) dialog.dismiss()
                    if (!activity.isFinishing && !activity.isDestroyed && !cancelled.get()) {
                        Toast.makeText(
                            activity,
                            "Не удалось скачать обновление: ${e.localizedMessage ?: e.javaClass.simpleName}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }
    }
}
