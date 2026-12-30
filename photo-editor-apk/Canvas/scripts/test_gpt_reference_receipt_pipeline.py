#!/usr/bin/env python3
"""Real-photo regression for the GPT reference receipt replacement engine.

This test checks pixel segmentation, batch order invariance, donor preservation,
the shared background repair and the immutable-source glyph archives. Android
instrumentation separately runs PaddleOCR on the final rendered output and
requires exact character equality before committing an edit.
"""
from __future__ import annotations

import json
from pathlib import Path

import cv2
import numpy as np

from gpt_reference_receipt_pipeline import (
    Glyph,
    audit_overlay_composite,
    clip_overlay_alpha_to_protected_glyphs,
    composite_overlay_pixels,
    native_pixel_donor_fit_is_unsafe,
    protected_glyph_component_labels,
    prepare_reference_image_from_android,
    resolve_component,
    render_sdf,
    replace_batch_from_android_bytes,
    signed_distance,
    single_document_shape_donor_is_reliable,
    target_cell_geometry,
    _font_fitted_glyph_model,
)

ROOT = Path(__file__).resolve().parents[1]
IMAGE = ROOT / "testdata" / "regression" / "images" / "user_receipt_5618.png"
FONT_LIBRARY = ROOT / "app" / "src" / "main" / "assets" / "font_library_v3.npz"
EXPECTED_SHA256 = "2ae727cb9c65a085ade94e1896d34df50a84decef52c5b4f02c00c10f7ffb3fa"

REQUESTS = [
    {"name": "Tea Service Fee 2", "source": "2", "target_anchor_xy": [740.5, 1221.5],
     "anchor_radius": 8.0, "replacement": "3", "mode": "native",
     "draw_fallback": True, "allow_cross_row_donor": False},
    {"name": "Tea Service Fee 4", "source": "4", "target_anchor_xy": [754.5, 1221.5],
     "anchor_radius": 8.0, "replacement": "5", "mode": "native",
     "draw_fallback": True, "allow_cross_row_donor": False},
    {"name": "Tea Service Fee first 0", "source": "0", "target_anchor_xy": [770.0, 1220.5],
     "anchor_radius": 8.0, "replacement": "7", "mode": "native",
     "draw_fallback": True, "allow_cross_row_donor": False},
    {"name": "Tea Service Fee second 0", "source": "0", "target_anchor_xy": [784.0, 1220.5],
     "anchor_radius": 8.0, "replacement": "9", "mode": "native",
     "draw_fallback": True, "allow_cross_row_donor": False},
]

# These are character-centre anchors from the fixture's independent OCR
# reference. They provide semantic donor labels only; GPT's binary connected
# components own all target/donor boxes and rendering geometry.
OCR_HINTS = [
    {"text": "2", "anchor_xy": [740.5, 1221.5], "confidence": 0.99, "selected": True},
    {"text": "4", "anchor_xy": [754.5, 1221.5], "confidence": 0.99, "selected": True},
    {"text": "0", "anchor_xy": [770.0, 1220.5], "confidence": 0.99, "selected": True},
    {"text": "0", "anchor_xy": [784.0, 1220.5], "confidence": 0.99, "selected": True},
    {"text": "3", "anchor_xy": [560.5, 1294.0], "confidence": 0.98},
    {"text": "4", "anchor_xy": [606.5, 202.5], "confidence": 0.98},
    {"text": "9", "anchor_xy": [620.5, 202.0], "confidence": 0.98},
    {"text": "2", "anchor_xy": [606.5, 172.0], "confidence": 0.98},
    {"text": "9", "anchor_xy": [619.5, 172.0], "confidence": 0.98},
    {"text": "6", "anchor_xy": [609.5, 265.5], "confidence": 0.98},
    {"text": "8", "anchor_xy": [623.5, 265.5], "confidence": 0.98},
    {"text": "7", "anchor_xy": [623.5, 297.5], "confidence": 0.98},
    {"text": "8", "anchor_xy": [638.5, 297.5], "confidence": 0.98},
    {"text": "5", "anchor_xy": [721.0, 1538.0], "confidence": 0.98},
    {"text": "6", "anchor_xy": [737.5, 1538.0], "confidence": 0.98},
    {"text": "3", "anchor_xy": [746.0, 1331.5], "confidence": 0.98},
    {"text": "9", "anchor_xy": [762.0, 1331.5], "confidence": 0.98},
    {"text": "0", "anchor_xy": [668.0, 1062.5], "confidence": 0.98},
    {"text": "8", "anchor_xy": [682.5, 1062.0], "confidence": 0.98},
    {"text": "3", "anchor_xy": [766.0, 1494.0], "confidence": 0.98},
    {"text": "7", "anchor_xy": [781.0, 1494.0], "confidence": 0.98},
    {"text": "1", "anchor_xy": [794.0, 1450.5], "confidence": 0.98},
    {"text": "7", "anchor_xy": [809.0, 1450.5], "confidence": 0.98},
    {"text": "5", "anchor_xy": [758.0, 1293.0], "confidence": 0.98},
    {"text": "0", "anchor_xy": [817.0, 1292.5], "confidence": 0.98},
    {"text": "7", "anchor_xy": [733.5, 298.5], "confidence": 0.98},
    {"text": "9", "anchor_xy": [727.5, 171.0], "confidence": 0.98},
]

# OCR semantics for the Android-reported 10320.00 row. The selected pixel
# components are still resolved from the original full-resolution scan; these
# hints only bind the expected source character to each exact anchor.
OCR_HINTS.extend([
    {"text": "1", "anchor_xy": [717.58, 500.50], "confidence": 0.99, "selected": True},
    {"text": "0", "anchor_xy": [734.01, 500.50], "confidence": 0.99, "selected": True},
    {"text": "3", "anchor_xy": [747.70, 500.50], "confidence": 0.99, "selected": True},
    {"text": "2", "anchor_xy": [761.39, 500.50], "confidence": 0.99, "selected": True},
])

EXPECTED_TARGET_BOXES = [
    [735, 1211, 11, 20],
    [748, 1211, 12, 20],
    [764, 1211, 12, 20],
    [778, 1211, 13, 19],
]

