package com.zulip.webview

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.zulip.webview.background.BackgroundSyncPrefs
import org.chromium.base.CommandLine
import org.chromium.content_public.browser.WebContents
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

object ChromiumEngineHolder {
    private const val CHROMIUM_UA_VERSION = "160.0.8195.35"

    enum class SpaBackAction {
        HANDLED,
        EXIT_APP,
        FALLBACK_BROWSER_BACK,
    }

    interface BridgeListener {
        fun onBridgePageMeta(url: String, csrfToken: String, isChatUi: Boolean)
        fun onBridgeCookiesUpdated(serverUrl: String, cookieHeader: String, csrfCookie: String)
        fun onBridgeMessagesRead(messagesJson: String)
        fun onBridgeAllMessagesRead()
        fun onBridgeNarrowMessagesRead()
        fun onBridgeOpenSettings()
        fun onBridgeOpenExternalUrl(url: String)
        fun onBridgeDownloadUrl(url: String)
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val cdpExecutor = Executors.newSingleThreadExecutor()

    @Volatile
    private var activeWebContentsRef: WeakReference<WebContents>? = null

    @Volatile
    private var cookiesRestoredForProcess: Boolean = false

    @Volatile
    internal var bridgeListener: BridgeListener? = null

    fun isSystemDarkMode(context: Context): Boolean {
        val configDark =
            (context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                Configuration.UI_MODE_NIGHT_YES
        if (configDark) return true
        return try {
            context.getSystemService(UiModeManager::class.java)?.nightMode == UiModeManager.MODE_NIGHT_YES
        } catch (_: Throwable) {
            false
        }
    }

    fun ensureCommandLineInitialized(context: Context) {
        if (CommandLine.isInitialized()) return
        val profileDir = ChromiumCookieHelper.profileDir(context)
        val socketName = ChromiumCookieHelper.devtoolsSocketName(context)
        val mobileUa =
            "Mozilla/5.0 (Linux; Android ${Build.VERSION.RELEASE}; Mobile) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$CHROMIUM_UA_VERSION Mobile Safari/537.36"
        val args = mutableListOf(
            "content_shell",
            "--user-data-dir=${profileDir.absolutePath}",
            "--content-shell-hide-toolbar",
            "--use-mobile-user-agent",
            "--user-agent=$mobileUa",
            "--remote-debugging-socket-name=$socketName",
        )
        if (isSystemDarkMode(context)) {
            args.add("--force-dark-mode")
        }
        CommandLine.init(args.toTypedArray())
    }

    fun syncColorSchemeWithSystem(context: Context, applyLiveViaCdp: Boolean = false) {
        val dark = isSystemDarkMode(context)
        runCatching {
            if (CommandLine.isInitialized()) {
                val cmd = CommandLine.getInstance()
                if (dark) {
                    if (!cmd.hasSwitch("force-dark-mode")) {
                        cmd.appendSwitch("force-dark-mode")
                    }
                } else {
                    if (cmd.hasSwitch("force-dark-mode")) {
                        cmd.removeSwitch("force-dark-mode")
                    }
                }
            }
        }
        if (applyLiveViaCdp) {
            val appCtx = context.applicationContext
            cdpExecutor.execute {
                ChromiumCookieHelper.applyColorSchemeViaCdp(appCtx, dark)
            }
        }
    }

    fun attachWebContents(webContents: WebContents?) {
        activeWebContentsRef = if (webContents != null) WeakReference(webContents) else null
    }

    fun setBridgeListener(listener: BridgeListener?) {
        bridgeListener = listener
    }

    fun pushServerUrl(serverUrl: String?) {
        val normalized = serverUrl?.trimEnd('/') ?: ""
        evaluateJsOnMain(
            "if (window.__zulipSetServerUrl) { window.__zulipSetServerUrl(${JSONObject.quote(normalized)}); }",
        )
    }

    fun pushFontSize(fontSizePx: Int) {
        evaluateJsOnMain(
            "if (window.__zulipApplyFontSize) { window.__zulipApplyFontSize($fontSizePx); }",
        )
    }

    fun setAppInBackground(inBackground: Boolean) {
        evaluateJsOnMain(
            "if (window.__zulipSetAppBackground) { window.__zulipSetAppBackground($inBackground); }",
        )
    }

    fun navigateToHash(hash: String) {
        evaluateJsOnMain(
            "if (window.__zulipNavigateHash) { window.__zulipNavigateHash(${JSONObject.quote(hash)}); }",
        )
    }

    fun handleSpaBack(callback: (SpaBackAction) -> Unit) {
        val wc = activeWebContentsRef?.get()
        if (wc == null || wc.isDestroyed) {
            callback(SpaBackAction.FALLBACK_BROWSER_BACK)
            return
        }
        val completed = AtomicBoolean(false)
        val timeoutRunnable = Runnable {
            if (completed.compareAndSet(false, true)) {
                callback(SpaBackAction.FALLBACK_BROWSER_BACK)
            }
        }
        mainHandler.postDelayed(timeoutRunnable, 250L)

        mainHandler.post {
            try {
                if (wc.isDestroyed) {
                    if (completed.compareAndSet(false, true)) {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        callback(SpaBackAction.FALLBACK_BROWSER_BACK)
                    }
                    return@post
                }
                wc.evaluateJavaScriptForTests(
                    "(window.__zulipHandleSpaBack && window.__zulipHandleSpaBack()) || 'fallback_browser_back'",
                ) { jsonResult ->
                    if (completed.compareAndSet(false, true)) {
                        mainHandler.removeCallbacks(timeoutRunnable)
                        val parsed = decodeJsString(jsonResult)
                        val action = when (parsed) {
                            "handled" -> SpaBackAction.HANDLED
                            "exit_app" -> SpaBackAction.EXIT_APP
                            else -> SpaBackAction.FALLBACK_BROWSER_BACK
                        }
                        callback(action)
                    }
                }
            } catch (_: Throwable) {
                if (completed.compareAndSet(false, true)) {
                    mainHandler.removeCallbacks(timeoutRunnable)
                    callback(SpaBackAction.FALLBACK_BROWSER_BACK)
                }
            }
        }
    }

    fun restoreCookiesBeforeLaunch(context: Context, onReady: () -> Unit) {
        if (cookiesRestoredForProcess) {
            mainHandler.post(onReady)
            return
        }
        val appCtx = context.applicationContext
        cdpExecutor.execute {
            try {
                for (attempt in 0 until 15) {
                    if (ChromiumCookieHelper.restorePersistedCookiesViaCdp(appCtx)) {
                        break
                    }
                    if (attempt < 14) {
                        try {
                            Thread.sleep(50L)
                        } catch (_: InterruptedException) {
                            break
                        }
                    }
                }
            } finally {
                cookiesRestoredForProcess = true
                mainHandler.post(onReady)
            }
        }
    }

    fun requestCookieSync(context: Context) {
        if (!cookiesRestoredForProcess) return
        val appCtx = context.applicationContext
        val serverUrl = BackgroundSyncPrefs.getSession(appCtx).serverUrl?.trimEnd('/') ?: return
        cdpExecutor.execute {
            val result = ChromiumCookieHelper.syncCookiesViaCdp(appCtx, serverUrl)
                ?: ChromiumCookieHelper.readCookiesFromSqlite(appCtx, serverUrl)?.also { sq ->
                    BackgroundSyncPrefs.setCookieHeader(appCtx, sq.cookieHeader)
                    if (sq.csrfCookie.isNotBlank()) {
                        BackgroundSyncPrefs.updateCsrfAndUser(appCtx, csrfToken = sq.csrfCookie)
                    }
                }
            if (result != null) {
                mainHandler.post {
                    bridgeListener?.onBridgeCookiesUpdated(
                        serverUrl = serverUrl,
                        cookieHeader = result.cookieHeader,
                        csrfCookie = result.csrfCookie,
                    )
                }
            }
        }
    }

    fun clearWebCache(context: Context) {
        val appCtx = context.applicationContext
        cdpExecutor.execute {
            ChromiumCookieHelper.clearBrowserCacheViaCdp(appCtx)
        }
    }

    fun clearCookiesForServerChange(context: Context) {
        val appCtx = context.applicationContext
        ChromiumCookieHelper.deleteCookieVault(appCtx)
        cdpExecutor.execute {
            ChromiumCookieHelper.clearAllCookiesViaCdp(appCtx)
        }
    }

    internal fun decodeJsString(jsonResult: String?): String {
        if (jsonResult.isNullOrBlank() || jsonResult == "null") return ""
        val trimmed = jsonResult.trim()
        return if (trimmed.length >= 2 && trimmed.startsWith("\"") && trimmed.endsWith("\"")) {
            trimmed.substring(1, trimmed.length - 1)
        } else {
            trimmed
        }
    }

    private fun evaluateJsOnMain(script: String) {
        val wc = activeWebContentsRef?.get() ?: return
        mainHandler.post {
            try {
                if (!wc.isDestroyed) {
                    wc.evaluateJavaScriptForTests(script, null)
                }
            } catch (_: Throwable) {
            }
        }
    }
}
