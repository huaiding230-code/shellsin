"""Chaquopy entry point loading the GPT 0.4.4 adapter and applying a safe pixel-only binding fallback."""
from __future__ import annotations
import lzma
import math
import sys
import types

_impl = None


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
            radius = max(8.0, 0.36 * (
                hint.ocr_box_xywh[3] if getattr(hint, "ocr_box_xywh", None) else 26.0
            ))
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
