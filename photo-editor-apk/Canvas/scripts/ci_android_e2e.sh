#!/usr/bin/env bash
set -euo pipefail

: "${GITHUB_WORKSPACE:?GITHUB_WORKSPACE is not set}"
: "${RUNNER_TEMP:?RUNNER_TEMP is not set}"

OUT="$RUNNER_TEMP/photo-editor-e2e-output"
PROJECT_DIR="$GITHUB_WORKSPACE/photo-editor-apk/Canvas"
mkdir -p "$OUT"
SERIAL="${ANDROID_SERIAL:-emulator-5554}"

adb devices -l > "$OUT/adb-devices-before-test.txt" 2>&1
adb -s "$SERIAL" shell getprop sys.boot_completed > "$OUT/emulator-boot-completed.txt" 2>&1

cd "$PROJECT_DIR"
chmod +x ./gradlew

LOGCAT_PID=""
stop_progress_logcat() {
  if [[ -n "${LOGCAT_PID:-}" ]]; then
    kill "$LOGCAT_PID" 2>/dev/null || true
    wait "$LOGCAT_PID" 2>/dev/null || true
    LOGCAT_PID=""
  fi
}
trap stop_progress_logcat EXIT INT TERM

adb -s "$SERIAL" logcat -v threadtime \
  -s PhotoEditorE2E:I ReceiptMultiDigit:I AndroidJUnitRunner:I AndroidRuntime:E \
  > "$OUT/emulator-progress.log" 2>&1 &
LOGCAT_PID=$!

set +e
./gradlew --no-daemon connectedDebugAndroidTest \
  -PincludeX86TestAbi=true --stacktrace --console=plain 2>&1 | tee "$OUT/gradle-connectedAndroidTest.log"
TEST_EXIT=${PIPESTATUS[0]}
set -e
stop_progress_logcat

# Gradle stores the useful per-test failure detail in these reports. Copy them
# before returning the failing exit code so the GitHub artifact keeps the exact
# test class, method, assertion message, stack and device test result.
REPORT_DIRS=(
  "$PROJECT_DIR/app/build/reports/androidTests/connected/debug"
  "$PROJECT_DIR/app/build/outputs/androidTest-results/connected/debug"
  "$PROJECT_DIR/app/build/outputs/androidTest-results/connected"
)
for report_dir in "${REPORT_DIRS[@]}"; do
  if [[ -d "$report_dir" ]]; then
    relative="${report_dir#"$PROJECT_DIR/app/build/"}"
    destination="$OUT/android-test-reports/$relative"
    mkdir -p "$destination"
    cp -a "$report_dir/." "$destination/"
  fi
done

python3 - "$OUT/android-test-reports" "$OUT/test-failure-summary.txt" <<'PY'
import glob
import os
import sys
import xml.etree.ElementTree as ET

report_root, output_path = sys.argv[1:]
reports = glob.glob(os.path.join(report_root, "**", "TEST-*.xml"), recursive=True)
lines = [f"XML test reports found: {len(reports)}"]
for path in reports:
    try:
        root = ET.parse(path).getroot()
    except Exception as exc:
        lines.append(f"Could not parse {path}: {exc}")
        continue
    lines.append(
        f"{os.path.basename(path)}: tests={root.attrib.get('tests', '?')}, "
        f"failures={root.attrib.get('failures', '?')}, errors={root.attrib.get('errors', '?')}, "
        f"skipped={root.attrib.get('skipped', '?')}"
    )
    for case in root.iter("testcase"):
        for kind in ("failure", "error"):
            for failure in case.findall(kind):
                lines.append(
                    f"FAILED {case.attrib.get('classname', '?')}#{case.attrib.get('name', '?')}: "
                    f"{failure.attrib.get('message', '').strip()}"
                )
                detail = (failure.text or "").strip()
                if detail:
                    lines.append(detail[:12000])
with open(output_path, "w", encoding="utf-8") as handle:
    handle.write("\n".join(lines) + "\n")
PY

