package com.zulip.webview

import android.content.Context
import android.content.Intent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.test.core.app.ApplicationProvider
import androidx.work.testing.WorkManagerTestInitHelper
import com.zulip.webview.background.BackgroundSyncPrefs
import com.zulip.webview.background.NativeNotificationRenderer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [31])
class ActivityLifecycleStartupTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        BackgroundSyncPrefs.clearServerConfig(context)
    }

    @Test
    fun firstLaunchRedirectsToServerSetupAndDestroysCleanly() {
        val controller = Robolectric.buildActivity(MainActivity::class.java)
        val activity = controller.create().start().resume().get()

        assertTrue(activity.isFinishing)
        val nextIntent = Shadows.shadowOf(activity).nextStartedActivity
        assertNotNull(nextIntent)
        assertEquals(ServerSetupActivity::class.java.name, nextIntent.component?.className)

        controller.pause().stop().destroy()
    }

    @Test
    fun serverSetupActivityFullLifecycleAndForceOpen() {
        val controller = Robolectric.buildActivity(ServerSetupActivity::class.java)
        val activity = controller.create().start().resume().get()

        val root = activity.window.decorView.findViewById<ViewGroup>(android.R.id.content)
        val urlInput = findFirstView<EditText>(root)!!
        val buttons = findAllViews<Button>(root)
        val connectBtn = buttons[0]
        val forceOpenBtn = buttons[1]
        val textViews = findAllViews<TextView>(root).filter { it !is Button && it !is EditText }
        val statusText = textViews.last()

        urlInput.setText("ftp://invalid.example")
        connectBtn.performClick()
        assertEquals(View.VISIBLE, statusText.visibility)

        urlInput.setText("https://chat.example.com")
        connectBtn.performClick()
        forceOpenBtn.performClick()

        assertEquals("https://chat.example.com", BackgroundSyncPrefs.getSession(context).serverUrl)
        val nextIntent = Shadows.shadowOf(activity).nextStartedActivity
        assertNotNull(nextIntent)
        assertEquals(MainActivity::class.java.name, nextIntent.component?.className)

        controller.pause().stop().destroy()
    }

    @Test
    fun mainActivityWithConfiguredServerFullLifecycle() {
        BackgroundSyncPrefs.setServerConfig(context, "https://chat.example.com", "Example", 300)

        val controller = Robolectric.buildActivity(MainActivity::class.java)
        controller.create().start().resume()

        val deepLinkIntent = Intent(
            Intent.ACTION_VIEW,
            NativeNotificationRenderer.buildDeepLinkUri("#narrow/is/dm"),
        ).apply {
            putExtra(NativeNotificationRenderer.EXTRA_NARROW_HASH, "#narrow/is/dm")
        }
        controller.newIntent(deepLinkIntent)

        controller.pause().stop().destroy()
    }

    @Test
    fun settingsActivityFullLifecycle() {
        BackgroundSyncPrefs.setServerConfig(context, "https://chat.example.com", "Example", 300)
        assertEquals(16, BackgroundSyncPrefs.getSettings(context).webFontSizePx)

        val controller = Robolectric.buildActivity(SettingsActivity::class.java)
        val activity = controller.create().start().resume().get()

        val current = BackgroundSyncPrefs.getSettings(context)
        activity.saveAndReschedule(
            current.copy(
                powerMode = BackgroundSyncPrefs.MODE_CUSTOM,
                customIntervalMinutes = 10,
                wifiOnly = true,
                webFontSizePx = 18,
            ),
        )
        assertEquals(18, BackgroundSyncPrefs.getSettings(context).webFontSizePx)

        controller.pause().stop().destroy()
    }

    private inline fun <reified T : View> findFirstView(root: View): T? {
        return findAllViews(root, T::class.java).firstOrNull()
    }

    private inline fun <reified T : View> findAllViews(root: View): List<T> {
        return findAllViews(root, T::class.java)
    }

    private fun <T : View> findAllViews(root: View, clazz: Class<T>): List<T> {
        val out = mutableListOf<T>()
        fun walk(v: View) {
            if (clazz.isInstance(v)) out.add(clazz.cast(v)!!)
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) {
                    walk(v.getChildAt(i))
                }
            }
        }
        walk(root)
        return out
    }
}
