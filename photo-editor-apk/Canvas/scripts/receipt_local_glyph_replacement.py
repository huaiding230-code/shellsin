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


def find_component(mask: np.ndarray, anchor: tuple[float, float], radius: float = 8.0):
    count, labels, stats, centers = cv2.connectedComponentsWithStats(mask, 8)
    ax, ay = anchor
    candidates = []
    for label in range(1, count):
        x, y, width, height, area = map(int, stats[label])
        if area < 3 or width < 2 or height < 3:
            continue
        cx, cy = map(float, centers[label])
        distance = float(np.hypot(cx - ax, cy - ay))
        if distance <= radius:
            candidates.append((distance, label, (x, y, width, height, area), (cx, cy)))
    candidates.sort(key=lambda item: item[0])
    if not candidates:
        raise RuntimeError(f"ANCHOR_COMPONENT_NOT_FOUND anchor={anchor} radius={radius}")
    if len(candidates) > 1 and candidates[1][0] - candidates[0][0] < 0.25:
        raise RuntimeError(f"ANCHOR_COMPONENT_AMBIGUOUS anchor={anchor}: {candidates[:2]}")
    return labels, candidates[0]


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


def replace_one(
    source: np.ndarray,
    target_anchor: tuple[float, float],
    donor_anchor: tuple[float, float],
    block_size: int = 25,
    threshold_c: int = 11,
    anchor_radius: float = 8.0,
    inpaint_radius: float = 2.0,
    allow_cross_row_donor: bool = False,
):
    if block_size < 3 or block_size % 2 == 0:
        raise ValueError("ADAPTIVE_THRESHOLD_BLOCK_SIZE_MUST_BE_ODD_AND_GE_3")
    height, width = source.shape[:2]
    gray = cv2.cvtColor(source, cv2.COLOR_BGR2GRAY)
    binary = cv2.adaptiveThreshold(
        gray, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C,
        cv2.THRESH_BINARY_INV, block_size, threshold_c,
    )
    _, target_match = find_component(binary, target_anchor, anchor_radius)
    _, donor_match = find_component(binary, donor_anchor, anchor_radius)
    _, target_label, target_box, target_center = target_match
    _, donor_label, donor_box, donor_center = donor_match
    if target_label == donor_label:
        raise RuntimeError("TARGET_AND_DONOR_ARE_SAME_CONNECTED_COMPONENT")

    tx, ty, tw, th, target_area = target_box
    dx, dy, dw, dh, donor_area = donor_box
    if abs(th - dh) > max(1, round(th * 0.08)):
        raise RuntimeError(f"DONOR_HEIGHT_MISMATCH target={th}px donor={dh}px")
    if abs(ty - dy) > 1 and not allow_cross_row_donor:
        raise RuntimeError(f"DONOR_TOP_EDGE_MISMATCH target={ty}px donor={dy}px")

    _, all_labels, all_stats, _ = cv2.connectedComponentsWithStats(binary, 8)
    donor_alpha, donor_alpha_report = recover_source_alpha(
        source, all_labels, donor_label, donor_box, inpaint_radius
    )
    alpha_height, alpha_width = donor_alpha.shape

    # Keep native donor pixels; never resize. Expand the target patch only as
    # needed for a wider native donor edge, and reject any overlap with another
    # connected glyph before painting.
    patch_left, patch_top = max(0, tx - 1), max(0, ty - 1)
    patch_right = min(width, max(tx + tw + 1, patch_left + alpha_width))
    patch_bottom = min(height, max(ty + th + 1, patch_top + alpha_height))
    if patch_right - patch_left < alpha_width or patch_bottom - patch_top < alpha_height:
        raise RuntimeError("NATIVE_DONOR_DOES_NOT_FIT_EXPANDED_TARGET_PATCH")

    donor_destination_labels = all_labels[
        patch_top:patch_top + alpha_height,
        patch_left:patch_left + alpha_width,
    ]
    overlap = (donor_alpha > 0) & (donor_destination_labels > 0) & (donor_destination_labels != target_label)
    overlap_count = int(np.count_nonzero(overlap))
    if overlap_count:
        raise RuntimeError(f"DONOR_ALPHA_OVERLAPS_NEIGHBOR_GLYPH_PIXELS count={overlap_count}")

    target_core = (all_labels[patch_top:patch_bottom, patch_left:patch_right] == target_label).astype(np.uint8) * 255
    target_support = cv2.dilate(target_core, np.ones((3, 3), np.uint8), iterations=1)
    repair_crop = source[patch_top:patch_bottom, patch_left:patch_right].copy()
    repaired = cv2.inpaint(repair_crop, target_support, inpaint_radius, cv2.INPAINT_TELEA)

    row_color, color_report = choose_same_row_color(
        source, all_labels, all_stats, target_label, target_box
    )
    output = source.copy()
    target_roi = output[patch_top:patch_bottom, patch_left:patch_right]
    target_roi[target_support > 0] = repaired[target_support > 0]

    destination = output[patch_top:patch_top + alpha_height, patch_left:patch_left + alpha_width]
    alpha_float = donor_alpha.astype(np.float32)[:, :, None] / 255.0
    foreground = np.asarray(row_color, dtype=np.float32).reshape(1, 1, 3)
    composite = np.rint(
        alpha_float * foreground + (1.0 - alpha_float) * destination.astype(np.float32)
    ).clip(0, 255).astype(np.uint8)
    destination[donor_alpha > 0] = composite[donor_alpha > 0]

    changed = np.any(output != source, axis=2)
    allowed = np.zeros((height, width), dtype=bool)
    allowed[patch_top:patch_bottom, patch_left:patch_right] |= target_support > 0
    allowed[patch_top:patch_top + alpha_height, patch_left:patch_left + alpha_width] |= donor_alpha > 0
    outside_allowed = int(np.count_nonzero(changed & ~allowed))
    sx, sy, sw, sh, _ = donor_box
    donor_changed = int(np.count_nonzero(
        np.any(output[sy:sy + sh, sx:sx + sw] != source[sy:sy + sh, sx:sx + sw], axis=2)
    ))
    target_changed = int(np.count_nonzero(
        changed[patch_top:patch_bottom, patch_left:patch_right]
    ))

    report = {
        "image_size": [width, height],
        "segmentation": {
            "method": "adaptive_gaussian_inverse",
            "block_size": block_size,
            "C": threshold_c,
            "connectivity": 8,
            "connected_components": int(len(all_stats) - 1),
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
            "patch_xyxy": [patch_left, patch_top, patch_right, patch_bottom],
        },
        "row_color_vote": color_report,
        "final_pixel_audit": {
            "changed_pixels": int(np.count_nonzero(changed)),
            "target_region_changed_pixels": target_changed,
            "outside_allowed_mask_pixels": outside_allowed,
            "donor_source_changed_pixels": donor_changed,
            "donor_alpha_overlap_neighbor_pixels": overlap_count,
            "pass": outside_allowed == 0 and donor_changed == 0 and overlap_count == 0 and target_changed > 0,
            "visual_review_required": True,
        },
    }
    if not report["final_pixel_audit"]["pass"]:
        raise RuntimeError("FINAL_PIXEL_AUDIT_FAILED: " + json.dumps(report["final_pixel_audit"]))
    return output, report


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
    )
    ok, output_png = cv2.imencode(".png", output)
    if not ok:
        raise RuntimeError("OUTPUT_ENCODE_FAILED")
    return {
        "output_png": output_png.tobytes(),
        "report_json": json.dumps(report, ensure_ascii=False),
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
