#!/usr/bin/env python3
"""Document-first digit SDF atlas with a fitted multi-style font fallback.

The original native-pixel donor algorithm remains the preferred path. This
module is called only when that path has no approved donor. It first builds a
shape model from untouched glyphs in the same source document; only when the
document has too few examples of the requested digit does it fit the bundled
multi-style 0-9 library against the remaining visible digits.
"""
from __future__ import annotations

import json
from typing import Any

import cv2
import numpy as np

import receipt7_font_library_runtime as font_runtime

DIGITS = set("0123456789")
BLOCK_SIZE = 25
THRESHOLD_C = 11
MAX_DOCUMENT_SAMPLES = 4
MIN_DOCUMENT_SAMPLES = 2
MIN_FONT_FIT_SCORE = 0.55

_MIN_FONT_FALLBACK_SCANS: dict[int, dict] = {}
_NEXT_FONT_FALLBACK_SCAN_ID = 1


def register_capture_scan(
    labels_bytes,
    stats_bytes,
    centers_bytes,
    component_rows,
    image_width,
    image_height,
):
    """Register immutable captured glyph arrays once for all SDF models in this edit."""
    global _NEXT_FONT_FALLBACK_SCAN_ID
    width, height, rows = int(image_width), int(image_height), int(component_rows)
    if width <= 0 or height <= 0 or rows < 2:
        raise RuntimeError("FONT_FALLBACK_CAPTURE_SCAN_DIMENSIONS_INVALID")
    label_payload = bytes(labels_bytes)
    stats_payload = bytes(stats_bytes)
    center_payload = bytes(centers_bytes)
    labels = np.frombuffer(label_payload, dtype="<i4")
    stats = np.frombuffer(stats_payload, dtype="<i4")
    centers = np.frombuffer(center_payload, dtype="<f4")
    if labels.size != width * height:
        raise RuntimeError(
            f"FONT_FALLBACK_CAPTURE_LABEL_SIZE_MISMATCH expected={width * height} actual={labels.size}"
        )
    if stats.size != rows * 5 or centers.size != rows * 2:
        raise RuntimeError(
            f"FONT_FALLBACK_CAPTURE_COMPONENT_ARRAY_SIZE_MISMATCH rows={rows}"
        )
    scan_id = _NEXT_FONT_FALLBACK_SCAN_ID
    _NEXT_FONT_FALLBACK_SCAN_ID += 1
    label_matrix = labels.reshape((height, width))
    _MIN_FONT_FALLBACK_SCANS[scan_id] = {
        "labels_payload": label_payload,
        "stats_payload": stats_payload,
        "centers_payload": center_payload,
        "labels": label_matrix,
        "binary": (label_matrix > 0).astype(np.uint8) * 255,
        "stats": stats.reshape((rows, 5)),
        "centers": centers.reshape((rows, 2)),
        "image_width": width,
        "image_height": height,
        "component_rows": rows,
        "resolved_observation_cache": {},
    }
    return scan_id


def release_capture_scan(scan_id):
    _MIN_FONT_FALLBACK_SCANS.pop(int(scan_id), None)
    return True



def _tight_binary(mask: np.ndarray) -> np.ndarray | None:
    yy, xx = np.where(mask > 0)
    if len(xx) < 5:
        return None
    result = (mask[yy.min():yy.max() + 1, xx.min():xx.max() + 1] > 0).astype(np.uint8)
    h, w = result.shape
    if h < 7 or h > 40 or w < 2 or w > 32 or w / max(h, 1) > 1.40:
        return None
    return result


def _find_component(binary: np.ndarray, anchor: tuple[float, float], radius: float = 8.0):
    count, labels, stats, centers = cv2.connectedComponentsWithStats(binary.astype(np.uint8), 8)
    ax, ay = anchor
    options = []
    for label in range(1, count):
        x, y, width, height, area = map(int, stats[label])
        if area < 5 or width < 2 or height < 5:
            continue
        cx, cy = map(float, centers[label])
        distance = float(np.hypot(cx - ax, cy - ay))
        if distance <= radius:
            options.append((distance, label, (x, y, width, height, area), (cx, cy)))
    options.sort(key=lambda item: item[0])
    if not options:
        raise RuntimeError(f"FONT_TARGET_COMPONENT_NOT_FOUND anchor={anchor}")
    if len(options) > 1 and options[1][0] - options[0][0] < 0.25:
        raise RuntimeError(f"FONT_TARGET_COMPONENT_AMBIGUOUS anchor={anchor}")
    return labels, options[0]


