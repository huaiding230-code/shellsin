#!/usr/bin/env python3
"""Real-image regression tests for the Chaquopy semantic-to-pixel binding."""
from __future__ import annotations

import base64
from pathlib import Path
import unittest

import cv2
import gpt_android_reference_adapter as adapter


ROOT = Path(__file__).resolve().parents[1]
PARTS = ROOT / "app" / "src" / "main" / "assets" / "gpt_reference_parts"
RECEIPT = ROOT / "testdata" / "regression" / "images" / "user_receipt_5618.png"


def payload(prefix, count):
    encoded = "".join(
        (PARTS / f"{prefix}_{index:02d}.b64").read_text("ascii").strip()
        for index in range(count)
    )
    return base64.b64decode(encoded)


class RealReceiptBindingTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.image = cv2.imread(str(RECEIPT), cv2.IMREAD_COLOR)
        if cls.image is None or cls.image.shape[:2] != (1615, 974):
            raise AssertionError("immutable 974x1615 receipt fixture missing")
        inner = adapter._load_adapter(payload("adapter", 1))
        inner._ensure_engine_loaded(payload("engine", 7))
        cls.engine = inner.engine
        adapter._install_fast_sparse_selector(inner)

    def filter(self, records, requests):
        return adapter._filter_duplicate_reference_hints(
            self.image, requests, records, self.engine
        )

    def bind(self, records):
        hints = [
            self.engine.OCRHint(
                item["text"], tuple(item["anchor_xy"]), None, str(item["id"])
            )
            for item in records
        ]
        return self.engine.bind_hints_to_pixels(self.image, hints)

    def test_phone_failure_l_and_d_references_are_skipped_not_digit_target(self):
        records = [
            {"id": "target", "text": "5", "anchor_xy": [721.0, 1537.5]},
            {"id": "l", "text": "l", "anchor_xy": [354.558837890625, 161.8235321044922]},
            {"id": "d", "text": "d", "anchor_xy": [354.558837890625, 161.8235321044922]},
            {"id": "six", "text": "6", "anchor_xy": [737.0, 1537.5]},
            {"id": "two", "text": "2", "anchor_xy": [752.0, 1537.5]},
        ]
        requests = [{"hint_id": "target", "source": "5", "replacement": "6"}]
        filtered, report = self.filter(records, requests)
        self.assertEqual({"target", "six", "two"}, {item["id"] for item in filtered})
        self.assertEqual(2, report["skipped_reference_count"])
        prepared = self.bind(filtered)
        self.assertEqual(len(filtered), len(prepared["glyphs"]))
        target = next(glyph for glyph in prepared["glyphs"] if glyph.char == "5")
        self.assertEqual((715, 1525, 12, 25), target.box)

    def test_two_reference_hints_claiming_same_component_are_both_removed(self):
        records = [
            {"id": "target", "text": "5", "anchor_xy": [721.0, 1537.5]},
            {"id": "l", "text": "l", "anchor_xy": [737.0, 1537.5]},
            {"id": "d", "text": "d", "anchor_xy": [737.0, 1537.5]},
        ]
        filtered, report = self.filter(
            records, [{"hint_id": "target", "source": "5", "replacement": "6"}]
        )
        self.assertEqual(["target"], [item["id"] for item in filtered])
        self.assertTrue(any(
            "REFERENCE_PIXEL_LABEL_COLLISION" in item
            for item in report["skipped_reference_hints"]
        ))
        self.assertEqual(1, len(self.bind(filtered)["glyphs"]))

    def test_fast_sparse_selector_keeps_exact_final_precision_and_gates(self):
        selector = self.engine._select_sparse_font_candidate
        self.assertEqual((16, 128), selector._sparse_search_factors)
        self.assertTrue(selector._strict_final_recheck)
        self.assertTrue(self.engine._fast_sparse_selector_installed)

    def test_two_selected_targets_sharing_pixel_label_hard_fail(self):
        records = [
            {"id": "first", "text": "5", "anchor_xy": [721.0, 1537.5]},
            {"id": "second", "text": "5", "anchor_xy": [721.0, 1537.5]},
        ]
        requests = [
            {"hint_id": "first", "source": "5", "replacement": "6"},
            {"hint_id": "second", "source": "5", "replacement": "7"},
        ]
        with self.assertRaisesRegex(
            self.engine.RedrawError, "SELECTED_TARGET_PIXEL_LABEL_DUPLICATE"
        ):
            self.filter(records, requests)


if __name__ == "__main__":
    unittest.main(verbosity=2)
