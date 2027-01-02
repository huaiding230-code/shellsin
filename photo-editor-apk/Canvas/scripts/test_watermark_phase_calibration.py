"""Regression tests for camera-watermark dual-threshold placement calibration."""
import cv2
import numpy as np

import gpt_android_watermark_pipeline as watermark


class ProbeEngine:
    EXPECTED_HOLES = {"5": 0}

    @staticmethod
    def _hole_count(mask):
        components = cv2.connectedComponents((mask > 0).astype(np.uint8), 8)[0] - 1
        return 0 if components == 1 else 99

    _stroke_width = staticmethod(watermark._stroke_width)


def make_five():
    alpha = np.zeros((40, 32), dtype=np.uint8)
    cv2.putText(alpha, "5", (2, 31), cv2.FONT_HERSHEY_SIMPLEX,
                1.0, 255, 3, cv2.LINE_AA)
    return alpha


def test_phase1_vertical_repairs_half_pixel_baseline():
    alpha = make_five()
    top = 10
    source_baseline = top + watermark._subpixel_alpha_y_baseline(alpha)
    target_baseline = source_baseline - 0.5
    stroke = watermark._stroke_width((alpha >= 128).astype(np.uint8))
    before_height = watermark._subpixel_alpha_y_cap_height(alpha)

    result = watermark._phase1_refine_vertical(
        ProbeEngine(), "5", alpha, top, target_baseline, stroke, 0.000962, 0.0193
    )

    assert result["attempts"] == 3, result
    assert result["baseline_error"] < 0.1, result
    assert abs(watermark._subpixel_alpha_y_cap_height(result["placed"]) - before_height) < 0.1
    assert len(result["candidate_log"]) == 3


def test_phase2_center_runs_even_when_baseline_is_still_hard_failed():
    errors = {
        "binary_stroke": 0.0,
        "edge_profile_mae": 0.000962,
        "baseline_error_px": 0.5,
        "center_error_px": 0.0193128363634969,
    }
    eligible = watermark._phase2_eligible_metrics(errors)
    assert eligible == ["center_error_px"], eligible

    alpha = make_five()
    left = 12
    target_center = left + watermark._subpixel_alpha_x_center(alpha) - errors["center_error_px"]
    stroke = watermark._stroke_width((alpha >= 128).astype(np.uint8))
    result = watermark._phase2_refine_horizontal(
        ProbeEngine(), "5", alpha, left, target_center, stroke,
        errors["edge_profile_mae"], errors["baseline_error_px"]
    )
    assert result["attempts"] == 3, result
    assert result["center_error"] < 0.01, result
    assert len(result["candidate_log"]) == 3


def test_phase2_vertical_has_three_real_refinement_trials():
    alpha = make_five()
    top = 10
    target_baseline = top + watermark._subpixel_alpha_y_baseline(alpha) - 0.05
    stroke = watermark._stroke_width((alpha >= 128).astype(np.uint8))
    result = watermark._phase2_refine_vertical(
        ProbeEngine(), "5", alpha, top, target_baseline, stroke, 0.000962, 0.0
    )
    assert result["attempts"] == 3, result
    assert result["baseline_error"] < 0.01, result
    assert len(result["candidate_log"]) == 3


def test_phase2_schedules_each_metric_independently():
    assert watermark._phase2_eligible_metrics({
        "binary_stroke": 0.0,
        "edge_profile_mae": 0.000962,
        "baseline_error_px": 0.019,
        "center_error_px": 0.019,
    }) == ["center_error_px", "baseline_error_px"]


if __name__ == "__main__":
    test_phase1_vertical_repairs_half_pixel_baseline()
    test_phase2_center_runs_even_when_baseline_is_still_hard_failed()
    test_phase2_vertical_has_three_real_refinement_trials()
    test_phase2_schedules_each_metric_independently()
    print("CAMERA_WATERMARK_TWO_THRESHOLD_CALIBRATION_PASS")
