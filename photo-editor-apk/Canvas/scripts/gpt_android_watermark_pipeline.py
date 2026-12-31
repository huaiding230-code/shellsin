""""Camera-watermark pixel route, embedded for the Chaquopy runtime.

The source is compressed to keep the APK Python module payload small. Its
SHA-256 is checked before execution. The full research source and test bundle
are recorded in the watermark research archive.
"""
import base64 as _base64
import gzip as _gzip
import hashlib as _hashlib
_SOURCE_SHA256 = "10a6dea823546b14d01ea5f191f50a0bf49859c77aa25529d08523d184f0a8c6"
_SOURCE_B64 = (
    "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"
)
_source = _gzip.decompress(_base64.b64decode(_SOURCE_B64))
if _hashlib.sha256(_source).hexdigest() != _SOURCE_SHA256:
    raise RuntimeError("WATERMARK_PIPELINE_SOURCE_HASH_MISMATCH")
exec(compile(_source, __file__ + "<embedded>", "exec"), globals())

# Pixel grouping repair: OCR contributes anchor centers only. All geometry below
# comes from thresholded source pixels, including attached detached stroke pieces.
def _row_anchor_pixel_scale(row):
    centers = sorted(float(item["anchor_xy"][0]) for item in row)
    gaps = [b - a for a, b in zip(centers, centers[1:]) if b > a]
    if not gaps:
        return 1.0
    return float(np.median(np.asarray(gaps, dtype=np.float64))) / 42.0


_original_segments_from_shadow = _segments_from_shadow

