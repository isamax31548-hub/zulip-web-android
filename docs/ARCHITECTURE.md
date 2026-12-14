# Архитектура Zulip Web для Android

Документ описывает внутреннее устройство клиента `com.zulipmobile.webview`: взаимодействие встроенного движка **Mozilla GeckoView 150**, нативного фонового опроса без push-сервисов, политики навигации для корпоративного SSO и механизма самообновления из GitHub Releases.

---

## Общая схема компонентов

```mermaid
flowchart TD
    Server["Сервер Zulip (веб-UI + /json/* API)"]

    subgraph App["Android-приложение (com.zulipmobile.webview)"]
        Main["MainActivity + GeckoView 150"]
        Nav["ZulipNavigationPolicy\n(SSO / Keycloak / внешние ссылки)"]
        Ext["WebExtension zulip_bridge\n(background.js + content.js)"]
        Runtime["GeckoRuntimeHolder"]
        Prefs["BackgroundSyncPrefs\n(сессия, куки, настройки)"]
        Store["AccountSyncStateStore\n(queue_id, lastEventId, правила)"]
        Sched["ZulipBackgroundScheduler\n(AlarmManager + WorkManager)"]
        Worker["ZulipPollWorker / PollAlarmReceiver"]
        Engine["ZulipPollEngine + ZulipSessionApiClient"]
        Filter["ZulipNotificationFilter"]
        Notif["NativeNotificationRenderer\n(MessagingStyle + deep-links)"]
        Updater["AppUpdater\n(GitHub Releases + SHA-256 + FileProvider)"]
    end

    GH["GitHub Releases API"]

    Server <-->|"HTTPS (веб-интерфейс)"| Main
    Main --- Nav
    Main --- Ext
    Ext -->|"Native Messaging\n(куки, прочтение, шрифт, Back)"| Runtime
    Runtime --> Prefs
    Runtime -->|"Снятие прочитанных"| Notif

    Sched --> Worker
    Worker --> Engine
    Engine <--> Prefs
    Engine <--> Store
    Engine <-->|"GET /json/events?dont_block=true\nPOST /json/register"| Server
    Engine --> Filter
    Filter --> Notif
    Notif -->|"zulipweb://narrow/..."| Main

    Main -.->|"Раз в 24ч / вручную"| Updater
    Updater <-->|"releases/latest + APK"| GH
```

---

## 1. GeckoView 150 и встроенное расширение `zulip_bridge`

Вместо системного `android.webkit.WebView` (который на устройствах Huawei EMUI / HarmonyOS закреплён за устаревшим `com.huawei.webview`) приложение использует встроенный **Mozilla GeckoView 150** (`org.mozilla.geckoview:geckoview-arm64-v8a`).

Инициализация движка вынесена в [`GeckoRuntimeHolder.kt`](../app/src/main/kotlin/com/zulip/webview/GeckoRuntimeHolder.kt), где регистрируется встроенное WebExtension из [`app/src/main/assets/zulip_bridge/`](../app/src/main/assets/zulip_bridge/):

- **Синхронизация `HttpOnly` кук (`background.js`):**  
  Расширение читает куки `__Host-sessionid` / `sessionid` и `__Host-csrftoken` / `csrftoken` через `browser.cookies.getAll` и слушает `browser.cookies.onChanged`. Нативной стороне передаётся готовый заголовок `Cookie`, благодаря чему фоновый клиент работает под текущей веб-сессией без повторного входа и без хранения пароля пользователя.
- **Синхронизация прочтения и настроек (`background.js`):**  
  Через `webRequest.onBeforeRequest` (`requestBody`) перехватываются запросы `POST /json/messages/flags` (при отметке сообщений прочитанными нативная шторка уведомлений сразу обновляется) и `PATCH /json/settings` (изменение размера шрифта внутри личных настроек Zulip синхронизируется с настройкой приложения).
- **Размер шрифта по умолчанию (`content.js`):**  
  Инжектирует CSS-переменную `--base-font-size-px` (по умолчанию **`16px`**, настраивается в `SettingsActivity` в диапазоне `14–20 px` или `По настройкам сервера`) вместе с пропорциональными отступами `--markdown-interelement-space-px` и `--markdown-interelement-doubled-space-px`.
