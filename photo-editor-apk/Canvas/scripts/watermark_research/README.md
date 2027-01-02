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
| `101087.jpg`, light/varied background, white core + gray shadow | single `9 -> 7` | **Final precision PASS**: core binary stroke-width error 0.000 px; final edge-distribution MAE 0.000783 (7 quantiles; dimensionless normalized MAE); baseline error 0.000 px; center error 0.000 px; final-composite local pixel readback is `7`; outside-allowed changes 0; protected-neighbor changes 0; no generated-stroke/protection overlap. |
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

## Android adapter integration (source-wired; device verification pending)

The camera-watermark route is now connected to the actual APK call chain:

`PythonReferenceReplacement.kt -> gpt_android_reference_adapter.py -> gpt_android_watermark_pipeline.py`

The adapter first classifies the selected pixels. Only `WatermarkNotApplicable` returns to the legacy reference path. Once a watermark style is positively classified, any render, geometry, threshold, readback, or pixel-audit failure is returned as a hard failure; it is not silently retried through the old algorithm. The helper is packaged as a hash-checked compressed Python module so Chaquopy imports it through the existing `Canvas/scripts` source set.

The font bundle builder now includes the licensed Roboto Light face used by the verified white-core/gray-shadow route. Kotlin now excludes `coverage_stroke` from the threshold maximum only when the report explicitly sets `coverage_stroke_comparable=false`; that value remains visible as a diagnostic and is not silently erased.

### Route-level local results

The locally exercised APK-adapter route contract used the Q7 research engine snapshot with the same helper module and Android request/hint JSON shape:

- Light photo `9 -> 7`: final target readback `7`; binary stroke error 0.000 px; edge-profile MAE 0.000543; baseline and center errors 0.000 px; outside-allowed changes 0; protected-neighbor changes 0. Coverage delta 0.398475 px is explicitly diagnostic-only because the source ROI includes gray shadow.
- Dark textured photo, two `9 -> 7`: both target readbacks exact; outside, protected-neighbor, and claimed/protected overlap counts all 0.
- Dark textured photo, 12 targets to `7`: 12/12 exact readbacks; forward and reverse order output images were pixel-identical (difference 0); outside, protected-neighbor, and claimed/protected overlap counts all 0.

Full output hashes and environment details are in `android_route_test_results.json`. The fixture images remain in the separately preserved watermark research bundle and are identified by SHA-256 above.

### Verification limits

These are local Python route tests against the Q7 research-engine snapshot, not a local run against the APK's compressed XZ engine asset. The newly wired adapter, Kotlin threshold gate, and Roboto Light build asset still require the triggered CI build to validate packaging/compilation. No emulator or phone test has been run. The previous light-photo whole-row OCR mismatch remains documented; only local target readback is exact. Only white watermark text is verified. The dark-texture native-pixel route prefers an exact same-row donor. If that donor is absent, the Android adapter dispatches only this specific condition to the independent font-outline generator; threshold, geometry, edge, readback, and pixel-audit failures remain hard failures. Real-image visual verification of this no-donor fallback is still pending. Colored watermark cases are not yet verified.



## 双阈值近失配处理补充

本轮三个实际水印样本中所有可比指标均低于 0.01 px，因此按规则不执行额外修复。为了避免将“计划三次”误报为“已执行三次”，Android 模块现在校验每次修复记录的实际数组长度。若未来出现 0.01–0.1 px 近失配，目前这条水印路由尚无经过验证的最终合成精细优化器，会明确硬失败并报告实际执行次数为 0，不会返回当前阶段 PASS 或伪造三次记录。误差达到 0.1 px 也会硬失败且明确记录没有执行安全重试。三次近失配精细优化和三次较大误差修复仍是待实现能力，不在本次已验证范围内。


## 2027-01-02 设备失败记录：3008×4000 水印 `2→5`

设备日志时间戳 `1798850596310`，约 50 多秒后在 `GPT 参考像素替换` 阶段失败。最终汇总：binary stroke `0.0`、edge-profile MAE `0.000962`、baseline `0.5 px`、center `0.0193128364 px`。第一阶段真实执行 3/3 次，但基线仍为 `0.5 px`；第二阶段执行 0/3 次。扫描/字素关联及 Python 像素补丁审计均未完成，因此没有可交付输出。

**按已确认的双阈值规则判定：** baseline `0.5 px` 仍未通过第一阶段，整次替换必须硬失败；center `0.0193128364 px` 已处于 `[0.01,0.1)`，应独立执行第二阶段最多 3 次微调。本次第二阶段没有运行，是实现缺口，不是阈值改变。以后必须分别记录每项指标的调整轴向和每次调整前后实测值；垂直基线修正、center 第二阶段微调、重新生成与完整像素审计均验证前，不得记为修复完成。
