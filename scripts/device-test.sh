#!/bin/bash
# Installs the app and its tests, grants what a person would tap through, runs them, collects screenshots.
set -o pipefail
mkdir -p out
P=com.monroeworld.dirduo
./gradlew --no-daemon assembleDebug assembleDebugAndroidTest 2>&1 | tee out/build.log | grep -E "^e: |FAILED|BUILD" | while IFS= read -r l; do case "$l" in *SUCCESS*) ;; *) echo "::error::$l";; esac; done
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
adb install -r -g app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell appops set $P MANAGE_EXTERNAL_STORAGE allow || true
adb logcat -c
adb shell am instrument -w $P.test/androidx.test.runner.AndroidJUnitRunner | tee out/tests.txt
adb pull /sdcard/Android/data/$P/files/shots out/ || true
adb logcat -d > out/logcat.txt
if ! grep -q "^OK (" out/tests.txt; then
  grep -vE "^\s+at (org.junit|androidx.test|java.lang.reflect|android.app)" out/tests.txt | head -50 | while IFS= read -r l; do [ -n "$l" ] && echo "::error::$l"; done
  exit 1
fi
