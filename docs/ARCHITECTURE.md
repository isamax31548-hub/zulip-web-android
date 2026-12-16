# Архитектура Zulip Web Android (`v1.3.3`)

Документ описывает внутреннее устройство приложения, встроенный движок **Chromium 160 (`ContentShell` / Blink)**, синхронизацию куки, фоновый опрос без push-сервисов и автоматическую сборку.

---

## 1. Общая схема компонентов

```mermaid
flowchart TD
    App["ZulipApplication\n(ChromiumResourceMapper + CommandLine + LibraryLoader)"] --> Main["MainActivity\n(ShellManager + WebContents + 120Hz Surface)"]
    Main <-->|"JavascriptInjector (ZulipNative)\n+ evaluateJavaScriptForTests"| Bridge["zulip_bridge.js\n(Шрифт 16px, меню, SPA Back, /json/events + /json/messages/flags)"]
    Main -->|"LocalSocket (SO_PEERCRED uid==getuid)\nCDP Storage.getCookies / Network.clearBrowserCache"| Cookies["ChromiumCookieHelper\n(CDP + SQLite Cookies fallback)"]
    Cookies --> Prefs["BackgroundSyncPrefs\n(SharedPreferences)"]
    Main --> Nav["ZulipNavigationPolicy\n(Keycloak/OIDC/SAML in-app, внешние ссылки наружу)"]
    Main --> Updater["AppUpdater + AppUpdateCheckWorker\n(Ежедневный WorkManager 24h + GitHub Releases + SHA-256)"]

    Sched["ZulipBackgroundScheduler\n(AlarmManager + WorkManager)"] --> Poll["ZulipPollWorker / ZulipPollEngine\n(GET /json/events?dont_block=true)"]
    Prefs --> Poll
    Cookies -.->|"fallback при холодном старте"| Poll
    Poll --> Filter["ZulipNotificationFilter\n(Push / Desktop rules fallback)"]
    Filter --> Notif["NativeNotificationRenderer\n(MessagingStyle + #narrow deep-links)"]
    Notif -->|"Тап по уведомлению"| Main
```

---

## 2. Встроенный движок Chromium 160 (`ContentShell` / Blink)

- **Источник движка:** официальные сборки `chromium-browser-snapshots/Android_Arm64` (версия и ревизия зафиксированы в `chromium-engine.properties`, текущая: Chromium Stable `160.0.8195.35`, снапшот `1758269`).
- **Подготовка (`scripts/prepare-chromium-engine.py`):**
  1. Стримит `chrome-android/apks/ContentShell.apk` по HTTP Range-запросу в `.chromium-cache/`.
  2. Извлекает `libcontent_shell_content_view.so` и `libchrome_crashpad_handler.so` (`arm64-v8a`), а также несжатые (`noCompress`) `content_shell.pak`, `icudtl.dat`, `snapshot_blob_64.bin`.
  3. Декодирует ресурсы через `apktool-cli` и извлекает транзитивное замыкание только тех ресурсов, на которые ссылаются классы `org/chromium/**` (исключая дубликаты `androidx.appcompat` / `material`).
  4. Собирает `chromium-api-stubs.jar` для `compileOnly` и Robolectric unit-тестов.
- **Объединение DEX (`scripts/merge_chromium_dex.py`):**
  - Использует официальный `d8.jar` из Android SDK (`DexFilePerClassFileConsumer` → `DexIndexedConsumer`) для объединения DEX-классов Chromium (без тестовых пакетов `mockito`/`junit`/`bytebuddy`) с классами приложения (`com.zulip.*`, `androidx.work.*`, `org.chromium.build.NativeLibraries`, сгенерированные Gradle `R$*`).
  - `ChromiumResourceMapper` при старте `ZulipApplication.attachBaseContext` сопоставляет статические поля `gen.base_module.R$*` с реальными `0x7f...` ID, сгенерированными Gradle.
