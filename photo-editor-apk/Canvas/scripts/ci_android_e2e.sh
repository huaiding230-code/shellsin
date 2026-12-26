#!/usr/bin/env bash
set -uo pipefail

: "\${GITHUB_WORKSPACE:?GITHUB_WORKSPACE is not set}"
: "\${RUNNER_TEMP:?RUNNER_TEMP is not set}"

OUT="$RUNNER_TEMP/photo-editor-e2e-output"
mkdir -p "$OUT"
SERIAL="\${ANDROID_SERIAL:-emulator-5554}"

adb devices -l > "$OUT/adb-devices-before-test.txt" 2>&1
adb -s "$SERIAL" shell getprop sys.boot_completed > "$OUT/emulator-boot-completed.txt" 2>&1

cd "$GITHUB_WORKSPACE/photo-editor-apk/Canvas"
chmod +x ./gradlew

set +e
./gradlew --no-daemon connectedDebugAndroidTest \
  -PincludeX86TestAbi=true --stacktrace 2>&1 | tee "$OUT/gradle-connectedAndroidTest.log"
TEST_EXIT=\${PIPESTATUS[0]}
set -e

cd "$GITHUB_WORKSPACE"
adb pull /sdcard/Android/data/dev.shell.photoeditor.dev/files/receipt-pipeline-report.txt \
  "$OUT/" 2>/dev/null || true
adb pull /sdcard/Android/data/dev.shell.photoeditor.dev/files/receipt-pipeline-output.png \
  "$OUT/" 2>/dev/null || true
adb pull /sdcard/Android/data/dev.shell.photoeditor.dev/files/receipt-pipeline-failure.txt \
  "$OUT/" 2>/dev/null || true
adb -s "$SERIAL" logcat -d -t 8000 -v threadtime > "$OUT/emulator-logcat.txt" 2>&1 || true
cp "$RUNNER_TEMP/photo-editor-adb-recovery.log" "$OUT/" 2>/dev/null || true

printf 'Android instrumentation exit code: %s\n' "$TEST_EXIT" | tee "$OUT/test-exit-code.txt"
exit "$TEST_EXIT"