- **Умный жест «Назад» (`content.js`):**  
  В веб-клиенте Zulip функция `browser_history.exit_overlay()` пушит предыдущий хэш *поверх* `#settings/...` в `window.history`, из-за чего обычный `history.back()` снова открывает закрытые настройки. Расширение ведёт собственный стек основных экранов `mainViewStack`, исключая все категории оверлеев (`settings`, `channels`, `streams`, `drafts`, `groups`, `organization`, `invite`, `keyboard-shortcuts`, `message-formatting`, `search-operators`, `about-zulip`, `scheduled`, `reminders`, `user`) и всплывающие подсказки `[data-tippy-root]`. По нажатию «Назад» пошагово закрываются открытые модалки/оверлеи/сайдбары/поиск/поле ввода, затем выполняется переход по стеку основных лент, а на корневом экране приложение аккуратно сворачивается (`moveTaskToBack(true)`).
- **Плавный скролл Объединённой ленты (`120 Гц`, APZ DisplayPort, WebRender `PictureCache` и коалесцирование `scroll`):**  
  В `GeckoRuntimeHolder` через `geckoview-config.yaml` задаются расширенный APZ DisplayPort (`apz.y_skate_size_multiplier: "4.0"`, `apz.y_stationary_size_multiplier: "3.5"`, `apz.danger_zone_y: 400`), увеличенная высота тайлов WebRender (`gfx.webrender.picture-tile-height: 1024`) и фоновый пул растеризации (`gfx.webrender.enable-low-priority-pool: true`). В `MainActivity` запрашивается максимальная частота экрана (`preferredDisplayModeId` / `preferredRefreshRate`), бесшовный `Surface.setFrameRate(..., CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS)` (Android 12+) и лёгкий `1×1 px` `VsyncKeepAliveView` на `2.5 с` после касания, чтобы LTPO-экраны не сбрасывали `Choreographer` (`AndroidVsync`) со `120 Гц` на `60 Гц` в середине флинга. В `content.js` правило `#message-lists-container .message_header:not(.sticky_header)` оставляет `position: sticky` только на единственном активном заголовке (удерживая WebRender в пределах 5 слайсов `PictureCache` при нулевых DOM-мутациях во время скролла), а промежуточные события `scroll` на `document` подавляются до полной остановки (`180 мс` тишины и отпущенный палец).

---

## 2. Политика навигации и SSO / Keycloak (`ZulipNavigationPolicy.kt`)

При входе через OIDC/Keycloak Zulip создаёт анонимную сессионную куку для хранения OAuth `state` *до* отправки `302`-редиректа на домен провайдера авторизации. Поэтому наивная проверка «есть кука → открывать внешние домены в браузере» ломает вход.

[`ZulipNavigationPolicy.kt`](../app/src/main/kotlin/com/zulip/webview/ZulipNavigationPolicy.kt) держит внутри `GeckoView`:
- все HTTP `3xx`-редиректы (`isRedirect == true`);
- любые переходы в неавторизованном состоянии;
- все переходы с путей аутентификации Zulip (`/login`, `/accounts/`, `/complete/`, `/register`, `/saml`, `/oidc`, `/oauth`);
- все многошаговые переходы внутри внешнего домена IdP (`originHost != serverHost`), включая `TARGET_WINDOW_NEW` в той же сессии.

Обычные внешние ссылки, открытые пользователем из сообщений в авторизованном чате, передаются в системный браузер.

---

## 3. Фоновая синхронизация без push-сервисов (`background/`)

Фоновая подсистема не использует FCM, GMS, постоянные WebSocket-соединения или висящие Foreground-сервисы:

- **Планирование (`ZulipBackgroundScheduler.kt`, `BootCompletedReceiver.kt`):**  
  Комбинирует `AlarmManager.setAndAllowWhileIdle` (основной адаптивный таймер) и периодическую задачу `WorkManager` (страховка на случай ограничений OEM). При открытии приложения на экран (`isAppInForeground = true`) фоновый будильник снимается. После перезагрузки устройства (`BOOT_COMPLETED`) и после обновления APK (`MY_PACKAGE_REPLACED`) расписание восстанавливается автоматически.
