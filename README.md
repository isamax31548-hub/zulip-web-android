# Zulip Web для Android (без push-сервисов)

Лёгкий Android-клиент для **одного сервера Zulip** на базе встроенного движка **Mozilla GeckoView 150**, с экономичным фоновым опросом новых сообщений без FCM/Google Play Services и встроенным автообновлением из GitHub Releases.

## Возможности
- **Актуальный мобильный веб-интерфейс Zulip** прямо с вашего сервера (обновляется автоматически с сервера) поверх встроенного `GeckoView 150` (`arm64-v8a`) — работает на Huawei EMUI / HarmonyOS и устройствах без GMS.
- **Шрифт интерфейса `16 px` по умолчанию** (настраивается в разделе «Фоновые уведомления»).
- **Полноценный SSO/Keycloak-вход внутри приложения** (`ZulipNavigationPolicy` держит 3xx-редиректы и страницы IdP внутри GeckoView).
- **Умный жест «Назад»** — закрывает поповеры/оверлеи и не возвращает в ранее закрытые разделы настроек (`#settings`).
- **Экономичные фоновые уведомления без push-сервисов** (`WorkManager` + `AlarmManager` + `MessagingStyle` уведомления с глубокими ссылками `#narrow/...`).
- **Автообновления из GitHub Releases** — фоновая проверка раз в 24 часа и ручная проверка из настроек с проверкой `SHA-256` и установкой через `FileProvider`.

## Сборка локально

```bash
./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
```

Подписанный релизный APK: `app/build/outputs/apk/release/app-release.apk`.

## Публикация релиза на GitHub

Репозиторий по умолчанию: `https://github.com/isamax31548-hub/zulip-web-android`.

Локально (через `gh`):

```bash
./scripts/publish-release.sh
```

Опциональный шаблон GitHub Actions (`docs/github-actions-release.yml`, при необходимости скопировать в `.github/workflows/release.yml`):
- `SIGNING_KEYSTORE_BASE64` — base64 релизного `.jks`
- `SIGNING_STORE_PASSWORD`
- `SIGNING_KEY_ALIAS`
- `SIGNING_KEY_PASSWORD`