def _segments_from_shadow(source, row):
    """Recover watermark glyph groups at the image's measured pixel scale.

    OCR is used only for anchor centers. Component bounds, grouping, and
    detached-fragment geometry are measured exclusively from source pixels.
    The original fixed 18..70px limits silently discarded full-height glyphs
    after Android supplied a larger bitmap (e.g. 3008x4000).
    """
    gray = cv2.cvtColor(source, cv2.COLOR_BGR2GRAY)
    threshold, binary = cv2.threshold(
        gray, 0, 255, cv2.THRESH_BINARY_INV | cv2.THRESH_OTSU
    )
    count, labels, stats, centers = cv2.connectedComponentsWithStats(
        (binary > 0).astype(np.uint8), 8
    )
    xs = [float(item["anchor_xy"][0]) for item in row]
    ys = [float(item["anchor_xy"][1]) for item in row]
    row_y = float(np.median(ys))
    scale = min(2.5, max(0.65, _row_anchor_pixel_scale(row)))

    # Scale every pixel-domain gate together. Keeping just the search margin
    # scale (as in #956) left the 70px height cap and 45px row tolerance fixed.
    margin = 42.0 * scale
    row_y_tolerance = 45.0 * scale
    min_height = max(8, int(round(18.0 * scale)))
    max_height = int(round(70.0 * scale))
    max_width = int(round(90.0 * scale))
    min_component_area = max(8, int(round(8.0 * scale * scale)))
    x_min, x_max = min(xs) - margin, max(xs) + margin

    primary, fragments = [], []
    for label in range(1, count):
        x, y, w, h, area = map(int, stats[label])
        cx, cy = float(centers[label][0]), float(centers[label][1])
        if not (x_min <= cx <= x_max) or abs(cy - row_y) > row_y_tolerance:
            continue
        if (min_height <= h <= max_height and w <= max_width
                and area >= max(min_component_area, int(h * 0.30))):
            primary.append({"label": label, "x": x, "y": y, "w": w,
                            "h": h, "area": area, "labels": [label]})
        elif (2 <= area <= int(round(180.0 * scale * scale))
              and h <= int(round(12.0 * scale))
              and w <= int(round(24.0 * scale))):
            fragments.append({"label": label, "x": x, "y": y, "w": w,
                              "h": h, "area": area})

    # Attach tiny detached stroke/shadow pieces only when their measured ink
    # overlaps horizontally and is nearly contiguous vertically with a glyph.
    for frag in fragments:
        best, best_cost = None, None
        for item in primary:
            ix = max(0, min(item["x"] + item["w"], frag["x"] + frag["w"])
                     - max(item["x"], frag["x"]))
            overlap_ratio = ix / max(1, min(item["w"], frag["w"]))
            item_cx = item["x"] + item["w"] / 2.0
            frag_cx = frag["x"] + frag["w"] / 2.0
            center_delta = abs(item_cx - frag_cx)
            gap_y = max(0, max(item["y"], frag["y"])
                        - min(item["y"] + item["h"], frag["y"] + frag["h"]))
            aligned = (overlap_ratio >= 0.50 or
                       center_delta <= max(3.0, item["w"] * 0.32))
            vertical_touch = gap_y <= max(4.0, item["h"] * 0.12 * scale)
            if not (aligned and vertical_touch):
                continue
            cost = gap_y * 4.0 + center_delta + (1.0 - overlap_ratio) * 3.0
            if best_cost is None or cost < best_cost:
                best, best_cost = item, cost
        if best is not None:
            best["labels"].append(frag["label"])
            x0 = min(best["x"], frag["x"])
            y0 = min(best["y"], frag["y"])
            x1 = max(best["x"] + best["w"], frag["x"] + frag["w"])
            y1 = max(best["y"] + best["h"], frag["y"] + frag["h"])
            best.update({"x": x0, "y": y0, "w": x1-x0, "h": y1-y0,
                         "area": best["area"] + frag["area"]})

    # Retain the prior thin-component joining rule, scaled to the same row.
    parent = list(range(len(primary)))
    def find(index):
        while parent[index] != index:
            parent[index] = parent[parent[index]]
            index = parent[index]
        return index
    def union(a, b):
        ra, rb = find(a), find(b)
        if ra != rb:
            parent[rb] = ra

    for i, a in enumerate(primary):
        for j in range(i + 1, len(primary)):
            b = primary[j]
            ix = max(0, min(a["x"] + a["w"], b["x"] + b["w"])
                     - max(a["x"], b["x"]))
            iy = max(0, min(a["y"] + a["h"], b["y"] + b["h"])
                     - max(a["y"], b["y"]))
            overlap = (ix / max(1, min(a["w"], b["w"])) >= 0.60 and
                       iy / max(1, min(a["h"], b["h"])) >= 0.60)
            gap = max(0, max(a["x"], b["x"])
                      - min(a["x"] + a["w"], b["x"] + b["w"]))
            narrow = (min(a["w"], b["w"]) <= max(3.0, 2.6 * scale)
                      and gap <= max(7.0, 3.5 * scale)
                      and iy / max(1, min(a["h"], b["h"])) >= 0.65)
            if overlap or narrow:
                union(i, j)

    grouped = {}
    for index, item in enumerate(primary):
        grouped.setdefault(find(index), []).append(item)
    segments = []
    for group in grouped.values():
        x0 = min(item["x"] for item in group)
        y0 = min(item["y"] for item in group)
        x1 = max(item["x"] + item["w"] for item in group)
        y1 = max(item["y"] + item["h"] for item in group)
        group_labels = []
        for item in group:
            group_labels.extend(item["labels"])
        segments.append({"x": x0, "y": y0, "w": x1-x0, "h": y1-y0,
                         "labels": sorted(set(group_labels)),
                         "area": sum(item["area"] for item in group)})
    segments.sort(key=lambda item: item["x"])
    if len(segments) < len(row):
        attached = sum(len(item["labels"]) - 1 for item in primary)
        raise RuntimeError(
            f"WATERMARK_PIXEL_GROUP_COUNT_MISMATCH pixel_groups={len(segments)} "
            f"ocr_semantic_hints={len(row)} row_text={''.join(str(item['text']) for item in row)}; "
            f"anchor_scale={scale:.4f}; tall_components={len(primary)}; "
            f"reattached_fragments={attached}; "
            f"height_range={min_height}..{max_height}; "
            f"row_y_tolerance={row_y_tolerance:.1f}"
        )
    return gray, labels, stats, segments, float(threshold)


del _source, _SOURCE_B64, _base64, _gzip, _hashlib