def _resolve_observation_components(
    binary: np.ndarray,
    observations: list[dict[str, Any]],
    excluded_ids: set[int],
):
    count, labels, stats, centers = cv2.connectedComponentsWithStats(binary.astype(np.uint8), 8)
    image_h, image_w = binary.shape[:2]
    resolved = []
    used_labels: set[int] = set()
    for item in observations:
        character = str(item.get("text", ""))
        if len(character) != 1 or not character.isascii() or not character.isalnum():
            continue
        try:
            item_id = int(item.get("id", -1))
            x, y, width, height = (int(item[key]) for key in ("x", "y", "w", "h"))
        except (KeyError, TypeError, ValueError):
            continue
        if item_id in excluded_ids or width < 2 or height < 5:
            continue
        left, top = max(0, x), max(0, y)
        right, bottom = min(image_w, x + width), min(image_h, y + height)
        if right <= left or bottom <= top:
            continue
        roi = labels[top:bottom, left:right]
        choices = []
        for label in np.unique(roi):
            label = int(label)
            if label <= 0 or label in used_labels:
                continue
            overlap = int(np.count_nonzero(roi == label))
            bx, by, bw, bh, area = map(int, stats[label])
            if area < 5 or bw < 2 or bh < 5:
                continue
            ratio = overlap / max(1, area)
            cx, cy = map(float, centers[label])
            center_inside = left - 2 <= cx < right + 2 and top - 2 <= cy < bottom + 2
            if ratio < 0.45 and not center_inside:
                continue
            choices.append((overlap, ratio, label, (bx, by, bw, bh, area)))
        if not choices:
            continue
        _, _, label, box = max(choices, key=lambda row: (row[0], row[1]))
        bx, by, bw, bh, area = box
        mask = (labels[by:by + bh, bx:bx + bw] == label).astype(np.uint8)
        tight = _tight_binary(mask)
        if tight is None:
            continue
        used_labels.add(label)
        resolved.append({
            "id": item_id,
            "text": character,
            "x": bx,
            "y": by,
            "w": bw,
            "h": bh,
            "area": area,
            "mask": tight,
            "label": label,
        })
    return resolved, labels, stats, centers


def _shape_iou(first: np.ndarray, second: np.ndarray) -> float:
    a = first >= 0
    b = second >= 0
    return float(np.count_nonzero(a & b) / max(1, np.count_nonzero(a | b)))


def _build_document_digit_model(samples: list[dict[str, Any]], target_height: int):
    tolerance = max(1, int(round(target_height * 0.08)))
    size_matched = [entry for entry in samples if abs(entry["h"] - target_height) <= tolerance]
    if len(size_matched) < MIN_DOCUMENT_SAMPLES:
        ordered = sorted(samples, key=lambda entry: (abs(entry["h"] - target_height), -entry["area"]))
        size_matched = ordered[:min(MAX_DOCUMENT_SAMPLES, len(ordered))]
    if len(size_matched) < MIN_DOCUMENT_SAMPLES:
        return None

    normalized = [font_runtime._normalize_sdf(entry["mask"]) for entry in size_matched]
    similarities = np.eye(len(normalized), dtype=np.float32)
    for i in range(len(normalized)):
        for j in range(i + 1, len(normalized)):
            score = _shape_iou(normalized[i], normalized[j])
            similarities[i, j] = similarities[j, i] = score
    quality = similarities.sum(axis=1) / max(1, len(normalized) - 1)
    selected_indices = np.argsort(-quality, kind="stable")[:min(MAX_DOCUMENT_SAMPLES, len(normalized))]
    selected = [int(index) for index in selected_indices]
    model = np.median(np.stack([normalized[index] for index in selected], axis=0), axis=0).astype(np.float32)
    model_height = float(np.median([size_matched[index]["h"] for index in selected]))
    report = {
        "method": "same_document_digit_sdf_consensus",
        "selected_count": len(selected),
        "available_document_samples": len(samples),
        "size_matched_samples": len(size_matched),
        "target_reference_height_px": int(target_height),
        "model_reference_height_px": model_height,
        "shape_similarity_min": round(float(min(quality[index] for index in selected)), 4),
        "shape_similarity_median": round(float(np.median([quality[index] for index in selected])), 4),
        "selected_glyphs": [
            {"bbox_xywh": [size_matched[index]["x"], size_matched[index]["y"],
                            size_matched[index]["w"], size_matched[index]["h"]],
             "area": int(size_matched[index]["area"]),
             "consistency": round(float(quality[index]), 4)}
            for index in selected
        ],
        "pairwise_shape_iou": np.round(similarities, 4).tolist(),
        "source_glyph_pixels_copied": 0,
        "source_glyphs_modified": 0,
    }
    return model, model_height, report


