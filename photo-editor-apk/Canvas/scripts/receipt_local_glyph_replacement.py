#!/usr/bin/env python3
"""Reference implementation for the 974x1615 receipt's Total Paid 5 -> 6 edit.

The coordinates are search anchors only. Component boundaries, masks, colors,
and edge coverage are recomputed from the source pixels. The uploaded receipt
is deliberately not stored in this public repository.
"""
from __future__ import annotations

import argparse
import hashlib
import json
from collections import Counter
from pathlib import Path

import cv2
import numpy as np


def component_near(mask, anchor, radius):
    count, labels, stats, centers = cv2.connectedComponentsWithStats(mask, 8)
    ax, ay = anchor
    candidates = []
    for label in range(1, count):
        x, y, w, h, area = map(int, stats[label])
        cx, cy = map(float, centers[label])
        distance = float(np.hypot(cx - ax, cy - ay))
        if distance <= radius and area >= 3 and w >= 2 and h >= 3:
            candidates.append((distance, label, (x, y, w, h, area), (cx, cy)))
    candidates.sort(key=lambda item: item[0])
    if not candidates:
        raise RuntimeError(
            "ANCHOR_COMPONENT_NOT_FOUND: anchor={}, radius={}, components={}".format(
                anchor, radius, count - 1
            )
        )
    if len(candidates) > 1 and candidates[1][0] - candidates[0][0] < 0.25:
        raise RuntimeError("ANCHOR_COMPONENT_AMBIGUOUS: {}".format(candidates[:2]))
    return labels, candidates[0]


def vote_exact_row_color(image, labels, stats, target_box, x_range, target_label):
    """Choose same-row majority color from real glyph pixels; never synthesize RGB."""
    _, target_y, _, target_height, _ = map(int, target_box)
    glyph_cores = []

    def luminance(pixels):
        return cv2.cvtColor(
            pixels.reshape(-1, 1, 3), cv2.COLOR_BGR2GRAY
        ).ravel()

    def darkest_core(pixels, percentile=30):
        values = luminance(pixels)
        ordered = np.sort(values.astype(np.float32))
        position = (len(ordered) - 1) * (percentile / 100.0)
        low = int(np.floor(position))
        high = int(np.ceil(position))
        threshold = ordered[low] + (ordered[high] - ordered[low]) * (position - low)
        return pixels[values <= threshold]

    # Vote once per neighboring glyph, not once per noisy photo pixel.
    # The selected color must still be an existing BGR value from the source.
    for label in range(1, len(stats)):
        if label == target_label:
            continue
        x, y, w, h, _ = map(int, stats[label])
        if not (x_range[0] <= x < x_range[1]) or min(w, h) < 3 or max(w, h) < 8:
            continue

        local_labels = labels[y:y + h, x:x + w]
        local_y, local_x = np.where(local_labels == label)
        if not len(local_x):
            continue
        ys = local_y + y
        xs = local_x + x
        # A neighbor contributes only when its true pixel bbox shares the row:
        # same top edge (within 2 px) and near-identical digit height.
        if abs(y - target_y) > 2 or abs(h - target_height) > 2:
            continue

        pixels = image[ys, xs]
        dark = darkest_core(pixels, 30)
        if not len(dark):
            continue

        unique_colors, frequencies = np.unique(
            dark.reshape(-1, 3), axis=0, return_counts=True
        )
        differences = (
            unique_colors[:, None, :].astype(np.int32) -
            unique_colors[None, :, :].astype(np.int32)
        )
        distances_squared = np.sum(differences * differences, axis=2)
        medoid_costs = distances_squared @ frequencies.astype(np.int64)
        medoid_index = int(np.argmin(medoid_costs))
        glyph_cores.append((
            tuple(map(int, unique_colors[medoid_index])),
            int(len(dark)),
            int(frequencies[medoid_index]),
        ))

    target_x, target_y, target_w, target_h, _ = map(
        int, stats[target_label]
    )
    target_labels = labels[
        target_y:target_y + target_h,
        target_x:target_x + target_w,
    ]
    target_local_y, target_local_x = np.where(target_labels == target_label)
    target_pixels = image[
        target_local_y + target_y,
        target_local_x + target_x,
    ]
    if not len(target_pixels):
        raise RuntimeError("ROW_COLOR_VOTE_EMPTY: target has no source ink pixels")

    if glyph_cores:
        colors = np.asarray([entry[0] for entry in glyph_cores], dtype=np.int32)
        dark_counts = np.asarray([entry[1] for entry in glyph_cores], dtype=np.int64)
        differences = colors[:, None, :] - colors[None, :, :]
        distances_squared = np.sum(differences * differences, axis=2)

        # Match the Kotlin reference: radius 14 in RGB space, majority by
        # independent glyph count, then by the amount of dark-core evidence.
        clusters = [
            np.flatnonzero(distances_squared[index] <= 14 * 14).tolist()
            for index in range(len(glyph_cores))
        ]
        winning_cluster = max(
            clusters,
            key=lambda members: (
                len(members),
                int(dark_counts[members].sum()) if members else 0,
            ),
        )
        required_support = len(glyph_cores) // 2 + 1
    else:
        winning_cluster = []
        required_support = 1
        distances_squared = np.empty((0, 0), dtype=np.int32)

    if glyph_cores and len(winning_cluster) >= required_support:
        selected_index = min(
            winning_cluster,
            key=lambda candidate: int(
                distances_squared[candidate, winning_cluster].sum()
            ),
        )
        selected_color = glyph_cores[selected_index][0]
        method = "same-row glyph majority cluster medoid; actual source pixel"
        color_votes = len(winning_cluster)
    else:
        # No majority among neighboring glyphs: use the target's own darkest
        # real pixel mode as a same-row fallback, never a channel average.
        dark_target = darkest_core(target_pixels, 30)
        colors, frequencies = np.unique(
            dark_target.reshape(-1, 3), axis=0, return_counts=True
        )
        selected_index = int(np.argmax(frequencies))
        selected_color = tuple(map(int, colors[selected_index]))
        method = "target glyph exact-color fallback; actual source pixel"
        color_votes = int(frequencies[selected_index])

    return selected_color, {
        "components": len(glyph_cores),
        "dark_pixels": int(sum(entry[1] for entry in glyph_cores)),
        "unique_actual_colors": len({entry[0] for entry in glyph_cores}),
        "exact_color_votes": color_votes,
        "majority_cluster_glyphs": len(winning_cluster),
        "majority_required_glyphs": required_support,
        "per_glyph_actual_bgr": [list(entry[0]) for entry in glyph_cores],
        "chosen_actual_bgr": list(selected_color),
        "method": method + "; RGB channels are never averaged",
    }

