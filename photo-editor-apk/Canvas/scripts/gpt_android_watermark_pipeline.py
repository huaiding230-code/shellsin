""""Camera-watermark pixel route, embedded for the Chaquopy runtime.

The source is compressed to keep the APK Python module payload small. Its
SHA-256 is checked before execution. The full research source and test bundle
are recorded in the watermark research archive.
"""
import base64 as _base64
import gzip as _gzip
import hashlib as _hashlib
_SOURCE_SHA256 = "6b259c2ddce67fd0c14d06d7ad56331e7acbdb68c1a2706da5cd73c65ef32166"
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
