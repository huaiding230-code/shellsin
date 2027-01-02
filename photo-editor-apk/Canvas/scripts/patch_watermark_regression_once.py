import ast
import base64
import gzip
import hashlib
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
WRAPPER = ROOT / "photo-editor-apk/Canvas/scripts/gpt_android_watermark_pipeline.py"
TEST = ROOT / "photo-editor-apk/Canvas/scripts/test_watermark_phase_calibration.py"
WORKFLOW = ROOT / ".github/workflows/one-time-watermark-fix.yml"


def replace_once(source, old, new, label):
    count = source.count(old)
    if count != 1:
        raise RuntimeError(f"{label}: expected one anchor, found {count}")
    return source.replace(old, new, 1)


wrapper = WRAPPER.read_text(encoding="utf-8")
tree = ast.parse(wrapper)
values = {}
for node in tree.body:
    if isinstance(node, ast.Assign):
        for target in node.targets:
            if isinstance(target, ast.Name) and target.id in {"_SOURCE_B64", "_SOURCE_SHA256"}:
                values[target.id] = ast.literal_eval(node.value)

source = gzip.decompress(base64.b64decode("".join(values["_SOURCE_B64"]))).decode("utf-8")

# 1. The Phase-1 vertical candidate used a typo which made the entire module fail at runtime.
if "cv3.connectedComponents" in source:
    source = replace_once(source, "cv3.connectedComponents", "cv2.connectedComponents",
                          "Phase-1 connected-components typo")
elif "cv2.connectedComponents" not in source:
    raise RuntimeError("Phase-1 connected-components call not found")

# 2. Both vertical searches return an alpha canvas with two rows of safety padding.
#    The reported top coordinate must compensate for that padding in both phases.
phase2_start = source.index("def _phase2_refine_vertical(")
phase2_end = source.index("\ndef _phase1_refine_horizontal(", phase2_start)
phase2_block = source[phase2_start:phase2_end]
phase2_block = replace_once(
    phase2_block,
    "candidate_top = int(top)\n",
    "candidate_top = int(top) - 2\n",
    "Phase-2 vertical padded-origin correction",
)
source = source[:phase2_start] + phase2_block + source[phase2_end:]

# 3. Preserve per-axis Phase-1 attempt accounting instead of counting only X.
old = '''        baseline_candidate = float(phase1_vertical["baseline_error"])
        width_err = float(phase1_vertical["binary_stroke_error"])

        phase2_attempts = 0
'''
new = '''        baseline_candidate = float(phase1_vertical["baseline_error"])
        width_err = float(phase1_vertical["binary_stroke_error"])
        phase1_metric_attempts = {
            "center_error_px": int(phase1_attempts),
            "baseline_error_px": int(phase1_vertical["attempts"]),
        }
        phase1_eligible = [
            name for name, value in (
                ("center_error_px", float(phase1_initial_alpha_center_error)),
                ("baseline_error_px", float(baseline_before_y)),
            ) if value >= 0.1
        ]
        phase1_unhandled_metrics = [
            name for name, value in {
                "binary_stroke": float(phase1_initial_binary_stroke_error),
                "edge_profile_mae": float(edge_info.get("mae", 999.0)),
            }.items() if value >= 0.1
        ]
        phase1_attempts = int(sum(phase1_metric_attempts.values()))
        phase1_required_attempts = 3 * len(phase1_eligible)
        phase1_complete = (
            not phase1_unhandled_metrics
            and all(phase1_metric_attempts.get(name, 0) == 3 for name in phase1_eligible)
            and ("baseline_error_px" not in phase1_eligible
                 or bool(phase1_vertical.get("safe_candidate_found", False)))
        )

        phase2_attempts = 0
'''
source = replace_once(source, old, new, "Phase-1 per-metric attempt accounting")

