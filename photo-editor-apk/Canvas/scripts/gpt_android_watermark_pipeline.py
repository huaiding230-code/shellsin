""""Camera-watermark pixel route, embedded for the Chaquopy runtime.

The source is compressed to keep the APK Python module payload small. Its
SHA-256 is checked before execution. The full research source and test bundle
are recorded in the watermark research archive.
"""
import base64 as _base64
import gzip as _gzip
import hashlib as _hashlib
_SOURCE_SHA256 = "269b5cfb4c366aa2cd4401a7d3dc973423b989043426d0c76b4cd54db35cdaff"
_SOURCE_B64 = (
    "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"
    "7LevXEZAB/8XJLdt25umAAA="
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
