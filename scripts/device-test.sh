#!/bin/bash
# Installs the app and its tests, grants what a person would tap through, runs them, collects screenshots.
set -o pipefail
mkdir -p out
P=com.monroeworld.dirduo
./gradlew --no-daemon assembleRelease assembleReleaseAndroidTest 2>&1 | tee out/build.log | grep -E "^e: |FAILED|BUILD" | while IFS= read -r l; do case "$l" in *SUCCESS*) ;; *) echo "::error::$l";; esac; done
adb install -r -g app/build/outputs/apk/release/app-release.apk
adb install -r -g app/build/outputs/apk/androidTest/release/app-release-androidTest.apk
adb shell appops set $P MANAGE_EXTERNAL_STORAGE allow || true
adb shell settings put global hide_error_dialogs 1
# let a freshly booted system finish its own work first
sleep 45
adb shell am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS >/dev/null || true
adb logcat -c
timeout 900 adb shell am instrument -w -r -e timeout_msec 150000 -e notClass $P.Showcase $P.test/androidx.test.runner.AndroidJUnitRunner | tee out/tests.txt
# which tests started and how each one ended
grep -E "INSTRUMENTATION_STATUS: (test|stack)=|STATUS_CODE" out/tests.txt | tr -d '\r' | awk '/ test=/{t=$0; sub(/.*test=/,"",t)} /STATUS_CODE/{print t": "$2}' > out/summary.txt
echo "::notice::$(tr '\n' ' ' < out/summary.txt)"
# pictures for the README, with a tidy status bar, in both themes
adb shell settings put global sysui_demo_allowed 1
demo() { adb shell am broadcast -a com.android.systemui.demo -e command "$@" >/dev/null; }
for shade in light dark; do
  adb shell cmd uimode night $([ $shade = dark ] && echo yes || echo no)
  sleep 3
  demo enter; demo clock -e hhmm 1000; demo battery -e level 100 -e plugged false; demo network -e wifi show -e level 4 -e fully true; demo network -e mobile hide; demo notifications -e visible false
  timeout 200 adb shell am instrument -w -e class $P.Showcase -e shade $shade $P.test/androidx.test.runner.AndroidJUnitRunner | tee out/showcase-$shade.txt | tail -12
done
adb pull /sdcard/dirduo-shots out/shots || true
adb logcat -d > out/logcat.txt
if ! grep -q "OK (" out/tests.txt; then
  adb logcat -d | grep -E "AndroidRuntime|FATAL|ANR in" | tail -15 | while IFS= read -r l; do echo "::error::$l"; done
  grep -vE "^\s+at (org.junit|androidx.test|java.lang.reflect|android.app|java.util.concurrent|kotlin)|STATUS: (class|current|id|numtests|stream)|STATUS_CODE" out/tests.txt | head -50 | while IFS= read -r l; do [ -n "$l" ] && echo "::error::$l"; done
  exit 1
fi

# An older build finds this one, and updates to it through Android's own installer.
S=$(mktemp -d); V=$(sed -n 's/.*versionName = "\([0-9.]*\(-[a-z.0-9]*\)*\)".*/\1/p' app/build.gradle.kts | grep -v test | head -1)
mkdir "$S/v$V"; cp app/build/outputs/apk/release/app-release.apk "$S/v$V/DirDuo-$V.apk"
echo "[{\"tag_name\":\"v$V\",\"prerelease\":true,\"assets\":[{\"name\":\"DirDuo-$V.apk\",\"state\":\"uploaded\"}]}]" > "$S/feed.json"
./gradlew --no-daemon assembleRelease -PupdateTest=http://10.0.2.2:8099 > out/build-old.log 2>&1 || { tail -5 out/build-old.log; echo "::error::the old build failed"; exit 1; }
python3 -m http.server 8099 --directory "$S" > out/update-server.txt 2>&1 &
python3 scripts/update-test.py "$V"; r=$?
kill %1
exit $r
