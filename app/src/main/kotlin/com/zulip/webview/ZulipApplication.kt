package com.zulip.webview

import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import androidx.core.content.ContextCompat
import com.zulip.webview.background.BackgroundSyncPrefs
import com.zulip.webview.background.NativeNotificationRenderer
import com.zulip.webview.background.ZulipPollEngine
import com.zulip.webview.updater.AppUpdateScheduler
import com.zulip.webview.updater.AppUpdater
import org.chromium.base.ApplicationStatus
import org.chromium.base.ContextUtils
import org.chromium.base.PathUtils
import org.chromium.base.library_loader.LibraryLoader
import org.chromium.net.NetworkChangeNotifier
import java.util.concurrent.Executors

class ZulipApplication : Application() {
    private val unlockSyncExecutor = Executors.newSingleThreadExecutor()
    private val mainHandler = Handler(Looper.getMainLooper())

    @Volatile
    private var lastUnlockSyncEpochMs: Long = 0L

    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        ChromiumResourceMapper.remapAll(base)
        runCatching {
            ContextUtils.initApplicationContext(this)
            val processName = ContextUtils.getProcessName() ?: ""
            val isBrowserProcess = !processName.contains(":")
            // LibraryProcessType: PROCESS_BROWSER = 1, PROCESS_CHILD = 2
            LibraryLoader.getInstance().setLibraryProcessType(if (isBrowserProcess) 1 else 2)
            if (isBrowserProcess) {
                PathUtils.setPrivateDataDirectorySuffix("content_shell")
                ApplicationStatus.initialize(this)
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        val isBrowserProcess = runCatching {
            val processName = ContextUtils.getProcessName() ?: ""
            !processName.contains(":")
        }.getOrDefault(true)

        if (!isBrowserProcess) return

        runCatching {
            ChromiumEngineHolder.ensureCommandLineInitialized(this)
            NetworkChangeNotifier.init()
            NetworkChangeNotifier.setAutoDetectConnectivityState(true)
        }

        AppUpdateScheduler.syncSchedule(this)
        registerUnlockNotificationSyncReceiver()
    }

    private fun registerUnlockNotificationSyncReceiver() {
        runCatching {
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent?) {
                    if (intent?.action != Intent.ACTION_USER_PRESENT) return
                    val now = System.currentTimeMillis()
                    if (now - lastUnlockSyncEpochMs < UNLOCK_SYNC_DEBOUNCE_MS) return

                    val appContext = context.applicationContext
                    val session = BackgroundSyncPrefs.getSession(appContext)
                    val serverUrl = session.serverUrl
                    val userId = session.userId

                    lastUnlockSyncEpochMs = now
                    mainHandler.postDelayed(
                        {
                            unlockSyncExecutor.execute {
                                runCatching { AppUpdater.maybeRunBackgroundCheck(appContext) }
                                if (serverUrl.isNullOrBlank() || userId <= 0) return@execute
                                val hasActive = NativeNotificationRenderer(appContext)
                                    .hasActiveNotificationsForAccount(serverUrl, userId)
                                if (!hasActive) return@execute
                                ZulipPollEngine.reconcileActiveNotifications(appContext)
                            }
                        },
                        UNLOCK_SETTLE_DELAY_MS,
                    )
                }
            }
            ContextCompat.registerReceiver(
                this,
                receiver,
                IntentFilter(Intent.ACTION_USER_PRESENT),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
        }
    }

    companion object {
        private const val UNLOCK_SYNC_DEBOUNCE_MS = 15_000L
        private const val UNLOCK_SETTLE_DELAY_MS = 750L
    }
}