- **Инкрементальный опрос (`ZulipPollEngine.kt`, `ZulipSessionApiClient.kt`):**  
  1. Регистрирует узкую очередь событий `POST /json/register` с минимальной подпиской (`message`, `update_message_flags`, `user_settings`, `subscription`, `user_topic`, `muted_users`, `alert_words`, `realm`), флагами `slim_presence=true`, `include_subscribers=false`, `client_gravatar=true`.
  2. На каждом пробуждении выполняет короткий неблокирующий запрос `GET /json/events?queue_id=...&last_event_id=...&dont_block=true`.
  3. Если серверная очередь протухла (`BAD_EVENT_QUEUE_ID`), автоматически перерегистрирует очередь и догружает потенциально пропущенные сообщения через `GET /json/messages` относительно сохранённого `lastSeenMessageId` в [`AccountSyncStateStore.kt`](../app/src/main/kotlin/com/zulip/webview/background/AccountSyncStateStore.kt).
- **Фильтрация уведомлений (`ZulipNotificationFilter.kt`):**  
  Игнорирует собственные сообщения, уже прочитанные сообщения и заглушённых пользователей. В режиме по умолчанию (*«По настройкам Zulip (авто)»*) проверяет `realm_push_notifications_enabled`: если мобильные пуши на сервере отключены, автоматически опирается на ваши настройки Desktop-уведомлений Zulip (`enable_desktop_notifications`, `desktop_notifications`, правила каналов и отслеживаемых тем).
- **Рендеринг (`NativeNotificationRenderer.kt`):**  
  Строит нативные `NotificationCompat.MessagingStyle`-уведомления с группировкой по каналам/темам и ЛС, опциональной подгрузкой аватарок и deep-link переходом `zulipweb://narrow/...` прямо в нужную тему.

---

## 4. Самообновление из GitHub Releases (`updater/AppUpdater.kt`)

[`AppUpdater.kt`](../app/src/main/kotlin/com/zulip/webview/updater/AppUpdater.kt) проверяет `GET https://api.github.com/repos/<owner>/<repo>/releases/latest` (по умолчанию `isamax31548-hub/zulip-web-android`) раз в 24 часа при запуске приложения и по кнопке в настройках:

- Игнорирует черновики (`draft: true`), находит первый `.apk`-ассет в релизе.
- Сравнивает `versionCode:` из тела релиза с установленным `versionCode` (с фолбэком на semver тега `vX.Y.Z`).
- Потоково скачивает APK с поддержкой редиректов (`github.com` → `release-assets.githubusercontent.com`), проверяет ZIP/APK magic bytes и сверяет контрольную сумму `sha256:` из описания релиза.
- Устанавливает APK через `FileProvider` (`${applicationId}.fileprovider`); если не выдано разрешение `REQUEST_INSTALL_PACKAGES`, открывает системный экран разрешения и автоматически продолжает установку в `onResume()`.

---

## 5. Зависимости, требующие пересборки APK

Веб-интерфейс Zulip обновляется прямо с вашего сервера, но три слоя внутри Android-приложения требуют периодической проверки и пересборки:

1. **Mozilla GeckoView (`org.mozilla.geckoview:geckoview-arm64-v8a`):**  
   Требует обновления при выходе новых стабильных/ESR веток, критических исправлениях безопасности или новых требованиях Zulip Web к браузерному движку. Ветка `150.x` совместима с `compileSdk = 36` (`androidx.core:1.18.0`); ветки `154+` требуют `androidx.core >= 1.19.0` (`minCompileSdk = 37`).
2. **AndroidX и целевой Android SDK:**  
   `androidx.core:core-ktx`, `androidx.appcompat`, `androidx.activity`, `androidx.work:work-runtime-ktx`, `compileSdk` / `targetSdk`.
3. **Селекторы DOM и CSS-переменные Zulip Web:**  
   CSS-переменные (`--base-font-size-px`, `--markdown-interelement-space-px`), категории оверлеев и HTML-идентификаторы, на которые опирается [`content.js`](../app/src/main/assets/zulip_bridge/content.js) для шрифта и жеста «Назад».
