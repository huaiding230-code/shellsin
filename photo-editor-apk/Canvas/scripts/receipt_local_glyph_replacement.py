#!/usr/bin/env python3
"""Pixel-grounded same-row digit replacement reference for receipt photos.

The OCR anchor locates a candidate connected component only. All foreground
pixels, glyph dimensions, color, edge coverage, and geometry come from the
original image. No font rendering and no glyph resizing are performed.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path

import cv2
import numpy as np


def find_component_from_components(
    labels: np.ndarray,
    stats: np.ndarray,
    centers: np.ndarray,
    anchor: tuple[float, float],
    radius: float = 8.0,
):
    """Resolve an anchor using an already computed full-image component scan."""
    ax, ay = map(float, anchor)
    candidates = []
    for label in range(1, len(stats)):
        x, y, width, height, area = map(int, stats[label])
        if area < 3 or width < 2 or height < 3:
            continue
        cx, cy = map(float, centers[label])
        distance = float(np.hypot(cx - ax, cy - ay))
        if distance <= radius:
            candidates.append((distance, label, (x, y, width, height, area), (cx, cy)))
    candidates.sort(key=lambda item: (item[0], item[1]))
    if not candidates:
        raise RuntimeError(f"ANCHOR_COMPONENT_NOT_FOUND anchor={anchor} radius={radius}")
    if len(candidates) > 1 and candidates[1][0] - candidates[0][0] < 0.25:
        raise RuntimeError(f"ANCHOR_COMPONENT_AMBIGUOUS anchor={anchor}: {candidates[:2]}")
    return labels, candidates[0]


def find_component(mask: np.ndarray, anchor: tuple[float, float], radius: float = 8.0):
    """Compatibility wrapper; batch code uses find_component_from_components."""
    _, labels, stats, centers = cv2.connectedComponentsWithStats(mask, 8)
    return find_component_from_components(labels, stats, centers, anchor, radius)


def find_component_by_label(
    labels: np.ndarray,
    stats: np.ndarray,
    centers: np.ndarray,
    component_label: int,
    anchor: tuple[float, float],
    radius: float = 8.0,
):
    """Resolve a known final pixel-glyph ID from the archive capture scan."""
    component_label = int(component_label)
    if component_label <= 0 or component_label >= len(stats):
        raise RuntimeError(
            f"PRECOMPUTED_GLYPH_LABEL_OUT_OF_RANGE: label={component_label}; rows={len(stats)}"
        )
    x, y, width, height, area = map(int, stats[component_label])
    if area < 3 or width < 2 or height < 3:
        raise RuntimeError(
            f"PRECOMPUTED_GLYPH_STATS_INVALID: label={component_label}; box={(x, y, width, height, area)}"
        )
    cx, cy = map(float, centers[component_label])
    if not np.isfinite(cx) or not np.isfinite(cy):
        raise RuntimeError(f"PRECOMPUTED_GLYPH_CENTROID_INVALID: label={component_label}")
    region = labels[y:y + height, x:x + width]
    ys, xs = np.nonzero(region == component_label)
    if len(xs) != area:
        raise RuntimeError(
            f"PRECOMPUTED_GLYPH_PIXEL_COUNT_MISMATCH: label={component_label}; stats={area}; actual={len(xs)}"
        )
    ax, ay = map(float, anchor)
    dx = xs.astype(np.float32) + float(x) + 0.5 - ax
    dy = ys.astype(np.float32) + float(y) + 0.5 - ay
    distances = np.hypot(dx, dy)
    distance = float(distances.min())
    # A captured component label is already resolved by the independent
    # pixel-only scanner. The anchor is diagnostic only, never a veto.
    return labels, (distance, component_label, (x, y, width, height, area), (cx, cy))

def exact_color_medoid(pixels: np.ndarray) -> tuple[tuple[int, int, int], int]:
    """Return a real BGR color from the crop, never an averaged RGB color."""
    if pixels.size == 0:
        raise RuntimeError("EMPTY_GLYPH_COLOR_PIXELS")
    luminance = cv2.cvtColor(pixels.reshape(-1, 1, 3), cv2.COLOR_BGR2GRAY).ravel()
    darkest = pixels[luminance <= np.percentile(luminance, 30)]
    colors, counts = np.unique(darkest.reshape(-1, 3), axis=0, return_counts=True)
    delta = colors[:, None, :].astype(np.int32) - colors[None, :, :].astype(np.int32)
    squared_distance = np.sum(delta * delta, axis=2)
    medoid = int(np.argmin(squared_distance @ counts.astype(np.int64)))
    return tuple(map(int, colors[medoid])), int(len(darkest))


def choose_same_row_color(
    source: np.ndarray,
    labels: np.ndarray,
    stats: np.ndarray,
    target_label: int,
    target_box: tuple[int, int, int, int, int],
):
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
        if not (tx - 12 * th <= x < tx + 12 * th):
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
        return color, {"glyphs": 0, "method": "target_exact_source_color", "votes": votes}

    colors = np.asarray([entry[0] for entry in glyph_colors], dtype=np.int32)
    evidence = np.asarray([entry[1] for entry in glyph_colors], dtype=np.int64)
    delta = colors[:, None, :] - colors[None, :, :]
    squared_distance = np.sum(delta * delta, axis=2)
    clusters = [np.flatnonzero(squared_distance[index] <= 14 * 14).tolist()
                for index in range(len(glyph_colors))]
    winning = max(clusters, key=lambda members: (len(members), int(evidence[members].sum())))
    required = len(glyph_colors) // 2 + 1
    if len(winning) >= required:
        selected = min(winning, key=lambda index: int(squared_distance[index, winning].sum()))
        method = "same_row_majority_cluster_actual_color_medoid"
        votes = len(winning)
        color = tuple(map(int, colors[selected]))
    else:
        x, y, width, height, _ = target_box
        local_mask = labels[y:y + height, x:x + width] == target_label
        color, votes = exact_color_medoid(source[y:y + height, x:x + width][local_mask])
        method = "target_exact_source_color_fallback"
    return color, {
        "glyphs": len(glyph_colors),
        "cluster_votes": len(winning),
        "required_majority": required,
        "method": method,
        "chosen_bgr": list(color),
        "all_candidates_are_source_colors": True,
    }


def choose_batch_row_colors_from_bytes(
    encoded_image: bytes,
    target_anchors_json: str,
    block_size: int = 25,
    threshold_c: int = 11,
    anchor_radius: float = 8.0,
):
    """Choose one original-source ink color per selected visual row.

    All selected targets on the same baseline/size cluster share the same
    exact source-pixel color. This prevents independent per-target votes from
    changing the winning color within one batch row.
    """
    encoded = np.frombuffer(bytes(encoded_image), dtype=np.uint8)
    source = cv2.imdecode(encoded, cv2.IMREAD_COLOR)
    if source is None:
        raise RuntimeError("BATCH_ROW_COLOR_INPUT_DECODE_FAILED")
    gray = cv2.cvtColor(source, cv2.COLOR_BGR2GRAY)
    binary = cv2.adaptiveThreshold(
        gray, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C,
        cv2.THRESH_BINARY_INV, int(block_size), int(threshold_c),
    )
    _, labels, stats, _ = cv2.connectedComponentsWithStats(binary, 8)
    anchors = json.loads(str(target_anchors_json))
    if not anchors:
        raise RuntimeError("BATCH_ROW_COLOR_TARGETS_EMPTY")
    targets = []
    for index, item in enumerate(anchors):
        try:
            x, y = float(item["x"]), float(item["y"])
        except (KeyError, TypeError, ValueError):
            raise RuntimeError(f"BATCH_ROW_COLOR_INVALID_ANCHOR index={index}")
        _, match = find_component(binary, (x, y), float(anchor_radius))
        _, label, box, _ = match
        bx, by, bw, bh, _ = box
        targets.append({
            "index": index,
            "label": int(label),
            "box": tuple(map(int, box)),
            "baseline": float(by + bh),
            "height": int(bh),
            "center_x": float(bx + bw / 2.0),
        })

    target_labels = [item["label"] for item in targets]
    if len(set(target_labels)) != len(target_labels):
        raise RuntimeError(
            "BATCH_TARGETS_RESOLVE_TO_DUPLICATE_SOURCE_GLYPHS: " +
            json.dumps(target_labels)
        )

    ordered = sorted(targets, key=lambda item: (item["baseline"], item["height"], item["center_x"]))
    groups = []
    for target in ordered:
        chosen_group = None
        for group in groups:
            baseline = float(np.median([item["baseline"] for item in group]))
            height = float(np.median([item["height"] for item in group]))
            if abs(target["baseline"] - baseline) <= 3.0 and abs(target["height"] - height) <= 2.0:
                chosen_group = group
                break
        if chosen_group is None:
            groups.append([target])
        else:
            chosen_group.append(target)

    results = [None] * len(targets)
    for group_index, group in enumerate(groups):
        representative_x = float(np.median([item["center_x"] for item in group]))
        representative = min(group, key=lambda item: abs(item["center_x"] - representative_x))
        color, vote_report = choose_same_row_color(
            source, labels, stats, representative["label"], representative["box"]
        )
        report = dict(vote_report)
        report.update({
            "batch_shared": True,
            "batch_row_group": group_index,
            "batch_target_count": len(group),
            "representative_target_bbox_xywh": list(representative["box"][:4]),
            "chosen_bgr": list(map(int, color)),
            "all_candidates_are_source_colors": True,
        })
        for target in group:
            results[target["index"]] = {
                "color_bgr": list(map(int, color)),
                "report": report,
            }
    if any(item is None for item in results):
        raise RuntimeError("BATCH_ROW_COLOR_ASSIGNMENT_INCOMPLETE")
    return json.dumps(results, ensure_ascii=False)


def recover_source_alpha(
    source: np.ndarray,
    labels: np.ndarray,
    label: int,
    box: tuple[int, int, int, int, int],
    inpaint_radius: float,
):
    image_height, image_width = source.shape[:2]
    x, y, width, height, _ = box
    left, top = max(0, x - 1), max(0, y - 1)
    right, bottom = min(image_width, x + width + 1), min(image_height, y + height + 1)
    crop = source[top:bottom, left:right].copy()
    core = (labels[top:bottom, left:right] == label).astype(np.uint8) * 255
    support = cv2.dilate(core, np.ones((3, 3), np.uint8), iterations=1)
    background = cv2.inpaint(crop, support, inpaint_radius, cv2.INPAINT_TELEA)

    ink = crop[core > 0]
    luminance = cv2.cvtColor(ink.reshape(-1, 1, 3), cv2.COLOR_BGR2GRAY).ravel()
    darkest = ink[luminance <= np.percentile(luminance, 25)]
    if not len(darkest):
        raise RuntimeError("SOURCE_GLYPH_FOREGROUND_EMPTY")
    foreground = np.median(darkest.astype(np.float32), axis=0)

    # I = alpha*F + (1-alpha)*B. The projection estimates alpha from real
    # source pixels and the locally inpainted background; it does not invent
    # new glyph geometry or RGB output colors.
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
    return alpha_u8, {
        "source_bbox_xywh": [x, y, width, height],
        "core_pixels": int(np.count_nonzero(core)),
        "support_pixels": int(np.count_nonzero(support)),
        "nonzero_alpha_pixels": int(np.count_nonzero(alpha_u8)),
        "foreground_estimate_bgr_for_alpha_only": np.rint(foreground).astype(int).tolist(),
        "crop_xyxy": [left, top, right, bottom],
    }



def build_row_edge_profile(
    source: np.ndarray,
    labels: np.ndarray,
    stats: np.ndarray,
    target_label: int,
    target_box: tuple[int, int, int, int, int],
    row_color: tuple[int, int, int],
    inpaint_radius: float,
):
    """Measure a same-row antialias coverage curve from untouched original glyph pixels."""
    tx, ty, tw, th, _ = target_box
    references = []
    for label in range(1, len(stats)):
        if label == target_label:
            continue
        x, y, width, height, area = map(int, stats[label])
        if area < 15 or min(width, height) < 3 or max(width, height) < 8:
            continue
        if abs(y - ty) > 2 or abs(height - th) > 2:
            continue
        if not (tx - 12 * th <= x < tx + 12 * th):
            continue
        component = labels[y:y + height, x:x + width] == label
        if np.any(component):
            references.append((label, (x, y, width, height, area)))

    if len(references) < 3:
        raise RuntimeError(
            f"ROW_EDGE_PROFILE_INSUFFICIENT_GLYPHS count={len(references)} "
            f"target={target_box}"
        )

    foreground = np.asarray(row_color, dtype=np.float32).reshape(1, 1, 3)
    samples: dict[int, list[float]] = {index: [] for index in range(-6, 6)}
    stroke_widths = []
    reference_reports = []
    image_height, image_width = source.shape[:2]

    for label, (x, y, width, height, area) in references:
        pad = 5
        left, top = max(0, x - pad), max(0, y - pad)
        right, bottom = min(image_width, x + width + pad), min(image_height, y + height + pad)
        crop = source[top:bottom, left:right].copy()
        local_mask = np.zeros(crop.shape[:2], dtype=np.uint8)
        local_mask[y - top:y - top + height, x - left:x - left + width] = (
            labels[y:y + height, x:x + width] == label
        ).astype(np.uint8) * 255
        support = cv2.dilate(
            local_mask,
            cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (5, 5)),
            iterations=1,
        )
        background = cv2.inpaint(
            crop, support, max(1.0, inpaint_radius * 2.0), cv2.INPAINT_TELEA
        )

        bg = background.astype(np.float32)
        observed = crop.astype(np.float32)
        color_vector = bg - foreground
        denominator = np.sum(color_vector * color_vector, axis=2)
        numerator = np.sum((bg - observed) * color_vector, axis=2)
        alpha = np.zeros(local_mask.shape, dtype=np.float32)
        valid = (denominator > 25) & (support > 0)
        alpha[valid] = np.clip(numerator[valid] / denominator[valid], 0.0, 1.0)

        solid = (alpha >= 0.50).astype(np.uint8)
        if int(np.count_nonzero(solid)) < 8:
            continue
        inside = cv2.distanceTransform(solid, cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
        outside = cv2.distanceTransform(1 - solid, cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
        signed_distance = np.where(solid > 0, inside - 0.5, -outside + 0.5)

        for py in range(alpha.shape[0]):
            for px in range(alpha.shape[1]):
                distance_bin = int(np.rint(float(signed_distance[py, px]) * 2.0))
                if distance_bin in samples:
                    samples[distance_bin].append(float(alpha[py, px]))

        component = (labels[y:y + height, x:x + width] == label).astype(np.uint8)
        perimeter = int(
            cv2.morphologyEx(
                component, cv2.MORPH_GRADIENT, np.ones((3, 3), dtype=np.uint8)
            ).sum()
        )
        stroke_width = 2.0 * float(component.sum()) / max(perimeter, 1)
        stroke_widths.append(stroke_width)
        reference_reports.append({
            "bbox_xywh": [x, y, width, height],
            "threshold_ink_pixels": int(component.sum()),
            "stroke_width_estimate_px": round(stroke_width, 3),
            "measured_alpha_sum": round(float(alpha.sum()), 2),
        })

    known = {
        distance_bin: float(np.median(values))
        for distance_bin, values in samples.items()
        if len(values) >= 8
    }
    if len(known) < 4 or not stroke_widths:
        raise RuntimeError(
            "ROW_EDGE_PROFILE_UNSTABLE: " +
            json.dumps({str(k / 2): len(v) for k, v in samples.items()}, ensure_ascii=False)
        )

    # Interpolate only missing half-pixel bins; measured bins remain untouched.
    profile = dict(known)
    known_bins = sorted(known)
    for distance_bin in samples:
        if distance_bin in profile:
            continue
        left_bins = [value for value in known_bins if value < distance_bin]
        right_bins = [value for value in known_bins if value > distance_bin]
        left = left_bins[-1] if left_bins else None
        right = right_bins[0] if right_bins else None
        if left is None and right is None:
            profile[distance_bin] = 0.0
        elif left is None:
            profile[distance_bin] = profile[right]
        elif right is None:
            profile[distance_bin] = profile[left]
        else:
            ratio = (distance_bin - left) / float(right - left)
            profile[distance_bin] = (
                profile[left] * (1.0 - ratio) + profile[right] * ratio
            )

    ordered_profile = {key: profile[key] for key in sorted(profile)}
    median_stroke_width = float(np.median(np.asarray(stroke_widths, dtype=np.float32)))
    if not 0.8 <= median_stroke_width <= 3.0:
        raise RuntimeError(
            f"ROW_STROKE_WIDTH_OUT_OF_RANGE: {median_stroke_width:.3f}px"
        )
    return ordered_profile, median_stroke_width, {
        "reference_glyph_count": len(reference_reports),
        "reference_glyphs": reference_reports,
        "edge_profile_half_pixel": {
            str(key / 2.0): round(value, 3)
            for key, value in ordered_profile.items()
        },
        "edge_profile_sample_counts": {
            str(key / 2.0): len(samples[key])
            for key in sorted(samples)
        },
        "median_stroke_width_px": round(median_stroke_width, 3),
        "foreground_color_bgr": list(map(int, row_color)),
        "foreground_color_is_exact_source_color": True,
    }


def sample_edge_profile(profile: dict[int, float], signed_distance_px: float) -> float:
    """Interpolate the measured same-row coverage curve in half-pixel steps."""
    bins = sorted(profile)
    position = signed_distance_px * 2.0 - bins[0]
    if position < 0:
        return 0.0
    if position >= len(bins) - 1:
        return 1.0 if signed_distance_px >= 0 else 0.0
    lower = int(np.floor(position))
    fraction = position - lower
    return (
        profile[bins[lower]] * (1.0 - fraction) +
        profile[bins[lower + 1]] * fraction
    )


def redraw_missing_seven(
    source: np.ndarray,
    all_labels: np.ndarray,
    all_stats: np.ndarray,
    target_label: int,
    target_box: tuple[int, int, int, int, int],
    target_match,
    block_size: int,
    threshold_c: int,
    inpaint_radius: float,
):
    """Redraw a missing 7 from vector geometry and same-row print statistics.

    No source 7 pixels are copied or resized. Existing 7 glyphs, when present,
    are only useful as shape/topology references; target-size geometry is drawn
    afresh on a 16x canvas.
    """
    tx, ty, tw, th, target_area = target_box
    row_color, color_report = choose_same_row_color(
        source, all_labels, all_stats, target_label, target_box
    )
    profile, stroke_width, style_report = build_row_edge_profile(
        source=source,
        labels=all_labels,
        stats=all_stats,
        target_label=target_label,
        target_box=target_box,
        row_color=row_color,
        inpaint_radius=inpaint_radius,
    )

    # The 7 is constructed as two independent vector strokes at the target's
    # native pixel geometry: top bar and descending diagonal. No glyph bitmap
    # is resized, and the line width comes from original same-row components.
    supersample = 16
    high_width, high_height = tw * supersample, th * supersample
    high_mask = np.zeros((high_height, high_width), dtype=np.uint8)
    start = (round(0.55 * supersample), round(0.45 * supersample))
    corner = (round((tw - 0.55) * supersample), round(0.45 * supersample))
    finish = (
        round((tw * 0.40) * supersample),
        round((th - 0.45) * supersample),
    )
    stroke_pixels = max(1, round(stroke_width * supersample))
    cv2.line(high_mask, start, corner, 255, stroke_pixels, cv2.LINE_8)
    cv2.line(high_mask, corner, finish, 255, stroke_pixels, cv2.LINE_8)
    cap_radius = max(1, stroke_pixels // 2)
    for point in (start, corner, finish):
        cv2.circle(high_mask, point, cap_radius, 255, -1, cv2.LINE_8)

    solid_shape = (high_mask >= 128).astype(np.uint8)
    inside = cv2.distanceTransform(
        solid_shape, cv2.DIST_L2, cv2.DIST_MASK_PRECISE
    )
    outside = cv2.distanceTransform(
        1 - solid_shape, cv2.DIST_L2, cv2.DIST_MASK_PRECISE
    )
    output_alpha = np.zeros((th, tw), dtype=np.float32)
    for py in range(th):
        sample_y = py * supersample + supersample // 2
        for px in range(tw):
            sample_x = px * supersample + supersample // 2
            if solid_shape[sample_y, sample_x]:
                signed_distance = (inside[sample_y, sample_x] - 0.5) / supersample
            else:
                signed_distance = (-outside[sample_y, sample_x] + 0.5) / supersample
            output_alpha[py, px] = sample_edge_profile(profile, float(signed_distance))

    image_height, image_width = source.shape[:2]
    target_core = (
        all_labels[ty:ty + th, tx:tx + tw] == target_label
    ).astype(np.uint8) * 255
    target_support = cv2.dilate(
        target_core, np.ones((3, 3), dtype=np.uint8), iterations=1
    )
    repair_mask = np.zeros((image_height, image_width), dtype=np.uint8)
    repair_mask[ty:ty + th, tx:tx + tw] = target_support
    repaired = cv2.inpaint(
        source, repair_mask, inpaint_radius, cv2.INPAINT_TELEA
    )

    output = repaired.copy()
    destination = output[ty:ty + th, tx:tx + tw].astype(np.float32)
    foreground = np.asarray(row_color, dtype=np.float32).reshape(1, 1, 3)
    composite = (
        output_alpha[:, :, None] * foreground +
        (1.0 - output_alpha[:, :, None]) * destination
    )
    output[ty:ty + th, tx:tx + tw] = np.rint(composite).clip(0, 255).astype(np.uint8)

    changed = np.any(output != source, axis=2)
    allowed = repair_mask > 0
    allowed[ty:ty + th, tx:tx + tw] |= output_alpha > 0
    outside_allowed = int(np.count_nonzero(changed & ~allowed))
    target_changed = int(np.count_nonzero(
        changed[ty:ty + th, tx:tx + tw]
    ))
    if outside_allowed != 0 or target_changed == 0:
        raise RuntimeError(
            "VECTOR_REDRAW_PIXEL_AUDIT_FAILED: " +
            json.dumps({
                "outside_allowed_mask_pixels": outside_allowed,
                "target_changed_pixels": target_changed,
            })
        )

    report = {
        "image_size": [image_width, image_height],
        "segmentation": {
            "method": "adaptive_gaussian_inverse",
            "block_size": block_size,
            "C": threshold_c,
            "connectivity": 8,
            "connected_components": int(len(all_stats) - 1),
        },
        "target": {
            "anchor_distance_px": float(target_match[0]),
            "bbox_xywh": [tx, ty, tw, th],
            "ink_pixels": int(target_area),
        },
        "replacement": {
            "character": "7",
            "render_method": "row_calibrated_vector_redraw",
            "native_donor_used": False,
            "source_glyph_pixels_copied": 0,
            "bitmap_scaling_used": False,
            "supersample_factor": supersample,
            "stroke_width_px": round(stroke_width, 3),
            "new_alpha_sum": round(float(output_alpha.sum()), 3),
            "new_solid_pixel_count": int(np.count_nonzero(output_alpha >= 0.5)),
            "new_alpha_quantiles": np.quantile(
                output_alpha, [0.1, 0.25, 0.5, 0.75, 0.9]
            ).round(3).tolist(),
            "row_style": style_report,
        },
        "target_background_repair": {
            "method": "Telea",
            "radius_px": inpaint_radius,
            "target_mask_pixels": int(np.count_nonzero(target_support)),
            "patch_xyxy": [tx, ty, tx + tw, ty + th],
        },
        "row_color_vote": color_report,
        "final_pixel_audit": {
            "changed_pixels": int(np.count_nonzero(changed)),
            "target_region_changed_pixels": target_changed,
            "outside_allowed_mask_pixels": outside_allowed,
            "native_donor_source_changed_pixels": 0,
            "pass": outside_allowed == 0 and target_changed > 0,
            "visual_review_required": True,
        },
    }
    return output, report

def replace_one(
    source: np.ndarray,
    target_anchor: tuple[float, float],
    donor_anchor: tuple[float, float] | None = None,
    block_size: int = 25,
    threshold_c: int = 11,
    anchor_radius: float = 8.0,
    inpaint_radius: float = 2.0,
    allow_cross_row_donor: bool = False,
    replacement_text: str = "",
    force_redraw: bool = False,
    font_model_data: dict | None = None,
    row_color_override: tuple[int, int, int] | None = None,
    scan_context: dict | None = None,
    prepared_background: np.ndarray | None = None,
    prepared_repair_mask: np.ndarray | None = None,
    donor_alpha_cache: dict | None = None,
    prepared_row_style: dict | None = None,
    prepared_repair_pixel_count: int | None = None,
    vector_path_fallback: bool = False,
    target_component_label_override: int | None = None,
    donor_component_label_override: int | None = None,
    row_color_override_verified: bool = False,
):
    if block_size < 3 or block_size % 2 == 0:
        raise ValueError("ADAPTIVE_THRESHOLD_BLOCK_SIZE_MUST_BE_ODD_AND_GE_3")
    height, width = source.shape[:2]
    if scan_context is None:
        gray = cv2.cvtColor(source, cv2.COLOR_BGR2GRAY)
        binary = cv2.adaptiveThreshold(
            gray, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C,
            cv2.THRESH_BINARY_INV, block_size, threshold_c,
        )
        _, all_labels, all_stats, all_centers = cv2.connectedComponentsWithStats(binary, 8)
        scan_context = {
            "binary": binary,
            "labels": all_labels,
            "stats": all_stats,
            "centers": all_centers,
        }
    else:
        binary = scan_context.get("binary")
        all_labels = scan_context["labels"]
        all_stats = scan_context["stats"]
        all_centers = scan_context["centers"]
        scan_shape = tuple(scan_context.get("shape", all_labels.shape))
        if scan_shape != source.shape[:2] or all_labels.shape != source.shape[:2]:
            raise RuntimeError("PREPARED_SCAN_CONTEXT_IMAGE_SIZE_MISMATCH")

    if target_component_label_override is None:
        _, target_match = find_component_from_components(
            all_labels, all_stats, all_centers, target_anchor, anchor_radius
        )
    else:
        _, target_match = find_component_by_label(
            all_labels,
            all_stats,
            all_centers,
            target_component_label_override,
            target_anchor,
            anchor_radius,
        )
    _, target_label, target_box, target_center = target_match

    if row_color_override is not None:
        row_color_override = tuple(map(int, row_color_override))
        if len(row_color_override) != 3 or any(value < 0 or value > 255 for value in row_color_override):
            raise RuntimeError("BATCH_ROW_COLOR_OVERRIDE_INVALID")
        if not row_color_override_verified:
            exact_color_present = np.any(
                np.all(source == np.asarray(row_color_override, dtype=np.uint8), axis=2)
            )
            if not exact_color_present:
                raise RuntimeError("BATCH_ROW_COLOR_OVERRIDE_NOT_PRESENT_IN_ORIGINAL_SOURCE")

    if vector_path_fallback:
        if replacement_text != "7":
            raise RuntimeError("GPT_VECTOR_PATH_ONLY_SUPPORTS_SEVEN")
        if force_redraw or font_model_data is not None:
            raise RuntimeError("GPT_VECTOR_PATH_MUST_NOT_REQUIRE_A_FONT_MODEL")
        import receipt7_render_runtime as render_runtime
        return render_runtime.render_gpt_vector_path_replacement(
            source=source,
            labels=all_labels,
            stats=all_stats,
            centers=all_centers,
            target_label=target_label,
            target_box=target_box,
            target_match=target_match,
            inpaint_radius=inpaint_radius,
            target_character=replacement_text,
            row_color_override=row_color_override,
            prepared_background=prepared_background,
            prepared_repair_mask=prepared_repair_mask,
            prepared_row_style=prepared_row_style,
            row_color_override_verified=row_color_override_verified,
            prepared_repair_pixel_count=prepared_repair_pixel_count,
        )

    if force_redraw:
        if replacement_text not in "0123456789" or len(replacement_text) != 1:
            raise RuntimeError(
                f"FONT_FALLBACK_UNSUPPORTED_CHARACTER: {replacement_text!r}"
            )
        if font_model_data is None:
            raise RuntimeError(
                f"FONT_MODEL_REQUIRED_FOR_MISSING_NATIVE_DONOR: digit={replacement_text}"
            )
        import receipt7_render_runtime as render_runtime
        model_sdf = font_model_data["model_sdf"]
        model_height = float(font_model_data["model_height_px"])
        model_report = json.loads(str(font_model_data["model_report_json"]))
        model_source = str(font_model_data["model_source"])
        return render_runtime.render_sdf_replacement(
            source=source,
            labels=all_labels,
            stats=all_stats,
            centers=all_centers,
            target_label=target_label,
            target_box=target_box,
            target_match=target_match,
            model_sdf=model_sdf,
            model_height=model_height,
            model_report=model_report,
            source_method=model_source,
            inpaint_radius=inpaint_radius,
            target_character=replacement_text,
            row_color_override=row_color_override,
            row_color_override_verified=row_color_override_verified,
            prepared_background=prepared_background,
            prepared_repair_mask=prepared_repair_mask,
            prepared_row_style=prepared_row_style,
            prepared_repair_pixel_count=prepared_repair_pixel_count,
        )

    if donor_anchor is None:
        raise RuntimeError("DONOR_ANCHOR_REQUIRED_WHEN_VECTOR_REDRAW_IS_DISABLED")
    if donor_component_label_override is None:
        _, donor_match = find_component_from_components(
            all_labels, all_stats, all_centers, donor_anchor, anchor_radius
        )
    else:
        _, donor_match = find_component_by_label(
            all_labels,
            all_stats,
            all_centers,
            donor_component_label_override,
            donor_anchor,
            anchor_radius,
        )
    _, donor_label, donor_box, donor_center = donor_match
    if target_label == donor_label:
        raise RuntimeError("TARGET_AND_DONOR_ARE_SAME_CONNECTED_COMPONENT")

    tx, ty, tw, th, target_area = target_box
    dx, dy, dw, dh, donor_area = donor_box
    if abs(th - dh) > max(1, round(th * 0.08)):
        raise RuntimeError(f"DONOR_HEIGHT_MISMATCH target={th}px donor={dh}px")
    if abs(ty - dy) > 1 and not allow_cross_row_donor:
        raise RuntimeError(f"DONOR_TOP_EDGE_MISMATCH target={ty}px donor={dy}px")

    if donor_alpha_cache is not None and donor_label in donor_alpha_cache:
        donor_alpha, donor_alpha_report = donor_alpha_cache[donor_label]
    else:
        donor_alpha, donor_alpha_report = recover_source_alpha(
            source, all_labels, donor_label, donor_box, inpaint_radius
        )
        if donor_alpha_cache is not None:
            donor_alpha_cache[donor_label] = (donor_alpha, donor_alpha_report)

    alpha_height, alpha_width = donor_alpha.shape
    patch_left, patch_top = max(0, tx - 1), max(0, ty - 1)
    patch_right = min(width, max(tx + tw + 1, patch_left + alpha_width))
    patch_bottom = min(height, max(ty + th + 1, patch_top + alpha_height))
    if patch_right - patch_left < alpha_width or patch_bottom - patch_top < alpha_height:
        raise RuntimeError("NATIVE_DONOR_DOES_NOT_FIT_EXPANDED_TARGET_PATCH")

    donor_destination_labels = all_labels[
        patch_top:patch_top + alpha_height,
        patch_left:patch_left + alpha_width,
    ]
    overlap = (
        (donor_alpha > 0) &
        (donor_destination_labels > 0) &
        (donor_destination_labels != target_label)
    )
    overlap_count = int(np.count_nonzero(overlap))
    if overlap_count:
        raise RuntimeError(f"DONOR_ALPHA_OVERLAPS_NEIGHBOR_GLYPH_PIXELS count={overlap_count}")

    target_core = (
        all_labels[patch_top:patch_bottom, patch_left:patch_right] == target_label
    ).astype(np.uint8) * 255
    target_support = cv2.dilate(target_core, np.ones((3, 3), np.uint8), iterations=1)
    repair_labels = all_labels[patch_top:patch_bottom, patch_left:patch_right]
    repair_neighbor_overlap = int(np.count_nonzero(
        (target_support > 0) & (repair_labels > 0) & (repair_labels != target_label)
    ))
    if prepared_background is None and repair_neighbor_overlap:
        raise RuntimeError(
            "TARGET_BACKGROUND_REPAIR_OVERLAPS_NEIGHBOR_GLYPH_PIXELS: " +
            f"count={repair_neighbor_overlap}; target={target_box}"
        )

    batch_patch_only = prepared_background is not None
    if not batch_patch_only:
        repair_crop = source[patch_top:patch_bottom, patch_left:patch_right].copy()
        repaired = cv2.inpaint(repair_crop, target_support, inpaint_radius, cv2.INPAINT_TELEA)
        output = source.copy()
        target_roi = output[patch_top:patch_bottom, patch_left:patch_right]
        target_roi[target_support > 0] = repaired[target_support > 0]
        allowed = np.zeros((height, width), dtype=bool)
        allowed[patch_top:patch_bottom, patch_left:patch_right] |= target_support > 0
        background_repair_pixels = int(np.count_nonzero(target_support))
        destination = output[
            patch_top:patch_top + alpha_height,
            patch_left:patch_left + alpha_width,
        ]
    else:
        if prepared_background.shape != source.shape:
            raise RuntimeError("PREPARED_BACKGROUND_IMAGE_SIZE_MISMATCH")
        if prepared_repair_mask is None or prepared_repair_mask.shape != source.shape[:2]:
            raise RuntimeError("PREPARED_REPAIR_MASK_MISSING_OR_INVALID")
        output = prepared_background[
            patch_top:patch_bottom,
            patch_left:patch_right,
        ].copy()
        allowed = prepared_repair_mask[
            patch_top:patch_bottom,
            patch_left:patch_right,
        ] > 0
        background_repair_pixels = (
            int(prepared_repair_pixel_count)
            if prepared_repair_pixel_count is not None
            else int(np.count_nonzero(prepared_repair_mask))
        )
        destination = output[:alpha_height, :alpha_width]

    if row_color_override is not None:
        row_color = row_color_override
        color_report = {
            "method": "batch_shared_same_row_color_actual_source_color",
            "chosen_bgr": list(row_color),
            "all_candidates_are_source_colors": True,
            "batch_shared": True,
        }
    else:
        row_color, color_report = choose_same_row_color(
            source, all_labels, all_stats, target_label, target_box
        )
    alpha_float = donor_alpha.astype(np.float32)[:, :, None] / 255.0
    foreground = np.asarray(row_color, dtype=np.float32).reshape(1, 1, 3)
    composite = np.rint(
        alpha_float * foreground + (1.0 - alpha_float) * destination.astype(np.float32)
    ).clip(0, 255).astype(np.uint8)
    destination[donor_alpha > 0] = composite[donor_alpha > 0]

    if batch_patch_only:
        allowed[:alpha_height, :alpha_width] |= donor_alpha > 0
        source_patch = source[patch_top:patch_bottom, patch_left:patch_right]
        changed = np.any(output != source_patch, axis=2)
        outside_allowed = int(np.count_nonzero(changed & ~allowed))
        target_local_left = tx - patch_left
        target_local_top = ty - patch_top
        target_changed = int(np.count_nonzero(
            changed[
                target_local_top:target_local_top + th,
                target_local_left:target_local_left + tw,
            ]
        ))
        glyph_overlay_pixels = int(np.count_nonzero(
            np.any(
                output != prepared_background[patch_top:patch_bottom, patch_left:patch_right],
                axis=2,
            )
        ))
        donor_changed = 0
        donor_left = max(dx, patch_left)
        donor_top = max(dy, patch_top)
        donor_right = min(dx + dw, patch_right)
        donor_bottom = min(dy + dh, patch_bottom)
        if donor_right > donor_left and donor_bottom > donor_top:
            local = (
                donor_top - patch_top,
                donor_left - patch_left,
                donor_bottom - patch_top,
                donor_right - patch_left,
            )
            donor_changed = int(np.count_nonzero(np.any(
                output[local[0]:local[2], local[1]:local[3]] !=
                source[donor_top:donor_bottom, donor_left:donor_right],
                axis=2,
            )))
        output_result = {
            "patch": output,
            "patch_xyxy": [patch_left, patch_top, patch_right, patch_bottom],
        }
    else:
        allowed[
            patch_top:patch_top + alpha_height,
            patch_left:patch_left + alpha_width,
        ] |= donor_alpha > 0
        changed = np.any(output != source, axis=2)
        outside_allowed = int(np.count_nonzero(changed & ~allowed))
        sx, sy, sw, sh, _ = donor_box
        donor_changed = int(np.count_nonzero(
            np.any(output[sy:sy + sh, sx:sx + sw] != source[sy:sy + sh, sx:sx + sw], axis=2)
        ))
        target_changed = int(np.count_nonzero(changed[ty:ty + th, tx:tx + tw]))
        glyph_overlay_pixels = int(np.count_nonzero(
            np.any(
                output[patch_top:patch_top + alpha_height, patch_left:patch_left + alpha_width] !=
                source[patch_top:patch_top + alpha_height, patch_left:patch_left + alpha_width],
                axis=2,
            )
        ))
        output_result = output

    report = {
        "image_size": [width, height],
        "segmentation": {
            "method": (
                "pixel_text_scanner_multiscale_rgb_from_capture"
                if scan_context.get("scan_reused_from_capture", False)
                else "adaptive_gaussian_inverse"
            ),
            "block_size": (
                None if scan_context.get("scan_reused_from_capture", False)
                else block_size
            ),
            "C": (
                None if scan_context.get("scan_reused_from_capture", False)
                else threshold_c
            ),
            "connectivity": 8,
            "connected_components": int(len(all_stats) - 1),
            "shared_scan": scan_context.get("batch_shared_scan", False),
        },
        "target": {
            "anchor_xy": list(target_anchor),
            "anchor_distance_px": float(target_match[0]),
            "bbox_xywh": [tx, ty, tw, th],
            "ink_pixels": target_area,
            "center_xy": list(target_center),
        },
        "donor": {
            "anchor_xy": list(donor_anchor),
            "anchor_distance_px": float(donor_match[0]),
            "bbox_xywh": [dx, dy, dw, dh],
            "ink_pixels": donor_area,
            "top_delta_px": dy - ty,
            "height_delta_px": dh - th,
            "cross_row_donor_allowed": bool(allow_cross_row_donor),
            "top_edge_delta_px": dy - ty,
            "native_size_preserved": True,
        },
        "donor_alpha_recovery": donor_alpha_report,
        "target_background_repair": {
            "method": "Telea",
            "radius_px": inpaint_radius,
            "target_mask_pixels": int(np.count_nonzero(target_support)),
            "neighbor_foreground_overlap_pixels": repair_neighbor_overlap,
            "batch_union_repair": prepared_background is not None,
            "batch_union_repair_pixels": background_repair_pixels,
            "patch_xyxy": [patch_left, patch_top, patch_right, patch_bottom],
        },
        "row_color_vote": color_report,
        "batch_glyph_overlay_pixels": glyph_overlay_pixels,
        "final_pixel_audit": {
            "changed_pixels": int(np.count_nonzero(changed)),
            "target_region_changed_pixels": target_changed,
            "outside_allowed_mask_pixels": outside_allowed,
            "donor_source_changed_pixels": donor_changed,
            "donor_alpha_overlap_neighbor_pixels": overlap_count,
            "target_repair_neighbor_overlap_pixels": repair_neighbor_overlap,
            "pass": (
                outside_allowed == 0 and donor_changed == 0 and
                overlap_count == 0 and target_changed > 0 and glyph_overlay_pixels > 0
            ),
            "visual_review_required": True,
        },
        "render_patch": {
            "patch_only": bool(batch_patch_only),
            "patch_xyxy": [patch_left, patch_top, patch_right, patch_bottom],
        },
    }
    if not report["final_pixel_audit"]["pass"]:
        raise RuntimeError("FINAL_PIXEL_AUDIT_FAILED: " + json.dumps(report["final_pixel_audit"]))
    return output_result, report

def replace_from_bytes(
    encoded_image,
    target_x,
    target_y,
    sample_x,
    sample_y,
    threshold_block=25,
    threshold_c=11,
    inpaint_radius=2.0,
    allow_cross_row_donor=False,
    replacement_text="",
    force_redraw=False,
    font_model_data=None,
    row_color_override_json=None,
):
    """Android/Chaquopy entry point: OCR coordinates are anchors, not glyph masks."""
    encoded = np.frombuffer(bytes(encoded_image), dtype=np.uint8)
    source = cv2.imdecode(encoded, cv2.IMREAD_COLOR)
    if source is None:
        raise RuntimeError("INPUT_DECODE_FAILED")
    output, report = replace_one(
        source=source,
        target_anchor=(float(target_x), float(target_y)),
        donor_anchor=(float(sample_x), float(sample_y)),
        block_size=int(threshold_block),
        threshold_c=int(threshold_c),
        anchor_radius=8.0,
        inpaint_radius=float(inpaint_radius),
        allow_cross_row_donor=bool(allow_cross_row_donor),
        replacement_text=str(replacement_text),
        force_redraw=bool(force_redraw),
        font_model_data=font_model_data,
        row_color_override=(
            tuple(map(int, json.loads(str(row_color_override_json))))
            if row_color_override_json is not None else None
        ),
    )
    ok, output_png = cv2.imencode(".png", output)
    if not ok:
        raise RuntimeError("OUTPUT_ENCODE_FAILED")
    return {
        "output_png": output_png.tobytes(),
        "report_json": json.dumps(report, ensure_ascii=False),
    }


_BATCH_FONT_MODELS: dict[int, dict] = {}
_NEXT_BATCH_FONT_MODEL_ID = 1


def register_batch_font_model(model_data):
    """Hold a fitted SDF model in Python until the current batch completes."""
    global _NEXT_BATCH_FONT_MODEL_ID
    model_id = _NEXT_BATCH_FONT_MODEL_ID
    _NEXT_BATCH_FONT_MODEL_ID += 1
    _BATCH_FONT_MODELS[model_id] = model_data
    return model_id


def release_batch_font_models(model_ids_json):
    """Release batch-only SDF arrays so a finished edit retains no model session."""
    model_ids = json.loads(str(model_ids_json))
    for model_id in model_ids:
        _BATCH_FONT_MODELS.pop(int(model_id), None)
    return len(model_ids)


def _validate_batch_digit_target_geometry(resolved, stats):
    """Validate selected digit cells before any destructive background repair.

    A target cell must agree with the dominant same-baseline glyph height and
    width. A merged cell or a small fragment is not a safe replacement target.
    References are taken from unselected pixel cells only; OCR never supplies
    replacement geometry.
    """
    selected_labels = {int(item["label"]) for item in resolved}
    results = {}
    failures = []

    for item in resolved:
        request = item["request"]
        if bool(request.get("is_vertical", False)) or not bool(
            request.get("is_digit_target", False)
        ):
            continue

        target_label = int(item["label"])
        tx, ty, tw, th, target_area = map(int, item["box"])
        angle = float(item.get("row_angle", 0.0))
        radians = np.deg2rad(angle)
        axis_x, axis_y = float(np.cos(radians)), float(np.sin(radians))
        normal_x, normal_y = -axis_y, axis_x
        row_projection = float(item.get("row_projection", 0.0))
        target_along = (
            (tx + tw * 0.5) * axis_x + (ty + th) * axis_y
        )
        search_extent = max(120.0, 12.0 * max(float(th), 8.0))

        references = []
        for label in range(1, len(stats)):
            if label in selected_labels:
                continue
            x, y, width, height, area = map(int, stats[label])
            if area < 12 or min(width, height) < 3 or max(width, height) < 8:
                continue
            center_x = x + width * 0.5
            candidate_projection = center_x * normal_x + (y + height) * normal_y
            if abs(candidate_projection - row_projection) > 4.0:
                continue
            candidate_along = center_x * axis_x + (y + height) * axis_y
            if abs(candidate_along - target_along) > search_extent:
                continue
            references.append((width, height, area, label, x, y))

        if len(references) < 3:
            failures.append({
                "target_index": int(item["index"]),
                "target_label": target_label,
                "target_bbox_xywh": [tx, ty, tw, th],
                "reason": "insufficient_same_baseline_pixel_references",
                "reference_count": len(references),
            })
            continue

        median_height = float(np.median([entry[1] for entry in references]))
        height_tolerance = max(3.0, median_height * 0.22)
        stable_references = [
            entry for entry in references
            if abs(entry[1] - median_height) <= height_tolerance
        ]
        if len(stable_references) < 3:
            failures.append({
                "target_index": int(item["index"]),
                "target_label": target_label,
                "target_bbox_xywh": [tx, ty, tw, th],
                "reason": "same_baseline_references_have_no_stable_height",
                "reference_count": len(references),
                "stable_reference_count": len(stable_references),
                "reference_height_median_px": round(median_height, 3),
            })
            continue

        median_height = float(np.median([entry[1] for entry in stable_references]))
        median_width = float(np.median([entry[0] for entry in stable_references]))
        height_ratio = float(th / max(median_height, 1.0))
        width_ratio = float(tw / max(median_width, 1.0))
        validation = {
            "target_label": target_label,
            "target_bbox_xywh": [tx, ty, tw, th],
            "same_baseline_reference_count": len(references),
            "stable_reference_count": len(stable_references),
            "reference_height_median_px": round(median_height, 3),
            "reference_width_median_px": round(median_width, 3),
            "target_height_ratio": round(height_ratio, 4),
            "target_width_ratio": round(width_ratio, 4),
            "allowed_height_ratio": [0.65, 1.45],
            "maximum_width_ratio": 1.8,
            "status": "pass",
        }

        reasons = []
        if height_ratio < 0.65 or height_ratio > 1.45:
            reasons.append("target_height_inconsistent_with_same_baseline_glyphs")
        if width_ratio > 1.8:
            reasons.append("target_width_suggests_merged_pixel_glyphs")
        if reasons:
            validation["status"] = "rejected"
            validation["reason"] = reasons
            failures.append(validation)
        else:
            results[int(item["index"])] = validation

    if failures:
        raise RuntimeError(
            "BATCH_TARGET_GLYPH_GEOMETRY_VALIDATION_FAILED: " +
            json.dumps(failures, ensure_ascii=False)
        )
    return results


def _anchor_row_projection(request):
    quad = request.get("quadrilateral")
    if not isinstance(quad, list) or len(quad) != 4:
        x, y = map(float, request["target_anchor"])
        return float(y), 0.0
    points = [(float(p[0]), float(p[1])) for p in quad]
    dx = points[1][0] - points[0][0]
    dy = points[1][1] - points[0][1]
    length = max(float(np.hypot(dx, dy)), 1.0)
    axis_x, axis_y = dx / length, dy / length
    normal_x, normal_y = -axis_y, axis_x
    baseline_x = (points[2][0] + points[3][0]) * 0.5
    baseline_y = (points[2][1] + points[3][1]) * 0.5
    projection = baseline_x * normal_x + baseline_y * normal_y
    angle = float(np.degrees(np.arctan2(axis_y, axis_x)))
    return float(projection), angle


def _group_batch_targets(resolved):
    ordered = sorted(
        resolved,
        key=lambda item: (
            item["row_projection"],
            item["box"][3],
            item["box"][0],
        ),
    )
    groups = []
    for target in ordered:
        chosen = None
        for group in groups:
            projections = [item["row_projection"] for item in group]
            angles = [item["row_angle"] for item in group]
            heights = [item["box"][3] for item in group]
            if (
                abs(target["row_projection"] - float(np.median(projections))) <= 3.0
                and abs(target["row_angle"] - float(np.median(angles))) <= 2.0
                and abs(target["box"][3] - float(np.median(heights))) <= 2.0
            ):
                chosen = group
                break
        if chosen is None:
            groups.append([target])
        else:
            chosen.append(target)
    return groups


def _choose_batch_group_color(source, labels, stats, group):
    """Choose one exact source color for a whole selected visual row."""
    target_boxes = [item["box"] for item in group]
    centers_x = np.asarray([x + w / 2.0 for x, y, w, h, a in target_boxes], dtype=np.float32)
    baselines = np.asarray([y + h for x, y, w, h, a in target_boxes], dtype=np.float32)
    heights = np.asarray([h for x, y, w, h, a in target_boxes], dtype=np.float32)
    widths = np.asarray([w for x, y, w, h, a in target_boxes], dtype=np.float32)
    if len(group) >= 2 and float(np.ptp(centers_x)) >= 8.0:
        slope, intercept = np.polyfit(centers_x, baselines, 1)
    else:
        slope, intercept = 0.0, float(np.median(baselines))
    median_height = float(np.median(heights))
    median_width = float(np.median(widths))
    x_min = float(min(x for x, y, w, h, a in target_boxes) - 12 * median_height)
    x_max = float(max(x + w for x, y, w, h, a in target_boxes) + 12 * median_height)

    glyph_colors = []
    for label in range(1, len(stats)):
        x, y, w, h, area = map(int, stats[label])
        if area < 15 or min(w, h) < 3 or max(w, h) < 8:
            continue
        if abs(h - median_height) > 2.0:
            continue
        width_tolerance = max(3.0, median_width * 0.65)
        if abs(w - median_width) > width_tolerance:
            continue
        center_x = x + w / 2.0
        if not x_min <= center_x <= x_max:
            continue
        expected_baseline = slope * center_x + intercept
        if abs((y + h) - expected_baseline) > 3.5:
            continue
        mask = labels[y:y + h, x:x + w] == label
        if not np.any(mask):
            continue
        color, evidence = exact_color_medoid(source[y:y + h, x:x + w][mask])
        glyph_colors.append((color, evidence, [x, y, w, h]))

    if glyph_colors:
        colors = np.asarray([entry[0] for entry in glyph_colors], dtype=np.int32)
        evidence = np.asarray([entry[1] for entry in glyph_colors], dtype=np.int64)
        distance = np.sum((colors[:, None, :] - colors[None, :, :]) ** 2, axis=2)
        clusters = [
            np.flatnonzero(distance[index] <= 14 * 14).tolist()
            for index in range(len(glyph_colors))
        ]
        winning = max(
            clusters,
            key=lambda members: (len(members), int(evidence[members].sum())),
        )
        required = len(glyph_colors) // 2 + 1
        if len(winning) >= required:
            chosen = min(winning, key=lambda index: int(distance[index, winning].sum()))
            color = tuple(map(int, colors[chosen]))
            return color, {
                "method": "batch_visual_row_majority_exact_source_color",
                "chosen_bgr": list(color),
                "glyph_votes": len(winning),
                "glyph_candidates": len(glyph_colors),
                "required_majority": required,
                "row_angle_degrees": round(float(np.median([item["row_angle"] for item in group])), 4),
                "source_color_medoid": True,
                "all_candidates_are_source_colors": True,
                "batch_shared": True,
            }

    # No reliable row majority: use a real source color from all selected
    # original glyphs in this row, never an RGB-channel average.
    pooled = []
    for item in group:
        x, y, w, h, _ = item["box"]
        mask = labels[y:y + h, x:x + w] == item["label"]
        if np.any(mask):
            pooled.append(source[y:y + h, x:x + w][mask])
    if not pooled:
        raise RuntimeError("BATCH_ROW_COLOR_HAS_NO_ORIGINAL_INK_PIXELS")
    color, _ = exact_color_medoid(np.concatenate(pooled, axis=0))
    return color, {
        "method": "batch_visual_row_selected_source_color_fallback",
        "chosen_bgr": list(color),
        "glyph_votes": 0,
        "glyph_candidates": len(glyph_colors),
        "required_majority": len(glyph_colors) // 2 + 1,
        "source_color_medoid": True,
        "all_candidates_are_source_colors": True,
        "batch_shared": True,
    }


def replace_batch_from_bytes(
    encoded_image,
    requests_json,
    threshold_block=25,
    threshold_c=11,
    inpaint_radius=2.0,
    precomputed_labels_bytes=None,
    precomputed_stats_bytes=None,
    precomputed_centers_bytes=None,
    precomputed_component_rows=None,
):
    """Replace an entire selection against one immutable scan and one repair pass."""
    encoded = np.frombuffer(bytes(encoded_image), dtype=np.uint8)
    source = cv2.imdecode(encoded, cv2.IMREAD_COLOR)
    if source is None:
        raise RuntimeError("INPUT_DECODE_FAILED")
    requests = json.loads(str(requests_json))
    if not isinstance(requests, list) or not requests:
        raise RuntimeError("BATCH_REQUESTS_EMPTY")
    if threshold_block < 3 or threshold_block % 2 == 0:
        raise RuntimeError("ADAPTIVE_THRESHOLD_BLOCK_SIZE_MUST_BE_ODD_AND_GE_3")
    if inpaint_radius <= 0:
        raise RuntimeError("BATCH_INPAINT_RADIUS_INVALID")

    height, width = source.shape[:2]
    label_payload = bytes(precomputed_labels_bytes or b"")
    stats_payload = bytes(precomputed_stats_bytes or b"")
    centers_payload = bytes(precomputed_centers_bytes or b"")
    rows = int(precomputed_component_rows or 0)
    has_precomputed_scan = bool(
        label_payload or stats_payload or centers_payload or rows
    )
    if has_precomputed_scan and not (
        label_payload and stats_payload and centers_payload and rows >= 2
    ):
        raise RuntimeError("BATCH_PRECOMPUTED_SCAN_INCOMPLETE")
    if has_precomputed_scan:
        labels = np.frombuffer(
            label_payload, dtype="<i4"
        )
        if labels.size != width * height:
            raise RuntimeError(
                f"BATCH_PRECOMPUTED_LABEL_SIZE_MISMATCH expected={width * height} actual={labels.size}"
            )
        labels = labels.reshape((height, width))
        stats = np.frombuffer(
            stats_payload, dtype="<i4"
        )
        if stats.size != rows * 5:
            raise RuntimeError(
                f"BATCH_PRECOMPUTED_STATS_SIZE_MISMATCH expected={rows * 5} actual={stats.size}"
            )
        stats = stats.reshape((rows, 5))
        centers = np.frombuffer(
            centers_payload, dtype="<f4"
        )
        if centers.size != rows * 2:
            raise RuntimeError(
                f"BATCH_PRECOMPUTED_CENTERS_SIZE_MISMATCH expected={rows * 2} actual={centers.size}"
            )
        centers = centers.reshape((rows, 2))
        scan_context = {
            "shape": (height, width),
            "labels": labels,
            "stats": stats,
            "centers": centers,
            "batch_shared_scan": True,
            "scan_reused_from_capture": True,
        }
    else:
        gray = cv2.cvtColor(source, cv2.COLOR_BGR2GRAY)
        binary = cv2.adaptiveThreshold(
            gray, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C,
            cv2.THRESH_BINARY_INV, int(threshold_block), int(threshold_c),
        )
        _, labels, stats, centers = cv2.connectedComponentsWithStats(binary, 8)
        scan_context = {
            "shape": (height, width),
            "binary": binary,
            "labels": labels,
            "stats": stats,
            "centers": centers,
            "batch_shared_scan": True,
            "scan_reused_from_capture": False,
        }

    resolved = []
    for index, request in enumerate(requests):
        if not isinstance(request, dict):
            raise RuntimeError(f"BATCH_REQUEST_INVALID index={index}")
        anchor = tuple(map(float, request["target_anchor"]))
        target_label_override = request.get("target_component_label")
        if target_label_override is None:
            _, match = find_component_from_components(labels, stats, centers, anchor, 8.0)
        else:
            _, match = find_component_by_label(
                labels, stats, centers, int(target_label_override), anchor, 8.0
            )
        _, label, box, center = match
        resolved.append({
            "index": index,
            "request": request,
            "target_anchor": anchor,
            "target_match": match,
            "label": int(label),
            "target_component_label": int(label),
            "box": tuple(map(int, box)),
            "center": tuple(map(float, center)),
            "row_projection": _anchor_row_projection(request)[0],
            "row_angle": _anchor_row_projection(request)[1],
        })
    target_labels = [item["label"] for item in resolved]
    if len(set(target_labels)) != len(target_labels):
        raise RuntimeError(
            "BATCH_TARGETS_RESOLVE_TO_DUPLICATE_SOURCE_GLYPHS: " +
            json.dumps(target_labels)
        )

    # Validate every digit target before constructing or applying the union
    # background-repair mask. A failed geometry check must never erase source ink.
    geometry_validations = _validate_batch_digit_target_geometry(resolved, stats)
    for item in resolved:
        item["target_geometry_validation"] = geometry_validations.get(item["index"])

    # Plan and union every target cleanup mask before changing a single pixel.
    repair_mask = np.zeros((height, width), dtype=np.uint8)
    for item in resolved:
        x, y, w, h, _ = item["box"]
        left, top = max(0, x - 1), max(0, y - 1)
        right, bottom = min(width, x + w + 1), min(height, y + h + 1)
        core = (labels[top:bottom, left:right] == item["label"]).astype(np.uint8) * 255
        support = cv2.dilate(core, np.ones((3, 3), np.uint8), iterations=1)
        repair_mask[top:bottom, left:right] = np.maximum(
            repair_mask[top:bottom, left:right], support
        )

    selected_mask = np.isin(labels, np.asarray(target_labels, dtype=np.int32))
    unselected_glyph_mask = ((labels > 0) & ~selected_mask).astype(np.uint8)
    unselected_glyph_protection = cv2.dilate(
        unselected_glyph_mask,
        np.ones((3, 3), dtype=np.uint8),
        iterations=1,
    ) > 0
    neighbor_collision = (
        (repair_mask > 0) & unselected_glyph_protection & ~selected_mask
    )
    # Preserve unselected glyph pixels and their immediate antialias halo.
    # Clip only the part of the candidate repair region that reaches this
    # protected area; selected original glyph ink remains in the repair mask.
    neighbor_collision_count = int(np.count_nonzero(neighbor_collision))
    repair_mask[neighbor_collision] = 0
    remaining_neighbor_overlap_count = int(np.count_nonzero(
        (repair_mask > 0) & unselected_glyph_protection & ~selected_mask
    ))
    if remaining_neighbor_overlap_count:
        raise RuntimeError(
            "BATCH_UNION_REPAIR_PROTECTION_MASK_FAILED: " +
            f"remaining={remaining_neighbor_overlap_count}"
        )

    # Exactly one Telea pass removes all selected original glyphs together.
    inpainted = cv2.inpaint(source, repair_mask, float(inpaint_radius), cv2.INPAINT_TELEA)
    prepared_background = source.copy()
    prepared_background[repair_mask > 0] = inpainted[repair_mask > 0]

    digit_targets = [
        item for item in resolved
        if (
            not bool(item["request"].get("is_vertical", False))
            and bool(item["request"].get("is_digit_target", False))
            and len(str(item["request"].get("replacement_text", ""))) == 1
            and str(item["request"].get("replacement_text", "")) in "0123456789"
        )
    ]
    row_color_by_index = {}
    row_color_report_by_index = {}
    row_style_by_index = {}
    row_groups = _group_batch_targets(digit_targets) if len(digit_targets) > 1 else []
    if row_groups:
        for group in row_groups:
            color, color_report = _choose_batch_group_color(source, labels, stats, group)
            for item in group:
                row_color_by_index[item["index"]] = color
                row_color_report_by_index[item["index"]] = color_report

        # Build the measured antialias coverage and stroke profile once per
        # visual row. Every missing-glyph SDF on this row reuses the same
        # original-source measurements, not per-target recalculated curves.
        import receipt7_render_runtime as render_runtime
        for group in row_groups:
            if not any(
                bool(item["request"].get("force_redraw", False)) or
                str(item["request"].get("render_mode", "")) == "gpt_vector_7"
                for item in group
            ):
                continue
            median_x = float(np.median([
                item["box"][0] + item["box"][2] / 2.0 for item in group
            ]))
            representative = min(
                group,
                key=lambda item: abs(
                    (item["box"][0] + item["box"][2] / 2.0) - median_x
                ),
            )
            row_color = row_color_by_index[representative["index"]]
            needs_font_sdf = any(
                bool(item["request"].get("force_redraw", False)) for item in group
            )
            needs_gpt_vector = any(
                str(item["request"].get("render_mode", "")) == "gpt_vector_7"
                for item in group
            )
            row_style = {"shared_visual_row_targets": len(group)}
            if needs_font_sdf:
                edge_profile, edge_report = render_runtime.build_edge_profile(
                    source, labels, stats, representative["label"], representative["box"], row_color
                )
                reference_median, reference_mean, row_strokes = (
                    render_runtime.measure_target_row_width(
                        labels, stats, representative["label"], representative["box"]
                    )
                )
                row_style.update({
                    "edge_profile": edge_profile,
                    "edge_report": edge_report,
                    "reference_row_median_px": reference_median,
                    "reference_row_mean_px": reference_mean,
                    "row_strokes": row_strokes,
                })
            if needs_gpt_vector:
                gpt_row_stroke, gpt_row_width, gpt_row_report = (
                    render_runtime.measure_gpt_same_row_stroke_style(
                        labels, stats, representative["label"], representative["box"]
                    )
                )
                row_style.update({
                    "gpt_vector_row_stroke_px": gpt_row_stroke,
                    "gpt_vector_row_glyph_width_px": gpt_row_width,
                    "gpt_vector_row_stroke_report": gpt_row_report,
                })
            for item in group:
                row_style_by_index[item["index"]] = row_style

    # Verify every exact source color once per batch. Individual glyph
    # painters then trust this immutable original-image decision instead of
    # scanning the entire image again for every selected character.
    # Group medoids are selected directly from source ink pixels. Their
    # presence is therefore guaranteed without an additional image pass.
    verified_row_colors = {
        tuple(map(int, color)) for color in row_color_by_index.values()
    }
    manual_override_verifications = 0
    for item in resolved:
        override = item["request"].get("row_color_override")
        if override is None:
            continue
        color = tuple(map(int, override))
        if len(color) != 3 or any(value < 0 or value > 255 for value in color):
            raise RuntimeError("BATCH_ROW_COLOR_OVERRIDE_INVALID")
        if color in verified_row_colors:
            continue
        if not np.any(np.all(source == np.asarray(color, dtype=np.uint8), axis=2)):
            raise RuntimeError(
                "BATCH_ROW_COLOR_OVERRIDE_NOT_PRESENT_IN_ORIGINAL_SOURCE: " +
                str(color)
            )
        verified_row_colors.add(color)
        manual_override_verifications += 1

    union_repair_pixel_count = int(np.count_nonzero(repair_mask))
    output = prepared_background.copy()
    glyph_claimed = np.zeros((height, width), dtype=bool)
    glyph_owner_distance = np.full((height, width), np.inf, dtype=np.float32)
    glyph_owner_label = np.full((height, width), np.iinfo(np.int32).max, dtype=np.int32)
    donor_alpha_cache = {}
    reports = []
    donor_boxes = []
    total_glyph_overlay_pixels = 0
    total_glyph_overlay_overlap_candidates = 0

    for item in resolved:
        request = item["request"]
        replacement_text = str(request.get("replacement_text", ""))
        if not replacement_text:
            raise RuntimeError(f"BATCH_EMPTY_REPLACEMENT index={item['index']}")
        force_redraw = bool(request.get("force_redraw", False))
        render_mode = str(request.get("render_mode", ""))
        vector_path_fallback = render_mode == "gpt_vector_7"
        if vector_path_fallback and replacement_text != "7":
            raise RuntimeError("GPT_VECTOR_PATH_ONLY_SUPPORTS_SEVEN")
        if vector_path_fallback and force_redraw:
            raise RuntimeError("GPT_VECTOR_PATH_CANNOT_USE_FONT_MODEL_AND_VECTOR_MODE_TOGETHER")
        model_key = request.get("font_model_key")
        model_data = None
        if force_redraw:
            if model_key is None or int(model_key) not in _BATCH_FONT_MODELS:
                raise RuntimeError(
                    f"BATCH_FONT_MODEL_NOT_REGISTERED target_index={item['index']} key={model_key}"
                )
            model_data = _BATCH_FONT_MODELS[int(model_key)]

        donor_anchor_value = request.get("donor_anchor")
        donor_anchor = (
            tuple(map(float, donor_anchor_value))
            if donor_anchor_value is not None else None
        )
        allow_cross_row = bool(request.get("allow_cross_row_donor", False))
        row_color = row_color_by_index.get(item["index"])
        if row_color is None and request.get("row_color_override") is not None:
            row_color = tuple(map(int, request["row_color_override"]))

        donor_label_override = request.get("donor_component_label")
        target_output, report = replace_one(
            source=source,
            target_anchor=item["target_anchor"],
            target_component_label_override=item["target_component_label"],
            donor_component_label_override=(
                int(donor_label_override) if donor_label_override is not None else None
            ),
            row_color_override_verified=(
                row_color is not None and tuple(map(int, row_color)) in verified_row_colors
            ),
            donor_anchor=donor_anchor,
            block_size=int(threshold_block),
            threshold_c=int(threshold_c),
            anchor_radius=8.0,
            inpaint_radius=float(inpaint_radius),
            allow_cross_row_donor=allow_cross_row,
            replacement_text=replacement_text,
            force_redraw=force_redraw,
            font_model_data=model_data,
            row_color_override=row_color,
            scan_context=scan_context,
            prepared_background=prepared_background,
            prepared_repair_mask=repair_mask,
            donor_alpha_cache=donor_alpha_cache,
            prepared_row_style=row_style_by_index.get(item["index"]),
            prepared_repair_pixel_count=union_repair_pixel_count,
            vector_path_fallback=vector_path_fallback,
        )

        # Each renderer returns only its local target patch. This avoids
        # copying and comparing the full receipt once per selected glyph.
        if not isinstance(target_output, dict) or "patch" not in target_output:
            raise RuntimeError(
                f"BATCH_RENDERER_DID_NOT_RETURN_LOCAL_PATCH: target_index={item['index']}"
            )
        report["target_geometry_validation"] = item.get("target_geometry_validation")
        patch_image = target_output["patch"]
        patch_left, patch_top, patch_right, patch_bottom = map(
            int, target_output["patch_xyxy"]
        )
        expected_patch_shape = (patch_bottom - patch_top, patch_right - patch_left)
        if patch_image.shape[:2] != expected_patch_shape:
            raise RuntimeError(
                f"BATCH_LOCAL_PATCH_SIZE_MISMATCH target_index={item['index']}; "
                f"expected={expected_patch_shape}; actual={patch_image.shape[:2]}"
            )
        background_patch = prepared_background[
            patch_top:patch_bottom, patch_left:patch_right
        ]
        overlay = np.any(patch_image != background_patch, axis=2)
        overlay_pixels = int(np.count_nonzero(overlay))
        if overlay_pixels <= 0:
            raise RuntimeError(
                f"BATCH_TARGET_RENDERED_NO_GLYPH_PIXELS index={item['index']} "
                f"target={item['box']} replacement={replacement_text}"
            )
        claimed_patch = glyph_claimed[
            patch_top:patch_bottom, patch_left:patch_right
        ]
        owner_distance_patch = glyph_owner_distance[
            patch_top:patch_bottom, patch_left:patch_right
        ]
        owner_label_patch = glyph_owner_label[
            patch_top:patch_bottom, patch_left:patch_right
        ]
        output_patch = output[
            patch_top:patch_bottom, patch_left:patch_right
        ]

        # Rarely, independently rendered replacement glyphs can overlap even
        # though each renderer protects every original neighbouring glyph.
        # Resolve only those contested overlay pixels using the nearest
        # original target centroid. Stable component-label tie-breaking makes
        # the merge identical regardless of the input/processing order.
        conflicting_pixels = int(np.count_nonzero(claimed_patch & overlay))
        total_glyph_overlay_overlap_candidates += conflicting_pixels
        patch_y, patch_x = np.ogrid[
            patch_top:patch_bottom, patch_left:patch_right
        ]
        center_x, center_y = item["center"]
        current_distance = (
            (patch_x - float(center_x)) ** 2 +
            (patch_y - float(center_y)) ** 2
        ).astype(np.float32)
        wins = overlay & (
            ~claimed_patch |
            (current_distance < owner_distance_patch - 1e-6) |
            (
                (np.abs(current_distance - owner_distance_patch) <= 1e-6) &
                (int(item["label"]) < owner_label_patch)
            )
        )
        effective_overlay_pixels = int(np.count_nonzero(wins))
        if effective_overlay_pixels <= 0:
            raise RuntimeError(
                "BATCH_TARGET_GLYPH_FULLY_OCCLUDED: " +
                f"target_index={item['index']} candidates={overlay_pixels} " +
                f"overlap={conflicting_pixels}"
            )
        output_patch[wins] = patch_image[wins]
        claimed_patch[wins] = True
        owner_distance_patch[wins] = current_distance[wins]
        owner_label_patch[wins] = int(item["label"])
        total_glyph_overlay_pixels += effective_overlay_pixels

        report.setdefault("final_pixel_audit", {})["batch_overlap_candidates"] = conflicting_pixels
        report["final_pixel_audit"]["batch_claimed_glyph_overlay_pixels"] = effective_overlay_pixels
        report["batch"] = {
            "target_index": item["index"],
            "target_component_label": item["target_component_label"],
            "donor_component_label": (
                int(donor_label_override) if donor_label_override is not None else None
            ),
            "font_model_key": (
                int(request["font_model_key"])
                if request.get("font_model_key") is not None else None
            ),
            "target_count": len(resolved),
            "shared_full_image_scan": True,
            "shared_background_repair": True,
            "union_repair_pixels": union_repair_pixel_count,
            "glyph_overlay_pixels": effective_overlay_pixels,
            "glyph_overlay_candidate_pixels": overlay_pixels,
            "glyph_overlay_overlap_candidates": conflicting_pixels,
            "glyph_overlay_ownership": "nearest_original_component_centroid; tie=lower_component_label",
            "row_color_shared": item["index"] in row_color_by_index,
            "row_color_group": row_color_report_by_index.get(item["index"]),
            "row_style_shared": item["index"] in row_style_by_index,
            "row_style_group_target_count": (
                row_style_by_index[item["index"]]["shared_visual_row_targets"]
                if item["index"] in row_style_by_index else 0
            ),
        }
        if donor_anchor is not None and "donor" in report:
            donor_boxes.append(tuple(map(int, report["donor"]["bbox_xywh"])))
        reports.append(report)

    # Later candidates may win a contested pixel by having the nearer
    # original target centroid. Recount final ownership after every target
    # has rendered so all per-target and batch totals describe final pixels,
    # not transient processing-order assignments.
    total_glyph_overlay_pixels = int(np.count_nonzero(glyph_claimed))
    for item, report in zip(resolved, reports):
        final_owned_pixels = int(np.count_nonzero(glyph_owner_label == item["label"]))
        if final_owned_pixels <= 0:
            raise RuntimeError(
                "BATCH_TARGET_GLYPH_FULLY_OCCLUDED_AFTER_MERGE: " +
                f"target_index={item['index']} label={item['label']}"
            )
        report.setdefault("final_pixel_audit", {})[
            "batch_claimed_glyph_overlay_pixels"
        ] = final_owned_pixels
        report.setdefault("batch", {})["glyph_overlay_pixels"] = final_owned_pixels
        report["batch"]["glyph_overlay_final_pixels"] = final_owned_pixels

    changed = np.any(output != source, axis=2)
    allowed = (repair_mask > 0) | glyph_claimed
    outside_allowed = int(np.count_nonzero(changed & ~allowed))
    if outside_allowed:
        raise RuntimeError(
            "BATCH_FINAL_PIXEL_AUDIT_FAILED_OUTSIDE_ALLOWED_MASK: " +
            f"outside={outside_allowed}"
        )
    unselected_neighbor_modified_pixels = int(np.count_nonzero(
        changed & unselected_glyph_protection & ~selected_mask
    ))

    donor_changed_pixels = 0
    for x, y, w, h in donor_boxes:
        donor_changed_pixels += int(np.count_nonzero(
            np.any(output[y:y + h, x:x + w] != source[y:y + h, x:x + w], axis=2)
        ))
    if donor_changed_pixels:
        raise RuntimeError(
            f"BATCH_FINAL_PIXEL_AUDIT_CHANGED_DONOR_SOURCE: pixels={donor_changed_pixels}"
        )

    changed_pixels = int(np.count_nonzero(changed))
    font_scan_source_by_model = {}
    for index, report in enumerate(reports):
        source_name = report.get("replacement", {}).get("model", {}).get("segmentation_source")
        if source_name is None:
            continue
        model_key = report.get("batch", {}).get("font_model_key")
        stable_key = int(model_key) if model_key is not None else f"target:{index}"
        font_scan_source_by_model[stable_key] = source_name
    font_scan_sources = list(font_scan_source_by_model.values())
    batch_report = {
        "target_count": len(resolved),
        "image_size": [width, height],
        "font_fallback_model_count": len(font_scan_sources),
        "font_fallback_internal_full_image_scans": sum(
            source != "reused_final_capture_glyph_labels"
            for source in font_scan_sources
        ),
        "font_fallback_scan_sources": font_scan_sources,
        "full_image_segmentation_passes": 1,
        "additional_full_image_segmentation_passes": 0,
        "segmentation_reused_from_capture": bool(scan_context.get("scan_reused_from_capture", False)),
        "union_background_repair_passes": 1,
        "union_repair_pixels": int(np.count_nonzero(repair_mask)),
        "row_color_full_image_verifications": manual_override_verifications,
        "glyph_overlay_pixels": total_glyph_overlay_pixels,
        "glyph_overlay_overlap_candidate_pixels": total_glyph_overlay_overlap_candidates,
        "glyph_overlay_conflict_resolution": "nearest_original_component_centroid; tie=lower_component_label",
        "changed_pixels": changed_pixels,
        "outside_allowed_mask_pixels": outside_allowed,
        "unselected_neighbor_repair_blocked_pixels": neighbor_collision_count,
        "unselected_neighbor_repair_overlap_pixels": remaining_neighbor_overlap_count,
        "unselected_neighbor_modified_pixels": unselected_neighbor_modified_pixels,
        "donor_source_changed_pixels": donor_changed_pixels,
        "target_component_ids": target_labels,
        "target_geometry_validation": [
            item.get("target_geometry_validation") for item in resolved
        ],
        "processing_order_independent_design": True,
        "pass": (
            len(reports) == len(requests) and changed_pixels > 0 and
            outside_allowed == 0 and remaining_neighbor_overlap_count == 0 and
            unselected_neighbor_modified_pixels == 0 and donor_changed_pixels == 0 and
            total_glyph_overlay_pixels > 0
        ),
    }
    if not batch_report["pass"]:
        raise RuntimeError("BATCH_FINAL_PIXEL_AUDIT_FAILED: " + json.dumps(batch_report))

    ok, output_png = cv2.imencode(".png", output)
    if not ok:
        raise RuntimeError("OUTPUT_ENCODE_FAILED")
    return {
        "output_png": output_png.tobytes(),
        "reports_json": json.dumps(
            [json.dumps(report, ensure_ascii=False) for report in reports],
            ensure_ascii=False,
        ),
        "batch_report_json": json.dumps(batch_report, ensure_ascii=False),
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", required=True)
    parser.add_argument("--output", required=True)
    parser.add_argument("--report", required=True)
    parser.add_argument("--target-anchor", nargs=2, type=float, required=True)
    parser.add_argument("--donor-anchor", nargs=2, type=float, required=True)
    parser.add_argument("--block-size", type=int, default=25)
    parser.add_argument("--C", type=int, default=11)
    parser.add_argument("--inpaint-radius", type=float, default=2.0)
    args = parser.parse_args()

    raw = Path(args.input).read_bytes()
    source = cv2.imdecode(np.frombuffer(raw, dtype=np.uint8), cv2.IMREAD_COLOR)
    if source is None:
        raise SystemExit("INPUT_DECODE_FAILED")
    output, report = replace_one(
        source,
        tuple(args.target_anchor),
        tuple(args.donor_anchor),
        args.block_size,
        args.C,
        8.0,
        args.inpaint_radius,
    )
    if not cv2.imwrite(args.output, output):
        raise SystemExit("OUTPUT_WRITE_FAILED")
    report["input_sha256"] = hashlib.sha256(raw).hexdigest()
    report["output_sha256"] = hashlib.sha256(Path(args.output).read_bytes()).hexdigest()
    Path(args.report).write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
