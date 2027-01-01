package com.zulip.webview

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.view.MenuItem
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.zulip.webview.background.AccountSyncStateStore
import com.zulip.webview.background.BackgroundSyncPrefs
import com.zulip.webview.background.NativeNotificationRenderer
import com.zulip.webview.background.ZulipBackgroundScheduler
import com.zulip.webview.background.ZulipPollEngine
import com.zulip.webview.background.ZulipSessionApiClient
import com.zulip.webview.updater.AppUpdateScheduler
import com.zulip.webview.updater.AppUpdateUi
import com.zulip.webview.updater.AppUpdater
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors

class SettingsActivity : AppCompatActivity() {
    private val executor = Executors.newSingleThreadExecutor()
    private val intervalChoices = listOf(1, 2, 3, 5, 10, 15, 30, 60)
    internal val fontSizeChoices = listOf(0, 14, 15, 16, 17, 18, 20)
    private val fontSizeLabels = listOf(
        "По настройкам сервера",
        "14 px",
        "15 px",
        "16 px (по умолчанию)",
        "17 px",
        "18 px",
        "20 px",
    )

    private lateinit var sessionText: TextView
    private lateinit var fontSizeSpinner: Spinner
    private lateinit var enabledSwitch: SwitchCompat
    private lateinit var powerGroup: RadioGroup
    private lateinit var intervalRow: LinearLayout
    private lateinit var intervalSpinner: Spinner
    private lateinit var filterGroup: RadioGroup
    private lateinit var wifiOnlySwitch: SwitchCompat
    private lateinit var avatarsSwitch: SwitchCompat
    private lateinit var statusText: TextView
    private lateinit var permissionBtn: Button
    private lateinit var batteryBtn: Button
    private lateinit var checkNowBtn: Button
    private lateinit var appVersionText: TextView
    private lateinit var autoUpdateSwitch: SwitchCompat
    private lateinit var githubRepoInput: EditText
    internal lateinit var checkUpdateBtn: Button

    internal var suppressListeners = false
    internal var pendingInstallApkFile: File? = null

    private val requestPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ ->
        refreshUi()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        supportActionBar?.setDisplayHomeAsUpEnabled(true)
        supportActionBar?.title = getString(R.string.settings_title)

        val d = resources.displayMetrics.density
        val pad = (16 * d).toInt()
        val gap = (10 * d).toInt()

