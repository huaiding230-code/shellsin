""""Camera-watermark pixel route, embedded for the Chaquopy runtime.

The source is compressed to keep the APK Python module payload small. Its
SHA-256 is checked before execution. The full research source and test bundle
are recorded in the watermark research archive.
"""
import base64 as _base64
import gzip as _gzip
import hashlib as _hashlib
_SOURCE_SHA256 = "60f0cf7032f2ed9aa0827363072a766944bb3b4320d413a362ce964f5cabf996"
_SOURCE_B64 = (
    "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"
    "u55tTS9HaCvVsf1F2QGrey/B2souYrS4f2bfnZBwhaO89PmrleBoc5i3qlpZxLf1XVXgKmxoZYDV9q0iUDdgXSdjKtC6WLc5QZOK"
    "XeY8C7y565Q8HUcr54KRtmhP5UTZzIfcYOgGQcTQFehEqawo/0pHWnZyRa9XPM4av/oa+qWzNKsSzSIntn1it5zhHfZuKUNKm6XN"
    "5TcKyVv3l3+TDoP7VCHruJI9KcHmq8P5o46RKsCYxSC3BJYEiA2ap8qdWelEiSr4p19JWaQDh+Kz5AHz9HtfKlLla7FKbQS2Hhq9"
    "w9hNRNE9cYyqnPtO8hSAV2mLMX48lVnw7ZYVnLLDyvaKyuWlGoL6ug8MrYSthKG/Vt0XwCXoyoDtAyKctzAYRQFK4H0NqJqYnAKx"
    "oBkg8gFWSMkCZQqVPlnbrKOvXcbTsUrLAWesaDrOtErBG3K4UQSbLFmO/5Fg2BxHfPMdB5huKossb2/MctrVGYUq3d8yzGGGGX4x"
    "Oe2W7A8yd5JrvMJpcLMpTXR1fG2A8Ryp9suzPOJKnyicoAwfnf7Q5w9d/vbx+MvSUUAHAEm1OVx3hutD9PYbrjrD1eHwcbDNyI7V"
    "Czd6UXLTCjAbh4DM1nWFSJNBNr4t5U/lDz4lSnU8eog1K2NLKeu3aY4s0jvN4ioTzIYttmJv7APdANkA1WSTwddsitpnT92mQWmr"
    "ZFlS5kjOaMUZyKorY86uTQvZotfSatZ8SLVNPAa3s9evAF4wfP3KqV9d3UxBoar5sKGmZPwksQY3FHU9x2qNIwvkDNRMBOQTQQ32"
    "jCaytiF1rZi9DYmdhz1IA7ZfBYaGa08lrlSS/LfI+yWXBVvUV44LIgLbyf2DPMkpo/TznBcMS92zfrXbQrgcx5RyWx2CClh1Pb5s"
    "qNRct6St27lHcNViLQN5jiHOQxjabRtIJQwZ2x1bm5QqyQzP2RgDubfsyb4plQaxzyM42DcfOx9MHQePgq6YwOqbvEj1Z+v1amzl"
    "RWqHGUqTeNzUaW84SU6TFO7Nh7YladXoHVayM/FbqwT5sUhXdjVZuWPoyjzD4FtcqcYLVLsliudFMV/+wLkdl7ZjJad+qWVw7lE3"
    "+eAtltY6vp8mQ1isSZ4t9ZlJh3hQcCjLleruz4BSLIN0UNvCM2oETqs78dSkfqMcQwAJjkaKUjWqvITbIOtEqpTj1a6OmSMB+nJO"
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