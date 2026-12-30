#!/usr/bin/env python3
"""Regression tests for the APK's Chaquopy pixel-binding adapter."""
from __future__ import annotations

import sys
import unittest
from dataclasses import dataclass
from pathlib import Path
from types import SimpleNamespace

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gpt_android_reference_adapter as adapter


class FakeRedrawError(RuntimeError):
    pass


@dataclass
class FakeGlyph:
    char: str
    x: int
    y: int
    w: int
    h: int
    label: int
    cx: float
    cy: float

    @property
    def box(self):
        return self.x, self.y, self.w, self.h


class FakeEngine:
    RedrawError = FakeRedrawError

    def __init__(self, error_code="PIXEL_COMPONENT_AMBIGUOUS"):
        self.error_code = error_code
        self.fragment_merge_called = False
        self.fragment_seed_labels = []

    def _gray(self, image):
        return cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)

    def _infer_polarity(self, gray, hints):
        return "dark_on_light", {"method": "test_fixture"}

    def _threshold_and_components(self, image, polarity):
        gray = self._gray(image)
        binary = cv2.adaptiveThreshold(
            gray, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C,
            cv2.THRESH_BINARY_INV, 25, 11,
        )
        count, labels, stats, centers = cv2.connectedComponentsWithStats(binary, 8)
        return binary, labels, stats, centers, 11, count - 1

    def _nearest_component(self, labels, anchor, radius):
        raise self.RedrawError(
            f"{self.error_code} anchor={anchor} labels=[145, 155]"
        )

    def _glyph_from_label(self, char, label, stats, centers):
        x, y, w, h, _area = map(int, stats[label])
        cx, cy = map(float, centers[label])
        return FakeGlyph(char, x, y, w, h, label, cx, cy)

    def _merge_visual_fragment_components(self, labels, stats, centers, glyphs):
        self.fragment_merge_called = True
        self.fragment_seed_labels = [glyph.label for glyph in glyphs]
        # The production engine owns actual fragment membership. This fixture
        # verifies that a recovered seed is passed through that existing stage.
        return {
            "merged_component_count": 1,
            "groups": [{"seed_label": glyph.label} for glyph in glyphs],
        }


class GptAndroidReferenceAdapterTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        receipt_path = (
            Path(__file__).resolve().parent.parent
            / "testdata" / "regression" / "images" / "user_receipt_5618.png"
        )
        if not receipt_path.is_file():
            raise AssertionError(f"missing real receipt fixture: {receipt_path}")
        cls.receipt = cv2.imread(str(receipt_path), cv2.IMREAD_COLOR)
        if cls.receipt is None:
            raise AssertionError("could not decode real receipt fixture")
        if cls.receipt.shape[:2] != (1615, 974):
            raise AssertionError(f"unexpected receipt dimensions: {cls.receipt.shape}")

    def test_real_receipt_ambiguous_anchor_recovers_into_fragment_merge(self):
        # This anchor falls on the split stem area of the lowercase 'i' in the
        # repository's 974x1615 receipt. Component IDs vary across OpenCV builds.
        anchor = (354.558837890625, 161.8235321044922)
        hint = SimpleNamespace(
            hint_id=901, text="i", anchor_xy=anchor,
            ocr_box_xywh=(347, 150, 16, 26),
        )
        engine = FakeEngine("PIXEL_COMPONENT_AMBIGUOUS")

        def original_bind(_image, _hints, _polarity=None):
            raise FakeRedrawError(
                "PIXEL_COMPONENT_AMBIGUOUS "
                "anchor=(354.5588, 161.8235) labels=[148, 155]"
            )

        result = adapter._bind_with_bbox_fallback(
            engine, original_bind, self.receipt, [hint]
        )
        binding = result["anchor_binding_methods"]["901"]
        x, y, width, height = binding["pixel_bbox_xywh"]

        self.assertEqual("ambiguous_nearest", result["binding_fallback_reason"])
        self.assertEqual(
            "pixel_component_bbox_fallback_after_ambiguous_nearest",
            binding["method"],
        )
        self.assertEqual(0.0, binding["distance"])
        self.assertTrue(x <= anchor[0] < x + width)
        self.assertTrue(y <= anchor[1] < y + height)
        self.assertTrue(engine.fragment_merge_called)
        self.assertEqual([result["glyphs"][0].label], engine.fragment_seed_labels)

    def test_equal_bbox_distance_remains_a_hard_ambiguity(self):
        engine = FakeEngine()
        labels = np.zeros((100, 100), dtype=np.int32)
        stats = np.array(
            [
                [0, 0, 100, 100, 10000],
                [40, 45, 5, 10, 40],
                [55, 45, 5, 10, 40],
            ],
            dtype=np.int32,
        )
        with self.assertRaisesRegex(FakeRedrawError, "PIXEL_COMPONENT_AMBIGUOUS_BBOX"):
            adapter._nearest_with_bbox_fallback(
                engine, labels, stats, (50.0, 50.0), 8.0
            )

    def test_not_found_still_uses_existing_bbox_fallback(self):
        engine = FakeEngine("PIXEL_COMPONENT_NOT_FOUND")
        labels = np.zeros((100, 100), dtype=np.int32)
        labels[45:55, 48:53] = 1
        stats = np.array(
            [[0, 0, 100, 100, 9900], [48, 45, 5, 10, 50]],
            dtype=np.int32,
        )
        label, distance, method = adapter._nearest_with_bbox_fallback(
            engine, labels, stats, (50.0, 50.0), 8.0
        )
        self.assertEqual(1, label)
        self.assertEqual(0.0, distance)
        self.assertEqual("pixel_component_bbox_fallback_after_not_found", method)


if __name__ == "__main__":
    unittest.main(verbosity=2)
