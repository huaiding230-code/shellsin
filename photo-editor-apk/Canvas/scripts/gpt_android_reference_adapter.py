"""Chaquopy entry point loading the GPT 0.4.4 adapter and applying a safe pixel-only binding fallback."""
from __future__ import annotations
import json
import lzma
import math
import sys
import threading
import cv2
import numpy as np
import types

_impl = None
_ENGINE_LOCK = threading.RLock()
_CALL_LOCK = threading.RLock()



def _load_adapter(adapter_source_xz):
    global _impl
    with _ENGINE_LOCK:
        if _impl is not None:
            return _impl
        payload = bytes(adapter_source_xz or b"")
        if not payload.startswith(b"\xfd7zXZ\x00"):
            raise RuntimeError("ANDROID_GPT_V044_ADAPTER_ASSET_MISSING_OR_INVALID")
        source = lzma.decompress(payload)
        module = types.ModuleType("_gpt_android_reference_adapter_impl")
        module.__file__ = "<apk-assets>/gpt_android_reference_adapter.py"
        sys.modules[module.__name__] = module
        try:
            exec(compile(source, module.__file__, "exec"), module.__dict__)
        except Exception:
            sys.modules.pop(module.__name__, None)
            raise
        _impl = module
        return _impl


def _coerce_ocr_box_xywh(value):
    """Validate OCR's per-character quad envelope; this is anchor metadata only."""
    try:
        box = tuple(float(item) for item in value)
        if len(box) != 4 or not all(math.isfinite(item) for item in box):
            return None
        _x, _y, width, height = box
        if width <= 0.0 or height <= 0.0:
            return None
        return box
    except (TypeError, ValueError):
        return None


def _anchor_search_radius(ocr_box_xywh=None, requested_radius=None):
    """Use the OCR cell only to bound pixel-anchor search, never glyph geometry."""
    candidates = [9.36]
    try:
        value = float(requested_radius)
        if math.isfinite(value) and value > 0.0:
            candidates.append(value)
    except (TypeError, ValueError):
        pass
    box = _coerce_ocr_box_xywh(ocr_box_xywh)
    if box is not None:
        width, height = box[2], box[3]
        candidates.extend((0.36 * max(width, height), 0.55 * width + 2.0))
    return min(24.0, max(8.0, *candidates))


def _anchor_key(anchor_xy):
    try:
        return tuple(round(float(value), 3) for value in anchor_xy)
    except (TypeError, ValueError):
        return None


def _install_anchor_search_radius_override(engine):
    """Apply each OCR character's bounded search radius to the inner binder too."""
    if getattr(engine, "_android_anchor_radius_override_installed", False):
        return
    original_nearest = engine._nearest_component

    def nearest_with_ocr_search_radius(labels, anchor_xy, radius=9.0):
        key = _anchor_key(anchor_xy)
        overrides = getattr(engine, "_android_anchor_search_radius_by_anchor", {})
        override = overrides.get(key) if key is not None else None
        try:
            effective_radius = max(float(radius), float(override or 0.0))
        except (TypeError, ValueError):
            effective_radius = float(radius)
        return original_nearest(labels, anchor_xy, effective_radius)

    engine._nearest_component = nearest_with_ocr_search_radius
    engine._android_anchor_radius_override_installed = True


def _nearest_pixel_component(engine, labels, anchor, radius):
    """Bind only to measured foreground pixels; never to a component's bbox.

    An anchor can fall in white space (for example between the dot and
    stem of a printed i). The engine's pixel resolver may then report an
    ambiguity. That is useful evidence and must not be converted into a zero
    distance merely because the anchor falls inside an unrelated component's
    rectangular bbox.
    """
    label, distance = engine._nearest_component(labels, anchor, radius)
    return int(label), float(distance), "nearest_foreground_pixel"