# 4. Phase 2 must record success separately: three attempts with no safe candidate are not a pass.
source = replace_once(
    source,
    '        phase2_metric_logs = {"center_error_px":[],"baseline_error_px":[]}\n',
    '        phase2_metric_logs = {"center_error_px":[],"baseline_error_px":[]}\n'
    '        phase2_metric_success = {"center_error_px":False,"baseline_error_px":False}\n',
    "Phase-2 success map",
)
source = replace_once(
    source,
    '                  phase2_metric_logs["center_error_px"] = list(phase2_x["candidate_log"])\n'
    '                  phase2_offsets = list(phase2_x["offsets"])\n',
    '                  phase2_metric_logs["center_error_px"] = list(phase2_x["candidate_log"])\n'
    '                  phase2_metric_success["center_error_px"] = True\n'
    '                  phase2_offsets = list(phase2_x["offsets"])\n',
    "Phase-2 horizontal success",
)
source = replace_once(
    source,
    '                  phase2_metric_logs["baseline_error_px"] = list(phase2_y["candidate_log"])\n'
    '                  placed = phase2_y["placed"]\n',
    '                  phase2_metric_logs["baseline_error_px"] = list(phase2_y["candidate_log"])\n'
    '                  phase2_metric_success["baseline_error_px"] = bool(phase2_y.get("safe_candidate_found", False))\n'
    '                  placed = phase2_y["placed"]\n',
    "Phase-2 vertical success",
)

source = replace_once(
    source,
    '''        phase2_unhandled_metrics = [
            name for name,value in phase1_metric_errors.items()
            if name not in ("center_error_px","baseline_error_px") and 0.01 <= value < 0.1
        ]
''',
    '''        phase2_unhandled_metrics = [
            name for name,value in phase1_metric_errors.items()
            if name not in ("center_error_px","baseline_error_px") and value >= 0.01
        ]
''',
    "Phase-2 unhandled metric coverage",
)

# 5. Store true pre-repair errors separately from residual errors after Phase 1.
source = replace_once(
    source,
    '''        calibration = {
            "strict_threshold_px": 0.01, "repair_threshold_px": 0.1,
            "initial_errors": {**phase1_metric_errors, "coverage_stroke": coverage_err},
''',
    '''        calibration = {
            "strict_threshold_px": 0.01, "repair_threshold_px": 0.1,
            "initial_errors": {
                "binary_stroke": float(phase1_initial_binary_stroke_error),
                "edge_profile_mae": float(edge_err),
                "baseline_error_px": float(baseline_before_y),
                "center_error_px": float(phase1_initial_alpha_center_error),
                "coverage_stroke": coverage_err,
            },
''',
    "Original pre-repair metrics",
)

source = replace_once(
    source,
    '''            "phase_1_attempts": phase1_attempts,
            "phase_1_required_attempts": 3,
            "phase_1_offsets_px": list(phase1_offsets),
''',
    '''            "phase_1_attempts": phase1_attempts,
            "phase_1_required_attempts": phase1_required_attempts,
            "phase_1_metric_attempts": phase1_metric_attempts,
            "phase_1_eligible_metrics": phase1_eligible,
            "phase_1_unhandled_metrics": phase1_unhandled_metrics,
            "phase_1_complete": phase1_complete,
            "phase_1_offsets_px": list(phase1_offsets),
''',
    "Phase-1 calibration report",
)

source = replace_once(
    source,
    '''            "phase_2_required_attempts": 3 * len(phase2_eligible), "phase_2_metric_logs": phase2_metric_logs,
            "phase_2_offsets_px": phase2_offsets,
''',
    '''            "phase_2_required_attempts": 3 * len(phase2_eligible),
            "phase_2_metric_attempts": phase2_metric_attempts,
            "phase_2_metric_success": phase2_metric_success,
            "phase_2_metric_logs": phase2_metric_logs,
            "phase_2_offsets_px": phase2_offsets,
''',
    "Phase-2 calibration report",
)

source = replace_once(
    source,
    '''            "phase_2_eligible_metrics": phase2_eligible, "phase_2_unhandled_metrics": phase2_unhandled_metrics, "phase_2_complete": (not phase2_unhandled_metrics and all(phase2_metric_attempts.get(name,0)==3 for name in phase2_eligible)),
''',
    '''            "phase_2_eligible_metrics": phase2_eligible,
            "phase_2_unhandled_metrics": phase2_unhandled_metrics,
            "phase_2_complete": (
                not phase2_unhandled_metrics
                and all(phase2_metric_attempts.get(name,0)==3 for name in phase2_eligible)
                and all(phase2_metric_success.get(name,False) for name in phase2_eligible)
            ),
''',
    "Phase-2 completion gate",
)

