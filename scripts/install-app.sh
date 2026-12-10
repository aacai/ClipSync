#!/usr/bin/env bash
# 把 createDistributable 打出来的 ClipSync.app 装进 /Applications，并用固定的开发证书重签。
# 屏幕录制/麦克风授权认的是「包标识 + 证书」；adhoc 每编译一次 cdhash 就变，
# 等于每次重装都要重新授权。Gradle daemon 拿不到钥匙串，所以签名放在这个脚本里做。
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
SOURCE="$ROOT/desktopApp/build/compose/binaries/main/app/ClipSync.app"
APP="${CLIPSYNC_APP_PATH:-/Applications/ClipSync.app}"
SOURCE_ID="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$SOURCE/Contents/Info.plist" 2>/dev/null || true)"
if [[ -d "$APP" ]]; then
  installed_id="$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$APP/Contents/Info.plist" 2>/dev/null || true)"
  if [[ "$installed_id" != "$SOURCE_ID" && ! -x "$APP/Contents/MacOS/ClipSync" ]]; then
    APP="$(dirname "$APP")/ClipSync Compose.app"
  fi
fi
IDENTITY="${CLIPSYNC_SIGN_IDENTITY:-}"
if [[ -z "$IDENTITY" ]]; then
  identities="$(security find-identity -v -p codesigning | awk '/"Apple Development:/{print $2}')"
  previous="$(codesign -dvv "$APP" 2>&1 | sed -n 's/^Authority=//p' | head -1 || true)"
  if [[ -n "$previous" ]]; then
    identities="$(security find-identity -v -p codesigning | awk -v certificate="$previous" 'index($0, "\"" certificate "\"") {print $2}')"
  fi
  if [[ -z "$identities" || "$identities" == *$'\n'* ]]; then
    echo "请通过 CLIPSYNC_SIGN_IDENTITY 指定一张可用的 Apple Development 签名证书" >&2
    exit 1
  fi
  IDENTITY="$identities"
fi

if [[ ! -d "$SOURCE" ]]; then
  echo "missing $SOURCE — run ./gradlew :desktopApp:createDistributable first" >&2
  exit 1
fi
if ! security find-identity -v -p codesigning | grep -F "$IDENTITY" >/dev/null; then
  echo "找不到签名证书：$IDENTITY —— 换证书等于让系统重新问一遍授权" >&2
  exit 1
fi

EXE="$APP/Contents/MacOS/ClipSync"
if [[ -d "$APP" ]] && [[ "$(/usr/libexec/PlistBuddy -c 'Print :CFBundleIdentifier' "$APP/Contents/Info.plist")" != "$SOURCE_ID" ]] && [[ ! -x "$EXE" ]]; then
  echo "目标路径已有其他应用：$APP" >&2
  exit 1
fi

STAGE="$(mktemp -d "$(dirname "$APP")/.clipsync-install.XXXXXX")"
trap 'rm -rf "$STAGE"' EXIT
STAGED_APP="$STAGE/ClipSync.app"
ditto "$SOURCE" "$STAGED_APP"
codesign --force --options runtime --sign "$IDENTITY" --preserve-metadata=entitlements "$STAGED_APP"
codesign --verify --deep --strict "$STAGED_APP"

if [[ -d "$APP" ]]; then
  if pgrep -f "$EXE" >/dev/null; then
    osascript -e "quit app id \"$SOURCE_ID\"" 2>/dev/null || true
    for _ in 1 2 3 4 5; do
      pgrep -f "$EXE" >/dev/null || break
      sleep 0.3
    done
  fi
  mv "$APP" "$STAGE/previous.app"
fi
if ! mv "$STAGED_APP" "$APP"; then
  if [[ -d "$STAGE/previous.app" ]]; then
    mv "$STAGE/previous.app" "$APP"
  fi
  exit 1
fi
open "$APP"
echo "installed -> $APP"
