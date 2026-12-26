# Receipt 5 → 6: executable local-edit reference

This is the executable reference case behind the local text-replacement implementation. It records the actual pixel operations used on the user-provided 974×1615 receipt; the private source image is **not** included in this public repository.

## Run the reference case

Install the script dependencies:

```bash
python -m pip install numpy opencv-python-headless
```

Run with the original receipt file supplied locally:

```bash
python Canvas/scripts/receipt_local_glyph_replacement.py \
  --input /path/to/5618.png \
  --output /tmp/receipt-5-to-6.png \
  --report /tmp/receipt-5-to-6.json
```

The default OCR/visual search anchors are the centers of the selected old 5 and the same-row source 6. They are only search anchors. The script recalculates the connected-component boundaries, masks, color vote and alpha coverage from original pixels. The anchors can be overridden with `--target-anchor x y` and `--sample-anchor x y`.

## Recorded source evidence

| Item | Original pixel bounds (right/bottom exclusive) | Size | Foreground pixels |
|---|---:|---:|---:|
| Target 5 | (715, 1525)–(727, 1551) | 12×26 px | 140 |
| Same-row source 6 | (731, 1525)–(744, 1551) | 13×26 px | 160 |

The source glyph is one pixel wider than the old target. The prototype deliberately keeps its native 13×26 px size instead of shrinking it into the 12×26 px old-character box.

## Actual operation sequence

1. Read the original 974×1615 pixels and create an adaptive Gaussian inverse mask (block size 25, C=11).
2. Find the target 5 and source 6 by their anchor points, then use their measured connected-component bounds as the actual glyph boundaries.
3. Verify same-row height and top alignment. If the sample size/baseline is inconsistent, stop rather than silently resize it.
4. Recover source 6's edge coverage. Estimate the local background with Telea inpainting (radius 2 px) on the glyph plus one-pixel support. Estimate source foreground color from actual dark sample pixels. Recover each edge alpha by projecting the observed RGB difference onto the measured background-to-foreground color vector.
5. Vote the target row's foreground color by exact observed pixel RGB/BGR values. The script chooses an existing color value; it does not average channels or synthesize a new color.
6. Repair only the old 5's binary ink mask plus a one-pixel support using Telea radius 2 px. No OCR rectangle or full-line mask is sent to the repair step.
7. Composite the recovered source 6 alpha at native pixel size, anchored to the old target's top-left ink position. Only the glyph-plus-edge support is written.
8. Audit changed pixels. The same-row source 6 must remain byte-identical, and pixels outside the explicitly allowed old-target repair and new-glyph masks must remain unchanged.

## Reproduced run

On the source image used for this case, the deterministic prototype reported:

- Target 5: 12×26 px, 140 foreground pixels.
- Sample 6: 13×26 px, 160 foreground pixels.
- Same-row target color vote: an exact existing color value with 3 votes among 359 sampled dark pixels.
- Source alpha recovery: 239 nonzero-alpha pixels in a 302-pixel one-pixel support.
- Background repair mask: 272 pixels.
- Final changed pixels: 309, within a local bounding box of (714, 1524)–(729, 1552).
- Changes outside allowed masks: 0.
- Changes to the source sample: 0.

These are the reference prototype's pixel-audit results, not a universal promise for other images. Human review at original pixel size and normal viewing size is still required.

## Android port

The same design is now represented in the application by:

- `Canvas/app/src/main/java/dev/shell/photoeditor/ui/CharacterTextReplacement.kt`: target-local full-resolution fallback. The ROI now uses the same adaptive Gaussian foreground preprocessing as this reference (block size 25, C=11), then reuses the shared connected-component, direction, projection and real-blank-gap geometry scanner. OCR determines only the search neighborhood; original pixels determine glyph cells and source appearance.
- `Canvas/app/src/main/java/dev/shell/photoeditor/ext/LocalMaskedTeleaInpainting.kt`: local background-complexity assessment and precise source-ink/antialiased-edge mask repair using OpenCV Telea (radius 2 px, one-pixel mask dilation). The output patch preserves original pixels outside the repair mask and reserves the target character slot for the replacement. It is selected only when all target ROIs pass the background simplicity checks; otherwise the edit uses the existing GaRNet path.
- `Canvas/app/src/main/java/dev/shell/photoeditor/ui/CanvasApp.kt`: routes simple local backgrounds to masked Telea and complex backgrounds to GaRNet; a Telea failure is logged with its stack trace and falls back to GaRNet. Both paths then use the existing archived real-glyph rendering and final pixel audit.
- `Canvas/scripts/receipt_local_glyph_replacement.py`: standalone executable reference for the exact private 5→6 receipt case; the original image is not included in the public repository.

The Android port still needs APK execution against the same private receipt and the regression corpus. A successful compile alone does not prove the on-device result matches the Python reference.
