#!/usr/bin/env bash
#
# 构建 Android 调试安装包，并在有已连接 adb 设备/模拟器时安装、启动并检查活动是否保持运行。
# 真机上的联机对局交互仍需按 docs/zh/UncivCN/Simultaneous-authority.md 的人工验收步骤操作。
set -euo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

echo "[android] building debug APK"
./gradlew :android:assembleDebug
APK="$ROOT/android/build/outputs/apk/debug/UncivCN-debug.apk"
[[ -f "$APK" ]] || { echo "[android] APK not found: $APK" >&2; exit 1; }
echo "[android] built: $APK ($(stat -c%s "$APK") bytes)"

SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/home/devuser/Android/Sdk}}"
AAPT="$(find "$SDK/build-tools" -maxdepth 2 -type f -name aapt 2>/dev/null | sort -V | tail -1 || true)"
if [[ -n "$AAPT" ]]; then
  "$AAPT" dump badging "$APK" | grep -E '^(package:|launchable-activity:)' | head -2
fi

if ! command -v adb >/dev/null 2>&1; then
  echo "[android] adb not available; build-only acceptance passed"
  exit 0
fi
DEVICE="${ANDROID_SERIAL:-$(adb devices | awk 'NR>1 && $2=="device" { print $1; exit }')}"
if [[ -z "$DEVICE" ]]; then
  echo "[android] no online adb device; build-only acceptance passed"
  echo "[android] connect a device and rerun for install/launch smoke"
  exit 0
fi

echo "[android] installing on $DEVICE"
adb -s "$DEVICE" install -r "$APK" >/dev/null
adb -s "$DEVICE" shell am force-stop com.unciv.app.cn
echo "[android] launching com.unciv.app.cn/com.unciv.app.AndroidLauncher"
adb -s "$DEVICE" shell am start -W -n com.unciv.app.cn/com.unciv.app.AndroidLauncher | tail -5
sleep 8
PID="$(adb -s "$DEVICE" shell pidof com.unciv.app.cn 2>/dev/null | tr -d '\r' || true)"
if [[ -z "$PID" ]]; then
  echo "[android] app process is not running after launch" >&2
  adb -s "$DEVICE" logcat -d -t 200 | grep -E "FATAL EXCEPTION|AndroidRuntime" -A20 >&2 || true
  exit 1
fi
RESUMED="$(adb -s "$DEVICE" shell dumpsys activity activities 2>/dev/null | grep -E 'ResumedActivity.*com\.unciv\.app\.cn|topResumedActivity.*com\.unciv\.app\.cn' | head -1 || true)"
if [[ -z "$RESUMED" ]]; then
  echo "[android] app process $PID is not the resumed activity" >&2
  adb -s "$DEVICE" shell dumpsys activity activities | grep -E 'ResumedActivity|topResumedActivity' | head -5 >&2 || true
  exit 1
fi
echo "[android] launch smoke passed: pid=$PID"
echo "[android] manual acceptance: open a synchronized room and verify create/join/ready/checkpoint updates"
