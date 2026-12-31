# Camera watermark research — 2026-12-31

This directory preserves the camera/photo watermark test status and the exact rules used for this test round. Scope is watermark text only; no receipt or ordinary-document text cases are included.

## Two-threshold policy

1. **Error >= 0.1 px:** current stage not passed. Diagnose the measured failure and perform up to **3 targeted repairs**. Each attempt restarts from the immutable original.
2. **0.01 px <= error < 0.1 px:** current stage passed and may be shown for visual review. Still perform up to **3 further targeted refinement attempts** to reach final precision.
3. **Error < 0.01 px:** final precision passed immediately; stop retrying that metric.

These are two separate phases of up to three attempts each. If the second phase ends in the 0.01–0.1 px interval, retain current-stage PASS and mark final precision pending. Never loosen a threshold or continue modifying a metric already below 0.01 px.

## Verified cases

| Photo / watermark | Case | Result |
|---|---|---|
| `101087.jpg`, light/varied background, white core + gray shadow | single `9 -> 7` | **Final precision PASS**: core binary stroke-width error 0.000 px; final edge-distribution MAE 0.000783 px (7 quantiles); baseline error 0.000 px; center error 0.000 px; final-composite local pixel readback is `7`; outside-allowed changes 0; protected-neighbor changes 0; no generated-stroke/protection overlap. |
| `1982.png`, dark textured background, white watermark | single `9 -> 7` | PASS, same-row real-pixel donor, no scaling. |
| same | two `9 -> 7` in a batch | PASS; both targets read back as `7`; forward/reverse order output pixel diff 0. |
| same | 12 targets to `7` | PASS; all target readbacks pass; forward/reverse order output pixel diff 0. |

### Failure retained

The light-photo `9 -> 0` donor experiment is retained as a failure diagnostic, not counted as a pass: the local target readback was `0`, but whole-row OCR did not match.

## Input hashes and engine

- Light photo: `101087.jpg`, 1540×2048, SHA-256 `001dccb477eefd3647e9ed32ba3171e77aa458785b7b0f4db367a35959f344cb`.
- Dark texture photo: `1982.png`, 530×284, SHA-256 `c36e10bcf7a2b4b819f9c111b1c4261d513ea8951e2c67aebc41c5fead7757dd`.
- Q7 research engine snapshot SHA-256 (uncompressed source): `f823b9babe51b2e3346a2bb0742b4dbd790829ad7de16f0902c8964a888dd436`.
- Local test environment: Python 3.13.5, NumPy 2.3.5, OpenCV 4.13.0, Tesseract available, Roboto Light installed.

## Known limitations

- The light-photo whole-row OCR mismatch is recorded, not hidden. Only target-local final-pixel readback is exact in that case.
- Coverage-width delta is diagnostic-only for the light-photo case because the selected source ROI includes gray-shadow pixels beneath/around the white core. The comparable binary white-core stroke-width and final edge-profile measurements are the strict metrics for this candidate.
- Only white watermark text has passed so far. No colored-text watermark case is claimed passed.
- The exact full-resolution fixtures and full PNG outputs remain in the local test bundle and are identified above by SHA-256. They are not duplicated in this Git text record.

## APK integration boundary

The current APK production chain remains `PythonReferenceReplacement.kt -> gpt_android_reference_adapter.py -> gpt_reference_receipt_pipeline.py`. The Q7 watermark harness is currently an isolated research path and has **not** been wired into that production chain. Adding this record under `Canvas/scripts/` triggers the existing APK workflow, but the APK rebuild still contains the current production algorithm. Do not call this research path APK-integrated until the entry point is connected and Android/phone verification is complete.