cd "$GITHUB_WORKSPACE"
# Pull test images and the report from public shared storage. Instrumentation APK
# cleanup can uninstall the app and remove /Android/data/<package>/files, so
# MediaStore is the durable hand-off for test artefacts.
SHARED_PICTURES="/sdcard/Pictures/PhotoEditorE2E"
SHARED_DOWNLOADS="/sdcard/Download/PhotoEditorE2E"
mkdir -p "$OUT/shared-media/Pictures" "$OUT/shared-media/Downloads"
timeout 15s adb shell ls -la "$SHARED_PICTURES" > "$OUT/shared-media-pictures-list.txt" 2>&1 || true
timeout 30s adb pull "$SHARED_PICTURES/." "$OUT/shared-media/Pictures/" > "$OUT/shared-media-pictures-pull.txt" 2>&1 || true
timeout 15s adb shell ls -la "$SHARED_DOWNLOADS" > "$OUT/shared-media-downloads-list.txt" 2>&1 || true
timeout 30s adb pull "$SHARED_DOWNLOADS/." "$OUT/shared-media/Downloads/" > "$OUT/shared-media-downloads-pull.txt" 2>&1 || true

# Keep the app-specific directory pull as an optional fallback.
APP_PACKAGE="$(adb shell pm list packages 2>/dev/null | tr -d '\r' | sed -n 's/^package://p' | grep '^dev.shell.photoeditor' | sort | tail -n 1 || true)"
printf '%s\n' "${APP_PACKAGE:-not-found}" > "$OUT/app-package.txt"
if [[ -n "$APP_PACKAGE" ]]; then
  DEVICE_FILES="/sdcard/Android/data/$APP_PACKAGE/files"
  timeout 15s adb shell ls -la "$DEVICE_FILES" > "$OUT/device-app-files-list.txt" 2>&1 || true
  mkdir -p "$OUT/device-app-files"
  timeout 30s adb pull "$DEVICE_FILES/." "$OUT/device-app-files/" > "$OUT/device-app-files-pull.txt" 2>&1 || true
else
  echo "No installed dev.shell.photoeditor package was found." > "$OUT/device-app-files-list.txt"
fi

# Keep the named report files at artifact root for quick inspection as well.
for file in \
  receipt-pipeline-report.txt \
  receipt-pipeline-output.png \
  receipt-pipeline-failure.txt \
  receipt-additional-digit-cases.txt \
  receipt-real-multidigit-report.txt \
  receipt-real-multidigit-failure.txt \
  receipt-real-multidigit-batch.png \
  receipt-real-font-library-fallback.png \
  receipt-real-scan-3-to-8.png receipt-real-scan-4-to-9.png \
  receipt-real-scan-5-to-0.png receipt-real-scan-6-to-8.png \
  receipt-real-scan-7-to-8.png receipt-real-scan-2-to-9.png \
  receipt-real-scan-5-to-6.png \
  synthetic-digit-matrix-report.txt \
  synthetic-scan-3-to-7.png synthetic-scan-4-to-9.png \
  synthetic-scan-5-to-0.png synthetic-scan-6-to-8.png \
  synthetic-scan-2-to-9.png synthetic-scan-7-to-8.png \
  synthetic-scan-5-to-6.png synthetic-receipt-five-target-batch.png \
  synthetic-receipt-two-target-batch.png; do
  if [[ -n "$APP_PACKAGE" ]]; then
    timeout 10s adb pull "$DEVICE_FILES/$file" "$OUT/" 2>/dev/null || true
  fi
done

set +e
timeout 10s adb devices -l > "$OUT/adb-devices-after-test.txt" 2>&1
ADB_DEVICES_EXIT=$?
timeout 15s adb -s "$SERIAL" logcat -d -t 8000 -v threadtime > "$OUT/emulator-logcat.txt" 2>&1
ADB_LOGCAT_EXIT=$?
set -e
printf '%s\\n' "$ADB_DEVICES_EXIT" > "$OUT/adb-devices-after-test-exit-code.txt"
printf '%s\\n' "$ADB_LOGCAT_EXIT" > "$OUT/emulator-logcat-exit-code.txt"
cp "$RUNNER_TEMP/photo-editor-adb-recovery.log" "$OUT/" 2>/dev/null || true

printf 'Android instrumentation exit code: %s\n' "$TEST_EXIT" | tee "$OUT/test-exit-code.txt"
exit "$TEST_EXIT"
