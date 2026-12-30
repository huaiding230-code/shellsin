#!/usr/bin/env python3
"""Real-pixel regression tests for the APK's Chaquopy binding recovery."""
from __future__ import annotations

import sys
import unittest
from pathlib import Path
from types import SimpleNamespace

import cv2
import numpy as np

sys.path.insert(0, str(Path(__file__).resolve().parent))
import gpt_android_reference_adapter as adapter
import gpt_reference_receipt_pipeline as pixels


class PixelEngineHarness:
    """Small adapter around the repository pixel resolver and real OpenCV scan."""

    RedrawError = RuntimeError

    def __init__(self, ambiguous_anchors=()):
        self.fragment_seed_labels = []
        self.ambiguous_anchors = tuple(ambiguous_anchors)

    def _gray(self, image):
        return cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)

    def _infer_polarity(self, _gray, _hints):
        return "dark_on_light", {"method": "real_receipt_fixture_known_polarity"}

    def _threshold_and_components(self, image, polarity):
        binary, labels, stats, centers, count = pixels.scan_components(
            image, block_size=25, c=11, polarity=polarity
        )
        self._stats, self._centers = stats, centers
        return binary, labels, stats, centers, 11, count

    def _nearest_component(self, labels, anchor, radius):
        if any(np.hypot(anchor[0] - x, anchor[1] - y) < 0.01
               for x, y in self.ambiguous_anchors):
            raise RuntimeError(
                f"PIXEL_COMPONENT_AMBIGUOUS anchor={anchor} labels=[148, 155]"
            )
        distance, label, _box, _center = pixels.resolve_component(
            labels, self._stats, self._centers, anchor, radius=radius
        )
        return label, distance

    def _glyph_from_label(self, char, label, stats, centers):
        x, y, width, height, _area = map(int, stats[label])
        cx, cy = map(float, centers[label])
        return pixels.Glyph(char, x, y, width, height, int(label), cx, cy)

    def _merge_visual_fragment_components(self, _labels, _stats, _centers, glyphs):
        # Binding tests stop at the real pixel-label inventory. Fragment grouping
        # is downstream and is deliberately not simulated as an image operation.
        self.fragment_seed_labels = [glyph.label for glyph in glyphs]
        return {"merged_component_count": 0, "groups": []}


def make_hint(hint_id, text, anchor, *, selected=False, confidence=0.99):
    return SimpleNamespace(
        hint_id=hint_id,
        text=text,
        anchor_xy=anchor,
        ocr_box_xywh=(int(anchor[0]) - 8, int(anchor[1]) - 13, 16, 26),
        confidence=confidence,
        selected=selected,
    )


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
        cls.reference_i_anchor = (354.558837890625, 161.8235321044922)
        cls.total_paid_five_anchor = (721.0, 1537.5)

    def _trigger_recorded_ambiguous_batch_error(self, _image, _hints, _polarity=None):
        # This is the exact failure signature captured from the user's phone.
        # Recovery mapping after this injected entry failure uses actual connected
        # component labels and foreground pixels from user_receipt_5618.png.
        raise RuntimeError(
            "PIXEL_COMPONENT_AMBIGUOUS "
            "anchor=(354.5588, 161.8235) labels=[148, 155]"
        )

    def test_real_receipt_reference_ambiguity_does_not_block_selected_digit(self):
        engine = PixelEngineHarness(ambiguous_anchors=[self.reference_i_anchor])
        reference_i = make_hint(901, "i", self.reference_i_anchor)
        selected_five = make_hint(
            902, "5", self.total_paid_five_anchor, selected=True
        )
        result = adapter._bind_with_pixel_only_recovery(
            engine,
            self._trigger_recorded_ambiguous_batch_error,
            self.receipt,
            [reference_i, selected_five],
        )
        selected_binding = result["anchor_binding_methods"]["902"]
        self.assertEqual("ambiguous_nearest", result["binding_fallback_reason"])
        self.assertEqual("nearest_foreground_pixels_only", result["binding_fallback_policy"])
        self.assertEqual([1434], engine.fragment_seed_labels)
        self.assertEqual([1434], [glyph.label for glyph in result["glyphs"] if glyph.char == "5"])
        self.assertEqual([715, 1525, 12, 26], selected_binding["pixel_bbox_xywh"])
        self.assertEqual(1, len(result["skipped_reference_hints"]))
        self.assertIn("PIXEL_COMPONENT_AMBIGUOUS", result["skipped_reference_hints"][0])
        self.assertTrue(
            715 <= result["glyphs"][0].x <= 727
            and 1525 <= result["glyphs"][0].y <= 1551
        )

    def test_duplicate_reference_claims_are_removed_not_assigned_by_bbox(self):
        engine = PixelEngineHarness()
        selected_five = make_hint(910, "5", self.total_paid_five_anchor, selected=True)
        # Two different reference labels claim the same real source pixels.
        shared_reference_anchor = (350.95, 166.0)
        reference_r = make_hint(911, "r", shared_reference_anchor)
        reference_y = make_hint(912, "y", shared_reference_anchor)
        result = adapter._bind_with_pixel_only_recovery(
            engine,
            self._trigger_recorded_ambiguous_batch_error,
            self.receipt,
            [reference_r, reference_y, selected_five],
        )
        self.assertEqual([1434], engine.fragment_seed_labels)
        self.assertEqual([1434], [glyph.label for glyph in result["glyphs"]])
        self.assertTrue(any(
            "REFERENCE_PIXEL_LABEL_COLLISION" in item
            for item in result["skipped_reference_hints"]
        ))
        self.assertNotIn("911", result["anchor_binding_methods"])
        self.assertNotIn("912", result["anchor_binding_methods"])

    def test_two_selected_targets_cannot_share_one_real_pixel_component(self):
        engine = PixelEngineHarness()
        selected_first = make_hint(920, "5", self.total_paid_five_anchor, selected=True)
        selected_second = make_hint(921, "5", self.total_paid_five_anchor, selected=True)
        with self.assertRaisesRegex(RuntimeError, "SELECTED_TARGET_PIXEL_LABEL_DUPLICATE"):
            adapter._bind_with_pixel_only_recovery(
                engine,
                self._trigger_recorded_ambiguous_batch_error,
                self.receipt,
                [selected_first, selected_second],
            )


if __name__ == "__main__":
    unittest.main(verbosity=2)
