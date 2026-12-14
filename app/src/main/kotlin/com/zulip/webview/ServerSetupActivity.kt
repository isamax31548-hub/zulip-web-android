package com.zulip.webview

import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.zulip.webview.background.BackgroundSyncPrefs
import com.zulip.webview.background.NativeNotificationRenderer
import com.zulip.webview.background.ZulipBackgroundScheduler
import com.zulip.webview.background.ZulipSessionApiClient
import com.zulip.webview.background.ZulipWebUrlCodec
import com.zulip.webview.background.AccountSyncStateStore
import java.util.concurrent.Executors

class ServerSetupActivity : AppCompatActivity() {
    private val executor = Executors.newSingleThreadExecutor()

    private lateinit var urlInput: EditText
    private lateinit var statusText: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var connectBtn: Button
    private lateinit var forceOpenBtn: Button

    private var pendingForceUrl: String? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.title = getString(R.string.setup_title)

        val density = resources.displayMetrics.density
        val pad = (24 * density).toInt()
        val gap = (12 * density).toInt()

        val root = ScrollView(this).apply {
            isFillViewport = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val titleView = TextView(this).apply {
            text = "Подключение к Zulip"
            textSize = 24f
            setPadding(0, 0, 0, gap)
        }
        val subtitleView = TextView(this).apply {
            text = "Укажите адрес вашего сервера Zulip. Приложение откроет мобильную веб-версию, будет само обновлять интерфейс с сервера и экономично проверять новые сообщения в фоне без push-сервисов."
            textSize = 15f
            setPadding(0, 0, 0, gap * 2)
        }

        urlInput = EditText(this).apply {
            hint = "https://chat.company.ru"
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_DONE
            isSingleLine = true
            val existing = BackgroundSyncPrefs.getSession(this@ServerSetupActivity).serverUrl
            if (!existing.isNullOrBlank()) {
                setText(existing)
                setSelection(existing.length)
            }
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_DONE) {
                    onConnectClicked()
                    true
                } else {
                    false
                }
            }
        }

        progressBar = ProgressBar(this).apply {
            visibility = View.GONE
            setPadding(0, gap, 0, gap)
        }

        statusText = TextView(this).apply {
            visibility = View.GONE
            textSize = 14f
            setPadding(0, gap, 0, gap)
        }

        connectBtn = Button(this).apply {
            text = "Подключиться"
            setOnClickListener { onConnectClicked() }
        }

        forceOpenBtn = Button(this).apply {
            text = "Открыть без проверки API"
            visibility = View.GONE
            setOnClickListener {
                val url = pendingForceUrl ?: return@setOnClickListener
                saveAndLaunchMain(url, realmName = null, featureLevel = 0)
            }
        }

        container.addView(titleView)
        container.addView(subtitleView)
        container.addView(urlInput)
        container.addView(progressBar)
        container.addView(statusText)
        container.addView(connectBtn)
        container.addView(forceOpenBtn)
        root.addView(container)
        setContentView(root)

        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    private fun onConnectClicked() {
        val normalized = ZulipWebUrlCodec.normalizeServerUrl(urlInput.text.toString())
        if (normalized == null) {
            statusText.text = "Введите корректный адрес сервера (например, chat.company.ru)"
            statusText.visibility = View.VISIBLE
            forceOpenBtn.visibility = View.GONE
            return
        }

        setBusy(true)
        statusText.visibility = View.GONE
        forceOpenBtn.visibility = View.GONE
        pendingForceUrl = normalized

        executor.execute {
            val info = ZulipSessionApiClient(applicationContext).fetchServerSettings(normalized)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                setBusy(false)
                if (info != null) {
                    saveAndLaunchMain(normalized, info.realmName, info.zulipFeatureLevel)
                } else {
                    statusText.text = "Не удалось получить настройки Zulip по адресу $normalized. Проверьте адрес или доступность сети — либо откройте страницу напрямую, если сервер закрыт прокси-авторизацией."
                    statusText.visibility = View.VISIBLE
                    forceOpenBtn.visibility = View.VISIBLE
                }
            }
        }
    }

    private fun saveAndLaunchMain(serverUrl: String, realmName: String?, featureLevel: Int) {
        BackgroundSyncPrefs.setServerConfig(applicationContext, serverUrl, realmName, featureLevel)
        ChromiumEngineHolder.clearCookiesForServerChange(applicationContext)
        ChromiumEngineHolder.pushServerUrl(serverUrl)
        AccountSyncStateStore(applicationContext).save(null)
        NativeNotificationRenderer(applicationContext).removeAllNotifications()
        ZulipBackgroundScheduler.cancelAll(applicationContext)

        val intent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK
        }
        startActivity(intent)
        finish()
    }

    private fun setBusy(busy: Boolean) {
        progressBar.visibility = if (busy) View.VISIBLE else View.GONE
        connectBtn.isEnabled = !busy
        urlInput.isEnabled = !busy
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }
}
