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


def test_validator_accepts_independent_vertical_phase1_and_horizontal_phase2():
    valid = {"valid": True, "score": 0.008}
    calibration = {
        "initial_errors": {
            "binary_stroke": 0.0, "edge_profile_mae": 0.000962,
            "baseline_error_px": 0.5, "center_error_px": 0.0193,
            "coverage_stroke": 0.0,
        },
        "final_errors": {
            "binary_stroke": 0.0, "edge_profile_mae": 0.000962,
            "baseline_error_px": 0.008, "center_error_px": 0.008,
            "coverage_stroke": 0.0,
        },
        "coverage_stroke_comparable": False,
        "phase_1_attempts": 3, "phase_1_required_attempts": 3,
        "phase_1_metric_attempts": {"center_error_px": 0, "baseline_error_px": 3},
        "phase_1_eligible_metrics": ["baseline_error_px"],
        "phase_1_unhandled_metrics": [], "phase_1_complete": True,
        "phase_2_attempts": 3, "phase_2_required_attempts": 3,
        "phase_2_metric_attempts": {"center_error_px": 3, "baseline_error_px": 0},
        "phase_2_metric_success": {"center_error_px": True, "baseline_error_px": False},
        "phase_2_metric_logs": {
            "center_error_px": [valid, valid, valid], "baseline_error_px": [],
        },
        "phase_2_eligible_metrics": ["center_error_px"],
        "phase_2_unhandled_metrics": [], "phase_2_complete": True,
        "adjustments": [valid, valid, valid],
    }
    result = watermark.validate_final_calibration(calibration)
    assert result["current_phase_pass"] is True, result
    assert result["final_precision_pass"] is True, result
    assert result["phase_one_attempts"] == 3, result
    assert result["phase_two_attempts"] == 3, result


def test_validator_accepts_six_phase2_trials_when_both_axes_need_micro_adjustment():
    valid = {"valid": True, "score": 0.008}
    calibration = {
        "initial_errors": {
            "binary_stroke": 0.0, "edge_profile_mae": 0.000962,
            "baseline_error_px": 0.019, "center_error_px": 0.019,
        },
        "final_errors": {
            "binary_stroke": 0.0, "edge_profile_mae": 0.000962,
            "baseline_error_px": 0.009, "center_error_px": 0.008,
        },
        "coverage_stroke_comparable": False,
        "phase_1_attempts": 0, "phase_1_required_attempts": 0,
        "phase_1_metric_attempts": {"center_error_px": 0, "baseline_error_px": 0},
        "phase_1_eligible_metrics": [], "phase_1_unhandled_metrics": [],
        "phase_1_complete": True,
        "phase_2_attempts": 6, "phase_2_required_attempts": 6,
        "phase_2_metric_attempts": {"center_error_px": 3, "baseline_error_px": 3},
        "phase_2_metric_success": {"center_error_px": True, "baseline_error_px": True},
        "phase_2_metric_logs": {
            "center_error_px": [valid, valid, valid],
            "baseline_error_px": [valid, valid, valid],
        },
        "phase_2_eligible_metrics": ["center_error_px", "baseline_error_px"],
        "phase_2_unhandled_metrics": [], "phase_2_complete": True,
        "adjustments": [valid, valid, valid, valid, valid, valid],
    }
    result = watermark.validate_final_calibration(calibration)
    assert result["current_phase_pass"] is True, result
    assert result["final_precision_pass"] is True, result
    assert result["phase_two_attempts"] == 6, result


if __name__ == "__main__":
    test_phase1_vertical_repairs_half_pixel_baseline()
    test_phase2_center_runs_even_when_baseline_is_still_hard_failed()
    test_phase2_vertical_has_three_real_refinement_trials()
    test_phase2_schedules_each_metric_independently()
    test_validator_accepts_independent_vertical_phase1_and_horizontal_phase2()
    test_validator_accepts_six_phase2_trials_when_both_axes_need_micro_adjustment()
    print("CAMERA_WATERMARK_TWO_THRESHOLD_CALIBRATION_PASS")
