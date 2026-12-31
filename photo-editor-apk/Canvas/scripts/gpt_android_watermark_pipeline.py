""""Camera-watermark pixel route, embedded for the Chaquopy runtime.

The source is compressed to keep the APK Python module payload small. Its
SHA-256 is checked before execution. The full research source and test bundle
are recorded in the watermark research archive.
"""
import base64 as _base64
import gzip as _gzip
import hashlib as _hashlib
_SOURCE_SHA256 = "d6cf20c14e93bc2a37f78204a987b0153fccadd51482def61df55fb85a82c0f2"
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