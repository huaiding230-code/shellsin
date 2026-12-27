#!/usr/bin/env bash
set -euo pipefail

: "${GITHUB_WORKSPACE:?GITHUB_WORKSPACE is not set}"

PROJECT_DIR="$GITHUB_WORKSPACE/photo-editor-apk/Canvas"
REQUIRED_FILES=(
  "$PROJECT_DIR/gradlew"
  "$PROJECT_DIR/scripts/ci_android_e2e.sh"
  "$PROJECT_DIR/app/src/androidTest/assets/models/ocr_det.onnx"
  "$PROJECT_DIR/app/src/androidTest/assets/models/ocr_rec.onnx"
  "$PROJECT_DIR/app/src/androidTest/assets/models/ocr_rec.yml"
  "$PROJECT_DIR/app/src/androidTest/assets/models/garnet_512.onnx"
  "$PROJECT_DIR/app/src/androidTest/assets/regression/receipt_monospace.png"
  "$PROJECT_DIR/app/src/androidTest/assets/regression/user_receipt_5618.png"
)

# Validate the real image and every model before the emulator boots.
# The emulator runner owns ADB lifecycle; this script must not kill, restart,
# reconnect, or poll ADB while the runner is bringing the device online.
for required_file in "${REQUIRED_FILES[@]}"; do
  if [[ ! -s "$required_file" ]]; then
    printf 'Android E2E preflight failed: required file is missing or empty: %s\\n' "$required_file" >&2
    exit 1
  fi
done

chmod +x "$PROJECT_DIR/gradlew"

AVD_CONFIG="${ANDROID_AVD_HOME:-$HOME/.android/avd}/test.avd/config.ini"
if [[ -f "$AVD_CONFIG" ]]; then
  set_avd_setting() {
    local key="$1"
    local value="$2"
    if grep -q "^$key=" "$AVD_CONFIG"; then
      sed -i "s|^$key=.*|$key=$value|" "$AVD_CONFIG"
    else
      printf '%s=%s\\n' "$key" "$value" >> "$AVD_CONFIG"
    fi
  }
  # Hosted runners expose four vCPUs; the previous AVD was capped at two.
  set_avd_setting "hw.cpu.ncore" "4"
  set_avd_setting "hw.ramSize" "4096"
  set_avd_setting "vm.heapSize" "512"
  # NFC is unused by Photo Editor and its API 37 HAL repeatedly restarted in CI.
  set_avd_setting "hw.nfc" "no"
  printf 'Configured AVD: 4 vCPUs, 4096 MiB RAM, 512 MiB VM heap, NFC disabled.\\n'
else
  printf 'Android AVD config not found before launch: %s\\n' "$AVD_CONFIG" >&2
  exit 1
fi

printf 'Android E2E preflight passed: %s; %s required files present, including the original 974x1615 receipt.\\n' \
  "$PROJECT_DIR" "${#REQUIRED_FILES[@]}"