def _resolve_captured_glyph_observations(labels, stats, observations, excluded_ids):
    height, width = labels.shape[:2]
    resolved = []
    used_labels = set()
    for item in observations:
        character = str(item.get("text", ""))
        if len(character) != 1 or not character.isascii() or not character.isalnum():
            continue
        try:
            item_id = int(item.get("id", -1))
            label = int(item.get("pixel_label", 0))
            x, y, w, h = (int(item[k]) for k in ("x", "y", "w", "h"))
        except (KeyError, TypeError, ValueError):
            continue
        if item_id in excluded_ids or label <= 0 or label >= len(stats) or label in used_labels:
            continue
        sx, sy, sw, sh, area = map(int, stats[label])
        if (x, y, w, h) != (sx, sy, sw, sh):
            raise RuntimeError(
                f"FONT_CAPTURE_GLYPH_BOUNDS_MISMATCH: id={item_id}; "
                f"observation={(x, y, w, h)}; captured={(sx, sy, sw, sh)}"
            )
        if area < 5 or w < 2 or h < 5 or x < 0 or y < 0 or x + w > width or y + h > height:
            continue
        mask = (labels[y:y + h, x:x + w] == label).astype(np.uint8)
        tight = _tight_binary(mask)
        if tight is None:
            continue
        used_labels.add(label)
        resolved.append({
            "id": item_id,
            "text": character,
            "x": x,
            "y": y,
            "w": w,
            "h": h,
            "area": area,
            "mask": tight,
            "label": label,
            "pixel_label": label,
        })
    return resolved


