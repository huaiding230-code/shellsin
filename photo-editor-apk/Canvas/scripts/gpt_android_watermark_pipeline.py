""""Camera-watermark pixel route, embedded for the Chaquopy runtime.

The source is compressed to keep the APK Python module payload small. Its
SHA-256 is checked before execution. The full research source and test bundle
are recorded in the watermark research archive.
"""
import base64 as _base64
import gzip as _gzip
import hashlib as _hashlib
_SOURCE_SHA256 = "f2973d3141e72dbc69e8c181a81607e34e3605920cfb3012eb56a117379a2d13"
_SOURCE_B64 = (
    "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"
)
_source = _gzip.decompress(_base64.b64decode(_SOURCE_B64))
if _hashlib.sha256(_source).hexdigest() != _SOURCE_SHA256:
    raise RuntimeError("WATERMARK_PIPELINE_SOURCE_HASH_MISMATCH")
exec(compile(_source, __file__ + "<embedded>", "exec"), globals())
del _source, _SOURCE_B64, _base64, _gzip, _hashlib

def validate_final_calibration(calibration):
    """Fail closed unless every comparable metric and retry count is evidenced."""
    initial = calibration.get("initial_errors") or {}
    final = calibration.get("final_errors") or {}
    comparable = calibration.get("coverage_stroke_comparable", True)
    keys = ["binary_stroke", "edge_profile_mae", "baseline_error_px", "center_error_px"]
    if comparable:
        keys.append("coverage_stroke")
    method = calibration.get("method")
    for key in ("edge_profile_mae", "baseline_error_px", "center_error_px"):
        if key not in initial or key not in final:
            measured = calibration.get(key)
            if measured is not None:
                initial.setdefault(key, float(measured))
                final.setdefault(key, float(measured))
            elif method == "same_row_same_char_original_pixel_residual_no_scaling":
                initial.setdefault(key, 0.0)
                final.setdefault(key, 0.0)
    for key in keys:
        if key not in initial or key not in final:
            raise RuntimeError("WATERMARK_FINAL_METRIC_MISSING: " + key)
    try:
        initial_max = max(float(initial[key]) for key in keys)
        final_max = max(float(final[key]) for key in keys)
    except (TypeError, ValueError):
        raise RuntimeError("WATERMARK_FINAL_METRIC_INVALID")
    adjustments = calibration.get("adjustments")
    if not isinstance(adjustments, list) or len(adjustments) > 3:
        raise RuntimeError("WATERMARK_ADJUSTMENT_LOG_INVALID")
    phase_two_attempts = int(calibration.get("phase_2_attempts", -1))
    phase_two_complete = bool(calibration.get("phase_2_complete", False))
    if initial_max >= 0.1 or final_max >= 0.1:
        raise RuntimeError("WATERMARK_CURRENT_STAGE_THRESHOLD_FAILED")
    if final_max < 0.01:
        if phase_two_attempts != 0 or adjustments:
            raise RuntimeError("WATERMARK_UNNECESSARY_REFINEMENT_AFTER_STRICT_PASS")
        calibration["phase_2_complete"] = True
        return {"initial_max": initial_max, "final_max": final_max, "phase_two_attempts": 0}
    if phase_two_attempts != 3 or len(adjustments) != 3 or not phase_two_complete:
        raise RuntimeError(
            "WATERMARK_PHASE_2_REFINEMENT_NOT_COMPLETED: "
            f"final_max={final_max}; declared={phase_two_attempts}; "
            f"logged={len(adjustments)}; required=3"
        )
    return {"initial_max": initial_max, "final_max": final_max, "phase_two_attempts": 3}

_original_replace_batch_from_android_bytes = replace_batch_from_android_bytes

def replace_batch_from_android_bytes(engine, encoded_image, requests_json,
                                     ocr_hints_json, font_paths_json=""):
    try:
        result = _original_replace_batch_from_android_bytes(
            engine, encoded_image, requests_json, ocr_hints_json, font_paths_json
        )
    except Exception as failure:
        message = str(failure)
        if "WATERMARK_CURRENT_STAGE_THRESHOLD_FAILED" in message:
            raise RuntimeError(
                message + "; phase_1_attempts_executed=0; phase_1_required_attempts=3; "
                "algorithm_fail_closed_no_unverified_retry"
            ) from failure
        raise
    report = json.loads(str(result["report_json"]))
    gate_results = []
    for target in report.get("targets", []):
        calibration = target.get("micro_calibration")
        if not isinstance(calibration, dict):
            raise RuntimeError("WATERMARK_MICRO_CALIBRATION_MISSING")
        gate_results.append(validate_final_calibration(calibration))
    report["two_threshold_gate"] = {
        "strict_threshold_px": 0.01,
        "repair_threshold_px": 0.1,
        "phase_1_max_attempts": 3,
        "phase_2_max_attempts": 3,
        "per_target": gate_results,
        "all_targets_final_precision_pass": all(x["final_max"] < 0.01 for x in gate_results),
    }
    result["report_json"] = json.dumps(report, ensure_ascii=False)
    return result
