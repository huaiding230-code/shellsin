#!/usr/bin/env python3
"""Regression tests for rejecting malformed selected pixel-glyph cells."""

from __future__ import annotations

import importlib.util
import sys
import types
import unittest
from pathlib import Path

import numpy as np

try:
    import cv2  # noqa: F401
except ModuleNotFoundError:
    # Geometry validation is intentionally NumPy-only. The Android runtime
    # supplies OpenCV for rendering; these tests do not render pixels.
    sys.modules["cv2"] = types.ModuleType("cv2")

SCRIPT = Path(__file__).with_name("receipt_local_glyph_replacement.py")
SPEC = importlib.util.spec_from_file_location("receipt_local_glyph_replacement", SCRIPT)
MODULE = importlib.util.module_from_spec(SPEC)
assert SPEC is not None and SPEC.loader is not None
SPEC.loader.exec_module(MODULE)


def make_stats(target_box):
    stats = np.zeros((6, 5), dtype=np.int32)
    tx, ty, tw, th, area = target_box
    stats[1] = [tx, ty, tw, th, area]
    # Four unselected glyphs share the target baseline and form a reliable
    # same-row reference for normal-sized receipt digits.
    stats[2] = [300, 100, 13, 23, 120]
    stats[3] = [350, 100, 15, 23, 150]
    stats[4] = [450, 100, 16, 23, 160]
    stats[5] = [500, 100, 18, 23, 180]
    return stats


def make_target(target_box):
    return {
        "index": 0,
        "request": {"is_vertical": False, "is_digit_target": True},
        "label": 1,
        "box": target_box,
        "row_projection": float(target_box[1] + target_box[3]),
        "row_angle": 0.0,
    }


class DigitTargetGeometryTests(unittest.TestCase):
    def test_normal_same_row_digit_cell_is_accepted(self):
        target_box = (400, 100, 16, 23, 170)
        result = MODULE._validate_batch_digit_target_geometry(
            [make_target(target_box)], make_stats(target_box)
        )
        self.assertEqual("pass", result[0]["status"])
        self.assertGreaterEqual(result[0]["stable_reference_count"], 3)

    def test_merged_multi_digit_cell_is_rejected_before_repair(self):
        target_box = (400, 100, 43, 24, 520)
        with self.assertRaisesRegex(
            RuntimeError, "target_width_suggests_merged_pixel_glyphs"
        ):
            MODULE._validate_batch_digit_target_geometry(
                [make_target(target_box)], make_stats(target_box)
            )

    def test_small_fragment_of_a_digit_is_rejected_before_repair(self):
        target_box = (400, 116, 7, 7, 34)
        with self.assertRaisesRegex(
            RuntimeError, "target_height_inconsistent_with_same_baseline_glyphs"
        ):
            MODULE._validate_batch_digit_target_geometry(
                [make_target(target_box)], make_stats(target_box)
            )


if __name__ == "__main__":
    unittest.main(verbosity=2)
