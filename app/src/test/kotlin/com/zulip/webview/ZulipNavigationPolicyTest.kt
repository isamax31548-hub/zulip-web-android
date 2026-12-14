package com.zulip.webview

import androidx.core.net.toUri
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class ZulipNavigationPolicyTest {
    private val serverUrl = "https://zulip.company.ru"

    @Test
    fun keycloakRedirectStaysInAppEvenWithoutRedirectFlag() {
        val target = "https://sso.company.ru/realms/corp/protocol/openid-connect/auth?client_id=zulip&state=xyz".toUri()
        val trigger = "https://zulip.company.ru/accounts/login/social/oidc/keycloak"

        assertFalse(
            ZulipNavigationPolicy.shouldOpenExternally(
                targetUri = target,
                isRedirect = false,
                serverUrl = serverUrl,
                currentUrl = "https://zulip.company.ru/login/",
                triggerUrl = trigger,
                isChatSessionAuthenticated = false,
            ),
        )
        assertFalse(
            ZulipNavigationPolicy.shouldOpenExternally(
                targetUri = target,
                isRedirect = true,
                serverUrl = serverUrl,
                currentUrl = "https://zulip.company.ru/login/",
                triggerUrl = trigger,
                isChatSessionAuthenticated = false,
            ),
        )
    }

    @Test
    fun idpMultiStepAndTwoFactorStayInAppEvenIfAuthenticatedFlagSet() {
        val otpStep = "https://sso.company.ru/realms/corp/login-actions/authenticate?execution=otp".toUri()
        assertFalse(
            ZulipNavigationPolicy.shouldOpenExternally(
                targetUri = otpStep,
                isRedirect = false,
                serverUrl = serverUrl,
                currentUrl = "https://sso.company.ru/realms/corp/protocol/openid-connect/auth?client_id=zulip",
                triggerUrl = null,
                isChatSessionAuthenticated = true,
            ),
        )
    }

    @Test
    fun oidcCallbackAndHomeStayInApp() {
        val callback = "https://zulip.company.ru/complete/oidc/?code=123&state=abc".toUri()
        assertFalse(
            ZulipNavigationPolicy.shouldOpenExternally(
                targetUri = callback,
                isRedirect = true,
                serverUrl = serverUrl,
                currentUrl = "https://sso.company.ru/realms/corp/login-actions/authenticate",
                triggerUrl = null,
                isChatSessionAuthenticated = false,
            ),
        )
    }

    @Test
    fun userUploadsRedirectToS3StaysInApp() {
        val s3Signed = "https://files-bucket.s3.amazonaws.com/uploads/image.png?X-Amz-Signature=123".toUri()
        assertFalse(
            ZulipNavigationPolicy.shouldOpenExternally(
                targetUri = s3Signed,
                isRedirect = true,
                serverUrl = serverUrl,
                currentUrl = "https://zulip.company.ru/#narrow/channel/1",
                triggerUrl = "https://zulip.company.ru/user_uploads/1/abc/image.png",
                isChatSessionAuthenticated = true,
            ),
        )
    }

    @Test
    fun authenticatedChatExternalLinkOpensInExternalBrowser() {
        val external = "https://github.com/zulip/zulip".toUri()
        assertTrue(
            ZulipNavigationPolicy.shouldOpenExternally(
                targetUri = external,
                isRedirect = false,
                serverUrl = serverUrl,
                currentUrl = "https://zulip.company.ru/#narrow/is/dm",
                triggerUrl = "https://zulip.company.ru/",
                isChatSessionAuthenticated = true,
            ),
        )
    }

    @Test
    fun nonHttpSchemesOpenExternallyAndInternalSchemesStayInApp() {
        assertTrue(
            ZulipNavigationPolicy.shouldOpenExternally(
                targetUri = "mailto:support@company.ru".toUri(),
                isRedirect = false,
                serverUrl = serverUrl,
                currentUrl = "https://zulip.company.ru/",
                triggerUrl = null,
                isChatSessionAuthenticated = true,
            ),
        )
        assertFalse(
            ZulipNavigationPolicy.shouldOpenExternally(
                targetUri = "about:blank".toUri(),
                isRedirect = false,
                serverUrl = serverUrl,
                currentUrl = "https://zulip.company.ru/",
                triggerUrl = null,
                isChatSessionAuthenticated = true,
            ),
        )
    }
}
