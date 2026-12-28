"""GPT-designed receipt glyph replacement reference pipeline.

Independent from the Photo Editor APK implementation. The procedure is derived
from visual inspection of the exact 5618.png fixture and recorded glyph-edit
experiments: immutable-source capture, pixel-grounded target/donor mapping,
row-style calibration, native-size donor alpha transfer, local repair, and a
separate vector-path fallback when a donor is unavailable or incompatible.
"""
from __future__ import annotations
import hashlib
import json
import base64
import math
import re
from dataclasses import dataclass
from typing import Any
import cv2
import numpy as np

@dataclass(frozen=True)
class OcrGlyph:
    text: str
    anchor: tuple[float, float]
    component_label: int
    box: tuple[int, int, int, int, int]
    confidence: float = 1.0

def adaptive_scan(source: np.ndarray, block_size: int=25, threshold_c: int=11):
    if block_size < 3 or block_size % 2 == 0:
        raise ValueError('ADAPTIVE_THRESHOLD_BLOCK_SIZE_MUST_BE_ODD_AND_GE_3')
    gray = cv2.cvtColor(source, cv2.COLOR_BGR2GRAY)
    binary = cv2.adaptiveThreshold(gray, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C, cv2.THRESH_BINARY_INV, int(block_size), int(threshold_c))
    count, labels, stats, centers = cv2.connectedComponentsWithStats(binary, 8)
    return (binary, labels, stats, centers)

def resolve_component(stats: np.ndarray, centers: np.ndarray, anchor: tuple[float, float], radius: float=8.0):
    ax, ay = map(float, anchor)
    candidates = []
    for label in range(1, len(stats)):
        x, y, w, h, area = map(int, stats[label])
        if area < 3 or w < 2 or h < 3:
            continue
        cx, cy = map(float, centers[label])
        distance = float(math.hypot(cx - ax, cy - ay))
        if distance <= radius:
            candidates.append((distance, label, (x, y, w, h, area), (cx, cy)))
    candidates.sort(key=lambda a: (a[0], a[1]))
    if not candidates:
        raise RuntimeError(f'ANCHOR_COMPONENT_NOT_FOUND anchor={anchor} radius={radius}')
    if len(candidates) > 1 and candidates[1][0] - candidates[0][0] < 0.25:
        raise RuntimeError(f'ANCHOR_COMPONENT_AMBIGUOUS anchor={anchor}: {candidates[:2]}')
    return candidates[0]

def component_mask(labels: np.ndarray, label: int, box: tuple[int, int, int, int, int]):
    x, y, w, h, _ = box
    return (labels[y:y + h, x:x + w] == int(label)).astype(np.uint8)

def measure_stroke_width(mask: np.ndarray) -> float:
    solid = (mask > 0).astype(np.uint8)
    area = int(solid.sum())
    if area == 0:
        return 0.0
    perimeter = int(cv2.morphologyEx(solid, cv2.MORPH_GRADIENT, np.ones((3, 3), np.uint8)).sum())
    return 2.0 * area / max(perimeter, 1)

