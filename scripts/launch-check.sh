#!/usr/bin/env bash
# Installs an APK on the connected emulator, opens every main screen and fails if the app crashes or closes.
set -euo pipefail
APK="$1"
APP=com.aistudio.novelhoarder.tmtlrd.v2
mkdir -p screens
adb install -r "$APK"
adb shell pm grant "$APP" android.permission.POST_NOTIFICATIONS || true
# The very first start of a fresh emulator is slow; let it settle before measuring.
adb shell am start -W -n "$APP/com.example.MainActivity" || true
sleep 20
for screen in home library scrape updates plugins settings; do
  if [ "$screen" = home ]; then route=(); else route=(--es open_route "$screen"); fi
  adb shell am start -W -S -n "$APP/com.example.MainActivity" "${route[@]}" | tee start.txt
  grep -q "Status: ok" start.txt
  sleep 6
  adb exec-out screencap -p > "screens/$screen.png"
  if ! adb shell pidof "$APP" > /dev/null || adb logcat -b crash -d | grep -q "$APP"; then
    echo "::error::The app crashed or closed on the $screen screen"
    adb logcat -b crash -d
    exit 1
  fi
  adb shell dumpsys activity activities | grep -m1 -E "(topResumedActivity|mResumedActivity|ResumedActivity).*$APP" ||
    { echo "::error::The app is not in front on the $screen screen"; exit 1; }
done
echo "Every screen opened."
