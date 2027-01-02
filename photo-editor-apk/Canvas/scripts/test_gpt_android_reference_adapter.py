#!/usr/bin/env python3
"""Real-image regression tests for the Chaquopy semantic-to-pixel binding."""
from __future__ import annotations

import base64
import gzip
import hashlib
import json
import tempfile
import zipfile
from pathlib import Path
import unittest
from unittest import mock

import cv2
import numpy as np
import gpt_android_reference_adapter as adapter
import gpt_android_watermark_pipeline as watermark_pipeline


ROOT = Path(__file__).resolve().parents[1]
PARTS = ROOT / "app" / "src" / "main" / "assets" / "gpt_reference_parts"
RECEIPT = ROOT / "testdata" / "regression" / "images" / "user_receipt_5618.png"


def payload(prefix, count):
    encoded = "".join(
        (PARTS / f"{prefix}_{index:02d}.b64").read_text("ascii").strip()
        for index in range(count)
    )
    return base64.b64decode(encoded)


def _valid_final_edge_jaggedness():
    # Synthetic report for calibration-contract tests; the production report
    # is measured from the final composited alpha patch by the adapter.
    return {
        "method": "final_white_core_boundary_and_diagonal_coverage",
        "edge_boundary_samples": 120,
        "antialias_coverage_ratio": 0.24,
        "diagonal_boundary_samples": 80,
        "diagonal_antialias_coverage_ratio": 0.42,
        "partial_gray_level_count": 18,
        "pass": True,
    }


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

    def test_selected_binding_uses_ocr_cell_radius_not_fixed_9_36px(self):
        class ProbeEngine:
            class RedrawError(RuntimeError):
                pass

            class OCRHint:
                def __init__(self, text, anchor_xy, ocr_box_xywh, hint_id):
                    self.text = text
                    self.anchor_xy = anchor_xy
                    self.ocr_box_xywh = ocr_box_xywh
                    self.hint_id = hint_id

            def _gray(self, image):
                return np.zeros(image.shape[:2], dtype=np.uint8)

            def _infer_polarity(self, gray, hints):
                return "dark_on_light", {"method": "test"}

            def _threshold_and_components(self, image, polarity):
                height, width = image.shape[:2]
                return (
                    np.zeros((height, width), dtype=np.uint8),
                    np.zeros((height, width), dtype=np.int32),
                    np.zeros((2, 5), dtype=np.int32),
                    np.zeros((2, 2), dtype=np.float32),
                    138.0,
                    1,
                )

            def _nearest_component(self, labels, anchor, radius):
                self.last_radius = radius
                if radius < 17.0:
                    raise self.RedrawError("PIXEL_COMPONENT_NOT_FOUND")
                return 1, 3.0

        engine = ProbeEngine()
        image = np.zeros((40, 60, 3), dtype=np.uint8)
        requests = [{
            "hint_id": "0", "source": "1", "replacement": "7",
            "anchor_radius": 10.0,
        }]
        records = [{
            "id": "0", "text": "1", "anchor_xy": [20.0, 20.0],
            "selected": True, "anchor_radius": 17.4,
            "ocr_box_xywh": [6.0, 10.0, 28.0, 20.0],
        }]
        filtered, report = adapter._filter_duplicate_reference_hints(
            image, requests, records, engine
        )
        self.assertEqual(["0"], [item["id"] for item in filtered])
        self.assertAlmostEqual(17.4, engine.last_radius, places=4)
        self.assertAlmostEqual(17.4, report["anchor_search_radii_px"]["0"], places=4)

        # The packed inner adapter reconstructs OCRHint and calls the resolver
        # again with its legacy 9.36px default. The same per-anchor override
        # must still apply to that second binding pass.
        labels = np.zeros((40, 60), dtype=np.int32)
        engine._nearest_component(labels, (20.0, 20.0), 9.36)
        self.assertAlmostEqual(17.4, engine.last_radius, places=4)

    def test_anchor_search_radius_uses_ocr_cell_but_stays_bounded(self):
        self.assertAlmostEqual(
            17.4,
            adapter._anchor_search_radius([850.0, 1500.0, 28.0, 20.0], 10.0),
            places=4,
        )
        self.assertAlmostEqual(10.0, adapter._anchor_search_radius(None, 10.0), places=4)
        self.assertLessEqual(
            adapter._anchor_search_radius([0.0, 0.0, 200.0, 200.0], 10.0),
            24.0,
        )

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


class CameraWatermarkRouteContractTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        inner = adapter._load_adapter(payload("adapter", 1))
        inner._ensure_engine_loaded(payload("engine", 7))
        cls.engine = inner.engine

    def test_watermark_payload_module_is_importable(self):
        self.assertTrue(callable(watermark_pipeline.replace_batch_from_android_bytes))
        self.assertEqual(0.01, 0.01)

    def test_light_photo_watermark_renderer_uses_8x_for_all_generated_digits(self):
        class ProbeEngine:
            def __init__(self):
                self.requested_heights = []

            def _render_font_outline(self, font_path, glyph_char, cap_height):
                self.requested_heights.append(int(cap_height))
                height = int(cap_height)
                width = max(1, int(round(height * 0.72)))
                alpha = np.zeros((height, width), dtype=np.uint8)
                cv2.putText(
                    alpha, glyph_char,
                    (int(round(height * 0.10)), int(round(height * 0.82))),
                    cv2.FONT_HERSHEY_SIMPLEX,
                    height / 44.0, 255, max(1, int(round(height / 11.0))),
                    cv2.LINE_8,
                )
                return alpha

        engine = ProbeEngine()
        original_render = engine._render_font_outline
        hard_five = original_render("probe.ttf", "5", 88)
        self.assertFalse(adapter._measure_edge_jaggedness(hard_five)["pass"])

        restore = adapter._install_watermark_font_outline_supersampling(
            engine, factor=8
        )
        try:
            rendered = {}
            for digit in "0123456789":
                expected = original_render("probe.ttf", digit, 88)
                actual = engine._render_font_outline("probe.ttf", digit, 88)
                self.assertEqual(actual.shape, expected.shape, digit)
                self.assertEqual(704, engine.requested_heights[-1], digit)
                rendered[digit] = actual

            report = adapter._measure_edge_jaggedness(rendered["5"])
            self.assertTrue(report["pass"], report)
            self.assertGreaterEqual(
                report["diagonal_antialias_coverage_ratio"], 0.18
            )
        finally:
            restore()

        restore()
        self.assertFalse(
            getattr(engine._render_font_outline, "_android_watermark_supersampled", False)
        )
        self.assertTrue(
            np.array_equal(
                engine._render_font_outline("probe.ttf", "7", 88),
                original_render("probe.ttf", "7", 88),
            )
        )

    def test_missing_same_row_native_donor_selects_independent_font_fallback(self):
        failure = RuntimeError(
            "WATERMARK_SAME_ROW_NATIVE_DONOR_MISSING target=2 replacement=5 "
            "box=(415, 207, 22, 33)"
        )
        self.assertEqual(
            "DARK_TEXTURE_NO_NATIVE_DONOR_USE_INDEPENDENT_FONT_OUTLINE",
            adapter._watermark_sparse_fallback_reason(failure),
        )

    def test_watermark_quality_failures_never_use_sparse_font_fallback(self):
        for message in (
            "WATERMARK_CURRENT_STAGE_THRESHOLD_FAILED final_max=0.5",
            "WATERMARK_FINAL_AUDIT_FAILED",
            "WATERMARK_FINAL_LOCAL_READBACK_FAILED",
            "WATERMARK_FINAL_SHADOW_EDGE_PROFILE_MISMATCH",
        ):
            with self.subTest(message=message):
                self.assertIsNone(
                    adapter._watermark_sparse_fallback_reason(RuntimeError(message))
                )

    def test_white_core_scan_recovers_full_stroke_inside_gray_shadow(self):
        # The white core is deliberately much wider than the dark shadow ring.
        # A 7x7 dilation only catches the edge pixels and leaves the old glyph
        # center outside the repair mask; the pixel-height-scaled support must
        # recover the full bright stroke.
        image = np.full((140, 190, 3), 220, dtype=np.uint8)
        font = cv2.FONT_HERSHEY_SIMPLEX
        cv2.putText(image, "2", (35, 105), font, 2.2,
                    (164, 164, 164), 16, cv2.LINE_AA)
        cv2.putText(image, "2", (35, 105), font, 2.2,
                    (255, 255, 255), 7, cv2.LINE_AA)
        gray = cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
        _threshold, binary = cv2.threshold(
            gray, 0, 255, cv2.THRESH_BINARY_INV | cv2.THRESH_OTSU
        )
        count, labels, stats, _centers = cv2.connectedComponentsWithStats(
            (binary > 0).astype(np.uint8), 8
        )
        selected = []
        boxes = []
        for label in range(1, count):
            x, y, w, h, area = map(int, stats[label])
            if x < 150 and y < 130 and h > 3 and area >= 4:
                selected.append(label)
                boxes.append((x, y, x + w, y + h))
        x0 = min(item[0] for item in boxes)
        y0 = min(item[1] for item in boxes)
        x1 = max(item[2] for item in boxes)
        y1 = max(item[3] for item in boxes)
        segment = {"x": x0, "y": y0, "w": x1-x0, "h": y1-y0,
                   "labels": selected}
        background_est = cv2.medianBlur(gray, 41).astype(np.float32)
        shadow, core, _core_box, _local_box, origin = watermark_pipeline._bright_core(
            gray, labels, segment, background_est
        )
        ex, ey = origin
        core_h, core_w = core.shape
        source_white_expanded = gray[ey:ey+core_h, ex:ex+core_w] >= 245
        recovered = int(np.count_nonzero((core > 0) & source_white_expanded))
        total = int(np.count_nonzero(source_white_expanded))
        source_white_legacy = gray[y0:y1, x0:x1] >= 245
        legacy_support = cv2.dilate(
            shadow, np.ones((7, 7), np.uint8)
        ) > 0
        legacy_core = source_white_legacy & legacy_support
        legacy_recovered = int(np.count_nonzero(legacy_core & source_white_legacy))
        legacy_coverage = legacy_recovered / max(1, int(np.count_nonzero(source_white_legacy)))
        new_coverage = recovered / max(1, total)
        self.assertLess(legacy_coverage, 0.90)
        self.assertGreaterEqual(new_coverage, 0.98)

    def test_subpixel_center_removes_half_pixel_bbox_parity_error(self):
        # The >=50% binary bbox has five columns and its midpoint is 5.5px,
        # while the two interpolated 50% alpha edges are centered at 5.0px.
        # The old integer bbox metric incorrectly rejected this valid center.
        profile = np.asarray([0.0, 0.0, 0.499, 1.0, 1.0, 1.0, 1.0, 0.5, 0.0],
                             dtype=np.float32)
        alpha = np.tile(profile[None, :], (12, 1))
        binary = alpha >= 0.5
        yy, xx = np.where(binary)
        bbox_center = (float(xx.min()) + float(xx.max()) + 1.0) / 2.0
        measured_center = watermark_pipeline._subpixel_alpha_x_center(alpha)
        self.assertAlmostEqual(5.5, bbox_center, places=6)
        self.assertAlmostEqual(5.001, measured_center, places=3)
        self.assertGreaterEqual(abs(bbox_center-5.0), 0.49)
        self.assertLess(abs(measured_center-5.0), 0.01)

    def test_phase1_center_refinement_executes_three_safe_trials(self):
        profile = np.asarray([0.0, 0.0, 0.499, 1.0, 1.0, 1.0, 1.0, 0.5, 0.0],
                             dtype=np.float32)
        placed = np.tile(profile[None, :], (12, 1)) * 255.0
        binary = (placed >= 128).astype(np.uint8)
        class ProbeEngine:
            EXPECTED_HOLES = {"5": 0}
            _stroke_width = staticmethod(watermark_pipeline._stroke_width)
            _hole_count = staticmethod(lambda _mask: 0)

        target_width = float(ProbeEngine._stroke_width(binary))
        result = watermark_pipeline._phase1_refine_horizontal(
            ProbeEngine(), "5", placed, 0, 5.0, target_width, 0.0, 0.0
        )
        self.assertEqual(3, result["attempts"])
        self.assertEqual(3, len(result["offsets"]))
        expected_correction = 5.0 - watermark_pipeline._subpixel_alpha_x_center(placed)
        self.assertAlmostEqual(expected_correction, result["offsets"][1], places=5)
        self.assertLess(result["center_error"], 0.01)
        self.assertLess(result["binary_stroke_error"], 0.01)

    def test_multi_row_selection_is_not_misclassified_as_single_watermark_row(self):
        records = [
            {"id": "top", "text": "9", "anchor_xy": [20.0, 15.0]},
            {"id": "bottom", "text": "9", "anchor_xy": [80.0, 90.0]},
        ]
        requests = [
            {"hint_id": "top", "replacement": "7"},
            {"hint_id": "bottom", "replacement": "7"},
        ]
        with self.assertRaises(watermark_pipeline.WatermarkNotApplicable):
            watermark_pipeline._selected_row(records, requests)

    def test_flat_monochrome_document_is_not_routed_as_camera_watermark(self):
        image = np.full((80, 80, 3), 180, dtype=np.uint8)
        selected = [{"id": "target", "text": "9", "anchor_xy": [40.0, 40.0]}]
        with self.assertRaises(watermark_pipeline.WatermarkNotApplicable):
            watermark_pipeline._classify(image, selected)

    def test_strict_final_precision_does_not_run_extra_attempts(self):
        report = {
            "edge_jaggedness": _valid_final_edge_jaggedness(),
            "initial_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.0005,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
                "coverage_stroke": 0.4,
            },
            "final_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.0005,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
                "coverage_stroke": 0.4,
            },
            "coverage_stroke_comparable": False,
            "adjustments": [], "phase_2_attempts": 0,
        }
        result = watermark_pipeline.validate_final_calibration(report)
        self.assertAlmostEqual(0.0005, result["final_max"], places=7)
        self.assertEqual(0, result["phase_two_attempts"])

    def test_row_pixel_scale_uses_anchor_center_spacing(self):
        row = [
            {"id": str(index), "text": "2", "anchor_xy": [index * 85.0, 20.0]}
            for index in range(6)
        ]
        self.assertAlmostEqual(
            85.0 / 42.0, watermark_pipeline._row_anchor_pixel_scale(row), places=6
        )

    def test_scaled_watermark_row_keeps_all_fourteen_full_height_digit_groups(self):
        # Regression for Android's 3008x4000 camera-watermark scale. The
        # 14 OCR anchors are ~70px apart and source glyph components are
        # 84..101px high; a fixed 70px cap incorrectly retained only 8.
        image = np.full((500, 3000, 3), 255, dtype=np.uint8)
        centers = [1800, 1868, 1938, 2008, 2108, 2180, 2252,
                   2324, 2424, 2496, 2598, 2670, 2772, 2844]
        heights = [85, 99, 84, 96, 88, 85, 98, 98, 87, 99, 98, 96, 98, 99]
        widths =  [62, 65, 61, 67, 36, 61, 62, 64, 36, 65, 60, 64, 65, 66]
        row_text = "20261230103908"
        row = []
        for index, (cx, height, width, char) in enumerate(
            zip(centers, heights, widths, row_text)
        ):
            x0, y0 = int(cx - width // 2), 180
            cv2.rectangle(image, (x0, y0),
                          (x0 + width - 1, y0 + height - 1), (0, 0, 0), -1)
            row.append({"id": str(index), "text": char,
                        "anchor_xy": [float(cx), float(y0 + height / 2.0)]})
        _gray, _labels, _stats, segments, _threshold = (
            watermark_pipeline._segments_from_shadow(image, row)
        )
        self.assertEqual(14, len(segments))
        self.assertEqual(14, len({label for item in segments for label in item["labels"]}))
        self.assertTrue(all(80 <= item["h"] <= 105 for item in segments))

    def test_detached_baseline_fragment_is_reattached_to_pixel_group(self):
        image = np.full((100, 150, 3), 255, dtype=np.uint8)
        cv2.rectangle(image, (10, 12), (18, 43), (0, 0, 0), -1)
        cv2.rectangle(image, (12, 45), (15, 47), (0, 0, 0), -1)
        row = [{"id": "target", "text": "2", "anchor_xy": [14.0, 28.0]}]
        _gray, _labels, _stats, segments, _threshold = (
            watermark_pipeline._segments_from_shadow(image, row)
        )
        self.assertEqual(1, len(segments))
        self.assertEqual(2, len(segments[0]["labels"]))
        self.assertEqual(36, segments[0]["h"])

    def test_near_miss_can_pass_current_gate_without_faking_phase2_completion(self):
        report = {
            "edge_jaggedness": _valid_final_edge_jaggedness(),
            "initial_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.02,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "final_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.02,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "coverage_stroke_comparable": False,
            "adjustments": [], "phase_2_attempts": 0,
        }
        result = watermark_pipeline.validate_final_calibration(report)
        self.assertTrue(result["current_phase_pass"])
        self.assertFalse(result["final_precision_pass"])
        self.assertEqual(
            "NOT_STARTED_VISUAL_REVIEW_PENDING", result["phase_two_status"]
        )

    def test_incomplete_phase2_log_never_claims_final_precision(self):
        report = {
            "edge_jaggedness": _valid_final_edge_jaggedness(),
            "initial_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.02,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "final_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.02,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "coverage_stroke_comparable": False,
            "adjustments": [{}, {}, {}], "phase_2_attempts": 3,
            "phase_2_complete": True,
        }
        result = watermark_pipeline.validate_final_calibration(report)
        self.assertTrue(result["current_phase_pass"])
        self.assertFalse(result["final_precision_pass"])
        self.assertEqual(
            "INCOMPLETE_FINAL_PRECISION_PENDING", result["phase_two_status"]
        )

    def test_phase2_executes_three_safe_trials_and_corrects_050373px_center_error(self):
        alpha = np.zeros((40, 32), dtype=np.uint8)
        cv2.putText(alpha, "5", (2, 31), cv2.FONT_HERSHEY_SIMPLEX,
                    1.0, 255, 3, cv2.LINE_AA)
        binary = (alpha >= 128).astype(np.uint8)
        self.assertEqual(1, cv2.connectedComponents(binary, 8)[0] - 1)
        self.assertEqual(0, self.engine._hole_count(binary))
        target_width = float(self.engine._stroke_width(binary))
        left = 40
        phase1_center = left + watermark_pipeline._subpixel_alpha_x_center(alpha)
        target_center = phase1_center - 0.0503731267101557

        result = watermark_pipeline._phase2_refine_horizontal(
            self.engine, "5", alpha, left, target_center, target_width,
            0.001193, 0.0
        )

        self.assertEqual(3, result["attempts"])
        self.assertEqual(3, len(result["candidate_log"]))
        self.assertLess(result["center_error"], 0.01)
        self.assertLess(result["binary_stroke_error"], 0.01)
        self.assertTrue(all(item.get("valid") for item in result["candidate_log"]))

    def test_final_precision_validator_accepts_three_successful_phase2_trials(self):
        adjustments = [
            {"attempt": index, "valid": True, "center_error_px": 0.0017}
            for index in range(1, 4)
        ]
        report = {
            "edge_jaggedness": _valid_final_edge_jaggedness(),
            "initial_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.001193,
                "baseline_error_px": 0.0, "center_error_px": 0.050373,
            },
            "final_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.001193,
                "baseline_error_px": 0.0, "center_error_px": 0.0017,
            },
            "coverage_stroke_comparable": False,
            "adjustments": adjustments,
            "phase_2_attempts": 3,
            "phase_2_complete": True,
        }
        result = watermark_pipeline.validate_final_calibration(report)
        self.assertEqual(3, result["phase_two_attempts"])
        self.assertLess(result["final_max"], 0.01)

    def test_002px_is_current_phase_pass_but_final_precision_pending(self):
        report = {
            "edge_jaggedness": _valid_final_edge_jaggedness(),
            "initial_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.02,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "final_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.02,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "coverage_stroke_comparable": False,
            "adjustments": [
                {"attempt": index, "valid": True} for index in range(1, 4)
            ],
            "phase_2_attempts": 3, "phase_2_complete": True,
        }
        result = watermark_pipeline.validate_final_calibration(report)
        self.assertTrue(result["current_phase_pass"])
        self.assertFalse(result["final_precision_pass"])
        self.assertEqual("CURRENT_PHASE_PASS_FINAL_PRECISION_PENDING", result["status"])
        self.assertAlmostEqual(0.02, result["final_max"])

    def test_error_above_01px_requires_first_and_second_stage_repairs(self):
        report = {
            "edge_jaggedness": _valid_final_edge_jaggedness(),
            "initial_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.12,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "final_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.02,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "coverage_stroke_comparable": False,
            "phase_1_attempts": 3, "phase_1_complete": True,
            "adjustments": [
                {"attempt": index, "valid": True} for index in range(1, 4)
            ],
            "phase_2_attempts": 3, "phase_2_complete": True,
        }
        result = watermark_pipeline.validate_final_calibration(report)
        self.assertEqual(3, result["phase_one_attempts"])
        self.assertEqual(3, result["phase_two_attempts"])
        self.assertTrue(result["current_phase_pass"])
        self.assertFalse(result["final_precision_pass"])

    def test_error_above_01px_fails_without_real_first_stage_trials(self):
        report = {
            "edge_jaggedness": _valid_final_edge_jaggedness(),
            "initial_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.12,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "final_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.005,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "coverage_stroke_comparable": False,
            "phase_1_attempts": 0, "phase_1_complete": False,
            "adjustments": [
                {"attempt": index, "valid": True} for index in range(1, 4)
            ],
            "phase_2_attempts": 3, "phase_2_complete": True,
        }
        with self.assertRaisesRegex(RuntimeError, "PHASE_1_REPAIR_NOT_COMPLETED"):
            watermark_pipeline.validate_final_calibration(report)

    def test_error_between_thresholds_requires_second_stage_and_final_precision(self):
        report = {
            "edge_jaggedness": _valid_final_edge_jaggedness(),
            "initial_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.05,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "final_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.004,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "coverage_stroke_comparable": False,
            "adjustments": [
                {"attempt": index, "valid": True} for index in range(1, 4)
            ],
            "phase_2_attempts": 3, "phase_2_complete": True,
        }
        result = watermark_pipeline.validate_final_calibration(report)
        self.assertEqual(0, result["phase_one_attempts"])
        self.assertEqual(3, result["phase_two_attempts"])
        self.assertLess(result["final_max"], 0.01)

    def test_exact_001px_is_current_phase_pass_not_final_precision(self):
        report = {
            "edge_jaggedness": _valid_final_edge_jaggedness(),
            "initial_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.01,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "final_errors": {
                "binary_stroke": 0.0, "edge_profile_mae": 0.01,
                "baseline_error_px": 0.0, "center_error_px": 0.0,
            },
            "coverage_stroke_comparable": False,
            "adjustments": [
                {"attempt": index, "valid": True} for index in range(1, 4)
            ],
            "phase_2_attempts": 3, "phase_2_complete": True,
        }
        result = watermark_pipeline.validate_final_calibration(report)
        self.assertTrue(result["current_phase_pass"])
        self.assertFalse(result["final_precision_pass"])

    def test_detached_baseline_shadow_fragment_is_assigned_to_the_unique_glyph(self):
        stats = np.asarray([
            [0, 0, 0, 0, 0],
            [918, 1988, 26, 2, 41],
            [990, 1988, 26, 2, 36],
            [900, 1998, 3, 2, 6],
        ], dtype=np.int32)
        segments = [{"labels": [10]}, {"labels": [11]}]
        core_boxes = [(916, 1941, 33, 46), (988, 1941, 33, 46)]
        assigned = watermark_pipeline._assign_baseline_fragments_to_glyphs(
            stats, segments, core_boxes, (900, 1900, 1040, 2020)
        )
        self.assertEqual([1], [x["label"] for x in assigned[0]])
        self.assertEqual([2], [x["label"] for x in assigned[1]])
        self.assertEqual([], assigned.get(2, []))

    def test_overlapping_soft_shadow_halos_are_partitioned_by_nearest_core(self):
        core_a = np.zeros((30, 30), np.uint8)
        core_b = np.zeros((30, 30), np.uint8)
        core_a[10:20, 5:15] = 1
        core_b[10:20, 5:15] = 1
        owned, roi, report = watermark_pipeline._partition_shadow_halos_by_nearest_core(
            [core_a, core_b], [(20, 20), (35, 20)],
            [(5, 10, 15, 20), (5, 10, 15, 20)],
            [np.ones((30, 30), np.uint8), np.ones((30, 30), np.uint8)],
            [(20, 20, 30, 30), (35, 20, 30, 30)],
        )
        self.assertEqual((20, 20, 45, 30), roi)
        self.assertEqual(1, int(owned[0][15, 16]))
        self.assertEqual(1, int(owned[1][15, 18]))
        self.assertTrue(report["exclusive_after_partition"])
        self.assertEqual(0, int(np.count_nonzero(np.sum(np.stack(owned), axis=0) > 1)))

    def test_camera_watermark_core_overlap_17_pixel_fringe_is_assigned_to_nearest_seed(self):
        # This is the exact geometry reported by the phone failure:
        # target core [1789,3772,64,110], protected collision [1851,3789,2,9],
        # with one pixel absent from that 2x9 fringe (17 pixels total).
        labels = np.zeros((4000, 3008), dtype=np.int32)
        labels[3780:3784, 1790:1794] = 1
        labels[3792:3796, 1852:1853] = 2

        target = np.ones((110, 64), dtype=np.uint8)
        target[17, 62] = 0
        neighbor = np.ones((9, 2), dtype=np.uint8)
        neighbor[0, 0] = 0
        cores, boxes, locals_, report = watermark_pipeline._partition_overlapping_core_masks_by_nearest_shadow_seed(
            [target, neighbor],
            [(1789, 3772), (1851, 3789)],
            [(0, 0, 64, 110), (0, 0, 2, 9)],
            [
                {"x": 1789, "y": 3772, "w": 64, "h": 110, "labels": [1]},
                {"x": 1852, "y": 3792, "w": 1, "h": 4, "labels": [2]},
            ],
            labels,
        )
        self.assertEqual(17, report["overlap_pixels_before"])
        self.assertEqual(0, report["overlap_pixels_after"])
        self.assertTrue(report["exclusive_after_partition"])
        self.assertEqual(17, int(cores[1].sum()))
        self.assertEqual(0, int(cores[0][17:26, 62:64].sum()))
        self.assertEqual((1789, 3772, 64, 110), boxes[0])
        self.assertEqual((1851, 3789, 2, 9), boxes[1])
        self.assertEqual(17, report["reassigned_pixels"])

    def test_shadow_ring_model_recovers_radius_blur_and_opacity(self):
        height = width = 100
        full_core = np.zeros((height, width), np.uint8)
        full_core[25:71, 35:65] = 1
        radius, sigma, opacity = 3, 0.75, 0.66
        ring = np.clip(
            cv2.dilate(full_core, np.ones((2*radius+1, 2*radius+1), np.uint8)).astype(np.float32)
            - full_core.astype(np.float32), 0.0, 1.0
        )
        ring = cv2.GaussianBlur(ring, (0, 0), sigma) * opacity
        background = np.full((height, width, 3), 215, np.uint8)
        shadow_color = np.asarray([164, 165, 165], np.float32)
        source = background.astype(np.float32) * (1-ring[:, :, None])
        source += shadow_color[None, None, :] * ring[:, :, None]
        source[full_core > 0] = 255
        source = np.clip(source, 0, 255).astype(np.uint8)
        owned = ((ring > 0.02) | (full_core > 0)).astype(np.uint8)
        core_roi = full_core[25:71, 35:65].copy()
        model = watermark_pipeline._fit_row_shadow_ring_parameters(
            source, background, shadow_color, [core_roi], [(35, 25)],
            [(0, 0, 30, 46)], [owned], (0, 0, width, height),
            [(35, 25, 30, 46)]
        )
        self.assertEqual(3, model["radius_px"])
        self.assertIn(model["sigma_px"], (0.5, 0.75, 1.0))
        self.assertAlmostEqual(0.66, model["opacity"], delta=0.12)

    def test_camera_watermark_font_bundle_includes_inter_display_medium(self):
        bundle = ROOT / "app" / "src" / "main" / "assets" / "gpt_style_fonts_v044_subset.zip"
        with zipfile.ZipFile(bundle) as archive:
            names = set(archive.namelist())
            self.assertIn("inter_display_medium.otf", names)
            self.assertIn("LICENSE-fonts-inter.txt", names)
            font_map = json.loads(archive.read("font_paths.json"))
            self.assertIn("inter_display_medium.otf", font_map["5"])
            self.assertNotIn("camera_timestamp_reference_5.png", font_map["5"])
            self.assertTrue(all(
                Path(item).suffix.lower() in {".ttf", ".otf", ".ttc"}
                for candidates in font_map.values() for item in candidates
            ))
            self.assertIn("camera_timestamp_reference_5.png", names)

    def test_raster_reference_images_are_filtered_out_of_font_candidates(self):
        payload = json.dumps({
            "5": [
                "camera_timestamp_reference_5.png",
                "inter_display_medium.otf",
            ],
            "7": ["roboto_light.ttf"],
        })
        filtered_json, rejected = watermark_pipeline._filter_raster_assets_from_font_map(payload)
        filtered = json.loads(filtered_json)
        self.assertEqual(["inter_display_medium.otf"], filtered["5"])
        self.assertEqual(["roboto_light.ttf"], filtered["7"])
        self.assertEqual(1, len(rejected))
        self.assertEqual("raster_asset_is_not_a_font", rejected[0]["reason"])

    def test_camera_watermark_route_payload_is_patched_version(self):
        # The module verifies this digest before exec, then deliberately drops
        # the 42 KB base64 payload to avoid retaining duplicate source in RAM.
        self.assertRegex(watermark_pipeline._SOURCE_SHA256, r"^[0-9a-f]{64}$")
        self.assertFalse(hasattr(watermark_pipeline, "_SOURCE_B64"))
        self.assertTrue(callable(watermark_pipeline._load_watermark_glyph_outline))

    def test_camera_watermark_gpt_reference_raster_keeps_antialias_and_exact_cap_height(self):
        bundle = ROOT / "app" / "src" / "main" / "assets" / "gpt_style_fonts_v044_subset.zip"
        with zipfile.ZipFile(bundle) as archive:
            template_bytes = archive.read("camera_timestamp_reference_5.png")
        with tempfile.NamedTemporaryFile(suffix=".png") as template:
            template.write(template_bytes)
            template.flush()
            alpha = watermark_pipeline._load_watermark_glyph_outline(
                self.engine, template.name, "5", 88
            )
        mask = alpha >= 128
        ys, xs = np.where(mask)
        self.assertGreater(len(xs), 0)
        self.assertEqual(88, int(ys.max() - ys.min() + 1))
        antialias = alpha[(alpha > 5) & (alpha < 250)]
        self.assertGreaterEqual(len(np.unique(antialias)), 16)
        self.assertGreater(float(np.count_nonzero(antialias)) / alpha.size, 0.06)

    def test_final_visual_readback_rejects_mask_iou_below_095(self):
        class ProbeEngine:
            EXPECTED_HOLES = {"5": 0}
            @staticmethod
            def _hole_count(_mask):
                return 0
        background = np.full((48, 48, 3), 215, np.uint8)
        output = background.copy()
        expected_core = np.zeros((48, 48), np.float32)
        expected_core[15:25, 15:25] = 1.0
        output[15:25, 15:24] = 255
        shadow_alpha = np.zeros((48, 48), np.float32)
        result = watermark_pipeline._composite_white_core_readback(
            output, background, np.asarray([255,255,255],np.float32),
            np.asarray([164,165,165],np.float32), shadow_alpha,
            expected_core, (15,15,10,10), "5", ProbeEngine(), run_ocr=False
        )
        self.assertLess(result["mask_iou"], 0.95)
        self.assertFalse(result["exact"])



    def test_shadow_alpha_profile_is_invariant_to_background_brightness(self):
        height = width = 120
        core = np.zeros((height, width), np.uint8)
        core[35:85, 40:80] = 1
        expected = np.asarray(
            [0.88, 0.84, 0.64, 0.38, 0.18, 0.09, 0.045, 0.04],
            dtype=np.float32
        )
        distance = cv2.distanceTransform((core == 0).astype(np.uint8), cv2.DIST_L2, 5)
        alpha = np.interp(distance, np.arange(1, 9, dtype=np.float32), expected,
                          left=float(expected[0]), right=0.0).astype(np.float32)
        alpha[core > 0] = 0.0
        white = np.asarray([253.0, 254.0, 254.0], np.float32)
        pigment = np.asarray([166.0, 168.0, 168.0], np.float32)
        results = []
        for brightness in (220, 250):
            background = np.full((height, width, 3), brightness, np.uint8)
            source = background.astype(np.float32)
            source -= alpha[:, :, None] * (background.astype(np.float32) -
                                            pigment.reshape(1, 1, 3))
            source[core > 0] = white
            source = np.clip(source, 0, 255).astype(np.uint8)
            halo = ((distance > 0) & (distance < 8.5)).astype(np.uint8)
            measured = watermark_pipeline._measure_row_shadow_delta_profile(
                source, background, [core], [(0, 0)], [halo],
                (0, 0, width, height), 1.0,
                white_color=white, shadow_color=pigment
            )
            self.assertEqual("same_row_shadow_pigment_opacity_profile", measured["method"])
            self.assertEqual(8, len(measured["shadow_alpha"]))
            self.assertLess(
                float(np.mean(np.abs(np.asarray(measured["shadow_alpha"]) - expected))),
                0.04
            )
            results.append(np.asarray(measured["shadow_alpha"]))
        self.assertLess(
            float(np.mean(np.abs(results[0] - results[1]))),
            0.025
        )

    def test_final_shadow_composite_uses_local_background_and_preserves_pigment(self):
        height, width = 100, 120
        core = np.zeros((height, width), np.float32)
        core[30:70, 20:55] = 1.0
        core[30:70, 70:105] = 1.0
        background = np.full((height, width, 3), 220, np.uint8)
        background[:, 70:] = 250
        profile = {
            "scale": 1.0,
            "distance_px": list(range(1, 9)),
            "shadow_alpha": [0.86, 0.82, 0.62, 0.35, 0.18, 0.09, 0.04, 0.02],
        }
        white = np.asarray([253.0, 254.0, 254.0], np.float32)
        pigment = np.asarray([166.0, 168.0, 168.0], np.float32)
        delta, alpha, _ = watermark_pipeline._render_measured_shadow(
            core, background, profile, pigment, white, None
        )
        base = background.astype(np.float32) * (1.0 - core[:, :, None])
        base += white[None, None, :] * core[:, :, None]
        output = np.clip(base - delta, 0, 255).astype(np.uint8)
        denom = np.maximum(background.astype(np.float32) -
                           pigment.reshape(1, 1, 3), 8.0)
        observed_alpha = np.mean((base - output.astype(np.float32)) / denom, axis=2)
        for left, right in ((20, 55), (70, 105)):
            region = core[:, left-10:right+10]
            distance = cv2.distanceTransform((region < 0.5).astype(np.uint8),
                                             cv2.DIST_L2, 5)
            band = (distance >= 0.5) & (distance < 1.5)
            values = observed_alpha[:, left-10:right+10][band]
            self.assertGreater(values.size, 20)
            self.assertLess(abs(float(np.median(values)) - 0.86), 0.025)
        low_background_edge = float(output[40, 19, 0])
        high_background_edge = float(output[40, 105, 0])
        self.assertGreater(high_background_edge, low_background_edge)
        self.assertLess(
            abs(high_background_edge - (250.0 - 0.86 * (250.0 - 166.0))),
            2.5
        )


