#!/usr/bin/env python3
"""Runtime font-library fallback for receipt ASCII alphanumeric glyphs. NumPy/OpenCV only."""
from __future__ import annotations
import io, json
from collections import defaultdict
import cv2
import numpy as np

X_SCALES = (0.45, 0.55, 0.65, 0.70, 0.85, 1.00, 1.15, 1.30)
# Search row-matched oblique shear jointly with width and pen weight.
SHEAR_SCALES = (-0.14, -0.07, 0.0, 0.07, 0.14)
WEIGHTS = (-1, 0, 1)
# Keep one coherent fitted typeface: median-fusing unrelated target glyph contours
# creates broken flags/feet on small digits such as 1.
TOP_FONTS = 1
CANONICAL_W = 128
CANONICAL_H = 256
MODEL_HEIGHT = 24


def _tight_binary(mask):
    yy, xx = np.where(mask > 0)
    if len(xx) < 5:
        return None
    result = (mask[yy.min():yy.max()+1, xx.min():xx.max()+1] > 0).astype(np.uint8)
    h, w = result.shape
    if h < 7 or h > 40 or w < 2 or w > 32 or w / max(h, 1) > 1.40:
        return None
    return result


def extract_observed_glyphs(
    binary,
    observations,
    target_class="digit",
    excluded_character="7",
    labels=None,
    excluded_characters=None,
):
    """Extract peer glyphs, preferring exact final pixel-glyph IDs from capture.

    A sparse replacement batch supplies the complete set of output characters
    so every synthesized glyph is fitted from the same untouched peer set.
    This keeps family selection independent of which target is processed first.
    """
    height, width = binary.shape[:2]
    excluded = {str(excluded_character)}
    excluded.update(str(value) for value in (excluded_characters or []))
    grouped = defaultdict(list)
    for item in observations:
        text = str(item.get('text', ''))
        if len(text) != 1 or not text.isascii() or not text.isalnum() or text in excluded:
            continue
        if target_class == "digit" and not text.isdigit():
            continue
        if target_class == "letter" and not text.isalpha():
            continue
        if target_class not in ("digit", "letter", "alnum"):
            raise ValueError(f"unsupported font-fit character class: {target_class}")
        try:
            x, y, w, h = (int(item[k]) for k in ('x', 'y', 'w', 'h'))
        except (KeyError, TypeError, ValueError):
            continue
        if w < 2 or h < 7:
            continue
        left, top = max(0, x), max(0, y)
        right, bottom = min(width, x + w), min(height, y + h)
        if right-left < 2 or bottom-top < 7:
            continue

        pixel_label = item.get("pixel_label")
        if labels is not None and pixel_label is not None:
            pixel_label = int(pixel_label)
            if pixel_label <= 0:
                continue
            crop_labels = labels[top:bottom, left:right]
            glyph_mask = (crop_labels == pixel_label).astype(np.uint8)
        else:
            glyph_mask = (binary[top:bottom, left:right] > 0).astype(np.uint8)

        glyph = _tight_binary(glyph_mask)
        if glyph is not None:
            grouped[text].append(glyph)
    selected = []
    for character, glyphs in grouped.items():
        glyphs.sort(key=lambda a: (a.shape[0], a.shape[1]))
        if len(glyphs) <= 3:
            chosen = glyphs
        else:
            indices = np.linspace(0, len(glyphs)-1, 3).round().astype(int)
            chosen = [glyphs[int(i)] for i in indices]
        selected.extend((character, glyph) for glyph in chosen)
    return selected


def _template_transform(base, target_height, xscale, weight, shear=0.0):
    yy, xx = np.where(base > 0)
    if len(xx) == 0:
        return np.zeros((target_height, 1), dtype=np.uint8)
    tight = (base[yy.min():yy.max()+1, xx.min():xx.max()+1] > 0).astype(np.uint8)
    bh, bw = tight.shape
    target_width = max(1, int(round(bw * target_height / max(bh, 1) * xscale)))
    rendered = cv2.resize(tight * 255, (target_width, target_height), interpolation=cv2.INTER_CUBIC) > 127
    if weight > 0:
        rendered = cv2.dilate(rendered.astype(np.uint8), np.ones((3,3), np.uint8), iterations=1) > 0
    elif weight < 0:
        rendered = cv2.erode(rendered.astype(np.uint8), np.ones((3,3), np.uint8), iterations=1) > 0
    shear = float(shear)
    if abs(shear) > 1e-5 and target_height > 1:
        # x' = x + shear*y. Expand the canvas instead of clipping either end.
        total_shift = shear * float(target_height - 1)
        left_pad = int(np.ceil(max(0.0, -total_shift))) + 1
        right_pad = int(np.ceil(max(0.0, total_shift))) + 1
        matrix = np.asarray([[1.0, shear, float(left_pad)], [0.0, 1.0, 0.0]], dtype=np.float32)
        shifted = cv2.warpAffine(
            rendered.astype(np.uint8) * 255,
            matrix,
            (int(rendered.shape[1] + left_pad + right_pad), int(target_height)),
            flags=cv2.INTER_CUBIC,
            borderMode=cv2.BORDER_CONSTANT,
            borderValue=0,
        )
        rendered = shifted > 127
    return rendered.astype(np.uint8)