        val scroll = ScrollView(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        root.addView(sectionHeader("Сервер и сессия", gap))
        sessionText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, gap)
        }
        root.addView(sessionText)

        val serverButtons = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, gap)
        }
        val changeServerBtn = Button(this).apply {
            text = "Сменить сервер"
            setOnClickListener {
                startActivity(Intent(this@SettingsActivity, ServerSetupActivity::class.java))
            }
        }
        val clearCacheBtn = Button(this).apply {
            text = "Обновить веб-UI"
            setOnClickListener {
                setResult(RESULT_RELOAD_WEB_CACHE)
                ChromiumEngineHolder.clearWebCache(applicationContext)
                Toast.makeText(
                    this@SettingsActivity,
                    "Кэш веб-интерфейса очищен; страница будет обновлена",
                    Toast.LENGTH_SHORT,
                ).show()
            }
        }
        serverButtons.addView(changeServerBtn)
        serverButtons.addView(clearCacheBtn)
        root.addView(serverButtons)

        val fontRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, gap / 2, 0, gap / 2)
        }
        val fontLabel = TextView(this).apply {
            text = "Размер шрифта: "
            textSize = 15f
        }
        fontSizeSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@SettingsActivity,
                android.R.layout.simple_spinner_dropdown_item,
                fontSizeLabels,
            )
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (suppressListeners) return
                    val chosen = fontSizeChoices[position]
                    val current = BackgroundSyncPrefs.getSettings(applicationContext)
                    if (current.webFontSizePx != chosen) {
                        saveAndReschedule(current.copy(webFontSizePx = chosen))
                        ChromiumEngineHolder.pushFontSize(chosen)
                    }
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        fontRow.addView(fontLabel)
        fontRow.addView(fontSizeSpinner)
        root.addView(fontRow)

        root.addView(divider(gap))

        enabledSwitch = SwitchCompat(this).apply {
            text = "Фоновая проверка без push-сервисов"
            textSize = 16f
            setPadding(0, gap, 0, gap)
            setOnCheckedChangeListener { _, checked ->
                if (suppressListeners) return@setOnCheckedChangeListener
                val current = BackgroundSyncPrefs.getSettings(applicationContext)
                saveAndReschedule(current.copy(enabled = checked))
            }
        }
        root.addView(enabledSwitch)

        root.addView(sectionHeader("Режим энергосбережения", gap))
        val rbAdaptive = RadioButton(this).apply {
            id = View.generateViewId()
            tag = BackgroundSyncPrefs.MODE_ADAPTIVE
            text = "Экономичный адаптивный (рекомендуется)\n3 мин при активном экране, 5–15 мин в фоне/Doze, 30 мин в Battery Saver"
        }
        val rbUltra = RadioButton(this).apply {
            id = View.generateViewId()
            tag = BackgroundSyncPrefs.MODE_ULTRA_SAVER
            text = "Максимальная экономия (только WorkManager)\nРедкие пакетные проверки системой (15–60 мин)"
        }
        val rbCustom = RadioButton(this).apply {
            id = View.generateViewId()
            tag = BackgroundSyncPrefs.MODE_CUSTOM
            text = "Свой интервал"
        }
        powerGroup = RadioGroup(this).apply {
            addView(rbAdaptive)
            addView(rbUltra)
            addView(rbCustom)
            setOnCheckedChangeListener { group, checkedId ->
                if (suppressListeners) return@setOnCheckedChangeListener
                val selected = group.findViewById<RadioButton>(checkedId)?.tag as? String ?: return@setOnCheckedChangeListener
                val current = BackgroundSyncPrefs.getSettings(applicationContext)
                saveAndReschedule(current.copy(powerMode = selected))
                intervalRow.visibility = if (selected == BackgroundSyncPrefs.MODE_CUSTOM) View.VISIBLE else View.GONE
            }
        }
        root.addView(powerGroup)

        intervalRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, gap, 0, gap)
            visibility = View.GONE
        }
        val intervalLabel = TextView(this).apply {
            text = "Интервал проверки: "
            textSize = 15f
        }
        intervalSpinner = Spinner(this).apply {
            adapter = ArrayAdapter(
                this@SettingsActivity,
                android.R.layout.simple_spinner_dropdown_item,
                intervalChoices.map { "$it мин" },
            )
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                    if (suppressListeners) return
                    val mins = intervalChoices[position]
                    val current = BackgroundSyncPrefs.getSettings(applicationContext)
                    saveAndReschedule(current.copy(customIntervalMinutes = mins))
                }
                override fun onNothingSelected(parent: AdapterView<*>?) {}
            }
        }
        intervalRow.addView(intervalLabel)
        intervalRow.addView(intervalSpinner)
        root.addView(intervalRow)

        root.addView(divider(gap))
        root.addView(sectionHeader("Какие сообщения показывать", gap))
        val rbAuto = RadioButton(this).apply {
            id = View.generateViewId()
            tag = BackgroundSyncPrefs.FILTER_SERVER_AUTO
            text = "По настройкам Zulip (авто)\nУчитывает правила каналов и тем (с авто-фолбэком на Desktop-правила)"
        }
        val rbMentions = RadioButton(this).apply {
            id = View.generateViewId()
            tag = BackgroundSyncPrefs.FILTER_MENTIONS_AND_DMS
            text = "ЛС, упоминания и отслеживаемые темы"
        }
        val rbAll = RadioButton(this).apply {
            id = View.generateViewId()
            tag = BackgroundSyncPrefs.FILTER_ALL_UNMUTED
            text = "Все непрочитанные (кроме заглушённых)"
        }
        filterGroup = RadioGroup(this).apply {
            addView(rbAuto)
            addView(rbMentions)
            addView(rbAll)
            setOnCheckedChangeListener { group, checkedId ->
                if (suppressListeners) return@setOnCheckedChangeListener
                val selected = group.findViewById<RadioButton>(checkedId)?.tag as? String ?: return@setOnCheckedChangeListener
                val current = BackgroundSyncPrefs.getSettings(applicationContext)
                saveAndReschedule(current.copy(notifFilterMode = selected))
            }
        }
        root.addView(filterGroup)

        root.addView(divider(gap))

        wifiOnlySwitch = SwitchCompat(this).apply {
            text = "Проверять только по Wi-Fi"
            textSize = 15f
            setPadding(0, gap, 0, gap)
            setOnCheckedChangeListener { _, checked ->
                if (suppressListeners) return@setOnCheckedChangeListener
                val current = BackgroundSyncPrefs.getSettings(applicationContext)
                saveAndReschedule(current.copy(wifiOnly = checked))
            }
        }
        root.addView(wifiOnlySwitch)

        avatarsSwitch = SwitchCompat(this).apply {
            text = "Загружать аватарки в уведомлениях"
            textSize = 15f
            setPadding(0, gap, 0, gap)
            setOnCheckedChangeListener { _, checked ->
                if (suppressListeners) return@setOnCheckedChangeListener
                val current = BackgroundSyncPrefs.getSettings(applicationContext)
                saveAndReschedule(current.copy(downloadAvatars = checked))
            }
        }
        root.addView(avatarsSwitch)

        root.addView(divider(gap))
        root.addView(sectionHeader("Состояние и диагностика", gap))

        statusText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, gap)
        }
        root.addView(statusText)

        permissionBtn = Button(this).apply {
            text = "Разрешить уведомления"
            visibility = View.GONE
            setOnClickListener {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    requestPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    try {
                        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        }
                        startActivity(intent)
                    } catch (_: Throwable) {
                        try {
                            startActivity(
                                Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                                    data = Uri.fromParts("package", packageName, null)
                                },
                            )
                        } catch (_: Throwable) {
                            Toast.makeText(this@SettingsActivity, "Откройте настройки уведомлений вручную", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
            }
        }
        root.addView(permissionBtn)

        batteryBtn = Button(this).apply {
            text = "Настройки батареи Android"
            setOnClickListener {
                try {
                    startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                } catch (_: Exception) {
                    Toast.makeText(this@SettingsActivity, "Недоступно на этом устройстве", Toast.LENGTH_SHORT).show()
                }
            }
        }
        root.addView(batteryBtn)

        checkNowBtn = Button(this).apply {
            text = "Проверить сейчас"
            setOnClickListener { onCheckNowClicked() }
        }
        root.addView(checkNowBtn)

        val logoutClearBtn = Button(this).apply {
            text = "Сбросить кэш синхронизации"
            setOnClickListener {
                AccountSyncStateStore(applicationContext).save(null)
                NativeNotificationRenderer(applicationContext).removeAllNotifications()
                Toast.makeText(this@SettingsActivity, "Состояние синхронизации сброшено", Toast.LENGTH_SHORT).show()
                refreshUi()
            }
        }
        root.addView(logoutClearBtn)

        root.addView(divider(gap))
        root.addView(sectionHeader("Обновления приложения (GitHub)", gap))

        appVersionText = TextView(this).apply {
            textSize = 14f
            setPadding(0, 0, 0, gap / 2)
        }
        root.addView(appVersionText)

        autoUpdateSwitch = SwitchCompat(this).apply {
            text = "Автоматически проверять обновления в фоне (каждые 15 мин)"
            textSize = 15f
            setPadding(0, gap / 2, 0, gap / 2)
            setOnCheckedChangeListener { _, _ ->
                if (suppressListeners) return@setOnCheckedChangeListener
                saveUpdateInputs()
            }
        }
        root.addView(autoUpdateSwitch)

        val repoLabel = TextView(this).apply {
            text = "Репозиторий GitHub (owner/repo):"
            textSize = 14f
            setPadding(0, gap / 2, 0, 0)
        }
        root.addView(repoLabel)

        githubRepoInput = EditText(this).apply {
            hint = BackgroundSyncPrefs.DEFAULT_GITHUB_REPO
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
            setOnFocusChangeListener { _, hasFocus ->
                if (!hasFocus && !suppressListeners) {
                    saveUpdateInputs()
                }
            }
        }
        root.addView(githubRepoInput)

        checkUpdateBtn = Button(this).apply {
            text = "Проверить обновления сейчас"
            setOnClickListener { onCheckUpdateClicked() }
        }
        root.addView(checkUpdateBtn)

        scroll.addView(root)
        setContentView(scroll)

        ViewCompat.setOnApplyWindowInsetsListener(scroll) { view, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom)
            insets
        }
    }

    override fun onResume() {
        super.onResume()
        refreshUi()
        val pendingFile = pendingInstallApkFile
        if (pendingFile != null && AppUpdater.canInstallPackages(this)) {
            pendingInstallApkFile = null
            if (pendingFile.exists()) {
                AppUpdater.launchApkInstaller(this, pendingFile)
            }
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (item.itemId == android.R.id.home) {
            finish()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    private fun refreshUi() {
        val session = BackgroundSyncPrefs.getSession(applicationContext)
        val settings = BackgroundSyncPrefs.getSettings(applicationContext)
        val status = BackgroundSyncPrefs.getStatus(applicationContext)
        val renderer = NativeNotificationRenderer(applicationContext)
        val cookie = if (session.serverUrl != null) {
            BackgroundSyncPrefs.getCookieHeader(applicationContext)
        } else {
            null
        }
        val hasCookie = ZulipSessionApiClient.hasSessionCookie(cookie)

        val serverLine = session.serverUrl ?: "не выбран"
        val orgLine = session.realmName?.let { " ($it)" } ?: ""
        val userLine = if (hasCookie) {
            session.userFullName ?: session.userEmail ?: if (session.userId > 0) "ID ${session.userId}" else "авторизован"
        } else {
            "вход не выполнен (войдите в приложении)"
        }
        sessionText.text = "Сервер: $serverLine$orgLine\nАккаунт: $userLine"

        suppressListeners = true
        val fontIdx = fontSizeChoices.indexOf(settings.webFontSizePx).let {
            if (it >= 0) it else fontSizeChoices.indexOf(BackgroundSyncPrefs.DEFAULT_WEB_FONT_SIZE_PX)
        }
        fontSizeSpinner.setSelection(fontIdx)
        enabledSwitch.isChecked = settings.enabled
        for (i in 0 until powerGroup.childCount) {
            val rb = powerGroup.getChildAt(i) as? RadioButton ?: continue
            if (rb.tag == settings.powerMode) rb.isChecked = true
        }
        intervalRow.visibility = if (settings.powerMode == BackgroundSyncPrefs.MODE_CUSTOM) View.VISIBLE else View.GONE
        val idx = intervalChoices.indexOf(settings.customIntervalMinutes).let { if (it >= 0) it else 3 }
        intervalSpinner.setSelection(idx)

        for (i in 0 until filterGroup.childCount) {
            val rb = filterGroup.getChildAt(i) as? RadioButton ?: continue
            if (rb.tag == settings.notifFilterMode) rb.isChecked = true
        }
        wifiOnlySwitch.isChecked = settings.wifiOnly
        avatarsSwitch.isChecked = settings.downloadAvatars
        val updatePrefs = BackgroundSyncPrefs.getUpdatePrefs(applicationContext)
        autoUpdateSwitch.isChecked = updatePrefs.autoCheckEnabled
        if (githubRepoInput.text.toString() != updatePrefs.githubRepo) {
            githubRepoInput.setText(updatePrefs.githubRepo)
        }
        val (installedName, installedCode) = AppUpdater.getInstalledVersion(applicationContext)
        val lastUpdateStr = if (updatePrefs.lastCheckEpochMs <= 0L) {
            "ещё не выполнялась"
        } else {
            SimpleDateFormat("dd.MM HH:mm", Locale.getDefault()).format(Date(updatePrefs.lastCheckEpochMs))
        }
        appVersionText.text = "Версия: $installedName (код $installedCode)\nПоследняя проверка обновлений: $lastUpdateStr"
        suppressListeners = false

        val hasNotifPerm = renderer.hasNotificationPermission() &&
            (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)
        permissionBtn.visibility = if (hasNotifPerm) View.GONE else View.VISIBLE

        val pm = getSystemService(PowerManager::class.java)
        val unrestricted = try {
            pm?.isIgnoringBatteryOptimizations(packageName) == true
        } catch (_: Throwable) {
            false
        }
        val batteryLine = if (unrestricted) "без ограничений" else "стандартная оптимизация"

        val lastCheckStr = if (status.lastCheckEpochMs <= 0L) {
            "ещё не выполнялась"
        } else {
            val fmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            val s = if (status.lastResultSummary.isEmpty()) "" else " (${status.lastResultSummary})"
            "${fmt.format(Date(status.lastCheckEpochMs))}$s"
        }

        statusText.text = "Уведомления: ${if (hasNotifPerm) "разрешены" else "нет разрешения"}\n" +
            "Батарея: $batteryLine\n" +
            "Последняя проверка: $lastCheckStr"
    }

    internal fun saveAndReschedule(next: BackgroundSyncPrefs.Settings) {
        BackgroundSyncPrefs.saveSettings(applicationContext, next)
        ZulipBackgroundScheduler.scheduleNext(applicationContext)
        refreshUi()
    }

    private fun onCheckNowClicked() {
        checkNowBtn.isEnabled = false
        executor.execute {
            val outcome = ZulipPollEngine.runPoll(applicationContext, force = true)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                checkNowBtn.isEnabled = true
                refreshUi()
                val msg = when (outcome.summary) {
                    "offline" -> "Нет подключения к сети"
                    "waiting_wifi" -> "Ожидание Wi-Fi"
                    "no_server" -> "Сначала укажите адрес сервера"
                    "logged_out" -> "Нужно войти в аккаунт внутри приложения"
                    "network_error" -> "Не удалось связаться с сервером"
                    else -> if (outcome.notifiedCount > 0) {
                        "Новых уведомлений: ${outcome.notifiedCount}"
                    } else {
                        "Новых уведомлений нет"
                    }
                }
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun sectionHeader(title: String, gap: Int): TextView = TextView(this).apply {
        text = title
        textSize = 17f
        setPadding(0, gap, 0, gap / 2)
    }

    private fun divider(gap: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            (1 * resources.displayMetrics.density).toInt().coerceAtLeast(1),
        ).apply {
            topMargin = gap
            bottomMargin = gap
        }
        setBackgroundColor(0x33888888)
    }

    internal fun saveUpdateInputs() {
        val normalized = AppUpdater.normalizeRepoSlug(githubRepoInput.text.toString())
            ?: githubRepoInput.text.toString().trim().ifEmpty { BackgroundSyncPrefs.DEFAULT_GITHUB_REPO }
        BackgroundSyncPrefs.saveAutoUpdatePrefs(
            applicationContext,
            autoCheckEnabled = autoUpdateSwitch.isChecked,
            githubRepo = normalized,
        )
        AppUpdateScheduler.syncSchedule(applicationContext)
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

    internal fun onCheckUpdateClicked() {
        val rawRepo = githubRepoInput.text.toString()
        val slug = AppUpdater.normalizeRepoSlug(rawRepo)
        if (slug == null) {
            Toast.makeText(this, "Укажите репозиторий в формате owner/repo", Toast.LENGTH_SHORT).show()
            return
        }
        BackgroundSyncPrefs.saveAutoUpdatePrefs(applicationContext, autoUpdateSwitch.isChecked, slug)
        AppUpdateScheduler.syncSchedule(applicationContext)
        githubRepoInput.setText(slug)

        checkUpdateBtn.isEnabled = false
        executor.execute {
            val res = AppUpdater.checkLatestRelease(applicationContext, repoOverride = slug, forceApiRefresh = true)
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                checkUpdateBtn.isEnabled = true
                refreshUi()
                when (res) {
                    is AppUpdater.CheckResult.UpdateAvailable -> {
                        AppUpdateUi.showUpdateDialog(
                            activity = this,
                            release = res.release,
                            allowSkip = false,
                        ) { file ->
                            installOrRequestPermission(file)
                        }
                    }
                    is AppUpdater.CheckResult.UpToDate -> {
                        Toast.makeText(
                            this,
                            "Установлена актуальная версия (${res.currentVersion})",
                            Toast.LENGTH_SHORT,
                        ).show()
                    }
                    is AppUpdater.CheckResult.NoReleasesYet -> {
                        Toast.makeText(
                            this,
                            "В репозитории $slug пока нет опубликованных релизов",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                    is AppUpdater.CheckResult.Error -> {
                        Toast.makeText(
                            this,
                            "Ошибка проверки обновлений: ${res.message}",
                            Toast.LENGTH_LONG,
                        ).show()
                    }
                }
            }
        }
    }

    override fun onDestroy() {
        executor.shutdown()
        super.onDestroy()
    }

    companion object {
        const val RESULT_RELOAD_WEB_CACHE = 4200
    }
}
