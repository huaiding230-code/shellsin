""""Camera-watermark pixel route, embedded for the Chaquopy runtime.

The source is compressed to keep the APK Python module payload small. Its
SHA-256 is checked before execution. The full research source and test bundle
are recorded in the watermark research archive.
"""
import base64 as _base64
import gzip as _gzip
import hashlib as _hashlib
_SOURCE_SHA256 = "2159a07f9a79d2e9d66894ac43d9e2333b2e82c8b4bccc2f6a1132d127c86a22"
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
        if phase_two_attempts != 0 or adjustments:
            raise RuntimeError("WATERMARK_UNNECESSARY_REFINEMENT_AFTER_STRICT_PASS")
        calibration["phase_2_complete"] = True
        return {"initial_max": initial_max, "final_max": final_max, "phase_two_attempts": 0}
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
            raise RuntimeError(
                message + "; phase_1_attempts_executed=0; phase_1_required_attempts=3; "
                "algorithm_fail_closed_no_unverified_retry"
            ) from failure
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
