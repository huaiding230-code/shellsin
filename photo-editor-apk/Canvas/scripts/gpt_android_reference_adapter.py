"""Chaquopy entry point loading the GPT 0.4.4 adapter and applying a safe pixel-only binding fallback."""
from __future__ import annotations
import lzma
import math
import sys
import types

_impl = None


def _nearest_with_bbox_fallback(engine, labels, stats, anchor, radius):
    try:
        label, distance = engine._nearest_component(labels, anchor, radius)
        return int(label), float(distance), "nearest_foreground_pixel"
    except engine.RedrawError as exc:
        message = str(exc)
        if message.startswith("PIXEL_COMPONENT_NOT_FOUND"):
            fallback_reason = "not_found"
        elif message.startswith("PIXEL_COMPONENT_AMBIGUOUS"):
            fallback_reason = "ambiguous_nearest"
        else:
            raise

    ax, ay = map(float, anchor)
    image_h, image_w = labels.shape
    image_area = float(image_h * image_w)
    max_w = max(64, int(round(image_w * 0.025)))
    max_h = max(80, int(round(image_h * 0.025)))
    max_area = max(8000, int(round(image_area * 0.0008)))
    candidates = []
    for label in range(1, int(stats.shape[0])):
        x, y, width, height, area = map(int, stats[label])
        if width <= 0 or height <= 0 or area < 4:
            continue
        if width > max_w or height > max_h or area > max_area:
            continue
        ratio = width / float(height)
        if ratio > 3.2 or 1.0 / ratio > 24.0:
            continue
        dx = max(float(x) - ax, 0.0, ax - float(x + width))
        dy = max(float(y) - ay, 0.0, ay - float(y + height))
        box_distance = math.hypot(dx, dy)
        allowance = max(float(radius), 0.16 * float(height))
        if box_distance <= allowance:
            candidates.append((box_distance, label, (x, y, width, height, area)))

    if not candidates:
        raise engine.RedrawError(
            f"PIXEL_COMPONENT_NOT_FOUND anchor={anchor} radius={radius:.1f} "
            "bbox_fallback=NO_PLAUSIBLE_PIXEL_COMPONENT"
        )
    candidates.sort(key=lambda item: (item[0], item[1]))
    best_distance, best_label, best_box = candidates[0]
    ambiguity = max(0.75, 0.04 * float(best_box[3]))
    near = [item for item in candidates if item[0] - best_distance <= ambiguity]
    if len(near) > 1:
        raise engine.RedrawError(
            f"PIXEL_COMPONENT_AMBIGUOUS_BBOX anchor={anchor} "
            f"labels={[item[1] for item in near[:8]]} "
            f"distances={[round(item[0], 3) for item in near[:4]]}"
        )
    return (
        int(best_label),
        float(best_distance),
        f"pixel_component_bbox_fallback_after_{fallback_reason}",
    )


def _bind_with_bbox_fallback(engine, original_bind, image, hints, polarity=None):
    fallback_error = None
    try:
        return original_bind(image, hints, polarity)
    except engine.RedrawError as exc:
        message = str(exc)
        if message.startswith("PIXEL_COMPONENT_NOT_FOUND"):
            fallback_error = "not_found"
        elif message.startswith("PIXEL_COMPONENT_AMBIGUOUS"):
            fallback_error = "ambiguous_nearest"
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
    used, glyphs, binding_methods, anchor_distances = {}, [], {}, {}
    for hint in hints:
        radius = max(8.0, 0.36 * (
            hint.ocr_box_xywh[3] if hint.ocr_box_xywh else 26.0
        ))
        label, distance, method = _nearest_with_bbox_fallback(
            engine, labels, stats, hint.anchor_xy, radius
        )
        if label in used:
            prev = used[label]
            raise engine.RedrawError(
                f"OCR_PIXEL_LABEL_DUPLICATE label={label} "
                f"hints={prev.text!r},{hint.text!r}"
            )
        used[label] = hint
        glyph = engine._glyph_from_label(hint.text, label, stats, centers)
        glyphs.append(glyph)
        binding_methods[str(hint.hint_id)] = {
            "method": method,
            "distance": round(float(distance), 3),
            "pixel_bbox_xywh": list(glyph.box),
        }
        # Keep the measured semantic-anchor distance. Re-querying a broad
        # neighborhood around the component centroid can reintroduce the same
        # multi-component ambiguity before fragment grouping has been audited.
        anchor_distances[str(glyph.label)] = round(float(distance), 2)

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
        "binding_fallback_reason": fallback_error,
    }


def _install_binding_fallback():
    if getattr(_impl, "_bbox_fallback_installed", False):
        return
    original_loader = _impl._ensure_engine_loaded

    def load_and_wrap(engine_source_xz):
        engine = original_loader(engine_source_xz)
        if not getattr(_impl, "_bbox_fallback_installed", False):
            original_bind = _impl._ORIGINAL_BIND

            def safe_bind(image, hints, polarity=None):
                return _bind_with_bbox_fallback(
                    engine, original_bind, image, hints, polarity
                )

            _impl._ORIGINAL_BIND = safe_bind
            _impl._bbox_fallback_installed = True
        return engine

    _impl._ensure_engine_loaded = load_and_wrap


def replace_batch_from_android_bytes(encoded_image, requests_json, ocr_hints_json,
                                     block_size=25, threshold_c=11,
                                     inpaint_radius=2.0, font_paths_json=b"",
                                     engine_source_xz=b"", adapter_source_xz=b""):
    global _impl
    if _impl is None:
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
    _install_binding_fallback()
    return _impl.replace_batch_from_android_bytes(
        encoded_image, requests_json, ocr_hints_json,
        block_size, threshold_c, inpaint_radius,
        font_paths_json, engine_source_xz,
    )