def _centered_iou(first, second):
    h1, w1 = first.shape
    h2, w2 = second.shape
    h, w = max(h1,h2)+4, max(w1,w2)+4
    a = np.zeros((h,w), np.uint8)
    b = np.zeros((h,w), np.uint8)
    y,x = (h-h1)//2, (w-w1)//2
    a[y:y+h1,x:x+w1] = first > 0
    y,x = (h-h2)//2, (w-w2)//2
    b[y:y+h2,x:x+w2] = second > 0
    return float(np.count_nonzero(a & b) / max(1, np.count_nonzero(a | b)))


def _signed_distance(mask):
    padded = np.pad((mask > 0).astype(np.uint8), 1)
    inside = cv2.distanceTransform(padded, cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
    outside = cv2.distanceTransform(1-padded, cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
    return np.where(padded > 0, inside-0.5, -outside+0.5)[1:-1,1:-1].astype(np.float32)


def _normalize_sdf(mask):
    sdf = _signed_distance(mask)
    h,w = sdf.shape
    yy,xx = np.mgrid[0:CANONICAL_H,0:CANONICAL_W].astype(np.float32)
    map_x = xx*(w-1)/max(CANONICAL_W-1,1)
    map_y = yy*(h-1)/max(CANONICAL_H-1,1)
    return cv2.remap(sdf,map_x,map_y,cv2.INTER_LINEAR,borderMode=cv2.BORDER_CONSTANT,borderValue=-10.0)


def build_font_library_model(
    font_library_bytes,
    binary,
    observations,
    top_count=TOP_FONTS,
    target_class="digit",
    target_character="7",
    labels=None,
    excluded_characters=None,
    preferred_font_index=None,
    max_target_width=None,
    target_render_height=None,
    stroke_reference_masks=None,
    shared_font_style_lock=None,
):
    """Fit candidate typefaces to untouched peers and optionally lock a row family."""
    library = np.load(io.BytesIO(bytes(font_library_bytes)), allow_pickle=False)
    charset = [str(c) for c in library['charset']]
    metadata = json.loads(str(library['metadata']))
    char_index = {c:i for i,c in enumerate(charset)}
    packed_data, offsets, shapes = library['data'], library['offsets'], library['shapes']
    chars_per_font = len(charset)
    font_count = len(metadata)
    preferred_family = None
    if target_class == "digit" and preferred_font_index is not None:
        preferred_index = int(preferred_font_index)
        if preferred_index < 0 or preferred_index >= len(metadata):
            raise RuntimeError(
                f"FONT_LIBRARY_PREFERRED_STYLE_INDEX_INVALID index={preferred_index} "
                f"font_count={len(metadata)}"
            )
        preferred_family = str(metadata[preferred_index].get("family", ""))
        if not preferred_family:
            raise RuntimeError(
                f"FONT_LIBRARY_PREFERRED_STYLE_FAMILY_MISSING index={preferred_index}"
            )
    locked_font_index = None
    locked_weight = None
    locked_shear = None
    if shared_font_style_lock is not None:
        locked_font_index = int(shared_font_style_lock["font_index"])
        locked_weight = int(shared_font_style_lock["weight"])
        locked_shear = float(shared_font_style_lock["shear"])
        if locked_font_index < 0 or locked_font_index >= font_count:
            raise RuntimeError(
                f"FONT_LIBRARY_SHARED_STYLE_INDEX_INVALID index={locked_font_index} "
                f"font_count={font_count}"
            )
        locked_family = str(metadata[locked_font_index].get("family", ""))
        if preferred_family is not None and locked_family != preferred_family:
            raise RuntimeError(
                "FONT_LIBRARY_SHARED_STYLE_FAMILY_CONFLICT "
                f"locked={locked_family!r} preferred={preferred_family!r}"
            )
        font_indexes = [locked_font_index]
    else:
        font_indexes = (
            [
                index for index, item in enumerate(metadata)
                if str(item.get("family", "")) == preferred_family
            ]
            if preferred_family is not None else range(font_count)
        )
    if preferred_family is not None and not font_indexes:
        raise RuntimeError(
            f"FONT_LIBRARY_SHARED_ROW_FAMILY_HAS_NO_STYLES family={preferred_family!r}"
        )
    decoded_cache = {}
    def template_get(fi, ci):
        key=(fi,ci)
        if key in decoded_cache:
            return decoded_cache[key]
        index=fi*chars_per_font+ci
        h,w=map(int,shapes[index])
        length=(h*w+7)//8
        start=int(offsets[index])
        packed=packed_data[start:start+length]
        result=np.unpackbits(packed)[:h*w].reshape(h,w).astype(np.uint8)
        decoded_cache[key]=result
        return result

    observed=extract_observed_glyphs(
        binary,
        observations,
        target_class=target_class,
        excluded_character=target_character,
        labels=labels,
        excluded_characters=excluded_characters,
    )
    char_types=len(set(c for c,_ in observed))
    # Sparse documents must still be drawable. Use every available same-class
    # peer (including a single digit) to fit the licensed font grid, and let the
    # downstream strict stroke/AA/geometry audits reject a poor match. Requiring
    # six samples and three digit types here made short logs impossible to edit.
    min_types = 1
    min_samples = 1
    if len(observed)<min_samples or char_types<min_types:
        raise RuntimeError(
            f'FONT_FIT_NO_SAME_CLASS_STYLE_EVIDENCE class={target_class} '
            f'samples={len(observed)} types={char_types}; '
            'font synthesis has no source pixels from which to infer local style'
        )
    results=[]
    for fi in font_indexes:
        if target_character not in char_index:
            continue
        # For digits, retain the best fitted transform for EACH pen-weight
        # variant in every font style. A single max-IoU transform per font can
        # discard the only weight that matches an unseen target digit.
        weight_trials = (
            [(locked_weight,)] if locked_weight is not None else
            ([(int(weight),) for weight in WEIGHTS]
             if target_class == "digit" else [tuple(int(v) for v in WEIGHTS)])
        )
        shear_trials = (locked_shear,) if locked_shear is not None else SHEAR_SCALES
        for weight_trial in weight_trials:
            fitted=[]
            for xs in X_SCALES:
                for weight in weight_trial:
                    for shear in shear_trials:
                        grouped=defaultdict(list)
                        cache={}
                        for character, actual in observed:
                            ci=char_index.get(character)
                            if ci is None:
                                continue
                            key=(character,actual.shape[0])
                            if key not in cache:
                                cache[key]=_template_transform(
                                    template_get(fi,ci), actual.shape[0], xs, weight, shear
                                )
                            grouped[character].append(_centered_iou(actual,cache[key]))
                        if len(grouped)<min_types:
                            continue
                        score=float(np.mean([np.median(values) for values in grouped.values()]))
                        fitted.append({
                            'font_index':int(fi),
                            'name':metadata[fi]['name'],
                            'train_iou':score,
                            'xscale':float(xs),
                            'weight':int(weight),
                            'shear':float(shear),
                            'matched_char_types':len(grouped),
                        })
            if target_class == "digit":
                # Keep three distinct geometry/scale candidates per pen weight.
                # A single top-IoU transform can preserve peer silhouettes but
                # lose the target glyph's complete flag, foot or stroke spread.
                fitted.sort(
                    key=lambda item: (
                        -float(item['train_iou']),
                        float(item['xscale']),
                        abs(float(item['shear'])),
                        float(item['shear']),
                    )
                )
                chosen_configs=[]
                seen_transforms=set()
                for item in fitted:
                    transform_key=(
                        round(float(item['xscale']),4),
                        round(float(item['shear']),4),
                    )
                    if transform_key in seen_transforms:
                        continue
                    seen_transforms.add(transform_key)
                    chosen_configs.append(item)
                    if len(chosen_configs)>=3:
                        break
                results.extend(chosen_configs)
            elif fitted:
                results.append(max(fitted,key=lambda item:item['train_iou']))
    minimum_candidates = 3 if target_class == "digit" else min(3,top_count)
    if len(results)<minimum_candidates:
        raise RuntimeError(
            f'FONT_FIT_CANDIDATES_INSUFFICIENT count={len(results)} '
            f'required={minimum_candidates}'
        )
    results.sort(key=lambda item:item['train_iou'],reverse=True)

    target_shape_selection = None
    model_reference_height = MODEL_HEIGHT
    if target_class == "digit":
        import receipt7_render_runtime as render_runtime

        digit_masks = [
            glyph for character, glyph in observed
            if character.isdigit() and character != target_character
        ]
        if len(digit_masks) < 2:
            raise RuntimeError(
                f"FONT_LIBRARY_DIGIT_STYLE_NEEDS_TWO_PEER_DIGITS "
                f"character={target_character!r} peers={len(digit_masks)}"
            )
        target_reference_height = int(round(np.median([
            glyph.shape[0] for glyph in digit_masks
        ])))
        peer_digit_width = float(np.median([
            glyph.shape[1] * target_reference_height / max(glyph.shape[0], 1)
            for glyph in digit_masks
        ]))
        reference_masks = (
            [np.asarray(mask, dtype=np.uint8) for mask in stroke_reference_masks]
            if stroke_reference_masks is not None else
            [glyph for _, glyph in observed]
        )
        row_strokes = [
            profile for profile in (
                render_runtime.stroke_stats(
                    mask, measurement_scale=render_runtime.STROKE_MEASURE_SCALE
                ) for mask in reference_masks
            )
            if profile is not None
        ]
        if len(row_strokes) < 2:
            raise RuntimeError(
                f"FONT_LIBRARY_DIGIT_STROKE_REFERENCES_INSUFFICIENT "
                f"character={target_character!r} count={len(row_strokes)}"
            )
        row_median = float(np.median([
            float(profile["median"]) for profile in row_strokes
        ]))
        row_mean = float(np.median([
            float(profile["mean"]) for profile in row_strokes
        ]))
        row_p90 = float(np.median([
            float(profile["p90"]) for profile in row_strokes
        ]))
        output_height = int(target_render_height or target_reference_height)
        if output_height < 7:
            raise RuntimeError(
                f"FONT_LIBRARY_DIGIT_RENDER_HEIGHT_INVALID value={output_height}"
            )

        same_family_compatible = []
        fallback_family_compatible = []
        candidate_geometry = []
        # Silhouette fit is a hard eligibility condition; stroke width only
        # ranks candidates after the existing 0.55 minimum has been met.
        strict_fit_candidates = [
            candidate for candidate in results
            if float(candidate.get("train_iou", 0.0)) >= 0.55
        ]
        for candidate in strict_fit_candidates:
            candidate_index = int(candidate["font_index"])
            candidate_family = str(metadata[candidate_index].get("family", ""))
            is_preferred_family = (
                preferred_family is None or candidate_family == preferred_family
            )
            target_mask = _template_transform(
                template_get(candidate_index, char_index[target_character]),
                target_reference_height,
                float(candidate["xscale"]),
                int(candidate["weight"]),
                float(candidate.get("shear", 0.0)),
            )
            yy, xx = np.where(target_mask > 0)
            if len(xx) < 8:
                continue

            component_count, component_labels, component_stats, _ = (
                cv2.connectedComponentsWithStats(
                    (target_mask > 0).astype(np.uint8), 8
                )
            )
            if component_count != 2:
                continue
            ink_area = int(component_stats[1, cv2.CC_STAT_AREA])
            occupied_rows = int(np.count_nonzero(np.count_nonzero(target_mask, axis=1)))
            vertical_coverage = occupied_rows / max(target_reference_height, 1)
            if vertical_coverage < 0.80:
                continue

            row_widths = np.count_nonzero(target_mask, axis=1)
            top_band = row_widths[:max(2, int(round(target_reference_height * 0.28)))]
            bottom_band = row_widths[int(round(target_reference_height * 0.78)):]
            top_span = int(top_band.max(initial=0))
            bottom_span = int(bottom_band.max(initial=0))
            width_ratio = float(target_mask.shape[1]) / max(peer_digit_width, 1.0)

            # The printed numeral 1 has a stricter flag/foot topology requirement.
            # It shares all other selection, width, and stroke rules with 0-9.
            one_flag_ok = True
            top_lead_width = None
            top_peak_width = None
            tapered_flag = None
            if target_character == "1":
                top_profile = row_widths[:max(
                    3, int(round(target_reference_height * 0.28))
                )]
                nonzero_top = top_profile[top_profile > 0]
                top_lead_width = int(nonzero_top[0]) if len(nonzero_top) else 0
                top_peak_width = int(nonzero_top.max(initial=0))
                tapered_flag = (
                    top_lead_width <= max(2, int(round(target_mask.shape[1] * 0.30)))
                    and top_peak_width >= max(4, int(round(target_mask.shape[1] * 0.50)))
                    and top_peak_width - top_lead_width >= 2
                )
                one_flag_ok = (
                    top_span >= 3
                    and bottom_span >= 3
                    and tapered_flag
                )
            if not one_flag_ok:
                continue

            natural_width = int(target_mask.shape[1])
            if max_target_width is not None and natural_width > int(max_target_width):
                continue
            profile = render_runtime.stroke_stats(
                target_mask,
                measurement_scale=render_runtime.STROKE_MEASURE_SCALE,
            )
            if profile is None:
                continue
            median_error = abs(float(profile["median"]) - row_median)
            mean_error = abs(float(profile["mean"]) - row_mean)
            p90_error = abs(float(profile["p90"]) - row_p90)

            # Rank the candidate by the stroke profile of the ACTUAL final
            # source-resolution render, not by the pre-normalized font mask.
            # _normalize_sdf + cubic 8x resize + 0.5 contour + INTER_AREA is
            # the exact sequence used by gpt_reference_receipt_pipeline.render_sdf.
            rendered_stroke = None
            rendered_stroke_errors = None
            rendered_best_offset = None
            rendered_width = max(
                5,
                int(round(
                    output_height * float(target_mask.shape[1])
                    / max(float(target_mask.shape[0]), 1.0)
                )),
            )
            if max_target_width is not None and rendered_width > int(max_target_width):
                continue
            candidate_model = _normalize_sdf(target_mask)
            candidate_sdf_hi = cv2.resize(
                candidate_model,
                (rendered_width * 8, output_height * 8),
                interpolation=cv2.INTER_CUBIC,
            )
            def evaluate_render_offset(candidate_offset):
                """Exact final-scale measurement for one candidate edge offset."""
                alpha_hi = np.clip(0.5 + candidate_sdf_hi - float(candidate_offset), 0.0, 1.0)
                candidate_alpha = cv2.resize(
                    alpha_hi,
                    (rendered_width, output_height),
                    interpolation=cv2.INTER_AREA,
                )
                candidate_profile = render_runtime.stroke_stats(
                    candidate_alpha,
                    measurement_scale=render_runtime.STROKE_MEASURE_SCALE,
                )
                if candidate_profile is None:
                    return None
                output_solid = (candidate_alpha >= 0.5).astype(np.uint8)
                output_components, _, output_stats, _ = cv2.connectedComponentsWithStats(
                    output_solid, 8
                )
                if output_components != 2:
                    return None
                output_rows = np.count_nonzero(output_solid, axis=1)
                output_coverage = float(np.count_nonzero(output_rows)) / max(output_height, 1)
                if output_coverage < 0.80:
                    return None
                if target_character == "1":
                    output_top = output_rows[:max(2, int(round(output_height * 0.28)))]
                    output_bottom = output_rows[int(round(output_height * 0.78)):]
                    output_middle = output_rows[
                        int(round(output_height * 0.34)):max(
                            int(round(output_height * 0.72)),
                            int(round(output_height * 0.34)) + 1,
                        )
                    ]
                    output_stem = (
                        float(np.median(output_middle[output_middle > 0]))
                        if np.any(output_middle > 0) else 0.0
                    )
                    if (
                        int(np.count_nonzero(output_solid)) < max(
                            18, int(round(output_height * 1.4))
                        )
                        or int(output_top.max(initial=0)) < max(
                            3, int(round(rendered_width * 0.40))
                        )
                        or int(output_bottom.max(initial=0)) < max(
                            3, int(round(rendered_width * 0.40))
                        )
                        or not len(output_middle)
                        or np.any(output_middle == 0)
                        or output_stem < 1.0
                        or output_stem > 3.0
                        or int(output_middle.max(initial=0)) > 4
                    ):
                        return None
                render_median_error = abs(
                    float(candidate_profile["median"]) - row_median
                )
                render_mean_error = abs(
                    float(candidate_profile["mean"]) - row_mean
                )
                render_p90_error = abs(
                    float(candidate_profile["p90"]) - row_p90
                )
                render_rank = (
                    max(render_median_error, render_mean_error),
                    render_median_error + render_mean_error,
                    render_p90_error,
                    abs(float(candidate_offset)),
                    float(candidate_offset),
                )
                errors = {
                    "median": render_median_error,
                    "mean": render_mean_error,
                    "p90": render_p90_error,
                }
                return render_rank, candidate_profile, errors

            # Coarse-to-fine search keeps the exact 32x stroke measurement and
            # every topology gate. Coarse steps locate the best offset basin;
            # the original 0.025px grid is then evaluated locally. If no coarse
            # point is valid, the complete 105-point sweep remains the fallback.
            offset_min = -1.50
            offset_max = 1.10
            offset_coarse_step = 0.25
            offset_fine_step = 0.025
            offset_fine_radius_steps = 6
            coarse_results = {}
            for candidate_offset in np.arange(
                offset_min, offset_max + 0.0001, offset_coarse_step
            ):
                candidate_offset = round(float(candidate_offset), 6)
                evaluated = evaluate_render_offset(candidate_offset)
                if evaluated is not None:
                    coarse_results[candidate_offset] = evaluated
            if coarse_results:
                coarse_best_offset = min(
                    coarse_results,
                    key=lambda value: coarse_results[value][0],
                )
                nearest_grid_index = int(round(
                    (coarse_best_offset - offset_min) / offset_fine_step
                ))
                fine_grid_count = int(round(
                    (offset_max - offset_min) / offset_fine_step
                ))
                fine_start = max(0, nearest_grid_index - offset_fine_radius_steps)
                fine_end = min(
                    fine_grid_count,
                    nearest_grid_index + offset_fine_radius_steps,
                )
                for grid_index in range(fine_start, fine_end + 1):
                    candidate_offset = round(
                        offset_min + grid_index * offset_fine_step, 6
                    )
                    if candidate_offset in coarse_results:
                        continue
                    evaluated = evaluate_render_offset(candidate_offset)
                    if evaluated is not None:
                        coarse_results[candidate_offset] = evaluated
            else:
                for candidate_offset in np.arange(
                    offset_min, offset_max + 0.0001, offset_fine_step
                ):
                    candidate_offset = round(float(candidate_offset), 6)
                    evaluated = evaluate_render_offset(candidate_offset)
                    if evaluated is not None:
                        coarse_results[candidate_offset] = evaluated

            if coarse_results:
                rendered_best_offset = min(
                    coarse_results,
                    key=lambda value: coarse_results[value][0],
                )
                best_render_rank, rendered_stroke, rendered_stroke_errors = (
                    coarse_results[rendered_best_offset]
                )
                rendered_best_offset = float(rendered_best_offset)
            if rendered_stroke is None or rendered_stroke_errors is None:
                continue

            item_report = {
                "character": target_character,
                "name": str(candidate["name"]),
                "font_family": candidate_family,
                "preferred_family_match": bool(is_preferred_family),
                "train_iou": round(float(candidate["train_iou"]), 4),
                "natural_width_px": natural_width,
                "peer_digit_median_width_px": round(peer_digit_width, 3),
                "width_ratio_to_peer_digits": round(width_ratio, 4),
                "connected_components": component_count - 1,
                "vertical_coverage": round(vertical_coverage, 4),
                "ink_pixels": ink_area,
                "top_span_px": top_span,
                "bottom_span_px": bottom_span,
                "top_lead_width_px": top_lead_width,
                "top_peak_width_px": top_peak_width,
                "tapered_top_flag": tapered_flag,
                "target_stroke": {
                    "median": round(float(profile["median"]), 4),
                    "mean": round(float(profile["mean"]), 4),
                    "p90": round(float(profile["p90"]), 4),
                },
                "row_stroke_reference": {
                    "median": round(row_median, 4),
                    "mean": round(row_mean, 4),
                    "p90": round(row_p90, 4),
                },
                "stroke_errors": {
                    "median": round(median_error, 4),
                    "mean": round(mean_error, 4),
                    "p90": round(p90_error, 4),
                },
                "rendered_stroke": {
                    "median": round(float(rendered_stroke["median"]), 5),
                    "mean": round(float(rendered_stroke["mean"]), 5),
                    "p90": round(float(rendered_stroke["p90"]), 5),
                    "width_px": int(rendered_width),
                    "height_px": int(output_height),
                    "best_offset_px": round(float(rendered_best_offset), 5),
                },
                "rendered_stroke_errors": {
                    key: round(float(value), 5)
                    for key, value in rendered_stroke_errors.items()
                },
            }
            candidate_geometry.append(item_report)
            entry = (candidate, target_mask, item_report)
            if is_preferred_family:
                same_family_compatible.append(entry)
            else:
                fallback_family_compatible.append(entry)

        # A preferred family is selected once from the untouched row and is
        # shared by every synthesized digit in that row. Do not switch fonts
        # per character; fail explicitly if this family lacks a safe complete
        # target glyph.
        compatible = (
            same_family_compatible
            if preferred_family is not None
            else same_family_compatible + fallback_family_compatible
        )
        if not compatible:
            if preferred_family is not None:
                raise RuntimeError(
                    f"FONT_LIBRARY_SHARED_ROW_FAMILY_DIGIT_UNAVAILABLE "
                    f"character={target_character!r} family={preferred_family!r}: "
                    + json.dumps(candidate_geometry, ensure_ascii=False)
                )
            raise RuntimeError(
                f"FONT_LIBRARY_NO_COMPLETE_STYLE_MATCHED_DIGIT character={target_character!r}: "
                + json.dumps(candidate_geometry, ensure_ascii=False)
            )

        compatible.sort(
            key=lambda row: (
                max(
                    float(row[2]["rendered_stroke_errors"]["median"]),
                    float(row[2]["rendered_stroke_errors"]["mean"]),
                ),
                float(row[2]["rendered_stroke_errors"]["median"])
                + float(row[2]["rendered_stroke_errors"]["mean"]),
                float(row[2]["rendered_stroke_errors"]["p90"]),
                0 if row[2]["preferred_family_match"] else 1,
                -float(row[0]["train_iou"]),
                str(row[0]["name"]),
            )
        )
        selected_candidate, selected_mask, selected_report = compatible[0]
        family_fallback_applied = bool(
            preferred_family is not None
            and not bool(selected_report["preferred_family_match"])
        )
        model_reference_height = int(target_reference_height)
        model = _normalize_sdf(selected_mask)
        chosen = [dict(selected_candidate)]
        target_shape_selection = dict(selected_report)
        target_shape_selection.update({
            "method": "one_shared_digit_selector_0_to_9",
            "candidate_count": len(candidate_geometry),
            "compatible_candidate_count": len(compatible),
            "reference_height_px": int(target_reference_height),
            "render_height_px": int(output_height),
            "rendered_stroke_errors": selected_report["rendered_stroke_errors"],
            "selected_font_index": int(selected_candidate["font_index"]),
            "selected_style_name": str(selected_candidate["name"]),
            "selected_font_family": str(
                metadata[int(selected_candidate["font_index"])].get("family", "")
            ),
            "preferred_shared_font_family": preferred_family,
            "family_fallback_applied": family_fallback_applied,
            "family_lock_applied": preferred_family is not None,
            "family_preference_used_as_tie_breaker": preferred_family is None,
            "preferred_family_compatible_candidate_count": len(same_family_compatible),
            "fallback_family_compatible_candidate_count": len(fallback_family_compatible),
            "strictly_compatible_font_indexes": [
                int(row[0]["font_index"]) for row in compatible
            ],
            "target_glyph_aspect_ratio": round(
                float(selected_mask.shape[1]) / max(float(selected_mask.shape[0]), 1.0),
                6,
            ),
            "candidate_audit_top8": sorted(
                candidate_geometry,
                key=lambda item: (
                    max(
                        item["rendered_stroke_errors"]["median"],
                        item["rendered_stroke_errors"]["mean"],
                    ),
                    item["rendered_stroke_errors"]["median"]
                    + item["rendered_stroke_errors"]["mean"],
                    item["rendered_stroke_errors"]["p90"],
                    -item["train_iou"],
                ),
            )[:8],
        })
    else:
        if preferred_font_index is None:
            chosen = results[:min(top_count, len(results))]
        else:
            preferred = [
                dict(candidate) for candidate in results
                if int(candidate["font_index"]) == int(preferred_font_index)
            ]
            if not preferred:
                raise RuntimeError(
                    f"FONT_LIBRARY_SHARED_ROW_FAMILY_NOT_FOUND font_index={preferred_font_index}; "
                    f"candidates={json.dumps(results[:8], ensure_ascii=False)}"
                )
            chosen = [preferred[0]]

    if target_class != "digit":
        models=[]
        for candidate in chosen:
            glyph7=template_get(candidate['font_index'],char_index[target_character])
            rendered=_template_transform(glyph7,MODEL_HEIGHT,candidate['xscale'],candidate['weight'],candidate.get('shear',0.0))
            models.append(_normalize_sdf(rendered))
        model=np.median(np.stack(models,axis=0),axis=0).astype(np.float32)
    report={'method':('one_shared_digit_selector_0_to_9' if target_class == "digit"
                      else 'same_class_ocr_glyphs_fit_top_font_library_sdf_consensus'),
        'font_library_version':f'v3_{font_count}_styles_ascii_alphanumeric','font_library_bytes':len(font_library_bytes),
        'target_character_class':target_class,'target_character':target_character,
        'excluded_training_characters': sorted({str(excluded_character) for excluded_character in
                                                [target_character, *(excluded_characters or [])]}),
        'preferred_font_index': (int(preferred_font_index) if preferred_font_index is not None else None),
        'target_family_lock_applied': preferred_font_index is not None,
        'shared_font_style_lock': (
            {
                'font_index': locked_font_index,
                'name': str(metadata[locked_font_index].get('name', '')),
                'family': str(metadata[locked_font_index].get('family', '')),
                'weight': locked_weight,
                'shear': locked_shear,
            } if locked_font_index is not None else None
        ),
        'target_family_style_fallback_applied': bool(
            target_class == "digit" and preferred_font_index is not None and chosen
            and int(chosen[0]["font_index"]) != int(preferred_font_index)
            and str(metadata[int(chosen[0]["font_index"])].get("family", "")) == preferred_family
        ),
        'target_font_family_fallback_applied': bool(
            target_class == "digit" and preferred_family is not None and chosen
            and str(metadata[int(chosen[0]["font_index"])].get("family", "")) != preferred_family
        ),
        'training_char_types':char_types,'training_glyph_samples':len(observed),
        'sparse_peer_fit': len(observed) < (6 if target_class == "digit" else 12),
        'fit_evidence_level': ('ROBUST' if len(observed) >= (6 if target_class == "digit" else 12)
                               and char_types >= (3 if target_class == "digit" else 6)
                               else 'SPARSE_STRICT_AUDIT_REQUIRED'),
        'native_target_pixels_used_for_font_selection_or_generation':False,
        'selected_candidates':chosen,'candidate_scores':results,'consensus_fonts':len(chosen),
        'fitted_shear_slope':round(float(chosen[0].get('shear',0.0)),4) if chosen else 0.0,
        'fitted_slant_angle_degrees':round(float(np.degrees(np.arctan(float(chosen[0].get('shear',0.0))))),3) if chosen else 0.0,
        'target_shape_selection':target_shape_selection,
        'model_reference_height_px':model_reference_height,'canonical_sdf_size':[CANONICAL_W,CANONICAL_H]}
    return model,report


def extract_native_seven_masks(binary, observations):
    count, labels, stats, centers = cv2.connectedComponentsWithStats(binary.astype(np.uint8),8)
    image_h,image_w=binary.shape[:2]
    found=[]
    for item in observations:
        if str(item.get('text',''))!='7':
            continue
        try:
            x,y,w,h=(int(item[k]) for k in ('x','y','w','h'))
        except (KeyError,TypeError,ValueError):
            continue
        left,top=max(0,x),max(0,y)
        right,bottom=min(image_w,x+w),min(image_h,y+h)
        if right<=left or bottom<=top:
            continue
        roi=labels[top:bottom,left:right]
        candidates=[]
        for label in np.unique(roi):
            if label==0:
                continue
            overlap=int(np.count_nonzero(roi==label))
            bx,by,bw,bh,area=map(int,stats[label])
            cx,cy=map(float,centers[label])
            if area<5 or bw<2 or bh<5:
                continue
            ratio=overlap/max(1,area)
            center_inside=(left-2<=cx<right+2 and top-2<=cy<bottom+2)
            if ratio<0.45 and not center_inside:
                continue
            candidates.append((overlap,ratio,label))
        if not candidates:
            continue
        _,_,label=max(candidates,key=lambda row:(row[0],row[1]))
        bx,by,bw,bh,area=map(int,stats[label])
        mask=(labels[by:by+bh,bx:bx+bw]==label).astype(np.uint8)
        if mask.sum()<8:
            continue
        found.append({'mask':mask,'bbox_xywh':[bx,by,bw,bh],
                      'ocr_bbox_xywh':[x,y,w,h],'area':int(mask.sum())})
    return found


def build_native_seven_model(binary, observations, max_samples=4):
    """Build shape model from a dominant size cluster of actual 7 components."""
    found=extract_native_seven_masks(binary,observations)
    if not found:
        return None,None,{'native_glyph_count':0,'method':'no_native_7_found'}
    heights=np.asarray([entry['mask'].shape[0] for entry in found],dtype=np.int32)
    median_height=int(np.median(heights))
    tolerance=max(1,int(round(median_height*0.06)))
    cluster=[i for i,e in enumerate(found) if abs(e['mask'].shape[0]-median_height)<=tolerance]
    if cluster:
        found=[found[i] for i in cluster]
    normalized=[_normalize_sdf(e['mask']) for e in found]
    similarities=np.eye(len(found),dtype=np.float32)
    for i in range(len(found)):
        for j in range(i+1,len(found)):
            a,b=normalized[i]>=0,normalized[j]>=0
            value=float(np.count_nonzero(a&b)/max(1,np.count_nonzero(a|b)))
            similarities[i,j]=similarities[j,i]=value
    quality=similarities.sum(axis=1)/max(1,len(found)-1)
    chosen_idx=np.argsort(-quality,kind='stable')[:min(max_samples,len(found))]
    model=np.median(np.stack([normalized[int(i)] for i in chosen_idx]),axis=0).astype(np.float32)
    reference_height=float(np.median([found[int(i)]['mask'].shape[0] for i in chosen_idx]))
    report={'method':'native_7_sdf_consensus_from_original_image','native_glyph_count':len(found),
        'size_cluster_height_px':median_height,'size_cluster_tolerance_px':tolerance,
        'selected_count':len(chosen_idx),'selected_glyphs':[found[int(i)]['bbox_xywh'] for i in chosen_idx],
        'pairwise_shape_iou':np.round(similarities,4).tolist(),
        'per_glyph_consistency':np.round(quality,4).tolist(),
        'model_reference_height_px':reference_height,'native_7_pixels_used_for_shape':True}
    return model,reference_height,report