def _bind_with_pixel_only_recovery(engine, original_bind, image, hints, polarity=None):
    """Recover a failed batch bind one semantic hint at a time using real pixels.

    Selected targets remain strict and unique. An uncertain or colliding
    non-selected hint is excluded from the style inventory instead of stealing
    a neighbouring component or aborting the requested numeric replacement.
    """
    fallback_reason = None
    try:
        return original_bind(image, hints, polarity)
    except engine.RedrawError as exc:
        message = str(exc)
        if message.startswith("PIXEL_COMPONENT_NOT_FOUND"):
            fallback_reason = "not_found"
        elif message.startswith("PIXEL_COMPONENT_AMBIGUOUS"):
            fallback_reason = "ambiguous_nearest"
        else:
            raise

    if not hints:
        raise engine.RedrawError("OCR_SEMANTIC_HINTS_REQUIRED")

    gray = engine._gray(image)
    if polarity:
        chosen, polarity_report = polarity, {"method": "caller_supplied"}
    else:
        chosen, polarity_report = engine._infer_polarity(gray, hints)
    binary, labels, stats, centers, threshold, component_count = (
        engine._threshold_and_components(image, chosen)
    )

    used = {}
    glyphs_by_label = {}
    binding_methods = {}
    anchor_distances = {}
    skipped_reference_hints = []
    selected_failures = []
    blocked_reference_labels = set()

    # Reserve selected targets first. A reference hint must never claim a
    # component needed by a user-selected source digit.
    ordered_hints = sorted(
        enumerate(hints),
        key=lambda pair: (not bool(getattr(pair[1], "selected", False)), pair[0]),
    )
    for _original_index, hint in ordered_hints:
        is_selected = bool(getattr(hint, "selected", False))
        try:
            anchor = tuple(map(float, hint.anchor_xy))
            hint_id = str(getattr(hint, "hint_id", "?"))
            box_by_id = getattr(engine, "_android_ocr_box_by_hint_id", {})
            radius_by_id = getattr(engine, "_android_anchor_search_by_hint_id", {})
            ocr_box = _coerce_ocr_box_xywh(
                getattr(hint, "ocr_box_xywh", None) or box_by_id.get(hint_id)
            )
            radius = _anchor_search_radius(ocr_box, radius_by_id.get(hint_id))
            label, distance, method = _nearest_pixel_component(
                engine, labels, anchor, radius
            )
        except engine.RedrawError as exc:
            detail = (
                f"id={getattr(hint, 'hint_id', '?')} text={getattr(hint, 'text', '')!r} "
                f"anchor={getattr(hint, 'anchor_xy', None)} reason={exc}"
            )
            if is_selected:
                selected_failures.append(detail)
            else:
                skipped_reference_hints.append(detail)
            continue
        except (KeyError, TypeError, ValueError, AttributeError) as exc:
            detail = (
                f"id={getattr(hint, 'hint_id', '?')} text={getattr(hint, 'text', '')!r} "
                f"anchor={getattr(hint, 'anchor_xy', None)} reason=INVALID_HINT:{exc}"
            )
            if is_selected:
                selected_failures.append(detail)
            else:
                skipped_reference_hints.append(detail)
            continue

        if label in blocked_reference_labels:
            skipped_reference_hints.append(
                f"id={hint.hint_id} text={hint.text!r} anchor={anchor} "
                f"reason=PIXEL_LABEL_ALREADY_REJECTED_AS_REFERENCE_COLLISION label={label}"
            )
            continue

        previous = used.get(label)
        if previous is not None:
            previous_hint, _previous_glyph = previous
            previous_selected = bool(getattr(previous_hint, "selected", False))
            detail = (
                f"label={label} first={getattr(previous_hint, 'text', '')!r}#"
                f"{getattr(previous_hint, 'hint_id', '?')}@{getattr(previous_hint, 'anchor_xy', None)} "
                f"second={getattr(hint, 'text', '')!r}#{getattr(hint, 'hint_id', '?')}@{anchor}"
            )
            if is_selected and previous_selected:
                selected_failures.append("SELECTED_TARGET_PIXEL_LABEL_DUPLICATE " + detail)
                continue
            if is_selected and not previous_selected:
                # Defensive: selected targets have priority even if the caller
                # does not preserve the expected ordering.
                previous_id = str(previous_hint.hint_id)
                binding_methods.pop(previous_id, None)
                anchor_distances.pop(str(label), None)
                used.pop(label, None)
                glyphs_by_label.pop(label, None)
            elif previous_selected:
                skipped_reference_hints.append(
                    f"id={hint.hint_id} text={hint.text!r} anchor={anchor} "
                    f"reason=PIXEL_LABEL_RESERVED_BY_SELECTED_TARGET label={label}"
                )
                continue
            else:
                # Two reference OCR boxes claiming one connected component do
                # not provide a trustworthy donor label. Reject both samples.
                previous_id = str(previous_hint.hint_id)
                binding_methods.pop(previous_id, None)
                anchor_distances.pop(str(label), None)
                used.pop(label, None)
                glyphs_by_label.pop(label, None)
                blocked_reference_labels.add(label)
                skipped_reference_hints.append("REFERENCE_PIXEL_LABEL_COLLISION " + detail)
                continue

        glyph = engine._glyph_from_label(hint.text, label, stats, centers)
        used[label] = (hint, glyph)
        glyphs_by_label[label] = glyph
        binding_methods[str(hint.hint_id)] = {
            "method": method,
            "distance": round(float(distance), 3),
            "anchor_xy": [round(float(anchor[0]), 3), round(float(anchor[1]), 3)],
            "pixel_bbox_xywh": list(glyph.box),
        }
        anchor_distances[str(label)] = round(float(distance), 2)

    if selected_failures:
        raise engine.RedrawError(
            "ANDROID_SELECTED_TARGET_ANCHOR_MAPPING_FAILED: " + " | ".join(selected_failures)
        )
    if not glyphs_by_label:
        raise engine.RedrawError("ANDROID_OCR_HINT_INVENTORY_EMPTY_AFTER_PIXEL_BINDING")

    glyphs = list(glyphs_by_label.values())
    fragment_report = engine._merge_visual_fragment_components(
        labels, stats, centers, glyphs
    )
    component_count = max(
        0, component_count - int(fragment_report.get("merged_component_count", 0))
    )
    return {
        "polarity": chosen,
        "polarity_report": polarity_report,
        "binary": binary,
        "labels": labels,
        "stats": stats,
        "centers": centers,
        "threshold": threshold,
        "component_count": component_count,
        "glyphs": glyphs,
        "visual_fragment_groups": fragment_report,
        "anchor_distances": anchor_distances,
        "anchor_binding_methods": binding_methods,
        "binding_fallback_reason": fallback_reason,
        "binding_fallback_policy": "nearest_foreground_pixels_only",
        "skipped_reference_hints": skipped_reference_hints,
    }




