#!/usr/bin/env bash
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
MODULE_ROOT="$(cd "$SCRIPT_DIR/.." && pwd)"
REPOSITORY_ROOT="$(cd "$MODULE_ROOT/.." && pwd)"
SOURCE_COMMIT="11c2edd3c20d6500ad3073c85a6c2ea14e6489fd"
DATABASE_URL="https://raw.githubusercontent.com/xdtianyu/PhoneNumber/$SOURCE_COMMIT/phone-number/src/main/res/raw/common.db"
LICENSE_URL="https://raw.githubusercontent.com/xdtianyu/PhoneNumber/$SOURCE_COMMIT/LICENSE"
EXPECTED_SIZE="82944"
EXPECTED_GIT_BLOB_SHA="8a416768fe099a1e4a3a9891c157394b23b945cd"
WORK_DIRECTORY="${RUNNER_TEMP:-/tmp}/call-log-special-number-source"
SOURCE_DATABASE="$WORK_DIRECTORY/common.db"
ASSET_DIRECTORY="$MODULE_ROOT/app/src/main/assets/call_log_lookup"

mkdir -p "$WORK_DIRECTORY" "$ASSET_DIRECTORY"

cleanup() {
    rm -f "$SOURCE_DATABASE"
}
trap cleanup EXIT

curl --fail --location --silent --show-error --retry 3 \
    "$DATABASE_URL" --output "$SOURCE_DATABASE"

ACTUAL_SIZE="$(wc -c < "$SOURCE_DATABASE" | tr -d '[:space:]')"
if [[ "$ACTUAL_SIZE" != "$EXPECTED_SIZE" ]]; then
    echo "Special-number source size mismatch: $ACTUAL_SIZE" >&2
    exit 1
fi

ACTUAL_GIT_BLOB_SHA="$(git -C "$REPOSITORY_ROOT" hash-object "$SOURCE_DATABASE")"
if [[ "$ACTUAL_GIT_BLOB_SHA" != "$EXPECTED_GIT_BLOB_SHA" ]]; then
    echo "Special-number source checksum mismatch: $ACTUAL_GIT_BLOB_SHA" >&2
    exit 1
fi

curl --fail --location --silent --show-error --retry 3 \
    "$LICENSE_URL" --output "$ASSET_DIRECTORY/LICENSE"
cp "$SCRIPT_DIR/NOTICE.md" "$ASSET_DIRECTORY/NOTICE.md"
python3 "$SCRIPT_DIR/build_special_numbers.py" \
    "$SOURCE_DATABASE" "$ASSET_DIRECTORY/special_numbers.dat"