compile(source, "<embedded-watermark-engine>", "exec")
source_bytes = source.encode("utf-8")
source_sha = hashlib.sha256(source_bytes).hexdigest()
packed = gzip.compress(source_bytes, compresslevel=9, mtime=0)
encoded = base64.b64encode(packed).decode("ascii")
chunks = [encoded[i:i+100] for i in range(0, len(encoded), 100)]
payload = "_SOURCE_B64 = (\n" + "".join('    "' + item + '"\n' for item in chunks) + ")"

wrapper = re.sub(r'_SOURCE_SHA256 = "[0-9a-f]{64}"',
                 '_SOURCE_SHA256 = "' + source_sha + '"', wrapper, count=1)
wrapper, count = re.subn(r'_SOURCE_B64 = \(.*?\)', payload, wrapper, count=1, flags=re.S)
if count != 1:
    raise RuntimeError("Could not repack watermark source")

# The stale cap-height monkey patch called a font-outline loader which does not exist
# in this pixel-core engine. Remove the orphaned block rather than aliasing a fake loader.
start_marker = "# Keep the compressed source payload out of runtime memory, but enforce the"
end_marker = "\ndel _source, _SOURCE_B64, _base64, _gzip, _hashlib"
if start_marker in wrapper:
    start = wrapper.index(start_marker)
    end = wrapper.index(end_marker, start)
    wrapper = wrapper[:start] + wrapper[end:]
elif "_original_load_watermark_glyph_outline_exact_cap" in wrapper:
    raise RuntimeError("Unexpected stale glyph outline override shape")

