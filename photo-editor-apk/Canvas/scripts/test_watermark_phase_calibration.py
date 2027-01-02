"""Regression tests for camera-watermark dual-threshold placement calibration."""
import cv2
import json
import numpy as np

import gpt_android_watermark_pipeline as watermark


class ProbeEngine:
    EXPECTED_HOLES = {"5": 0}

    @staticmethod
    def _hole_count(mask):
        components = cv2.connectedComponents((mask > 0).astype(np.uint8), 8)[0] - 1
        return 0 if components == 1 else 99

    _stroke_width = staticmethod(watermark._stroke_width)


def valid_edge_jaggedness():
    return {
        "method": "final_white_core_boundary_and_diagonal_coverage",
        "edge_boundary_samples": 120,
        "antialias_coverage_ratio": 0.24,
        "diagonal_boundary_samples": 80,
        "diagonal_antialias_coverage_ratio": 0.42,
        "partial_gray_level_count": 18,
        "pass": True,
    }


def make_five():
    alpha = np.zeros((40, 32), dtype=np.uint8)
    cv2.putText(alpha, "5", (2, 31), cv2.FONT_HERSHEY_SIMPLEX,
                1.0, 255, 3, cv2.LINE_AA)
    return alpha


def test_alpha_centered_candidate_exposes_post_alignment_binary_stroke_error_before_acceptance():
    # This asymmetric 5 reproduces the previous two-stage placement bug: the
    # candidate first passed stroke scoring at its bbox center, then a later
    # 0.12px alpha-center translation changed its binary stroke width.
    source = np.zeros((25, 80), dtype=np.uint8)
    cv2.putText(source, "5", (2, 20), cv2.FONT_HERSHEY_SIMPLEX,
                (20 - 4) / 30.0, 255, 9, cv2.LINE_AA)
    yy, xx = np.where(source >= 128)
    assert len(xx) > 0
    target_center = 20.0

    # Reproduce the old bbox-centered preview. It appears to match its own
    # measured stroke width exactly before the later center correction.
    bbox_center = (float(xx.min()) + float(xx.max()) + 1.0) / 2.0
    left_float = target_center - bbox_center
    left_floor = int(np.floor(left_float))
    frac_x = left_float - left_floor
    pad = 3
    old_preview = cv2.warpAffine(
        source.astype(np.float32),
        np.float32([[1, 0, frac_x + pad], [0, 1, 0]]),
        (source.shape[1] + 2 * pad + 1, source.shape[0]),
        flags=cv2.INTER_LINEAR, borderMode=cv2.BORDER_CONSTANT, borderValue=0,
    )
    old_left = left_floor - pad
    preview_width = watermark._stroke_width((old_preview >= 128).astype(np.uint8))
    old_center_error = abs(
        old_left + watermark._subpixel_alpha_x_center(old_preview) - target_center
    )
    assert old_center_error >= 0.1

    class ProbeEngine:
        EXPECTED_HOLES = {"5": 0}
        _stroke_width = staticmethod(watermark._stroke_width)
        @staticmethod
        def _hole_count(mask):
            return 0 if cv2.connectedComponents((mask > 0).astype(np.uint8), 8)[0] - 1 == 1 else 99

    delayed = watermark._phase1_refine_horizontal(
        ProbeEngine(), "5", old_preview, old_left, target_center,
        preview_width, 0.0, 0.0
    )
    assert delayed["attempts"] == 3
    assert delayed["binary_stroke_error"] >= 0.1

    # New candidate placement solves the alpha-edge center directly from the
    # immutable glyph, so its width metric is measured on the final placement.
    placed, placed_left, report = watermark._place_alpha_centered_x(
        source, target_center, pad=3
    )
    final_center_error = abs(
        placed_left + watermark._subpixel_alpha_x_center(placed) - target_center
    )
    final_width = watermark._stroke_width((placed >= 128).astype(np.uint8))
    assert final_center_error < 0.001, report
    assert abs(final_width - preview_width) >= 0.1
    assert report["resample_source"] == "immutable_input_alpha"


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
        "edge_jaggedness": valid_edge_jaggedness(),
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
        "edge_jaggedness": valid_edge_jaggedness(),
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


def test_validator_rejects_missing_final_edge_jaggedness():
    try:
        watermark.validate_final_calibration({})
    except RuntimeError as failure:
        assert "WATERMARK_FINAL_EDGE_JAGGEDNESS_MISSING" in str(failure), failure
    else:
        raise AssertionError("missing edge-jaggedness report was accepted")