# Reproduce the user's latest real-photo failure at the 10320.00 amount row:
# select the first four glyphs and replace 1032 -> 7789. Coordinates are copied
# from the Android pixel-component/anchor diagnostics, not synthetic geometry.
USER_FAILURE_REPRODUCTION_REQUESTS = [
    {"name": "Amount 10320 first digit", "source": "1",
     "target_anchor_xy": [717.58, 500.50], "anchor_radius": 9.0,
     "replacement": "7", "mode": "native", "draw_fallback": True,
     "allow_cross_row_donor": False},
    {"name": "Amount 10320 second digit", "source": "0",
     "target_anchor_xy": [734.01, 500.50], "anchor_radius": 9.0,
     "replacement": "7", "mode": "native", "draw_fallback": True,
     "allow_cross_row_donor": False},
    {"name": "Amount 10320 third digit", "source": "3",
     "target_anchor_xy": [747.70, 500.50], "anchor_radius": 9.0,
     "replacement": "8", "mode": "native", "draw_fallback": True,
     "allow_cross_row_donor": False},
    {"name": "Amount 10320 fourth digit", "source": "2",
     "target_anchor_xy": [761.39, 500.50], "anchor_radius": 9.0,
     "replacement": "9", "mode": "native", "draw_fallback": True,
     "allow_cross_row_donor": False},
]


def run(requests: list[dict], ocr_hints: list[dict] | None = None) -> tuple[np.ndarray, dict, list[dict]]:
    encoded = IMAGE.read_bytes()
    result = replace_batch_from_android_bytes(
        encoded,
        json.dumps(requests),
        json.dumps(OCR_HINTS if ocr_hints is None else ocr_hints),
        25,
        11,
        2.0,
        FONT_LIBRARY.read_bytes(),
    )
    image = cv2.imdecode(np.frombuffer(result["output_png"], np.uint8), cv2.IMREAD_COLOR)
    assert image is not None, "GPT_OUTPUT_DECODE_FAILED"
    report = json.loads(result["report_json"])
    archives = json.loads(result["target_geometry_json"])
    return image, report, archives