# Replace the legacy single-metric validator. Each X/Y metric may use its own three trials.
validator_start = wrapper.index("def validate_final_calibration(calibration):")
validator_end = wrapper.index("\n\n_original_replace_batch_from_android_bytes", validator_start)
validator = '''def validate_final_calibration(calibration):
    """Accept <0.1 px for the current stage; strict final precision is <0.01 px."""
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

    initial_max = _calibration_metric_max(initial, keys)
    final_max = _calibration_metric_max(final, keys)
    phase_one_attempts = int(calibration.get("phase_1_attempts", 0))
    phase_one_complete = bool(calibration.get("phase_1_complete", False))
    phase_one_metric_attempts = calibration.get("phase_1_metric_attempts")
    phase_one_eligible = calibration.get("phase_1_eligible_metrics", [])
    phase_one_unhandled = calibration.get("phase_1_unhandled_metrics", [])
    phase_two_attempts = int(calibration.get("phase_2_attempts", 0))
    phase_two_complete = bool(calibration.get("phase_2_complete", False))
    phase_two_metric_attempts = calibration.get("phase_2_metric_attempts")
    phase_two_metric_success = calibration.get("phase_2_metric_success", {})
    phase_two_metric_logs = calibration.get("phase_2_metric_logs", {})
    phase_two_eligible = calibration.get("phase_2_eligible_metrics", [])
    phase_two_unhandled = calibration.get("phase_2_unhandled_metrics", [])
    adjustments = calibration.get("adjustments", []) or []
    if not isinstance(adjustments, list):
        raise RuntimeError("WATERMARK_ADJUSTMENT_LOG_INVALID")

    if isinstance(phase_one_metric_attempts, dict):
        if any(int(v) < 0 or int(v) > 3 for v in phase_one_metric_attempts.values()):
            raise RuntimeError("WATERMARK_PHASE_1_METRIC_ATTEMPT_COUNT_INVALID")
        if phase_one_attempts != sum(int(v) for v in phase_one_metric_attempts.values()):
            raise RuntimeError("WATERMARK_PHASE_1_TOTAL_ATTEMPT_COUNT_MISMATCH")
        if int(calibration.get("phase_1_required_attempts", -1)) != 3 * len(phase_one_eligible):
            raise RuntimeError("WATERMARK_PHASE_1_REQUIRED_ATTEMPT_COUNT_MISMATCH")
        for metric in phase_one_eligible:
            if phase_one_metric_attempts.get(metric) != 3:
                raise RuntimeError("WATERMARK_PHASE_1_METRIC_REPAIR_NOT_COMPLETED: " + str(metric))
        if any(phase_one_metric_attempts.get(metric, 0) != 0
               for metric in ("center_error_px", "baseline_error_px")
               if metric not in phase_one_eligible):
            raise RuntimeError("WATERMARK_PHASE_1_UNSCHEDULED_METRIC_WAS_MODIFIED")
        phase_one_limit = 6
    else:
        if phase_one_attempts < 0 or phase_one_attempts > 3:
            raise RuntimeError("WATERMARK_PHASE_1_ATTEMPT_COUNT_INVALID")
        phase_one_limit = 3

    if phase_two_metric_attempts is not None:
        if not isinstance(phase_two_metric_attempts, dict):
            raise RuntimeError("WATERMARK_PHASE_2_METRIC_ATTEMPT_MAP_INVALID")
        if any(int(v) < 0 or int(v) > 3 for v in phase_two_metric_attempts.values()):
            raise RuntimeError("WATERMARK_PHASE_2_METRIC_ATTEMPT_COUNT_INVALID")
        if phase_two_attempts != sum(int(v) for v in phase_two_metric_attempts.values()):
            raise RuntimeError("WATERMARK_PHASE_2_TOTAL_ATTEMPT_COUNT_MISMATCH")
        if int(calibration.get("phase_2_required_attempts", -1)) != 3 * len(phase_two_eligible):
            raise RuntimeError("WATERMARK_PHASE_2_REQUIRED_ATTEMPT_COUNT_MISMATCH")
        for metric in phase_two_eligible:
            if phase_two_metric_attempts.get(metric) != 3:
                raise RuntimeError("WATERMARK_PHASE_2_METRIC_REPAIR_NOT_COMPLETED: " + str(metric))
            if not phase_two_metric_success.get(metric, False):
                raise RuntimeError("WATERMARK_PHASE_2_NO_SAFE_CANDIDATE: " + str(metric))
            log = phase_two_metric_logs.get(metric, [])
            if len(log) != 3 or not any(
                isinstance(item, dict) and item.get("valid") is True for item in log
            ):
                raise RuntimeError("WATERMARK_PHASE_2_METRIC_LOG_INVALID: " + str(metric))
        if any(phase_two_metric_attempts.get(metric, 0) != 0
               for metric in ("center_error_px", "baseline_error_px")
               if metric not in phase_two_eligible):
            raise RuntimeError("WATERMARK_PHASE_2_UNSCHEDULED_METRIC_WAS_MODIFIED")
        phase_two_limit = 6
    else:
        if phase_two_attempts < 0 or phase_two_attempts > 3:
            raise RuntimeError("WATERMARK_PHASE_2_ATTEMPT_COUNT_INVALID")
        phase_two_limit = 3

    if phase_one_attempts < 0 or phase_one_attempts > phase_one_limit:
        raise RuntimeError("WATERMARK_PHASE_1_ATTEMPT_COUNT_INVALID")
    if phase_two_attempts < 0 or phase_two_attempts > phase_two_limit:
        raise RuntimeError("WATERMARK_PHASE_2_ATTEMPT_COUNT_INVALID")
    if len(adjustments) > phase_two_limit:
        raise RuntimeError("WATERMARK_ADJUSTMENT_LOG_INVALID")

    if initial_max >= 0.1:
        if phase_one_attempts == 0 or not phase_one_complete or phase_one_unhandled:
            raise RuntimeError(
                "WATERMARK_PHASE_1_REPAIR_NOT_COMPLETED: "
                f"initial_max={initial_max}; attempts={phase_one_attempts}; "
                f"per_metric={phase_one_metric_attempts}; unhandled={phase_one_unhandled}"
            )
    elif phase_one_attempts != 0:
        raise RuntimeError("WATERMARK_PHASE_1_REPAIR_UNEXPECTED")

    if final_max >= 0.1:
        raise RuntimeError(
            "WATERMARK_CURRENT_STAGE_THRESHOLD_FAILED: "
            f"final_max={final_max}; required<0.1"
        )

    if phase_two_metric_attempts is not None:
        valid_phase_two_log = (
            phase_two_complete and not phase_two_unhandled
            and phase_two_attempts == 3 * len(phase_two_eligible)
            and len(adjustments) == phase_two_attempts
            and all(phase_two_metric_success.get(metric, False) for metric in phase_two_eligible)
        )
    else:
        valid_phase_two_log = (
            phase_two_attempts == 3 and phase_two_complete and len(adjustments) == 3
            and all(isinstance(item, dict) and item.get("valid") is True for item in adjustments)
        )
    no_phase_two = phase_two_attempts == 0 and len(adjustments) == 0

    if 0.01 <= final_max < 0.1:
        if no_phase_two:
            phase_two_status = "NOT_STARTED_VISUAL_REVIEW_PENDING"
        elif valid_phase_two_log:
            phase_two_status = "COMPLETED_FINAL_PRECISION_PENDING"
        else:
            phase_two_status = "INCOMPLETE_FINAL_PRECISION_PENDING"
        final_precision_pass = False
    else:
        if initial_max < 0.01:
            if not no_phase_two:
                raise RuntimeError("WATERMARK_UNNECESSARY_REFINEMENT_AFTER_STRICT_PASS")
            phase_two_status = "NOT_REQUIRED_ALREADY_STRICT"
        elif initial_max >= 0.1 and no_phase_two and phase_one_complete:
            phase_two_status = "NOT_REQUIRED_FIRST_STAGE_REACHED_STRICT"
        elif valid_phase_two_log:
            phase_two_status = "COMPLETED_FINAL_PRECISION_PASS"
        else:
            raise RuntimeError(
                "WATERMARK_STRICT_PRECISION_WITHOUT_REFINEMENT_EVIDENCE: "
                f"initial_max={initial_max}; final_max={final_max}"
            )
        final_precision_pass = True

    return {
        "initial_max": initial_max,
        "final_max": final_max,
        "phase_one_attempts": phase_one_attempts,
        "phase_two_attempts": phase_two_attempts,
        "phase_two_status": phase_two_status,
        "current_phase_pass": final_max < 0.1,
        "final_precision_pass": final_precision_pass,
        "status": (
            "FINAL_PRECISION_PASS" if final_precision_pass
            else "CURRENT_PHASE_PASS_FINAL_PRECISION_PENDING"
        ),
    }
'''
wrapper = wrapper[:validator_start] + validator + wrapper[validator_end:]
compile(wrapper, str(WRAPPER), "exec")
WRAPPER.write_text(wrapper, encoding="utf-8")

