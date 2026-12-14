#!/usr/bin/env bash
set -euo pipefail

ROOT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT_DIR"

REPO_SLUG="${1:-isamax31548-hub/zulip-web-android}"

if ! command -v gh >/dev/null 2>&1; then
  echo "Ошибка: GitHub CLI (gh) не установлен." >&2
  exit 1
fi

if ! gh auth status >/dev/null 2>&1; then
  echo "Требуется авторизация GitHub CLI. Выполните: gh auth login" >&2
  exit 1
fi

VERSION_NAME="$(grep -E 'versionName\s*=' app/build.gradle.kts | sed -E 's/.*"([^"]+)".*/\1/' | head -n1)"
VERSION_CODE="$(grep -E 'versionCode\s*=' app/build.gradle.kts | sed -E 's/[^0-9]*([0-9]+).*/\1/' | head -n1)"
TAG="v${VERSION_NAME}"

if [[ -z "$VERSION_NAME" || -z "$VERSION_CODE" ]]; then
  echo "Не удалось определить versionName / versionCode из app/build.gradle.kts" >&2
  exit 1
fi

if [[ ! -f "app/build/outputs/apk/release/app-release.apk" ]]; then
  echo "Собираю релизный APK..."
  ./gradlew :app:testDebugUnitTest :app:lintRelease :app:assembleRelease
fi

APK_SRC="app/build/outputs/apk/release/app-release.apk"
TMP_DIR="$(mktemp -d)"
trap 'rm -rf "$TMP_DIR"' EXIT
APK_ASSET="$TMP_DIR/zulip-web-${VERSION_NAME}.apk"
cp "$APK_SRC" "$APK_ASSET"
SHA256="$(shasum -a 256 "$APK_ASSET" | awk '{print $1}')"

if ! gh repo view "$REPO_SLUG" >/dev/null 2>&1; then
  echo "Создаю публичный репозиторий $REPO_SLUG на GitHub..."
  gh repo create "$REPO_SLUG" --public --source="$ROOT_DIR" --remote=origin --description "Zulip Web Android client (Chromium 160 Blink, push-free background notifications, auto-update)"
elif ! git remote get-url origin >/dev/null 2>&1; then
  git remote add origin "https://github.com/${REPO_SLUG}.git"
fi

gh auth setup-git
git push -u origin main

if ! git rev-parse "$TAG" >/dev/null 2>&1; then
  git tag -a "$TAG" -m "Release $TAG"
fi
git push origin "$TAG"

NOTES_FILE="$TMP_DIR/notes.txt"
cat > "$NOTES_FILE" <<EOF
Релиз Zulip Web ${TAG} (arm64-v8a).

versionCode: ${VERSION_CODE}
sha256: ${SHA256}
EOF

if gh release view "$TAG" --repo "$REPO_SLUG" >/dev/null 2>&1; then
  gh release upload "$TAG" "$APK_ASSET" --clobber --repo "$REPO_SLUG"
  gh release edit "$TAG" --notes-file "$NOTES_FILE" --repo "$REPO_SLUG"
else
  gh release create "$TAG" "$APK_ASSET" \
    --repo "$REPO_SLUG" \
    --title "Zulip Web ${TAG}" \
    --notes-file "$NOTES_FILE"
fi

echo "Опубликовано: https://github.com/${REPO_SLUG}/releases/tag/${TAG}"
