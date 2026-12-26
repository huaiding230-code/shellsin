#!/usr/bin/env bash
set -euo pipefail

: "${GITHUB_WORKSPACE:?GITHUB_WORKSPACE is not set}"
: "${RUNNER_TEMP:?RUNNER_TEMP is not set}"

PROJECT_DIR="$GITHUB_WORKSPACE/photo-editor-apk/Canvas"
REQUIRED_FILES=(
  "$PROJECT_DIR/gradlew"
  "$PROJECT_DIR/scripts/ci_android_e2e.sh"
  "$PROJECT_DIR/app/src/androidTest/assets/models/ocr_det.onnx"
  "$PROJECT_DIR/app/src/androidTest/assets/models/ocr_rec.onnx"
  "$PROJECT_DIR/app/src/androidTest/assets/models/ocr_rec.yml"
  "$PROJECT_DIR/app/src/androidTest/assets/models/garnet_512.onnx"
  "$PROJECT_DIR/app/src/androidTest/assets/regression/receipt_monospace.png"
)

# Validate every input before the emulator spends time booting.
for required_file in "${REQUIRED_FILES[@]}"; do
  if [[ ! -s "$required_file" ]]; then
    printf 'Android E2E preflight failed: required file is missing or empty: %s\n' "$required_file" >&2
    exit 1
  fi
done
chmod +x "$PROJECT_DIR/gradlew"
printf 'Android E2E preflight passed: %s; %s required files present.\n' "$PROJECT_DIR" "${#REQUIRED_FILES[@]}"

LOG="$RUNNER_TEMP/photo-editor-adb-recovery.log"
MONITOR="$RUNNER_TEMP/photo-editor-adb-monitor.sh"
PID_FILE="$RUNNER_TEMP/photo-editor-adb-monitor.pid"

adb kill-server >/dev/null 2>&1 || true
adb start-server

cat > "$MONITOR" <<'MONITOR'
#!/usr/bin/env bash
set -u
: "${RUNNER_TEMP:?RUNNER_TEMP is not set}"
LOG="$RUNNER_TEMP/photo-editor-adb-recovery.log"
for attempt in $(seq 1 450); do
  state="$(adb devices | awk '/^emulator-[0-9]+[[:space:]]/ {print $2; exit}')"
  boot="not-ready"
  if [ "$state" = "device" ]; then
    boot="$(adb -s emulator-5554 shell getprop sys.boot_completed 2>/dev/null || true)"
  fi
  printf '%s adb_state=%s boot=%s attempt=%s\n' \
    "$(date -Is)" "${state:-missing}" "${boot:-unavailable}" "$attempt" >> "$LOG"
  if [ "$state" = "device" ] && [ "$boot" = "1" ]; then
    printf '%s emulator_boot_complete=1\n' "$(date -Is)" >> "$LOG"
    exit 0
  fi
  if [ "$state" = "offline" ]; then
    adb reconnect offline >/dev/null 2>&1 || true
  fi
  sleep 2
done
printf '%s emulator_monitor_timeout=1\n' "$(date -Is)" >> "$LOG"
MONITOR
chmod +x "$MONITOR"
nohup bash "$MONITOR" >> "$LOG" 2>&1 </dev/null &
echo "$!" > "$PID_FILE"
printf 'Started ADB recovery monitor pid=%s log=%s\n' "$(cat "$PID_FILE")" "$LOG"