- **Изоляция и рендеринг:**
  - Многопроцессная модель Chromium: браузерный процесс + `:privileged_process0` (GPU) + `:sandboxed_process0` (`isolatedProcess="true"`).
  - Встроенный тулбар `ContentShell` скрывается флагом `--content-shell-hide-toolbar` и `View.GONE`.
  - В `zulip_bridge.js` нет никаких Gecko-хаков скролла — Blink рендерит мобильный интерфейс Zulip нативно на `120 Гц`.

---

## 3. Синхронизация куки и фоновый опрос без push-сервисов

- **In-memory CDP через `LocalSocket` и сохранение сессии (`ChromiumCookieHelper`):**
  - `ContentShell` поднимает локальный абстрактный сокет `@zulip_web_com.zulipmobile.webview_devtools`, защищённый проверкой `SO_PEERCRED` (`CanUserConnectToDevTools`: доступ разрешён только нашему `uid`).
  - Так как `ContentShell` по умолчанию держит `CookieMonster` только в памяти, при коммите навигации, загрузке страницы и уходе в фон `ChromiumCookieHelper.syncCookiesViaCdp` забирает актуальные куки (включая `HttpOnly` `__Host-sessionid` и `__Host-csrftoken`) через `Storage.getCookies`, атомарно сохраняет их в приватный файл `<filesDir>/chromium_cookies_vault.json` и обновляет `BackgroundSyncPrefs`.
  - При холодном запуске (`MainActivity.onBrowserStartupComplete`) `ChromiumEngineHolder.restoreCookiesBeforeLaunch` восстанавливает куки из `chromium_cookies_vault.json` в Chromium через `Storage.setCookies` **до** вызова `ShellManager.launchShell(targetUrl)`, чтобы пользователь не разлогинивался после выгрузки процесса Android.
- **Vault & SQLite fallback:** при холодном фоновом запуске `ZulipPollWorker` может прочитать `chromium_cookies_vault.json` или `<filesDir>/chromium_profile/.../Cookies` в режиме `OPEN_READONLY`.
- **Экономичный опрос (`ZulipPollEngine`) и кросс-девайсное снятие уведомлений:**
  - Использует короткий `GET /json/events?dont_block=true` по адаптивному расписанию `AlarmManager.setAndAllowWhileIdle` (3 → 5 → 10 → 15 → 30 мин; пока в шторке висят непрочитанные уведомления — 3–5 мин) и полностью останавливается, пока приложение открыто на экране.
  - События `update_message_flags` (`read`) и `delete_message` обрабатываются хронологически до показа новых уведомлений (чтобы уже прочитанные на ПК сообщения не вызывали ложный звук), поддерживают частичное прочтение треда в `MessagingStyle`, устойчивы к перезаписи `notification.group` на Huawei EMUI / HarmonyOS и дополнительно сверяются при разблокировке экрана (`ACTION_USER_PRESENT`), при входе в приложение (`MainActivity.onStart`) и по входящим `/json/events` во встроенном браузере.
- **Ежедневное автообновление (`AppUpdateScheduler` / `AppUpdateCheckWorker`):** периодическая задача `WorkManager` (раз в 24 часа) + резервная проверка в фоновом цикле и в `MainActivity.onStart` проверяют свежий релиз на GitHub и при выходе новой версии показывают системное уведомление в канале `app-updates`.

---

## 4. Зависимости, требующие периодического обновления и пересборки

1. **Chromium `ContentShell` (`chromium-engine.properties`):** отслеживается по каналу `Stable / Android` через `chromiumdash.appspot.com` и `chromium-browser-snapshots/Android_Arm64`.
2. **AndroidX и SDK (`app/build.gradle.kts`):** `androidx.core:core-ktx`, `androidx.appcompat:appcompat`, `androidx.activity:activity-ktx`, `androidx.work:work-runtime-ktx`, `compileSdk`/`targetSdk`.
3. **Селекторы и CSS-переменные Zulip Web (`app/src/main/assets/zulip_bridge.js`):** `--base-font-size-px`, `--markdown-interelement-space-px`, `#gear-menu`, `#personal-menu`, `#navbar-middle`, `#search_exit`, `#search_query`, `#userlist-toggle-button`, `.left-sidebar-toggle-button`, `.overlay.show`, `.settings-header.mobile.slide-left`.