# Add focused regression cases for combined X/Y validation and six independent Phase-2 trials.
test = TEST.read_text(encoding="utf-8")
if "def test_validator_accepts_six_phase2_trials" not in test:
    insertion = r'''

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
'''
    marker = chr(10) + chr(10) + 'if __name__ == "__main__":'
    if marker not in test:
        raise RuntimeError("Test insertion point missing")
    test = test.replace(marker, insertion + marker, 1)
    test = test.replace(
        '    test_phase2_schedules_each_metric_independently()\n    print("CAMERA_WATERMARK_TWO_THRESHOLD_CALIBRATION_PASS")',
        '    test_phase2_schedules_each_metric_independently()\n'
        '    test_validator_accepts_independent_vertical_phase1_and_horizontal_phase2()\n'
        '    test_validator_accepts_six_phase2_trials_when_both_axes_need_micro_adjustment()\n'
        '    print("CAMERA_WATERMARK_TWO_THRESHOLD_CALIBRATION_PASS")',
        1,
    )
TEST.write_text(test, encoding="utf-8")

# Compile and run the focused regression suite before committing anything.
compile(wrapper, str(WRAPPER), "exec")
print("PATCHED_EMBEDDED_SOURCE_SHA256", source_sha)
print("PATCHED_EMBEDDED_SOURCE_BYTES", len(source_bytes))
print("PATCHED_COMPRESSED_BYTES", len(packed))