def recover_sample_alpha(image, labels, sample_label, sample_box, radius):
    x, y, w, h, _ = sample_box
    height, width = image.shape[:2]
    left, top = max(0, x - 1), max(0, y - 1)
    right, bottom = min(width, x + w + 1), min(height, y + h + 1)
    crop = image[top:bottom, left:right].copy()
    core = (labels[top:bottom, left:right] == sample_label).astype(np.uint8) * 255
    support = cv2.dilate(core, np.ones((3, 3), np.uint8), iterations=1)
    background = cv2.inpaint(crop, support, radius, cv2.INPAINT_TELEA)

    ink_pixels = crop[core > 0]
    ink_luma = cv2.cvtColor(
        ink_pixels.reshape(-1, 1, 3), cv2.COLOR_BGR2GRAY
    ).ravel()
    darkest = ink_pixels[ink_luma <= np.percentile(ink_luma, 25)]
    if not len(darkest):
        raise RuntimeError("SAMPLE_FOREGROUND_COLOR_EMPTY")
    foreground = np.median(darkest.astype(np.float32), axis=0)

    # I = alpha*F + (1-alpha)*B. Project (B-I) onto the measured (B-F).
    observed = crop.astype(np.float32)
    bg = background.astype(np.float32)
    vector = bg - foreground.reshape(1, 1, 3)
    denom = np.sum(vector * vector, axis=2)
    numer = np.sum((bg - observed) * vector, axis=2)
    alpha = np.zeros(core.shape, dtype=np.float32)
    valid = (support > 0) & (denom > 25)
    alpha[valid] = np.clip(numer[valid] / denom[valid], 0, 1)
    alpha[support == 0] = 0
    alpha_u8 = np.rint(alpha * 255).astype(np.uint8)

    return alpha_u8, {
        "bbox_xywh": [x, y, w, h],
        "core_pixels": int(np.count_nonzero(core)),
        "support_pixels": int(np.count_nonzero(support)),
        "nonzero_alpha_pixels": int(np.count_nonzero(alpha_u8)),
        "foreground_bgr_for_alpha_recovery": np.rint(foreground).astype(int).tolist(),
        "alpha_mean_nonzero": (
            float(alpha_u8[alpha_u8 > 0].mean())
            if np.any(alpha_u8 > 0) else 0.0
        ),
        "alpha_crop_xyxy": [left, top, right, bottom],
    }


