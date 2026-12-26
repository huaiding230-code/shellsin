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
printf 'Android E2E preflight passed: %s; %s required files present, including the original 974x1615 receipt.\\n' \
  "$PROJECT_DIR" "${#REQUIRED_FILES[@]}"
