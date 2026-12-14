package com.zulip.webview.updater

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import com.zulip.webview.background.BackgroundSyncPrefs
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object AppUpdater {
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000
    private const val DOWNLOAD_READ_TIMEOUT_MS = 30_000
    private const val CHECK_INTERVAL_MS = 24L * 60L * 60L * 1000L
    private const val MAX_REDIRECTS = 6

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
    )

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
    ): Boolean {
        if (!prefs.autoCheckEnabled) return false
        return nowMs - prefs.lastCheckEpochMs >= CHECK_INTERVAL_MS
    }

    fun checkLatestRelease(context: Context, repoOverride: String? = null): CheckResult {
        val prefs = BackgroundSyncPrefs.getUpdatePrefs(context)
        val slug = normalizeRepoSlug(repoOverride ?: prefs.githubRepo)
            ?: return CheckResult.Error("Некорректный адрес GitHub-репозитория")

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
                    BackgroundSyncPrefs.recordUpdateCheckTime(context)
                    return CheckResult.NoReleasesYet
                }
                if (code !in 200..299) {
                    return CheckResult.Error("HTTP $code")
                }
                val bodyText = conn.inputStream.use { readUtf8(it) }
                BackgroundSyncPrefs.recordUpdateCheckTime(context)
                val release = parseReleaseJson(bodyText)
                    ?: return CheckResult.NoReleasesYet

                val (installedName, installedCode) = getInstalledVersion(context)
                if (isNewerVersion(installedName, installedCode, release.tagName, release.releaseVersionCode)) {
                    CheckResult.UpdateAvailable(release)
                } else {
                    CheckResult.UpToDate(installedName)
                }
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            CheckResult.Error(e.localizedMessage ?: e.javaClass.simpleName)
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
                startDownloadDialog(activity, release, onStartInstall)
            }
            .setNegativeButton("Позже", null)

        if (allowSkip) {
            builder.setNeutralButton("Пропустить") { _, _ ->
                BackgroundSyncPrefs.setSkippedUpdateTag(activity.applicationContext, release.tagName)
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
