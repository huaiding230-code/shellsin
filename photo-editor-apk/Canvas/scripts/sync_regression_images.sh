#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(git rev-parse --show-toplevel)"
DEST="${REPO_ROOT}/photo-editor-apk/Canvas/testdata/regression/images"
mkdir -p "$DEST"

download() {
  local filename="$1"
  local url="$2"
  local minimum_bytes="$3"
  local target="${DEST}/${filename}"

  if [[ -s "$target" ]]; then
    echo "Present: $filename"
    return
  fi

  echo "Downloading: $filename"
  curl --fail --location --retry 3 --retry-delay 2 \
    --user-agent "shellsin-photo-editor-regression-corpus/1.0" \
    "$url" --output "$target"

  test -s "$target"
  local bytes
  bytes="$(stat -c '%s' "$target")"
  if (( bytes < minimum_bytes )); then
    echo "Downloaded fixture is unexpectedly small: $filename ($bytes bytes)" >&2
    exit 1
  fi
  file "$target"
}

download "test_ocr_document.jpg" \
  "https://upload.wikimedia.org/wikipedia/commons/7/75/Test_OCR_document.jpg" 100000
download "receipt_monospace.png" \
  "https://upload.wikimedia.org/wikipedia/commons/8/86/Example_Reciept_001.png" 20000
download "invoice_persian_photo.jpg" \
  "https://upload.wikimedia.org/wikipedia/commons/9/9a/Invoice_01.jpg" 100000
download "japanese_sign_dog.jpg" \
  "https://upload.wikimedia.org/wikipedia/commons/c/c0/Japanese_Street_Signs_%2828175093766%29.jpg" 100000
download "japanese_sign_climb.jpg" \
  "https://upload.wikimedia.org/wikipedia/commons/6/68/Japanese_Street_Signs_%2827593271983%29.jpg" 100000
download "japanese_sign_photo.jpg" \
  "https://upload.wikimedia.org/wikipedia/commons/d/da/Japan_-_Street_Signs_%2830763565080%29.jpg" 100000
download "thermal_vote_sample.jpg" \
  "https://upload.wikimedia.org/wikipedia/commons/3/3a/Mention_printing_vote_sample_Thermal_paper_version.jpg" 100000
download "dot_matrix_delivery.jpg" \
  "https://upload.wikimedia.org/wikipedia/commons/4/4f/%22Delivery%22%2C_printed_in_a_bold%2C_large_font_on_a_dot_matrix_printer.jpg" 100000
download "antique_book_curved_page.jpg" \
  "https://upload.wikimedia.org/wikipedia/commons/b/b0/Antique_book_page_turning.jpg" 100000
download "typewriter_photo.jpg" \
  "https://upload.wikimedia.org/wikipedia/commons/f/f2/Typewriter-writed_paper.jpg" 100000

(
  cd "$DEST"
  sha256sum \
    test_ocr_document.jpg \
    receipt_monospace.png \
    invoice_persian_photo.jpg \
    japanese_sign_dog.jpg \
    japanese_sign_climb.jpg \
    japanese_sign_photo.jpg \
    thermal_vote_sample.jpg \
    dot_matrix_delivery.jpg \
    antique_book_curved_page.jpg \
    typewriter_photo.jpg \
    > SHA256SUMS
  sha256sum --check SHA256SUMS
)