class SupersampledFontOutlineTest(unittest.TestCase):
    def test_vector_outline_is_rendered_above_target_resolution(self):
        requested_heights = []

        def fake_render(_font_path, _char, height):
            requested_heights.append(height)
            canvas = np.zeros((height, height), dtype=np.uint8)
            cv2.line(
                canvas,
                (height // 8, height // 8),
                (height * 7 // 8, height * 7 // 8),
                255,
                max(1, height // 5),
                cv2.LINE_8,
            )
            return canvas

        direct = fake_render("synthetic", "5", 16)
        requested_heights.clear()
        supersampled = adapter._render_font_outline_supersampled(
            fake_render, "synthetic", "5", 16, factor=4
        )

        self.assertEqual([64], requested_heights)
        self.assertEqual((16, 16), supersampled.shape)
        direct_gray = int(np.count_nonzero((direct > 0) & (direct < 255)))
        smooth_gray = int(np.count_nonzero((supersampled > 0) & (supersampled < 255)))
        self.assertGreater(smooth_gray, direct_gray)

    def test_final_edge_jaggedness_gate_rejects_hard_staircase_and_accepts_8x_render(self):
        height = 40
        direct = np.zeros((height, height), dtype=np.uint8)
        cv2.putText(
            direct, "5", (2, height - 5), cv2.FONT_HERSHEY_SIMPLEX,
            0.9, 255, 2, cv2.LINE_8,
        )
        high = np.zeros((height * 8, height * 8), dtype=np.uint8)
        cv2.putText(
            high, "5", (16, (height - 5) * 8), cv2.FONT_HERSHEY_SIMPLEX,
            0.9 * 8, 255, 2 * 8, cv2.LINE_8,
        )
        smooth = cv2.resize(
            high, (height, height), interpolation=cv2.INTER_AREA
        )

        jagged_report = adapter._measure_edge_jaggedness(direct)
        smooth_report = adapter._measure_edge_jaggedness(smooth)
        self.assertFalse(jagged_report["pass"], jagged_report)
        self.assertTrue(smooth_report["pass"], smooth_report)
        self.assertGreater(
            smooth_report["diagonal_antialias_coverage_ratio"],
            jagged_report["diagonal_antialias_coverage_ratio"],
        )



class FontGptCandidateShortlistTest(unittest.TestCase):
    def test_generated_ttf_survives_top_three_native_font_refinement(self):
        generated = "/cache/fontgpt-candidates-1/fontgpt_v26_35.ttf"
        coarse = [
            (0.01, "/fonts/inter_display_medium.otf", None, 0.0, 1.0),
            (0.02, "/fonts/roboto_regular.ttf", None, 0.0, 1.0),
            (0.03, "/fonts/liberation_sans.ttf", None, 0.0, 1.0),
            (0.04, "/fonts/dejavu_sans.ttf", None, 0.0, 1.0),
            (0.50, generated, None, 0.0, 1.0),
        ]
        selected = watermark_pipeline._fontgpt_refinement_shortlist(coarse)
        paths = [item[1] for item in selected]
        self.assertEqual(4, len(paths))
        self.assertIn(generated, paths)
        self.assertEqual(
            [
                "/fonts/inter_display_medium.otf",
                "/fonts/roboto_regular.ttf",
                "/fonts/liberation_sans.ttf",
            ],
            paths[:3],
        )

    def test_generated_ttf_survives_top_five_visual_preview(self):
        generated = "/cache/fontgpt-candidates-1/fontgpt_v26_35.ttf"
        candidates = [
            (float(index), f"/fonts/native_{index}.otf", None)
            for index in range(6)
        ]
        candidates.append((99.0, generated, None))
        selected = watermark_pipeline._fontgpt_preview_shortlist(candidates)
        paths = [item[1] for item in selected]
        self.assertEqual(6, len(paths))
        self.assertIn(generated, paths)
        self.assertEqual(
            [f"/fonts/native_{index}.otf" for index in range(5)],
            paths[:5],
        )

    def test_fontgpt_model_candidates_try_compression_to_fit_the_source_cell(self):
        generated = "/cache/fontgpt-candidates-1/fontgpt_v26_35.ttf"
        native_scales = (1.0, 1.025, 1.05, 1.075)
        model_scales = watermark_pipeline._fontgpt_candidate_x_scales(
            generated, native_scales
        )
        self.assertIn(0.55, model_scales)
        self.assertIn(0.85, model_scales)
        self.assertIn(1.0, model_scales)
        self.assertEqual(native_scales, watermark_pipeline._fontgpt_candidate_x_scales(
            "/fonts/inter_display_medium.otf", native_scales
        ))

    def test_accepted_fontgpt_preview_is_preferred_over_installed_font(self):
        generated = "/cache/fontgpt-candidates-1/fontgpt_v26_35.ttf"
        model_entry = (0.2, generated, 0.0, None, {}, 0.0, None, 0, 0, 0.0, 0.0, 1.0, 0.0, 0.0)
        native_entry = (0.0, "/fonts/inter_display_medium.otf", 0.0, None, {}, 0.0, None, 0, 0, 0.0, 0.0, 1.0, 0.0, 0.0)
        model_preview = (0.0, 0.0, 0.99, 1.0, -0.2, model_entry, {})
        native_preview = (0.0, 0.0, 0.99, 1.0, 0.0, native_entry, {})
        self.assertLess(
            watermark_pipeline._fontgpt_preview_sort_key(model_preview),
            watermark_pipeline._fontgpt_preview_sort_key(native_preview),
        )

    def test_surface_repair_rejects_large_color_shift_that_looks_pasted(self):
        old_gains = [0.8777, 0.75, 0.75]
        old_biases = [25.96, 63.5, 63.75]
        natural_gains = [0.99, 1.01, 1.0]
        natural_biases = [2.0, 3.0, 4.0]
        self.assertFalse(
            watermark_pipeline._background_donor_color_transform_safe(
                old_gains, old_biases
            )
        )
        self.assertTrue(
            watermark_pipeline._background_donor_color_transform_safe(
                natural_gains, natural_biases
            )
        )
        self.assertGreater(
            watermark_pipeline._background_donor_color_transform_penalty(
                old_gains, old_biases
            ),
            watermark_pipeline._background_donor_color_transform_penalty(
                natural_gains, natural_biases
            ),
        )

    def test_surface_repair_retries_adjacent_local_windows_without_relaxing_color_guards(self):
        rng = np.random.default_rng(5)
        height = width = 1000
        coarse = rng.normal(0, 1, (40, 40, 3)).astype(np.float32)
        texture = cv2.resize(coarse, (width, height), interpolation=cv2.INTER_CUBIC) * 23.0
        yy, xx = np.mgrid[:height, :width]
        base = np.stack([
            133.0 + texture[:, :, channel] + 0.005 * xx + 0.003 * yy
            for channel in range(3)
        ], axis=2)
        source = np.clip(base, 80, 210).astype(np.uint8)

        core_box = (400, 400, 50, 100)
        repair_mask = np.zeros((height, width), np.uint8)
        repair_mask[365:435, 390:410] = 255
        protected_mask = np.zeros((height, width), np.uint8)
        protected_mask[430:434, 370:380] = 255

        # The exact surface exemplar is outside the primary search's left edge.
        # Its boundary matches the target ROI, but the old glyph is not a safe donor.
        donor_x, donor_y = 220, 50
        rx0, ry0, rx1, ry1 = 385, 354, 415, 446
        source[ry0:ry1, rx0:rx1] = source[
            donor_y:donor_y + (ry1 - ry0),
            donor_x:donor_x + (rx1 - rx0),
        ].copy()
        source[365:435, 390:410] = np.array([35, 35, 35], np.uint8)
        original = source.copy()

        output, effective, report = (
            watermark_pipeline._repair_watermark_background_from_local_surface(
                source, repair_mask, protected_mask, core_box, 400.0
            )
        )

        recovery = report["donor_search_recovery"]
        self.assertEqual("adjacent_local_search_retry", recovery["mode"])
        self.assertEqual("left", recovery["selected_window"])
        self.assertEqual("no_natural_donor", recovery["attempts"][0]["result"])
        self.assertFalse(recovery["color_transform_limits_relaxed"])
        self.assertTrue(recovery["protected_and_repair_overlap_checked"])
        self.assertTrue(
            watermark_pipeline._background_donor_color_transform_safe(
                report["gains_bgr"], report["biases_bgr"]
            )
        )
        self.assertGreaterEqual(report["donor_correlation"], 0.99)
        self.assertEqual(0, int(np.count_nonzero(
            np.any(output != original, axis=2) & (protected_mask > 0)
        )))
        self.assertGreater(int(np.count_nonzero(effective)), 0)

    def test_surface_repair_skips_donor_overlapping_protected_or_repair_pixels(self):
        source = np.full((120, 120, 3), 140, np.uint8)
        repair_mask = np.zeros((120, 120), np.uint8)
        repair_mask[40:50, 40:50] = 255
        protected_mask = np.zeros((120, 120), np.uint8)
        protected_mask[75:80, 75:80] = 255
        output = source.copy()
        effective = repair_mask.copy()

        overlapping_report = {"donor_xywh": [40, 40, 10, 10]}
        safe_report = {
            "donor_xywh": [10, 10, 8, 8],
            "gains_bgr": [1.0, 1.0, 1.0],
            "biases_bgr": [0.0, 0.0, 0.0],
        }
        with mock.patch.object(
            watermark_pipeline,
            "_original_repair_watermark_background_from_local_surface",
            side_effect=[
                (output, effective, overlapping_report),
                (output, effective, safe_report),
            ],
        ) as original:
            _, _, report = (
                watermark_pipeline._repair_watermark_background_from_local_surface(
                    source, repair_mask, protected_mask, (50, 50, 10, 20), 50.0
                )
            )

        recovery = report["donor_search_recovery"]
        self.assertEqual(2, original.call_count)
        self.assertEqual("left", recovery["selected_window"])
        self.assertEqual(
            "rejected_donor_overlap", recovery["attempts"][0]["result"]
        )
        self.assertTrue(recovery["attempts"][0]["repair_overlap"])
        self.assertFalse(recovery["attempts"][0]["protected_overlap"])
        self.assertFalse(recovery["color_transform_limits_relaxed"])

    def test_dark_watermark_surface_uses_matching_dark_local_donor(self):
        rng = np.random.default_rng(41)
        height, width = 600, 800
        coarse = rng.normal(0, 1, (24, 32)).astype(np.float32)
        texture = cv2.resize(
            coarse, (width, height), interpolation=cv2.INTER_CUBIC
        ) * 5.0
        yy, xx = np.mgrid[:height, :width]
        base = np.stack([
            35.0 + texture + 0.006 * xx + 0.004 * yy,
            33.0 + texture * 0.9 + 0.004 * xx,
            31.0 + texture * 0.8 + 0.003 * yy,
        ], axis=2)
        source = np.clip(base, 10, 75).astype(np.uint8)
        core_box = (350, 300, 42, 48)
        repair = np.zeros((height, width), np.uint8)
        repair[313:343, 366:386] = 255
        protected = np.zeros((height, width), np.uint8)
        rx0, rx1, ry0, ry1 = 362, 390, 308, 348
        donor_x, donor_y = 260, 150
        source[donor_y:donor_y + (ry1 - ry0), donor_x:donor_x + (rx1 - rx0)] = (
            source[ry0:ry1, rx0:rx1].copy()
        )
        source[repair > 0] = [230, 230, 230]

        output, effective, report = (
            watermark_pipeline._repair_watermark_background_from_local_surface(
                source, repair, protected, core_box, 300.0
            )
        )

        self.assertLess(report["target_ring_luma_p05"], 115.0)
        self.assertEqual("primary_local_search", report["donor_search_recovery"]["mode"])
        self.assertAlmostEqual(1.0, report["donor_correlation"], places=5)
        self.assertTrue(
            watermark_pipeline._background_donor_color_transform_safe(
                report["gains_bgr"], report["biases_bgr"]
            )
        )
        self.assertEqual(0, int(np.count_nonzero(
            np.any(output != source, axis=2) & (protected > 0)
        )))
        self.assertGreater(int(np.count_nonzero(effective)), 0)

    def _dark_smooth_watermark_fixture(self, high_texture=False):
        rng = np.random.default_rng(91)
        height, width = 620, 820
        yy, xx = np.mgrid[:height, :width]
        base = 34.0 + 0.006 * xx + 0.004 * yy
        if high_texture:
            texture = rng.normal(0.0, 12.0, (height, width)).astype(np.float32)
        else:
            coarse = rng.normal(0.0, 1.0, (31, 41)).astype(np.float32)
            texture = cv2.resize(
                coarse, (width, height), interpolation=cv2.INTER_CUBIC
            ) * 1.5
        source = np.stack([
            base + texture,
            base - 2.0 + texture * 0.95,
            base - 4.0 + texture * 0.85,
        ], axis=2)
        source = np.clip(source, 8, 90).astype(np.uint8)

        repair = np.zeros((height, width), np.uint8)
        cv2.putText(
            repair, "2", (366, 348), cv2.FONT_HERSHEY_SIMPLEX,
            1.45, 255, 4, cv2.LINE_AA,
        )
        shadow = cv2.warpAffine(
            repair, np.float32([[1, 0, 0], [0, 1, 2]]), (width, height),
            flags=cv2.INTER_NEAREST, borderMode=cv2.BORDER_CONSTANT,
            borderValue=0,
        )
        repair = cv2.dilate(
            cv2.max(repair, shadow), np.ones((5, 5), np.uint8)
        )
        source[repair > 0] = [230, 230, 230]
        protected = np.zeros((height, width), np.uint8)
        protected[305:360, 405:430] = 255
        core_box = (350, 292, 48, 55)
        return source, repair, protected, core_box

    def test_dark_smooth_surface_uses_roi_inpaint_after_all_donors_fail(self):
        source, repair, protected, core_box = self._dark_smooth_watermark_fixture()
        immutable = source.copy()
        with mock.patch.object(
            watermark_pipeline,
            "_original_repair_watermark_background_from_local_surface",
            side_effect=RuntimeError(
                "WATERMARK_SURFACE_REPAIR_NO_NATURAL_LOCAL_EXEMPLAR"
            ),
        ) as donor_search:
            output, effective, report = (
                watermark_pipeline._repair_watermark_background_from_local_surface(
                    source, repair, protected, core_box, 320.0
                )
            )

        self.assertEqual(4, donor_search.call_count)
        self.assertEqual(
            "same_photo_dark_smooth_surface_telea_local_roi", report["method"]
        )
        self.assertFalse(report["donor_used"])
        self.assertEqual(
            "dark_smooth_local_inpaint", report["donor_search_recovery"]["mode"]
        )
        self.assertLess(report["ring_high_frequency_p90"], 5.5)
        self.assertLess(report["mask_fill_ratio"], 0.90)
        changed = np.any(output != immutable, axis=2)
        self.assertGreater(int(np.count_nonzero(changed)), 0)
        self.assertEqual(0, int(np.count_nonzero(changed & (repair == 0))))
        self.assertEqual(0, int(np.count_nonzero(changed & (protected > 0))))
        self.assertGreater(int(np.count_nonzero(effective)), 0)

    def test_high_texture_dark_surface_still_fails_closed_without_a_donor(self):
        source, repair, protected, core_box = self._dark_smooth_watermark_fixture(
            high_texture=True
        )
        with mock.patch.object(
            watermark_pipeline,
            "_original_repair_watermark_background_from_local_surface",
            side_effect=RuntimeError(
                "WATERMARK_SURFACE_REPAIR_NO_NATURAL_LOCAL_EXEMPLAR"
            ),
        ) as donor_search:
            with self.assertRaisesRegex(
                RuntimeError, "WATERMARK_SURFACE_REPAIR_NO_NATURAL_LOCAL_EXEMPLAR"
            ):
                watermark_pipeline._repair_watermark_background_from_local_surface(
                    source, repair, protected, core_box, 320.0
                )
        self.assertEqual(4, donor_search.call_count)

    def test_existing_fontgpt_candidate_does_not_silently_fallback_to_installed_font(self):
        with tempfile.TemporaryDirectory() as directory:
            model_path = Path(directory) / "fontgpt_v26_35.ttf"
            model_path.write_bytes(b"font candidate")
            native_entry = (
                0.0, "/fonts/inter_display_medium.otf", 0.0, None, {},
                0.0, None, 0, 0, 0.0, 0.0, 1.0, 0.0, 0.0,
            )
            native_preview = (0.0, 0.0, 0.99, 1.0, 0.0, native_entry, {})
            with self.assertRaisesRegex(
                RuntimeError, "WATERMARK_FONTGPT_CANDIDATE_NOT_ACCEPTED"
            ):
                watermark_pipeline._require_fontgpt_accepted_preview(
                    [str(model_path)], [native_preview], [native_preview]
                )

    def test_accepted_fontgpt_candidate_satisfies_model_preview_gate(self):
        with tempfile.TemporaryDirectory() as directory:
            model_path = Path(directory) / "fontgpt_v26_35.ttf"
            model_path.write_bytes(b"font candidate")
            model_entry = (
                0.0, str(model_path), 0.0, None, {}, 0.0, None, 0, 0,
                0.0, 0.0, 1.0, 0.0, 0.0,
            )
            model_preview = (0.0, 0.0, 0.99, 1.0, 0.0, model_entry, {})
            watermark_pipeline._require_fontgpt_accepted_preview(
                [str(model_path)], [model_preview], [model_preview]
            )

    def test_regular_font_candidates_keep_original_shortlist_limits(self):
        coarse = [
            (float(index), f"/fonts/native_{index}.otf", None, 0.0, 1.0)
            for index in range(7)
        ]
        self.assertEqual(
            [f"/fonts/native_{index}.otf" for index in range(3)],
            [item[1] for item in watermark_pipeline._fontgpt_refinement_shortlist(coarse)],
        )
        candidates = [
            (float(index), f"/fonts/native_{index}.otf", None)
            for index in range(7)
        ]
        self.assertEqual(
            [f"/fonts/native_{index}.otf" for index in range(5)],
            [item[1] for item in watermark_pipeline._fontgpt_preview_shortlist(candidates)],
        )


if __name__ == "__main__":
    unittest.main(verbosity=2)