def build_digit_model_from_bytes(
    encoded_image: bytes,
    font_library_bytes: bytes,
    observations_json: str,
    target_character: str,
    excluded_ids_json: str,
    target_x: float,
    target_y: float,
    precomputed_labels_bytes=None,
    precomputed_stats_bytes=None,
    precomputed_centers_bytes=None,
    precomputed_component_rows=None,
    target_component_label=None,
    captured_scan_key=None,
):
    """Build an ephemeral model using the same captured glyph scan as painting."""
    target_character = str(target_character)
    if target_character not in DIGITS:
        raise RuntimeError(f"FONT_FALLBACK_DIGIT_UNSUPPORTED: {target_character!r}")
    observations = json.loads(str(observations_json))
    excluded_ids = {int(value) for value in json.loads(str(excluded_ids_json))}

    label_payload = bytes(precomputed_labels_bytes or b"")
    stats_payload = bytes(precomputed_stats_bytes or b"")
    center_payload = bytes(precomputed_centers_bytes or b"")
    rows = int(precomputed_component_rows or 0)
    captured_scan = (
        _MIN_FONT_FALLBACK_SCANS.get(int(captured_scan_key))
        if captured_scan_key is not None else None
    )
    has_precomputed_scan = captured_scan is not None or bool(
        label_payload or stats_payload or center_payload or rows
    )
    if has_precomputed_scan and (
        target_component_label is None
    ):
        raise RuntimeError("FONT_FALLBACK_PRECOMPUTED_SCAN_INCOMPLETE")

    if captured_scan is not None:
        labels = captured_scan["labels"]
        binary = captured_scan["binary"]
        stats = captured_scan["stats"]
        centers = captured_scan["centers"]
        image_width = int(captured_scan["image_width"])
        image_height = int(captured_scan["image_height"])
        rows = int(captured_scan["component_rows"])
    elif has_precomputed_scan:
        if not (label_payload and stats_payload and center_payload and rows >= 2):
            raise RuntimeError("FONT_FALLBACK_PRECOMPUTED_SCAN_INCOMPLETE")
        target_metadata = next(
            (
                item for item in observations
                if int(item.get("pixel_label", -1)) == int(target_component_label)
            ),
            None,
        )
        if target_metadata is None:
            raise RuntimeError(
                f"FONT_FALLBACK_TARGET_LABEL_NOT_IN_CAPTURE: label={target_component_label}"
            )
        image_width = int(target_metadata.get("image_width", 0))
        image_height = int(target_metadata.get("image_height", 0))
        if image_width <= 0 or image_height <= 0:
            raise RuntimeError("FONT_FALLBACK_CAPTURE_IMAGE_SIZE_MISSING")
        labels_flat = np.frombuffer(label_payload, dtype="<i4")
        if labels_flat.size != image_width * image_height:
            raise RuntimeError(
                f"FONT_FALLBACK_LABEL_SIZE_MISMATCH expected={image_width * image_height} actual={labels_flat.size}"
            )
        labels = labels_flat.reshape((image_height, image_width))
        stats = np.frombuffer(stats_payload, dtype="<i4")
        if stats.size != rows * 5:
            raise RuntimeError(f"FONT_FALLBACK_STATS_SIZE_MISMATCH rows={rows} values={stats.size}")
        stats = stats.reshape((rows, 5))
        centers = np.frombuffer(center_payload, dtype="<f4")
        if centers.size != rows * 2:
            raise RuntimeError(f"FONT_FALLBACK_CENTERS_SIZE_MISMATCH rows={rows} values={centers.size}")
        centers = centers.reshape((rows, 2))

    if has_precomputed_scan:
        target_observation = next(
            (
                item for item in observations
                if int(item.get("pixel_label", -1)) == int(target_component_label)
            ),
            None,
        )
        if target_observation is None:
            raise RuntimeError(
                f"FONT_FALLBACK_TARGET_LABEL_NOT_IN_CAPTURE: label={target_component_label}"
            )
        target_x0 = int(target_observation["x"])
        target_y0 = int(target_observation["y"])
        target_width = int(target_observation["w"])
        target_height = int(target_observation["h"])
        target_label = int(target_component_label)
        if target_label <= 0 or target_label >= rows:
            raise RuntimeError(
                f"FONT_FALLBACK_TARGET_LABEL_OUT_OF_RANGE label={target_label}; rows={rows}"
            )
        target_box = tuple(map(int, stats[target_label]))
        if target_box[:4] != (target_x0, target_y0, target_width, target_height):
            raise RuntimeError(
                f"FONT_FALLBACK_TARGET_BOUNDS_MISMATCH label={target_label}; stats={target_box}"
            )
        target_pixels = np.argwhere(labels[
            target_y0:target_y0 + target_height,
            target_x0:target_x0 + target_width,
        ] == target_label)
        if len(target_pixels) != target_box[4] or len(target_pixels) == 0:
            raise RuntimeError(
                f"FONT_FALLBACK_TARGET_PIXEL_COUNT_MISMATCH label={target_label}; "
                f"stats={target_box[4]}; actual={len(target_pixels)}"
            )
        # The final captured component ID is authoritative. target_x/target_y
        # can be the canonical row anchor for a shared model cache key and may
        # intentionally be several glyph-widths from this particular target.
        target_height = int(target_box[3])
        observation_cache_key = (
            str(observations_json),
            tuple(sorted(excluded_ids)),
        )
        resolved_cache = captured_scan.get("resolved_observation_cache")
        if resolved_cache is None:
            resolved_cache = {}
            captured_scan["resolved_observation_cache"] = resolved_cache
        resolved = resolved_cache.get(observation_cache_key)
        if resolved is None:
            resolved = _resolve_captured_glyph_observations(
                labels, stats, observations, excluded_ids
            )
            resolved_cache[observation_cache_key] = resolved
        scan_method = "reused_final_capture_glyph_labels"
    else:
        source = cv2.imdecode(np.frombuffer(bytes(encoded_image), dtype=np.uint8), cv2.IMREAD_COLOR)
        if source is None:
            raise RuntimeError("FONT_FALLBACK_INPUT_DECODE_FAILED")
        gray = cv2.cvtColor(source, cv2.COLOR_BGR2GRAY)
        binary = cv2.adaptiveThreshold(
            gray, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C,
            cv2.THRESH_BINARY_INV, BLOCK_SIZE, THRESHOLD_C,
        )
        _, target_match = _find_component(binary, (float(target_x), float(target_y)))
        _, target_label, target_box, _ = target_match
        target_x0, target_y0, target_width, target_height = map(int, target_box[:4])
        resolved, _, _, _ = _resolve_observation_components(binary, observations, excluded_ids)
        labels = None
        scan_method = "font_fallback_internal_scan"
    # Font matching uses the selected digit's visual line, not unrelated rows.
    # Lowercase letters share its baseline even though their glyph boxes are shorter.
    target_baseline = float(target_y0 + target_height)
    target_center_x = float(target_x0 + target_width * 0.5)
    same_row_tolerance = max(4.0, target_height * 0.22)
    horizontal_limit = max(120.0, target_height * 12.0)
    same_row = [
        entry for entry in resolved
        if abs(float(entry["y"] + entry["h"]) - target_baseline) <= same_row_tolerance
        and abs(float(entry["x"] + entry["w"] * 0.5) - target_center_x) <= horizontal_limit
    ]
    same_row_types = {entry["text"] for entry in same_row if entry["text"] != target_character}
    if len(same_row) >= 6 and len(same_row_types) >= 3:
        font_observations = same_row
        font_fit_scope = "same_visual_row"
    else:
        nearby_style = [
            entry for entry in resolved
            if abs(float(entry["y"] + entry["h"]) - target_baseline) <= 35.0
            and abs(int(entry["h"]) - target_height) <= max(2, int(round(target_height * 0.20)))
            and abs(float(entry["x"] + entry["w"] * 0.5) - target_center_x) <= horizontal_limit
        ]
        nearby_types = {entry["text"] for entry in nearby_style if entry["text"] != target_character}
        if len(nearby_style) >= 6 and len(nearby_types) >= 3:
            font_observations = nearby_style
            font_fit_scope = "adjacent_same_size_rows"
        else:
            font_observations = resolved
            font_fit_scope = "whole_image_last_resort"

    # Source 7 pixels/contours are not used to synthesize a missing 1.
    # The target character is also excluded inside extract_observed_glyphs().
    if target_character == "1":
        font_observations = [entry for entry in font_observations if entry["text"] != "7"]

    document_samples = [entry for entry in resolved if entry["text"] == target_character]
    document_model = _build_document_digit_model(document_samples, target_height)
    if document_model is not None:
        model, model_height, report = document_model
        report["target_character"] = target_character
        report["segmentation_source"] = scan_method
        return {
            "model_sdf": model,
            "model_height_px": model_height,
            "model_report_json": json.dumps(report, ensure_ascii=False),
            "model_source": "document_digit_sdf_consensus",
        }

    if not font_library_bytes:
        raise RuntimeError(
            f"FONT_FALLBACK_NO_DOCUMENT_SAMPLES_AND_NO_FONT_LIBRARY: digit={target_character}; "
            f"samples={len(document_samples)}"
        )
    try:
        model, font_report = font_runtime.build_font_library_model(
            bytes(font_library_bytes),
            binary,
            font_observations,
            top_count=font_runtime.TOP_FONTS,
            target_class="alnum",
            target_character=target_character,
            labels=labels,
        )
        font_report["font_fit_sample_scope"] = font_fit_scope + "_ascii_alphanumeric_excluding_target_character"
    except RuntimeError as failure:
        if not str(failure).startswith("FONT_FIT_INSUFFICIENT_PEER_SAMPLES"):
            raise
        model, font_report = font_runtime.build_font_library_model(
            bytes(font_library_bytes),
            binary,
            font_observations,
            top_count=font_runtime.TOP_FONTS,
            target_class="digit",
            target_character=target_character,
            labels=labels,
        )
        font_report["font_fit_sample_scope"] = "digit_only_fallback_insufficient_alphanumeric_peers"
    font_report["source_target_glyph_pixels_used_for_model"] = False
    best_score = max(
        (float(item["train_iou"]) for item in font_report.get("candidate_scores", [])),
        default=0.0,
    )
    if best_score < MIN_FONT_FIT_SCORE:
        raise RuntimeError(
            f"FONT_LIBRARY_MATCH_CONFIDENCE_LOW: digit={target_character}; score={best_score:.4f}; "
            f"minimum={MIN_FONT_FIT_SCORE:.4f}"
        )
    font_report["best_font_fit_iou"] = best_score
    font_report["fallback_reason"] = "insufficient_same_document_digit_samples"
    font_report["segmentation_source"] = scan_method
    return {
        "model_sdf": model,
        "model_height_px": float(font_report.get("model_reference_height_px", font_runtime.MODEL_HEIGHT)),
        "model_report_json": json.dumps(font_report, ensure_ascii=False),
        "model_source": "font_library_fitted_sdf",
    }