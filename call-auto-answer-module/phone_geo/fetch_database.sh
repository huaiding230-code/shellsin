#!/usr/bin/env bash
set -euo pipefail

MODULE_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
REPOSITORY_ROOT="$(cd "$MODULE_ROOT/.." && pwd)"
DATABASE_URL="https://raw.githubusercontent.com/kurisu994/phone_data/da7649e986eed8f9a24c5ded6895014708ff0eaf/phone.dat"
EXPECTED_SIZE="4665431"
EXPECTED_GIT_BLOB_SHA="9f7c951cda9f8513074f753c720c05d4f005a01a"
DESTINATION="$MODULE_ROOT/app/src/main/assets/phone_geo/phone.dat"
TEMPORARY="$DESTINATION.tmp"

ASSET_DIRECTORY="$(dirname "$DESTINATION")"
mkdir -p "$ASSET_DIRECTORY"
cp "$MODULE_ROOT/phone_geo/LICENSE" "$ASSET_DIRECTORY/LICENSE"
cp "$MODULE_ROOT/phone_geo/NOTICE.md" "$ASSET_DIRECTORY/NOTICE.md"

if [[ -f "$DESTINATION" ]] \
    && [[ "$(wc -c < "$DESTINATION" | tr -d '[:space:]')" == "$EXPECTED_SIZE" ]] \
    && [[ "$(git -C "$REPOSITORY_ROOT" hash-object "$DESTINATION")" == "$EXPECTED_GIT_BLOB_SHA" ]]; then
    echo "Phone geo database already verified."
    exit 0
fi

cleanup() {
    rm -f "$TEMPORARY"
}
trap cleanup EXIT

curl --fail --location --silent --show-error --retry 3 \
    "$DATABASE_URL" \
    --output "$TEMPORARY"

ACTUAL_SIZE="$(wc -c < "$TEMPORARY" | tr -d '[:space:]')"
if [[ "$ACTUAL_SIZE" != "$EXPECTED_SIZE" ]]; then
    echo "Phone geo database size mismatch: $ACTUAL_SIZE" >&2
    exit 1
fi

ACTUAL_GIT_BLOB_SHA="$(git -C "$REPOSITORY_ROOT" hash-object "$TEMPORARY")"
if [[ "$ACTUAL_GIT_BLOB_SHA" != "$EXPECTED_GIT_BLOB_SHA" ]]; then
    echo "Phone geo database checksum mismatch: $ACTUAL_GIT_BLOB_SHA" >&2
    exit 1
fi

mv "$TEMPORARY" "$DESTINATION"
trap - EXIT
echo "Phone geo database verified and staged for APK packaging."