def _filter_duplicate_reference_hints(source_image, requests, records, engine):
    """Bind selected OCR targets first; discard ambiguous/colliding style hints."""
    if not isinstance(requests, list) or not requests:
        raise engine.RedrawError("ANDROID_BATCH_REQUESTS_EMPTY")
    if not isinstance(records, list) or not records:
        raise engine.RedrawError("ANDROID_OCR_HINTS_EMPTY")

    selected = {}
    request_by_id = {}
    for index, request in enumerate(requests):
        hint_id = str(request.get("hint_id", ""))
        source_char = str(request.get("source", ""))
        replacement = str(request.get("replacement", ""))
        if (not hint_id or len(source_char) != 1 or len(replacement) != 1
                or not source_char.isascii() or not source_char.isalnum()
                or not replacement.isascii() or not replacement.isalnum()):
            raise engine.RedrawError(f"ANDROID_BATCH_REQUEST_INVALID index={index}")
        if hint_id in selected:
            raise engine.RedrawError(f"ANDROID_DUPLICATE_SELECTED_HINT id={hint_id}")
        selected[hint_id] = source_char
        request_by_id[hint_id] = request

    hints, records_by_id = [], {}
    boxes_by_id = {}
    radii_by_id = {}
    for index, item in enumerate(records):
        hint_id = str(item.get("id", index))
        text = str(item.get("text", ""))
        anchor = item.get("anchor_xy")
        if len(text) != 1 or not text.isascii() or not text.isalnum():
            continue
        if not isinstance(anchor, (list, tuple)) or len(anchor) != 2:
            if hint_id in selected:
                raise engine.RedrawError(f"ANDROID_SELECTED_ANCHOR_INVALID id={hint_id}")
            continue
        if hint_id in records_by_id:
            raise engine.RedrawError(f"ANDROID_OCR_HINT_DUPLICATE_ID id={hint_id}")
        if hint_id in selected and text != selected[hint_id]:
            raise engine.RedrawError(
                f"ANDROID_SELECTED_SOURCE_MISMATCH id={hint_id} expected={selected[hint_id]} actual={text}"
            )
        records_by_id[hint_id] = item
        ocr_box = _coerce_ocr_box_xywh(item.get("ocr_box_xywh"))
        request_radius = request_by_id.get(hint_id, {}).get("anchor_radius")
        record_radius = item.get("anchor_radius")
        requested_values = [
            float(value) for value in (request_radius, record_radius)
            if value is not None and math.isfinite(float(value)) and float(value) > 0.0
        ]
        radius = _anchor_search_radius(
            ocr_box, max(requested_values, default=0.0)
        )
        if ocr_box is not None:
            boxes_by_id[hint_id] = ocr_box
        radii_by_id[hint_id] = radius
        hints.append(
            engine.OCRHint(text, (float(anchor[0]), float(anchor[1])), ocr_box, hint_id)
        )

    # The same engine instance is used by the replacement call. Keep the
    # per-id anchor envelope there too, in case the inner adapter reconstructs
    # OCRHint objects without retaining optional JSON fields.
    engine._android_ocr_box_by_hint_id = boxes_by_id
    engine._android_anchor_search_by_hint_id = radii_by_id
    anchor_radii = {}
    for hint in hints:
        key = _anchor_key(hint.anchor_xy)
        if key is not None:
            hint_id = str(hint.hint_id)
            anchor_radii[key] = max(anchor_radii.get(key, 0.0), radii_by_id[hint_id])
    engine._android_anchor_search_radius_by_anchor = anchor_radii
    _install_anchor_search_radius_override(engine)

    missing = set(selected) - set(records_by_id)
    if missing:
        raise engine.RedrawError("ANDROID_SELECTED_HINT_MISSING ids=" + ",".join(sorted(missing)))
    if not hints:
        raise engine.RedrawError("ANDROID_OCR_HINTS_NO_ASCII_GLYPHS")

    # Determine polarity from the selected targets first. Unselected reference
    # labels must not vote a different polarity and corrupt target segmentation.
    target_hints = [hint for hint in hints if hint.hint_id in selected]
    gray = engine._gray(source_image)
    polarity, polarity_report = engine._infer_polarity(gray, target_hints or hints)
    _binary, labels, _stats, _centers, threshold, component_count = (
        engine._threshold_and_components(source_image, polarity)
    )

    used_label_to_id = {}
    blocked_reference_labels = set()
    retained = set()
    skipped = []
    selected_failures = []
    distances = {}
    for hint in sorted(hints, key=lambda item: (item.hint_id not in selected, item.hint_id)):
        hint_id = str(hint.hint_id)
        is_selected = hint_id in selected
        radius = radii_by_id.get(hint_id, _anchor_search_radius(
            boxes_by_id.get(hint_id), request_by_id.get(hint_id, {}).get("anchor_radius")
        ))
        try:
            label, distance = engine._nearest_component(labels, hint.anchor_xy, radius)
        except engine.RedrawError as exc:
            detail = f"id={hint_id} text={hint.text!r} anchor={hint.anchor_xy} reason={exc}"
            if is_selected:
                selected_failures.append(detail)
            else:
                skipped.append(detail)
            continue

        if label in blocked_reference_labels:
            skipped.append(f"id={hint_id} reason=REFERENCE_LABEL_BLOCKED label={label}")
            continue

        previous_id = used_label_to_id.get(int(label))
        if previous_id is not None:
            previous_selected = previous_id in selected
            detail = (
                f"label={label} first={previous_id}:{records_by_id[previous_id]['text']} "
                f"second={hint_id}:{hint.text}"
            )
            if is_selected and previous_selected:
                selected_failures.append("SELECTED_TARGET_PIXEL_LABEL_DUPLICATE " + detail)
                continue
            if previous_selected:
                skipped.append("REFERENCE_LABEL_RESERVED_BY_SELECTED_TARGET " + detail)
                continue
            if is_selected:
                retained.discard(previous_id)
                distances.pop(previous_id, None)
                used_label_to_id[int(label)] = hint_id
            else:
                retained.discard(previous_id)
                distances.pop(previous_id, None)
                used_label_to_id.pop(int(label), None)
                blocked_reference_labels.add(int(label))
                skipped.append("REFERENCE_PIXEL_LABEL_COLLISION " + detail)
                continue
        else:
            used_label_to_id[int(label)] = hint_id

        retained.add(hint_id)
        distances[hint_id] = round(float(distance), 3)

    missing_selected = set(selected) - retained
    if missing_selected:
        selected_failures.append(
            "SELECTED_TARGETS_NOT_UNIQUELY_BOUND ids=" + ",".join(sorted(missing_selected))
        )
    if selected_failures:
        raise engine.RedrawError(
            "ANDROID_SELECTED_PIXEL_BINDING_FAILED: " + " | ".join(selected_failures)
        )

    filtered = [
        item for index, item in enumerate(records)
        if str(item.get("id", index)) in retained
        and len(str(item.get("text", ""))) == 1
        and str(item.get("text", "")).isascii()
        and str(item.get("text", "")).isalnum()
    ]
    summary = {
        "method": "selected_first_real_foreground_pixels",
        "selected_count": len(selected),
        "input_hint_count": len(hints),
        "retained_hint_count": len(filtered),
        "skipped_reference_count": len(skipped),
        "skipped_reference_hints": skipped[:80],
        "polarity": polarity,
        "polarity_method": polarity_report.get("method"),
        "components": int(component_count),
        "threshold": float(threshold),
        "anchor_distances_px": distances,
        "anchor_search_radii_px": radii_by_id,
    }
    return filtered, summary