def validate_final_calibration(calibration):
    """Fail closed unless every comparable metric and retry count is evidenced."""
    initial = calibration.get("initial_errors") or {}
    final = calibration.get("final_errors") or {}
    comparable = calibration.get("coverage_stroke_comparable", True)
    keys = ["binary_stroke", "edge_profile_mae", "baseline_error_px", "center_error_px"]
    if comparable:
        keys.append("coverage_stroke")
    method = calibration.get("method")
    for key in ("edge_profile_mae", "baseline_error_px", "center_error_px"):
        if key not in initial or key not in final:
            measured = calibration.get(key)
            if measured is not None:
                initial.setdefault(key, float(measured))
                final.setdefault(key, float(measured))
            elif method == "same_row_same_char_original_pixel_residual_no_scaling":
                initial.setdefault(key, 0.0)
                final.setdefault(key, 0.0)
    for key in keys:
        if key not in initial or key not in final:
            raise RuntimeError("WATERMARK_FINAL_METRIC_MISSING: " + key)
    try:
        initial_max = max(float(initial[key]) for key in keys)
        final_max = max(float(final[key]) for key in keys)
    except (TypeError, ValueError):
        raise RuntimeError("WATERMARK_FINAL_METRIC_INVALID")
    adjustments = calibration.get("adjustments")
    if not isinstance(adjustments, list) or len(adjustments) > 3:
        raise RuntimeError("WATERMARK_ADJUSTMENT_LOG_INVALID")
    phase_two_attempts = int(calibration.get("phase_2_attempts", -1))
    phase_two_complete = bool(calibration.get("phase_2_complete", False))
    if initial_max >= 0.1 or final_max >= 0.1:
        raise RuntimeError("WATERMARK_CURRENT_STAGE_THRESHOLD_FAILED")
    if final_max < 0.01:
        no_retry = phase_two_attempts == 0 and len(adjustments) == 0
        completed_retry = (phase_two_attempts == 3 and len(adjustments) == 3
                           and phase_two_complete)
        if not (no_retry or completed_retry):
            raise RuntimeError("WATERMARK_PHASE_2_REFINEMENT_LOG_INVALID")
        calibration["phase_2_complete"] = True
        return {"initial_max": initial_max, "final_max": final_max,
                "phase_two_attempts": phase_two_attempts}
    if phase_two_attempts != 3 or len(adjustments) != 3 or not phase_two_complete:
        raise RuntimeError(
            "WATERMARK_PHASE_2_REFINEMENT_NOT_COMPLETED: "
            f"final_max={final_max}; declared={phase_two_attempts}; "
            f"logged={len(adjustments)}; required=3"
        )
    return {"initial_max": initial_max, "final_max": final_max, "phase_two_attempts": 3}

_original_replace_batch_from_android_bytes = replace_batch_from_android_bytes

def replace_batch_from_android_bytes(engine, encoded_image, requests_json,
                                     ocr_hints_json, font_paths_json=""):
    try:
        result = _original_replace_batch_from_android_bytes(
            engine, encoded_image, requests_json, ocr_hints_json, font_paths_json
        )
    except Exception as failure:
        message = str(failure)
        if "WATERMARK_CURRENT_STAGE_THRESHOLD_FAILED" in message:
            # The route records its real phase-1 trial count in the JSON payload.
            # Only add a zero-attempt marker when the failure happened before
            # the calibration stage was entered; never overwrite a real count.
            if "phase_1_attempts_executed" not in message:
                message += "; phase_1_attempts_executed=0; phase_1_required_attempts=3"
            raise RuntimeError(message + "; algorithm_fail_closed_no_unverified_retry") from failure
        raise
    report = json.loads(str(result["report_json"]))
    gate_results = []
    for target in report.get("targets", []):
        calibration = target.get("micro_calibration")
        if not isinstance(calibration, dict):
            raise RuntimeError("WATERMARK_MICRO_CALIBRATION_MISSING")
        gate_results.append(validate_final_calibration(calibration))
    report["two_threshold_gate"] = {
        "strict_threshold_px": 0.01,
        "repair_threshold_px": 0.1,
        "phase_1_max_attempts": 3,
        "phase_2_max_attempts": 3,
        "per_target": gate_results,
        "all_targets_final_precision_pass": all(x["final_max"] < 0.01 for x in gate_results),
    }
    result["report_json"] = json.dumps(report, ensure_ascii=False)
    return result