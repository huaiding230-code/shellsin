#!/usr/bin/env python3
"""Regression tests for final PNG antialias readback over photo backgrounds."""
from __future__ import annotations

import unittest

import cv2
import numpy as np

import gpt_android_watermark_pipeline as pipeline


class FinalPngEdgeReadbackTest(unittest.TestCase):
    def _compose(self, alpha: np.ndarray):
        height, width = alpha.shape
        pad = 12
        canvas_h, canvas_w = height + pad * 2, width + pad * 2
        yy, xx = np.mgrid[:canvas_h, :canvas_w]
        base = (194.0 + 0.21 * xx + 0.13 * yy +
                4.0 * np.sin(xx / 4.0) + 3.0 * np.cos(yy / 5.0)).astype(np.float32)
        background = np.stack((base, base + 2.0, base + 4.0), axis=2)
        white = np.asarray([254.0, 255.0, 255.0], dtype=np.float32)
        core = np.zeros((canvas_h, canvas_w), dtype=np.float32)
        core[pad:pad + height, pad:pad + width] = alpha
        shadow = cv2.GaussianBlur(core, (0, 0), 2.0) * 46.0
        shadow[core >= 0.5] = 0.0
        shadow_delta = np.repeat(shadow[:, :, None], 3, axis=2)
        output = np.clip(
            background * (1.0 - core[:, :, None]) +
            white[None, None, :] * core[:, :, None] - shadow_delta,
            0.0, 255.0,
        ).astype(np.uint8)
        bbox = (pad, pad, width, height)
        context = {
            "rendered_bbox_xywh": list(bbox),
            "crop_origin_xy": [pad - 4, pad - 4],
            "background_bgr": background[pad - 4:pad + height + 4,
                                          pad - 4:pad + width + 4].copy(),
            "shadow_delta_bgr": shadow_delta[pad - 4:pad + height + 4,
                                               pad - 4:pad + width + 4].copy(),
            "white_color_bgr": white.copy(),
        }
        encoded_ok, encoded = cv2.imencode(".png", output)
        self.assertTrue(encoded_ok)
        decoded = cv2.imdecode(encoded, cv2.IMREAD_COLOR)
        return decoded, bbox, context

    def _smooth_five(self):
        scale = 16
        high = np.zeros((88 * scale, 59 * scale), dtype=np.uint8)
        cv2.putText(
            high, "5", (8 * scale, 67 * scale), cv2.FONT_HERSHEY_SIMPLEX,
            2.15 * scale, 255, 8 * scale, cv2.LINE_8,
        )
        return cv2.resize(high, (59, 88), interpolation=cv2.INTER_AREA).astype(np.float32) / 255.0

    def test_reference_background_recovers_antialias_from_exact_png(self):
        output, bbox, context = self._compose(self._smooth_five())
        report = pipeline._measure_final_output_edge_jaggedness(output, bbox, context)
        self.assertTrue(report["pass"], report)
        self.assertEqual(
            "final_composited_output_exact_png_unmixed_with_reference_background_and_shadow",
            report["method"],
        )
        self.assertEqual("exact_output_png_pixels", report["measurement_source"])
        self.assertGreaterEqual(report["diagonal_antialias_coverage_ratio"], 0.18)
        self.assertGreaterEqual(report["partial_gray_level_count"], 5)
        self.assertLess(report["readback_rgb_rmse"], 1.0)

    def test_reference_readback_still_rejects_hard_staircase(self):
        smooth = self._smooth_five()
        hard = (smooth >= 0.5).astype(np.float32)
        output, bbox, context = self._compose(hard)
        report = pipeline._measure_final_output_edge_jaggedness(output, bbox, context)
        self.assertFalse(report["pass"], report)
        self.assertLess(report["diagonal_antialias_coverage_ratio"], 0.18)

    def test_reference_readback_preserves_partial_pixel_levels_after_png_roundtrip(self):
        output, bbox, context = self._compose(self._smooth_five())
        report = pipeline._measure_final_output_edge_jaggedness(output, bbox, context)
        self.assertGreaterEqual(report["edge_boundary_samples"], 8)
        self.assertGreaterEqual(report["diagonal_boundary_samples"], 8)
        self.assertGreaterEqual(report["partial_gray_level_count"], 5)

    def test_reference_context_must_match_the_target_bbox(self):
        output, bbox, context = self._compose(self._smooth_five())
        context["rendered_bbox_xywh"] = [bbox[0] + 1, bbox[1], bbox[2], bbox[3]]
        with self.assertRaisesRegex(RuntimeError, "REFERENCE_CONTEXT_TARGET_MISMATCH"):
            pipeline._measure_final_output_edge_jaggedness(output, bbox, context)

    def test_generated_alpha_is_the_edge_gate_even_on_near_white_background(self):
        alpha = self._smooth_five()
        report = pipeline._measure_generated_glyph_alpha_edge_jaggedness(alpha)
        self.assertTrue(report["pass"], report)
        self.assertEqual(
            "generated_glyph_alpha_before_background_and_shadow_composite",
            report["method"],
        )
        self.assertGreaterEqual(report["partial_gray_level_count"], 5)
        self.assertGreaterEqual(report["diagonal_antialias_coverage_ratio"], 0.18)

    def test_generated_alpha_rejects_hard_staircase_directly(self):
        hard = (self._smooth_five() >= 0.5).astype(np.float32)
        report = pipeline._measure_generated_glyph_alpha_edge_jaggedness(hard)
        self.assertFalse(report["pass"], report)
        self.assertEqual(0, report["partial_gray_level_count"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
