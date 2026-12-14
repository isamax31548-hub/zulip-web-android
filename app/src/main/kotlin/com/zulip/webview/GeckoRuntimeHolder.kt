package com.zulip.webview

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.zulip.webview.background.BackgroundSyncPrefs
import org.json.JSONObject
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

object GeckoRuntimeHolder {
    private const val EXTENSION_LOCATION = "resource://android/assets/zulip_bridge/"
    private const val EXTENSION_ID = "zulip-bridge@zulipmobile.webview"
    private const val NATIVE_APP_NAME = "zulipBridge"

    enum class SpaBackAction {
        HANDLED,
        EXIT_APP,
        FALLBACK_BROWSER_BACK,
    }

    interface BridgeListener {
        fun onBridgePageMeta(url: String, csrfToken: String, isChatUi: Boolean)
        fun onBridgeCookiesUpdated(serverUrl: String, cookieHeader: String, csrfCookie: String)
        fun onBridgeMessagesRead(messagesJson: String)
        fun onBridgeOpenSettings()
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    internal val pendingSpaBackCallbacks = ConcurrentHashMap<String, (SpaBackAction) -> Unit>()

    @Volatile
    private var runtime: GeckoRuntime? = null

    @Volatile
    internal var bridgePort: WebExtension.Port? = null

    @Volatile
    internal var bridgeListener: BridgeListener? = null

    @Volatile
    private var appContextRef: Context? = null

    @Synchronized
    fun getOrCreate(context: Context): GeckoRuntime {
        val appCtx = context.applicationContext
        appContextRef = appCtx
        runtime?.let { return it }

        val settings = GeckoRuntimeSettings.Builder()
            .preferredColorScheme(GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM)
            .enterpriseRootsEnabled(true)
            .loginAutofillEnabled(true)
            .extensionsWebAPIEnabled(true)
            .consoleOutput(false)
            .apply {
                ensureGeckoConfigFile(appCtx)?.let { configFilePath(it) }
            }
            .build()

        val created = GeckoRuntime.create(appCtx, settings)
        runtime = created
        installBuiltInExtension(created, appCtx)
        return created
    }

    fun setBridgeListener(listener: BridgeListener?) {
        bridgeListener = listener
    }

    fun pushServerUrl(serverUrl: String?) {
        val normalized = serverUrl?.trimEnd('/') ?: ""
        val fontSizePx = appContextRef?.let {
            BackgroundSyncPrefs.getSettings(it).webFontSizePx
        } ?: BackgroundSyncPrefs.DEFAULT_WEB_FONT_SIZE_PX
        sendPortMessage(
            JSONObject().apply {
                put("type", "setServerUrl")
                put("serverUrl", normalized)
                put("fontSizePx", fontSizePx)
            },
        )
    }

    fun pushFontSize(fontSizePx: Int) {
        sendPortMessage(
            JSONObject().apply {
                put("type", "setFontSize")
                put("fontSizePx", fontSizePx)
            },
        )
    }

    fun requestCookieSync() {
        sendPortMessage(
            JSONObject().apply {
                put("type", "syncCookies")
            },
        )
    }

    fun navigateToHash(hash: String) {
        sendPortMessage(
            JSONObject().apply {
                put("type", "navigateHash")
                put("hash", hash)
            },
        )
    }

    fun handleSpaBack(callback: (SpaBackAction) -> Unit) {
        val port = bridgePort
        if (port == null) {
            callback(SpaBackAction.FALLBACK_BROWSER_BACK)
            return
        }
        val reqId = UUID.randomUUID().toString()
        pendingSpaBackCallbacks[reqId] = callback
        mainHandler.postDelayed(
            {
                val cb = pendingSpaBackCallbacks.remove(reqId)
                cb?.invoke(SpaBackAction.FALLBACK_BROWSER_BACK)
            },
            250L,
        )
        try {
            port.postMessage(
                JSONObject().apply {
                    put("type", "handleSpaBack")
                    put("requestId", reqId)
                },
            )
        } catch (_: Throwable) {
            val cb = pendingSpaBackCallbacks.remove(reqId)
            cb?.invoke(SpaBackAction.FALLBACK_BROWSER_BACK)
        }
    }

    fun clearWebCache(context: Context) {
        try {
            val rt = runtime ?: getOrCreate(context)
            rt.storageController.clearData(StorageController.ClearFlags.ALL_CACHES)
        } catch (_: Throwable) {
        }
    }

