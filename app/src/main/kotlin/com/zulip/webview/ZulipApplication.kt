package com.zulip.webview

import android.app.Application
import android.content.Context
import org.chromium.base.ApplicationStatus
import org.chromium.base.ContextUtils
import org.chromium.base.PathUtils
import org.chromium.base.library_loader.LibraryLoader
import org.chromium.net.NetworkChangeNotifier

class ZulipApplication : Application() {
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
        runCatching {
            val processName = ContextUtils.getProcessName() ?: ""
            if (!processName.contains(":")) {
                ChromiumEngineHolder.ensureCommandLineInitialized(this)
                NetworkChangeNotifier.init()
                NetworkChangeNotifier.setAutoDetectConnectivityState(true)
            }
        }
    }
}