def measure_local_stroke_width(mask: np.ndarray) -> float:
    """Estimate physical stroke thickness from distance-transform medial ridges."""
    solid = (mask > 0).astype(np.uint8)
    if not np.any(solid):
        return 0.0
    distance = cv2.distanceTransform(solid, cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
    local_max = cv2.dilate(distance, np.ones((3, 3), np.uint8))
    ridges = distance[(distance > 0) & (distance >= local_max - 0.0001)]
    if not len(ridges):
        return 0.0
    return float(2.0 * np.median(ridges))

def choose_donor(
    replacement: str,
    target_box: tuple[int, int, int, int, int],
    target_label: int,
    target_labels: set[int],
    ocr_glyphs: list[OcrGlyph],
    labels: np.ndarray,
    allow_cross_row: bool = False,
) -> tuple[int, tuple[int, int, int, int, int], dict[str, Any]] | None:
    """Prefer same-row donors; permit exact-size same-image cross-row numeric donors."""
    tx, ty, tw, th, _ = target_box
    target_stroke = measure_stroke_width(component_mask(labels, target_label, target_box))
    tolerance_h = max(1, round(th * 0.08))
    candidates = []
    for glyph in ocr_glyphs:
        if glyph.text != replacement or glyph.component_label == target_label:
            continue
        if glyph.component_label in target_labels:
            continue
        dx, dy, dw, dh, area = glyph.box
        if abs(dh - th) > tolerance_h:
            continue
        same_visual_row = abs(dy - ty) <= 1 and abs(dh - th) <= 2
        if not same_visual_row and not allow_cross_row:
            continue
        # Never resize a cross-row donor: its actual ink dimensions must equal
        # the target character's dimensions exactly.
        if not same_visual_row and (dw != tw or dh != th):
            continue
        donor_stroke = measure_stroke_width(component_mask(labels, glyph.component_label, glyph.box))
        stroke_delta = abs(donor_stroke - target_stroke)
        stroke_tolerance = 1.15 if same_visual_row else max(0.55, float(target_stroke) * 0.20)
        if stroke_delta > stroke_tolerance:
            continue
        score = (
            (0.0 if same_visual_row else 3.0)
            + abs(dh - th) * 4.0
            + stroke_delta * 7.0
            + abs(dw - tw) * 0.25
            + abs(dy - ty) * 0.002
            + abs(dx - tx) * 0.0005
        )
        candidates.append((
            score, glyph.component_label, glyph.box,
            {
                "ocr_text": glyph.text,
                "ocr_anchor_xy": [round(glyph.anchor[0], 3), round(glyph.anchor[1], 3)],
                "same_visual_row": same_visual_row,
                "cross_row_exact_geometry_native": bool(
                    not same_visual_row and dw == tw and dh == th
                ),
                "height_delta_px": dh - th,
                "width_delta_px": dw - tw,
                "stroke_width_target_px": round(target_stroke, 3),
                "stroke_width_donor_px": round(donor_stroke, 3),
                "stroke_delta_px": round(stroke_delta, 3),
                "stroke_tolerance_px": round(stroke_tolerance, 3),
                "native_scale": [1.0, 1.0],
                "score": round(score, 4),
            },
        ))
    if not candidates:
        return None
    candidates.sort(key=lambda item: (item[0], item[1]))
    _, label, box, report = candidates[0]
    report["source"] = (
        "same_row_native_donor"
        if report["same_visual_row"]
        else "same_image_cross_row_exact_geometry_native_donor"
    )
    return (label, box, report)

def group_targets_by_visual_row(targets: list[dict[str, Any]]):
    ordered = sorted(targets, key=lambda t: (t['baseline'], t['height'], t['center_x'], t['target_label']))
    groups: list[list[dict[str, Any]]] = []
    for target in ordered:
        found = None
        for group in groups:
            baseline = float(np.median([g['baseline'] for g in group]))
            height = float(np.median([g['height'] for g in group]))
            if abs(target['baseline'] - baseline) <= 3.0 and abs(target['height'] - height) <= 2.0:
                found = group
                break
        if found is None:
            groups.append([target])
        else:
            found.append(target)
    return groups

def render_handdrawn_seven(width: int, height: int, stroke_width: float=2.4, supersample: int=12, blur_sigma: float=0.55):
    """Draw a new seven path; never copy or scale a donor bitmap."""
    sw = max(1, int(round(stroke_width * supersample)))
    canvas = np.zeros((height * supersample, width * supersample), dtype=np.uint8)
    points = np.asarray([(int(round(0.08 * (width - 1) * supersample)), int(round(0.1 * (height - 1) * supersample))), (int(round(0.92 * (width - 1) * supersample)), int(round(0.1 * (height - 1) * supersample))), (int(round(0.4 * (width - 1) * supersample)), int(round(0.96 * (height - 1) * supersample)))], dtype=np.int32)
    cv2.polylines(canvas, [points], False, 255, sw, lineType=cv2.LINE_AA)
    alpha = cv2.resize(canvas, (width, height), interpolation=cv2.INTER_AREA)
    if blur_sigma > 0:
        alpha = cv2.GaussianBlur(alpha, (0, 0), float(blur_sigma))
    return np.clip(alpha, 0, 255).astype(np.uint8)

def measure_same_row_stroke_style(labels: np.ndarray, stats: np.ndarray, target_label: int, target_box: tuple[int, int, int, int, int]):
    """Measure same-row ink with the same padded skeleton metric used by SDF."""
    import receipt7_render_runtime as render_runtime

    tx, ty, tw, th, _ = target_box
    samples = []
    for label in range(1, len(stats)):
        x, y, w, h, area = map(int, stats[label])
        if area < 12 or min(w, h) < 3 or max(w, h) < 8:
            continue
        if abs(y + h - (ty + th)) > 2 or abs(h - th) > 2:
            continue
        if not tx - 12 * th <= x < tx + 12 * th:
            continue
        mask = (labels[y:y + h, x:x + w] == label).astype(np.uint8)
        measured = render_runtime.stroke_stats(mask)
        if measured and 0.75 <= float(measured['median']) <= 8.0:
            samples.append({
                'label': int(label),
                'bbox_xywh': [x, y, w, h],
                'stroke_width_px': float(measured['median']),
                'stroke_mean_px': float(measured['mean']),
                'stroke_p90_px': float(measured['p90']),
                'measurement': measured['sample_method'],
            })
    if len(samples) < 3:
        x, y, w, h, _ = target_box
        mask = (labels[y:y + h, x:x + w] == target_label).astype(np.uint8)
        fallback = render_runtime.stroke_stats(mask)
        if fallback is None:
            raise RuntimeError('GPT_ROW_STROKE_STYLE_UNAVAILABLE')
        samples.append({
            'label': int(target_label),
            'bbox_xywh': [x, y, w, h],
            'stroke_width_px': float(fallback['median']),
            'stroke_mean_px': float(fallback['mean']),
            'stroke_p90_px': float(fallback['p90']),
            'measurement': fallback['sample_method'],
            'is_original_target_fallback': True,
        })
    median_width = float(np.median([v['stroke_width_px'] for v in samples]))
    median_mean = float(np.median([v['stroke_mean_px'] for v in samples]))
    median_glyph_width = float(np.median([v['bbox_xywh'][2] for v in samples]))
    median_p90 = float(np.median([v['stroke_p90_px'] for v in samples]))
    return (median_width, median_glyph_width, {
        'method': 'same_row_padded_morphological_skeleton_median',
        'sample_count': len(samples),
        'samples': samples,
        'median_stroke_width_px': round(median_width, 4),
        'median_stroke_mean_px': round(median_mean, 4),
        'median_stroke_p90_px': round(median_p90, 4),
        'median_glyph_width_px': median_glyph_width,
        'measurement': 'padded_distance_transform_on_morphological_skeleton',
    })


def build_document_glyph_sdf_model(
    replacement: str,
    target_height: int,
    ocr_glyphs: list[OcrGlyph],
    labels: np.ndarray,
    excluded_labels: set[int],
    target_stroke_median: float | None = None,
    target_stroke_mean: float | None = None,
):
    """Build a glyph from document examples that match the target row's ink weight."""
    import receipt7_font_library_runtime as font_runtime
    import receipt7_render_runtime as render_runtime

    samples = []
    for glyph in ocr_glyphs:
        if glyph.text != replacement or glyph.component_label in excluded_labels:
            continue
        x, y, w, h, area = map(int, glyph.box)
        if area < 5 or w < 2 or h < 5:
            continue
        mask = component_mask(labels, glyph.component_label, glyph.box)
        yy, xx = np.where(mask > 0)
        if len(xx) < 5:
            continue
        tight = (mask[yy.min():yy.max() + 1, xx.min():xx.max() + 1] > 0).astype(np.uint8)
        if tight.shape[0] < 5 or tight.shape[1] < 2:
            continue
        stroke = render_runtime.stroke_stats(tight)
        if stroke is None:
            continue
        samples.append({
            "mask": tight, "x": x, "y": y, "w": w, "h": h, "area": area,
            "stroke_median": float(stroke["median"]),
            "stroke_mean": float(stroke["mean"]),
            "stroke_p90": float(stroke["p90"]),
        })
    if len(samples) < 2:
        return None

    height_tolerance = max(1, int(round(target_height * 0.08)))
    size_matched = [
        item for item in samples if abs(item["h"] - target_height) <= height_tolerance
    ]
    if len(size_matched) < 2:
        return None

    style_matched = size_matched
    if target_stroke_median is not None and target_stroke_mean is not None:
        median_tolerance = max(0.45, float(target_stroke_median) * 0.20)
        mean_tolerance = max(0.55, float(target_stroke_mean) * 0.25)
        style_matched = [
            item for item in size_matched
            if abs(item["stroke_median"] - float(target_stroke_median)) <= median_tolerance
            and abs(item["stroke_mean"] - float(target_stroke_mean)) <= mean_tolerance
        ]
        # Do not average same-height glyphs from visibly different type weights.
        if len(style_matched) < 2:
            return None
    size_matched = style_matched

    normalized = [font_runtime._normalize_sdf(item["mask"]) for item in size_matched]
    similarities = np.eye(len(normalized), dtype=np.float32)
    for i in range(len(normalized)):
        for j in range(i + 1, len(normalized)):
            first = normalized[i] >= 0
            second = normalized[j] >= 0
            score = float(
                np.count_nonzero(first & second) /
                max(1, np.count_nonzero(first | second))
            )
            similarities[i, j] = similarities[j, i] = score
    quality = (similarities.sum(axis=1) - 1.0) / max(1, len(normalized) - 1)
    selected_indices = np.argsort(-quality, kind="stable")[:min(4, len(normalized))]
    selected = [int(index) for index in selected_indices]
    shape_similarity_median = float(np.median([quality[index] for index in selected]))
    if shape_similarity_median < 0.70:
        return None
    model = np.median(
        np.stack([normalized[index] for index in selected], axis=0), axis=0
    ).astype(np.float32)
    model_height = float(np.median([
        size_matched[index]["h"] for index in selected
    ]))
    report = {
        "method": "same_document_glyph_sdf_consensus",
        "target_character": replacement,
        "available_document_samples": len(samples),
        "size_matched_samples": len(size_matched),
        "target_stroke_median_px": (
            round(float(target_stroke_median), 4)
            if target_stroke_median is not None else None
        ),
        "target_stroke_mean_px": (
            round(float(target_stroke_mean), 4)
            if target_stroke_mean is not None else None
        ),
        "selected_source_stroke_median_px": round(float(np.median([
            size_matched[index]["stroke_median"] for index in selected
        ])), 4),
        "selected_source_stroke_mean_px": round(float(np.median([
            size_matched[index]["stroke_mean"] for index in selected
        ])), 4),
        "selected_samples": [
            {
                "bbox_xywh": [
                    size_matched[index]["x"], size_matched[index]["y"],
                    size_matched[index]["w"], size_matched[index]["h"],
                ],
                "shape_consistency": round(float(quality[index]), 4),
                "stroke_median_px": round(float(size_matched[index]["stroke_median"]), 4),
                "stroke_mean_px": round(float(size_matched[index]["stroke_mean"]), 4),
            }
            for index in selected
        ],
        "shape_similarity_median": round(shape_similarity_median, 4),
        "model_reference_height_px": model_height,
        "source_glyph_pixels_copied": 0,
    }
    return model, model_height, report

def build_font_library_glyph_sdf_model(
    replacement: str,
    font_library_bytes: bytes,
    binary: np.ndarray,
    labels: np.ndarray,
    ocr_glyphs: list[OcrGlyph],
    excluded_labels: set[int],
):
    """Fit an offline alphanumeric typeface to untouched glyphs in this image."""
    if not font_library_bytes or not replacement.isascii():
        return None
    if replacement.isdigit():
        target_class = "digit"
    elif replacement.isascii() and replacement.isalpha():
        target_class = "letter"
    else:
        return None

    import receipt7_font_library_runtime as font_runtime

    observations = []
    for glyph in ocr_glyphs:
        if glyph.component_label in excluded_labels:
            continue
        x, y, w, h, area = map(int, glyph.box)
        observations.append({
            "text": glyph.text,
            "x": x, "y": y, "w": w, "h": h,
            "pixel_label": int(glyph.component_label),
            "area": area,
        })
    model, report = font_runtime.build_font_library_model(
        bytes(font_library_bytes),
        binary,
        observations,
        top_count=font_runtime.TOP_FONTS,
        target_class=target_class,
        target_character=replacement,
        labels=labels,
    )
    best_score = max(
        (float(item["train_iou"]) for item in report.get("candidate_scores", [])),
        default=0.0,
    )
    minimum_score = 0.55
    if best_score < minimum_score:
        raise RuntimeError(
            f"GPT_FONT_LIBRARY_MATCH_CONFIDENCE_LOW: character={replacement}; "
            f"score={best_score:.4f}; minimum={minimum_score:.4f}"
        )
    report["best_font_fit_iou"] = best_score
    report["fallback_reason"] = "insufficient_same_document_glyph_samples"
    return model, float(font_runtime.MODEL_HEIGHT), report, "fitted_alphanumeric_font_library_sdf"

def calibrate_seven_stroke(width: int, height: int, target_width: float,
                           target_mean: float | None = None):
    """Calibrate vector 7 against the same stroke statistics used by SDF output."""
    import receipt7_render_runtime as render_runtime

    trials = []
    for stroke in np.arange(0.55, 4.01, 0.025):
        alpha = render_handdrawn_seven(width, height, float(stroke))
        measured = render_runtime.stroke_stats(alpha >= 128)
        if measured is None:
            continue
        median_error = abs(float(measured['median']) - float(target_width))
        mean_target = float(target_mean) if target_mean is not None else float(target_width)
        mean_error = abs(float(measured['mean']) - mean_target)
        loss = median_error + 0.25 * mean_error
        trials.append((loss, median_error, mean_error, float(stroke), measured, alpha))
    if not trials:
        raise RuntimeError('GPT_VECTOR_7_STROKE_CALIBRATION_HAS_NO_VALID_TRIAL')
    trials.sort(key=lambda x: (x[0], x[1], x[2], x[3]))
    loss, median_error, mean_error, input_stroke, measured, alpha = trials[0]
    median_tolerance = max(0.35, float(target_width) * 0.18)
    mean_tolerance = max(0.40, (float(target_mean) if target_mean is not None else float(target_width)) * 0.18)
    if median_error > median_tolerance or mean_error > mean_tolerance:
        raise RuntimeError(
            'GPT_VECTOR_7_STROKE_MATCH_FAILED: '
            f'target_median={target_width:.4f}; output_median={float(measured["median"]):.4f}; '
            f'median_error={median_error:.4f}; median_tolerance={median_tolerance:.4f}; '
            f'target_mean={mean_target:.4f}; output_mean={float(measured["mean"]):.4f}; '
            f'mean_error={mean_error:.4f}; mean_tolerance={mean_tolerance:.4f}'
        )
    return (alpha, {
        'target_median_stroke_px': round(float(target_width), 4),
        'target_mean_stroke_px': round(mean_target, 4),
        'input_path_stroke_px': round(input_stroke, 3),
        'measured_output_stroke_px': round(float(measured['median']), 4),
        'measured_output_mean_px': round(float(measured['mean']), 4),
        'measured_output_p90_px': round(float(measured['p90']), 4),
        'stroke_calibration_loss': round(float(loss), 5),
        'stroke_measure_error_px': round(float(median_error), 4),
        'stroke_mean_error_px': round(float(mean_error), 4),
        'stroke_median_tolerance_px': round(float(median_tolerance), 4),
        'stroke_mean_tolerance_px': round(float(mean_tolerance), 4),
        'stroke_measurement': measured['sample_method'],
        'supersample': 12,
        'blur_sigma_px': 0.55,
    })

def gpt_replace_batch(
    source: np.ndarray,
    requests: list[dict[str, Any]],
    block_size: int = 25,
    threshold_c: int = 11,
    inpaint_radius: float = 2.0,
    tesseract_glyphs: list[OcrGlyph] | None = None,
    scan_result=None,
    font_library_bytes: bytes = b"",
) -> tuple[np.ndarray, dict[str, Any]]:
    """Run GPT's complete same-row, document-SDF and fitted-font batch pipeline."""
    if not requests:
        raise ValueError("GPT_BATCH_REQUESTS_EMPTY")
    height, width = source.shape[:2]
    binary, labels, stats, centers = (
        scan_result if scan_result is not None
        else adaptive_scan(source, block_size, threshold_c)
    )
    glyphs = tesseract_glyphs or []
    plans = []
    for index, request in enumerate(requests):
        target_anchor = tuple(map(float, request["target_anchor_xy"]))
        target_match = resolve_component(
            stats, centers, target_anchor, float(request.get("anchor_radius", 8.0))
        )
        distance, target_label, target_box, target_center = target_match
        tx, ty, tw, th, target_area = target_box
        if any(plan["target_label"] == target_label for plan in plans):
            raise RuntimeError(f"GPT_BATCH_DUPLICATE_TARGET_COMPONENT label={target_label}")
        replacement = str(request["replacement"])
        mode = str(request.get("mode", "native"))
        if mode not in ("native", "draw7", "sdf"):
            raise ValueError(f"GPT_UNSUPPORTED_RENDER_MODE {mode}")
        plans.append({
            "request_index": index,
            "name": request.get("name", f"target_{index + 1}"),
            "target_anchor_xy": target_anchor,
            "target_anchor_distance_px": distance,
            "target_label": target_label,
            "target_box": target_box,
            "target_center": target_center,
            "target_match": target_match,
            "target_area": target_area,
            "replacement": replacement,
            "mode": mode,
            "baseline": float(ty + th),
            "height": th,
            "center_x": float(tx + tw * 0.5),
            "request": request,
        })

    all_target_labels = {plan["target_label"] for plan in plans}
    # These caches live only for this one replacement transaction. Font models
    # depend on the replacement grapheme and immutable source OCR evidence, not
    # on the target position; document SDF models also depend on target height.
    document_sdf_model_cache = {}
    font_sdf_model_cache = {}

    def make_sdf_fallback(plan):
        replacement = plan["replacement"]
        import receipt7_render_runtime as style_runtime
        row_median, row_mean, row_strokes = style_runtime.measure_target_row_width(
            labels, stats, plan["target_label"], plan["target_box"]
        )
        style_key = (round(float(row_median), 2), round(float(row_mean), 2))
        document_key = (
            replacement, int(plan["target_box"][3]), style_key[0], style_key[1]
        )
        if document_key not in document_sdf_model_cache:
            document_sdf_model_cache[document_key] = build_document_glyph_sdf_model(
                replacement,
                int(plan["target_box"][3]),
                glyphs,
                labels,
                all_target_labels,
                target_stroke_median=float(row_median),
                target_stroke_mean=float(row_mean),
            )
        document_model = document_sdf_model_cache[document_key]
        if document_model is not None:
            model, model_height, model_report = document_model
            plan.update({
                "mode": "sdf",
                "model_sdf": model,
                "model_height": model_height,
                "model_report": model_report,
                "model_source": "same_document_glyph_sdf_consensus",
                "sdf_fallback_reason": "no_safe_same_row_native_donor",
                "fallback_row_stroke_reference": {
                    "median_px": float(row_median),
                    "mean_px": float(row_mean),
                    "samples": row_strokes,
                },
            })
            return

        font_key = (replacement, style_key[0], style_key[1])
        font_fit_error = None
        if font_key not in font_sdf_model_cache:
            try:
                font_sdf_model_cache[font_key] = build_font_library_glyph_sdf_model(
                    replacement, font_library_bytes, binary, labels, glyphs, all_target_labels
                )
            except RuntimeError as failure:
                message = str(failure)
                if not (
                    message.startswith("FONT_FIT_INSUFFICIENT_PEER_SAMPLES") or
                    message.startswith("GPT_FONT_LIBRARY_MATCH_CONFIDENCE_LOW")
                ):
                    raise
                font_sdf_model_cache[font_key] = None
                font_fit_error = message
        font_model = font_sdf_model_cache[font_key]
        if font_model is not None:
            model, model_height, model_report, model_source = font_model
            plan.update({
                "mode": "sdf",
                "model_sdf": model,
                "model_height": model_height,
                "model_report": model_report,
                "model_source": model_source,
                "sdf_fallback_reason": "no_safe_native_or_style_matched_document_glyph_model",
                "fallback_row_stroke_reference": {
                    "median_px": float(row_median),
                    "mean_px": float(row_mean),
                    "samples": row_strokes,
                },
            })
            return

        document_count = sum(
            1 for glyph in glyphs
            if glyph.text == replacement and glyph.component_label not in all_target_labels
        )
        if replacement == "7" and plan["request"].get("draw_fallback", True):
            plan.update({
                "mode": "draw7",
                "sdf_fallback_reason": "no_safe_native_document_or_font_source_use_gpt_vector_7",
                "font_fit_rejection": font_fit_error,
                "fallback_row_stroke_reference": {
                    "median_px": float(row_median),
                    "mean_px": float(row_mean),
                    "samples": row_strokes,
                },
            })
            return
        if replacement.isascii() and replacement.isalpha():
            raise RuntimeError(
                f"GPT_NO_SAFE_LETTER_SOURCE: character={replacement}; "
                f"same_row_native_donor=0; document_samples={document_count}; "
                f"font_library_fit={font_fit_error or 'unavailable_or_insufficient'}"
            )
        raise RuntimeError(
            f"GPT_NO_SAFE_GLYPH_SOURCE: character={replacement}; "
            f"same_row_native_donor=0; document_samples={document_count}; "
            f"font_library_fit={font_fit_error or 'unavailable_or_insufficient'}"
        )

    for plan in plans:
        request = plan["request"]
        if plan["mode"] != "native":
            continue
        target_label = plan["target_label"]
        target_box = plan["target_box"]
        target_anchor = plan["target_anchor_xy"]
        replacement = plan["replacement"]
        if request.get("donor_anchor_xy") is not None:
            donor_anchor = tuple(map(float, request["donor_anchor_xy"]))
            donor_match = resolve_component(
                stats, centers, donor_anchor, float(request.get("anchor_radius", 8.0))
            )
            donor_distance, donor_label, donor_box, donor_center = donor_match
            if donor_label in all_target_labels:
                raise RuntimeError(f"GPT_EXPLICIT_DONOR_IS_SELECTED_TARGET donor_label={donor_label}")
            if abs(int(donor_box[1]) - int(target_box[1])) > 1:
                raise RuntimeError(
                    f"GPT_EXPLICIT_DONOR_NOT_SAME_VISUAL_ROW: target={target_box}; donor={donor_box}"
                )
            donor_semantic = {
                "source": "explicit_gpt_visual_donor_anchor",
                "ocr_semantic": replacement,
                "same_visual_row": True,
            }
        else:
            # Raw source pixels are reusable only from the same visual row.
            # Cross-row candidates are shape-training evidence for SDF, never bitmap donors.
            found = choose_donor(
                replacement, target_box, target_label, all_target_labels,
                glyphs,
                labels,
                allow_cross_row=bool(request.get("allow_cross_row_donor", False)) and replacement.isdigit(),
            )
            if found is None:
                make_sdf_fallback(plan)
                continue
            donor_label, donor_box, donor_semantic = found
            donor_anchor = tuple(map(float, centers[donor_label]))
            donor_distance = float(
                math.hypot(
                    donor_anchor[0] - target_anchor[0],
                    donor_anchor[1] - target_anchor[1],
                )
            )
            donor_center = tuple(map(float, centers[donor_label]))
        dx, dy, dw, dh, donor_area = donor_box
        tx, ty, tw, th, _ = target_box
        if abs(th - dh) > max(1, round(th * 0.08)):
            make_sdf_fallback(plan)
            continue
        plan.update({
            "donor_label": donor_label,
            "donor_box": donor_box,
            "donor_anchor_xy": donor_anchor,
            "donor_anchor_distance_px": donor_distance,
            "donor_semantic": donor_semantic,
            "donor_center": donor_center,
            "donor_area": donor_area,
            "native_size_preserved": True,
        })
    for plan in plans:
        plan.pop("request", None)

    target_labels = {plan["target_label"] for plan in plans}
    donor_labels = {
        plan.get("donor_label") for plan in plans if plan["mode"] == "native"
    }
    if target_labels & donor_labels:
        raise RuntimeError("GPT_BATCH_DONOR_IS_ALSO_SELECTED_TARGET")

    donor_alpha_cache: dict[int, tuple[np.ndarray, dict[str, Any]]] = {}
    for plan in plans:
        if plan["mode"] != "native":
            continue
        label = plan["donor_label"]
        if label not in donor_alpha_cache:
            donor_alpha_cache[label] = recover_source_alpha(
                source, labels, label, plan["donor_box"], inpaint_radius
            )
        alpha, alpha_report = donor_alpha_cache[label]
        if plan.get("donor_semantic", {}).get("cross_row_exact_geometry_native"):
            target_alpha, target_alpha_report = recover_source_alpha(
                source, labels, plan["target_label"], plan["target_box"], inpaint_radius
            )
            alpha, alpha_match_report = match_cross_row_donor_alpha_to_target(
                alpha, alpha_report, plan["donor_box"], label,
                target_alpha, target_alpha_report, plan["target_box"],
                plan["target_label"], labels,
            )
            plan["cross_row_alpha_profile_match"] = alpha_match_report
            alpha_report = {
                **alpha_report,
                "cross_row_alpha_profile_match": alpha_match_report,
                "target_original_alpha_report": target_alpha_report,
            }
        plan["donor_alpha"] = alpha
        plan["donor_alpha_report"] = alpha_report
        tx, ty, tw, th, _ = plan["target_box"]
        dx, dy, dw, dh, _ = plan["donor_box"]
        destination_ink_left = int(round(tx + (tw - dw) * 0.5))
        destination_ink_top = int(ty + th - dh)
        plan["destination_left"] = max(0, destination_ink_left - 1)
        plan["destination_top"] = max(0, destination_ink_top - 1)
        plan["donor_destination_bbox_xywh"] = [
            destination_ink_left, destination_ink_top, dw, dh
        ]

    row_groups = group_targets_by_visual_row(plans)
    for group_index, group in enumerate(row_groups):
        representative_x = float(np.median([plan["center_x"] for plan in group]))
        representative = min(
            group,
            key=lambda plan: (
                abs(plan["center_x"] - representative_x), plan["target_label"]
            ),
        )
        row_color, row_color_report = choose_same_row_color(
            source, labels, stats,
            representative["target_label"], representative["target_box"],
        )
        for plan in group:
            plan["row_color"] = tuple(map(int, row_color))
            plan["row_color_report"] = row_color_report
            plan["row_group"] = group_index

    unselected_core = (
        ((labels > 0) & ~np.isin(
            labels, np.fromiter(target_labels, dtype=np.int32)
        )).astype(np.uint8) * 255
    )
    unselected_halo = cv2.dilate(
        unselected_core, np.ones((3, 3), np.uint8), iterations=1
    ) > 0

    # A candidate can be same-row and still unsafe because its recovered alpha
    # touches an unselected glyph. Such a donor is rejected and reconstructed.
    for plan in plans:
        if plan["mode"] != "native":
            continue
        alpha = plan["donor_alpha"]
        ah, aw = alpha.shape
        left, top = plan["destination_left"], plan["destination_top"]
        right, bottom = left + aw, top + ah
        if right > width or bottom > height:
            make_sdf_fallback(plan)
            continue
        dest_labels = labels[top:bottom, left:right]
        allowed_own_target = dest_labels == plan["target_label"]
        neighbor_overlap = (
            (alpha > 0) & (dest_labels > 0) & ~allowed_own_target
        )
        blocked = (alpha > 0) & unselected_halo[top:bottom, left:right]
        overlap_count = int(np.count_nonzero(neighbor_overlap | blocked))
        if overlap_count:
            plan["native_rejected_reason"] = (
                f"GPT_DONOR_OVERLAPS_UNSELECTED_NEIGHBOR count={overlap_count}"
            )
            make_sdf_fallback(plan)
            for key in (
                "donor_label", "donor_box", "donor_anchor_xy",
                "donor_anchor_distance_px", "donor_semantic", "donor_center",
                "donor_area", "donor_alpha", "donor_alpha_report",
                "destination_left", "destination_top",
                "donor_destination_bbox_xywh",
            ):
                plan.pop(key, None)

    render_runtime = None
    sdf_row_styles = {}
    if any(plan["mode"] == "sdf" for plan in plans):
        import receipt7_render_runtime as render_runtime_module
        render_runtime = render_runtime_module
        for group_index, group in enumerate(row_groups):
            if not any(plan["mode"] == "sdf" for plan in group):
                continue
            representative_x = float(np.median([plan["center_x"] for plan in group]))
            representative = min(
                group,
                key=lambda plan: (
                    abs(plan["center_x"] - representative_x), plan["target_label"]
                ),
            )
            edge_profile, edge_report = render_runtime.build_edge_profile(
                source, labels, stats,
                representative["target_label"],
                representative["target_box"],
                representative["row_color"],
            )
            reference_median, reference_mean, row_strokes = (
                render_runtime.measure_target_row_width(
                    labels, stats,
                    representative["target_label"],
                    representative["target_box"],
                )
            )
            sdf_row_styles[group_index] = {
                "edge_profile": edge_profile,
                "edge_report": edge_report,
                "reference_row_median_px": float(reference_median),
                "reference_row_mean_px": float(reference_mean),
                "row_strokes": row_strokes,
            }

    target_supports = {}
    for plan in plans:
        label = plan["target_label"]
        x, y, w, h, _ = plan["target_box"]
        core = np.zeros((height, width), np.uint8)
        core[y:y + h, x:x + w] = (
            labels[y:y + h, x:x + w] == label
        ).astype(np.uint8) * 255
        target_supports[label] = cv2.dilate(
            core, np.ones((3, 3), np.uint8), iterations=1
        ) > 0
    target_repair_union = np.zeros((height, width), bool)
    for label, support in target_supports.items():
        support &= ~unselected_halo
        target_repair_union |= support
    repair_u8 = target_repair_union.astype(np.uint8) * 255
    repaired_full = cv2.inpaint(
        source, repair_u8, float(inpaint_radius), cv2.INPAINT_TELEA
    )
    output = source.copy()
    output[target_repair_union] = repaired_full[target_repair_union]

    overlay_masks: dict[int, np.ndarray] = {}
    overlay_colors: dict[int, tuple[int, int, int]] = {}
    sdf_patches: dict[int, tuple[int, int, int, int, np.ndarray]] = {}
    style_reports: dict[int, dict[str, Any]] = {}
    for plan in plans:
        target_label = plan["target_label"]
        tx, ty, tw, th, _ = plan["target_box"]
        if plan["mode"] == "native":
            alpha = plan["donor_alpha"]
            ah, aw = alpha.shape
            left, top = plan["destination_left"], plan["destination_top"]
            right, bottom = left + aw, top + ah
            overlay_mask = np.zeros((height, width), np.uint8)
            overlay_mask[top:bottom, left:right] = alpha
            overlay_masks[target_label] = overlay_mask
            overlay_colors[target_label] = plan["row_color"]
            plan["donor_destination_xyxy"] = [left, top, right, bottom]
            plan["donor_neighbor_overlap_pixels"] = 0
        elif plan["mode"] == "draw7":
            ink_height = th
            row_stroke_width, measured_row_glyph_width, row_stroke_report = (
                measure_same_row_stroke_style(
                    labels, stats, target_label, plan["target_box"]
                )
            )
            ink_width = max(5, int(round(measured_row_glyph_width)))
            alpha, style = calibrate_seven_stroke(
                ink_width,
                ink_height,
                row_stroke_width,
                float(row_stroke_report.get('median_stroke_mean_px', row_stroke_width)),
            )
            style["row_style_measurement"] = row_stroke_report
            style["ink_width_from_same_row_median"] = ink_width
            ink_left = int(round(tx + (tw - ink_width) * 0.5))
            ink_top = ty
            left, top = max(0, ink_left - 1), max(0, ink_top - 1)
            right, bottom = min(width, ink_left + ink_width + 1), min(
                height, ink_top + ink_height + 1
            )
            canvas = np.zeros((height, width), np.uint8)
            cropped = alpha[:bottom - top - 2, :right - left - 2]
            canvas[
                top + 1:top + 1 + cropped.shape[0],
                left + 1:left + 1 + cropped.shape[1],
            ] = cropped
            if np.any((canvas > 0) & unselected_halo):
                raise RuntimeError("GPT_HANDDRAWN_7_OVERLAPS_UNSELECTED_NEIGHBOR")
            overlay_masks[target_label] = canvas
            overlay_colors[target_label] = plan["row_color"]
            plan["draw7_patch_xyxy"] = [left, top, right, bottom]
            plan["draw7_geometry"] = {
                "ink_size_wh": [ink_width, ink_height],
                "normalized_path": [[0.08, 0.1], [0.92, 0.1], [0.4, 0.96]],
                **style,
            }
            style_reports[target_label] = style
        elif plan["mode"] == "sdf":
            if render_runtime is None:
                raise RuntimeError("GPT_SDF_RENDER_RUNTIME_UNAVAILABLE")
            target_output, sdf_report = render_runtime.render_sdf_replacement(
                source=source,
                labels=labels,
                stats=stats,
                centers=centers,
                target_label=target_label,
                target_box=plan["target_box"],
                target_match=plan["target_match"],
                model_sdf=plan["model_sdf"],
                model_height=plan["model_height"],
                model_report=plan["model_report"],
                source_method=plan["model_source"],
                inpaint_radius=float(inpaint_radius),
                target_character=plan["replacement"],
                row_color_override=plan["row_color"],
                prepared_background=output,
                prepared_repair_mask=repair_u8,
                prepared_row_style=sdf_row_styles[plan["row_group"]],
                row_color_override_verified=True,
                prepared_repair_pixel_count=int(target_repair_union.sum()),
                selected_target_labels=target_labels,
            )
            patch = target_output["patch"]
            left, top, right, bottom = map(
                int, target_output["patch_xyxy"]
            )
            prepared_crop = output[top:bottom, left:right]
            support = np.any(patch != prepared_crop, axis=2)
            if not np.any(support):
                raise RuntimeError(
                    f"GPT_SDF_RENDER_NO_VISIBLE_INK: character={plan['replacement']}; "
                    f"target={plan['target_box']}"
                )
            overlay_mask = np.zeros((height, width), np.uint8)
            overlay_mask[top:bottom, left:right] = support.astype(np.uint8) * 255
            overlay_masks[target_label] = overlay_mask
            overlay_colors[target_label] = plan["row_color"]
            sdf_patches[target_label] = (left, top, right, bottom, patch)
            plan["sdf_render_patch_xyxy"] = [left, top, right, bottom]
            plan["sdf_render_report"] = sdf_report
        else:
            raise RuntimeError(f"GPT_UNKNOWN_RENDER_MODE: {plan['mode']}")

    overlay_stack = np.stack([
        overlay_masks[plan["target_label"]] > 0
        for plan in sorted(plans, key=lambda plan: plan["target_label"])
    ], axis=0)
    overlay_conflict_mask = overlay_stack.sum(axis=0) > 1
    overlay_conflicts = int(np.count_nonzero(overlay_conflict_mask))
    overlay_owner = np.full((height, width), -1, dtype=np.int32)
    ordered_plans = sorted(plans, key=lambda plan: plan["target_label"])
    for plan in ordered_plans:
        label = plan["target_label"]
        mask = overlay_masks[label] > 0
        if not np.any(mask):
            continue
        ys, xs = np.nonzero(mask)
        distance = (
            (xs - plan["target_center"][0]) ** 2 +
            (ys - plan["target_center"][1]) ** 2
        )
        existing = overlay_owner[ys, xs]
        current_dist = np.full(len(xs), np.inf, dtype=np.float64)
        has_owner = existing >= 0
        if np.any(has_owner):
            for old_label in np.unique(existing[has_owner]):
                old_plan = next(
                    item for item in plans
                    if item["target_label"] == int(old_label)
                )
                idx = np.flatnonzero(existing == old_label)
                ox, oy = old_plan["target_center"]
                current_dist[idx] = (
                    (xs[idx] - ox) ** 2 + (ys[idx] - oy) ** 2
                )
        better = (
            ~has_owner | (distance < current_dist) |
            ((distance == current_dist) & (label < existing))
        )
        overlay_owner[ys[better], xs[better]] = label

    for plan in ordered_plans:
        label = plan["target_label"]
        owned = overlay_owner == label
        if not np.any(owned):
            continue
        if label in sdf_patches:
            left, top, right, bottom, patch = sdf_patches[label]
            patch_owner = overlay_owner[top:bottom, left:right] == label
            output_crop = output[top:bottom, left:right]
            output_crop[patch_owner] = patch[patch_owner]
        else:
            color = np.asarray(plan["row_color"], dtype=np.float32).reshape(1, 1, 3)
            alpha_full = overlay_masks[label].astype(np.float32) / 255.0
            a = alpha_full[owned][:, None]
            base_pixels = output[owned].astype(np.float32)
            comp = np.rint(
                a * color.reshape(3) + (1.0 - a) * base_pixels
            ).clip(0, 255).astype(np.uint8)
            output[owned] = comp

    changed = np.any(output != source, axis=2)
    allowed = target_repair_union.copy()
    for mask in overlay_masks.values():
        allowed |= mask > 0
    outside_allowed = int(np.count_nonzero(changed & ~allowed))
    unselected_modified = int(np.count_nonzero(changed & unselected_halo))
    donor_source_modified = 0
    per_target = []
    for plan in plans:
        tx, ty, tw, th, _ = plan["target_box"]
        target_pixels_changed = int(np.count_nonzero(
            changed[ty:ty + th, tx:tx + tw]
        ))
        donor_changed = 0
        if plan["mode"] == "native":
            dx, dy, dw, dh, _ = plan["donor_box"]
            donor_changed = int(np.count_nonzero(changed[dy:dy + dh, dx:dx + dw]))
            donor_source_modified += donor_changed
            rendered_bbox = plan["donor_destination_bbox_xywh"]
        elif plan["mode"] == "draw7":
            rendered = plan["draw7_patch_xyxy"]
            rendered_bbox = [
                rendered[0] + 1, rendered[1] + 1,
                *plan["draw7_geometry"]["ink_size_wh"],
            ]
        else:
            left, top, right, bottom = plan["sdf_render_patch_xyxy"]
            rendered_bbox = [left, top, right - left, bottom - top]
        per_target.append({
            "target_anchor_xy": list(plan["target_anchor_xy"]),
            "target_component_label": int(plan["target_label"]),
            "target_bbox_xywh": list(plan["target_box"][:4]),
            "replacement": plan["replacement"],
            "render_mode": plan["mode"],
            "target_region_changed_pixels": target_pixels_changed,
            "donor_source_changed_pixels": donor_changed,
            "row_color_bgr": list(plan["row_color"]),
            "row_color_report": plan["row_color_report"],
            "donor_bbox_xywh": (
                list(plan["donor_box"][:4]) if plan["mode"] == "native" else None
            ),
            "donor_destination_bbox_xywh": plan.get("donor_destination_bbox_xywh"),
            "rendered_bbox_xywh": rendered_bbox,
            "donor_alpha_report": plan.get("donor_alpha_report"),
            "cross_row_alpha_profile_match": plan.get("cross_row_alpha_profile_match"),
            "draw7_geometry": plan.get("draw7_geometry"),
            "donor_semantic": plan.get("donor_semantic"),
            "native_rejected_reason": plan.get("native_rejected_reason"),
            "sdf_model_report": plan.get("model_report") if plan["mode"] == "sdf" else None,
            "sdf_render_report": plan.get("sdf_render_report"),
            "sdf_fallback_reason": plan.get("sdf_fallback_reason"),
        })
    audit = {
        "changed_pixels": int(changed.sum()),
        "outside_allowed_mask_pixels": outside_allowed,
        "unselected_neighbor_or_halo_modified_pixels": unselected_modified,
        "donor_source_modified_pixels": donor_source_modified,
        "overlay_conflict_pixels_resolved": overlay_conflicts,
        "all_targets_changed": all(
            item["target_region_changed_pixels"] > 0 for item in per_target
        ),
        "pass": (
            outside_allowed == 0 and unselected_modified == 0 and
            donor_source_modified == 0 and
            all(item["target_region_changed_pixels"] > 0 for item in per_target)
        ),
    }
    report = {
        "algorithm": "gpt_visual_reference_batch_v2_same_row_sdf",
        "segmentation": {
            "method": "adaptive_gaussian_inverse",
            "block_size": block_size,
            "C": threshold_c,
            "connectivity": 8,
            "connected_components": int(len(stats) - 1),
            "scan_count": 1,
        },
        "background_repair": {
            "method": "Telea",
            "radius_px": inpaint_radius,
            "union_mask_pixels": int(target_repair_union.sum()),
            "repair_pass_count": 1,
        },
        "donor_policy": "same_visual_row_only; document_sdf_or_fitted_ascii_font_fallback",
        "target_count": len(plans),
        "donor_alpha_cache_entries": len(donor_alpha_cache),
        "document_sdf_model_cache_entries": sum(
            model is not None for model in document_sdf_model_cache.values()
        ),
        "font_sdf_model_cache_entries": sum(
            model is not None for model in font_sdf_model_cache.values()
        ),
        "visual_row_count": len(row_groups),
        "targets": per_target,
        "final_pixel_audit": audit,
    }
    if not audit["pass"]:
        raise RuntimeError(
            "GPT_BATCH_PIXEL_AUDIT_FAILED: " + json.dumps(audit, ensure_ascii=False)
        )
    return output, report

def exact_color_medoid(pixels: np.ndarray) -> tuple[tuple[int, int, int], int]:
    """Return a real BGR color from the crop, never an averaged RGB color."""
    if pixels.size == 0:
        raise RuntimeError('EMPTY_GLYPH_COLOR_PIXELS')
    luminance = cv2.cvtColor(pixels.reshape(-1, 1, 3), cv2.COLOR_BGR2GRAY).ravel()
    darkest = pixels[luminance <= np.percentile(luminance, 30)]
    colors, counts = np.unique(darkest.reshape(-1, 3), axis=0, return_counts=True)
    delta = colors[:, None, :].astype(np.int32) - colors[None, :, :].astype(np.int32)
    squared_distance = np.sum(delta * delta, axis=2)
    medoid = int(np.argmin(squared_distance @ counts.astype(np.int64)))
    return (tuple(map(int, colors[medoid])), int(len(darkest)))

def choose_same_row_color(source: np.ndarray, labels: np.ndarray, stats: np.ndarray, target_label: int, target_box: tuple[int, int, int, int, int]):
    tx, ty, tw, th, _ = target_box
    glyph_colors: list[tuple[tuple[int, int, int], int]] = []
    for label in range(1, len(stats)):
        if label == target_label:
            continue
        x, y, width, height, _ = map(int, stats[label])
        if min(width, height) < 3 or max(width, height) < 8:
            continue
        if abs(y - ty) > 2 or abs(height - th) > 2:
            continue
        if not tx - 12 * th <= x < tx + 12 * th:
            continue
        local_mask = labels[y:y + height, x:x + width] == label
        if not np.any(local_mask):
            continue
        color, dark_pixels = exact_color_medoid(source[y:y + height, x:x + width][local_mask])
        glyph_colors.append((color, dark_pixels))
    if not glyph_colors:
        x, y, width, height, _ = target_box
        local_mask = labels[y:y + height, x:x + width] == target_label
        color, votes = exact_color_medoid(source[y:y + height, x:x + width][local_mask])
        return (color, {'glyphs': 0, 'method': 'target_exact_source_color', 'votes': votes})
    colors = np.asarray([entry[0] for entry in glyph_colors], dtype=np.int32)
    evidence = np.asarray([entry[1] for entry in glyph_colors], dtype=np.int64)
    delta = colors[:, None, :] - colors[None, :, :]
    squared_distance = np.sum(delta * delta, axis=2)
    clusters = [np.flatnonzero(squared_distance[index] <= 14 * 14).tolist() for index in range(len(glyph_colors))]
    winning = max(clusters, key=lambda members: (len(members), int(evidence[members].sum())))
    required = len(glyph_colors) // 2 + 1
    if len(winning) >= required:
        selected = min(winning, key=lambda index: int(squared_distance[index, winning].sum()))
        method = 'same_row_majority_cluster_actual_color_medoid'
        votes = len(winning)
        color = tuple(map(int, colors[selected]))
    else:
        x, y, width, height, _ = target_box
        local_mask = labels[y:y + height, x:x + width] == target_label
        color, votes = exact_color_medoid(source[y:y + height, x:x + width][local_mask])
        method = 'target_exact_source_color_fallback'
    return (color, {'glyphs': len(glyph_colors), 'cluster_votes': len(winning), 'required_majority': required, 'method': method, 'chosen_bgr': list(color), 'all_candidates_are_source_colors': True})

def recover_source_alpha(source: np.ndarray, labels: np.ndarray, label: int, box: tuple[int, int, int, int, int], inpaint_radius: float):
    image_height, image_width = source.shape[:2]
    x, y, width, height, _ = box
    left, top = (max(0, x - 1), max(0, y - 1))
    right, bottom = (min(image_width, x + width + 1), min(image_height, y + height + 1))
    crop = source[top:bottom, left:right].copy()
    core = (labels[top:bottom, left:right] == label).astype(np.uint8) * 255
    support = cv2.dilate(core, np.ones((3, 3), np.uint8), iterations=1)
    background = cv2.inpaint(crop, support, inpaint_radius, cv2.INPAINT_TELEA)
    ink = crop[core > 0]
    luminance = cv2.cvtColor(ink.reshape(-1, 1, 3), cv2.COLOR_BGR2GRAY).ravel()
    darkest = ink[luminance <= np.percentile(luminance, 25)]
    if not len(darkest):
        raise RuntimeError('SOURCE_GLYPH_FOREGROUND_EMPTY')
    foreground = np.median(darkest.astype(np.float32), axis=0)
    bg = background.astype(np.float32)
    observed = crop.astype(np.float32)
    vector = bg - foreground.reshape(1, 1, 3)
    denominator = np.sum(vector * vector, axis=2)
    numerator = np.sum((bg - observed) * vector, axis=2)
    alpha = np.zeros(core.shape, dtype=np.float32)
    valid = (support > 0) & (denominator > 25)
    alpha[valid] = np.clip(numerator[valid] / denominator[valid], 0, 1)
    alpha[support == 0] = 0
    alpha_u8 = np.rint(alpha * 255).astype(np.uint8)
    return (alpha_u8, {'source_bbox_xywh': [x, y, width, height], 'core_pixels': int(np.count_nonzero(core)), 'support_pixels': int(np.count_nonzero(support)), 'nonzero_alpha_pixels': int(np.count_nonzero(alpha_u8)), 'foreground_estimate_bgr_for_alpha_only': np.rint(foreground).astype(int).tolist(), 'crop_xyxy': [left, top, right, bottom]})

def _centerline_alpha_quantiles(alpha, alpha_report, labels, glyph_box, glyph_label):
    """Measure recovered alpha on a real source component's medial centerline."""
    import receipt7_render_runtime as render_runtime

    x, y, w, h, _ = map(int, glyph_box)
    crop = alpha_report.get("crop_xyxy")
    if not isinstance(crop, (list, tuple)) or len(crop) != 4:
        raise RuntimeError("CROSS_ROW_ALPHA_CROP_ORIGIN_MISSING")
    crop_left, crop_top, _, _ = map(int, crop)
    core = labels[y:y + h, x:x + w] == int(glyph_label)
    if core.shape != (h, w) or not np.any(core):
        raise RuntimeError("CROSS_ROW_ALPHA_CORE_MASK_INVALID")
    skeleton = render_runtime._morphological_skeleton(core.astype(np.uint8))
    if not np.any(skeleton):
        raise RuntimeError("CROSS_ROW_ALPHA_CENTERLINE_MISSING")
    local_left, local_top = x - crop_left, y - crop_top
    patch = alpha[local_top:local_top + h, local_left:local_left + w]
    if patch.shape != (h, w):
        raise RuntimeError(
            f"CROSS_ROW_ALPHA_PATCH_SIZE_MISMATCH expected={(h, w)} actual={patch.shape}"
        )
    values = patch[skeleton].astype(np.float32) / 255.0
    values = values[(values > 0.02) & (values <= 1.0)]
    if values.size < 3:
        raise RuntimeError(f"CROSS_ROW_ALPHA_EVIDENCE_INSUFFICIENT samples={values.size}")
    return np.quantile(values, [0.10, 0.50, 0.90]).astype(np.float32)


def match_cross_row_donor_alpha_to_target(
    donor_alpha, donor_alpha_report, donor_box, donor_label,
    target_alpha, target_alpha_report, target_box, target_label, labels,
):
    """Match q10/q50/q90 to the original target; do not change foreground colour."""
    donor_q = _centerline_alpha_quantiles(
        donor_alpha, donor_alpha_report, labels, donor_box, donor_label
    )
    target_q = _centerline_alpha_quantiles(
        target_alpha, target_alpha_report, labels, target_box, target_label
    )
    if float(donor_q[0]) <= 0.05 or float(target_q[0]) <= 0.05:
        raise RuntimeError(
            "CROSS_ROW_ALPHA_Q10_TOO_LOW: "
            f"donor={donor_q.tolist()}; target={target_q.tolist()}"
        )
    if float(donor_q[0]) >= 0.999 and float(target_q[0]) >= 0.999:
        gamma = 1.0
    elif float(donor_q[0]) >= 0.999 or float(target_q[0]) >= 0.999:
        raise RuntimeError(
            "CROSS_ROW_ALPHA_PROFILE_INCOMPATIBLE: "
            f"donor={donor_q.tolist()}; target={target_q.tolist()}"
        )
    else:
        gamma = float(np.log(float(target_q[0])) / np.log(float(donor_q[0])))
    if not 0.45 <= gamma <= 2.20:
        raise RuntimeError(
            "CROSS_ROW_ALPHA_GAMMA_OUT_OF_RANGE: "
            f"gamma={gamma:.4f}; donor={donor_q.tolist()}; target={target_q.tolist()}"
        )
    normalized = np.clip(donor_alpha.astype(np.float32) / 255.0, 0.0, 1.0)
    adjusted = np.rint(np.power(normalized, gamma) * 255.0).clip(0, 255).astype(np.uint8)
    predicted_q = np.power(donor_q, gamma)
    errors = np.abs(predicted_q - target_q)
    tolerances = np.asarray([0.025, 0.035, 0.060], dtype=np.float32)
    if np.any(errors > tolerances):
        raise RuntimeError(
            "CROSS_ROW_ALPHA_PROFILE_MATCH_FAILED: "
            f"predicted={predicted_q.tolist()}; target={target_q.tolist()}; "
            f"errors={errors.tolist()}; tolerances={tolerances.tolist()}"
        )
    return adjusted, {
        "method": "target_original_centerline_alpha_profile_gamma_match",
        "donor_centerline_alpha_q10_q50_q90": [round(float(v), 4) for v in donor_q],
        "target_original_centerline_alpha_q10_q50_q90": [round(float(v), 4) for v in target_q],
        "predicted_output_centerline_alpha_q10_q50_q90": [round(float(v), 4) for v in predicted_q],
        "absolute_quantile_errors": [round(float(v), 4) for v in errors],
        "strict_quantile_tolerances": [0.025, 0.035, 0.060],
        "gamma": round(float(gamma), 4),
        "native_geometry_scale": [1.0, 1.0],
        "foreground_colour_modified": False,
    }


def build_ocr_glyphs_from_anchors(ocr_hints, labels, stats, centers, radius=10.0):
    by_label = {}
    for index, hint in enumerate(ocr_hints):
        text = str(hint.get("text", ""))
        if len(text) != 1 or not text.isascii() or not text.isalnum():
            continue
        anchor = tuple(map(float, hint["anchor_xy"]))
        confidence = float(hint.get("confidence", 0.0))
        ax, ay = anchor
        image_height, image_width = labels.shape[:2]
        if not (math.isfinite(ax) and math.isfinite(ay) and
                0.0 <= ax < image_width and 0.0 <= ay < image_height):
            if hint.get("selected", False):
                raise RuntimeError(
                    f"GPT_SELECTED_OCR_ANCHOR_OUT_OF_BOUNDS: anchor={anchor}; "
                    f"image={image_width}x{image_height}"
                )
            continue
        try:
            distance, label, box, _ = resolve_component(stats, centers, anchor, radius)
        except RuntimeError as failure:
            if hint.get("selected", False):
                raise RuntimeError("GPT_SELECTED_OCR_ANCHOR_COMPONENT_FAILED: " + str(failure)) from failure
            continue
        glyph = OcrGlyph(text, anchor, label, box, confidence if confidence > 0 else 1.0 / (1.0 + distance))
        previous = by_label.get(label)
        # Match the independent GPT reference OCR adapter exactly: a connected
        # pixel component has one semantic donor label, chosen by the strongest
        # OCR confidence. Target component ownership is resolved independently
        # from the explicit selected anchors in gpt_replace_batch().
        if previous is None or glyph.confidence > previous.confidence:
            by_label[label] = glyph
    return list(by_label.values())


def replace_batch_from_android_bytes(encoded_image, requests_json, ocr_hints_json,
                                     block_size=25, threshold_c=11, inpaint_radius=2.0,
                                     font_library_bytes=b""):
    encoded = np.frombuffer(bytes(encoded_image), dtype=np.uint8)
    source = cv2.imdecode(encoded, cv2.IMREAD_COLOR)
    if source is None:
        raise RuntimeError("GPT_ANDROID_INPUT_DECODE_FAILED")
    requests = json.loads(str(requests_json))
    ocr_hints = json.loads(str(ocr_hints_json))
    if not isinstance(requests, list) or not requests:
        raise RuntimeError("GPT_ANDROID_BATCH_REQUESTS_EMPTY")
    if not isinstance(ocr_hints, list):
        raise RuntimeError("GPT_ANDROID_OCR_HINTS_INVALID")

    # One exact GPT scan is the source of target cells, donors, masks and all geometry.
    scan_result = adaptive_scan(source, int(block_size), int(threshold_c))
    binary, labels, stats, centers = scan_result
    glyphs = build_ocr_glyphs_from_anchors(ocr_hints, labels, stats, centers, radius=10.0)
    output, report = gpt_replace_batch(
        source, requests, int(block_size), int(threshold_c), float(inpaint_radius),
        tesseract_glyphs=glyphs, scan_result=scan_result,
        font_library_bytes=bytes(font_library_bytes or b""),
    )
    ok, output_png = cv2.imencode(".png", output)
    if not ok:
        raise RuntimeError("GPT_ANDROID_OUTPUT_ENCODE_FAILED")
    raw_report = json.dumps(report, ensure_ascii=False)
    target_archives = []
    for item in report["targets"]:
        label = int(item["target_component_label"])
        x, y, w, h = map(int, item["target_bbox_xywh"])
        area = int(stats[label, cv2.CC_STAT_AREA])
        core_mask = (labels[y:y + h, x:x + w] == label).astype(np.uint8)
        edge_alpha, alpha_report = recover_source_alpha(
            source, labels, label, (x, y, w, h, area), float(inpaint_radius)
        )
        target_archives.append({
            "target_anchor_xy": item["target_anchor_xy"],
            "target_component_label": label,
            "target_bbox_xywh": [x, y, w, h],
            "target_area": area,
            "replacement": item["replacement"],
            "rendered_bbox_xywh": item["rendered_bbox_xywh"],
            "render_mode": item["render_mode"],
            "donor_bbox_xywh": item["donor_bbox_xywh"],
            "donor_destination_bbox_xywh": item["donor_destination_bbox_xywh"],
            "draw7_geometry": item["draw7_geometry"],
            "source_component_mask_base64": base64.b64encode(core_mask.tobytes()).decode("ascii"),
            "source_edge_alpha_base64": base64.b64encode(edge_alpha.tobytes()).decode("ascii"),
            "source_alpha_report": alpha_report,
        })
    return {
        "output_png": output_png.tobytes(),
        "report_json": raw_report,
        "target_geometry_json": json.dumps(target_archives, ensure_ascii=False),
    }
