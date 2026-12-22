#!/usr/bin/env bash
set -euo pipefail

MODULE_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
ASSET_DIR="$MODULE_DIR/app/src/main/assets"
DATA_FILE="$ASSET_DIR/phone.dat"

# 固定上游提交，避免构建时静默拉取到未经验证的新数据。
DATA_URL="https://raw.githubusercontent.com/jieeit/phone/62ad757490c8cd71d7456101bf7ea2629ca62f13/src/data/phone.dat"
EXPECTED_GIT_BLOB="802ba9a53b263d67ec287380a45a28d9e321828c"

mkdir -p "$ASSET_DIR"
curl --fail --location --retry 3 --retry-all-errors "$DATA_URL" --output "$DATA_FILE"

ACTUAL_GIT_BLOB="$(git hash-object "$DATA_FILE")"
if [[ "$ACTUAL_GIT_BLOB" != "$EXPECTED_GIT_BLOB" ]]; then
    echo "phone.dat verification failed: expected $EXPECTED_GIT_BLOB, got $ACTUAL_GIT_BLOB" >&2
    rm -f "$DATA_FILE"
    exit 1
fi

echo "Verified offline phone database: $ACTUAL_GIT_BLOB"
