package com.zulip.webview

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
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
import com.zulip.webview.background.ZulipPollEngine
import com.zulip.webview.background.ZulipSessionApiClient
import com.zulip.webview.updater.AppUpdateScheduler
import com.zulip.webview.updater.AppUpdateUi
import com.zulip.webview.updater.AppUpdater
import org.chromium.base.library_loader.LibraryLoader
import org.chromium.content_public.browser.BrowserStartupController
import org.chromium.content_public.browser.DeviceUtils
import org.chromium.content_public.browser.GlobalRenderFrameHostId
import org.chromium.content_public.browser.JavascriptInjector
import org.chromium.content_public.browser.LoadUrlParams
import org.chromium.content_public.browser.NavigationHandle
import org.chromium.content_public.browser.Page
import org.chromium.content_public.browser.WebContents
import org.chromium.content_public.browser.WebContentsObserver
import org.chromium.content_shell.Shell
import org.chromium.content_shell.ShellManager
import org.chromium.ui.base.ActivityWindowAndroid
import org.chromium.ui.base.IntentRequestTracker
import org.chromium.url.GURL
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity(), ChromiumEngineHolder.BridgeListener {
    private val verifyExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    internal var shellManager: ShellManager? = null
    private var intentRequestTracker: IntentRequestTracker? = null
    private var windowAndroid: ActivityWindowAndroid? = null
    private var observedWebContents: WebContents? = null
    private var webContentsObserver: WebContentsObserver? = null

    internal var progressBar: ProgressBar? = null
    internal var offlineOverlay: LinearLayout? = null
    internal var offlineReasonText: TextView? = null

    internal var currentUrl: String? = null
    internal var isChatSessionAuthenticated: Boolean = false
    private var isCurrentPageError: Boolean = false
    private var isVerifyingSession: Boolean = false
    private var isBrowserStarted: Boolean = false
    private var pendingNarrowHash: String? = null
    private var hasAskedNotificationPermission: Boolean = false
    private var networkCallback: ConnectivityManager.NetworkCallback? = null
    internal var pendingInstallApkFile: File? = null
    private val isCheckingUpdate = AtomicBoolean(false)
    private var lastPromptedUpdateTagInSession: String? = null
    private var pendingOpenUpdateDialog: Boolean = false

    private val cachedBridgeScript: String by lazy {
        try {
            assets.open("zulip_bridge.js").bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (_: Throwable) {
            ""
        }
    }

    internal val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { result ->
        if (result.resultCode == SettingsActivity.RESULT_RELOAD_WEB_CACHE) {
            ChromiumEngineHolder.clearWebCache(applicationContext)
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
        pendingOpenUpdateDialog = intent?.getBooleanExtra(AppUpdater.EXTRA_OPEN_UPDATE_DIALOG, false) == true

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

        val chromiumReady = initChromiumEngine(root, savedInstanceState)
        if (!chromiumReady) {
            overlay.visibility = View.VISIBLE
        }

        root.addView(pb)
        root.addView(overlay)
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
        AppUpdateScheduler.syncSchedule(applicationContext)
    }

    private fun initChromiumEngine(root: FrameLayout, savedInstanceState: Bundle?): Boolean {
        return try {
            ChromiumEngineHolder.ensureCommandLineInitialized(this)
            ChromiumEngineHolder.syncColorSchemeWithSystem(this, applyLiveViaCdp = false)
            ChromiumEngineHolder.setBridgeListener(this)
            DeviceUtils.updateDeviceSpecificUserAgentSwitch(this)
            LibraryLoader.getInstance().ensureInitialized()

            val sm = ShellManager(this, null).apply {
                layoutParams = FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT,
                )
            }
            shellManager = sm
            root.addView(sm)

            val tracker = IntentRequestTracker.createFromActivity(this)
            intentRequestTracker = tracker
            val win = ActivityWindowAndroid(this, true, tracker, null, true)
            windowAndroid = win
            tracker.restoreInstanceState(savedInstanceState)
            sm.setWindow(win)

            sm.contentViewRenderView?.let { renderView ->
                renderView.setSurfaceViewBackgroundColor(ContextCompat.getColor(this, R.color.window_bg))
                renderView.surfaceView?.let { sv ->
                    win.setAnimationPlaceholderView(sv)
                }
            }

            sm.setOnHierarchyChangeListener(
                object : ViewGroup.OnHierarchyChangeListener {
                    override fun onChildViewAdded(parent: View?, child: View?) {
                        if (child is Shell) {
                            attachToShell(child)
                        }
                    }

                    override fun onChildViewRemoved(parent: View?, child: View?) = Unit
                },
            )

            val controller = BrowserStartupController.getInstance()
            if (controller.isFullBrowserStarted) {
                onBrowserStartupComplete()
            } else {
                controller.startBrowserProcessesAsync(
                    1, // LibraryProcessType.PROCESS_BROWSER
                    true,
                    false,
                    false,
                    object : BrowserStartupController.StartupCallback {
                        override fun onSuccess(metrics: BrowserStartupController.StartupMetrics?) {
                            if (!isFinishing && !isDestroyed) {
                                onBrowserStartupComplete()
                            }
                        }

                        override fun onFailure() {
                            if (!isFinishing && !isDestroyed) {
                                offlineReasonText?.text = "Не удалось запустить движок Chromium"
                                offlineOverlay?.visibility = View.VISIBLE
                            }
                        }
                    },
                )
            }
            true
        } catch (t: Throwable) {
            android.util.Log.e("ZulipChromium", "Chromium init failed", t)
            shellManager = null
            windowAndroid = null
            intentRequestTracker = null
            offlineReasonText?.text =
                "Движок Chromium недоступен на этом устройстве: ${t.localizedMessage ?: t.javaClass.simpleName}"
            false
        }
    }

    internal fun onBrowserStartupComplete() {
        isBrowserStarted = true
        val sm = shellManager ?: return
        val targetUrl = buildInitialTargetUrl() ?: return
        ChromiumEngineHolder.restoreCookiesBeforeLaunch(applicationContext) {
            if (isFinishing || isDestroyed) return@restoreCookiesBeforeLaunch
            val activeSm = shellManager ?: return@restoreCookiesBeforeLaunch
            activeSm.launchShell(targetUrl)
            activeSm.activeShell?.let { attachToShell(it) }
        }
    }

    internal fun attachToShell(shell: Shell) {
        hideShellToolbar(shell)
        configureHighRefreshRate()

        val wc = shell.webContents ?: return
        if (wc === observedWebContents) return

        webContentsObserver?.observe(null)
        observedWebContents = wc
        ChromiumEngineHolder.attachWebContents(wc)

        try {
            JavascriptInjector.fromWebContents(wc).addPossiblyUnsafeInterface(
                ZulipNativeBridge(),
                "ZulipNative",
                JavascriptInterface::class.java,
            )
        } catch (_: Throwable) {
        }

        webContentsObserver = object : WebContentsObserver(wc) {
            override fun loadProgressChanged(progress: Float) {
                val pct = (progress * 100f).toInt().coerceIn(0, 100)
                progressBar?.progress = pct
                progressBar?.visibility = if (pct in 1..99) View.VISIBLE else View.GONE
            }

            override fun didStartNavigationInPrimaryMainFrame(navigationHandle: NavigationHandle) {
                handleNavigationEvent(wc, navigationHandle)
            }

            override fun didRedirectNavigation(navigationHandle: NavigationHandle) {
                handleNavigationEvent(wc, navigationHandle)
            }

            override fun didFinishNavigationInPrimaryMainFrame(navigationHandle: NavigationHandle) {
                val url = navigationHandle.url?.spec ?: ""
                if (url.isNotBlank() && !navigationHandle.isErrorPage) {
                    currentUrl = url
                    if (url.startsWith("http")) {
                        ChromiumEngineHolder.requestCookieSync(applicationContext)
                    }
                }
                if (navigationHandle.isDownload) {
                    scheduleInternalDownloadsExport()
                }
            }

            override fun primaryMainDocumentElementAvailable() {
                injectBridgeIfServerHost(wc)
            }

            override fun didFinishLoadInPrimaryMainFrame(
                page: Page?,
                rfhId: GlobalRenderFrameHostId?,
                url: GURL?,
                isKnownValid: Boolean,
                rfhLifecycleState: Int,
            ) {
                injectBridgeIfServerHost(wc)
                ChromiumEngineHolder.syncColorSchemeWithSystem(this@MainActivity, applyLiveViaCdp = true)
            }

            override fun didStopLoading(url: GURL?, isKnownValid: Boolean) {
                progressBar?.visibility = View.GONE
                val spec = url?.spec ?: wc.visibleUrl?.spec ?: ""
                if (spec.isNotBlank()) {
                    currentUrl = spec
                }
                if (!isCurrentPageError) {
                    offlineOverlay?.visibility = View.GONE
                    injectBridgeIfServerHost(wc)
                    ChromiumEngineHolder.requestCookieSync(applicationContext)
                    mainHandler.postDelayed(
                        {
                            if (!isFinishing && !isDestroyed) {
                                ChromiumEngineHolder.requestCookieSync(applicationContext)
                            }
                        },
                        2_000L,
                    )
                    verifySessionIfNeeded()
                    applyPendingNarrowIfReady()
                }
            }

            override fun didFailLoad(
                isInPrimaryMainFrame: Boolean,
                errorCode: Int,
                failingUrl: GURL?,
                rfhLifecycleState: Int,
            ) {
                if (!isInPrimaryMainFrame) return
                // -3 is net::ERR_ABORTED (normal during redirects / SPA cancellations).
                if (errorCode == -3) return
                isCurrentPageError = true
                offlineReasonText?.text = formatChromiumError(errorCode)
                offlineOverlay?.visibility = View.VISIBLE
            }

            override fun primaryMainFrameRenderProcessGone(terminationStatus: Int) {
                if (!wc.isDestroyed) {
                    wc.navigationController.reload(true)
                }
            }
        }

        injectBridgeIfServerHost(wc)
    }

    internal fun handleNavigationEvent(wc: WebContents, nav: NavigationHandle) {
        if (!nav.isInPrimaryMainFrame) return
        val url = nav.url?.spec ?: return
        if (url.isBlank()) return

        isCurrentPageError = false
        val serverUrl = BackgroundSyncPrefs.getSession(applicationContext).serverUrl
        if (ZulipNavigationPolicy.isZulipAuthUrl(url, serverUrl)) {
            isChatSessionAuthenticated = false
        }

        val uri = runCatching { url.toUri() }.getOrNull() ?: return
        val external = ZulipNavigationPolicy.shouldOpenExternally(
            targetUri = uri,
            isRedirect = nav.isRedirect,
            serverUrl = serverUrl,
            currentUrl = currentUrl,
            triggerUrl = null,
            isChatSessionAuthenticated = isChatSessionAuthenticated,
        )
        if (external) {
            wc.stop()
            openExternalUri(uri)
            return
        }
        currentUrl = url
    }

    internal fun injectBridgeIfServerHost(wc: WebContents) {
        if (wc.isDestroyed) return
        val serverUrl = BackgroundSyncPrefs.getSession(applicationContext).serverUrl?.trimEnd('/') ?: return
        val activeSpec = wc.visibleUrl?.spec?.takeIf { it.isNotBlank() }
            ?: wc.lastCommittedUrl?.spec
            ?: currentUrl
            ?: return
        if (!isSameHostAsServer(activeSpec, serverUrl)) return
        val script = cachedBridgeScript
        if (script.isBlank()) return

        val fontSizePx = BackgroundSyncPrefs.getSettings(applicationContext).webFontSizePx
        val appInBackground = !BackgroundSyncPrefs.getStatus(applicationContext).isAppInForeground
        val initPrefix =
            "window.__zulipBridgeInitConfig = { serverUrl: ${JSONObject.quote(serverUrl)}, fontSizePx: $fontSizePx, appInBackground: $appInBackground };\n"
        try {
            wc.evaluateJavaScriptForTests(initPrefix + script, null)
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("DiscouragedApi")
    private fun hideShellToolbar(shell: Shell) {
        val toolbarId = resources.getIdentifier("toolbar", "id", packageName)
        if (toolbarId != 0) {
            shell.findViewById<View>(toolbarId)?.visibility = View.GONE
        }
    }

    internal fun isSameHostAsServer(url: String?, serverUrl: String?): Boolean {
        if (url.isNullOrBlank() || serverUrl.isNullOrBlank()) return false
        val targetHost = runCatching { url.toUri().host }.getOrNull() ?: return false
        val serverHost = runCatching { serverUrl.toUri().host }.getOrNull() ?: return false
        return targetHost.equals(serverHost, ignoreCase = true)
    }

    internal fun activeWebContents(): WebContents? {
        val wc = shellManager?.activeShell?.webContents ?: observedWebContents
        return if (wc != null && !wc.isDestroyed) wc else null
    }

    private fun buildInitialTargetUrl(): String? {
        val serverUrl = BackgroundSyncPrefs.getSession(applicationContext).serverUrl?.trimEnd('/') ?: return null
        val hash = pendingNarrowHash
        return if (hash != null) "$serverUrl/$hash" else "$serverUrl/"
    }

    private fun loadServerHome() {
        val target = buildInitialTargetUrl() ?: return
        val wc = activeWebContents()
        if (wc != null) {
            wc.navigationController.loadUrl(LoadUrlParams(target))
        } else if (isBrowserStarted) {
            shellManager?.launchShell(target)
            shellManager?.activeShell?.let { attachToShell(it) }
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        intentRequestTracker?.onActivityResult(requestCode, resultCode, data)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        intentRequestTracker?.saveInstanceState(outState)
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
        if (intent.getBooleanExtra(AppUpdater.EXTRA_OPEN_UPDATE_DIALOG, false)) {
            intent.removeExtra(AppUpdater.EXTRA_OPEN_UPDATE_DIALOG)
            openUpdateDialogFromNotification()
        }
        val hash = extractNarrowHash(intent) ?: return
        val base = serverUrl.trimEnd('/')
        val activeUrl = currentUrl ?: ""
        if (activeUrl.startsWith(base)) {
            ChromiumEngineHolder.navigateToHash(hash)
        } else {
            pendingNarrowHash = hash
            activeWebContents()?.navigationController?.loadUrl(LoadUrlParams("$base/$hash"))
        }
    }

    override fun onStart() {
        super.onStart()
        BackgroundSyncPrefs.setAppInForeground(applicationContext, true)
        ZulipBackgroundScheduler.cancelAlarmOnly(applicationContext)
        activeWebContents()?.updateWebContentsVisibility(2) // Visibility.VISIBLE
        ChromiumEngineHolder.setAppInBackground(false)
        ChromiumEngineHolder.requestCookieSync(applicationContext)
        reconcileActiveNotificationsAsync()
        if (pendingOpenUpdateDialog) {
            pendingOpenUpdateDialog = false
            intent?.removeExtra(AppUpdater.EXTRA_OPEN_UPDATE_DIALOG)
            openUpdateDialogFromNotification()
        } else {
            maybeCheckForAppUpdateInBackground()
        }
    }

    override fun onResume() {
        super.onResume()
        configureHighRefreshRate()
        ChromiumEngineHolder.syncColorSchemeWithSystem(this, applyLiveViaCdp = true)
        val pendingFile = pendingInstallApkFile
        if (pendingFile != null && AppUpdater.canInstallPackages(this)) {
            pendingInstallApkFile = null
            if (pendingFile.exists()) {
                AppUpdater.launchApkInstaller(this, pendingFile)
            }
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        shellManager?.contentViewRenderView?.setSurfaceViewBackgroundColor(
            ContextCompat.getColor(this, R.color.window_bg),
        )
        ChromiumEngineHolder.syncColorSchemeWithSystem(this, applyLiveViaCdp = true)
    }

    override fun onStop() {
        super.onStop()
        ChromiumEngineHolder.requestCookieSync(applicationContext)
        ChromiumEngineHolder.setAppInBackground(true)
        activeWebContents()?.updateWebContentsVisibility(0) // Visibility.HIDDEN
        BackgroundSyncPrefs.setAppInForeground(applicationContext, false)
        ZulipBackgroundScheduler.scheduleNext(applicationContext)
    }

    override fun onDestroy() {
        ChromiumEngineHolder.setBridgeListener(null)
        ChromiumEngineHolder.attachWebContents(null)
        networkCallback?.let { cb ->
            try {
                getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(cb)
            } catch (_: Throwable) {
            }
        }
        networkCallback = null
        try {
            webContentsObserver?.observe(null)
        } catch (_: Throwable) {
        }
        webContentsObserver = null
        observedWebContents = null
        try {
            shellManager?.activeShell?.close()
        } catch (_: Throwable) {
        }
        try {
            shellManager?.destroy()
        } catch (_: Throwable) {
        }
        shellManager = null
        try {
            windowAndroid?.destroy()
        } catch (_: Throwable) {
        }
        windowAndroid = null
        intentRequestTracker = null
        verifyExecutor.shutdown()
        super.onDestroy()
    }

    internal inner class ZulipNativeBridge {
        private fun isTrustedOrigin(): Boolean {
            val serverUrl = BackgroundSyncPrefs.getSession(applicationContext).serverUrl ?: return false
            val activeUrl = activeWebContents()?.visibleUrl?.spec?.takeIf { it.isNotBlank() }
                ?: activeWebContents()?.lastCommittedUrl?.spec
                ?: currentUrl
            return isSameHostAsServer(activeUrl, serverUrl)
        }

        @JavascriptInterface
        fun onPageMeta(url: String?, csrf: String?, isChatUi: Boolean) {
            mainHandler.post {
                if (isFinishing || isDestroyed || !isTrustedOrigin()) return@post
                onBridgePageMeta(url ?: "", csrf ?: "", isChatUi)
            }
        }

        @JavascriptInterface
        fun onMessagesRead(messagesJson: String?) {
            if (messagesJson.isNullOrBlank()) return
            mainHandler.post {
                if (isFinishing || isDestroyed || !isTrustedOrigin()) return@post
                onBridgeMessagesRead(messagesJson)
            }
        }

        @JavascriptInterface
        fun onAllMessagesRead() {
            mainHandler.post {
                if (isFinishing || isDestroyed || !isTrustedOrigin()) return@post
                onBridgeAllMessagesRead()
            }
        }

        @JavascriptInterface
        fun onNarrowMessagesRead() {
            mainHandler.post {
                if (isFinishing || isDestroyed || !isTrustedOrigin()) return@post
                onBridgeNarrowMessagesRead()
            }
        }

        @JavascriptInterface
        fun onWebFontSizeChanged(fontSizePx: Int) {
            if (fontSizePx !in 12..24) return
            mainHandler.post {
                if (isFinishing || isDestroyed || !isTrustedOrigin()) return@post
                val current = BackgroundSyncPrefs.getSettings(applicationContext)
                if (current.webFontSizePx != fontSizePx) {
                    BackgroundSyncPrefs.saveSettings(
                        applicationContext,
                        current.copy(webFontSizePx = fontSizePx),
                    )
                }
            }
        }

        @JavascriptInterface
        fun openSettings() {
            mainHandler.post {
                if (isFinishing || isDestroyed || !isTrustedOrigin()) return@post
                onBridgeOpenSettings()
            }
        }

        @JavascriptInterface
        fun onLinkClicked(url: String?, isDownload: Boolean) {
            if (url.isNullOrBlank()) return
            mainHandler.post {
                if (isFinishing || isDestroyed || !isTrustedOrigin()) return@post
                if (isDownload) {
                    onBridgeDownloadUrl(url)
                } else {
                    onBridgeOpenExternalUrl(url)
                }
            }
        }

        @JavascriptInterface
        fun onWindowOpen(url: String?) {
            if (url.isNullOrBlank()) return
            mainHandler.post {
                if (isFinishing || isDestroyed || !isTrustedOrigin()) return@post
                val parsed = runCatching { url.toUri() }.getOrNull() ?: return@post
                val serverUrl = BackgroundSyncPrefs.getSession(applicationContext).serverUrl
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
                    activeWebContents()?.navigationController?.loadUrl(LoadUrlParams(url))
                }
            }
        }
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
            reconcileActiveNotificationsAsync()
        }
        ChromiumEngineHolder.requestCookieSync(appCtx)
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
                val id = arr.optInt(i, -1)
                if (id > 0) ids.add(id)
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
        }
    }

    override fun onBridgeAllMessagesRead() {
        val appCtx = applicationContext
        val session = BackgroundSyncPrefs.getSession(appCtx)
        val serverUrl = session.serverUrl ?: return
        val userId = session.userId
        if (userId <= 0) return
        NativeNotificationRenderer(appCtx).removeReadNotifications(
            realmUrl = serverUrl,
            userId = userId,
            readMessageIds = emptySet(),
            readAll = true,
        )
    }

    override fun onBridgeNarrowMessagesRead() {
        reconcileActiveNotificationsAsync()
    }

    internal fun reconcileActiveNotificationsAsync() {
        val appCtx = applicationContext
        val session = BackgroundSyncPrefs.getSession(appCtx)
        val serverUrl = session.serverUrl
        val userId = session.userId
        if (serverUrl.isNullOrBlank() || userId <= 0) return
        if (!NativeNotificationRenderer(appCtx).hasActiveNotificationsForAccount(serverUrl, userId)) {
            return
        }
        try {
            verifyExecutor.execute {
                ZulipPollEngine.reconcileActiveNotifications(appCtx)
            }
        } catch (_: Throwable) {
        }
    }

    override fun onBridgeOpenSettings() {
        settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
    }

    override fun onBridgeOpenExternalUrl(url: String) {
        val uri = runCatching { url.toUri() }.getOrNull() ?: return
        openExternalUri(uri)
    }

    override fun onBridgeDownloadUrl(url: String) {
        enqueueAuthenticatedDownload(url, "", "")
    }

    private fun openUpdateDialogFromNotification() {
        val appCtx = applicationContext
        AppUpdater.cancelUpdateNotification(appCtx)
        val cached = AppUpdater.getValidPendingRelease(appCtx)
        if (cached != null) {
            lastPromptedUpdateTagInSession = cached.tagName
            AppUpdateUi.showUpdateDialog(
                activity = this,
                release = cached,
                allowSkip = true,
            ) { file ->
                installOrRequestPermission(file)
            }
            return
        }
        if (!isCheckingUpdate.compareAndSet(false, true)) return
        verifyExecutor.execute {
            try {
                val result = AppUpdater.checkLatestRelease(appCtx, forceApiRefresh = true)
                if (result is AppUpdater.CheckResult.UpdateAvailable) {
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            lastPromptedUpdateTagInSession = result.release.tagName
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
            } finally {
                isCheckingUpdate.set(false)
            }
        }
    }

    internal fun maybeCheckForAppUpdateInBackground() {
        val appCtx = applicationContext
        val prefs = BackgroundSyncPrefs.getUpdatePrefs(appCtx)
        if (!prefs.autoCheckEnabled) return

        if (!AppUpdater.shouldAutoCheckNow(prefs, intervalMs = AppUpdater.FOREGROUND_CHECK_INTERVAL_MS)) {
            val pending = AppUpdater.getValidPendingRelease(appCtx)
            if (pending != null &&
                pending.tagName != prefs.skippedTag &&
                pending.tagName != lastPromptedUpdateTagInSession
            ) {
                lastPromptedUpdateTagInSession = pending.tagName
                AppUpdater.cancelUpdateNotification(appCtx)
                AppUpdateUi.showUpdateDialog(
                    activity = this,
                    release = pending,
                    allowSkip = true,
                ) { file ->
                    installOrRequestPermission(file)
                }
            }
            return
        }

        if (!isCheckingUpdate.compareAndSet(false, true)) return
        verifyExecutor.execute {
            try {
                val result = AppUpdater.checkLatestRelease(appCtx)
                if (result is AppUpdater.CheckResult.UpdateAvailable) {
                    val latestPrefs = BackgroundSyncPrefs.getUpdatePrefs(appCtx)
                    if (result.release.tagName != latestPrefs.skippedTag) {
                        runOnUiThread {
                            if (!isFinishing && !isDestroyed &&
                                lastPromptedUpdateTagInSession != result.release.tagName
                            ) {
                                lastPromptedUpdateTagInSession = result.release.tagName
                                AppUpdater.cancelUpdateNotification(appCtx)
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
            } finally {
                isCheckingUpdate.set(false)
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
                        reconcileActiveNotificationsAsync()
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
            ChromiumEngineHolder.navigateToHash(hash)
        }
    }

    internal fun scheduleInternalDownloadsExport() {
        mainHandler.postDelayed(
            {
                verifyExecutor.execute {
                    exportCompletedInternalDownloads()
                }
            },
            1_500L,
        )
    }

    private fun exportCompletedInternalDownloads() {
        val dir = ChromiumCookieHelper.downloadsDir(applicationContext)
        if (!dir.isDirectory) return
        val files = dir.listFiles()?.filter {
            it.isFile && !it.name.endsWith(".crdownload") && !it.name.startsWith(".")
        }.orEmpty()
        for (file in files) {
            try {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, file.name)
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS)
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { out ->
                        file.inputStream().use { input -> input.copyTo(out) }
                    }
                    val savedName = file.name
                    file.delete()
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            Toast.makeText(this, "Сохранено в Загрузки: $savedName", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            } catch (_: Throwable) {
            }
        }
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

    internal fun formatChromiumError(errorCode: Int): String {
        return when (errorCode) {
            -106 -> "Нет подключения к интернету"
            -105 -> "Не удалось найти адрес сервера (DNS)"
            -102, -104, -109 -> "Сервер не отвечает"
            -118 -> "Превышено время ожидания ответа сервера"
            -200, -201, -202, -207 -> "Ошибка защищённого соединения (TLS/SSL)"
            else -> "Не удалось загрузить страницу (код $errorCode)"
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
                    val wc = activeWebContents()
                    if (wc == null) {
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                        return
                    }
                    ChromiumEngineHolder.handleSpaBack { action ->
                        if (isFinishing || isDestroyed) return@handleSpaBack
                        when (action) {
                            ChromiumEngineHolder.SpaBackAction.HANDLED -> Unit
                            ChromiumEngineHolder.SpaBackAction.EXIT_APP -> {
                                moveTaskToBack(true)
                            }
                            ChromiumEngineHolder.SpaBackAction.FALLBACK_BROWSER_BACK -> {
                                val nav = wc.navigationController
                                if (nav.canGoBack()) {
                                    nav.goBack()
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
                    if (offlineOverlay?.isVisible == true) {
                        val wc = activeWebContents()
                        if (wc != null) {
                            isCurrentPageError = false
                            offlineOverlay?.visibility = View.GONE
                            wc.navigationController.reload(true)
                        }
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
                val wc = activeWebContents()
                if (wc == null) {
                    recreate()
                } else {
                    isCurrentPageError = false
                    offlineOverlay?.visibility = View.GONE
                    wc.navigationController.reload(true)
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
                    shellManager?.let { sm ->
                        applySurfaceFrameRateRecursive(sm, bestMode.refreshRate)
                    }
                }
            }
        } catch (_: Throwable) {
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
}