def replace_receipt_character(
    source,
    target_anchor=(721.0, 1538.0),
    sample_anchor=(737.5, 1538.0),
    threshold_block=25,
    threshold_c=11,
    anchor_radius=8.0,
    inpaint_radius=2.0,
):
    if threshold_block < 3 or threshold_block % 2 == 0:
        raise ValueError("THRESHOLD_BLOCK_MUST_BE_ODD_AND_GE_3")
    gray = cv2.cvtColor(source, cv2.COLOR_BGR2GRAY)
    binary = cv2.adaptiveThreshold(
        gray, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C,
        cv2.THRESH_BINARY_INV, threshold_block, threshold_c,
    )
    component_labels, target_match = component_near(binary, target_anchor, anchor_radius)
    _, sample_match = component_near(binary, sample_anchor, anchor_radius)
    _, target_label, target_box, target_center = target_match
    _, sample_label, sample_box, sample_center = sample_match
    if target_label == sample_label:
        raise RuntimeError("TARGET_AND_SAMPLE_ARE_SAME_CONNECTED_COMPONENT")
    tx, ty, tw, th, target_area = target_box
    sx, sy, sw, sh, sample_area = sample_box

    if abs(th - sh) > max(1, round(th * 0.08)):
        raise RuntimeError(
            "SAMPLE_HEIGHT_MISMATCH: target={}px sample={}px; no implicit resize".format(th, sh)
        )
    if abs(ty - sy) > 1:
        raise RuntimeError(
            "SAMPLE_BASELINE_MISMATCH: target_top={} sample_top={}".format(ty, sy)
        )

    count, all_labels, all_stats, _ = cv2.connectedComponentsWithStats(binary, 8)
    row_color, color_diag = vote_exact_row_color(
        source,
        all_labels,
        all_stats,
        target_box,
        (max(0, tx - 12 * th), min(source.shape[1], tx + 12 * th)),
        target_label,
    )
    alpha, sample_diag = recover_sample_alpha(
        source, all_labels, sample_label, sample_box, inpaint_radius
    )

    # Align the native sample alpha at the target's pixel-cell origin.
    # Never resize or clip the original glyph; reject any overlap with a
    # different connected component before painting.
    alpha_h, alpha_w = alpha.shape
    dx0, dy0 = tx - 1, ty - 1
    if dx0 < 0 or dy0 < 0 or dx0 + alpha_w > source.shape[1] or dy0 + alpha_h > source.shape[0]:
        raise RuntimeError("DESTINATION_SUPPORT_OUT_OF_BOUNDS")
    destination_labels = all_labels[dy0:dy0 + alpha_h, dx0:dx0 + alpha_w]
    overlap = (alpha > 0) & (destination_labels > 0) & (destination_labels != target_label)
    overlap_count = int(np.count_nonzero(overlap))
    if overlap_count:
        raise RuntimeError(
            "SAMPLE_ALPHA_OVERLAPS_NEIGHBOR_GLYPH_PIXELS: count={}".format(overlap_count)
        )

    # Remove only the old character's component plus a one-pixel edge support.
    target_component = (all_labels == target_label).astype(np.uint8) * 255
    target_support_full = cv2.dilate(
        target_component, np.ones((3, 3), np.uint8), iterations=1
    )
    height, width = source.shape[:2]
    tx0, ty0 = max(0, tx - 1), max(0, ty - 1)
    tx1, ty1 = min(width, tx + tw + 1), min(height, ty + th + 1)
    repair_crop = source[ty0:ty1, tx0:tx1].copy()
    repair_mask = target_support_full[ty0:ty1, tx0:tx1]
    repaired = cv2.inpaint(
        repair_crop, repair_mask, inpaint_radius, cv2.INPAINT_TELEA
    )

    # Keep the sample's native width and height; no resizing or squeezing.

    output = source.copy()
    target_view = output[ty0:ty1, tx0:tx1]
    target_view[repair_mask > 0] = repaired[repair_mask > 0]
    destination = output[dy0:dy0 + alpha_h, dx0:dx0 + alpha_w]
    a = alpha.astype(np.float32)[:, :, None] / 255.0
    foreground = np.asarray(row_color, dtype=np.float32).reshape(1, 1, 3)
    composite = np.rint(
        a * foreground + (1.0 - a) * destination.astype(np.float32)
    ).clip(0, 255).astype(np.uint8)
    destination[alpha > 0] = composite[alpha > 0]

    changed = np.any(output != source, axis=2)
    changed_y, changed_x = np.where(changed)
    allowed = np.zeros((height, width), dtype=bool)
    allowed[ty0:ty1, tx0:tx1] |= repair_mask > 0
    allowed[dy0:dy0 + alpha_h, dx0:dx0 + alpha_w] |= alpha > 0
    collateral = int(np.count_nonzero(changed & ~allowed))
    source_sample_changes = int(np.count_nonzero(
        np.any(output[sy:sy + sh, sx:sx + sw] != source[sy:sy + sh, sx:sx + sw], axis=2)
    ))
    target_region_changes = int(np.count_nonzero(changed[ty0:ty1, tx0:tx1]))

    report = {
        "image_size": [width, height],
        "segmentation": {
            "method": "adaptive_gaussian_inverse",
            "block_size": threshold_block,
            "C": threshold_c,
            "connected_components": count - 1,
        },
        "target_5": {
            "bbox_xywh": [tx, ty, tw, th],
            "ink_pixels": target_area,
            "center": list(target_center),
        },
        "sample_6": {
            "bbox_xywh": [sx, sy, sw, sh],
            "ink_pixels": sample_area,
            "center": list(sample_center),
        },
        "native_size_delta": [sw - tw, sh - th],
        "row_color_vote": color_diag,
        "sample_alpha_recovery": sample_diag,
        "background_repair": {
            "method": "Telea",
            "radius_px": inpaint_radius,
            "target_ink_pixels": int(np.count_nonzero(target_component)),
            "target_mask_plus_1px": int(np.count_nonzero(repair_mask)),
        },
        "final_audit": {
            "changed_pixels": int(np.count_nonzero(changed)),
            "changed_bbox_xyxy": (
                [int(changed_x.min()), int(changed_y.min()),
                 int(changed_x.max() + 1), int(changed_y.max() + 1)]
                if len(changed_x) else None
            ),
            "changes_outside_allowed_masks": collateral,
            "sample_source_changed_pixels": source_sample_changes,
            "donor_alpha_overlap_neighbor_pixels": overlap_count,
            "target_region_changed_pixels": target_region_changes,
            "sample_native_size_preserved": True,
            "pass": collateral == 0 and source_sample_changes == 0 and
                    overlap_count == 0 and target_region_changes > 0,
            "human_visual_review_still_required": True,
        },
    }
    if not report["final_audit"]["pass"]:
        raise RuntimeError("FINAL_PIXEL_AUDIT_FAILED: " + json.dumps(report["final_audit"]))
    return output, report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input", required=True, help="Original user-provided receipt image")
    parser.add_argument("--output", required=True, help="Output PNG path")
    parser.add_argument("--report", help="Optional JSON diagnostics path")
    parser.add_argument("--target-anchor", nargs=2, type=float, default=(721.0, 1538.0))
    parser.add_argument("--sample-anchor", nargs=2, type=float, default=(737.5, 1538.0))
    parser.add_argument("--block-size", type=int, default=25)
    parser.add_argument("--C", type=int, default=11)
    parser.add_argument("--inpaint-radius", type=float, default=2.0)
    args = parser.parse_args()

    image = cv2.imread(args.input, cv2.IMREAD_COLOR)
    if image is None:
        raise SystemExit("INPUT_READ_FAILED: " + args.input)
    result, report = replace_receipt_character(
        image,
        tuple(args.target_anchor),
        tuple(args.sample_anchor),
        args.block_size,
        args.C,
        8.0,
        args.inpaint_radius,
    )
    if not cv2.imwrite(args.output, result):
        raise SystemExit("OUTPUT_WRITE_FAILED: " + args.output)
    report["input_sha256"] = hashlib.sha256(Path(args.input).read_bytes()).hexdigest()
    report["output_path"] = args.output
    rendered = json.dumps(report, ensure_ascii=False, indent=2)
    if args.report:
        Path(args.report).write_text(rendered + "\n", encoding="utf-8")
    print(rendered)


def replace_from_bytes(
    encoded_image,
    target_x,
    target_y,
    sample_x,
    sample_y,
    threshold_block=25,
    threshold_c=11,
    inpaint_radius=2.0,
):
    """Android/Chaquopy entry point using the exact reference implementation."""
    encoded = np.frombuffer(bytes(encoded_image), dtype=np.uint8)
    source = cv2.imdecode(encoded, cv2.IMREAD_COLOR)
    if source is None:
        raise RuntimeError("INPUT_DECODE_FAILED")
    output, report = replace_receipt_character(
        source,
        target_anchor=(float(target_x), float(target_y)),
        sample_anchor=(float(sample_x), float(sample_y)),
        threshold_block=int(threshold_block),
        threshold_c=int(threshold_c),
        anchor_radius=8.0,
        inpaint_radius=float(inpaint_radius),
    )
    ok, output_png = cv2.imencode(".png", output)
    if not ok:
        raise RuntimeError("OUTPUT_ENCODE_FAILED")
    return {
        "output_png": output_png.tobytes(),
        "report_json": json.dumps(report, ensure_ascii=False),
    }


if __name__ == "__main__":
    main()