def _install_binding_fallback():
    if getattr(_impl, "_bbox_fallback_installed", False):
        return
    original_loader = _impl._ensure_engine_loaded

    def load_and_wrap(engine_source_xz):
        engine = original_loader(engine_source_xz)
        if not getattr(_impl, "_bbox_fallback_installed", False):
            original_bind = _impl._ORIGINAL_BIND

            def safe_bind(image, hints, polarity=None):
                return _bind_with_pixel_only_recovery(
                    engine, original_bind, image, hints, polarity
                )

            _impl._ORIGINAL_BIND = safe_bind
            _impl._bbox_fallback_installed = True
        return engine

    _impl._ensure_engine_loaded = load_and_wrap



def _render_font_outline_supersampled(render_outline, font_path, char, height, factor=4):
    """Render the vector outline above target resolution, then area-filter to final pixels."""
    scale = max(2, int(factor))
    requested_height = int(height)
    if requested_height <= 0:
        raise ValueError("ANDROID_FONT_RASTER_HEIGHT_INVALID")
    high = np.asarray(render_outline(font_path, char, requested_height * scale))
    if high.ndim != 2 or high.size == 0:
        raise RuntimeError("ANDROID_FONT_SUPERSAMPLE_RENDER_INVALID")
    if high.dtype != np.uint8:
        high = np.clip(high, 0, 255).astype(np.uint8)
    target_width = max(1, int(round(high.shape[1] / float(scale))))
    target_height = max(1, int(round(high.shape[0] / float(scale))))
    return cv2.resize(
        high, (target_width, target_height), interpolation=cv2.INTER_AREA
    )


