#!/bin/bash
# Installs the app and its tests, grants what a person would tap through, runs them, collects screenshots.
set -o pipefail
mkdir -p out
P=com.monroeworld.dirduo
./gradlew --no-daemon assembleDebug assembleDebugAndroidTest 2>&1 | tee out/build.log | grep -E "^e: |FAILED|BUILD" | while IFS= read -r l; do case "$l" in *SUCCESS*) ;; *) echo "::error::$l";; esac; done
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell appops set $P MANAGE_EXTERNAL_STORAGE allow || true
adb shell settings put global hide_error_dialogs 1
# let a freshly booted system finish its own work first
sleep 45
adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null || true
adb logcat -c
timeout 900 adb shell am instrument -w -r -e timeout_msec 150000 $P.test/androidx.test.runner.AndroidJUnitRunner | tee out/tests.txt
# which tests started and how each one ended
grep -E "INSTRUMENTATION_STATUS: (test|stack)=|STATUS_CODE" out/tests.txt | tr -d '\r' | awk '/ test=/{t=$0; sub(/.*test=/,"",t)} /STATUS_CODE/{print t": "$2}' > out/summary.txt
echo "::notice::$(tr '\n' ' ' < out/summary.txt)"
adb pull /sdcard/dirduo-shots out/shots || true
adb logcat -d > out/logcat.txt
if ! grep -q "OK (" out/tests.txt; then
  adb logcat -d | grep -E "AndroidRuntime|FATAL|ANR in" | tail -15 | while IFS= read -r l; do echo "::error::$l"; done
  grep -vE "^\s+at (org.junit|androidx.test|java.lang.reflect|android.app|java.util.concurrent|kotlin)|STATUS: (class|current|id|numtests|stream)|STATUS_CODE" out/tests.txt | head -50 | while IFS= read -r l; do [ -n "$l" ] && echo "::error::$l"; done
  exit 1
fi