def main() -> None:
    import hashlib

    # Regression: the photographed watermark's native '1' is 13x33 while
    # the edited date row is 34 px high. A one-pixel correction must keep the
    # real antialiased glyph instead of rebuilding its short top flag through SDF.
    assert not native_pixel_donor_fit_is_unsafe(
        donor_width=13, donor_height=33, target_height=34,
        render_height=34, cell_width=22,
    ), "ONE_PIXEL_NATIVE_DONOR_MUST_REMAIN_NATIVE"
    assert native_pixel_donor_fit_is_unsafe(
        donor_width=13, donor_height=31, target_height=34,
        render_height=34, cell_width=22,
    ), "LARGE_HEIGHT_MISMATCH_MUST_REJECT_NATIVE_DONOR"
    assert native_pixel_donor_fit_is_unsafe(
        donor_width=24, donor_height=33, target_height=34,
        render_height=34, cell_width=22,
    ), "DONOR_MUST_NOT_BE_CLIPPED_BY_MORE_THAN_ONE_PIXEL"

    # The uploaded watermark's failing target had five antialias pixels
    # touching the adjacent hyphen. Clip only that fringe; preserve the solid
    # glyph and all protected source pixels.
    fringe_alpha = np.zeros((5, 7), dtype=np.uint8)
    fringe_alpha[2, 1:6] = [16, 32, 64, 96, 120]
    protected_pixels = np.zeros((12, 12), dtype=bool)
    protected_pixels[4, 3:8] = True
    clipped_alpha, clip_report = clip_overlay_alpha_to_protected_glyphs(
        fringe_alpha, (2, 2), protected_pixels
    )
    assert clip_report["visible_overlap_pixels"] == 5
    assert clip_report["core_overlap_pixels"] == 0
    assert clip_report["clipped_fringe_pixels"] == 5
    assert np.count_nonzero(clipped_alpha) == 0
    solid_alpha = np.zeros((5, 7), dtype=np.uint8)
    solid_alpha[2, 3] = 200
    try:
        clip_overlay_alpha_to_protected_glyphs(
            solid_alpha, (2, 2), protected_pixels
        )
    except RuntimeError as failure:
        assert "TARGET_OVERLAY_SOLID_CORE_COLLIDES_WITH_PROTECTED_GLYPH" in str(failure)
    else:
        raise AssertionError("SOLID_OVERLAP_WITH_PROTECTED_GLYPH_MUST_REMAIN_A_HARD_FAILURE")

    # The reported small-ticket mismatch (foreground 35/37/38 vs final
    # 38/40/41) is the exact expected 250/255 blend over background 188/190/191.
    # It must pass the compositing audit without weakening the one-level pixel gate.
    background = np.asarray([[[188, 190, 191]]], dtype=np.uint8)
    alpha_core = np.asarray([[250]], dtype=np.uint8)
    foreground = [35, 37, 38]
    expected_composite = composite_overlay_pixels(background, alpha_core, foreground)
    assert expected_composite[0, 0].tolist() == [38, 40, 41]
    composite_report = audit_overlay_composite(
        background, expected_composite, alpha_core, foreground
    )
    assert composite_report["composite_max_channel_error"] == 0
    corrupted = expected_composite.copy()
    corrupted[0, 0, 0] += 2
    try:
        audit_overlay_composite(background, corrupted, alpha_core, foreground)
    except RuntimeError as failure:
        assert "FINAL_TARGET_COMPOSITE_MISMATCH" in str(failure)
    else:
        raise AssertionError("COMPOSITE_AUDIT_MUST_REJECT_REAL_PIXEL_MISMATCH")

    # Light-on-dark adaptive thresholding can produce a page-sized connected
    # background component. It must never be considered a protected glyph.
    synthetic_labels = np.zeros((100, 120), dtype=np.int32)
    synthetic_labels[:, :] = 1
    synthetic_labels[35:55, 20:30] = 2
    synthetic_labels[45:49, 34:42] = 3  # short hyphen
    synthetic_stats = np.zeros((4, 5), dtype=np.int32)
    # Sparse foreground area deliberately stays below the 12% image-area
    # threshold, matching the user's full-page component that still had a
    # page-sized bounding box.
    synthetic_stats[1] = [0, 1, 120, 99, 600]
    synthetic_stats[2] = [20, 35, 10, 20, 100]
    synthetic_stats[3] = [34, 45, 8, 4, 32]
    protected_labels, ignored_background = protected_glyph_component_labels(
        synthetic_labels, synthetic_stats
    )
    assert 1 not in protected_labels
    assert 2 in protected_labels and 3 in protected_labels
    assert ignored_background and ignored_background[0]["label"] == 1
    assert ignored_background[0]["area"] < int(120 * 100 * 0.12)

    # Reproduce the reported 974x1615 sparse page-background bbox and area
    # below the 12% component-area gate. It must not become a right neighbor.
    receipt_stats = np.zeros((4, 5), dtype=np.int32)
    receipt_stats[1] = [0, 1, 974, 1611, 80000]
    receipt_stats[2] = [643, 490, 12, 18, 110]
    receipt_stats[3] = [713, 492, 10, 19, 90]
    receipt_target = Glyph("1", 713, 492, 10, 19, 3, 717.16, 501.14)
    receipt_geometry = target_cell_geometry(
        receipt_target, receipt_stats, own_target_labels={3}
    )
    assert receipt_geometry["right_neighbor"] is None, receipt_geometry
    assert receipt_geometry["left_neighbor"]["label"] == 2
    assert receipt_geometry["cell_width"] > 0

    # OCR center can be far from a connected glyph's centroid while the
    # actual foreground is directly under the anchor (e.g. a '1' with a top flag).
    # The mapper must use nearest ink pixels, not centroid distance.
    offset_labels = np.zeros((40, 50), dtype=np.int32)
    offset_labels[10:30, 10] = 1
    offset_labels[29, 11:36] = 1
    offset_y, offset_x = np.nonzero(offset_labels == 1)
    offset_stats = np.zeros((2, 5), dtype=np.int32)
    offset_stats[1] = [10, 10, 26, 20, int(offset_x.size)]
    offset_centers = np.asarray([
        [0.0, 0.0], [float(offset_x.mean()), float(offset_y.mean())]
    ], dtype=np.float64)
    assert np.hypot(offset_centers[1, 0] - 10.0, offset_centers[1, 1] - 10.0) > 10.0
    _, offset_label, _, _ = resolve_component(
        offset_labels, offset_stats, offset_centers, (10.0, 10.0), radius=1.5
    )
    assert offset_label == 1, "OCR_ANCHOR_NEAR_INK_MUST_MAP_WHEN_COMPONENT_CENTROID_IS_FAR"

    # A true one-pixel-wide vertical component is valid text ink, not noise.
    # It must be discoverable from OCR's center, remain protected, and constrain
    # an adjacent replacement cell. This covers narrow receipt digit '1'.
    thin_labels = np.zeros((32, 32), dtype=np.int32)
    thin_labels[6:26, 15] = 1
    thin_stats = np.zeros((2, 5), dtype=np.int32)
    thin_stats[1] = [15, 6, 1, 20, 20]
    thin_centers = np.asarray([[0.0, 0.0], [15.0, 15.5]], dtype=np.float64)
    _, thin_label, thin_box, _ = resolve_component(
        thin_labels, thin_stats, thin_centers, (15.0, 15.5), radius=1.0
    )
    assert thin_label == 1 and thin_box[:4] == (15, 6, 1, 20)
    thin_protected, _ = protected_glyph_component_labels(thin_labels, thin_stats)
    assert 1 in thin_protected, "ONE_PIXEL_DIGIT_MUST_REMAIN_PROTECTED"

    thin_neighbor_stats = np.zeros((3, 5), dtype=np.int32)
    thin_neighbor_stats[1] = [5, 6, 10, 20, 100]
    thin_neighbor_stats[2] = [20, 8, 1, 16, 16]
    thin_target = Glyph("0", 5, 6, 10, 20, 1, 10.0, 16.0)
    thin_geometry = target_cell_geometry(
        thin_target, thin_neighbor_stats, own_target_labels={1}
    )
    assert thin_geometry["right_neighbor"]["label"] == 2, (
        "ONE_PIXEL_DIGIT_MUST_BLOCK_NEIGHBOR_CELL: " + str(thin_geometry)
    )

    # A short hyphen is a real neighboring ink obstacle even though it is much
    # shorter than the digit row; geometry must keep a one-pixel gap from it.
    target_hint = Glyph("6", 20, 35, 10, 20, 2, 25.0, 45.0)
    geometry = target_cell_geometry(
        target_hint, synthetic_stats, own_target_labels={2}
    )
    assert geometry["right_neighbor"]["label"] == 3
    assert geometry["cell_width"] <= 16

    # An exactly grid-aligned rectangular stroke can correctly downsample to
    # only 0/255 coverage: supersampling does not require fractional pixels when
    # every edge lands on a final pixel boundary. Keep that geometry test, but
    # validate actual subpixel coverage on a slanted stroke where edge coverage
    # must cross final-pixel boundaries.
    axis_labels = np.zeros((22, 12), dtype=np.int32)
    axis_labels[2:20, 4:8] = 1
    axis_glyph = Glyph("1", 4, 2, 4, 18, 1, 6.0, 11.0)
    axis_model = signed_distance(axis_labels[2:20, 4:8] > 0)
    axis_alpha, axis_report = render_sdf(
        axis_model, 4, 18, [axis_glyph], axis_labels
    )
    assert axis_report["supersampling_scale"] == 8
    assert axis_alpha.shape == (18, 4)
    assert axis_alpha.dtype == np.uint8

    diagonal_labels = np.zeros((22, 12), dtype=np.int32)
    for row in range(2, 20):
        left = 1 + int(round((row - 2) * 0.35))
        diagonal_labels[row, left:left + 3] = 1
    diagonal_glyph = Glyph("7", 1, 2, 9, 18, 1, 5.5, 11.0)
    diagonal_mask = diagonal_labels[2:20, 1:10] > 0
    diagonal_model = signed_distance(diagonal_mask)
    diagonal_alpha, diagonal_report = render_sdf(
        diagonal_model, 9, 18, [diagonal_glyph], diagonal_labels
    )
    assert diagonal_report["supersampling_scale"] == 8
    edge_pixels = diagonal_alpha[(diagonal_alpha > 0) & (diagonal_alpha < 255)]
    assert edge_pixels.size > 0, "SDF_SLANTED_EDGE_SUBPIXEL_COVERAGE_MISSING"

    unreliable_shape = {
        "donor_stroke": {
            "median": 6.0, "mean": 4.9075,
            "measurement": "skeleton_all_centerline_fallback",
        },
        "target_row_stroke_reference": {"median": 4.0, "mean": 4.0715},
    }
    reliable, quality = single_document_shape_donor_is_reliable(unreliable_shape)
    assert not reliable, "UNRELIABLE_SINGLE_GLYPH_SHAPE_MUST_FALL_BACK_TO_FONT_LIBRARY"
    assert quality["reason"] == "FALLBACK_SKELETON_PROFILE_MISMATCH"

    assert IMAGE.is_file(), f"REAL_RECEIPT_FIXTURE_MISSING: {IMAGE}"
    assert FONT_LIBRARY.is_file() and FONT_LIBRARY.stat().st_size > 0, (
        f"GPT_REFERENCE_FONT_LIBRARY_MISSING: {FONT_LIBRARY}"
    )
    source_bytes = IMAGE.read_bytes()
    actual_sha = hashlib.sha256(source_bytes).hexdigest()
    assert actual_sha == EXPECTED_SHA256, (
        f"REAL_RECEIPT_FIXTURE_HASH_MISMATCH: expected={EXPECTED_SHA256}; actual={actual_sha}"
    )

    # User's real row: 230000 -> 145678. Keep the pre-V5 0.4.4 rendering
    # path; verify only untouched-peer row colour and shared row geometry.
    USER_230000_REQUESTS = [
        {"name": "230000 digit 1", "source": "2", "target_anchor_xy": [622.27, 1062.24],
         "anchor_radius": 9.0, "replacement": "1", "mode": "native",
         "draw_fallback": True, "allow_cross_row_donor": True},
        {"name": "230000 digit 2", "source": "3", "target_anchor_xy": [637.49, 1062.11],
         "anchor_radius": 9.0, "replacement": "4", "mode": "native",
         "draw_fallback": True, "allow_cross_row_donor": True},
        {"name": "230000 digit 3", "source": "0", "target_anchor_xy": [651.98, 1061.98],
         "anchor_radius": 9.0, "replacement": "5", "mode": "native",
         "draw_fallback": True, "allow_cross_row_donor": True},
        {"name": "230000 digit 4", "source": "0", "target_anchor_xy": [666.47, 1061.86],
         "anchor_radius": 9.0, "replacement": "6", "mode": "native",
         "draw_fallback": True, "allow_cross_row_donor": True},
        {"name": "230000 digit 5", "source": "0", "target_anchor_xy": [680.97, 1061.73],
         "anchor_radius": 9.0, "replacement": "7", "mode": "native",
         "draw_fallback": True, "allow_cross_row_donor": True},
        {"name": "230000 digit 6", "source": "0", "target_anchor_xy": [698.36, 1061.59],
         "anchor_radius": 9.0, "replacement": "8", "mode": "native",
         "draw_fallback": True, "allow_cross_row_donor": True},
    ]
    USER_230000_HINTS = [{**hint, "selected": False} for hint in OCR_HINTS]
    USER_230000_HINTS.extend([
        # Untouched same-row characters provide pixel-derived colour/style
        # evidence. OCR supplies semantic anchors, not glyph geometry.
        {"text": "1", "anchor_xy": [191.0, 1069.0], "confidence": 0.99, "selected": False},
        {"text": "7", "anchor_xy": [223.5, 1068.5], "confidence": 0.99, "selected": False},
        {"text": "4", "anchor_xy": [735.5, 1063.5], "confidence": 0.99, "selected": False},
        {"text": "6", "anchor_xy": [749.0, 1063.5], "confidence": 0.99, "selected": False},
        # Additional untouched same-document glyphs provide row evidence;
        # OCR only locates them.
        {"text": "1", "anchor_xy": [631.5, 1294.0], "confidence": 0.99, "selected": False},
        {"text": "5", "anchor_xy": [758.0, 1293.0], "confidence": 0.99, "selected": False},
        {"text": "6", "anchor_xy": [649.0, 1332.0], "confidence": 0.99, "selected": False},
        {"text": "8", "anchor_xy": [646.0, 1294.0], "confidence": 0.99, "selected": False},
        {"text": "2", "anchor_xy": [622.27, 1062.24], "confidence": 0.99, "selected": True},
        {"text": "3", "anchor_xy": [637.49, 1062.11], "confidence": 0.99, "selected": True},
        {"text": "0", "anchor_xy": [651.98, 1061.98], "confidence": 0.99, "selected": True},
        {"text": "0", "anchor_xy": [666.47, 1061.86], "confidence": 0.99, "selected": True},
        {"text": "0", "anchor_xy": [680.97, 1061.73], "confidence": 0.99, "selected": True},
        {"text": "0", "anchor_xy": [698.36, 1061.59], "confidence": 0.99, "selected": True},
    ])
    # Run the complete 0-9 synthesis/render matrix BEFORE any batch assertion.
    # Each digit is isolated so one failed target cannot hide the remaining nine.
    original = cv2.imdecode(np.frombuffer(source_bytes, np.uint8), cv2.IMREAD_COLOR)
    digit_prepared = prepare_reference_image_from_android(
        original, USER_230000_HINTS, actual_sha, 25, 11
    )
    selected_digit_targets = [
        glyph for glyph in digit_prepared["inventory"]
        if glyph.char == "2" and getattr(glyph, "_selected", False)
    ]
    if not selected_digit_targets:
        selected_digit_targets = [
            glyph for glyph in digit_prepared["inventory"] if glyph.char == "2"
        ]
    if not selected_digit_targets:
        raise RuntimeError(
            "ALL_DIGIT_MATRIX_REFERENCE_TARGET_2_NOT_FOUND: " +
            json.dumps([
                {"char":glyph.char,"box":list(glyph.box),"center":[glyph.cx,glyph.cy]}
                for glyph in digit_prepared["inventory"]
            ], ensure_ascii=False)
        )
    digit_reference_target = min(
        selected_digit_targets,
        key=lambda glyph: abs(glyph.cx - 629.0) + abs(glyph.cy - 1062.0),
    )
    digit_style_refs = [
        glyph for glyph in digit_prepared["inventory"]
        if glyph.char.isascii() and glyph.char.isalnum()
        and abs(glyph.baseline - digit_reference_target.baseline) <= 2.2
        and abs(glyph.h - digit_reference_target.h) <= 2.0
    ]
    if len(digit_style_refs) < 3:
        digit_style_refs = [digit_reference_target]
    digit_render_height = int(round(np.median([g.h for g in digit_style_refs])))
    digit_max_width = 24
    digit_sparse_outputs = ["1", "4", "5", "6", "7", "8"]
    font_bytes = FONT_LIBRARY.read_bytes()
    # Select the shared row family using digit 1 when it is among the
    # requested outputs; it is the most topology-sensitive digit and must pass
    # before the remaining digits are locked to that same family.
    shared_probe_digit = "1" if "1" in digit_sparse_outputs else digit_sparse_outputs[0]
    shared_probe_model, shared_probe_aspect, shared_probe_fit = _font_fitted_glyph_model(
        shared_probe_digit,
        digit_reference_target,
        digit_prepared["inventory"],
        digit_prepared["binary"],
        digit_prepared["labels"],
        font_bytes,
        max_cell_width=digit_max_width,
        shared_sparse_characters=digit_sparse_outputs,
        stroke_reference_glyphs=digit_style_refs,
        target_render_height=digit_render_height,
    )
    shared_probe_candidate = (shared_probe_fit.get("selected_candidates") or [None])[0]
    if not shared_probe_candidate:
        raise RuntimeError(
            "ALL_DIGIT_MATRIX_SHARED_FAMILY_PROBE_FAILED: " +
            json.dumps(shared_probe_fit, ensure_ascii=False)
        )
    shared_font_index = int(shared_probe_candidate["font_index"])
    shared_font_family = str(
        (shared_probe_fit.get("target_shape_selection") or {}).get(
            "selected_font_family", ""
        )
    )
    if not shared_font_family:
        raise RuntimeError(
            "ALL_DIGIT_MATRIX_SHARED_FAMILY_NAME_MISSING: " +
            json.dumps(shared_probe_fit, ensure_ascii=False)
        )
    digit_selector_audit = {}
    digit_render_failures = {}
    for digit in "0123456789":
        digit_fit = None
        digit_model = None
        digit_aspect = None
        digit_alpha = None
        digit_stroke = None
        try:
            if digit == shared_probe_digit:
                digit_model, digit_aspect, digit_fit = (
                    shared_probe_model, shared_probe_aspect, shared_probe_fit
                )
            else:
                digit_model, digit_aspect, digit_fit = _font_fitted_glyph_model(
                    digit,
                    digit_reference_target,
                    digit_prepared["inventory"],
                    digit_prepared["binary"],
                    digit_prepared["labels"],
                    font_bytes,
                    max_cell_width=digit_max_width,
                    shared_font_index=shared_font_index,
                    shared_sparse_characters=digit_sparse_outputs,
                    stroke_reference_glyphs=digit_style_refs,
                    target_render_height=digit_render_height,
                )
            natural_width = max(5, int(round(digit_render_height * digit_aspect)))
            digit_alpha, digit_stroke = render_sdf(
                digit_model,
                natural_width,
                digit_render_height,
                digit_style_refs,
                digit_prepared["labels"],
            )
            selection = digit_fit.get("target_shape_selection") or {}
            assert digit_model.ndim == 2 and digit_model.size > 0
            assert 0.0 < digit_aspect <= 1.5
            assert selection.get("method") == "one_shared_digit_selector_0_to_9", (
                f"DIGIT_SELECTOR_NOT_SHARED_FOR_{digit}: " + json.dumps(selection)
            )
            assert selection.get("character") == digit
            assert selection.get("selected_font_family") == shared_font_family, (
                f"DIGIT_FAMILY_MISMATCH_FOR_{digit}: expected={shared_font_family!r} "
                + json.dumps(selection, ensure_ascii=False)
            )
            assert selection.get("connected_components") == 1, (
                f"DIGIT_GLYPH_TOPOLOGY_INVALID_{digit}: " + json.dumps(selection)
            )
            assert natural_width <= digit_max_width
            assert digit_stroke.get("current_phase_pass") is True, (
                f"DIGIT_RENDER_STROKE_STYLE_FAILED_{digit}: " + json.dumps(digit_stroke)
            )
            digit_selector_audit[digit] = {
                "font": selection.get("selected_style_name"),
                "family": selection.get("selected_font_family"),
                "width_px": natural_width,
                "selector_rendered_stroke_errors": selection.get("rendered_stroke_errors"),
                "current_phase_pass": digit_stroke.get("current_phase_pass") is True,
                "final_render_stroke_errors": digit_stroke.get("final_stroke_errors_px"),
                "final_precision_pass": digit_stroke.get("final_precision_pass") is True,
                "render_alpha_nonzero": int(np.count_nonzero(digit_alpha)),
                "result": (
                    "PASS_FINAL_PRECISION"
                    if digit_stroke.get("final_precision_pass") is True
                    else "PASS_CURRENT_PHASE_ONLY"
                ),
            }
        except Exception as failure:
            selection = (
                (digit_fit or {}).get("target_shape_selection") or {}
                if isinstance(digit_fit, dict) else {}
            )
            digit_render_failures[digit] = str(failure)
            digit_selector_audit[digit] = {
                "result": "FAIL",
                "reason": str(failure),
                "target_shape_selection": selection,
                "selected_candidates": (
                    (digit_fit or {}).get("selected_candidates", [])
                    if isinstance(digit_fit, dict) else []
                ),
                "render_height_px": digit_render_height,
                "natural_width_px": (
                    max(5, int(round(digit_render_height * digit_aspect)))
                    if digit_aspect is not None else None
                ),
                "final_render_audit": (
                    digit_stroke if isinstance(digit_stroke, dict) else None
                ),
            }
    print(json.dumps({
        "all_digit_render_matrix": digit_selector_audit,
        "failed_digits": digit_render_failures,
        "shared_row_font_family": shared_font_family,
        "shared_row_font_index": shared_font_index,
        "current_phase_required_px": "<0.1",
        "final_precision_target_px": "<0.01",
        "final_precision_pass_count": sum(
            1 for item in digit_selector_audit.values()
            if item.get("final_precision_pass") is True
        ),
        "digit_count": len(digit_selector_audit),
        "result_scope": "CURRENT_PHASE_ONLY_UNLESS_EVERY_DIGIT_REACHES_FINAL_PRECISION",
    }, ensure_ascii=False, indent=2))
    user_output, user_report, user_archives = run(USER_230000_REQUESTS, USER_230000_HINTS)
    assert user_report["algorithm"] == "gpt_independent_reference_v4_android_port_plus_01_exact_native_5_6", (
        "USER_230000_BATCH_MUST_REMAIN_ON_PRE_V5_RENDERER: "
        + str(user_report.get("algorithm"))
    )
    colour = user_report["color_vote"]
    # All six glyphs in 230000 are selected. Only two other same-baseline
    # glyphs remain in this row; the 1997 text is baseline-shifted, and the
    # right-side 460000 amount has different local illumination. In this
    # fixture, using those as the row color would shift the edited 230000 row.
    # The correct fallback is the six selected glyphs' ORIGINAL centerline
    # pixels, measured before any edits are composited.
    assert colour["colour_reference_scope"] == "selected_target_centerlines_fallback", (
        "USER_230000_COLOR_SCOPE_MUST_REFLECT_AVAILABLE_UNTOUCHED_PIXELS: "
        + json.dumps(colour)
    )
    assert colour["candidate_count"] == 6
    assert colour["all_candidates_are_original_source_colors"] is True
    target_source_boxes = {tuple(item["target_bbox_xywh"]) for item in user_archives}
    sampled_source_boxes = {
        tuple(item["bbox_xywh"]) for item in colour["per_glyph_evidence"]
    }
    assert sampled_source_boxes == target_source_boxes, (
        "USER_230000_COLOR_FALLBACK_MUST_USE_ALL_AND_ONLY_ORIGINAL_TARGET_GLYPHS: "
        + json.dumps({
            "expected": sorted(target_source_boxes),
            "actual": sorted(sampled_source_boxes),
        })
    )
    chosen_bgr = tuple(map(int, colour["chosen_bgr"]))
    source_glyph_medoids = {
        tuple(map(int, item["centerline_medoid_bgr"]))
        for item in colour["per_glyph_evidence"]
    }
    assert chosen_bgr in source_glyph_medoids, (
        "USER_230000_COLOR_MUST_BE_AN_EXACT_SOURCE_GLYPH_PIXEL_COLOR: "
        + json.dumps(colour)
    )
    pooled_median = np.asarray(
        colour["pooled_centerline_median_bgr"], dtype=np.float32
    )
    assert float(np.linalg.norm(
        np.asarray(chosen_bgr, dtype=np.float32) - pooled_median
    )) <= 2.0, (
        "USER_230000_COLOR_MEDOID_TOO_FAR_FROM_ORIGINAL_ROW_MEDIAN: "
        + json.dumps(colour)
    )
    rendered_boxes = [item["rendered_bbox_xywh"] for item in user_report["targets"]]
    assert len(rendered_boxes) == 6
    # Verify the actual shared rendering baseline, not the last visible ink
    # row. Different glyph contours may or may not touch the baseline pixel.
    shared_baselines = {
        int(item["render_report"]["shared_render_baseline_y"])
        for item in user_report["targets"]
    }
    shared_heights = {
        int(item["render_report"]["shared_render_height_px"])
        for item in user_report["targets"]
    }
    assert shared_baselines == {1073}, (
        "USER_230000_OUTPUTS_MUST_SHARE_EXACT_RENDER_BASELINE: "
        + json.dumps({
            "baselines": sorted(shared_baselines),
            "rendered_ink_boxes": rendered_boxes,
        })
    )
    assert shared_heights == {21}, (
        "USER_230000_OUTPUTS_MUST_SHARE_EXACT_RENDER_HEIGHT: "
        + json.dumps({
            "heights": sorted(shared_heights),
            "rendered_ink_boxes": rendered_boxes,
        })
    )
    for box in rendered_boxes:
        ink_top, ink_bottom = int(box[1]), int(box[1] + box[3])
        assert ink_top >= 1073 - 21 - 1 and ink_bottom <= 1073 + 1, (
            "USER_230000_GLYPH_INK_OUTSIDE_SHARED_RENDER_BAND: "
            + json.dumps({"box": box, "baseline_y": 1073, "height": 21})
        )
    assert len(user_archives) == 6
    assert user_report["final_pixel_audit"]["pass"] is True
    assert user_report["final_pixel_audit"]["outside_allowed_pixels"] == 0
    assert user_report["final_pixel_audit"]["donor_source_changed_pixels"] == 0

    # Sparse generated digits in this real receipt row must use the same
    # dynamically selected font style, weight transform, and slant.
    synthesized_user_targets = [
        item for item in user_report["targets"]
        if item.get("render_mode") == "fitted_font_library_sdf_row_style_v5"
    ]
    assert {str(item.get("replacement")) for item in synthesized_user_targets} == {"1", "5", "8"}, (
        "USER_230000_SPARSE_SYNTHESIS_TARGET_SET_CHANGED: "
        + json.dumps([item.get("replacement") for item in synthesized_user_targets])
    )
    shared_style_signatures = set()
    for item in synthesized_user_targets:
        shape_source = item.get("render_report", {}).get("shape_source", {})
        style_lock = shape_source.get("shared_row_font_family_fit", {}).get("shared_font_style_lock")
        fit = shape_source.get("font_fit", {})
        chosen = (fit.get("selected_candidates") or [None])[0]
        assert isinstance(style_lock, dict) and chosen is not None, (
            "USER_230000_SHARED_FONT_STYLE_LOCK_MISSING: "
            + json.dumps({"replacement": item.get("replacement"), "shape_source": shape_source}, ensure_ascii=False)
        )
        signature = (
            int(chosen.get("font_index", -1)),
            int(chosen.get("weight", 999)),
            round(float(chosen.get("shear", 999.0)), 9),
        )
        expected_signature = (
            int(style_lock.get("font_index", -2)),
            int(style_lock.get("weight", 998)),
            round(float(style_lock.get("shear", 998.0)), 9),
        )
        assert signature == expected_signature, (
            "USER_230000_FONT_STYLE_LOCK_MISMATCH: "
            + json.dumps({"replacement": item.get("replacement"), "expected": expected_signature, "actual": signature})
        )
        stroke = shape_source.get("row_style_reconstruction", {}).get("stroke_width", {})
        assert stroke.get("current_phase_pass") is True, (
            "USER_230000_SHARED_STYLE_GLYPH_STROKE_FAILED: "
            + json.dumps({"replacement": item.get("replacement"), "stroke": stroke})
        )
        shared_style_signatures.add(signature)
    assert len(shared_style_signatures) == 1, (
        "USER_230000_SYNTHESIZED_DIGITS_MUST_SHARE_EXACT_STYLE_WEIGHT_AND_SLANT: "
        + json.dumps(sorted(shared_style_signatures))
    )

    forward, report, archives = run(REQUESTS)
    reverse, reverse_report, reverse_archives = run(list(reversed(REQUESTS)))
    original = cv2.imdecode(np.frombuffer(source_bytes, np.uint8), cv2.IMREAD_COLOR)

    # Reproduce the exact Android failure anchor from the user's 35x 1->9 log.
    # This runs the same full-resolution scan + semantic-anchor mapping adapter
    # on the immutable real receipt fixture, with the production 10px radius.
    failed_anchor_scan = prepare_reference_image_from_android(
        original,
        [{
            "id": 635,
            "text": "1",
            "anchor_xy": [546.0, 725.5],
            "confidence": 0.99,
            "selected": True,
        }],
        actual_sha,
        25,
        11,
    )
    mapped_failed_anchor = [
        glyph for glyph in failed_anchor_scan["inventory"]
        if getattr(glyph, "_selected", False)
    ]
    assert len(mapped_failed_anchor) == 1, (
        "REAL_RECEIPT_REPORTED_ONE_ANCHOR_MUST_MAP_EXACTLY_ONCE: "
        + json.dumps([g.__dict__ for g in mapped_failed_anchor], ensure_ascii=False)
    )
    assert mapped_failed_anchor[0].char == "1"

    # The production request path previously sent radius=8 even though the
    # preliminary semantic inventory used radius=10. Exercise the exact same
    # failing anchor through the complete renderer with that old caller value;
    # the Android adapter must clamp both mapping stages to the same 10px floor.
    logged_anchor_request = [{
        "name": "Logged 1 to 9 anchor radius regression",
        "source": "1",
        "target_anchor_xy": [546.0, 725.5],
        "anchor_radius": 8.0,
        "replacement": "9",
        "mode": "native",
        "draw_fallback": True,
        "allow_cross_row_donor": True,
    }]
    # The real app always sends the complete OCR inventory as reference hints.
    # Keep those peer glyphs available to fit the '9' style; mark only the
    # logged failing '1' as selected. Passing only one hint here incorrectly
    # deprived the font fitter of the surrounding receipt's measured typeface.
    logged_anchor_hints = [
        {**hint, "selected": False} for hint in OCR_HINTS
    ] + [{
        "id": 635,
        "text": "1",
        "anchor_xy": [546.0, 725.5],
        "confidence": 0.99,
        "selected": True,
    }]
    logged_anchor_result = replace_batch_from_android_bytes(
        source_bytes,
        json.dumps(logged_anchor_request),
        json.dumps(logged_anchor_hints),
        25,
        11,
        2.0,
        FONT_LIBRARY.read_bytes(),
    )
    logged_anchor_image = cv2.imdecode(
        np.frombuffer(logged_anchor_result["output_png"], np.uint8), cv2.IMREAD_COLOR
    )
    logged_anchor_report = json.loads(logged_anchor_result["report_json"])
    logged_anchor_archives = json.loads(logged_anchor_result["target_geometry_json"])
    assert logged_anchor_image is not None, "LOGGED_ANCHOR_RENDER_OUTPUT_DECODE_FAILED"
    assert logged_anchor_report["target_count"] == 1
    assert logged_anchor_report["final_pixel_audit"]["pass"] is True
    assert logged_anchor_report["final_pixel_audit"]["outside_allowed_pixels"] == 0
    assert logged_anchor_report["final_pixel_audit"]["donor_source_changed_pixels"] == 0
    assert len(logged_anchor_archives) == 1
    assert np.any(logged_anchor_image != original), "LOGGED_ANCHOR_RENDER_NO_PIXELS_CHANGED"
    logged_render = logged_anchor_report["targets"][0]["render_report"]
    logged_shape_source = logged_render.get("shape_source", {})
    if logged_shape_source.get("method") == "licensed_multi_style_font_library_fit_to_same_image_glyphs":
        font_fit = logged_shape_source.get("font_fit", {})
        assert font_fit.get("training_glyph_samples", 0) >= 6, (
            "LOGGED_ANCHOR_FONT_FIT_MUST_USE_FULL_IMAGE_PEER_SAMPLES: " + json.dumps(font_fit)
        )
        assert font_fit.get("training_char_types", 0) >= 3, (
            "LOGGED_ANCHOR_FONT_FIT_MUST_USE_THREE_DIGIT_TYPES: " + json.dumps(font_fit)
        )


    # Actual same-photo failure reproduction using the Android-reported anchors.
    reproduction_image, reproduction_report, reproduction_archives = run(
        USER_FAILURE_REPRODUCTION_REQUESTS
    )
    assert reproduction_report["target_count"] == 4
    assert reproduction_report["final_pixel_audit"]["pass"] is True
    assert reproduction_report["final_pixel_audit"]["outside_allowed_pixels"] == 0
    assert reproduction_report["final_pixel_audit"]["donor_source_changed_pixels"] == 0
    assert len(reproduction_archives) == 4
    assert np.any(reproduction_image != original), "USER_FAILURE_REPRODUCTION_NO_PIXELS_CHANGED"
    synthesized_targets = [
        item for item in reproduction_report["targets"]
        if item.get("render_mode") == "fitted_font_library_sdf_row_style_v5"
    ]
    synthesized_fits = [
        item.get("render_report", {}).get("shape_source", {}).get("font_fit", {})
        for item in synthesized_targets
    ]
    if len(synthesized_fits) > 1:
        family_indexes = {
            fit.get("shared_row_font_family", {}).get("font_index")
            for fit in synthesized_fits
        }
        assert len(family_indexes) == 1 and None not in family_indexes, (
            "SPARSE_ROW_SYNTHESIS_MUST_USE_ONE_FONT_FAMILY: " +
            json.dumps(family_indexes, ensure_ascii=False)
        )
        rendered_boxes = [item["rendered_bbox_xywh"] for item in synthesized_targets]
        assert len({box[3] for box in rendered_boxes}) == 1, (
            "SPARSE_ROW_SYNTHESIS_CAP_HEIGHT_MUST_BE_SHARED: " + json.dumps(rendered_boxes)
        )
        assert len({box[1] + box[3] for box in rendered_boxes}) == 1, (
            "SPARSE_ROW_SYNTHESIS_BASELINE_MUST_BE_SHARED: " + json.dumps(rendered_boxes)
        )

    assert report["algorithm"] == "gpt_independent_reference_v4_android_port_plus_01_exact_native_5_6"
    if report["target_count"] > 1:
        colour = report["color_vote"]
        assert colour["colour_reference_scope"] == "selected_target_centerlines_fallback", (
            "FULLY_SELECTED_ROW_MUST_USE_ORIGINAL_SELECTED_GLYPH_CENTERLINES: "
            + json.dumps(colour, ensure_ascii=False)
        )
        assert colour["candidate_count"] == report["target_count"]
        assert colour["all_candidates_are_original_source_colors"] is True
        sampled_source_boxes = {
            tuple(item["bbox_xywh"]) for item in colour["per_glyph_evidence"]
        }
        target_source_boxes = {
            tuple(item["target_bbox_xywh"]) for item in archives
        }
        assert sampled_source_boxes == target_source_boxes, (
            "FULLY_SELECTED_ROW_COLOR_MUST_USE_ALL_AND_ONLY_ORIGINAL_TARGETS: "
            + json.dumps({
                "sampled": sorted(sampled_source_boxes),
                "targets": sorted(target_source_boxes),
            })
        )
    assert report["segmentation"]["scan_count"] == 1
    assert report["segmentation"]["block_size"] == 25
    assert report["segmentation"]["C"] == 11
    assert report["background_repair"]["repair_pass_count"] == 1
    assert report["target_count"] == 4
    assert report["final_pixel_audit"]["pass"] is True
    assert report["final_pixel_audit"]["outside_allowed_pixels"] == 0
    assert report["final_pixel_audit"]["donor_source_changed_pixels"] == 0
    assert all(value > 0 for value in report["final_pixel_audit"]["target_changed_pixels"])
    assert report["strict_ocr_pending"] is True
    assert [target["target_bbox_xywh"] for target in report["targets"]] == EXPECTED_TARGET_BOXES
    assert len(archives) == 4
    assert all(len(item["source_component_mask_base64"]) > 0 for item in archives)
    assert all(len(item["source_edge_alpha_base64"]) > 0 for item in archives)
    assert [item["target_bbox_xywh"] for item in archives] == EXPECTED_TARGET_BOXES

    assert np.array_equal(forward, reverse), "GPT_BATCH_FORWARD_REVERSE_PIXEL_MISMATCH"
    assert reverse_report["final_pixel_audit"]["pass"] is True
    assert reverse_report["final_pixel_audit"]["outside_allowed_pixels"] == 0
    assert reverse_report["final_pixel_audit"]["donor_source_changed_pixels"] == 0

    changed = np.any(forward != original, axis=2)
    assert int(changed.sum()) == report["final_pixel_audit"]["changed_pixels"]
    print(json.dumps({
        "fixture_sha256": actual_sha,
        "segmentation": report["segmentation"],
        "repair": report["background_repair"],
        "target_boxes": EXPECTED_TARGET_BOXES,
        "rendered_boxes": [item["rendered_bbox_xywh"] for item in report["targets"]],
        "changed_pixels": int(changed.sum()),
        "pixel_audit": report["final_pixel_audit"],
        "forward_reverse_pixel_identical": True,
        "source_archives": len(archives),
        "all_digit_render_matrix": digit_selector_audit,
        "user_failure_reproduction": {
            "operation": "1032 -> 7789",
            "source_anchors": [request["target_anchor_xy"] for request in USER_FAILURE_REPRODUCTION_REQUESTS],
            "target_count": reproduction_report["target_count"],
            "target_boxes": [item["target_bbox_xywh"] for item in reproduction_archives],
            "rendered_boxes": [item["rendered_bbox_xywh"] for item in reproduction_report["targets"]],
            "pixel_audit": reproduction_report["final_pixel_audit"],
            "result": "PASS",
        },
        "result": "PASS_CURRENT_PHASE_ONLY",
    }, ensure_ascii=False, indent=2))

    if digit_render_failures:
        raise RuntimeError(
            "ALL_DIGIT_RENDER_MATRIX_FAILED_AFTER_PRODUCTION_BATCH: " +
            json.dumps({
                "shared_row_font_family": shared_font_family,
                "failed_digits": digit_render_failures,
                "production_batch": "COMPLETED",
            }, ensure_ascii=False)
        )


if __name__ == "__main__":
    main()