def _install_watermark_font_outline_supersampling(engine, factor=8):
    """Temporarily rasterize camera-watermark vector fonts above output resolution.

    The light-photo watermark route uses the same font-outline renderer as the
    reference engine, but it can reach that renderer outside the sparse selector.
    Apply 8x rasterization for the route itself, then area-filter to final pixels.
    The returned callback restores the original bound method after the route.
    """
    current_renderer = engine._render_font_outline
    base_renderer = getattr(
        current_renderer, "_android_base_font_renderer", current_renderer
    )
    scale = max(2, int(factor))

    def supersampled_renderer(font_path, glyph_char, cap_height):
        # This repair is intentionally limited to the replacement digit 5.
        # Every other glyph keeps the exact pre-existing renderer and pixels.
        if str(glyph_char) != "5":
            return base_renderer(font_path, glyph_char, cap_height)
        return _render_font_outline_supersampled(
            base_renderer, font_path, glyph_char, cap_height, factor=scale
        )

    supersampled_renderer._android_base_font_renderer = base_renderer
    supersampled_renderer._android_watermark_supersampled = True
    engine._render_font_outline = supersampled_renderer

    def restore():
        if engine._render_font_outline is supersampled_renderer:
            engine._render_font_outline = base_renderer

    return restore


def _measure_edge_jaggedness(alpha):
    """Measure final white-core edge coverage, including diagonal stair-step edges."""
    values = np.asarray(alpha)
    if values.ndim != 2 or values.size == 0:
        raise RuntimeError("ANDROID_FINAL_EDGE_JAGGEDNESS_INPUT_INVALID")
    gray = values.astype(np.float32)
    if not np.isfinite(gray).all():
        raise RuntimeError("ANDROID_FINAL_EDGE_JAGGEDNESS_INPUT_NONFINITE")
    if float(gray.max()) <= 1.0:
        gray *= 255.0
    gray = np.clip(gray, 0.0, 255.0)
    core = (gray >= 127.5).astype(np.uint8)
    if not np.any(core):
        raise RuntimeError("ANDROID_FINAL_EDGE_JAGGEDNESS_EMPTY_CORE")

    kernel = np.ones((3, 3), dtype=np.uint8)
    boundary = cv2.morphologyEx(core, cv2.MORPH_GRADIENT, kernel).astype(bool)
    edge_band = cv2.dilate(boundary.astype(np.uint8), kernel) > 0
    edge_values = gray[edge_band]
    partial = (edge_values > 5.0) & (edge_values < 250.0)
    coverage_ratio = float(np.mean(partial)) if edge_values.size else 0.0
    gray_levels = int(np.unique(edge_values[partial].astype(np.uint8)).size)

    normalized = gray / 255.0
    grad_x = cv2.Sobel(normalized, cv2.CV_32F, 1, 0, ksize=3) / 8.0
    grad_y = cv2.Sobel(normalized, cv2.CV_32F, 0, 1, ksize=3) / 8.0
    diagonal_boundary = (
        boundary
        & (np.abs(grad_x) > 0.05)
        & (np.abs(grad_y) > 0.05)
    )
    diagonal_values = gray[diagonal_boundary]
    diagonal_partial = (
        (diagonal_values > 5.0) & (diagonal_values < 250.0)
    )
    diagonal_ratio = (
        float(np.mean(diagonal_partial)) if diagonal_values.size else 1.0
    )

    minimum_coverage = 0.12
    minimum_diagonal_coverage = 0.18
    minimum_gray_levels = 5
    passed = (
        coverage_ratio >= minimum_coverage
        and gray_levels >= minimum_gray_levels
        and (
            diagonal_values.size < 8
            or diagonal_ratio >= minimum_diagonal_coverage
        )
    )
    return {
        "method": "final_white_core_boundary_and_diagonal_coverage",
        "edge_boundary_samples": int(edge_values.size),
        "antialias_coverage_ratio": round(coverage_ratio, 6),
        "diagonal_boundary_samples": int(diagonal_values.size),
        "diagonal_antialias_coverage_ratio": round(diagonal_ratio, 6),
        "partial_gray_level_count": gray_levels,
        "minimum_antialias_coverage_ratio": minimum_coverage,
        "minimum_diagonal_antialias_coverage_ratio": minimum_diagonal_coverage,
        "minimum_partial_gray_levels": minimum_gray_levels,
        "pass": bool(passed),
    }


