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

from gpt_reference_receipt_pipeline import replace_batch_from_android_bytes

ROOT = Path(__file__).resolve().parents[1]
IMAGE = ROOT / "testdata" / "regression" / "images" / "user_receipt_5618.png"
FONT_LIBRARY = ROOT / "app" / "src" / "main" / "assets" / "font_library_v3.npz"
EXPECTED_SHA256 = "2ae727cb9c65a085ade94e1896d34df50a84decef52c5b4f02c00c10f7ffb3fa"

REQUESTS = [
    {"name": "Tea Service Fee 2", "target_anchor_xy": [740.5, 1221.5],
     "anchor_radius": 8.0, "replacement": "3", "mode": "native",
     "draw_fallback": True, "allow_cross_row_donor": False},
    {"name": "Tea Service Fee 4", "target_anchor_xy": [754.5, 1221.5],
     "anchor_radius": 8.0, "replacement": "5", "mode": "native",
     "draw_fallback": True, "allow_cross_row_donor": False},
    {"name": "Tea Service Fee first 0", "target_anchor_xy": [770.0, 1220.5],
     "anchor_radius": 8.0, "replacement": "7", "mode": "native",
     "draw_fallback": True, "allow_cross_row_donor": False},
    {"name": "Tea Service Fee second 0", "target_anchor_xy": [784.0, 1220.5],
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

EXPECTED_TARGET_BOXES = [
    [735, 1211, 11, 20],
    [748, 1211, 12, 20],
    [764, 1211, 12, 20],
    [778, 1211, 13, 19],
]


def run(requests: list[dict]) -> tuple[np.ndarray, dict, list[dict]]:
    encoded = IMAGE.read_bytes()
    result = replace_batch_from_android_bytes(
        encoded,
        json.dumps(requests),
        json.dumps(OCR_HINTS),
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

    assert IMAGE.is_file(), f"REAL_RECEIPT_FIXTURE_MISSING: {IMAGE}"
    assert FONT_LIBRARY.is_file() and FONT_LIBRARY.stat().st_size > 0, (
        f"GPT_REFERENCE_FONT_LIBRARY_MISSING: {FONT_LIBRARY}"
    )
    source_bytes = IMAGE.read_bytes()
    actual_sha = hashlib.sha256(source_bytes).hexdigest()
    assert actual_sha == EXPECTED_SHA256, (
        f"REAL_RECEIPT_FIXTURE_HASH_MISMATCH: expected={EXPECTED_SHA256}; actual={actual_sha}"
    )

    forward, report, archives = run(REQUESTS)
    reverse, reverse_report, reverse_archives = run(list(reversed(REQUESTS)))
    original = cv2.imdecode(np.frombuffer(source_bytes, np.uint8), cv2.IMREAD_COLOR)

    assert report["segmentation"] == {
        "method": "adaptive_gaussian_inverse",
        "block_size": 25,
        "C": 11,
        "connectivity": 8,
        "connected_components": report["segmentation"]["connected_components"],
        "scan_count": 1,
    }
    assert report["background_repair"]["repair_pass_count"] == 1
    assert report["target_count"] == 4
    assert report["final_pixel_audit"]["pass"] is True
    assert report["final_pixel_audit"]["outside_allowed_mask_pixels"] == 0
    assert report["final_pixel_audit"]["unselected_neighbor_or_halo_modified_pixels"] == 0
    assert report["final_pixel_audit"]["donor_source_modified_pixels"] == 0
    assert [target["target_bbox_xywh"] for target in report["targets"]] == EXPECTED_TARGET_BOXES
    assert len(archives) == 4
    assert all(len(item["source_component_mask_base64"]) > 0 for item in archives)
    assert all(len(item["source_edge_alpha_base64"]) > 0 for item in archives)
    assert [item["target_bbox_xywh"] for item in archives] == EXPECTED_TARGET_BOXES

    assert np.array_equal(forward, reverse), "GPT_BATCH_FORWARD_REVERSE_PIXEL_MISMATCH"
    assert reverse_report["final_pixel_audit"]["pass"] is True
    assert reverse_report["final_pixel_audit"]["outside_allowed_mask_pixels"] == 0
    assert reverse_report["final_pixel_audit"]["unselected_neighbor_or_halo_modified_pixels"] == 0
    assert reverse_report["final_pixel_audit"]["donor_source_modified_pixels"] == 0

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
        "result": "PASS",
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
