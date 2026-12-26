# Character replacement visual regression corpus

This folder contains **test-only source images** for the image text-replacement pipeline. They are not packaged into the release APK.

## Test intent

The first acceptance target is perceptual: at normal viewing size, a replacement should not be conspicuous. Each case is assessed on:

1. glyph size and aspect ratio;
2. foreground color and opacity;
3. edge smoothness and antialiasing;
4. top/bottom alignment, baseline and position;
5. glyph shape, stroke weight and character spacing;
6. background restoration and collateral changes to adjacent content.

A correct OCR label or a non-empty replacement is not a pass. A case passes only when the visible result is natural and the pixel audit does not identify a material defect.

## Corpus

All initial external fixtures below are published under **CC0 1.0** on Wikimedia Commons. The license and attribution page are recorded for each file. Original files are downloaded without resizing or recompression.

| File | Purpose | Source / author | License |
|---|---|---|---|
| `test_ocr_document.jpg` | Clean printed multi-column page; varied serif text | [Test OCR document](https://commons.wikimedia.org/wiki/File:Test_OCR_document.jpg), Kaldari | CC0 1.0 |
| `receipt_monospace.png` | Clean monospaced receipt with digits, punctuation and mixed widths | [Example Reciept 001](https://commons.wikimedia.org/wiki/File:Example_Reciept_001.png), DoubleCritch | CC0 1.0 |
| `invoice_persian_photo.jpg` | Real photographed colored invoice; low contrast, handwriting and printed labels | [Invoice 01](https://commons.wikimedia.org/wiki/File:Invoice_01.jpg), Shams948 | CC0 1.0 |
| `japanese_sign_dog.jpg` | Outdoor Japanese sign; photographed surface, perspective and weathering | [Japanese Street Signs 28175093766](https://commons.wikimedia.org/wiki/File:Japanese_Street_Signs_%2828175093766%29.jpg), franck injapan | CC0 1.0 |
| `japanese_sign_climb.jpg` | Outdoor Japanese sign; photographed text on a sign surface | [Japanese Street Signs 27593271983](https://commons.wikimedia.org/wiki/File:Japanese_Street_Signs_%2827593271983%29.jpg), franck injapan | CC0 1.0 |
| `japanese_sign_photo.jpg` | Japanese/English sign photographed outdoors | [Japan - Street Signs 30763565080](https://commons.wikimedia.org/wiki/File:Japan_-_Street_Signs_%2830763565080%29.jpg), franck injapan | CC0 1.0 |
| `thermal_vote_sample.jpg` | Japanese thermal-paper print; photographic texture and dot/thermal edges | [Mention printing vote sample - Thermal paper](https://commons.wikimedia.org/wiki/File:Mention_printing_vote_sample_Thermal_paper_version.jpg), Ootahara | CC0 1.0 |
| `dot_matrix_delivery.jpg` | Macro photograph of dot-matrix receipt printing; deliberately unusual double-pass edges | [Delivery - dot matrix printer](https://commons.wikimedia.org/wiki/File:%22Delivery%22%2C_printed_in_a_bold%2C_large_font_on_a_dot_matrix_printer.jpg), Psiĥedelisto | CC0 1.0 |
| `antique_book_curved_page.jpg` | Curved page and perspective distortion; serif type | [Antique book page turning](https://commons.wikimedia.org/wiki/File:Antique_book_page_turning.jpg), Pics_Pd | CC0 1.0 |
| `typewriter_photo.jpg` | Photographed typewriter text; shallow focus and soft edges | [Typewriter-writed paper](https://commons.wikimedia.org/wiki/File:Typewriter-writed_paper.jpg), Gb89.2 | CC0 1.0 |

The files are synchronized from the recorded original URLs by `scripts/sync_regression_images.sh`. `SHA256SUMS` is generated from the downloaded bytes and committed with the fixtures.

## Result recording

For each run, keep the input image, selected character, replacement character, final rendered output, pixel-audit report and a short visual verdict together. Do not overwrite the original input image with an edited result. New samples are additive: existing fixtures stay in the corpus so later changes can be checked for regressions.

## Important distinction

Compilation and a successful rendering call are not visual acceptance. The automated checks can measure geometry, color, alpha coverage, contour and pixel integrity. Final "looks natural" acceptance must also be checked against the original at both 100% zoom and normal viewing size.