def test_validator_rejects_jagged_final_white_core():
    edge = valid_edge_jaggedness()
    edge["pass"] = False
    edge["antialias_coverage_ratio"] = 0.01
    try:
        watermark.validate_final_calibration({"edge_jaggedness": edge})
    except RuntimeError as failure:
        assert "WATERMARK_FINAL_EDGE_JAGGEDNESS_FAILED" in str(failure), failure
    else:
        raise AssertionError("jagged final white-core edge was accepted")


def test_final_output_readback_rejects_hard_staircase_and_accepts_smooth_digit():
    height = width = 96
    yy, xx = np.mgrid[0:height, 0:width]
    background_gray = np.clip(34.0 + 0.12 * xx + 0.08 * yy, 0, 255).astype(np.uint8)
    background = np.repeat(background_gray[:, :, None], 3, axis=2)

    hard = np.zeros((height, width), dtype=np.uint8)
    cv2.putText(
        hard, "5", (22, 70), cv2.FONT_HERSHEY_SIMPLEX, 1.55, 255, 4, cv2.LINE_8
    )
    high = np.zeros((height * 8, width * 8), dtype=np.uint8)
    cv2.putText(
        high, "5", (22 * 8, 70 * 8), cv2.FONT_HERSHEY_SIMPLEX,
        1.55 * 8, 255, 4 * 8, cv2.LINE_8
    )
    smooth = cv2.resize(
        high, (width, height), interpolation=cv2.INTER_AREA
    )
    outputs = []
    for alpha in (hard, smooth):
        coverage = alpha.astype(np.float32)[:, :, None] / 255.0
        output = np.clip(
            background.astype(np.float32) * (1.0 - coverage) +
            250.0 * coverage,
            0, 255
        ).astype(np.uint8)
        ys, xs = np.where(alpha > 0)
        bbox = (
            int(xs.min()), int(ys.min()),
            int(xs.max() - xs.min() + 1), int(ys.max() - ys.min() + 1)
        )
        outputs.append(watermark._measure_final_output_edge_jaggedness(output, bbox))

    assert outputs[0]["pass"] is False, outputs[0]
    assert outputs[1]["pass"] is True, outputs[1]
    assert outputs[1]["measurement_source"] == "exact_output_png_pixels"


def test_missing_edge_report_is_measured_from_actual_final_output_png():
    height = width = 96
    background = np.full((height, width, 3), 32, dtype=np.uint8)
    high = np.zeros((height * 8, width * 8), dtype=np.uint8)
    cv2.putText(
        high, "5", (22 * 8, 70 * 8), cv2.FONT_HERSHEY_SIMPLEX,
        1.55 * 8, 255, 4 * 8, cv2.LINE_8
    )
    alpha = cv2.resize(high, (width, height), interpolation=cv2.INTER_AREA)
    coverage = alpha.astype(np.float32)[:, :, None] / 255.0
    output = np.clip(
        background.astype(np.float32) * (1.0 - coverage) +
        250.0 * coverage,
        0, 255
    ).astype(np.uint8)
    ys, xs = np.where(alpha > 0)
    bbox = [
        int(xs.min()), int(ys.min()),
        int(xs.max() - xs.min() + 1), int(ys.max() - ys.min() + 1)
    ]
    success, encoded = cv2.imencode(".png", output)
    assert success
    result = {
        "output_png": encoded.tobytes(),
        "target_geometry_json": json.dumps([{"rendered_bbox_xywh": bbox}]),
    }
    report = {"targets": [{"micro_calibration": {"initial_errors": {}, "final_errors": {}}}]}

    measured = watermark._populate_missing_final_edge_reports(result, report)

    assert len(measured) == 1
    edge = report["targets"][0]["micro_calibration"]["edge_jaggedness"]
    assert edge["measurement_source"] == "exact_output_png_pixels"
    assert edge["rendered_bbox_xywh"] == bbox
    assert edge["pass"] is True
    assert report["final_edge_readback"]["measured_target_indices"] == [0]




if __name__ == "__main__":
    test_alpha_centered_candidate_exposes_post_alignment_binary_stroke_error_before_acceptance()
    test_phase1_vertical_repairs_half_pixel_baseline()
    test_phase2_center_runs_even_when_baseline_is_still_hard_failed()
    test_phase2_vertical_has_three_real_refinement_trials()
    test_phase2_schedules_each_metric_independently()
    test_validator_accepts_independent_vertical_phase1_and_horizontal_phase2()
    test_validator_accepts_six_phase2_trials_when_both_axes_need_micro_adjustment()
    test_validator_rejects_missing_final_edge_jaggedness()
    test_validator_rejects_jagged_final_white_core()
    test_final_output_readback_rejects_hard_staircase_and_accepts_smooth_digit()
    test_missing_edge_report_is_measured_from_actual_final_output_png()
    print("CAMERA_WATERMARK_TWO_THRESHOLD_CALIBRATION_PASS")