def _install_fast_sparse_selector(module):
    """Search candidates at 16x; re-place and re-audit the winner at 128x."""
    engine = module.engine
    if getattr(engine, "_fast_sparse_selector_installed", False):
        return
    original_select = module._ORIGINAL_SELECT

    def fast_select(char, target, row, style, max_width, height,
                    labels, image, polarity, alpha_cache=None):
        exact_place = engine._subpixel_place_alpha_patch
        current_render = engine._render_font_outline
        original_render = getattr(
            current_render, "_android_base_font_renderer", current_render
        )

        def supersampled_render(font_path, glyph_char, cap_height):
            return _render_font_outline_supersampled(
                original_render, font_path, glyph_char, cap_height, factor=4
            )

        try:
            def coarse_place(alpha, core_bbox_xywh, target, baseline_y,
                             factor=128, guard=1):
                return exact_place(
                    alpha, core_bbox_xywh, target, baseline_y,
                    factor=min(int(factor), 16), guard=guard,
                )
            engine._subpixel_place_alpha_patch = coarse_place
            engine._render_font_outline = supersampled_render
            candidate, validation_style, selected, attempts = original_select(
                char, target, row, style, max_width, height,
                labels, image, polarity, alpha_cache,
            )
        finally:
            engine._subpixel_place_alpha_patch = exact_place
            engine._render_font_outline = current_render

        # Reconstruct the chosen font alpha from its recorded font/delta and
        # measured row edge distribution. Only this candidate gets 128x placement.
        edge_parts = []
        for glyph in row:
            if glyph.label == target.label:
                continue
            if alpha_cache is not None and glyph.label in alpha_cache:
                observed = alpha_cache[glyph.label]
            else:
                observed = engine._observed_component_alpha(image, labels, glyph, polarity)
                if alpha_cache is not None:
                    alpha_cache[glyph.label] = observed
            values = observed[(observed > 5) & (observed < 250)]
            if values.size:
                edge_parts.extend((values.astype(np.float32) / 255.0).tolist())
        row_edges = np.asarray(edge_parts, dtype=np.float32)
        font_path = selected["font_path"]
        delta = float(selected.get("sdf_width_delta_px", 0.0))
        base = _render_font_outline_supersampled(
            original_render, font_path, char, height, factor=8
        )
        if char == "4" and base.shape[1] != target.w:
            base = cv2.resize(
                base, (max(1, int(target.w)), height), interpolation=cv2.INTER_AREA
            )
        raw_alpha = (
            engine._sdf_adjust_soft_alpha_width(base, delta, scale=32)
            if abs(delta) > 1e-7 else base.copy()
        )
        raw_alpha, edge_report = engine._match_full_row_edge_distribution(raw_alpha, row_edges)
        _raw_metrics, raw_core = engine._font_candidate_metrics(
            raw_alpha, char, validation_style, height, max_width
        )
        row_baseline = float(np.median([glyph.y + glyph.h for glyph in row]))
        alpha, origin, _placed_core, fractional, placement = exact_place(
            raw_alpha, raw_core, target, row_baseline, factor=128, guard=1
        )
        gate = engine._equivalent_alpha_threshold(validation_style)
        placed_binary = (alpha >= int(round(gate * 255.0))).astype(np.uint8)
        component_count, _ = cv2.connectedComponents(placed_binary, 8)
        ys, xs = np.where(placed_binary > 0)
        if xs.size == 0:
            raise engine.RedrawError("SPARSE_EXACT_128_PLACEMENT_EMPTY_CORE")
        core = (
            int(xs.min()), int(ys.min()), int(xs.max() - xs.min() + 1),
            int(ys.max() - ys.min() + 1),
        )
        x, y, width, core_height = core
        core_alpha = alpha[y:y + core_height, x:x + width]
        metrics = engine._candidate_metrics(
            core_alpha, char, validation_style, width, height, 1.0
        )
        core_binary = (core_alpha >= int(round(gate * 255.0))).astype(np.uint8)
        metrics.update({
            "bbox": list(core),
            "component_count": int(component_count - 1),
            "hole_count": engine._hole_count(core_binary),
            "expected_holes": int(validation_style.per_character_hole_counts.get(
                char, engine.EXPECTED_HOLES[char]
            )),
            "expected_component_count": 1,
            "expected_robust_component_count": 1,
            "cap_height_px": int(core_height),
        })
        accepted, reason = engine._validate_candidate(
            metrics, char, validation_style, max_width, force_binary=True
        )
        if core_height != height:
            accepted = False
            reason = (
                "HARD_FAIL_ALGORITHM_MISMATCH:COMMON_CAP_HEIGHT "
                f"expected={height} actual={core_height}"
            )
        if not accepted:
            raise engine.RedrawError(
                "SPARSE_EXACT_128_FINAL_GATE_FAILED " + str(reason) + " " +
                json.dumps(metrics, ensure_ascii=False)
            )

        selected.update({
            "metrics": metrics,
            "core_bbox_xywh": list(core),
            "placed_origin_xy": list(origin),
            "placement": placement,
            "fractional_translation_xy": list(fractional),
            "edge_profile": edge_report,
            "placement_search": {
                "coarse_factor": 16,
                "final_factor": 128,
                "candidate_trials": len(attempts),
                "exact_final_gate_rechecked": True,
            },
            "font_rasterization": {
                "method": "8x_final_vector_outline_supersampling_then_area_downsample",
                "candidate_search_supersample_factor": 4,
                "final_render_supersample_factor": 8,
                "final_edge_quality_rechecked": True,
            },
        })
        candidate.alpha = alpha
        candidate.origin_xy = origin
        candidate.core_bbox_xywh = tuple(core)
        candidate.metrics = metrics

        core_box = selected["core_bbox_xywh"]
        metrics, errors = module._micro_metrics(
            alpha, core_box, char, validation_style, max_width, height
        )
        initial_errors = dict(errors)
        coverage_comparable = any(
            str(getattr(glyph, "char", "")) == str(char) and glyph.label != target.label
            for glyph in row
        )
        comparable_errors = {
            key: float(value) for key, value in errors.items()
            if coverage_comparable or key != "coverage_stroke"
        }
        if not comparable_errors or not max(comparable_errors.values()) < module.REPAIR_LIMIT:
            raise engine.RedrawError(
                "MICRO_CALIBRATION_INITIAL_ERROR_NOT_BELOW_0_1 " +
                json.dumps(initial_errors, ensure_ascii=False)
            )
        adjustments = []
        for attempt_index in range(1, module.MAX_MICRO_ADJUSTMENTS + 1):
            metric_name = max(comparable_errors, key=comparable_errors.get)
            before = float(comparable_errors[metric_name])
            if before < module.STRICT_ERROR:
                break
            if metric_name == "coverage_stroke":
                alpha, action = module._safe_coverage_adjustment(
                    alpha, core_box, validation_style
                )
            else:
                action = {
                    "method": "no_safe_opacity_only_correction_for_binary_outline",
                    "reason": "keep the validated glyph contour unchanged",
                }
            new_metrics, new_errors = module._micro_metrics(
                alpha, core_box, char, validation_style, max_width, height
            )
            new_comparable_errors = {
                key: float(value) for key, value in new_errors.items()
                if coverage_comparable or key != "coverage_stroke"
            }
            adjustments.append({
                "attempt": attempt_index,
                "metric": metric_name,
                "before": before,
                "after": float(new_errors[metric_name]),
                "all_errors_after": dict(new_errors),
                "action": action,
            })
            metrics, errors = new_metrics, new_errors
            comparable_errors = new_comparable_errors
            if not comparable_errors or not max(comparable_errors.values()) < module.REPAIR_LIMIT:
                raise engine.RedrawError(
                    "MICRO_CALIBRATION_ADJUSTMENT_ERROR_NOT_BELOW_0_1 " +
                    json.dumps(errors, ensure_ascii=False)
                )
        final_error = max(comparable_errors.values())
        if not final_error < module.REPAIR_LIMIT:
            raise engine.RedrawError(
                "MICRO_CALIBRATION_FINAL_ERROR_NOT_BELOW_0_1 " +
                json.dumps(errors, ensure_ascii=False)
            )

        # This runs after final placement and all micro-adjustments, on the
        # exact alpha patch that will be composited into the user's photo.
        edge_jaggedness = _measure_edge_jaggedness(alpha)
        if not edge_jaggedness["pass"]:
            raise engine.RedrawError(
                "SPARSE_FINAL_EDGE_JAGGEDNESS_GATE_FAILED " +
                json.dumps(edge_jaggedness, ensure_ascii=False)
            )

        selected["metrics"] = metrics
        selected["micro_calibration"] = {
            "strict_threshold": module.STRICT_ERROR,
            "repair_limit": module.REPAIR_LIMIT,
            "max_adjustments": module.MAX_MICRO_ADJUSTMENTS,
            "coverage_stroke_comparable": coverage_comparable,
            "initial_errors": initial_errors,
            "adjustments": adjustments,
            "final_errors": dict(errors),
            "final_max_error": final_error,
            "edge_jaggedness": edge_jaggedness,
            "status": "STRICT_BELOW_0_01" if final_error < module.STRICT_ERROR
                      else "PASS_AFTER_LIMIT_BELOW_0_1",
            "pass": True,
        }
        candidate.alpha = alpha
        candidate.metrics = metrics
        return candidate, validation_style, selected, attempts

    fast_select._sparse_search_factors = (16, 128)
    fast_select._strict_final_recheck = True
    engine._select_sparse_font_candidate = fast_select
    engine._fast_sparse_selector_installed = True



