package com.zulip.webview

import android.net.Uri
import androidx.core.net.toUri
import java.util.Locale

object ZulipNavigationPolicy {
    private val IN_APP_SCHEMES = setOf(
        "about",
        "data",
        "blob",
        "javascript",
        "moz-extension",
        "resource",
    )

    private val AUTH_PATH_PREFIXES = listOf(
        "/login",
        "/accounts/",
        "/complete/",
        "/register",
        "/saml",
        "/oidc",
        "/oauth",
    )

    fun isZulipAuthUrl(url: String?, serverUrl: String?): Boolean {
        if (url.isNullOrBlank() || serverUrl.isNullOrBlank()) return false
        val serverHost = runCatching { serverUrl.toUri().host }.getOrNull() ?: return false
        val parsed = runCatching { url.toUri() }.getOrNull() ?: return false
        if (!parsed.host.equals(serverHost, ignoreCase = true)) return false
        val path = (parsed.path ?: "").lowercase(Locale.ROOT)
        return AUTH_PATH_PREFIXES.any { path.startsWith(it) }
    }

    fun shouldOpenExternally(
        targetUri: Uri,
        isRedirect: Boolean,
        serverUrl: String?,
        currentUrl: String?,
        triggerUrl: String?,
        isChatSessionAuthenticated: Boolean,
    ): Boolean {
        val scheme = targetUri.scheme?.lowercase(Locale.ROOT) ?: return false
        if (scheme in IN_APP_SCHEMES) return false
        if (scheme != "http" && scheme != "https") return true

        val serverHost = runCatching { (serverUrl ?: "").toUri().host }.getOrNull() ?: return false
        if (targetUri.host.equals(serverHost, ignoreCase = true)) return false

        // Keep HTTP 3xx redirects inside the app (e.g., Zulip -> Keycloak OIDC/SAML or uploads -> S3).
        if (isRedirect) return false

        // Before an authenticated Zulip chat session is established, keep all SSO/IdP flows in-app.
        if (!isChatSessionAuthenticated) return false

        val originUrl = currentUrl?.takeIf { it.isNotBlank() } ?: triggerUrl
        if (originUrl.isNullOrBlank()) return false

        val originHost = runCatching { originUrl.toUri().host }.getOrNull() ?: return false
        if (!originHost.equals(serverHost, ignoreCase = true)) return false

        if (isZulipAuthUrl(originUrl, serverUrl) || isZulipAuthUrl(triggerUrl, serverUrl)) {
            return false
        }

        return true
    }
}
