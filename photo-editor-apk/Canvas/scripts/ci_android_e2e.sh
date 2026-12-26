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

set +e
./gradlew --no-daemon connectedDebugAndroidTest \
  -PincludeX86TestAbi=true --stacktrace 2>&1 | tee "$OUT/gradle-connectedAndroidTest.log"
TEST_EXIT=${PIPESTATUS[0]}
set -e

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
# Keep device-side reports when ADB is still usable, but never let a lost
# emulator block the test artifact upload.
timeout 10s adb pull /sdcard/Android/data/dev.shell.photoeditor.dev/files/receipt-pipeline-report.txt \
  "$OUT/" 2>/dev/null || true
timeout 10s adb pull /sdcard/Android/data/dev.shell.photoeditor.dev/files/receipt-pipeline-output.png \
  "$OUT/" 2>/dev/null || true
timeout 10s adb pull /sdcard/Android/data/dev.shell.photoeditor.dev/files/receipt-pipeline-failure.txt \
  "$OUT/" 2>/dev/null || true
for file in \
  receipt-additional-digit-cases.txt \
  receipt-scan-3-to-7.png \
  receipt-scan-4-to-9.png \
  synthetic-digit-matrix-report.txt \
  synthetic-scan-3-to-7.png \
  synthetic-scan-4-to-9.png \
  synthetic-scan-5-to-0.png \
  synthetic-3-to-7.png \
  synthetic-4-to-9.png \
  synthetic-5-to-0.png; do
  timeout 10s adb pull "/sdcard/Android/data/dev.shell.photoeditor.dev/files/$file" "$OUT/" 2>/dev/null || true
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
