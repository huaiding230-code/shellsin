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
        if len(character) != 1 or character not in DIGITS:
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


def build_digit_model_from_bytes(
    encoded_image: bytes,
    font_library_bytes: bytes,
    observations_json: str,
    target_character: str,
    excluded_ids_json: str,
    target_x: float,
    target_y: float,
):
    """Build one ephemeral model for a missing same-row donor digit."""
    target_character = str(target_character)
    if target_character not in DIGITS:
        raise RuntimeError(f"FONT_FALLBACK_DIGIT_UNSUPPORTED: {target_character!r}")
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
    target_height = int(target_box[3])
    observations = json.loads(str(observations_json))
    excluded_ids = {int(value) for value in json.loads(str(excluded_ids_json))}
    resolved, _, _, _ = _resolve_observation_components(binary, observations, excluded_ids)
    document_samples = [entry for entry in resolved if entry["text"] == target_character]

    document_model = _build_document_digit_model(document_samples, target_height)
    if document_model is not None:
        model, model_height, report = document_model
        report["target_character"] = target_character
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
    model, font_report = font_runtime.build_font_library_model(
        bytes(font_library_bytes),
        binary,
        resolved,
        top_count=font_runtime.TOP_FONTS,
        target_class="digit",
        target_character=target_character,
    )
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
    return {
        "model_sdf": model,
        "model_height_px": float(font_runtime.MODEL_HEIGHT),
        "model_report_json": json.dumps(font_report, ensure_ascii=False),
        "model_source": "font_library_fitted_sdf",
    }
