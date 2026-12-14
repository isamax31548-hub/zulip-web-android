package com.zulip.webview

import android.Manifest
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.webkit.URLUtil
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.isVisible
import com.zulip.webview.background.BackgroundSyncPrefs
import com.zulip.webview.background.NativeNotificationRenderer
import com.zulip.webview.background.ZulipBackgroundScheduler
import com.zulip.webview.background.ZulipSessionApiClient
import com.zulip.webview.updater.AppUpdateUi
import com.zulip.webview.updater.AppUpdater
import org.json.JSONArray
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.GeckoSessionSettings
import org.mozilla.geckoview.GeckoView
import org.mozilla.geckoview.WebRequestError
import org.mozilla.geckoview.WebResponse
import java.io.File
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), GeckoRuntimeHolder.BridgeListener {
    private val verifyExecutor = Executors.newSingleThreadExecutor()

    internal var geckoView: GeckoView? = null
    internal var geckoSession: GeckoSession? = null
    private var geckoRuntime: GeckoRuntime? = null
    internal var progressBar: ProgressBar? = null
    internal var offlineOverlay: LinearLayout? = null
    internal var offlineReasonText: TextView? = null
    private var vsyncKeepAliveView: VsyncKeepAliveView? = null

    internal var currentUrl: String? = null
    internal var canGoBack: Boolean = false
    internal var isChatSessionAuthenticated: Boolean = false
    private var isVerifyingSession: Boolean = false
    private var pendingNarrowHash: String? = null
    private var hasAskedNotificationPermission: Boolean = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null

    internal var pendingFilePrompt: GeckoSession.PromptDelegate.FilePrompt? = null
    internal var pendingFileResult: GeckoResult<GeckoSession.PromptDelegate.PromptResponse>? = null
    internal var pendingInstallApkFile: File? = null

    internal val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        val prompt = pendingFilePrompt
        val geckResult = pendingFileResult
        pendingFilePrompt = null
        pendingFileResult = null
        if (prompt == null || geckResult == null) return@registerForActivityResult

        if (result.resultCode != RESULT_OK || result.data == null) {
            geckResult.complete(prompt.dismiss())
            return@registerForActivityResult
        }

        val data = result.data!!
        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i).uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }

        if (uris.isEmpty()) {
            geckResult.complete(prompt.dismiss())
        } else {
            geckResult.complete(prompt.confirm(this, uris.toTypedArray()))
        }
    }

    internal val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == SettingsActivity.RESULT_RELOAD_WEB_CACHE) {
            GeckoRuntimeHolder.clearWebCache(applicationContext)
            loadServerHome()
        }
    }

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        ZulipBackgroundScheduler.scheduleNext(applicationContext)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val session = BackgroundSyncPrefs.getSession(applicationContext)
        if (session.serverUrl.isNullOrBlank()) {
            startActivity(Intent(this, ServerSetupActivity::class.java))
            finish()
            return
        }

        pendingNarrowHash = extractNarrowHash(intent)

        val root = FrameLayout(this)
        val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                (3 * resources.displayMetrics.density).toInt().coerceAtLeast(4),
            )
            max = 100
            visibility = View.GONE
        }
        progressBar = pb

        val overlay = buildOfflineOverlay()
        offlineOverlay = overlay

        val viewCreated = try {
            val rt = GeckoRuntimeHolder.getOrCreate(applicationContext)
            geckoRuntime = rt
            GeckoRuntimeHolder.setBridgeListener(this)
            GeckoRuntimeHolder.pushServerUrl(session.serverUrl)

            val gv = GeckoView(this).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
            }
            geckoView = gv
            root.addView(gv)

            val gs = createAndConfigureSession()
            gs.open(rt)
            gv.setSession(gs)
            geckoSession = gs
            true
        } catch (t: Throwable) {
            geckoView = null
            geckoSession = null
            offlineReasonText?.text =
                "Движок GeckoView недоступен на этом устройстве: ${t.localizedMessage ?: t.javaClass.simpleName}"
            overlay.visibility = View.VISIBLE
            false
        }

        root.addView(pb)
        root.addView(overlay)
        val keepAlive = VsyncKeepAliveView(this).apply {
            layoutParams = FrameLayout.LayoutParams(1, 1)
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        vsyncKeepAliveView = keepAlive
        root.addView(keepAlive)
        setContentView(root)
        configureHighRefreshRate()

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            if (view.paddingLeft != bars.left ||
                view.paddingTop != bars.top ||
                view.paddingRight != bars.right ||
                view.paddingBottom != bars.bottom
            ) {
                view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            }
            insets
        }

        registerBackNavigation()
        registerConnectivityWatcher()

        if (viewCreated) {
            loadServerHome()
        }
        maybeCheckForAppUpdateInBackground()
    }

    private fun createAndConfigureSession(): GeckoSession {
        val settings = GeckoSessionSettings.Builder()
            .userAgentMode(GeckoSessionSettings.USER_AGENT_MODE_MOBILE)
            .viewportMode(GeckoSessionSettings.VIEWPORT_MODE_MOBILE)
            .allowJavascript(true)
            .build()

        return GeckoSession(settings).apply {
            navigationDelegate = object : GeckoSession.NavigationDelegate {
                override fun onLocationChange(
                    session: GeckoSession,
                    url: String?,
                    perms: MutableList<GeckoSession.PermissionDelegate.ContentPermission>,
                    hasUserGesture: Boolean,
                ) {
                    currentUrl = url
                    val serverUrl = BackgroundSyncPrefs.getSession(applicationContext).serverUrl
                    if (ZulipNavigationPolicy.isZulipAuthUrl(url, serverUrl)) {
                        isChatSessionAuthenticated = false
                    }
                }

                override fun onCanGoBack(session: GeckoSession, canGoBack: Boolean) {
                    this@MainActivity.canGoBack = canGoBack
                }

                override fun onLoadRequest(
                    session: GeckoSession,
                    request: GeckoSession.NavigationDelegate.LoadRequest,
                ): GeckoResult<AllowOrDeny> {
                    val uri = runCatching { request.uri.toUri() }.getOrNull()
                        ?: return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                    val serverUrl = BackgroundSyncPrefs.getSession(applicationContext).serverUrl

                    val external = ZulipNavigationPolicy.shouldOpenExternally(
                        targetUri = uri,
                        isRedirect = request.isRedirect,
                        serverUrl = serverUrl,
                        currentUrl = currentUrl,
                        triggerUrl = request.triggerUri,
                        isChatSessionAuthenticated = isChatSessionAuthenticated,
                    )
                    if (external) {
                        openExternalUri(uri)
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }

                    if (request.target == GeckoSession.NavigationDelegate.TARGET_WINDOW_NEW) {
                        session.loadUri(request.uri)
                        return GeckoResult.fromValue(AllowOrDeny.DENY)
                    }

                    return GeckoResult.fromValue(AllowOrDeny.ALLOW)
                }

                override fun onNewSession(
                    session: GeckoSession,
                    uri: String,
                ): GeckoResult<GeckoSession> {
                    val parsed = runCatching { uri.toUri() }.getOrNull()
                    val serverUrl = BackgroundSyncPrefs.getSession(applicationContext).serverUrl
                    if (parsed != null) {
                        val external = ZulipNavigationPolicy.shouldOpenExternally(
                            targetUri = parsed,
                            isRedirect = false,
                            serverUrl = serverUrl,
                            currentUrl = currentUrl,
                            triggerUrl = currentUrl,
                            isChatSessionAuthenticated = isChatSessionAuthenticated,
                        )
                        if (external) {
                            openExternalUri(parsed)
                        } else {
                            session.loadUri(uri)
                        }
                    }
                    return GeckoResult.fromValue(null)
                }

                override fun onLoadError(
                    session: GeckoSession,
                    uri: String?,
                    error: WebRequestError,
                ): GeckoResult<String>? {
                    offlineReasonText?.text = formatLoadError(error)
                    offlineOverlay?.visibility = View.VISIBLE
                    return null
                }
            }

            progressDelegate = object : GeckoSession.ProgressDelegate {
                override fun onProgressChange(session: GeckoSession, progress: Int) {
                    progressBar?.progress = progress
                    progressBar?.visibility = if (progress in 1..99) View.VISIBLE else View.GONE
                }

                override fun onPageStop(session: GeckoSession, success: Boolean) {
                    if (success) {
                        offlineOverlay?.visibility = View.GONE
                        GeckoRuntimeHolder.requestCookieSync()
                        verifySessionIfNeeded()
                        applyPendingNarrowIfReady()
                    }
                }
            }

            promptDelegate = object : GeckoSession.PromptDelegate {
                override fun onFilePrompt(
                    session: GeckoSession,
                    prompt: GeckoSession.PromptDelegate.FilePrompt,
                ): GeckoResult<GeckoSession.PromptDelegate.PromptResponse> {
                    pendingFileResult?.let { prevRes ->
                        pendingFilePrompt?.let { prevPrompt ->
                            prevRes.complete(prevPrompt.dismiss())
                        }
                    }
                    val geckResult = GeckoResult<GeckoSession.PromptDelegate.PromptResponse>()
                    pendingFilePrompt = prompt
                    pendingFileResult = geckResult

                    val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        val mimes = prompt.mimeTypes?.filter { it.isNotBlank() }.orEmpty()
                        type = if (mimes.size == 1) mimes.first() else "*/*"
                        if (mimes.size > 1) {
                            putExtra(Intent.EXTRA_MIME_TYPES, mimes.toTypedArray())
                        }
                        if (prompt.type == GeckoSession.PromptDelegate.FilePrompt.Type.MULTIPLE) {
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                        }
                    }

                    try {
                        fileChooserLauncher.launch(intent)
                    } catch (_: Exception) {
                        pendingFilePrompt = null
                        pendingFileResult = null
                        geckResult.complete(prompt.dismiss())
                    }
                    return geckResult
                }
            }

            contentDelegate = object : GeckoSession.ContentDelegate {
                override fun onExternalResponse(session: GeckoSession, response: WebResponse) {
                    val url = response.uri
                    val contentDisposition = response.headers.entries
                        .firstOrNull { it.key.equals("Content-Disposition", ignoreCase = true) }
                        ?.value
                        ?: ""
                    val mimeType = response.headers.entries
                        .firstOrNull { it.key.equals("Content-Type", ignoreCase = true) }
                        ?.value
                        ?: ""
                    try {
                        response.body?.close()
                    } catch (_: Throwable) {
                    }
                    enqueueAuthenticatedDownload(url, contentDisposition, mimeType)
                }

                override fun onCrash(session: GeckoSession) {
                    recreateAndReloadSession()
                }

                override fun onKill(session: GeckoSession) {
                    recreateAndReloadSession()
                }
            }
        }
    }

    internal fun recreateAndReloadSession() {
        val rt = geckoRuntime ?: return
        val gv = geckoView ?: return
        try {
            gv.releaseSession()
            geckoSession?.close()
        } catch (_: Throwable) {
        }
        val fresh = createAndConfigureSession()
        fresh.open(rt)
        gv.setSession(fresh)
        geckoSession = fresh
        loadServerHome()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val serverUrl = BackgroundSyncPrefs.getSession(applicationContext).serverUrl
        if (serverUrl.isNullOrBlank()) {
            startActivity(Intent(this, ServerSetupActivity::class.java))
            finish()
            return
        }
        val hash = extractNarrowHash(intent) ?: return
        val base = serverUrl.trimEnd('/')
        val activeUrl = currentUrl ?: ""
        if (activeUrl.startsWith(base)) {
            GeckoRuntimeHolder.navigateToHash(hash)
        } else {
            pendingNarrowHash = hash
            geckoSession?.loadUri("$base/$hash")
        }
    }

    override fun onStart() {
        super.onStart()
        BackgroundSyncPrefs.setAppInForeground(applicationContext, true)
        ZulipBackgroundScheduler.cancelAlarmOnly(applicationContext)
        geckoSession?.setActive(true)
        GeckoRuntimeHolder.requestCookieSync()
    }

    override fun onResume() {
        super.onResume()
        configureHighRefreshRate()
        val pendingFile = pendingInstallApkFile
        if (pendingFile != null && AppUpdater.canInstallPackages(this)) {
            pendingInstallApkFile = null
            if (pendingFile.exists()) {
                AppUpdater.launchApkInstaller(this, pendingFile)
            }
        }
    }

    internal fun maybeCheckForAppUpdateInBackground() {
        val appCtx = applicationContext
        val prefs = BackgroundSyncPrefs.getUpdatePrefs(appCtx)
        if (!AppUpdater.shouldAutoCheckNow(prefs)) return

        verifyExecutor.execute {
            val result = AppUpdater.checkLatestRelease(appCtx)
            if (result is AppUpdater.CheckResult.UpdateAvailable) {
                val latestPrefs = BackgroundSyncPrefs.getUpdatePrefs(appCtx)
                if (result.release.tagName != latestPrefs.skippedTag) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            AppUpdateUi.showUpdateDialog(
                                activity = this,
                                release = result.release,
                                allowSkip = true,
                            ) { file ->
                                installOrRequestPermission(file)
                            }
                        }
                    }
                }
            }
        }
    }

    internal fun installOrRequestPermission(file: File) {
        if (AppUpdater.canInstallPackages(this)) {
            AppUpdater.launchApkInstaller(this, file)
        } else {
            pendingInstallApkFile = file
            Toast.makeText(
                this,
                "Разрешите установку обновлений для Zulip Web",
                Toast.LENGTH_LONG,
            ).show()
            try {
                startActivity(AppUpdater.buildUnknownSourcesSettingsIntent(this))
            } catch (_: Exception) {
                pendingInstallApkFile = null
            }
        }
    }

    override fun onStop() {
        super.onStop()
        GeckoRuntimeHolder.requestCookieSync()
        geckoSession?.setActive(false)
        BackgroundSyncPrefs.setAppInForeground(applicationContext, false)
        ZulipBackgroundScheduler.scheduleNext(applicationContext)
    }

    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN,
            MotionEvent.ACTION_MOVE,
            MotionEvent.ACTION_UP,
            MotionEvent.ACTION_CANCEL,
            -> vsyncKeepAliveView?.boost(1800L)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        GeckoRuntimeHolder.setBridgeListener(null)
        networkCallback?.let { cb ->
            try {
                getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
            } catch (_: Throwable) {
            }
        }
        networkCallback = null
        pendingFileResult?.let { res ->
            pendingFilePrompt?.let { prompt ->
                try {
                    res.complete(prompt.dismiss())
                } catch (_: Throwable) {
                }
            }
        }
        pendingFilePrompt = null
        pendingFileResult = null
        try {
            geckoView?.releaseSession()
        } catch (_: Throwable) {
        }
        try {
            geckoSession?.close()
        } catch (_: Throwable) {
        }
        geckoSession = null
        geckoView = null
        verifyExecutor.shutdown()
        super.onDestroy()
    }

    override fun onBridgePageMeta(url: String, csrfToken: String, isChatUi: Boolean) {
        val appCtx = applicationContext
        if (csrfToken.isNotBlank()) {
            BackgroundSyncPrefs.updateCsrfAndUser(appCtx, csrfToken = csrfToken)
        }
        if (isChatUi) {
            isChatSessionAuthenticated = true
            maybeAskNotificationPermission()
            ZulipBackgroundScheduler.scheduleNext(appCtx)
            applyPendingNarrowIfReady()
        }
        verifySessionIfNeeded()
    }

    override fun onBridgeCookiesUpdated(serverUrl: String, cookieHeader: String, csrfCookie: String) {
        if (ZulipSessionApiClient.hasSessionCookie(cookieHeader)) {
            verifySessionIfNeeded()
        } else {
            isChatSessionAuthenticated = false
        }
    }

    override fun onBridgeMessagesRead(messagesJson: String) {
        val appCtx = applicationContext
        val session = BackgroundSyncPrefs.getSession(appCtx)
        val serverUrl = session.serverUrl ?: return
        val userId = session.userId
        if (userId <= 0) return

        try {
            val arr = JSONArray(messagesJson)
            val ids = mutableSetOf<Int>()
            for (i in 0 until arr.length()) {
                ids.add(arr.getInt(i))
            }
            if (ids.isNotEmpty()) {
                NativeNotificationRenderer(appCtx).removeReadNotifications(
                    realmUrl = serverUrl,
                    userId = userId,
                    readMessageIds = ids,
                    readAll = false,
                )
            }
        } catch (_: Exception) {
            // Ignore malformed payloads.
        }
    }

    override fun onBridgeOpenSettings() {
        settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
    }

    internal fun verifySessionIfNeeded() {
        if (isVerifyingSession) return
        val appCtx = applicationContext
        val session = BackgroundSyncPrefs.getSession(appCtx)
        val serverUrl = session.serverUrl ?: return
        val cookieHeader = BackgroundSyncPrefs.getCookieHeader(appCtx)
        if (!ZulipSessionApiClient.hasSessionCookie(cookieHeader)) return
        if (isChatSessionAuthenticated && session.userId > 0) return

        isVerifyingSession = true
        verifyExecutor.execute {
            try {
                val profile = ZulipSessionApiClient(appCtx).fetchCurrentUser(serverUrl)
                if (profile != null) {
                    BackgroundSyncPrefs.updateCsrfAndUser(
                        appCtx,
                        userId = profile.userId,
                        userEmail = profile.email,
                        userFullName = profile.fullName,
                    )
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        isChatSessionAuthenticated = true
                        maybeAskNotificationPermission()
                        ZulipBackgroundScheduler.scheduleNext(appCtx)
                        applyPendingNarrowIfReady()
                    }
                }
            } finally {
                isVerifyingSession = false
            }
        }
    }

    internal fun applyPendingNarrowIfReady() {
        val hash = pendingNarrowHash ?: return
        val serverUrl = BackgroundSyncPrefs.getSession(applicationContext).serverUrl?.trimEnd('/') ?: return
        val activeUrl = currentUrl ?: ""
        if (isChatSessionAuthenticated && activeUrl.startsWith(serverUrl)) {
            pendingNarrowHash = null
            GeckoRuntimeHolder.navigateToHash(hash)
        }
    }

    private fun loadServerHome() {
        val gs = geckoSession ?: return
        val serverUrl = BackgroundSyncPrefs.getSession(applicationContext).serverUrl?.trimEnd('/') ?: return
        val hash = pendingNarrowHash
        val target = if (hash != null) "$serverUrl/$hash" else "$serverUrl/"
        gs.loadUri(target)
    }

    private fun extractNarrowHash(intent: Intent?): String? {
        intent ?: return null
        val fromExtra = intent.getStringExtra(NativeNotificationRenderer.EXTRA_NARROW_HASH)
        if (!fromExtra.isNullOrBlank()) return fromExtra
        val data = intent.data ?: return null
        if (data.scheme == "zulipweb" && data.host == "narrow") {
            return data.getQueryParameter("hash")?.takeIf { it.isNotBlank() }
        }
        return null
    }

    internal fun formatLoadError(error: WebRequestError): String {
        return when (error.category) {
            WebRequestError.ERROR_CATEGORY_SECURITY -> "Ошибка защищённого соединения (TLS/SSL)"
            WebRequestError.ERROR_CATEGORY_NETWORK -> "Не удалось подключиться к серверу"
            WebRequestError.ERROR_CATEGORY_PROXY -> "Ошибка прокси-подключения"
            else -> "Не удалось загрузить страницу (код ${error.code})"
        }
    }

    internal fun openExternalUri(uri: Uri): Boolean {
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
            true
        } catch (_: Exception) {
            false
        }
    }

    internal fun enqueueAuthenticatedDownload(
        url: String,
        contentDisposition: String,
        mimeType: String,
    ) {
        try {
            val uri = url.toUri()
            val fileName = URLUtil.guessFileName(url, contentDisposition, mimeType)
            val request = DownloadManager.Request(uri).apply {
                setTitle(fileName)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                val cookie = BackgroundSyncPrefs.getCookieHeader(applicationContext)
                if (!cookie.isNullOrBlank()) {
                    addRequestHeader("Cookie", cookie)
                }
            }
            getSystemService(DownloadManager::class.java)?.enqueue(request)
            Toast.makeText(this, "Загрузка: $fileName", Toast.LENGTH_SHORT).show()
        } catch (_: Exception) {
            openExternalUri(url.toUri())
        }
    }

    private fun registerBackNavigation() {
        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    if (offlineOverlay?.isVisible == true) {
                        finish()
                        return
                    }
                    val gs = geckoSession
                    if (gs == null) {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        return
                    }
                    GeckoRuntimeHolder.handleSpaBack { action ->
                        if (isFinishing || isDestroyed) return@handleSpaBack
                        when (action) {
                            GeckoRuntimeHolder.SpaBackAction.HANDLED -> Unit
                            GeckoRuntimeHolder.SpaBackAction.EXIT_APP -> {
                                moveTaskToBack(true)
                            }
                            GeckoRuntimeHolder.SpaBackAction.FALLBACK_BROWSER_BACK -> {
                                if (canGoBack) {
                                    gs.goBack()
                                } else {
                                    moveTaskToBack(true)
                                }
                            }
                        }
                    }
                }
            },
        )
    }

    private fun registerConnectivityWatcher() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                runOnUiThread {
                    if (offlineOverlay?.isVisible == true && geckoSession != null) {
                        offlineOverlay?.visibility = View.GONE
                        geckoSession?.reload()
                    }
                }
            }
        }
        networkCallback = cb
        try {
            cm.registerDefaultNetworkCallback(cb)
        } catch (_: Exception) {
            networkCallback = null
        }
    }

    private fun buildOfflineOverlay(): LinearLayout {
        val d = resources.displayMetrics.density
        val pad = (24 * d).toInt()
        val gap = (12 * d).toInt()

        val overlay = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(ContextCompat.getColor(this@MainActivity, R.color.window_bg))
            setPadding(pad, pad, pad, pad)
            visibility = View.GONE
        }
        val title = TextView(this).apply {
            text = "Нет подключения к серверу"
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, gap)
        }
        offlineReasonText = TextView(this).apply {
            textSize = 14f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, gap * 2)
        }
        val retryBtn = Button(this).apply {
            text = "Повторить"
            setOnClickListener {
                val gs = geckoSession
                if (gs == null) {
                    recreate()
                } else {
                    offlineOverlay?.visibility = View.GONE
                    gs.reload()
                }
            }
        }
        val settingsBtn = Button(this).apply {
            text = "Настройки / Сервер"
            setOnClickListener {
                settingsLauncher.launch(Intent(this@MainActivity, SettingsActivity::class.java))
            }
        }
        overlay.addView(title)
        offlineReasonText?.let { overlay.addView(it) }
        overlay.addView(retryBtn)
        overlay.addView(settingsBtn)
        return overlay
    }

    internal fun maybeAskNotificationPermission() {
        if (hasAskedNotificationPermission) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val granted = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.POST_NOTIFICATIONS,
        ) == PackageManager.PERMISSION_GRANTED
        if (!granted) {
            hasAskedNotificationPermission = true
            permissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    internal fun configureHighRefreshRate() {
        try {
            val dm = getSystemService(DisplayManager::class.java) ?: return
            val display = dm.getDisplay(Display.DEFAULT_DISPLAY) ?: return
            val currentMode = display.mode ?: return
            val bestMode = display.supportedModes
                .filter {
                    it.physicalWidth == currentMode.physicalWidth &&
                        it.physicalHeight == currentMode.physicalHeight
                }
                .maxByOrNull { it.refreshRate }
                ?: currentMode

            if (bestMode.refreshRate > 60.5f) {
                val attrs = window.attributes
                if (attrs.preferredDisplayModeId != bestMode.modeId ||
                    attrs.preferredRefreshRate != bestMode.refreshRate
                ) {
                    attrs.preferredDisplayModeId = bestMode.modeId
                    attrs.preferredRefreshRate = bestMode.refreshRate
                    window.attributes = attrs
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    geckoView?.let { gv ->
                        applySurfaceFrameRateRecursive(gv, bestMode.refreshRate)
                    }
                }
            }
        } catch (_: Throwable) {
            // Best-effort high refresh rate hint.
        }
    }

    private fun applySurfaceFrameRateRecursive(view: View, refreshRate: Float) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        if (view is SurfaceView) {
            Api30SurfaceHelper.apply(view, refreshRate)
            return
        }
        if (view is ViewGroup) {
            for (i in 0 until view.childCount) {
                applySurfaceFrameRateRecursive(view.getChildAt(i), refreshRate)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private object Api30SurfaceHelper {
        private const val TAG_KEY = 0x5A554C50

        fun apply(surfaceView: SurfaceView, refreshRate: Float) {
            val holder = surfaceView.holder
            applyToSurface(holder.surface, refreshRate)
            if (surfaceView.getTag(TAG_KEY) == null) {
                surfaceView.setTag(TAG_KEY, true)
                holder.addCallback(
                    object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) {
                            applyToSurface(h.surface, refreshRate)
                        }

                        override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
                            applyToSurface(h.surface, refreshRate)
                        }

                        override fun surfaceDestroyed(h: SurfaceHolder) = Unit
                    },
                )
            }
        }

        internal fun applyToSurface(surface: Surface?, refreshRate: Float) {
            if (surface == null || !surface.isValid) return
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    Api31SurfaceHelper.setSeamlessFrameRate(surface, refreshRate)
                } else {
                    surface.setFrameRate(refreshRate, Surface.FRAME_RATE_COMPATIBILITY_DEFAULT)
                }
            } catch (_: Throwable) {
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private object Api31SurfaceHelper {
        fun setSeamlessFrameRate(surface: Surface, refreshRate: Float) {
            surface.setFrameRate(
                refreshRate,
                Surface.FRAME_RATE_COMPATIBILITY_DEFAULT,
                Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
            )
        }
    }

    internal class VsyncKeepAliveView(context: Context) : View(context) {
        private var activeUntilUptimeMs: Long = 0L
        private var pulsing: Boolean = false

        fun boost(durationMs: Long) {
            activeUntilUptimeMs = SystemClock.uptimeMillis() + durationMs
            if (!pulsing) {
                pulsing = true
                postInvalidateOnAnimation()
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (SystemClock.uptimeMillis() < activeUntilUptimeMs) {
                canvas.drawColor(0x01000000)
                postInvalidateOnAnimation()
            } else {
                pulsing = false
            }
        }
    }
}