    private fun installBuiltInExtension(rt: GeckoRuntime, appCtx: Context) {
        try {
            rt.webExtensionController
                .ensureBuiltIn(EXTENSION_LOCATION, EXTENSION_ID)
                .accept { extension ->
                    mainHandler.post {
                        extension?.setMessageDelegate(
                            object : WebExtension.MessageDelegate {
                                override fun onConnect(port: WebExtension.Port) {
                                    bridgePort = port
                                    port.setDelegate(
                                        object : WebExtension.PortDelegate {
                                            override fun onPortMessage(
                                                message: Any,
                                                p: WebExtension.Port,
                                            ) {
                                                handleIncomingPortMessage(appCtx, message)
                                            }

                                            override fun onDisconnect(p: WebExtension.Port) {
                                                if (bridgePort === p) {
                                                    bridgePort = null
                                                }
                                            }
                                        },
                                    )
                                    val currentServer = BackgroundSyncPrefs.getSession(appCtx).serverUrl
                                    pushServerUrl(currentServer)
                                }

                                override fun onMessage(
                                    nativeApp: String,
                                    message: Any,
                                    sender: WebExtension.MessageSender,
                                ): GeckoResult<Any>? = null
                            },
                            NATIVE_APP_NAME,
                        )
                    }
                }
        } catch (_: Throwable) {
        }
    }

    internal fun handleIncomingPortMessage(appCtx: Context, message: Any) {
        val obj = message as? JSONObject ?: return
        when (obj.optString("type")) {
            "cookies" -> {
                val serverUrl = obj.optString("serverUrl", "")
                val cookieHeader = obj.optString("cookieHeader", "")
                val csrfCookie = obj.optString("csrfCookie", "")
                val configured = BackgroundSyncPrefs.getSession(appCtx).serverUrl?.trimEnd('/') ?: ""
                if (configured.isNotEmpty() && serverUrl.trimEnd('/') == configured) {
                    BackgroundSyncPrefs.setCookieHeader(appCtx, cookieHeader)
                    if (csrfCookie.isNotBlank()) {
                        BackgroundSyncPrefs.updateCsrfAndUser(appCtx, csrfToken = csrfCookie)
                    }
                    mainHandler.post {
                        bridgeListener?.onBridgeCookiesUpdated(serverUrl, cookieHeader, csrfCookie)
                    }
                }
            }

            "pageMeta" -> {
                val url = obj.optString("url", "")
                val csrf = obj.optString("csrf", "")
                val isChatUi = obj.optBoolean("isChatUi", false)
                mainHandler.post {
                    bridgeListener?.onBridgePageMeta(url, csrf, isChatUi)
                }
            }

            "messagesRead" -> {
                val msgs = obj.optString("messages", "")
                if (msgs.isNotEmpty()) {
                    mainHandler.post {
                        bridgeListener?.onBridgeMessagesRead(msgs)
                    }
                }
            }

            "openSettings" -> {
                mainHandler.post {
                    bridgeListener?.onBridgeOpenSettings()
                }
            }

            "webFontSizeChanged" -> {
                val px = obj.optInt("fontSizePx", -1)
                if (px in 12..24) {
                    val current = BackgroundSyncPrefs.getSettings(appCtx)
                    if (current.webFontSizePx != px) {
                        BackgroundSyncPrefs.saveSettings(appCtx, current.copy(webFontSizePx = px))
                    }
                }
            }

            "spaBackResult" -> {
                val reqId = obj.optString("requestId", "")
                val action = when (obj.optString("action", "")) {
                    "handled" -> SpaBackAction.HANDLED
                    "exit_app" -> SpaBackAction.EXIT_APP
                    else -> SpaBackAction.FALLBACK_BROWSER_BACK
                }
                if (reqId.isNotEmpty()) {
                    val cb = pendingSpaBackCallbacks.remove(reqId)
                    if (cb != null) {
                        mainHandler.post { cb.invoke(action) }
                    }
                }
            }
        }
    }

    private fun ensureGeckoConfigFile(appCtx: Context): String? {
        return try {
            val file = File(appCtx.filesDir, "geckoview-config.yaml")
            val yaml = """
                prefs:
                  apz.y_skate_size_multiplier: "4.0"
                  apz.y_stationary_size_multiplier: "3.5"
                  apz.y_skate_highmem_adjust: "1.0"
                  apz.danger_zone_y: 400
                  apz.min_skate_speed: "0.5"
                  gfx.webrender.picture-tile-height: 1024
                  gfx.webrender.enable-low-priority-pool: true
            """.trimIndent() + "\n"
            if (!file.exists() || file.readText() != yaml) {
                file.writeText(yaml)
            }
            file.absolutePath
        } catch (_: Throwable) {
            null
        }
    }

    private fun sendPortMessage(payload: JSONObject) {
        val port = bridgePort ?: return
        try {
            port.postMessage(payload)
        } catch (_: Throwable) {
        }
    }
}