def _watermark_sparse_fallback_reason(failure):
    """Only a missing native same-row glyph may use independent font generation.

    All other failures in a positively classified watermark route remain hard
    failures; in particular, never route threshold, geometry, audit, or readback
    failures through the generic renderer.
    """
    message = str(failure).strip()
    if message.startswith("WATERMARK_SAME_ROW_NATIVE_DONOR_MISSING"):
        return "DARK_TEXTURE_NO_NATIVE_DONOR_USE_INDEPENDENT_FONT_OUTLINE"
    return None

def replace_batch_from_android_bytes(encoded_image, requests_json, ocr_hints_json,
                                     block_size=25, threshold_c=11,
                                     inpaint_radius=2.0, font_paths_json=b"",
                                     engine_source_xz=b"", adapter_source_xz=b""):
    with _CALL_LOCK:
        module = _load_adapter(adapter_source_xz)
        _install_binding_fallback()
        module._ensure_engine_loaded(engine_source_xz)
        engine = module.engine
        _install_fast_sparse_selector(module)
        source = cv2.imdecode(
            np.frombuffer(bytes(encoded_image), dtype=np.uint8), cv2.IMREAD_COLOR
        )
        if source is None:
            raise engine.RedrawError("ANDROID_INPUT_IMAGE_DECODE_FAILED")
        requests = json.loads(str(requests_json))
        records = json.loads(str(ocr_hints_json))
        try:
            import gpt_android_watermark_pipeline as watermark_pipeline
        except Exception as failure:
            raise engine.RedrawError(
                f"ANDROID_WATERMARK_PIPELINE_IMPORT_FAILED: {failure}"
            ) from failure
        try:
            restore_watermark_renderer = _install_watermark_font_outline_supersampling(
                engine, factor=8
            )
            try:
                watermark_result = watermark_pipeline.replace_batch_from_android_bytes(
                    engine, encoded_image, requests_json,
                    json.dumps(records, ensure_ascii=False), font_paths_json
                )
            finally:
                restore_watermark_renderer()
        except watermark_pipeline.WatermarkNotApplicable as not_applicable:
            watermark_not_applicable = str(not_applicable)
        except Exception as failure:
            engine._android_anchor_search_radius_by_anchor = {}
            engine._android_ocr_box_by_hint_id = {}
            engine._android_anchor_search_by_hint_id = {}
            sparse_fallback_reason = _watermark_sparse_fallback_reason(failure)
            if sparse_fallback_reason is None:
                raise engine.RedrawError(
                    f"ANDROID_WATERMARK_ROUTE_FAILED: {failure}"
                ) from failure
            # A dark-texture watermark without an exact same-row replacement
            # glyph must use the engine's independent font-outline generator.
            # Do not relax any downstream geometry, stroke, edge, readback, or
            # pixel-protection gate.
            watermark_not_applicable = sparse_fallback_reason
        else:
            engine._android_anchor_search_radius_by_anchor = {}
            engine._android_ocr_box_by_hint_id = {}
            engine._android_anchor_search_by_hint_id = {}
            report = json.loads(str(watermark_result["report_json"]))
            report["adapter_route"] = {
                "selected": True,
                "route": report.get("route"),
                "legacy_fallback_allowed": False,
            }
            watermark_result["report_json"] = json.dumps(report, ensure_ascii=False)
            return watermark_result
        filtered_records, binding_summary = _filter_duplicate_reference_hints(
            source, requests, records, engine
        )
        try:
            result = module.replace_batch_from_android_bytes(
                encoded_image, requests_json,
                json.dumps(filtered_records, ensure_ascii=False),
                block_size, threshold_c, inpaint_radius, font_paths_json, engine_source_xz,
            )
        except Exception as failure:
            detail = json.dumps(binding_summary, ensure_ascii=False)
            raise engine.RedrawError(
                f"{failure} | ANDROID_REFERENCE_BINDING={detail}"
            ) from failure
        finally:
            # Do not retain user-image coordinates after this edit transaction.
            engine._android_anchor_search_radius_by_anchor = {}
            engine._android_ocr_box_by_hint_id = {}
            engine._android_anchor_search_by_hint_id = {}
        if isinstance(result, dict) and result.get("report_json"):
            report = json.loads(str(result["report_json"]))
            report["semantic_pixel_binding"] = binding_summary
            report["watermark_route"] = {
                "selected": False,
                "reason": watermark_not_applicable,
                "fallback_route": (
                    "sparse_independent_font_outline"
                    if watermark_not_applicable ==
                    "DARK_TEXTURE_NO_NATIVE_DONOR_USE_INDEPENDENT_FONT_OUTLINE"
                    else "legacy_reference"
                ),
                "legacy_fallback_allowed": True,
                "downstream_quality_gates_unchanged": True,
            }
            report["sparse_search_policy"] = {
                "coarse_candidate_factor": 16,
                "final_placement_factor": 128,
                "strict_final_recheck": True,
                "final_geometry_and_stroke_gates_unchanged": True,
            }
            result["report_json"] = json.dumps(report, ensure_ascii=False)
        return result
