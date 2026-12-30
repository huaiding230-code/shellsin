#!/usr/bin/env python3
"""Independent GPT reference renderer for strict, pixel-grounded text replacement.

This is a standalone experiment. It does not import or call the Android APK's
production code. OCR is only used to attach semantic character labels to
pixel-connected components; pixels, geometry, style, color and protection are
measured from the immutable input image.
"""
from __future__ import annotations

import json
import base64
import math
import hashlib
from dataclasses import dataclass, asdict
from pathlib import Path
from typing import Iterable

# Android OCR centers can be offset from asymmetric receipt glyphs. Keep the
# semantic-hint and replacement-request mapping radii in one conservative floor.
ANDROID_MIN_ANCHOR_RADIUS_PX = 10.0

import cv2
import numpy as np
try:
    import pytesseract
except Exception:  # Android build delegates OCR to the APK PaddleOCR engine.
    pytesseract = None
try:
    from PIL import Image, ImageDraw, ImageFont
except Exception:
    Image = ImageDraw = ImageFont = None
# Host-side regression and Chaquopy must measure the same binary glyph skeleton.
# Never select scikit-image opportunistically: it produces different discrete
# medial-axis pixels and therefore different stroke-width medians at receipt scale.
import receipt7_render_runtime as _render_runtime


def skeletonize(mask):
    return _render_runtime._morphological_skeleton(
        (np.asarray(mask) > 0).astype(np.uint8)
    ).astype(bool)


SKELETON_IMPLEMENTATION = "receipt7_render_runtime_opencv_morphological_skeleton_v1"

@dataclass
class Glyph:
    char: str
    x: int
    y: int
    w: int
    h: int
    label: int
    cx: float
    cy: float
    conf: float = 1.0

    @property
    def box(self):
        return (self.x, self.y, self.w, self.h)

    @property
    def baseline(self):
        return self.y + self.h


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as f:
        for block in iter(lambda: f.read(1024 * 1024), b''):
            h.update(block)
    return h.hexdigest()


def scan_components(image: np.ndarray, block_size: int = 25, c: int = 11,
                    polarity: str = 'dark_on_light'):
    gray = cv2.cvtColor(image, cv2.COLOR_BGR2GRAY)
    if polarity not in ('dark_on_light', 'light_on_dark'):
        raise RuntimeError(f'PIXEL_SCAN_POLARITY_UNSUPPORTED: {polarity!r}')
    threshold_type = (cv2.THRESH_BINARY_INV if polarity == 'dark_on_light'
                      else cv2.THRESH_BINARY)
    binary = cv2.adaptiveThreshold(
        gray, 255, cv2.ADAPTIVE_THRESH_GAUSSIAN_C,
        threshold_type, block_size, c,
    )
    count, labels, stats, centers = cv2.connectedComponentsWithStats(binary, 8)
    return binary, labels, stats, centers, count - 1


def infer_selected_text_polarity(source: np.ndarray, ocr_hints: list[dict]):
    """Infer foreground polarity from selected OCR anchors, not image-wide brightness."""
    gray = cv2.cvtColor(source, cv2.COLOR_BGR2GRAY).astype(np.float32)
    height, width = gray.shape
    votes = []
    details = []
    for hint in ocr_hints:
        if not hint.get('selected', False):
            continue
        try:
            ax, ay = map(float, hint['anchor_xy'])
        except Exception:
            continue
        cx, cy = int(round(ax)), int(round(ay))
        left, right = max(0, cx - 16), min(width, cx + 17)
        top, bottom = max(0, cy - 16), min(height, cy + 17)
        patch = gray[top:bottom, left:right]
        py, px = np.ogrid[top:bottom, left:right]
        distance = np.hypot(px - ax, py - ay)
        inner = patch[distance <= 8.0]
        ring = patch[(distance > 8.0) & (distance <= 15.0)]
        if inner.size < 12 or ring.size < 20:
            continue
        background = float(np.median(ring))
        low = float(np.percentile(inner, 10))
        high = float(np.percentile(inner, 90))
        dark_contrast = background - low
        light_contrast = high - background
        strongest = max(dark_contrast, light_contrast)
        if strongest < 18.0:
            vote = 'inconclusive'
        elif light_contrast >= dark_contrast * 1.35:
            vote = 'light_on_dark'
        elif dark_contrast >= light_contrast * 1.35:
            vote = 'dark_on_light'
        else:
            vote = 'inconclusive'
        if vote != 'inconclusive':
            votes.append(vote)
        details.append({
            'id': hint.get('id'), 'text': str(hint.get('text', '')),
            'anchor_xy': [round(ax, 2), round(ay, 2)],
            'ring_background_median': round(background, 2),
            'inner_p10': round(low, 2), 'inner_p90': round(high, 2),
            'dark_contrast': round(dark_contrast, 2),
            'light_contrast': round(light_contrast, 2), 'vote': vote,
        })
    if not votes:
        return 'dark_on_light', {
            'method': 'selected_anchor_local_polarity',
            'status': 'NO_CONFIDENT_VOTE_DEFAULT_DARK_ON_LIGHT',
            'votes': details,
        }
    if len(set(votes)) != 1:
        raise RuntimeError('ANDROID_SELECTED_TEXT_POLARITY_CONFLICT: ' +
                           json.dumps(details, ensure_ascii=False))
    return votes[0], {
        'method': 'selected_anchor_local_polarity',
        'status': 'CONSENSUS',
        'polarity': votes[0],
        'votes': details,
    }


def resolve_component(labels, stats, centers, anchor_xy, radius=9.0):
    """Resolve an OCR center against actual foreground pixels, never only a CC centroid.

    OCR centers commonly fall in the hollow interior of glyphs or between the
    top flag and stem of a narrow receipt '1'. The component centroid can be
    farther than the search radius even while real ink is immediately adjacent.
    Measure the nearest labeled foreground pixel inside the radius instead.
    """
    ax, ay = map(float, anchor_xy)
    radius = float(radius)
    if not math.isfinite(ax) or not math.isfinite(ay) or not math.isfinite(radius) or radius < 0:
        raise RuntimeError(f'PIXEL_COMPONENT_INVALID_ANCHOR anchor={anchor_xy} radius={radius}')
    image_height, image_width = labels.shape[:2]
    left = max(0, int(math.floor(ax - radius)))
    top = max(0, int(math.floor(ay - radius)))
    right = min(image_width, int(math.ceil(ax + radius)) + 1)
    bottom = min(image_height, int(math.ceil(ay + radius)) + 1)
    if right <= left or bottom <= top:
        raise RuntimeError(f'PIXEL_COMPONENT_NOT_FOUND anchor={anchor_xy} radius={radius} reason=OUTSIDE_IMAGE')

    roi_labels = labels[top:bottom, left:right]
    yy, xx = np.ogrid[top:bottom, left:right]
    distance2 = (xx.astype(np.float32) - ax) ** 2 + (yy.astype(np.float32) - ay) ** 2
    inside_radius = distance2 <= radius * radius
    cand = []
    for label in range(1, len(stats)):
        x, y, w, h, area = map(int, stats[label])
        # A one-pixel vertical stroke is valid source ink (notably receipt digit '1').
        # Keep area/height gates for noise, but never reject it by width alone.
        if area < 3 or w < 1 or h < 4:
            continue
        if is_background_like_component(x, y, w, h, area, image_width, image_height):
            continue
        local = (roi_labels == label) & inside_radius
        ys, xs = np.nonzero(local)
        if xs.size == 0:
            continue
        pixel_distance2 = (xs.astype(np.float32) + left - ax) ** 2 + (ys.astype(np.float32) + top - ay) ** 2
        nearest_distance = float(math.sqrt(float(pixel_distance2.min())))
        cx, cy = map(float, centers[label])
        centroid_distance = math.hypot(cx - ax, cy - ay)
        cand.append((nearest_distance, centroid_distance, label,
                     (x, y, w, h, area), (cx, cy)))
    cand.sort(key=lambda r: (r[0], r[1], r[2]))
    if not cand:
        raise RuntimeError(f'PIXEL_COMPONENT_NOT_FOUND anchor={anchor_xy} radius={radius} method=nearest_foreground_pixel')
    if (len(cand) > 1 and
        abs(cand[1][0] - cand[0][0]) < 0.35 and
        abs(cand[1][1] - cand[0][1]) < 0.35):
        raise RuntimeError(f'PIXEL_COMPONENT_AMBIGUOUS anchor={anchor_xy} candidates={cand[:2]}')
    distance, _, label, box, center = cand[0]
    return distance, label, box, center


def ocr_glyph_inventory(image, labels, stats, centers):
    """Fast numeric inventory: sparse OCR at half resolution, pixel components at full resolution.

    Digit OCR is deliberately used only as a semantic label. Every returned glyph
    must still map to exactly one connected component in the original-resolution
    scan. This avoids repeating slow full-page alphanumeric OCR for each stress
    level while preserving full-resolution pixel geometry.
    """
    if pytesseract is None:
        raise RuntimeError('DESKTOP_TESSERACT_UNAVAILABLE_USE_ANDROID_OCR_HINTS')
    h_img, w_img = image.shape[:2]
    scale = 0.5 if max(h_img, w_img) >= 700 else 0.75
    small = cv2.resize(image, None, fx=scale, fy=scale, interpolation=cv2.INTER_AREA)
    gray = cv2.cvtColor(small, cv2.COLOR_BGR2GRAY)
    raw = pytesseract.image_to_boxes(
        gray,
        config='--oem 1 --psm 11 -c tessedit_char_whitelist=0123456789.,:',
        lang='eng',
    )
    found: list[Glyph] = []
    seen = set()
    h_small = small.shape[0]
    inv_scale = 1.0 / scale
    for line in raw.splitlines():
        parts = line.split()
        if len(parts) < 5 or len(parts[0]) != 1 or not parts[0].isdigit():
            continue
        try:
            x1, y1, x2, y2 = map(int, parts[1:5])
        except ValueError:
            continue
        x = max(0, int(round(x1 * inv_scale)))
        y = max(0, int(round((h_small - y2) * inv_scale)))
        w = min(w_img - x, int(round((x2 - x1) * inv_scale)))
        hh = min(h_img - y, int(round((y2 - y1) * inv_scale)))
        # Preserve OCR boxes for thin, one-pixel receipt digits such as '1'.
        if w < 1 or hh < 5:
            continue
        anchor = (x + w / 2.0, y + hh / 2.0)
        try:
            _, label, box, center = resolve_component(
                labels, stats, centers, anchor, radius=max(8.0, hh * 0.55)
            )
        except RuntimeError:
            continue
        if label in seen:
            continue
        bx, by, bw, bh, area = box
        ix0, iy0 = max(x, bx), max(y, by)
        ix1, iy1 = min(x + w, bx + bw), min(y + hh, by + bh)
        overlap = max(0, ix1 - ix0) * max(0, iy1 - iy0)
        if overlap == 0:
            continue
        found.append(Glyph(parts[0], bx, by, bw, bh, label, center[0], center[1]))
        seen.add(label)
    return found


def prepare_reference_image(source_path: Path):
    """One immutable full-resolution component scan and one fast semantic OCR pass."""
    source = cv2.imread(str(source_path), cv2.IMREAD_COLOR)
    if source is None:
        raise RuntimeError(f'IMAGE_DECODE_FAILED {source_path}')
    binary, labels, stats, centers, component_count = scan_components(source)
    inventory = ocr_glyph_inventory(source, labels, stats, centers)
    # Compute each glyph's stroke geometry once per immutable image. The previous
    # implementation re-ran skeletonization/distance transforms for every target
    # against the full inventory, multiplying work by the batch size.
    stroke_cache = {}
    return {
        'source_path': str(source_path),
        'source_sha256': sha256_file(Path(source_path)),
        'source': source,
        'binary': binary,
        'labels': labels,
        'stats': stats,
        'centers': centers,
        'component_count': component_count,
        'inventory': inventory,
        'stroke_profiles': stroke_cache,
        'scan_count': 1,
    }


def component_mask(labels, glyph: Glyph):
    x, y, w, h = glyph.box
    return (labels[y:y+h, x:x+w] == glyph.label).astype(np.uint8)


def exact_medoid(pixels: np.ndarray):
    pixels = np.asarray(pixels, dtype=np.uint8).reshape(-1, 3)
    if not len(pixels):
        raise RuntimeError('NO_REAL_SOURCE_COLOR_CANDIDATES')
    colors, counts = np.unique(pixels, axis=0, return_counts=True)
    delta = colors[:, None, :].astype(np.int32) - colors[None, :, :].astype(np.int32)
    d2 = np.sum(delta * delta, axis=2)
    idx = int(np.argmin(d2 @ counts.astype(np.int64)))
    return tuple(map(int, colors[idx])), int(counts[idx])


def glyph_color_vote(source: np.ndarray, labels, glyph: Glyph):
    """Choose a real foreground pixel near the full-ink channel median.

    The previous 35th-68th percentile band excluded much of the darker stroke
    core on some screenshots, making new glyphs visibly lighter than adjacent
    originals. Sampling the complete connected-component ink distribution is
    robust to isolated dark specks while retaining the true local stroke tone.
    The returned BGR triple is still an existing source pixel, never synthesized.
    """
    mask = component_mask(labels, glyph).astype(bool)
    pix = source[glyph.y:glyph.y+glyph.h, glyph.x:glyph.x+glyph.w][mask]
    if len(pix) < 8:
        raise RuntimeError(f'INK_COLOR_SAMPLE_TOO_SMALL label={glyph.label}')
    gray = cv2.cvtColor(pix.reshape(-1, 1, 3), cv2.COLOR_BGR2GRAY).ravel().astype(np.float32)
    median_bgr = np.median(pix.astype(np.float32), axis=0)
    colors, counts = np.unique(pix, axis=0, return_counts=True)
    delta = colors.astype(np.float32) - median_bgr.reshape(1, 3)
    distance = np.sum(delta * delta, axis=1)
    # Tie-break toward the most frequent exact source color.
    best_distance = float(np.min(distance))
    tied = np.flatnonzero(np.isclose(distance, best_distance))
    best = int(tied[np.argmax(counts[tied])])
    color = tuple(map(int, colors[best]))
    return color, {
        'bbox_xywh': [glyph.x, glyph.y, glyph.w, glyph.h],
        'ink_pixels': int(len(pix)),
        'gray_percentiles_full_ink': [round(float(v), 2) for v in np.percentile(gray, [10, 25, 50, 75, 90])],
        'channel_median_bgr': [round(float(v), 2) for v in median_bgr],
        'real_source_bgr': list(color),
        'medoid_exact_color_frequency': int(counts[best]),
        'method': 'full_component_channel_median_nearest_real_source_pixel',
    }


def glyph_core_color_vote(source: np.ndarray, labels, glyph: Glyph):
    """Estimate true foreground from the glyph's medial skeleton, not its AA fringe.

    The full connected-component median includes many antialiased edge pixels.
    Using that value as an opaque foreground makes newly rendered strokes pale.
    Skeleton pixels sample the center of the original strokes; alpha recovery
    then reconstructs the donor's original edge coverage around that true ink.
    The selected BGR value is still an exact pixel from the source image.
    """
    mask = component_mask(labels, glyph).astype(bool)
    core = skeletonize(mask)
    if int(core.sum()) < max(5, int(glyph.h * 0.45)):
        dt = cv2.distanceTransform(mask.astype(np.uint8), cv2.DIST_L2, 5)
        if np.any(mask):
            threshold = max(1.01, float(dt.max()) * 0.62)
            core = mask & (dt >= threshold)
    if int(core.sum()) < 4:
        raise RuntimeError(f'GLYPH_CORE_COLOR_SAMPLE_TOO_SMALL label={glyph.label} samples={int(core.sum())}')
    crop = source[glyph.y:glyph.y+glyph.h, glyph.x:glyph.x+glyph.w]
    all_pixels = crop[mask]
    core_pixels = crop[core]
    median_bgr = np.median(core_pixels.astype(np.float32), axis=0)
    colors, counts = np.unique(core_pixels, axis=0, return_counts=True)
    delta = colors.astype(np.float32) - median_bgr.reshape(1, 3)
    d2 = np.sum(delta * delta, axis=1)
    best_distance = float(np.min(d2))
    tied = np.flatnonzero(np.isclose(d2, best_distance))
    best = int(tied[np.argmax(counts[tied])])
    color = tuple(map(int, colors[best]))
    full_median = np.median(all_pixels.astype(np.float32), axis=0)
    gray_core = cv2.cvtColor(core_pixels.reshape(-1, 1, 3), cv2.COLOR_BGR2GRAY).ravel()
    return color, {
        'bbox_xywh': [glyph.x, glyph.y, glyph.w, glyph.h],
        'full_ink_median_bgr': [round(float(v), 2) for v in full_median],
        'centerline_median_bgr': [round(float(v), 2) for v in median_bgr],
        'centerline_gray_median': round(float(np.median(gray_core)), 2),
        'centerline_pixels': int(len(core_pixels)),
        'real_source_bgr': list(color),
        'medoid_exact_color_frequency': int(counts[best]),
        'method': 'skeleton_centerline_exact_source_pixel_medoid',
    }


def choose_same_row_color(source, labels, stats, target_glyphs: list[Glyph], inventory: list[Glyph], preferred_char: str | None = None,
                          reference_glyphs: list[Glyph] | None = None):
    baseline = float(np.median([g.baseline for g in target_glyphs]))
    height = float(np.median([g.h for g in target_glyphs]))
    midx = float(np.median([g.cx for g in target_glyphs]))
    targets = {g.label for g in target_glyphs}
    refs = []
    use_preferred = False
    if preferred_char and len(target_glyphs) == 1:
        preferred = [g for g in inventory if g.char == preferred_char and g.label not in targets
                     and abs(g.baseline-baseline) <= 2.2 and abs(g.h-height) <= 2.0]
        if preferred:
            refs = preferred
            use_preferred = True
    if not refs:
        refs = [g for g in inventory if g.label not in targets
                and abs(g.baseline-baseline) <= 2.2 and abs(g.h-height) <= 2.0
                and abs(g.cx-midx) <= 12.0*height and g.char.isdigit()
                and g.w >= 2 and g.h >= 7]
    # Multi-character edits prefer untouched peers from the same row.
    peer_refs = [g for g in (reference_glyphs or []) if g.label not in targets]
    if len(target_glyphs) > 1 and len(peer_refs) >= 3:
        color_refs = peer_refs
        colour_reference_scope = 'untouched_same_visual_row_peer_centerlines'
    else:
        color_refs = list(target_glyphs) if len(target_glyphs) > 1 else list(refs or target_glyphs)
        colour_reference_scope = 'selected_target_centerlines_fallback'
    pooled = []
    evidence = []
    for glyph in color_refs:
        mask = component_mask(labels, glyph).astype(bool)
        core = skeletonize(mask)
        if int(core.sum()) < max(5, int(glyph.h*0.45)):
            dt = cv2.distanceTransform(mask.astype(np.uint8), cv2.DIST_L2, 5)
            if np.any(mask):
                core = mask & (dt >= max(1.01, float(dt.max())*0.62))
        crop = source[glyph.y:glyph.y+glyph.h, glyph.x:glyph.x+glyph.w]
        pixels = crop[core]
        if pixels.shape[0] < 4:
            continue
        pooled.append(pixels)
        color, report = glyph_core_color_vote(source, labels, glyph)
        evidence.append({
            'bbox_xywh': list(glyph.box), 'char': glyph.char,
            'centerline_pixels': int(len(pixels)),
            'centerline_medoid_bgr': list(color), 'report': report,
        })
    if not pooled:
        raise RuntimeError('SAME_ROW_COLOR_CENTERLINE_EVIDENCE_INSUFFICIENT')
    all_core = np.concatenate(pooled, axis=0).astype(np.uint8)
    median_bgr = np.median(all_core.astype(np.float32), axis=0)
    colors, counts = np.unique(all_core, axis=0, return_counts=True)
    delta = colors.astype(np.float32) - median_bgr.reshape(1, 3)
    d2 = np.sum(delta*delta, axis=1)
    tied = np.flatnonzero(np.isclose(d2, float(d2.min())))
    selected = int(tied[np.argmax(counts[tied])])
    chosen = tuple(map(int, colors[selected]))
    return chosen, {
        'method': 'same_visual_row_pooled_medial_core_exact_source_pixel_medoid',
        'preferred_replacement_char': preferred_char,
        'colour_reference_scope': colour_reference_scope,
        'candidate_count': len(evidence),
        'centerline_source_pixel_count': int(len(all_core)),
        'pooled_centerline_median_bgr': median_bgr.round(2).tolist(),
        'chosen_bgr': list(chosen),
        'chosen_pixel_frequency': int(counts[selected]),
        'all_candidates_are_original_source_colors': True,
        'per_glyph_evidence': evidence,
    }


def local_background_and_alpha(source, labels, glyph: Glyph, foreground_bgr):
    pad = 4
    x0, y0 = max(0, glyph.x-pad), max(0, glyph.y-pad)
    x1, y1 = min(source.shape[1], glyph.x+glyph.w+pad), min(source.shape[0], glyph.y+glyph.h+pad)
    crop = source[y0:y1, x0:x1].copy()
    core = np.zeros(crop.shape[:2], dtype=np.uint8)
    core[glyph.y-y0:glyph.y-y0+glyph.h, glyph.x-x0:glyph.x-x0+glyph.w] = (
        labels[glyph.y:glyph.y+glyph.h, glyph.x:glyph.x+glyph.w] == glyph.label
    ).astype(np.uint8) * 255
    support = cv2.dilate(core, np.ones((3,3), np.uint8), iterations=1)
    # Background estimate is only for alpha recovery; it is not painted into
    # the image. The batch target cleanup itself uses one shared union inpaint.
    bg = cv2.inpaint(crop, support, 2.0, cv2.INPAINT_TELEA).astype(np.float32)
    obs = crop.astype(np.float32)
    fg = np.asarray(foreground_bgr, dtype=np.float32).reshape(1,1,3)
    v = bg - fg
    den = np.sum(v*v, axis=2)
    num = np.sum((bg-obs)*v, axis=2)
    alpha = np.zeros(core.shape, dtype=np.float32)
    valid = (support > 0) & (den > 25.0)
    alpha[valid] = np.clip(num[valid] / den[valid], 0.0, 1.0)
    alpha[support == 0] = 0
    return alpha, (x0, y0), {
        'foreground_bgr': list(map(int, foreground_bgr)),
        'support_pixels': int(np.count_nonzero(support)),
        'alpha_nonzero': int(np.count_nonzero(alpha > 0.02)),
        'alpha_quantiles': [round(float(v), 3) for v in np.quantile(alpha[alpha>0], [0.1,0.5,0.9])] if np.any(alpha>0) else [],
    }


def centerline_alpha_median(alpha: np.ndarray, origin, labels, glyph: Glyph):
    """Median recovered alpha on the source glyph's medial skeleton."""
    ox, oy = origin
    mask = component_mask(labels, glyph).astype(bool)
    core = skeletonize(mask)
    x0, y0 = glyph.x - ox, glyph.y - oy
    patch = alpha[y0:y0 + glyph.h, x0:x0 + glyph.w]
    if patch.shape != core.shape or not np.any(core):
        raise RuntimeError(f'ALPHA_CORE_GEOMETRY_INVALID glyph={glyph.box}')
    raw_values = patch[core].astype(np.float32)
    values = raw_values if float(np.max(raw_values, initial=0.0)) <= 1.0 else raw_values / 255.0
    values = values[values > 0.02]
    if len(values) < 3:
        raise RuntimeError(f'ALPHA_CORE_EVIDENCE_INSUFFICIENT glyph={glyph.box}')
    return float(np.median(values)), [round(float(v), 4) for v in np.quantile(values, [0.1, 0.5, 0.9])]


def match_donor_alpha_to_target(alpha: np.ndarray, donor: Glyph, target: Glyph,
                                donor_origin, labels, target_core_median: float,
                                target_core_q10: float | None = None,
                                target_core_quantiles: list[float] | None = None):
    """Match the lower antialias-coverage quantile exactly as the v4 reference.

    The 82 MB v4 reference package calibrates q10 only and keeps its strict
    gamma range [0.45, 2.20] and q10 error limit 0.025. q50/q90 are recorded
    for diagnostics, but are not rejection gates in the reference algorithm.
    """
    donor_median, donor_q = centerline_alpha_median(alpha, donor_origin, labels, donor)
    donor_qv = np.asarray(donor_q, dtype=np.float32)
    target_qv = np.asarray(
        target_core_quantiles if target_core_quantiles is not None else
        [float(target_core_q10 if target_core_q10 is not None else target_core_median),
         float(target_core_median), 1.0], dtype=np.float32
    )
    donor_q10 = float(donor_qv[0])
    target_q10 = float(target_qv[0])
    if (donor_median <= 0.05 or target_core_median <= 0.05
            or donor_q10 <= 0.05 or target_q10 <= 0.05):
        raise RuntimeError(
            f'ALPHA_COVERAGE_REFERENCE_INVALID donor={donor_median:.3f} '
            f'target={target_core_median:.3f} donor_q10={donor_q10:.3f} '
            f'target_q10={target_q10:.3f}'
        )
    gamma = math.log(target_q10) / math.log(donor_q10) if abs(donor_q10 - 1.0) > 1e-5 else 1.0
    if not math.isfinite(gamma) or not 0.45 <= gamma <= 2.20:
        raise RuntimeError(
            f'ALPHA_EDGE_PROFILE_MISMATCH gamma={gamma:.4f} '
            f'donor_q10={donor_q10:.4f} target_q10={target_q10:.4f} '
            f'required_gamma=[0.45,2.20]'
        )
    adjusted = np.power(np.clip(alpha.astype(np.float32), 0.0, 1.0), gamma)
    adjusted = np.clip(np.rint(adjusted * 255.0), 0, 255).astype(np.uint8)
    predicted_q10 = float(donor_q10 ** gamma)
    q10_error = abs(predicted_q10 - target_q10)
    if q10_error > 0.025:
        raise RuntimeError(
            f'ALPHA_EDGE_Q10_MATCH_FAILED predicted={predicted_q10:.4f} '
            f'target={target_q10:.4f} error={q10_error:.4f} tolerance=0.025'
        )
    predicted_q = np.power(np.clip(donor_qv, 0.0, 1.0), gamma)
    diagnostic_errors = np.abs(predicted_q - target_qv)
    return adjusted, {
        'method': 'v4_original_q10_only_gamma_calibration',
        'donor_centerline_alpha_quantiles': [round(float(v), 4) for v in donor_qv],
        'target_centerline_alpha_quantiles': [round(float(v), 4) for v in target_qv],
        'predicted_output_centerline_alpha_quantiles': [round(float(v), 4) for v in predicted_q],
        'diagnostic_quantile_errors_q10_q50_q90': [round(float(v), 4) for v in diagnostic_errors],
        'strict_q10_tolerance': 0.025,
        'strict_gamma_range': [0.45, 2.20],
        'target_row_centerline_alpha_median': round(float(target_core_median), 4),
        'donor_centerline_alpha_median': round(float(donor_median), 4),
        'target_row_centerline_alpha_q10': round(target_q10, 4),
        'donor_centerline_alpha_q10': round(donor_q10, 4),
        'coverage_gamma': round(float(gamma), 4),
        'predicted_output_centerline_alpha_q10': round(predicted_q10, 4),
        'q50_q90_are_diagnostic_only': True,
        'foreground_colour_modified': False,
        'reference_source': 'GPT_Photo_Editor_Reference_v4_Strict_Stress_Package/gpt_reference_algorithm.py',
    }



def stroke_profile(mask):
    """Measure stroke thickness on the interior medial skeleton, excluding endpoints and junctions.

    The old local-distance-maxima metric over-weighted junction plateaus and made
    a glyph such as ``4`` appear much heavier than its actual straight strokes.
    A one-pixel skeleton samples the centerline once; only degree-two centerline
    pixels contribute to the primary width distribution. Endpoints and branch
    junctions are kept out of the estimate because they are not stroke shafts.
    """
    solid = (np.asarray(mask) > 0).astype(np.uint8)
    if not np.any(solid):
        return None
    padded = np.pad(solid, 2, mode='constant')
    skel = skeletonize(padded > 0)
    distance = cv2.distanceTransform(padded, cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
    kernel = np.ones((3, 3), np.uint8)
    kernel[1, 1] = 0
    degree = cv2.filter2D(skel.astype(np.uint8), -1, kernel, borderType=cv2.BORDER_CONSTANT)
    shaft = skel & (degree == 2)
    values = (distance[shaft] * 2.0).astype(np.float32)
    method = 'skeleton_degree2_distance_transform'
    if values.size < 4:
        values = (distance[skel] * 2.0).astype(np.float32)
        method = 'skeleton_all_centerline_fallback'
    if values.size == 0:
        return None
    return {
        'median': float(np.median(values)),
        'mean': float(np.mean(values)),
        'p90': float(np.percentile(values, 90)),
        'samples': int(len(values)),
        'measurement': method,
        'skeleton_implementation': SKELETON_IMPLEMENTATION,
    }


def cached_stroke_profile(labels, glyph: Glyph, cache: dict | None = None):
    """Compute an immutable source glyph's stroke profile on first actual use."""
    if cache is None:
        cache = {}
    profile = cache.get(glyph.label)
    if profile is None:
        profile = stroke_profile(component_mask(labels, glyph))
        if profile is not None:
            cache[glyph.label] = profile
    return profile




def is_background_like_component(x: int, y: int, w: int, h: int, area: int,
                                image_width: int, image_height: int) -> bool:
    """Reject adaptive-threshold regions that are clearly page/photo background.

    On light-on-dark photos, THRESH_BINARY can leave a large textured-background
    component connected across much of the image. It is not a glyph and must not
    block replacement ink or suppress the selected text's repair mask.
    """
    image_width = max(1, int(image_width))
    image_height = max(1, int(image_height))
    image_area = image_width * image_height
    bbox_area = max(0, int(w)) * max(0, int(h))
    spans_nearly_entire_page = (
        int(x) <= image_width * 0.04
        and int(y) <= image_height * 0.04
        and int(x + w) >= image_width * 0.96
        and int(y + h) >= image_height * 0.94
        and int(w) >= image_width * 0.88
        and int(h) >= image_height * 0.60
    )
    if spans_nearly_entire_page:
        # The connected component can cover nearly the whole photo while
        # containing relatively few thresholded pixels. Its bounding box, not
        # its raw pixel area, is the decisive evidence that it is background.
        return True
    if int(area) > max(5000, int(round(image_area * 0.12))) and bbox_area > image_area * 0.35:
        return True
    return False


def protected_glyph_component_labels(labels: np.ndarray, stats):
    """Return plausible glyph/punctuation components, excluding photo background."""
    image_height, image_width = labels.shape[:2]
    protected_labels = set()
    ignored_background = []
    for label in range(1, len(stats)):
        x, y, w, h, area = map(int, stats[label])
        # One-pixel vertical glyphs still protect their original ink and block
        # neighboring renders; area/height distinguish them from isolated noise.
        if area < 4 or w < 1 or h < 3:
            continue
        if is_background_like_component(
            x, y, w, h, area, image_width, image_height
        ):
            ignored_background.append({
                "label": int(label),
                "bbox_xywh": [x, y, w, h],
                "area": int(area),
                "reason": "LARGE_CONNECTED_PHOTO_BACKGROUND",
            })
            continue
        protected_labels.add(int(label))
    return protected_labels, ignored_background


def target_cell_geometry(target: Glyph, stats, own_target_labels: set[int]):
    """Estimate safe centered width from every plausible same-row ink obstacle.

    Full-height glyphs and short punctuation are both obstacles. Small hyphens,
    colon dots and decimal points must not be ignored just because their height
    is shorter than a digit; they still need an untouched one-pixel gap.
    """
    image_height = int(max(1, stats[0][3])) if len(stats) else 1
    # Stats do not carry image dimensions, so the caller-provided glyph extents
    # are bounded by the scan's component geometry; background-like rejection
    # is also applied below using the largest observed extents.
    # The actual label-image dimensions are supplied through the cached scan
    # metadata when available, otherwise the max component extent is sufficient.
    max_x = max((int(row[0] + row[2]) for row in stats), default=target.x + target.w)
    max_y = max((int(row[1] + row[3]) for row in stats), default=target.y + target.h)
    image_width = max(max_x, target.x + target.w, 1)
    image_height = max(max_y, target.y + target.h, 1)
    lefts = []
    rights = []
    for label in range(1, len(stats)):
        if label in own_target_labels:
            continue
        x, y, w, h, area = map(int, stats[label])
        # One-pixel vertical glyphs still protect their original ink and block
        # neighboring renders; area/height distinguish them from isolated noise.
        if area < 4 or w < 1 or h < 3:
            continue
        if is_background_like_component(x, y, w, h, area, image_width, image_height):
            continue
        vertical_overlap = max(
            0, min(target.y + target.h, y + h) - max(target.y, y)
        )
        required_overlap = max(2, int(round(min(target.h, h) * 0.25)))
        if vertical_overlap < required_overlap:
            continue
        cx = x + w / 2.0
        item = (cx, x, y, w, h, label)
        if x + w <= target.cx:
            lefts.append(item)
        elif x >= target.cx:
            rights.append(item)
        else:
            # A non-target component already crosses the intended centerline:
            # no positive-width centered replacement can be guaranteed safe.
            lefts.append(item)
            rights.append(item)
    left = max(lefts, key=lambda z: z[0]) if lefts else None
    right = min(rights, key=lambda z: z[0]) if rights else None
    caps = []
    if left:
        caps.append(2.0 * (target.cx - (left[1] + left[3]) - 1.0))
    if right:
        caps.append(2.0 * (right[1] - target.cx - 1.0))
    max_width = int(max(0, math.floor(min(caps)))) if caps else int(target.w)
    max_width = max(0, min(max_width, int(round(target.w * 2.0))))
    return {
        "left_neighbor": None if left is None else {
            "label": left[5], "box": [left[1], left[2], left[3], left[4]],
        },
        "right_neighbor": None if right is None else {
            "label": right[5], "box": [right[1], right[2], right[3], right[4]],
        },
        "target_center_x": round(target.cx, 2),
        "cell_width": max_width,
        "short_punctuation_is_a_blocker": True,
    }

def fit_native_alpha_to_cell(alpha: np.ndarray, donor: Glyph, target: Glyph,
                             cell_width: int, pad: int = 4):
    """Fit a same-style native glyph to the target baseline with near-zero scaling only.

    A visible size mismatch is a hard failure. The previous implementation allowed
    20% horizontal compression, which produced a visibly narrow 0 in the fee-page
    case. v4 allows at most a one-source-pixel correction in width/height.
    """
    donor_w, donor_h = int(donor.w), int(donor.h)
    fit_w = min(donor_w, int(cell_width)) if cell_width > 0 else donor_w
    if fit_w < 5:
        raise RuntimeError(f'TARGET_CHARACTER_CELL_TOO_NARROW width={cell_width} donor={donor_w}')
    h_ratio = int(target.h) / float(donor_h)
    w_ratio = fit_w / float(donor_w)
    if donor_w - fit_w > 1:
        raise RuntimeError(
            f'VISIBLE_WIDTH_COMPRESSION_REJECTED ratio={w_ratio:.3f} donor_w={donor_w} cell_w={cell_width}'
        )
    if abs(int(target.h) - donor_h) > 1:
        raise RuntimeError(
            f'VISIBLE_HEIGHT_RESCALE_REJECTED ratio={h_ratio:.3f} donor_h={donor_h} target_h={target.h}'
        )
    body = alpha[pad - 1:pad + donor_h + 1, pad - 1:pad + donor_w + 1]
    if body.shape != (donor_h + 2, donor_w + 2):
        raise RuntimeError('DONOR_ALPHA_BODY_GEOMETRY_INVALID')
    if (fit_w, int(target.h)) != (donor_w, donor_h):
        interpolation = cv2.INTER_AREA if fit_w <= donor_w and target.h <= donor_h else cv2.INTER_LANCZOS4
        body_fit = cv2.resize(body, (fit_w + 2, int(target.h) + 2), interpolation=interpolation)
    else:
        body_fit = body
    fitted = np.zeros((int(target.h) + 2 * pad, fit_w + 2 * pad), dtype=np.uint8)
    fitted[pad - 1:pad + int(target.h) + 1, pad - 1:pad + fit_w + 1] = np.clip(body_fit, 0, 255).astype(np.uint8)
    x0 = int(round(target.cx - (pad + fit_w / 2.0)))
    # All output glyphs share the target's original baseline and cap height.
    y0 = int(round(target.baseline - (pad + target.h)))
    return fitted, (x0, y0), {
        'original_donor_width': donor_w,
        'original_donor_height': donor_h,
        'fitted_width': int(fit_w),
        'fitted_height': int(target.h),
        'horizontal_scale': round(w_ratio, 4),
        'vertical_scale': round(h_ratio, 4),
        'interpolation': 'none' if (fit_w, int(target.h)) == (donor_w, donor_h) else 'lanczos_or_area_max_1px_fit',
        'measured_cell_width': int(cell_width),
        'baseline_aligned': True,
    }






def recover_native_donor_alpha_from_source_pixels(source, labels, donor: Glyph, foreground_bgr):
    """Recover donor coverage from its original CC and a local inpainted paper estimate.

    The source component mask is the immutable shape reference. A one-pixel
    antialias halo is recovered from actual surrounding pixels; no dilation is
    ever converted into solid ink.
    """
    height, width = labels.shape[:2]
    pad = 3
    x0 = max(0, int(donor.x) - pad)
    y0 = max(0, int(donor.y) - pad)
    x1 = min(width, int(donor.x + donor.w) + pad)
    y1 = min(height, int(donor.y + donor.h) + pad)
    crop = source[y0:y1, x0:x1]
    label_crop = labels[y0:y1, x0:x1]
    source_core = (label_crop == int(donor.label)).astype(np.uint8)
    if int(source_core.sum()) < 3:
        raise RuntimeError('NATIVE_DONOR_SOURCE_COMPONENT_EMPTY')
    support = cv2.dilate(
        source_core,
        cv2.getStructuringElement(cv2.MORPH_ELLIPSE, (3, 3)),
        iterations=1,
    )
    support[(label_crop > 0) & (label_crop != int(donor.label))] = 0
    background = cv2.inpaint(crop, support * 255, 2.0, cv2.INPAINT_TELEA).astype(np.float32)
    observed = crop.astype(np.float32)
    foreground = np.asarray(foreground_bgr, dtype=np.float32).reshape(1, 1, 3)
    direction = background - foreground
    denominator = np.sum(direction * direction, axis=2)
    numerator = np.sum((background - observed) * direction, axis=2)
    valid = (support > 0) & (denominator > 25.0)
    alpha = np.zeros(crop.shape[:2], dtype=np.float32)
    alpha[valid] = np.clip(numerator[valid] / denominator[valid], 0.0, 1.0)
    alpha_u8 = np.clip(np.rint(alpha * 255.0), 0, 255).astype(np.uint8)
    source_mask = source_core.astype(bool)
    core_at_128 = alpha_u8 >= 128
    intersection = int(np.count_nonzero(source_mask & core_at_128))
    union = int(np.count_nonzero(source_mask | core_at_128))
    iou = intersection / float(max(1, union))
    if iou < 0.88:
        raise RuntimeError(
            f'NATIVE_DONOR_ALPHA_CORE_DOES_NOT_MATCH_SOURCE_COMPONENT iou={iou:.4f}'
        )
    report = {
        'method': 'original_cc_plus_local_telea_background_projection_v5',
        'source_component_bbox_xywh': list(donor.box),
        'source_component_pixels': int(source_core.sum()),
        'alpha_support_pixels': int(np.count_nonzero(alpha_u8 > 5)),
        'alpha_core_iou_with_source_component': round(iou, 5),
        'alpha_core_bbox_xywh': (
            cv2.boundingRect(core_at_128.astype(np.uint8))
        ),
        'source_alpha_sha256': hashlib.sha256(alpha_u8.tobytes()).hexdigest(),
        'alpha_remapping': False,
        'binary_core_forced_opaque': False,
        'background_method': 'Telea radius=2px, original local ROI only',
        'foreground_bgr': [int(v) for v in foreground.reshape(3)],
    }
    return alpha_u8.astype(np.float32) / 255.0, (x0, y0), report


def place_native_alpha_without_resampling(def place_native_alpha_without_resampling(alpha: np.ndarray, target_center_x: float,
                                           row_baseline_y: float, expected_core_height: int,
                                           max_cell_width: int, core_threshold: int = 128):
    """Place a real antialiased glyph alpha map by integer translation only."""
    raw = np.asarray(alpha)
    if raw.ndim != 2 or raw.size == 0:
        raise RuntimeError('NATIVE_ALPHA_TRANSLATION_INPUT_INVALID')
    if np.issubdtype(raw.dtype, np.floating):
        scale = 255.0 if float(np.nanmax(raw)) <= 1.0 else 1.0
        alpha_u8 = np.clip(np.rint(raw * scale), 0, 255).astype(np.uint8)
    else:
        alpha_u8 = np.clip(raw, 0, 255).astype(np.uint8, copy=True)
    core = (alpha_u8 >= int(core_threshold)).astype(np.uint8)
    count, _, component_stats, _ = cv2.connectedComponentsWithStats(core, 8)
    if count != 2:
        raise RuntimeError(f'NATIVE_ALPHA_TRANSLATION_CORE_TOPOLOGY components={max(0,count-1)}')
    cx, cy, cw, ch, area = map(int, component_stats[1])
    if ch != int(expected_core_height):
        raise RuntimeError(f'NATIVE_ALPHA_TRANSLATION_HEIGHT_MISMATCH actual={ch} expected={int(expected_core_height)}')
    if cw > int(max_cell_width):
        raise RuntimeError(f'NATIVE_ALPHA_TRANSLATION_WIDTH_EXCEEDS_CELL actual={cw} cell={int(max_cell_width)}')
    baseline = float(row_baseline_y)
    left = int(round(float(target_center_x) - cw / 2.0))
    top = int(round(baseline)) - ch
    origin = (int(left - cx), int(top - cy))
    center_error = abs((left + cw / 2.0) - float(target_center_x))
    top_error = abs(top - (baseline - ch))
    baseline_error = abs((top + ch) - baseline)
    sha = hashlib.sha256(alpha_u8.tobytes()).hexdigest()
    report = {
        'method': 'native_antialiased_alpha_integer_translation_only_v5',
        'source_alpha_sha256': sha, 'placed_alpha_sha256': sha,
        'alpha_values_preserved': True, 'alpha_resampling_applied': False,
        'shape_scaling_applied': False, 'rotation_applied': False,
        'shear_applied': False, 'sdf_reconstruction_applied': False,
        'interpolation': 'none',
        'core_bbox_in_alpha_xywh': [cx, cy, cw, ch],
        'destination_core_bbox_xywh': [left, top, cw, ch],
        'core_area': area, 'common_cap_height_px': int(expected_core_height),
        'common_top_y': int(top), 'common_baseline_y': float(top + ch),
        'horizontal_center_error_px': round(float(center_error), 6),
        'top_edge_error_px': round(float(top_error), 6),
        'baseline_error_px': round(float(baseline_error), 6),
        'strict_vertical_tolerance_px': 0.01,
        'vertical_alignment_pass': bool(top_error <= 0.01 and baseline_error <= 0.01),
        'core_threshold': int(core_threshold),
    }
    if not report['vertical_alignment_pass']:
        raise RuntimeError('NATIVE_ALPHA_TRANSLATION_BASELINE_MISMATCH ' + json.dumps(report))
    return alpha_u8, origin, report


def select_shape_preserving_native_batch(source, labels, stats, target_glyphs,
                                         targets, inventory, row_reference_glyphs,
                                         stroke_cache=None):
    """Select exact-character document donors sharing one native alpha-core height."""
    if not target_glyphs or len(target_glyphs) != len(targets):
        return None
    target_labels = {int(g.label) for g in target_glyphs}
    row_refs = [g for g in row_reference_glyphs if int(g.label) not in target_labels]
    style_refs = row_refs if len(row_refs) >= 3 else list(target_glyphs)
    row_profiles = [cached_stroke_profile(labels, g, stroke_cache) for g in style_refs]
    row_profiles = [p for p in row_profiles if p]
    if not row_profiles:
        return None
    ref_med = float(np.median([float(p['median']) for p in row_profiles]))
    ref_mean = float(np.median([float(p['mean']) for p in row_profiles]))
    cache = stroke_cache if stroke_cache is not None else {}
    target_baseline = float(np.median([g.baseline for g in target_glyphs]))
    target_height = float(np.median([g.h for g in target_glyphs]))
    cells = {}
    for tg in target_glyphs:
        cell = target_cell_geometry(tg, stats, target_labels)
        gaps = [abs(float(o.cx)-float(tg.cx)) for o in target_glyphs if o.label != tg.label]
        if gaps:
            cell['cell_width'] = min(
                int(cell['cell_width']), int(math.floor(min(gaps)-2.0)),
                max(int(o.w) for o in target_glyphs)+1,
            )
        if int(cell['cell_width']) < 6:
            return None
        cells[int(tg.label)] = cell

    candidates_by_target = []
    for tg, request in zip(target_glyphs, targets):
        replacement = str(request['replacement'])
        candidates = []
        for donor in inventory:
            if donor.char != replacement or int(donor.label) in target_labels:
                continue
            profile = cached_stroke_profile(labels, donor, cache)
            if not profile:
                continue
            med_error = abs(float(profile['median'])-ref_med)
            mean_error = abs(float(profile['mean'])-ref_mean)
            baseline_delta = abs(float(donor.baseline)-float(tg.baseline))
            same_row = baseline_delta <= 2.2 and abs(int(donor.h)-int(tg.h)) <= 2
            near_style = baseline_delta <= 35.0 and abs(int(donor.h)-int(tg.h)) <= 2
            if not same_row and not near_style:
                if med_error > max(0.45, ref_med*0.16) or mean_error > max(0.30, ref_mean*0.12):
                    continue
            donor_colour, donor_colour_report = glyph_core_color_vote(source, labels, donor)
            try:
                donor_alpha, donor_origin, alpha_report = recover_native_donor_alpha_from_source_pixels(
                    source, labels, donor, donor_colour
                )
            except RuntimeError:
                continue
            alpha_u8 = np.clip(np.rint(np.asarray(donor_alpha, np.float32)*255.0),0,255).astype(np.uint8)
            core = (alpha_u8 >= 128).astype(np.uint8)
            count, _, comp_stats, _ = cv2.connectedComponentsWithStats(core, 8)
            if count != 2:
                continue
            cx, cy, cw, ch = map(int, comp_stats[1,:4])
            # Keep the existing one-pixel native-width allowance. The donor
            # remains 1:1; the final protected-neighbour audit still rejects
            # any actual overlap with adjacent glyphs.
            if ch < 1 or cw < 1 or cw > int(cells[int(tg.label)]['cell_width']) + 1:
                continue
            source_mask = component_mask(labels, donor).astype(bool)
            ax, ay = int(donor.x-donor_origin[0]), int(donor.y-donor_origin[1])
            alpha_core_patch = core[ay:ay+donor.h, ax:ax+donor.w].astype(bool)
            if alpha_core_patch.shape != source_mask.shape:
                continue
            intersection = int(np.count_nonzero(alpha_core_patch & source_mask))
            union = int(np.count_nonzero(alpha_core_patch | source_mask))
            core_iou = intersection/float(max(1,union))
            if core_iou < 0.88:
                continue
            score = ((0 if same_row else 1 if near_style else 2)*100.0
                     + med_error*2.0 + mean_error
                     + abs(int(donor.w)-int(tg.w))*0.12 + baseline_delta*0.003)
            candidates.append({
                'donor':donor,'alpha':donor_alpha,'alpha_report':alpha_report,
                'donor_colour_report':donor_colour_report,'core_height':ch,'core_width':cw,
                'core_bbox':[cx,cy,cw,ch],'core_iou':core_iou,
                'median_error':med_error,'mean_error':mean_error,
                'baseline_delta':baseline_delta,'score':score,
            })
        candidates.sort(key=lambda c:(float(c['score']),int(c['donor'].label)))
        if not candidates:
            return None
        candidates_by_target.append(candidates)

    common_heights = set(int(c['core_height']) for c in candidates_by_target[0])
    for candidates in candidates_by_target[1:]:
        common_heights.intersection_update(int(c['core_height']) for c in candidates)
    if not common_heights:
        return None
    reference_heights = [int(g.h) for g in row_refs] or [int(round(target_height))]
    reference_height = float(np.median(reference_heights))
    selected_height = min(
        common_heights,
        key=lambda h:(abs(float(h)-reference_height),abs(float(h)-target_height),int(h)),
    )
    donors, reserved = {}, set(target_labels)
    for tg, candidates in zip(target_glyphs,candidates_by_target):
        chosen = next((c for c in candidates if int(c['core_height'])==selected_height
                       and int(c['donor'].label) not in reserved),None)
        if chosen is None:
            return None
        reserved.add(int(chosen['donor'].label))
        donors[int(tg.label)] = chosen
    baseline_y = float(math.floor(target_baseline+1e-6))
    return {
        'method':'common_native_core_height_shared_row_colour_translation_only_v5',
        'common_cap_height_px':int(selected_height),'baseline_y':baseline_y,
        'top_y':int(round(baseline_y))-int(selected_height),
        'row_reference_glyph_count':len(row_refs),
        'target_height_median_px':round(target_height,4),
        'row_reference_height_median_px':round(reference_height,4),
        'cell_geometry':cells,'donors':donors,
        'strict_requirements':{
            'unique_exact_character_donor_per_target':True,'common_alpha_core_height':True,
            'resizing_allowed':False,'sdf_fallback_inside_preserve_mode':False,
            'alpha_profile_remapping':False,'rotation_or_shear':False,'vertical_translation_only':True,
        },
    }

def centerline_consensus_model(replacement: str, target: Glyph, inventory: list[Glyph], labels,
                               row_ref_glyphs: list[Glyph]):
    """Rebuild simple printed 5/7 glyphs from normalized source skeleton paths.

    Independent same-document instances provide shape; target-row measurements
    provide the pen width. The output is drawn on an 8x canvas and downsampled
    once, producing sub-pixel antialiasing without pasting a rough donor bitmap.
    """
    candidates = [g for g in inventory if g.char == replacement and g.label != target.label
                  and abs(g.h-target.h) <= 2 and 2 <= g.w <= max(20,target.w*2)]
    paths=[]; accepted=[]; rejected=[]
    for g in candidates:
        mask = component_mask(labels,g)>0
        skel = skeletonize(mask)
        pts=[tuple(v) for v in np.argwhere(skel)]
        if len(pts)<8:
            rejected.append({'box':list(g.box),'reason':'SKELETON_TOO_SHORT'}); continue
        adj={}
        for yy,xx in pts:
            ns=[]
            for y2 in range(max(0,yy-1),min(skel.shape[0],yy+2)):
                for x2 in range(max(0,xx-1),min(skel.shape[1],xx+2)):
                    if (y2, x2)!=(yy,xx) and skel[y2,x2]: ns.append((y2,x2))
            adj[(yy,xx)]=ns
        ends=[q for q,ns in adj.items() if len(ns)==1]
        if len(ends)!=2 or any(len(ns)>2 for ns in adj.values()):
            rejected.append({'box':list(g.box),'reason':'SKELETON_NOT_SINGLE_OPEN_STROKE','endpoints':len(ends),
                             'branch_nodes':sum(len(ns)>2 for ns in adj.values())}); continue
        cur=min(ends,key=lambda q:(q[0],q[1])); prev=None; chain=[cur]
        while True:
            nxt=[q for q in adj[cur] if q!=prev]
            if not nxt: break
            q=nxt[0]; chain.append(q); prev,cur=cur,q
            if len(chain)>len(pts)+1: break
        if len(chain)!=len(pts):
            rejected.append({'box':list(g.box),'reason':'SKELETON_PATH_DISCONNECTED'}); continue
        xy=np.asarray([[q[1],q[0]] for q in chain],np.float32)
        seg=np.diff(xy,axis=0); arc=np.r_[0,np.cumsum(np.linalg.norm(seg,axis=1))]
        if arc[-1]<5:
            rejected.append({'box':list(g.box),'reason':'SKELETON_ARC_TOO_SHORT'}); continue
        t=np.linspace(0,float(arc[-1]),64)
        path=np.column_stack([np.interp(t,arc,xy[:,k]) for k in range(2)])
        lo=path.min(axis=0); hi=path.max(axis=0)
        if hi[0]-lo[0]<2 or hi[1]-lo[1]<5:
            rejected.append({'box':list(g.box),'reason':'SKELETON_EXTENT_INVALID'}); continue
        # A consistent inset prevents one sample's antialias fringe from
        # changing the output width or baseline.
        margin=0.72
        path[:,0]=(path[:,0]-lo[0])/(hi[0]-lo[0])*(max(2,target.w-1-2*margin))+margin
        path[:,1]=(path[:,1]-lo[1])/(hi[1]-lo[1])*(max(2,target.h-1-2*margin))+margin
        paths.append(path); accepted.append(g)
    if replacement=='5':
        min_samples=2; min_consensus=0.80
    else:
        min_samples=3; min_consensus=0.68
    if len(paths)<min_samples:
        raise RuntimeError(f'CENTERLINE_INDEPENDENT_SAMPLES_INSUFFICIENT char={replacement} accepted={len(paths)} required={min_samples} rejected={rejected}')
    # Compare the aligned centerline trajectories directly. Thin-mask IoU is
    # overly sensitive to a one-pixel raster phase shift, so the quality gate is
    # based on pointwise geometric distance after equal-arc-length normalization.
    pair_means=[]; pair_p90=[]
    for i in range(len(paths)):
        for j in range(i+1,len(paths)):
            dist=np.linalg.norm(paths[i]-paths[j],axis=1)
            pair_means.append(float(np.mean(dist)))
            pair_p90.append(float(np.percentile(dist,90)))
    path_mean_error=float(np.median(pair_means)) if pair_means else 0.0
    path_p90_error=float(np.median(pair_p90)) if pair_p90 else 0.0
    if path_mean_error>0.80 or path_p90_error>1.30:
        raise RuntimeError(f'CENTERLINE_SHAPE_CONSENSUS_TOO_LOW char={replacement} mean_path_error={path_mean_error:.4f} p90_path_error={path_p90_error:.4f}')
    consensus=1.0/(1.0+path_mean_error)
    mean_path = np.mean(paths, axis=0).astype(np.float32)
    radius = 3
    offsets = np.arange(-radius, radius + 1, dtype=np.float32)
    weights = np.exp(-(offsets * offsets) / (2.0 * 0.65 * 0.65))
    weights /= weights.sum()
    centerline = np.column_stack([
        np.convolve(np.pad(mean_path[:, axis], (radius, radius), mode='edge'), weights, mode='valid')
        for axis in range(2)
    ]).astype(np.float32)
    profiles=[stroke_profile(component_mask(labels,g)) for g in row_ref_glyphs]
    profiles=[v for v in profiles if v]
    if not profiles: raise RuntimeError('CENTERLINE_ROW_STROKE_REFERENCE_MISSING')
    ref={k:float(np.median([v[k] for v in profiles])) for k in ('median','mean','p90')}
    scale=8; best=None
    for width in np.arange(1.70,2.81,0.025):
        canvas=np.zeros((target.h*scale,target.w*scale),np.uint8)
        pp=np.rint(centerline*scale).astype(np.int32)
        thick=max(1,int(round(float(width)*scale)))
        cv2.polylines(canvas,[pp.reshape(-1,1,2)],False,255,thickness=thick,lineType=cv2.LINE_AA)
        radius=max(1,int(round(thick/2.0)))
        cv2.circle(canvas,tuple(map(int,pp[0])),radius,255,-1,lineType=cv2.LINE_AA)
        cv2.circle(canvas,tuple(map(int,pp[-1])),radius,255,-1,lineType=cv2.LINE_AA)
        alpha=cv2.resize(canvas,(target.w,target.h),interpolation=cv2.INTER_AREA)
        prof=stroke_profile(alpha>=128)
        if not prof: continue
        loss=(abs(prof['median']-ref['median']) + 0.65*abs(prof['mean']-ref['mean'])
              + 0.35*abs(prof['p90']-ref['p90']))
        if best is None or loss<best[0]: best=(loss,float(width),alpha,prof)
    if best is None: raise RuntimeError(f'CENTERLINE_RENDER_FAILED char={replacement}')
    loss,width,alpha,prof=best
    tolerance={'median':0.35,'mean':0.35,'p90':0.50}
    errors={k:abs(float(prof[k])-ref[k]) for k in tolerance}
    if any(errors[k]>tolerance[k] for k in tolerance):
        raise RuntimeError(f'CENTERLINE_STROKE_DISTRIBUTION_MISMATCH char={replacement} ref={ref} out={prof} errors={errors} tolerance={tolerance}')
    report={
        'method':'same_document_normalized_centerline_consensus_8x',
        'replacement':replacement,'available_samples':len(paths),'sample_boxes':[list(g.box) for g in accepted],
        'rejected_samples':rejected,'shape_consensus_inverse_mean_path_error':round(consensus,4),
        'mean_path_error_px':round(path_mean_error,4),'p90_path_error_px':round(path_p90_error,4),
        'reference_stroke_distribution':{k:round(v,4) for k,v in ref.items()},
        'output_stroke_distribution':{k:round(float(prof[k]),4) for k in ref},
        'pen_width_px':round(width,3),'supersampling_scale':scale,
        'strict_tolerance':tolerance,'absolute_errors':{k:round(v,4) for k,v in errors.items()},
    }
    return alpha, report


def choose_document_pixel_donor(replacement: str, target: Glyph, inventory: list[Glyph], labels,
                                row_ref_glyphs: list[Glyph], excluded_labels: set[int], stroke_cache=None):
    """Choose a real same-document antialiased glyph before synthesizing an SDF.

    This is deliberately conservative: exact source glyph pixels retain the
    receipt's photographic blur and edge profile, unlike a low-resolution SDF
    raster that can introduce visibly stair-stepped edges.
    """
    cache = stroke_cache if stroke_cache is not None else {}
    refs = [cached_stroke_profile(labels, g, cache) for g in row_ref_glyphs]
    refs = [x for x in refs if x]
    if not refs:
        return None, None
    ref_med = float(np.median([x['median'] for x in refs]))
    ref_mean = float(np.median([x['mean'] for x in refs]))
    candidates = []
    for g in inventory:
        if g.char != replacement or g.label in excluded_labels:
            continue
        max_width_delta = max(2, int(round(target.h * 0.40)))
        if abs(g.h - target.h) > 2 or abs(g.w - target.w) > max_width_delta:
            continue
        profile = cached_stroke_profile(labels, g, cache)
        if not profile:
            continue
        med_err = abs(float(profile['median']) - ref_med)
        mean_err = abs(float(profile['mean']) - ref_mean)
        baseline_delta = abs(g.baseline-target.baseline)
        same_row = (baseline_delta <= 1.0 and abs(g.h-target.h) <= 1.0)
        # In a monospaced receipt, the immediately adjacent printed row often
        # contains the only native 5/7. A one-pixel size match and <= one row
        # pitch are accepted as a real glyph donor, with baseline normalized.
        near_same_style_row = (baseline_delta <= 35.0 and abs(g.h-target.h) <= 1.0
                               and abs(g.w-target.w) <= 1.0)
        exact_geometry_native = (g.h == target.h and g.w == target.w)
        if not same_row and not near_same_style_row and not exact_geometry_native:
            if med_err > max(0.45, ref_med * 0.16):
                continue
            if mean_err > max(0.30, ref_mean * 0.12):
                continue
        score = (
            1.8 * abs(g.h-target.h) + 0.9 * abs(g.w-target.w)
            + 1.2 * med_err + 0.9 * mean_err
            + 0.0030 * baseline_delta
        )
        priority = 0 if same_row else (1 if near_same_style_row else (2 if exact_geometry_native else 3))
        candidates.append((priority, score, g, profile, med_err, mean_err, same_row, near_same_style_row, baseline_delta))
    if not candidates:
        return None, {'reason':'NO_STYLE_COMPATIBLE_DOCUMENT_PIXEL_DONOR',
                      'replacement':replacement,'target_box':list(target.box),
                      'row_reference':{'median':ref_med,'mean':ref_mean}}
    candidates.sort(key=lambda x:(x[0],x[1],x[2].label))
    _, _, donor, profile, med_err, mean_err, same_row, near_same_style_row, baseline_delta = candidates[0]
    return donor, {
        'method':'same_document_native_antialiased_pixel_donor',
        'donor_box':list(donor.box),
        'donor_stroke':profile,
        'row_reference':{'median':round(ref_med,4),'mean':round(ref_mean,4)},
        'median_error':round(med_err,4),'mean_error':round(mean_err,4),
        'candidate_count':len(candidates),
        'same_visual_row_donor':bool(same_row),
        'near_same_style_row_donor':bool(near_same_style_row),
        'exact_geometry_native_donor':bool(donor.w == target.w and donor.h == target.h),
        'baseline_delta_px':round(float(baseline_delta),2),
        'no_glyph_style_resynthesis':True,
    }

def character_class_sample_evidence(replacement: str, target_glyphs: list[Glyph],
                                      inventory: list[Glyph]) -> dict:
    """Count whole-image same-class peers, not repeated instances of the target digit.

    Only glyphs near the target row's native cap height count as style evidence.
    Their vertical position and exact character are irrelevant: a page full of
    different digits can support pixel-copy mode, while a sparse log should
    switch to font-library synthesis. The actual copy donor must still be the
    exact requested character and must pass its own strict donor checks.
    """
    if replacement.isdigit():
        character_class = 'digit'
        min_samples, min_types = 6, 3
    elif replacement.isascii() and replacement.isalpha():
        character_class = 'letter'
        min_samples, min_types = 12, 6
    else:
        character_class = 'unsupported'
        min_samples, min_types = 10**9, 10**9
    reference_height = float(np.median([g.h for g in target_glyphs]))
    height_tolerance = max(2, int(round(reference_height * 0.12)))
    if character_class == 'digit':
        peers = [g for g in inventory if g.char.isdigit()
                 and abs(float(g.h) - reference_height) <= height_tolerance]
    elif character_class == 'letter':
        peers = [g for g in inventory if g.char.isascii() and g.char.isalpha()
                 and abs(float(g.h) - reference_height) <= height_tolerance]
    else:
        peers = []
    peers_by_label = {int(g.label): g for g in peers}
    peer_chars = {g.char for g in peers_by_label.values()}
    count = len(peers_by_label)
    types = len(peer_chars)
    sufficient = count >= min_samples and types >= min_types
    return {
        'character_class': character_class,
        'whole_image_same_class_sample_count': count,
        'whole_image_same_class_distinct_characters': sorted(peer_chars),
        'whole_image_same_class_type_count': types,
        'target_reference_height_px': round(reference_height, 3),
        'height_tolerance_px': height_tolerance,
        'minimum_samples': min_samples,
        'minimum_distinct_types': min_types,
        'class_evidence_sufficient_for_native_copy': bool(sufficient),
        'evidence_scope': 'WHOLE_IMAGE_CLASS_AND_HEIGHT; NO_ROW_OR_X_POSITION_FILTER',
    }


def signed_distance(mask):
    solid = (mask > 0).astype(np.uint8)
    inside = cv2.distanceTransform(solid, cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
    outside = cv2.distanceTransform(1-solid, cv2.DIST_L2, cv2.DIST_MASK_PRECISE)
    return inside - outside


def make_sdf_model(replacement: str, target_glyph: Glyph, inventory: list[Glyph], labels, row_ref_glyphs=None, max_width: int | None = None):
    candidates = [g for g in inventory if g.char == replacement and g.label != target_glyph.label]
    ht = target_glyph.h
    tol = max(1, int(round(ht * 0.10)))
    candidates = [g for g in candidates if abs(g.h - ht) <= tol and 2 <= g.w <= max(24, target_glyph.w*2)]
    # Target-row references include the untouched selected source glyphs too;
    # their shape-independent shaft measurements describe this line's actual ink.
    style_refs = list(row_ref_glyphs or [])
    style_profiles = [stroke_profile(component_mask(labels, g)) for g in style_refs]
    style_profiles = [r for r in style_profiles if r]
    if not style_profiles:
        raise RuntimeError('SDF_ROW_STYLE_REFERENCE_MISSING')
    target_median = float(np.median([r['median'] for r in style_profiles]))
    target_mean = float(np.median([r['mean'] for r in style_profiles]))
    # Avoid samples from headings/enlarged totals when a genuinely style-matched
    # source glyph exists. If the document only has two non-matching examples,
    # retain them as shape evidence and explicitly normalize their SDF thickness.
    if len(candidates) < 2:
        raise RuntimeError(f'SDF_STYLE_SAMPLES_INSUFFICIENT char={replacement} count={len(candidates)} target_h={ht}')
    native_consensus_width = max(2, int(round(np.median([g.w for g in candidates]))))
    tw = native_consensus_width
    if max_width is not None and tw > int(max_width):
        compression = float(max_width) / float(tw)
        if compression < 0.90:
            raise RuntimeError(
                f'SDF_GLYPH_WIDTH_EXCEEDS_TARGET_CELL character={replacement!r} '
                f'native_width={tw} cell_width={int(max_width)} compression={compression:.4f}'
            )
        tw = int(max_width)
    # Keep geometry grounded in measured row height and document sample widths.
    th = ht
    normalized = []
    source_stats = []
    for g in candidates:
        mask = component_mask(labels, g)
        stroke = stroke_profile(mask)
        if stroke is None:
            continue
        sdf = signed_distance(mask)
        # Convert each document sample to the actual row's measured ink weight
        # before consensus. This preserves glyph topology while removing
        # type-weight differences between sections of the same photographed page.
        median_scale = target_median / max(float(stroke['median']), 0.1)
        mean_scale = target_mean / max(float(stroke['mean']), 0.1)
        thickness_scale = float(np.clip(0.70 * median_scale + 0.30 * mean_scale, 0.60, 1.40))
        sdf_norm = cv2.resize(sdf, (tw*4, th*4), interpolation=cv2.INTER_CUBIC)
        sdf_norm = sdf_norm * thickness_scale
        normalized.append(sdf_norm)
        source_stats.append({
            'box':[g.x,g.y,g.w,g.h], 'stroke':stroke,
            'row_thickness_scale':round(thickness_scale,4),
            'row_style_reference':{'median':round(target_median,4),'mean':round(target_mean,4)},
        })
    if len(normalized) < 2:
        raise RuntimeError(f'SDF_VALID_SAMPLES_INSUFFICIENT char={replacement}')
    bin_masks = [m >= 0 for m in normalized]
    scores = []
    for i in range(len(bin_masks)):
        sims=[]
        for j in range(len(bin_masks)):
            if i == j: continue
            a,b=bin_masks[i],bin_masks[j]
            sims.append(float(np.count_nonzero(a&b)/max(1,np.count_nonzero(a|b))))
        scores.append(float(np.median(sims)) if sims else 1.0)
    best = np.argsort(-np.asarray(scores), kind='stable')[:min(4,len(normalized))]
    quality = float(np.median([scores[int(i)] for i in best]))
    if quality < 0.68:
        raise RuntimeError(f'SDF_SHAPE_CONSENSUS_TOO_LOW char={replacement} iou={quality:.4f}')
    model = np.median(np.stack([normalized[int(i)] for i in best]), axis=0).astype(np.float32)
    # Retain the 4x field through final rasterization. The old implementation
    # downsampled here and then resized again in render_sdf, creating visible
    # stair-stepping on small 10-11 px receipt glyphs.
    return model, (tw,th), {
        'method':'same_document_multi_sample_signed_distance_consensus',
        'replacement':replacement,
        'available_samples':len(normalized),
        'selected_samples':[source_stats[int(i)] for i in best],
        'shape_consensus_median_iou':round(quality,4),
        'target_row_stroke_median':round(target_median,4),
        'target_row_stroke_mean':round(target_mean,4),
        'render_size_wh':[tw,th],
        'native_consensus_width': int(native_consensus_width),
        'target_cell_width_cap': int(max_width) if max_width is not None else None,
        'horizontal_fit_ratio': round(float(tw) / float(native_consensus_width), 4),
    }


def render_sdf(model, target_w, target_h, row_ref_glyphs, labels, stroke_cache=None):
    # Models are retained at 4x source resolution. Only one area downsample is
    # performed, so diagonal strokes receive real sub-pixel coverage instead of
    # being rasterized twice at the final 10-11 px glyph size.
    scale = 8
    sdf_hi = cv2.resize(model, (target_w * scale, target_h * scale), interpolation=cv2.INTER_CUBIC)
    cache = stroke_cache if stroke_cache is not None else {}
    ref = [cached_stroke_profile(labels, g, cache) for g in row_ref_glyphs]
    ref = [r for r in ref if r]
    if not ref:
        raise RuntimeError('ROW_STROKE_REFERENCE_MISSING')
    target_med = float(np.median([r['median'] for r in ref]))
    target_mean = float(np.median([r['mean'] for r in ref]))
    best = None
    for offset in np.arange(-1.50, 1.101, 0.0125):
        alpha_hi = np.clip(0.5 + sdf_hi - float(offset), 0.0, 1.0)
        alpha = cv2.resize(alpha_hi, (target_w, target_h), interpolation=cv2.INTER_AREA)
        solid = (alpha >= 0.5).astype(np.uint8)
        prof = stroke_profile(solid)
        if not prof:
            continue
        loss = abs(prof['median']-target_med) + 0.65*abs(prof['mean']-target_mean)
        if best is None or loss < best[0]:
            best = (loss, offset, alpha, prof)
    if best is None:
        raise RuntimeError('SDF_STROKE_CALIBRATION_NO_RENDER')
    loss, offset, alpha, prof = best
    med_tol = max(0.35, target_med*0.12)
    mean_tol = max(0.35, target_mean*0.12)
    if abs(prof['median']-target_med) > med_tol or abs(prof['mean']-target_mean) > mean_tol:
        raise RuntimeError(
            f'SDF_STROKE_STYLE_MISMATCH median={prof["median"]:.3f}/{target_med:.3f} '
            f'mean={prof["mean"]:.3f}/{target_mean:.3f} strict_tolerance=({med_tol:.3f},{mean_tol:.3f})'
        )
    return (np.clip(alpha*255,0,255).astype(np.uint8)), {
        'supersampling_scale': scale,
        'row_reference_median':round(target_med,4),
        'row_reference_mean':round(target_mean,4),
        'output_stroke':{k:round(float(v),4) if isinstance(v,(int,float)) else v for k,v in prof.items()},
        'offset':round(float(offset),4),
        'loss':round(float(loss),5),
        'strict_tolerance':{'median':round(med_tol,4),'mean':round(mean_tol,4)},
    }


def single_document_shape_donor_is_reliable(report: dict | None) -> tuple[bool, dict]:
    """Reject a one-sample shape donor when its stroke profile has no stable shaft."""
    report = report or {}
    stroke = report.get('donor_stroke') or {}
    if stroke.get('measurement') != 'skeleton_all_centerline_fallback':
        return True, {'reason': 'STABLE_INTERIOR_SKELETON_PROFILE'}
    row = report.get('target_row_stroke_reference') or {}
    try:
        donor_median = float(stroke['median'])
        donor_mean = float(stroke['mean'])
        row_median = float(row['median'])
        row_mean = float(row['mean'])
    except (KeyError, TypeError, ValueError):
        return False, {'reason': 'UNSTABLE_DONOR_PROFILE_AND_MISSING_ROW_REFERENCE'}
    median_tolerance = max(0.35, row_median * 0.12)
    mean_tolerance = max(0.35, row_mean * 0.12)
    errors = {
        'median': abs(donor_median - row_median),
        'mean': abs(donor_mean - row_mean),
    }
    tolerances = {'median': median_tolerance, 'mean': mean_tolerance}
    reliable = all(errors[key] <= tolerances[key] for key in errors)
    return reliable, {
        'reason': 'FALLBACK_SKELETON_PROFILE_WITHIN_ROW_TOLERANCE' if reliable
                  else 'FALLBACK_SKELETON_PROFILE_MISMATCH',
        'donor_stroke': {'median': donor_median, 'mean': donor_mean},
        'target_row_stroke': {'median': row_median, 'mean': row_mean},
        'absolute_errors': errors,
        'strict_tolerances': tolerances,
    }


def single_native_glyph_sdf(donor: Glyph, target: Glyph, inventory, labels, target_width: int | None = None):
    """Build a high-resolution SDF from one real document glyph, preserving its topology."""
    mask = component_mask(labels, donor)
    sdf = signed_distance(mask)
    output_width = int(target_width if target_width is not None else target.w)
    if output_width < 2 or output_width > max(target.w + 6, 2 * target.w):
        raise RuntimeError(f'SINGLE_DOCUMENT_GLYPH_TARGET_WIDTH_UNSAFE width={output_width} target={target.box}')
    model = cv2.resize(sdf, (output_width * 4, target.h * 4), interpolation=cv2.INTER_CUBIC)
    return model, {
        'method': 'single_native_document_glyph_sdf_4x',
        'donor_box': list(donor.box),
        'target_box': list(target.box),
        'render_size_wh': [output_width, int(target.h)],
        'donor_native_aspect_ratio': round(float(donor.w) / max(float(donor.h), 1.0), 4),
        'sample_count': 1,
        'shape_source_is_actual_document_glyph': True,
        'supersampling': 4,
        'no_generic_font': True,
    }


def choose_single_document_shape_donor(replacement: str, target: Glyph, inventory: list[Glyph],
                                       labels, row_ref_glyphs: list[Glyph], excluded_labels: set[int],
                                       cell_width: int, stroke_cache=None):
    """Choose one real document glyph as a topology source even if its weight differs.

    This is deliberately separate from native-pixel donor selection: a sample that
    is too heavy/light to copy as pixels can still supply character topology. Its
    stroke weight, colour and antialias profile are reconstructed from the target row.
    """
    cache = stroke_cache if stroke_cache is not None else {}
    # The row reference distribution is measured only for this target row.
    row_profiles = [cached_stroke_profile(labels, glyph, cache) for glyph in row_ref_glyphs]
    row_profiles = [profile for profile in row_profiles if profile is not None]
    target_h = int(target.h)
    candidates = []
    for glyph in inventory:
        if glyph.char != replacement or glyph.label in excluded_labels:
            continue
        if glyph.h < 6 or glyph.w < 3:
            continue
        height_delta = abs(int(glyph.h) - target_h)
        height_tolerance = max(3, int(round(target_h * 0.18)))
        if height_delta > height_tolerance:
            continue
        source_ratio = float(glyph.w) / max(float(glyph.h), 1.0)
        expected_width = max(2, int(round(target_h * source_ratio)))
        if expected_width > int(cell_width) + 1:
            continue
        compression = expected_width / max(float(glyph.w), 1.0)
        if compression < 0.78 or compression > 1.22:
            continue
        profile = cached_stroke_profile(labels, glyph, cache)
        if profile is None:
            continue
        if row_profiles:
            row_med = float(np.median([float(v['median']) for v in row_profiles]))
            row_mean = float(np.median([float(v['mean']) for v in row_profiles]))
        else:
            row_med, row_mean = 0.0, 0.0
        med_err = abs(float(profile['median']) - row_med) if row_med else 0.0
        mean_err = abs(float(profile['mean']) - row_mean) if row_mean else 0.0
        baseline_delta = abs(float(glyph.baseline) - float(target.baseline))
        # Shape evidence must be from the target visual row or a genuinely
        # adjacent row of the same scale. Never borrow the status-bar clock
        # merely because its character, height and aspect ratio happen to fit.
        max_shape_source_baseline_delta = max(4.0, min(35.0, target_h * 1.30))
        if baseline_delta > max_shape_source_baseline_delta:
            continue
        # Shape evidence is preferred by size/aspect and proximity; unlike a pixel
        # donor, stroke mismatch is not a rejection because render_sdf recalibrates it.
        score = (height_delta * 2.0 + abs(expected_width - int(cell_width)) * 0.35
                 + abs(source_ratio - float(target.w) / max(float(target.h), 1.0)) * 12.0
                 + med_err * 0.65 + mean_err * 0.35
                 + baseline_delta * 0.0005)
        candidates.append((score, glyph, profile, expected_width, row_med, row_mean, med_err, mean_err))
    if not candidates:
        return None, {'reason': 'NO_DOCUMENT_SHAPE_SAMPLE_WITHIN_SAFE_GEOMETRY',
                      'replacement': replacement, 'target_box': list(target.box),
                      'candidate_count': 0}
    candidates.sort(key=lambda item: (item[0], item[1].label))
    score, glyph, profile, expected_width, row_med, row_mean, med_err, mean_err = candidates[0]
    return glyph, {
        'method': 'single_document_glyph_as_shape_source_row_style_reconstructed',
        'donor_box': list(glyph.box),
        'target_box': list(target.box),
        'donor_stroke': profile,
        'target_row_stroke_reference': {'median': round(row_med, 4), 'mean': round(row_mean, 4)},
        'donor_stroke_mismatch_is_reconstructed': True,
        'donor_median_error_px': round(med_err, 4),
        'donor_mean_error_px': round(mean_err, 4),
        'render_width_from_source_aspect_ratio': int(expected_width),
        'candidate_count': len(candidates),
        'score': round(float(score), 4),
        'baseline_delta_px': round(float(abs(glyph.baseline - target.baseline)), 2),
    }


def clip_overlay_alpha_to_protected_glyphs(
    alpha: np.ndarray,
    origin: tuple[int, int],
    protected_raw_mask: np.ndarray,
    visible_threshold: int = 8,
    core_threshold: int = 128,
):
    """Clip only antialias fringe that touches untouched glyph pixels.

    A real replacement stroke entering a protected glyph is still a hard error;
    only low-alpha edge coverage can be removed safely. This preserves every
    source pixel belonging to non-target characters without silently cutting
    the replacement's solid geometry.
    """
    source_alpha = np.asarray(alpha, dtype=np.uint8)
    protected = np.asarray(protected_raw_mask, dtype=bool)
    if protected.ndim != 2 or source_alpha.ndim != 2:
        raise RuntimeError("PROTECTED_GLYPH_CLIP_MASK_DIMENSION_INVALID")
    x0, y0 = map(int, origin)
    h, w = source_alpha.shape
    image_h, image_w = protected.shape
    x1, y1 = max(0, x0), max(0, y0)
    x2, y2 = min(image_w, x0 + w), min(image_h, y0 + h)
    if x2 <= x1 or y2 <= y1:
        return source_alpha.copy(), {
            "visible_overlap_pixels": 0,
            "core_overlap_pixels": 0,
            "clipped_fringe_pixels": 0,
            "status": "NO_IMAGE_INTERSECTION",
        }
    alpha_out = source_alpha.copy()
    alpha_roi = alpha_out[y1-y0:y2-y0, x1-x0:x2-x0]
    protected_roi = protected[y1:y2, x1:x2]
    visible_overlap = (alpha_roi > int(visible_threshold)) & protected_roi
    core_overlap = (alpha_roi >= int(core_threshold)) & protected_roi
    visible_count = int(np.count_nonzero(visible_overlap))
    core_count = int(np.count_nonzero(core_overlap))
    report = {
        "visible_overlap_pixels": visible_count,
        "core_overlap_pixels": core_count,
        "clipped_fringe_pixels": visible_count - core_count,
        "max_overlap_alpha": int(alpha_roi[visible_overlap].max()) if visible_count else 0,
        "visible_alpha_threshold": int(visible_threshold),
        "solid_core_threshold": int(core_threshold),
    }
    if core_count:
        report["status"] = "REJECTED_SOLID_GLYPH_COLLISION"
        raise RuntimeError(
            "TARGET_OVERLAY_SOLID_CORE_COLLIDES_WITH_PROTECTED_GLYPH "
            + json.dumps(report, ensure_ascii=False)
        )
    # Exact source glyph pixels are never changed by a neighboring overlay.
    alpha_roi[visible_overlap] = 0
    report["status"] = "CLIPPED_ANTIALIAS_FRINGE" if visible_count else "NO_COLLISION"
    return alpha_out, report


def composite_overlay_pixels(background: np.ndarray, alpha: np.ndarray, fg_bgr):
    """Apply the same rounded alpha composite used by the renderer."""
    base = np.asarray(background, dtype=np.float32)
    coverage = np.asarray(alpha, dtype=np.uint8).astype(np.float32) / 255.0
    if base.ndim != 3 or base.shape[:2] != coverage.shape or base.shape[2] != 3:
        raise RuntimeError("OVERLAY_COMPOSITE_DIMENSION_MISMATCH")
    coverage = coverage.copy()
    coverage[coverage <= 0.03] = 0.0
    foreground = np.asarray(fg_bgr, dtype=np.float32).reshape(1, 1, 3)
    return np.clip(
        np.rint(base * (1.0 - coverage[:, :, None]) + foreground * coverage[:, :, None]),
        0, 255,
    ).astype(np.uint8)


def audit_overlay_composite(
    background: np.ndarray,
    actual_output: np.ndarray,
    alpha: np.ndarray,
    fg_bgr,
    core_threshold: int = 250,
    max_channel_error: int = 1,
):
    """Validate actual pixels against the physically correct alpha composite.

    Comparing antialiased pixels directly with the opaque foreground color is
    incorrect: even alpha=250/255 retains a small amount of the local background.
    This audit instead checks the exact expected blend and separately reports the
    source foreground color. No color tolerance is widened.
    """
    expected = composite_overlay_pixels(background, alpha, fg_bgr)
    actual = np.asarray(actual_output, dtype=np.uint8)
    if actual.shape != expected.shape:
        raise RuntimeError("OVERLAY_COMPOSITE_AUDIT_DIMENSION_MISMATCH")
    alpha_array = np.asarray(alpha, dtype=np.uint8)
    active = alpha_array >= 8
    if not np.any(active):
        raise RuntimeError("OVERLAY_COMPOSITE_AUDIT_EMPTY")
    delta = np.abs(actual.astype(np.int16) - expected.astype(np.int16))
    max_error = int(delta[active].max())
    foreground = np.asarray(fg_bgr, dtype=np.float32)
    core = alpha_array >= int(core_threshold)
    core_count = int(np.count_nonzero(core))
    report = {
        "expected_foreground_bgr": foreground.tolist(),
        "actual_core_median_bgr": (
            np.median(actual[core].astype(np.float32), axis=0).round(2).tolist()
            if core_count else None
        ),
        "expected_composited_core_median_bgr": (
            np.median(expected[core].astype(np.float32), axis=0).round(2).tolist()
            if core_count else None
        ),
        "core_pixels": core_count,
        "composite_max_channel_error": max_error,
        "composite_max_channel_tolerance": int(max_channel_error),
        "composite_audit": "PASS" if max_error <= int(max_channel_error) else "FAIL",
        "method": "per_pixel_expected_alpha_composite_against_pre_overlay_background",
    }
    if max_error > int(max_channel_error):
        raise RuntimeError("FINAL_TARGET_COMPOSITE_MISMATCH " + json.dumps(report, ensure_ascii=False))
    return report


def draw_overlay(output, alpha, origin, fg_bgr, claimed_mask):
    x0,y0=origin
    h,w=alpha.shape
    x1,y1=max(0,x0),max(0,y0)
    x2,y2=min(output.shape[1],x0+w),min(output.shape[0],y0+h)
    a=alpha[y1-y0:y2-y0,x1-x0:x2-x0].astype(np.float32)/255.0
    # The exact compositing support and audit mask share the same threshold.
    # Faint alpha tails are clipped, not silently counted as allowed changes.
    a[a <= 0.03] = 0.0
    base=output[y1:y2,x1:x2].copy()
    composite=composite_overlay_pixels(base, alpha[y1-y0:y2-y0,x1-x0:x2-x0], fg_bgr)
    output[y1:y2,x1:x2]=composite
    claimed_mask[y1:y2,x1:x2] |= (a>0.03).astype(np.uint8)*255
    return {
        "bounds_xyxy": [int(x1), int(y1), int(x2), int(y2)],
        "background": base,
        "composited_pixels": composite.copy(),
    }


def strict_batch_ocr(output, plans):
    """Read the complete edited row once, then bind OCR boxes to exact target cells.

    A single-character crop can be too little context for photographed thermal
    print. Reading the row together keeps the character recognition contextual,
    while positional binding still requires one exact digit per requested target.
    """
    if pytesseract is None or Image is None:
        raise RuntimeError('STRICT_OCR_REQUIRES_ANDROID_PADDLEOCR_READBACK')
    glyphs = [p['glyph'] for p in plans]
    # For a single selected glyph, read the surrounding numeric field rather
    # than a tight crop: clipping the preceding comma or following digit can
    # make Tesseract merge two adjacent zeroes into one wide box.  The target
    # is still bound by its exact x/y center and strict box-width limit below.
    if len(glyphs) == 1:
        context = max(64, int(round(max(g.h for g in glyphs) * 2.8)))
    else:
        context = max(14, int(round(max(g.h for g in glyphs) * 0.65)))
    x0 = max(0, min(g.x for g in glyphs) - context)
    x1 = min(output.shape[1], max(g.x + g.w for g in glyphs) + context)
    y0 = max(0, min(g.y for g in glyphs) - 4)
    y1 = min(output.shape[0], max(g.y + g.h for g in glyphs) + 4)
    roi = output[y0:y1, x0:x1]
    gray = cv2.cvtColor(roi, cv2.COLOR_BGR2GRAY)
    scale = 3 if max(gray.shape) < 900 else 2
    up = cv2.resize(gray, None, fx=scale, fy=scale, interpolation=cv2.INTER_CUBIC)
    pil = Image.fromarray(up)
    raw = pytesseract.image_to_boxes(
        pil,
        config='--oem 1 --psm 7 -c tessedit_char_whitelist=0123456789.,',
        lang='eng',
    )
    h_up = up.shape[0]
    found = []
    for line in raw.splitlines():
        parts = line.split()
        if len(parts) < 5 or len(parts[0]) != 1 or not parts[0].isdigit():
            continue
        try:
            bx1, by1, bx2, by2 = map(int, parts[1:5])
        except ValueError:
            continue
        cx = x0 + ((bx1 + bx2) / 2.0) / scale
        cy = y0 + (h_up - (by1 + by2) / 2.0) / scale
        found.append({'char': parts[0], 'cx': cx, 'cy': cy, 'bbox': [
            round(x0 + bx1/scale,2), round(y0 + (h_up-by2)/scale,2),
            round((bx2-bx1)/scale,2), round((by2-by1)/scale,2),
        ]})
    found.sort(key=lambda v: (v['cx'], v['cy']))
    remaining = list(found)
    results = []
    for plan in plans:
        g = plan['glyph']
        expected = str(plan['replacement'])
        wanted_x = g.x + g.w / 2.0
        if not remaining:
            results.append({'expected': expected, 'actual': '', 'pass': False, 'reason': 'NO_OCR_BOX_IN_ROW'})
            continue
        nearest = min(range(len(remaining)), key=lambda i: (abs(remaining[i]['cx']-wanted_x), abs(remaining[i]['cy']-(g.y+g.h/2))))
        candidate = remaining[nearest]
        max_dx = max(6.0, g.w * 0.80)
        max_dy = max(5.0, g.h * 0.30)
        if abs(candidate['cx']-wanted_x) > max_dx or abs(candidate['cy']-(g.y+g.h/2)) > max_dy:
            results.append({'expected': expected, 'actual': '', 'pass': False, 'reason': 'NO_POSITIONAL_OCR_MATCH', 'ocr_candidates': found})
            continue
        remaining.pop(nearest)
        max_box_width = float(plan.get('max_ocr_bbox_width', max(18.0, g.w + 5.0)))
        if candidate['bbox'][2] > max_box_width:
            results.append({'expected': expected, 'actual': candidate['char'], 'pass': False,
                            'reason': 'OCR_GLYPH_BOX_MERGED_WITH_NEIGHBOR',
                            'ocr_bbox': candidate['bbox'], 'max_allowed_width': max_box_width})
            continue
        results.append({'expected': expected, 'actual': candidate['char'], 'pass': candidate['char']==expected,
                        'ocr_bbox': candidate['bbox'], 'max_allowed_width': max_box_width})
    return results, {'method':'single_row_tesseract_character_boxes_psm7_digit_and_separator_whitelist', 'roi_xywh':[x0,y0,x1-x0,y1-y0], 'scale':scale, 'recognized_digits':found}


def _font_library_target_aspect_ratio(font_library_bytes: bytes, replacement: str, font_report: dict):
    """Recover the fitted typeface's native target-glyph width/height ratio."""
    import io
    import receipt7_font_library_runtime as font_runtime
    library = np.load(io.BytesIO(bytes(font_library_bytes)), allow_pickle=False)
    charset = [str(v) for v in library['charset']]
    char_index = {char: index for index, char in enumerate(charset)}
    if replacement not in char_index:
        raise RuntimeError(f'FONT_LIBRARY_TARGET_GLYPH_MISSING character={replacement!r}')
    packed, offsets, shapes = library['data'], library['offsets'], library['shapes']
    ratios = []
    for candidate in font_report.get('selected_candidates', []):
        font_index = int(candidate['font_index'])
        index = font_index * len(charset) + char_index[replacement]
        h, w = map(int, shapes[index])
        length = (h * w + 7) // 8
        start = int(offsets[index])
        template = np.unpackbits(packed[start:start + length])[:h * w].reshape(h, w).astype(np.uint8)
        rendered = font_runtime._template_transform(
            template,
            int(font_runtime.MODEL_HEIGHT),
            float(candidate['xscale']),
            int(candidate['weight']),
            float(candidate.get('shear', 0.0)),
        )
        if rendered.size and rendered.shape[0] > 0:
            ratios.append(float(rendered.shape[1]) / float(rendered.shape[0]))
    if not ratios:
        raise RuntimeError(f'FONT_LIBRARY_TARGET_ASPECT_RATIO_MISSING character={replacement!r}')
    return float(np.median(np.asarray(ratios, dtype=np.float32))), [round(v, 4) for v in ratios]


def _font_fitted_glyph_model(replacement, target, inventory, binary, labels, font_library_bytes,
                             max_cell_width: int | None = None,
                             shared_font_index: int | None = None,
                             shared_sparse_characters: list[str] | None = None):
    """Fit bundled licensed typefaces to untouched glyphs, then model the missing glyph."""
    if not font_library_bytes:
        raise RuntimeError(f'FONT_LIBRARY_UNAVAILABLE_FOR_SYNTHESIS character={replacement!r}')
    import receipt7_font_library_runtime as font_runtime
    target_class = 'digit' if replacement.isdigit() else ('letter' if replacement.isascii() and replacement.isalpha() else None)
    if target_class is None:
        raise RuntimeError(f'FONT_LIBRARY_UNSUPPORTED_CHARACTER_CLASS character={replacement!r}')
    same_row = [
        g for g in inventory
        if abs(float(g.baseline) - float(target.baseline)) <= 2.2
        and abs(int(g.h) - int(target.h)) <= 2
    ]
    distinct_row_chars = {g.char for g in same_row if g.char != replacement}
    if len(same_row) >= 6 and len(distinct_row_chars) >= 3:
        fit_glyphs = same_row
        fit_scope = 'same_visual_row'
    else:
        nearby_style = [
            g for g in inventory
            if abs(float(g.baseline) - float(target.baseline)) <= 35.0
            and abs(int(g.h) - int(target.h)) <= 1
            and abs(float(g.cx) - float(target.cx)) <= 12.0 * max(1, int(target.h))
        ]
        if len(nearby_style) >= 6 and len({g.char for g in nearby_style if g.char != replacement}) >= 3:
            fit_glyphs = nearby_style
            fit_scope = 'adjacent_same_size_rows'
        else:
            fit_glyphs = inventory
            fit_scope = 'whole_image_last_resort'
    observations = [{
        'text': g.char, 'x': int(g.x), 'y': int(g.y), 'w': int(g.w), 'h': int(g.h),
        'pixel_label': int(g.label),
    } for g in fit_glyphs]
    model, font_report = font_runtime.build_font_library_model(
        bytes(font_library_bytes), binary, observations,
        top_count=font_runtime.TOP_FONTS,
        target_class=target_class,
        target_character=replacement,
        labels=labels,
        excluded_characters=shared_sparse_characters,
        preferred_font_index=shared_font_index,
    )
    best_score = max((float(item.get('train_iou', 0.0)) for item in font_report.get('candidate_scores', [])), default=0.0)
    if best_score < 0.55:
        raise RuntimeError(f'FONT_LIBRARY_STYLE_FIT_TOO_LOW character={replacement!r} score={best_score:.4f} required=0.55')
    aspect, candidate_aspects = _font_library_target_aspect_ratio(font_library_bytes, replacement, font_report)
    unconstrained_width = max(5, int(round(int(target.h) * aspect)))
    width_selection_report = None
    if max_cell_width is not None and unconstrained_width > int(max_cell_width):
        # Do not squeeze a wide consensus glyph into the target cell. Re-rank
        # the already style-scored font candidates by their native target-glyph
        # geometry, then retain the highest-IoU candidate that fits naturally.
        import io
        library = np.load(io.BytesIO(bytes(font_library_bytes)), allow_pickle=False)
        charset = [str(value) for value in library['charset']]
        char_index = {char: index for index, char in enumerate(charset)}
        if replacement not in char_index:
            raise RuntimeError(f'FONT_LIBRARY_TARGET_GLYPH_MISSING character={replacement!r}')
        packed, offsets, shapes = library['data'], library['offsets'], library['shapes']
        compatible = []
        width_candidates = []
        for candidate in font_report.get('candidate_scores', []):
            if shared_font_index is not None and int(candidate.get('font_index', -1)) != int(shared_font_index):
                continue
            candidate_score = float(candidate.get('train_iou', 0.0))
            if candidate_score < 0.55:
                continue
            font_index = int(candidate['font_index'])
            glyph_index = font_index * len(charset) + char_index[replacement]
            glyph_h, glyph_w = map(int, shapes[glyph_index])
            byte_length = (glyph_h * glyph_w + 7) // 8
            byte_start = int(offsets[glyph_index])
            template = np.unpackbits(
                packed[byte_start:byte_start + byte_length]
            )[:glyph_h * glyph_w].reshape(glyph_h, glyph_w).astype(np.uint8)
            rendered_target = font_runtime._template_transform(
                template,
                int(font_runtime.MODEL_HEIGHT),
                float(candidate['xscale']),
                int(candidate['weight']),
                float(candidate.get('shear', 0.0)),
            )
            if rendered_target.size == 0 or rendered_target.shape[0] <= 0:
                continue
            candidate_aspect = float(rendered_target.shape[1]) / float(rendered_target.shape[0])
            candidate_width = max(5, int(round(int(target.h) * candidate_aspect)))
            width_candidates.append({
                'name': str(candidate.get('name', '')),
                'train_iou': round(candidate_score, 4),
                'natural_width_px': candidate_width,
                'xscale': float(candidate['xscale']),
                'weight': int(candidate['weight']),
            })
            if candidate_width <= int(max_cell_width):
                compatible.append((
                    candidate_score, candidate, rendered_target,
                    candidate_aspect, candidate_width,
                ))
        if not compatible:
            closest = sorted(
                width_candidates,
                key=lambda item: (item['natural_width_px'], -item['train_iou'])
            )[:5]
            raise RuntimeError(
                f'FONT_LIBRARY_NO_NATURAL_WIDTH_CANDIDATE character={replacement!r} '
                f'cell_width={int(max_cell_width)} unconstrained_width={unconstrained_width} '
                f'best_style_iou={best_score:.4f} candidates={json.dumps(closest, ensure_ascii=False)}'
            )
        compatible.sort(
            key=lambda item: (-item[0], abs(int(max_cell_width) - item[4]), str(item[1].get('name', '')))
        )
        selected_score, selected_font, selected_target, aspect, selected_width = compatible[0]
        model = font_runtime._normalize_sdf(selected_target)
        font_report['selected_candidates'] = [dict(selected_font)]
        font_report['consensus_fonts'] = 1
        candidate_aspects = [round(aspect, 4)]
        width_selection_report = {
            'method': 'highest_peer_glyph_iou_among_naturally_fitting_target_glyphs',
            'cell_width_px': int(max_cell_width),
            'unconstrained_consensus_width_px': int(unconstrained_width),
            'tested_candidates': len(width_candidates),
            'naturally_fitting_candidates': len(compatible),
            'selected_font': str(selected_font.get('name', '')),
            'selected_font_train_iou': round(float(selected_score), 4),
            'selected_xscale': float(selected_font['xscale']),
            'selected_weight': int(selected_font['weight']),
            'natural_target_width_px': int(selected_width),
            'horizontal_rescaling_applied': False,
        }
        font_report['width_compatible_candidate'] = width_selection_report
    font_report['best_font_fit_iou'] = round(best_score, 4)
    font_report['shared_row_font_family'] = (
        {
            'font_index': int(shared_font_index),
            'font_name': next((
                str(item.get('name', '')) for item in font_report.get('candidate_scores', [])
                if int(item.get('font_index', -1)) == int(shared_font_index)
            ), ''),
            'all_sparse_output_characters_excluded_from_fit': list(shared_sparse_characters or []),
            'family_lock_applied': True,
        } if shared_font_index is not None else None
    )
    font_report['target_glyph_aspect_ratio'] = round(aspect, 4)
    font_report['target_glyph_natural_width_px'] = max(5, int(round(int(target.h) * aspect)))
    if width_selection_report is not None:
        font_report['width_selection'] = width_selection_report
    font_report['candidate_target_aspect_ratios'] = candidate_aspects
    font_report['target_row_style_source_glyphs'] = len([g for g in fit_glyphs if g.label != target.label and g.char != replacement])
    font_report['font_fit_scope'] = fit_scope
    font_report['font_fit_source_boxes'] = [list(g.box) for g in fit_glyphs]
    font_report['target_color_source'] = 'target_original_medial_core_exact_source_pixel'
    return model, aspect, font_report


def _match_synthesized_alpha_profile(alpha: np.ndarray, target_quantiles: list[float], replacement: str):
    """Match synthesized edge coverage to the measured target without changing its color or core geometry.

    Start with the original gamma-only calibration. If its three quantiles cannot
    all match, search a tiny Gaussian edge-softening range, measure the resulting
    stroke distribution, then apply a monotonic piecewise quantile transfer.
    The transfer is anchored at alpha=0.5 so the binary ink support is unchanged.
    No tolerance is widened; failure remains strict when no candidate fits both
    the AA profile and the stroke-width distribution.
    """
    source_alpha = np.asarray(alpha, dtype=np.uint8)
    solid = source_alpha >= 128
    if not np.any(solid):
        raise RuntimeError(f'SYNTHESIZED_GLYPH_EMPTY character={replacement!r}')
    skeleton = skeletonize(solid)
    values = source_alpha.astype(np.float32)[skeleton] / 255.0
    values = values[(values > 0.02) & (values <= 1.0)]
    if values.size < 3:
        raise RuntimeError(f'SYNTHESIZED_GLYPH_AA_EVIDENCE_INSUFFICIENT character={replacement!r} samples={values.size}')
    source_q = np.quantile(values, [0.10, 0.50, 0.90]).astype(np.float32)
    target_q = np.asarray(target_quantiles, dtype=np.float32)
    if target_q.shape != (3,) or np.any(target_q <= 0.02) or source_q[0] <= 0.02:
        raise RuntimeError(f'SYNTHESIZED_GLYPH_AA_REFERENCE_INVALID character={replacement!r} source={source_q.tolist()} target={target_q.tolist()}')
    tolerances = np.asarray([0.025, 0.035, 0.060], dtype=np.float32)
    gamma = math.log(float(target_q[0])) / math.log(float(source_q[0])) if source_q[0] < 0.999 else 1.0
    if math.isfinite(gamma) and gamma > 0.0:
        adjusted = np.clip(np.rint(np.power(np.clip(source_alpha.astype(np.float32) / 255.0, 0.0, 1.0), gamma) * 255.0), 0, 255).astype(np.uint8)
        predicted = np.quantile(adjusted[skeleton].astype(np.float32) / 255.0, [0.10, 0.50, 0.90])
        errors = np.abs(predicted - target_q)
        if not np.any(errors > tolerances):
            return adjusted, {
                'method': 'synthesized_centerline_alpha_q10_q50_q90_gamma_match',
                'source_centerline_alpha_q10_q50_q90': [round(float(v), 4) for v in source_q],
                'target_centerline_alpha_q10_q50_q90': [round(float(v), 4) for v in target_q],
                'predicted_centerline_alpha_q10_q50_q90': [round(float(v), 4) for v in predicted],
                'absolute_quantile_errors': [round(float(v), 4) for v in errors],
                'strict_quantile_tolerances': [0.025, 0.035, 0.060],
                'gamma': round(float(gamma), 4),
                'foreground_colour_modified': False,
            }
    else:
        errors = np.full(3, np.inf, dtype=np.float32)

    base_stroke = stroke_profile(solid)
    if base_stroke is None:
        raise RuntimeError(f'SYNTHESIZED_GLYPH_STROKE_PROFILE_MISSING character={replacement!r}')
    last_reason = (
        f'gamma={gamma:.4f}; source={source_q.tolist()}; target={target_q.tolist()}; '
        f'errors={errors.tolist()}; tolerances={tolerances.tolist()}'
    )
    for sigma in (0.08, 0.12, 0.16, 0.20, 0.24, 0.28, 0.32, 0.36, 0.40, 0.45, 0.50):
        softened = cv2.GaussianBlur(
            source_alpha, (0, 0), sigmaX=float(sigma), sigmaY=float(sigma),
            borderType=cv2.BORDER_REPLICATE,
        )
        softened_solid = softened >= 128
        soft_stroke = stroke_profile(softened_solid)
        if soft_stroke is None:
            continue
        stroke_delta = {
            key: abs(float(soft_stroke[key]) - float(base_stroke[key]))
            for key in ('median', 'mean', 'p90')
        }
        stroke_tolerances = {'median': 0.30, 'mean': 0.35, 'p90': 0.50}
        if any(stroke_delta[key] > stroke_tolerances[key] for key in stroke_tolerances):
            continue
        soft_skeleton = skeletonize(softened_solid)
        soft_values = softened.astype(np.float32)[soft_skeleton] / 255.0
        soft_values = soft_values[(soft_values > 0.02) & (soft_values <= 1.0)]
        if soft_values.size < 3:
            continue
        soft_q = np.quantile(soft_values, [0.10, 0.50, 0.90]).astype(np.float32)
        # A monotonic transfer can only distinguish measured quantiles when their
        # source levels are distinct. Retain the original 50% coverage pivot so
        # thresholded ink geometry is exactly unchanged by the transfer itself.
        if float(soft_q[0]) <= 0.50:
            continue
        x_points = np.asarray([0.0, 0.50, *soft_q.tolist(), 1.0], dtype=np.float32)
        y_points = np.asarray([0.0, 0.50, *target_q.tolist(), 1.0], dtype=np.float32)
        xp: list[float] = []
        yp: list[float] = []
        incompatible = False
        for x_value, y_value in zip(x_points, y_points):
            if xp and float(x_value) <= xp[-1] + 1e-5:
                # Duplicate source levels may share a mapping only when their
                # measured target levels are already within the strict tolerance.
                if abs(float(y_value) - yp[-1]) > float(tolerances[min(len(xp)-1, 2)]):
                    incompatible = True
                    break
                yp[-1] = max(yp[-1], float(y_value))
            else:
                xp.append(float(x_value))
                yp.append(float(y_value))
        if incompatible or len(xp) < 4:
            continue
        normalized = softened.astype(np.float32) / 255.0
        mapped = np.interp(normalized, np.asarray(xp, np.float32), np.asarray(yp, np.float32))
        output = np.rint(mapped * 255.0).clip(0, 255).astype(np.uint8)
        # The 0.5 pivot must preserve every thresholded source-ink pixel.
        if not np.array_equal(output >= 128, softened_solid):
            continue
        predicted = np.quantile(output[soft_skeleton].astype(np.float32) / 255.0, [0.10, 0.50, 0.90])
        quantile_errors = np.abs(predicted - target_q)
        if np.any(quantile_errors > tolerances):
            last_reason = (
                f'sigma={sigma}; source={soft_q.tolist()}; target={target_q.tolist()}; '
                f'predicted={predicted.tolist()}; errors={quantile_errors.tolist()}'
            )
            continue
        return output, {
            'method': 'strict_target_quantile_guided_edge_softening_and_monotonic_transfer',
            'source_centerline_alpha_q10_q50_q90': [round(float(v), 4) for v in soft_q],
            'target_centerline_alpha_q10_q50_q90': [round(float(v), 4) for v in target_q],
            'predicted_centerline_alpha_q10_q50_q90': [round(float(v), 4) for v in predicted],
            'absolute_quantile_errors': [round(float(v), 4) for v in quantile_errors],
            'strict_quantile_tolerances': [0.025, 0.035, 0.060],
            'edge_softening_sigma_px': float(sigma),
            'stroke_distribution_before_softening': {key: round(float(base_stroke[key]), 4) for key in ('median', 'mean', 'p90')},
            'stroke_distribution_after_softening': {key: round(float(soft_stroke[key]), 4) for key in ('median', 'mean', 'p90')},
            'stroke_distribution_absolute_errors': {key: round(float(stroke_delta[key]), 4) for key in stroke_delta},
            'stroke_distribution_strict_tolerances': stroke_tolerances,
            'thresholded_ink_geometry_preserved_after_transfer': True,
            'foreground_colour_modified': False,
            'gamma_baseline_error': [round(float(v), 4) for v in errors],
        }
    raise RuntimeError(
        f'SYNTHESIZED_GLYPH_AA_PROFILE_MISMATCH character={replacement!r}; '
        f'no_strict_edge_softening_candidate; {last_reason}'
    )


def native_pixel_donor_fit_is_unsafe(
    donor_width: int,
    donor_height: int,
    target_height: int,
    render_height: int,
    cell_width: int,
) -> bool:
    """Use a real same-row bitmap donor for harmless one-pixel geometry differences.

    fit_native_alpha_to_cell already supports at most one pixel of width/height
    correction. Rejecting a one-pixel height delta here needlessly routes a real
    glyph through SDF erosion, which can erase small features such as the top flag
    on a photographed digit '1'.
    """
    return (
        abs(int(donor_height) - int(render_height)) > 1
        or abs(int(target_height) - int(render_height)) > 1
        or int(donor_width) > int(cell_width) + 1
    )


def replace_batch(source_path: Path | None, targets: list[dict], output_path: Path | None, prepared=None,
                  font_library_bytes: bytes = b''):
    prepared = prepared if prepared is not None else prepare_reference_image(source_path)
    if source_path is not None and prepared.get('source_sha256') != sha256_file(Path(source_path)):
        raise RuntimeError('PREPARED_IMAGE_CACHE_SOURCE_MISMATCH')
    source = prepared['source']
    original = source.copy()
    binary = prepared['binary']
    labels = prepared['labels']
    stats = prepared['stats']
    centers = prepared['centers']
    component_count = prepared['component_count']
    inventory = prepared['inventory']
    stroke_cache = prepared.get('stroke_profiles', {})
    target_glyphs=[]
    target_reports=[]
    for index, item in enumerate(targets):
        _, label, box, center = resolve_component(labels, stats, centers, item['anchor'], radius=float(item.get('radius',9)))
        x,y,w,h,area=box
        # The original OCR glyph must match exactly. Pixel component boundaries
        # are authoritative; OCR semantics are only a cross-check.
        candidates=[g for g in inventory if g.label==label]
        if len(candidates)!=1:
            raise RuntimeError(f'TARGET_OCR_COMPONENT_NOT_UNIQUE index={index} count={len(candidates)}')
        glyph=candidates[0]
        expected=item['source']
        if glyph.char != expected:
            raise RuntimeError(f'TARGET_SOURCE_CHAR_MISMATCH index={index} expected={expected!r} actual={glyph.char!r} box={box}')
        if label in {g.label for g in target_glyphs}:
            raise RuntimeError(f'DUPLICATE_TARGET_COMPONENT index={index} label={label}')
        target_glyphs.append(glyph)
        target_reports.append({'index':index,'source':expected,'replacement':item['replacement'],'label':label,'box':[x,y,w,h],'ocr_char':glyph.char,'ocr_anchor':[round(glyph.cx,2),round(glyph.cy,2)]})

    # This reference run handles one visual row per batch to keep a single exact
    # source color and shared edge/stroke style. Mixed rows are explicitly rejected.
    baseline=float(np.median([g.baseline for g in target_glyphs]))
    height=float(np.median([g.h for g in target_glyphs]))
    if max(abs(g.baseline-baseline) for g in target_glyphs)>2.2 or max(abs(g.h-height) for g in target_glyphs)>2.0:
        raise RuntimeError('BATCH_TARGETS_NOT_ONE_VISUAL_ROW')

    target_labels={g.label for g in target_glyphs}
    preferred_char = str(targets[0]['replacement']) if len(targets) == 1 else None
    row_refs=[g for g in inventory if g.char.isascii() and g.char.isalnum()
              and abs(g.baseline-baseline)<=2.2 and abs(g.h-height)<=2.0]
    if len(row_refs)<3:
        row_refs=list(target_glyphs)
    try:
        row_color, color_report = choose_same_row_color(
            source, labels, stats, target_glyphs, inventory,
            preferred_char=preferred_char, reference_glyphs=row_refs
        )
    except RuntimeError as failure:
        message = str(failure)
        if not (message.startswith('SAME_ROW_COLOR_NO_STRICT_MAJORITY') or
                message.startswith('SAME_ROW_COLOR_EVIDENCE_INSUFFICIENT')):
            raise
        row_color = None
        color_report = {
            'method': 'per_target_original_centerline_exact_source_color',
            'fallback_reason': message,
            'synthetic_or_averaged_color_used': False,
        }
    shape_preserving_selection = select_shape_preserving_native_batch(
        source, labels, stats, target_glyphs, targets, inventory, row_refs, stroke_cache
    )
    if shape_preserving_selection is not None and row_color is not None:
        render_height = int(shape_preserving_selection['common_cap_height_px'])
        render_baseline = float(shape_preserving_selection['baseline_y'])
    else:
        shape_preserving_selection = None
        render_height = max(1, int(round(np.median([g.h for g in target_glyphs]))))
        render_baseline = float(np.median([g.baseline for g in target_glyphs]))
    render_y = int(round(render_baseline-render_height))
    render_width = max(2, int(round(np.median([g.w for g in target_glyphs]))))
    if shape_preserving_selection is not None:
        render_glyphs = {
            g.label: Glyph(g.char, g.x, render_y, g.w, render_height, g.label,
                           float(g.x+g.w/2.0), float(render_y+render_height/2.0), g.conf)
            for g in target_glyphs
        }
    else:
        render_glyphs = {
            g.label: Glyph(g.char, int(round(g.cx-render_width/2.0)), render_y,
                           render_width, render_height, g.label, float(g.cx),
                           float(render_y+render_height/2.0), g.conf)
            for g in target_glyphs
        }
    replacement_counts = {}
    for item in targets:
        key = str(item['replacement'])
        replacement_counts[key] = replacement_counts.get(key, 0) + 1

    # Capture each selected original's alpha/colour evidence once, before painting.
    target_alpha_info = {}
    row_alpha_quantile_samples = []
    for tg, item in zip(target_glyphs, targets):
        replacement = str(item['replacement'])
        same_refs = [g for g in inventory if g.char == replacement
                     and g.label not in target_labels
                     and abs(g.baseline-tg.baseline) <= 1.0
                     and abs(g.h-tg.h) <= 1.0]
        alpha_ref = min(same_refs, key=lambda g: abs(g.cx-tg.cx)) if same_refs else tg
        alpha_ref_color, alpha_ref_report = glyph_core_color_vote(source, labels, alpha_ref)
        target_alpha, target_alpha_origin, target_alpha_report = local_background_and_alpha(
            source, labels, alpha_ref, alpha_ref_color
        )
        target_core_alpha, target_core_alpha_q = centerline_alpha_median(
            target_alpha, target_alpha_origin, labels, alpha_ref
        )
        target_alpha_report['alpha_reference_glyph_box'] = list(alpha_ref.box)
        target_alpha_report['alpha_reference_is_same_row_replacement'] = bool(same_refs)
        target_alpha_info[tg.label] = {
            'alpha_reference_glyph': alpha_ref,
            'alpha_reference_color': alpha_ref_color,
            'alpha_reference_report': alpha_ref_report,
            'target_alpha': target_alpha,
            'target_alpha_origin': target_alpha_origin,
            'target_alpha_report': target_alpha_report,
            'target_core_alpha': target_core_alpha,
            'target_core_alpha_q': target_core_alpha_q,
        }
        row_alpha_quantile_samples.append(target_core_alpha_q)
    row_alpha_quantiles = np.median(
        np.asarray(row_alpha_quantile_samples, dtype=np.float32), axis=0
    ).astype(np.float32).tolist()

    # Choose a single mode for each character class from whole-image
    # same-class evidence. The count is NOT the number of copies of the target
    # character: e.g. a score containing many differently-valued digits has
    # rich digit evidence. A sparse log with only a few digits uses font drawing.
    # Even in copy mode, every target requires its own exact-character donor.
    native_donor_allocations = {}
    native_mode_reports = {}
    for replacement, required_count in replacement_counts.items():
        group_targets = [
            (index, glyph, targets[index])
            for index, glyph in enumerate(target_glyphs)
            if str(targets[index]['replacement']) == replacement
        ]
        class_evidence = character_class_sample_evidence(
            replacement, [glyph for _, glyph, _ in group_targets], inventory,
        )
        allocated = {}
        reserved = set(target_labels)
        allocation_failures = []
        if not class_evidence['class_evidence_sufficient_for_native_copy']:
            allocation_failures.append({
                'reason': 'WHOLE_IMAGE_SAME_CLASS_SAMPLE_COUNT_BELOW_COPY_THRESHOLD',
                'whole_image_same_class_sample_count': class_evidence['whole_image_same_class_sample_count'],
                'whole_image_same_class_type_count': class_evidence['whole_image_same_class_type_count'],
                'minimum_samples': class_evidence['minimum_samples'],
                'minimum_distinct_types': class_evidence['minimum_distinct_types'],
            })
        for index, glyph, request in group_targets if class_evidence['class_evidence_sufficient_for_native_copy'] else []:
            row_replacement_refs = [
                candidate for candidate in inventory
                if candidate.char == replacement
                and candidate.label not in target_labels
                and abs(candidate.baseline-glyph.baseline) <= 2.2
                and abs(candidate.h-glyph.h) <= 2.0
            ]
            candidate_style_refs = row_replacement_refs if len(row_replacement_refs) >= 2 else row_refs
            donor, donor_report = choose_document_pixel_donor(
                replacement, glyph, inventory, labels, candidate_style_refs,
                reserved, stroke_cache=stroke_cache,
            )
            if donor is None:
                allocation_failures.append({
                    'target_index': index,
                    'target_box': list(glyph.box),
                    'reason': (donor_report or {}).get('reason', 'NO_STYLE_COMPATIBLE_DOCUMENT_PIXEL_DONOR'),
                })
                break
            allocated[glyph.label] = (donor, dict(donor_report or {}))
            reserved.add(int(donor.label))
        use_native_copy = (
            class_evidence['class_evidence_sufficient_for_native_copy']
            and len(allocated) == len(group_targets)
        )
        native_donor_allocations[replacement] = allocated if use_native_copy else {}
        if not class_evidence['class_evidence_sufficient_for_native_copy']:
            synthesis_reason = 'WHOLE_IMAGE_SAME_CLASS_SAMPLES_SPARSE'
        elif len(allocated) != len(group_targets):
            synthesis_reason = 'NOT_ENOUGH_UNIQUE_EXACT_CHARACTER_DONORS'
        else:
            synthesis_reason = None
        native_mode_reports[replacement] = {
            'strategy': 'NATIVE_PIXEL_COPY' if use_native_copy else 'FONT_LIBRARY_SYNTHESIS',
            'replacement': replacement,
            'required_target_count': int(required_count),
            'available_unique_compatible_samples': len(allocated) if use_native_copy else 0,
            'native_sample_allocation_complete': bool(use_native_copy),
            'native_samples_reserved': sorted(
                int(value[0].label) for value in allocated.values()
            ) if use_native_copy else [],
            'synthesis_reason': synthesis_reason,
            'whole_image_class_evidence': class_evidence,
            'allocation_failures': allocation_failures,
        }

    if shape_preserving_selection is not None:
        native_donor_allocations = {}
        native_mode_reports = {}
        for replacement, required_count in replacement_counts.items():
            group = [tg for tg, item in zip(target_glyphs, targets)
                     if str(item['replacement']) == str(replacement)]
            allocation = {}
            for tg in group:
                chosen = shape_preserving_selection['donors'][int(tg.label)]
                donor = chosen['donor']
                donor_report = {
                    'method':'shape_preserving_native_alpha_donor_v5',
                    'donor_box':list(donor.box),'core_height_px':int(chosen['core_height']),
                    'core_width_px':int(chosen['core_width']),
                    'core_iou_with_source_component':round(float(chosen['core_iou']),4),
                    'same_document_character_source':True,'no_glyph_resynthesis':True,
                    'no_shape_scaling':True,'no_alpha_profile_remapping':True,
                }
                allocation[int(tg.label)] = (donor, donor_report)
            native_donor_allocations[str(replacement)] = allocation
            native_mode_reports[str(replacement)] = {
                'strategy':'NATIVE_ALPHA_SHAPE_PRESERVING_V5','replacement':str(replacement),
                'required_target_count':int(required_count),
                'available_unique_compatible_samples':len(allocation),
                'native_sample_allocation_complete':len(allocation)==len(group),
                'shared_row_geometry':{
                    'common_cap_height_px':int(shape_preserving_selection['common_cap_height_px']),
                    'baseline_y':float(shape_preserving_selection['baseline_y']),
                },
                'synthesis_reason':None,'shape_preserving':True,
            }

    # Sparse fallback is a row decision, not a per-character font roulette.
    # First fit one licensed font family to the untouched peer glyphs while
    # excluding every requested output digit. Every generated digit in this row
    # then uses that same family and the same fitted weight/slant parameters.
    # If that family cannot naturally fit a particular target cell or pass its
    # glyph checks, the batch fails rather than silently switching typefaces.
    sparse_row_characters = sorted(
        replacement for replacement, item in native_mode_reports.items()
        if item['strategy'] == 'FONT_LIBRARY_SYNTHESIS'
    )
    shared_row_font_index = None
    shared_row_font_report = None
    shared_row_fit_glyphs = []
    if sparse_row_characters:
        probe_target_index = next(
            index for index, item in enumerate(targets)
            if str(item['replacement']) in sparse_row_characters
        )
        probe_target = target_glyphs[probe_target_index]
        same_row_peers = [
            glyph for glyph in inventory
            if abs(float(glyph.baseline) - float(probe_target.baseline)) <= 2.2
            and abs(int(glyph.h) - int(probe_target.h)) <= 2
        ]
        same_row_types = {
            glyph.char for glyph in same_row_peers
            if glyph.char not in sparse_row_characters
        }
        if len(same_row_peers) >= 6 and len(same_row_types) >= 3:
            shared_row_fit_glyphs = same_row_peers
            shared_row_fit_scope = 'same_visual_row'
        else:
            nearby_style = [
                glyph for glyph in inventory
                if abs(float(glyph.baseline) - float(probe_target.baseline)) <= 35.0
                and abs(int(glyph.h) - int(probe_target.h)) <= 1
                and abs(float(glyph.cx) - float(probe_target.cx)) <= 12.0 * max(1, int(probe_target.h))
            ]
            nearby_types = {
                glyph.char for glyph in nearby_style
                if glyph.char not in sparse_row_characters
            }
            if len(nearby_style) >= 6 and len(nearby_types) >= 3:
                shared_row_fit_glyphs = nearby_style
                shared_row_fit_scope = 'adjacent_same_size_rows'
            else:
                shared_row_fit_glyphs = inventory
                shared_row_fit_scope = 'whole_image_last_resort'
        shared_observations = [{
            'text': glyph.char, 'x': int(glyph.x), 'y': int(glyph.y),
            'w': int(glyph.w), 'h': int(glyph.h), 'pixel_label': int(glyph.label),
        } for glyph in shared_row_fit_glyphs]
        import receipt7_font_library_runtime as font_runtime
        probe_character = next(
            (value for value in sparse_row_characters if value != '1'),
            sparse_row_characters[0],
        )
        _, shared_row_font_report = font_runtime.build_font_library_model(
            bytes(font_library_bytes),
            binary,
            shared_observations,
            top_count=font_runtime.TOP_FONTS,
            target_class='digit',
            target_character=probe_character,
            labels=labels,
            excluded_characters=sparse_row_characters,
        )
        shared_candidates = shared_row_font_report.get('candidate_scores', [])
        if not shared_candidates:
            raise RuntimeError(
                'SPARSE_ROW_FONT_FAMILY_FIT_HAS_NO_CANDIDATES: ' +
                json.dumps(shared_row_font_report, ensure_ascii=False)
            )
        shared_best = shared_candidates[0]
        if float(shared_best.get('train_iou', 0.0)) < 0.55:
            raise RuntimeError(
                'SPARSE_ROW_FONT_FAMILY_FIT_BELOW_STRICT_MINIMUM: ' +
                json.dumps(shared_best, ensure_ascii=False)
            )
        shared_row_font_index = int(shared_best['font_index'])
        shared_row_font_report['row_font_fit_scope'] = shared_row_fit_scope
        shared_row_font_report['sparse_output_characters'] = sparse_row_characters
        shared_row_font_report['source_peer_glyph_boxes'] = [
            list(glyph.box) for glyph in shared_row_fit_glyphs
        ]
        shared_row_font_report['selected_row_font_family'] = dict(shared_best)

    plans=[]
    font_synthesis_cache = {}
    for idx,(tg,item) in enumerate(zip(target_glyphs,targets)):
        replacement=item['replacement']
        cell = target_cell_geometry(tg, stats, target_labels)
        render_tg = render_glyphs[tg.label]
        other_centers = [abs(float(other.cx)-float(tg.cx))
                         for other in target_glyphs if other.label != tg.label]
        if other_centers:
            advance_cap = int(math.floor(min(other_centers)-2.0))
            max_original_width = max(int(other.w) for other in target_glyphs)
            cell['original_cell_width'] = int(cell['cell_width'])
            cell['nearest_selected_target_center_gap_px'] = round(min(other_centers), 3)
            cell['selected_batch_advance_cap_px'] = advance_cap
            cell['selected_batch_original_ink_width_cap_px'] = max_original_width+1
            cell['cell_width'] = min(int(cell['cell_width']), advance_cap, max_original_width+1)
        cell['shared_render_height_px'] = int(render_height)
        cell['shared_render_baseline_y'] = round(render_baseline, 3)
        if cell['cell_width'] < 6:
            raise RuntimeError(f'TARGET_CHARACTER_CELL_GEOMETRY_UNSAFE index={idx} cell={cell}')
        # For a one-character batch, same-row instances of the requested
        # replacement digit define the proper local stroke and color profile.
        replacement_row_refs = [g for g in inventory if g.char == replacement
                                and g.label not in target_labels
                                and abs(g.baseline-tg.baseline) <= 2.2
                                and abs(g.h-tg.h) <= 2.0]
        style_refs = replacement_row_refs if len(replacement_row_refs) >= 2 else row_refs

        allocation_report = native_mode_reports[str(replacement)]
        if allocation_report['strategy'] == 'FONT_LIBRARY_SYNTHESIS':
            # Every sparse synthetic glyph uses the same row-wide peer style
            # profile, not a different character-specific subset.
            style_refs = row_refs
        allocated_target = native_donor_allocations[str(replacement)].get(tg.label)
        if allocated_target is not None:
            pixel_donor, donor_selection_report = allocated_target
            donor_selection_report = dict(donor_selection_report)
            donor_selection_report.update({
                'batch_render_strategy': 'NATIVE_PIXEL_COPY',
                'donor_reused_within_batch': False,
                'replacement_batch_count': int(replacement_counts.get(replacement, 1)),
                'batch_native_sample_count': int(allocation_report['required_target_count']),
                'batch_native_donor_allocation': 'COMPLETE_UNIQUE_ALLOCATION',
            })
        else:
            pixel_donor = None
            donor_selection_report = {
                'batch_render_strategy': 'FONT_LIBRARY_SYNTHESIS',
                'donor_reused_within_batch': False,
                'replacement_batch_count': int(replacement_counts.get(replacement, 1)),
                'batch_native_donor_allocation': 'INSUFFICIENT_NATIVE_SAMPLES_SWITCHED_WHOLE_BATCH',
                'native_sample_allocation': allocation_report,
            }
        # Foreground color comes from the target's own local ink core, preserving
        # local illumination. If an exact replacement glyph exists on the same
        # row, it is preferred for colour evidence.
        alpha_info = target_alpha_info[tg.label]
        alpha_reference_glyph = alpha_info['alpha_reference_glyph']
        target_color = alpha_info['alpha_reference_color']
        target_color_report = alpha_info['alpha_reference_report']
        target_alpha = alpha_info['target_alpha']
        target_alpha_origin = alpha_info['target_alpha_origin']
        target_alpha_report = alpha_info['target_alpha_report']
        target_core_alpha = alpha_info['target_core_alpha']
        target_core_alpha_q = alpha_info['target_core_alpha_q']
        same_row_replacement_refs = [g for g in inventory if g.char == replacement
                                     and g.label not in target_labels
                                     and abs(g.baseline-tg.baseline) <= 1.0
                                     and abs(g.h-tg.h) <= 1.0]
        # Every replacement drawn into this same visual row shares the
        # single exact source-pixel row medoid. Do not take a different donor
        # colour for each character: that creates visible light/dark drift.
        overlay_color = row_color if len(target_glyphs) > 1 and row_color is not None else target_color
        target_render_alpha_q = (
            row_alpha_quantiles
            if len(target_glyphs) > 1 and (
                allocation_report['strategy'] == 'FONT_LIBRARY_SYNTHESIS'
                or replacement_counts.get(replacement, 0) > 1
            )
            else target_core_alpha_q
        )
        if shape_preserving_selection is not None:
            chosen = shape_preserving_selection['donors'][int(tg.label)]
            alpha, render_origin, placement_report = place_native_alpha_without_resampling(
                chosen['alpha'], target_center_x=float(tg.x+tg.w/2.0),
                row_baseline_y=float(render_baseline),
                expected_core_height=int(render_height), max_cell_width=int(cell['cell_width']) + 1,
            )
            placement_report['shape_selection_method'] = shape_preserving_selection['method']
            placement_report['uniform_foreground_bgr'] = list(map(int, overlay_color))
            placement_report['shared_row_top_y'] = int(render_y)
            placement_report['shared_row_baseline_y'] = float(render_baseline)
            donor_selection_report['batch_render_strategy'] = 'NATIVE_ALPHA_SHAPE_PRESERVING_V5'
            donor_selection_report['alpha_resampling_applied'] = False
            donor_selection_report['shape_transform_applied'] = False
            plans.append({
                'mode':'native_alpha_shape_preserved_colour_recoloured_vertical_translation_v5',
                'glyph':tg,'replacement':replacement,'alpha':alpha,'origin':render_origin,
                'donor':pixel_donor,'alpha_report':chosen['alpha_report'],
                'cell_geometry':cell,'max_ocr_bbox_width':float(cell['cell_width']+1),
                'overlay_color':list(map(int,overlay_color)),
                'shape_preserving_report':placement_report,
                'render_report':{
                    'donor_selection':donor_selection_report,
                    'native_shape_preservation':placement_report,
                    'donor_colour':chosen['donor_colour_report'],
                    'target_colour':target_color_report,
                    'target_original_alpha':target_alpha_report,
                    'target_original_core_alpha_median':round(target_core_alpha,4),
                    'target_original_core_alpha_quantiles':target_core_alpha_q,
                    'target_overlay_foreground_bgr':list(map(int,overlay_color)),
                },
            })
            continue
        if pixel_donor is not None:
            donor_profile = cached_stroke_profile(labels, pixel_donor, stroke_cache)
            row_profiles = [cached_stroke_profile(labels, g, stroke_cache) for g in row_refs]
            row_profiles = [v for v in row_profiles if v]
            row_med = float(np.median([v['median'] for v in row_profiles])) if row_profiles else 0.0
            row_mean = float(np.median([v['mean'] for v in row_profiles])) if row_profiles else 0.0
            # 5/7 are sensitive to low-resolution diagonal aliasing. Normalize
            # them and any donor with a visibly different stroke distribution.
            donor_is_same_row_style_source = (donor_selection_report.get('same_visual_row_donor') or
                                               donor_selection_report.get('near_same_style_row_donor'))
            exact_native_geometry = (pixel_donor.w == tg.w and pixel_donor.h == tg.h)
            native_fit_unsafe = native_pixel_donor_fit_is_unsafe(
                pixel_donor.w, pixel_donor.h, tg.h,
                render_height, int(cell['cell_width']),
            )
            needs_shape_sdf = (
                native_fit_unsafe or
                (not exact_native_geometry and not donor_is_same_row_style_source and
                 (abs(float(donor_profile['median']) - row_med) > 0.50 or
                  abs(float(donor_profile['mean']) - row_mean) > 0.50))
            )
            if needs_shape_sdf:
                model, sdf_model_report = single_native_glyph_sdf(
                    pixel_donor, render_tg, inventory, labels,
                    target_width=min(
                        int(cell['cell_width']),
                        int(round(render_height * pixel_donor.w / max(pixel_donor.h, 1))),
                    ),
                )
                render_width = int(model.shape[1] // 4)
                alpha, stroke_report = render_sdf(
                    model, render_width, render_height, row_refs, labels, stroke_cache=stroke_cache
                )
                donor_binary = (component_mask(labels, pixel_donor) > 0).astype(np.uint8)
                output_binary = (alpha >= 128).astype(np.uint8)
                donor_n, donor_lab = cv2.connectedComponents(donor_binary, 8)
                output_n, output_lab = cv2.connectedComponents(output_binary, 8)
                donor_components = max(0, donor_n - 1)
                output_components = max(0, output_n - 1)
                if donor_components != output_components or output_components != 1:
                    raise RuntimeError(f'SDF_GLYPH_TOPOLOGY_BROKEN source_components={donor_components} output_components={output_components}')
                render_x = int(round(render_tg.cx - alpha.shape[1] / 2.0))
                render_y = int(render_y)
                plans.append({'mode':'single_native_document_glyph_sdf_weight_matched_v4',
                              'glyph':tg,'replacement':replacement,'alpha':alpha,
                              'origin':(render_x,render_y),'donor':pixel_donor,
                              'alpha_report':None,'cell_geometry':cell,
                              'max_ocr_bbox_width':float(cell['cell_width'] + 1),
                              'overlay_color':list(map(int,overlay_color)),
                              'render_report':{'donor_selection':donor_selection_report,
                                               'single_native_sdf':sdf_model_report,
                                               'stroke':stroke_report,
                                               'target_color':target_color_report,
                                               'target_original_alpha':target_alpha_report,
                                               'target_original_core_alpha_median':round(target_core_alpha,4),
                                               'target_original_core_alpha_quantiles':target_core_alpha_q,
                                               'target_overlay_foreground_bgr':list(map(int,overlay_color))}})
                continue
            # Exact-size source glyphs stay native 1:1 even when aggregate row
            # stroke statistics differ. This is the 01 receipt 5/6 repair: the
            # target's own core color and q10 edge-coverage profile are retained.
            # Any alpha/geometry mismatch below remains a hard failure.
            # Always use medial-core foreground, not the full component median.
            native_alpha_fallback_reason = None
            try:
                donor_color, donor_color_report = glyph_core_color_vote(source, labels, pixel_donor)
                alpha, donor_origin, alpha_report = local_background_and_alpha(
                    source, labels, pixel_donor, donor_color
                )
                alpha, coverage_report = match_donor_alpha_to_target(
                    alpha, pixel_donor, tg, donor_origin, labels, target_core_alpha,
                    target_core_q10=target_core_alpha_q[0],
                    target_core_quantiles=target_core_alpha_q,
                )
                alpha, render_origin, fit_report = fit_native_alpha_to_cell(
                    alpha, pixel_donor, render_tg, cell['cell_width']
                )
            except RuntimeError as failure:
                message = str(failure)
                if not message.startswith((
                    'ALPHA_COVERAGE_REFERENCE_INVALID',
                    'ALPHA_EDGE_PROFILE_MISMATCH',
                    'ALPHA_EDGE_Q10_MATCH_FAILED',
                )):
                    raise
                # A donor with a different AA response is not a valid bitmap
                # source. Keep all q10/gamma limits strict and switch to the
                # same-document shape/font renderer below, which reconstructs
                # row weight and colour instead of copying incompatible pixels.
                native_alpha_fallback_reason = message
                donor_selection_report['native_pixel_donor_rejected_reason'] = message
                donor_selection_report['fallback'] = 'same_document_shape_or_font_render'
                pixel_donor = None
            if pixel_donor is not None:
                plans.append({'mode':'document_native_pixel_donor_v4','glyph':tg,'replacement':replacement,
                              'alpha':alpha,'origin':render_origin,'donor':pixel_donor,
                              'alpha_report':alpha_report,'cell_geometry':cell,
                              'max_ocr_bbox_width':float(cell['cell_width'] + 1),
                              'overlay_color':list(map(int,overlay_color)),
                              'render_report':{'donor_selection':donor_selection_report,
                                               'native_fit':fit_report,
                                               'donor_color':donor_color_report,
                                               'target_color':target_color_report,
                                               'target_original_alpha':target_alpha_report,
                                               'target_original_core_alpha_median':round(target_core_alpha,4),
                                               'target_original_core_alpha_quantiles':target_core_alpha_q,
                                               'donor_coverage_calibration':coverage_report,
                                               'target_overlay_foreground_bgr':list(map(int,overlay_color))}})
        if pixel_donor is None:
            # The replacement glyph is absent or no unused native sample passed
            # the strict photographic-alpha/geometry checks. Synthesize the
            # requested character from the fitted licensed font library first.
            # Do not borrow another digit's topology (e.g. turn a source '7'
            # into an '1' or '8') and do not construct a consensus from unrelated
            # document glyphs. Peer pixels are style observations only.
            font_cache_key = (
                str(replacement), int(render_height), int(cell['cell_width']),
                shared_row_font_index,
                tuple(sparse_row_characters),
                tuple((int(g.label), str(g.char), int(g.h), int(g.w)) for g in style_refs),
            )
            cached_font_model = font_synthesis_cache.get(font_cache_key)
            if cached_font_model is None:
                cached_font_model = _font_fitted_glyph_model(
                    replacement, render_tg, inventory, binary, labels, font_library_bytes,
                    max_cell_width=int(cell['cell_width']),
                    shared_font_index=shared_row_font_index,
                    shared_sparse_characters=sparse_row_characters,
                )
                font_synthesis_cache[font_cache_key] = cached_font_model
            model, aspect, font_report = cached_font_model
            th = int(render_height)
            natural_width = max(5, int(round(th * aspect)))
            max_cell_width = int(cell['cell_width'])
            if natural_width > max_cell_width:
                raise RuntimeError(
                    f'FONT_LIBRARY_WIDTH_SELECTION_INVARIANT_FAILED character={replacement!r} '
                    f'natural_width={natural_width} cell_width={max_cell_width}'
                )
            tw = natural_width
            alpha, stroke_report = render_sdf(
                model, tw, th, style_refs, labels, stroke_cache=stroke_cache
            )
            alpha, edge_profile_report = _match_synthesized_alpha_profile(
                alpha, target_render_alpha_q, replacement
            )
            render_mode = 'fitted_font_library_sdf_row_style_v5'
            shape_source_report = {
                'method': 'licensed_font_library_fitted_to_untouched_same_image_peers',
                'font_fit': font_report,
                'shared_row_font_family_fit': shared_row_font_report,
                'edge_profile_match': edge_profile_report,
                'native_other_digit_shape_used': False,
                'document_shape_donor_used': False,
                'row_style_reconstruction': {
                    'stroke_width': stroke_report,
                    'foreground_color': list(map(int, overlay_color)),
                    'anti_aliasing': target_render_alpha_q,
                    'visual_row_reference_glyphs': len(style_refs),
                },
            }
            # The synthetic glyph is anchored to the original baseline and is
            # constrained to the measured character cell. No OCR box sets ink size.
            x = int(round(render_tg.cx - tw / 2.0))
            y = int(render_y)
            plans.append({'mode':render_mode,'glyph':tg,'replacement':replacement,
                          'alpha':alpha,'origin':(x,y),'donor':None,'alpha_report':None,
                          'cell_geometry':cell,'max_ocr_bbox_width':float(cell['cell_width'] + 1),
                          'overlay_color':list(map(int,overlay_color)),
                          'render_report':{'shape_source':shape_source_report,'stroke':stroke_report,
                                           'single_native_sdf': shape_source_report.get('single_document_shape') if isinstance(shape_source_report, dict) else None,
                                           'target_color':target_color_report,
                                           'target_original_alpha':target_alpha_report,
                                           'target_original_core_alpha_median':round(target_core_alpha,4),
                                           'target_original_core_alpha_quantiles':target_core_alpha_q,
                                           'row_render_alpha_quantiles':target_render_alpha_q,
                                           'target_overlay_foreground_bgr':list(map(int,overlay_color))}})

    # Shared target repair mask is built from the immutable scan. One Telea pass.
    union=np.zeros(source.shape[:2],np.uint8)
    protected=np.zeros(source.shape[:2],np.uint8)
    target_set={g.label for g in target_glyphs}
    image_h,image_w=source.shape[:2]
    protect_kernel=np.ones((3,3),np.uint8)
    protected_component_labels, ignored_background_components = protected_glyph_component_labels(
        labels, stats
    )
    for label in sorted(protected_component_labels - target_set):
        x,y,w,h,area=map(int,stats[label])
        if area<4 or h<3: continue
        left,top=max(0,x-1),max(0,y-1)
        right,bottom=min(image_w,x+w+1),min(image_h,y+h+1)
        roi=(labels[top:bottom,left:right]==label).astype(np.uint8)*255
        expanded=cv2.dilate(roi,protect_kernel,iterations=1)
        protected[top:bottom,left:right]=np.maximum(protected[top:bottom,left:right],expanded)
    for g in target_glyphs:
        left,top=max(0,g.x-1),max(0,g.y-1)
        right,bottom=min(image_w,g.x+g.w+1),min(image_h,g.y+g.h+1)
        local=(labels[top:bottom,left:right]==g.label).astype(np.uint8)*255
        support=cv2.dilate(local,protect_kernel,iterations=1)
        support[protected[top:bottom,left:right]>0]=0
        union[top:bottom,left:right]=np.maximum(union[top:bottom,left:right],support)
    repaired=cv2.inpaint(source,union,2.0,cv2.INPAINT_TELEA) if np.any(union) else source.copy()
    output=repaired.copy()
    claim=np.zeros(source.shape[:2],np.uint8)
    protected_raw_mask = np.isin(
        labels, np.fromiter(protected_component_labels - target_set, dtype=np.int32)
    )
    # Preserve untouched character ink exactly. A faint antialias fringe may be
    # clipped where it touches a protected glyph; a solid-stroke collision is
    # still rejected and reported with its alpha evidence.
    for plan in plans:
        clipped_alpha, clip_report = clip_overlay_alpha_to_protected_glyphs(
            plan['alpha'], plan['origin'], protected_raw_mask
        )
        plan['alpha'] = clipped_alpha
        plan['protected_glyph_clip'] = clip_report
    overlay_composites=[]
    for plan in plans:
        overlay_composites.append(
            draw_overlay(output,plan['alpha'],plan['origin'],plan['overlay_color'],claim)
        )

    # A second independent check ensures no visible overlay alpha remains on
    # protected source components after fringe clipping.
    collision_records=[]
    for plan in plans:
        x0,y0=plan['origin']; alpha=plan['alpha']
        h,w=alpha.shape
        x1,y1=max(0,x0),max(0,y0); x2,y2=min(source.shape[1],x0+w),min(source.shape[0],y0+h)
        mask=(alpha[y1-y0:y2-y0,x1-x0:x2-x0] >= 8).astype(np.uint8)
        patch_labels=labels[y1:y2,x1:x2]
        protected_raw=(patch_labels>0) & ~np.isin(
            patch_labels, np.fromiter(target_set,dtype=np.int32)
        )
        overlaps=int(np.count_nonzero(mask & protected_raw))
        collision_record = {
            'target_index':plan['glyph'].label,
            'overlap_pixels':overlaps,
            'protected_glyph_clip':plan.get('protected_glyph_clip', {}),
        }
        collision_records.append(collision_record)
        if overlaps:
            raise RuntimeError(f'TARGET_OVERLAY_COLLISION_REMAINS_AFTER_CLIP {collision_record}')

    # Re-scan final pixels and enforce one compact connected component per
    # target cell. This rejects OCR boxes that accidentally combine adjacent
    # digits even when their textual label happens to match.
    _, out_labels, out_stats, out_centers, _ = scan_components(
        output, block_size=25, c=11,
        polarity=prepared.get('segmentation_polarity', 'dark_on_light'),
    )
    geometry_records=[]
    color_records=[]
    for plan_index, plan in enumerate(plans):
        g=plan['glyph']; cx=g.cx; cy=g.cy
        nearby=[]
        for lab in range(1,len(out_stats)):
            xx,yy,ww,hh,area=map(int,out_stats[lab])
            ccx,ccy=map(float,out_centers[lab])
            if area>=5 and abs(ccx-cx)<=max(10.0,plan['cell_geometry']['cell_width']) and abs(ccy-cy)<=max(9.0,g.h*0.55):
                nearby.append((abs(ccx-cx),lab,(xx,yy,ww,hh,area)))
        if not nearby:
            raise RuntimeError(f'FINAL_TARGET_COMPONENT_NOT_FOUND target={g.box}')
        nearby.sort(key=lambda q:(q[0],q[2][4]))
        _, lab, box = nearby[0]
        xx,yy,ww,hh,area=box
        max_component_width=float(plan['cell_geometry']['cell_width']+2)
        geometry_record = {'target_box':list(g.box),'output_component_box':[xx,yy,ww,hh],
                           'cell_width':plan['cell_geometry']['cell_width'],
                           'max_component_width':max_component_width}
        shape_report = plan.get('shape_preserving_report')
        if shape_report is not None:
            destination_core = shape_report['destination_core_bbox_xywh']
            expected_top, expected_height = int(destination_core[1]), int(destination_core[3])
            expected_baseline = float(shape_report['common_baseline_y'])
            vertical_error = abs((expected_top+expected_height)-expected_baseline)
            if vertical_error > 0.01 or expected_top != int(shape_report['common_top_y']):
                raise RuntimeError('NATIVE_SHAPE_PRESERVING_FINAL_BASELINE_MISMATCH '
                                   + json.dumps({'target':list(g.box),'geometry':shape_report},ensure_ascii=False))
            geometry_record.update({
                'native_core_bbox_xywh':destination_core,'common_cap_height_px':expected_height,
                'common_top_y':expected_top,'common_baseline_y':expected_baseline,
                'top_edge_error_px':0.0,'baseline_error_px':round(float(vertical_error),6),
                'strict_vertical_tolerance_px':0.01,'vertical_resampling_applied':False,
                'rotation_or_shear_applied':False,
                'strict_vertical_alignment_pass':bool(vertical_error<=0.01),
            })
        geometry_records.append(geometry_record)
        if ww>max_component_width or hh>g.h+3:
            raise RuntimeError(f'FINAL_TARGET_COMPONENT_MERGED_OR_DISTORTED {geometry_records[-1]}')
        # Validate the actual alpha composite, not raw output against opaque
        # foreground BGR. Alpha=250/255 still contains 1.96% of the repaired
        # background; that is expected antialiasing, not a foreground color error.
        x0,y0=plan['origin']; alpha=plan['alpha']
        h0,w0=alpha.shape
        ax0,ay0=max(0,x0),max(0,y0); ax1,ay1=min(source.shape[1],x0+w0),min(source.shape[0],y0+h0)
        a=alpha[ay0-y0:ay1-y0,ax0-x0:ax1-x0]
        overlay_record=overlay_composites[plan_index]
        record_bounds=overlay_record['bounds_xyxy']
        actual_patch=output[record_bounds[1]:record_bounds[3],record_bounds[0]:record_bounds[2]]
        color_audit=audit_overlay_composite(
            overlay_record['background'], actual_patch, a, plan['overlay_color']
        )
        color_records.append({
            'target_box':list(g.box),
            'foreground_source_color_bgr':list(map(int,plan['overlay_color'])),
            **color_audit,
        })

    # Pixel audit: every changed pixel must lie in target repair/claimed glyph
    # regions; donors and all non-target text remain identical to source.
    changed=np.any(output!=original,axis=2)
    allowed=(union>0)|(claim>0)
    outside=int(np.count_nonzero(changed & ~allowed))
    donor_changed=0
    for p in plans:
        d=p['donor']
        if d is None: continue
        x,y,w,h=d.box
        donor_changed+=int(np.count_nonzero(changed[y:y+h,x:x+w]))
    target_changed=[]
    for g in target_glyphs:
        x,y,w,h=g.box
        target_changed.append(int(np.count_nonzero(changed[y:y+h,x:x+w])))
    audit={'changed_pixels':int(np.count_nonzero(changed)),'outside_allowed_pixels':outside,'donor_source_changed_pixels':donor_changed,'target_changed_pixels':target_changed,'all_targets_have_pixels':all(v>0 for v in target_changed),'union_repair_pixels':int(np.count_nonzero(union)),'union_inpaint_passes':1,'component_scan_count':1,'protected_glyph_collision':collision_records,'ignored_background_components':ignored_background_components,'final_target_geometry':geometry_records,'final_target_color':color_records}
    if outside!=0 or donor_changed!=0 or not audit['all_targets_have_pixels']:
        raise RuntimeError(f'PIXEL_AUDIT_FAILED {audit}')

    # Android runs its mandatory final PaddleOCR readback in CanvasApp after
    # the pixel patch is composited. Desktop regression has no APK PaddleOCR,
    # so it must report that gate as pending rather than calling Tesseract or
    # failing before the Android-side strict OCR check can run.
    android_ocr_pending = bool(prepared.get('android_paddleocr_verification', False))
    if android_ocr_pending:
        strict = [{'expected': str(plan['replacement']), 'actual': None, 'pass': None,
                   'reason': 'PENDING_ANDROID_PADDLEOCR_READBACK'} for plan in plans]
        strict_ocr_report = {'method': 'APK_PaddleOCR_external_strict_readback',
                             'status': 'PENDING_ANDROID_PADDLEOCR',
                             'targets': len(plans)}
        strict_ok = True  # CanvasApp performs the mandatory exact-character OCR gate.
    else:
        strict, strict_ocr_report = strict_batch_ocr(output, plans)
        strict_ok = all(x['pass'] for x in strict)
    # Save even on OCR rejection for visual diagnosis, but final pass requires all exact.
    if output_path is not None:
        output_path.parent.mkdir(parents=True,exist_ok=True)
        cv2.imwrite(str(output_path),output)
    rendered_bounds = []
    for plan in plans:
        x0, y0 = plan['origin']
        alpha = plan['alpha']
        visible = alpha > 7
        ys, xs = np.nonzero(visible)
        if len(xs) == 0:
            raise RuntimeError(f'FINAL_TARGET_RENDER_EMPTY label={plan["glyph"].label}')
        bx0, by0 = x0 + int(xs.min()), y0 + int(ys.min())
        bx1, by1 = x0 + int(xs.max()) + 1, y0 + int(ys.max()) + 1
        bx0, by0 = max(0, bx0), max(0, by0)
        bx1, by1 = min(source.shape[1], bx1), min(source.shape[0], by1)
        if bx1 <= bx0 or by1 <= by0:
            raise RuntimeError(f'FINAL_TARGET_RENDER_BOUNDS_INVALID label={plan["glyph"].label}')
        rendered_bounds.append([bx0, by0, bx1 - bx0, by1 - by0])
    render_report_items = []
    for plan, details, bounds in zip(plans, [p['render_report'] for p in plans], rendered_bounds):
        item = dict(details)
        item['target_component_label'] = int(plan['glyph'].label)
        item['rendered_bbox_xywh'] = bounds
        item['render_origin_xy'] = [int(plan['origin'][0]), int(plan['origin'][1])]
        item['render_mode'] = plan['mode']
        render_report_items.append(item)
    shape_preserving_used = bool(shape_preserving_selection is not None)
    final_overlay_colours = {tuple(map(int, plan['overlay_color'])) for plan in plans}
    uniform_foreground_colour = len(final_overlay_colours)==1
    if shape_preserving_used and not uniform_foreground_colour:
        raise RuntimeError('NATIVE_SHAPE_PRESERVING_UNIFORM_FOREGROUND_COLOUR_FAILED '
                           + json.dumps(sorted([list(v) for v in final_overlay_colours])))
    report={
        'algorithm':('gpt_native_shape_preserving_row_colour_translation_v5'
                     if shape_preserving_used else
                     'gpt_independent_reference_v4_native_glyph_local_core_color_alpha_rowfit_strict'),
        'source_file':(source_path.name if source_path is not None else '<android-bitmap>'),'source_sha256':(sha256_file(source_path) if source_path is not None else prepared.get('source_sha256')),'source_size':[source.shape[1],source.shape[0]],
        'component_count':component_count,'scan_count':int(prepared.get('scan_count',1)),
        'target_count':len(target_glyphs),'targets':target_reports,
        'batch_render_strategy': native_mode_reports,
        'shape_preserving_geometry': (
            {
                'method':shape_preserving_selection['method'],
                'common_cap_height_px':int(shape_preserving_selection['common_cap_height_px']),
                'baseline_y':float(shape_preserving_selection['baseline_y']),
                'top_y':int(shape_preserving_selection['top_y']),
                'no_resampling':True,'no_sdf_fallback':True,
                'unique_exact_character_donors':True,
            } if shape_preserving_used else None
        ),
        'uniform_foreground_colour':{
            'pass':bool(uniform_foreground_colour),
            'colours_bgr':[list(map(int,v)) for v in sorted(final_overlay_colours)],
        },
        'color_vote':color_report,'render_modes':[p['mode'] for p in plans],
        'render_reports':render_report_items,
        'alpha_reports':[p['alpha_report'] for p in plans],
        'pixel_audit':audit,'strict_ocr':strict,'strict_ocr_report':strict_ocr_report,
        'pixel_audit_pass': outside==0 and donor_changed==0 and audit['all_targets_have_pixels'],
        'strict_ocr_pending': android_ocr_pending,
        'pass': strict_ok and outside==0 and donor_changed==0 and audit['all_targets_have_pixels'],
    }
    if output_path is not None:
        report_path=output_path.with_suffix('.json')
        report_path.write_text(json.dumps(report,ensure_ascii=False,indent=2),encoding='utf-8')
    if not report['pass']:
        report_path = output_path.with_suffix('.json') if output_path is not None else 'in-memory Android result'
        raise RuntimeError(f'STRICT_FINAL_CHECK_FAILED report={report_path} strict={strict}')
    return output, report


def rejection_probe(source_path: Path, anchors: list[tuple[float,float]], label: str, output_path: Path):
    source=cv2.imread(str(source_path),cv2.IMREAD_COLOR)
    binary,labels,stats,centers,count=scan_components(source)
    records=[]
    annotated=source.copy()
    for i,anchor in enumerate(anchors):
        try:
            d,label_id,box,center=resolve_component(labels,stats,centers,anchor,radius=9)
            records.append({'anchor':list(anchor),'status':'component_found','component_label':label_id,'box':list(box[:4]),'centroid':list(center)})
            x,y,w,h=box[:4]
            cv2.rectangle(annotated,(x-3,y-3),(x+w+3,y+h+3),(0,0,255),2)
            cv2.putText(annotated,'REJECT/REVIEW',(max(0,x-4),max(15,y-6)),cv2.FONT_HERSHEY_SIMPLEX,0.42,(0,0,255),1,cv2.LINE_AA)
        except Exception as e:
            records.append({'anchor':list(anchor),'status':'strict_reject','reason':str(e)})
    output_path.parent.mkdir(parents=True,exist_ok=True)
    cv2.imwrite(str(output_path),annotated)
    return {'case':label,'source':source_path.name,'size':[source.shape[1],source.shape[0]],'components':count,'probe_results':records,'policy':'handwriting not edited unless a single pixel glyph, exact OCR source character and a style-compatible replacement model are all verified'}


# ---------------------------------------------------------------------------
# Android/Chaquopy adapter for the exact v4 reference implementation.
# PaddleOCR supplies only semantic anchors; the complete v4 pixel pipeline is
# responsible for source component mapping, style, donors, background, render,
# geometry and pixel audit. Final OCR is delegated to CanvasApp's PaddleOCR gate.
# ---------------------------------------------------------------------------

def prepare_reference_image_from_android(source: np.ndarray, ocr_hints: list[dict], source_sha256: str,
                                         block_size: int = 25, threshold_c: int = 11):
    if source is None or source.ndim != 3 or source.shape[2] != 3:
        raise RuntimeError('ANDROID_SOURCE_IMAGE_INVALID')
    polarity, polarity_report = infer_selected_text_polarity(source, ocr_hints)
    binary, labels, stats, centers, component_count = scan_components(
        source, block_size=block_size, c=threshold_c, polarity=polarity
    )
    by_label = {}
    selected_failures = []
    for hint in ocr_hints:
        char = str(hint.get('text', ''))
        if len(char) != 1 or not char.isascii() or not char.isalnum():
            continue
        try:
            anchor = tuple(map(float, hint['anchor_xy']))
        except Exception:
            if hint.get('selected', False):
                selected_failures.append(f"SELECTED_OCR_ANCHOR_INVALID id={hint.get('id')}")
            continue
        radius = max(
            ANDROID_MIN_ANCHOR_RADIUS_PX,
            float(hint.get('anchor_radius', ANDROID_MIN_ANCHOR_RADIUS_PX)),
        )
        try:
            _, label, box, center = resolve_component(labels, stats, centers, anchor, radius=radius)
        except RuntimeError as failure:
            if hint.get('selected', False):
                selected_failures.append(f"SELECTED_OCR_COMPONENT_FAILED id={hint.get('id')} text={char!r}: {failure}")
            continue
        x, y, w, h, area = map(int, box)
        confidence = float(hint.get('confidence', 0.0))
        item = Glyph(char, x, y, w, h, int(label), float(center[0]), float(center[1]), confidence)
        previous = by_label.get(int(label))
        priority = (bool(hint.get('selected', False)), confidence)
        previous_priority = (-1, -1.0) if previous is None else (bool(getattr(previous, '_selected', False)), previous.conf)
        if previous is None or priority > previous_priority:
            by_label[int(label)] = item
            item._selected = bool(hint.get('selected', False))
    if selected_failures:
        raise RuntimeError('ANDROID_SELECTED_TARGET_ANCHOR_MAPPING_FAILED: ' + ' | '.join(selected_failures))
    inventory = list(by_label.values())
    inventory.sort(key=lambda g: (g.baseline, g.x, g.label))
    if not inventory:
        raise RuntimeError('ANDROID_OCR_HINT_INVENTORY_EMPTY')
    stroke_cache = {}
    return {
        'source_path': '<android-bitmap>',
        'source_sha256': source_sha256,
        'source': source,
        'binary': binary,
        'labels': labels,
        'stats': stats,
        'centers': centers,
        'component_count': component_count,
        'inventory': inventory,
        'stroke_profiles': stroke_cache,
        'scan_count': 1,
        'segmentation_polarity': polarity,
        'polarity_diagnostics': polarity_report,
        'android_paddleocr_verification': True,
    }


def _android_target_row_groups(targets, prepared):
    labels, stats, centers = prepared['labels'], prepared['stats'], prepared['centers']
    inventory_by_label = {g.label: g for g in prepared['inventory']}
    rows = []
    for request_index, item in enumerate(targets):
        anchor = tuple(map(float, item['anchor']))
        radius = max(
            ANDROID_MIN_ANCHOR_RADIUS_PX,
            float(item.get('radius', ANDROID_MIN_ANCHOR_RADIUS_PX)),
        )
        _, label, box, _ = resolve_component(labels, stats, centers, anchor, radius=radius)
        glyph = inventory_by_label.get(int(label))
        if glyph is None:
            raise RuntimeError(f"ANDROID_TARGET_NOT_IN_OCR_PIXEL_INVENTORY index={request_index} label={label}")
        if glyph.char != str(item['source']):
            raise RuntimeError(f"ANDROID_TARGET_SOURCE_TEXT_MISMATCH index={request_index} expected={item['source']!r} actual={glyph.char!r} bbox={glyph.box}")
        baseline, height = float(glyph.baseline), float(glyph.h)
        group = next((g for g in rows if abs(baseline-g['baseline']) <= 2.2 and abs(height-g['height']) <= 2.0), None)
        if group is None:
            group = {'baseline': baseline, 'height': height, 'items': []}
            rows.append(group)
        local = dict(item)
        local['_request_index'] = request_index
        group['items'].append(local)
    rows.sort(key=lambda g: (g['baseline'], g['height']))
    return rows


def replace_batch_from_android_bytes(encoded_image, requests_json, ocr_hints_json,
                                     block_size=25, threshold_c=11, inpaint_radius=2.0,
                                     font_library_bytes=b''):
    raw = bytes(encoded_image)
    encoded = np.frombuffer(raw, dtype=np.uint8)
    source = cv2.imdecode(encoded, cv2.IMREAD_COLOR)
    if source is None:
        raise RuntimeError('ANDROID_INPUT_IMAGE_DECODE_FAILED')
    requests = json.loads(str(requests_json))
    hints = json.loads(str(ocr_hints_json))
    if not isinstance(requests, list) or not requests:
        raise RuntimeError('ANDROID_BATCH_REQUESTS_EMPTY')
    if not isinstance(hints, list) or not hints:
        raise RuntimeError('ANDROID_OCR_HINTS_EMPTY')
    prepared = prepare_reference_image_from_android(
        source, hints, hashlib.sha256(raw).hexdigest(),
        block_size=int(block_size), threshold_c=int(threshold_c),
    )
    normalized = []
    for index, request in enumerate(requests):
        if not isinstance(request, dict):
            raise RuntimeError(f'ANDROID_BATCH_REQUEST_INVALID index={index}')
        normalized.append({
            'source': str(request.get('source', '')),
            'replacement': str(request.get('replacement', '')),
            'anchor': request.get('target_anchor_xy', request.get('anchor')),
            'radius': max(
                ANDROID_MIN_ANCHOR_RADIUS_PX,
                float(request.get('anchor_radius', ANDROID_MIN_ANCHOR_RADIUS_PX)),
            ),
        })
        if not normalized[-1]['source'] or len(normalized[-1]['source']) != 1:
            raise RuntimeError(f'ANDROID_BATCH_SOURCE_CHARACTER_INVALID index={index}')
        if not normalized[-1]['replacement'] or len(normalized[-1]['replacement']) != 1:
            raise RuntimeError(f'ANDROID_BATCH_REPLACEMENT_CHARACTER_INVALID index={index}')
        if normalized[-1]['anchor'] is None:
            raise RuntimeError(f'ANDROID_BATCH_TARGET_ANCHOR_MISSING index={index}')
    rows = _android_target_row_groups(normalized, prepared)
    merged = source.copy()
    claimed = np.zeros(source.shape[:2], dtype=np.uint8)
    row_reports = []
    archives = []
    target_records = []
    donor_changed_total = 0
    collision_records = []
    repair_pixels_total = 0
    for row_index, row in enumerate(rows):
        row_targets = [{k: v for k, v in item.items() if not k.startswith('_')} for item in row['items']]
        row_image, row_report = replace_batch(None, row_targets, None, prepared=prepared, font_library_bytes=bytes(font_library_bytes or b''))
        diff = np.any(row_image != source, axis=2)
        overlap = int(np.count_nonzero(diff & (claimed > 0)))
        if overlap:
            raise RuntimeError(f'ANDROID_MULT_ROW_EDIT_CONFLICT row={row_index} overlap_pixels={overlap}')
        merged[diff] = row_image[diff]
        claimed[diff] = 255
        audit = row_report['pixel_audit']
        donor_changed_total += int(audit.get('donor_source_changed_pixels', 0))
        repair_pixels_total += int(audit.get('union_repair_pixels', 0))
        collision_records.extend(audit.get('protected_glyph_collision', []))
        render_details = row_report.get('render_reports', [])
        target_details = row_report.get('targets', [])
        if len(render_details) != len(row['items']) or len(target_details) != len(row['items']):
            raise RuntimeError(f'ANDROID_ROW_REPORT_COUNT_MISMATCH row={row_index}')
        for local_index, (item, target_detail, render_detail) in enumerate(zip(row['items'], target_details, render_details)):
            request_index = int(item['_request_index'])
            label = int(target_detail['label'])
            box = list(map(int, target_detail['box']))
            target_area = int(prepared['stats'][label, cv2.CC_STAT_AREA])
            glyph = next((g for g in prepared['inventory'] if g.label == label), None)
            if glyph is None:
                raise RuntimeError(f'ANDROID_ARCHIVE_TARGET_GLYPH_MISSING index={request_index}')
            color, _ = glyph_core_color_vote(source, prepared['labels'], glyph)
            edge_alpha, edge_origin, edge_report = local_background_and_alpha(source, prepared['labels'], glyph, color)
            alpha_u8 = np.clip(np.rint(edge_alpha * 255.0), 0, 255).astype(np.uint8)
            ex, ey = map(int, edge_origin)
            edge_report['crop_xyxy'] = [ex, ey, ex + alpha_u8.shape[1], ey + alpha_u8.shape[0]]
            component = np.ascontiguousarray(component_mask(prepared['labels'], glyph).astype(np.uint8))
            rendered_box = list(map(int, render_detail['rendered_bbox_xywh']))
            donor_box = render_detail.get('donor_selection', {}).get('donor_box')
            if donor_box is None and render_detail.get('single_native_sdf'):
                donor_box = render_detail['single_native_sdf'].get('donor_box')
            archive = {
                'request_index': request_index,
                'target_anchor_xy': [float(glyph.cx), float(glyph.cy)],
                'target_component_label': label,
                'target_bbox_xywh': box[:4],
                'target_area': target_area,
                'replacement': str(item['replacement']),
                'rendered_bbox_xywh': rendered_box,
                'render_mode': str(render_detail.get('render_mode', 'unknown')),
                'donor_bbox_xywh': donor_box,
                'donor_destination_bbox_xywh': rendered_box if donor_box is not None else None,
                'draw7_geometry': None,
                'source_component_mask_base64': __import__('base64').b64encode(component.tobytes()).decode('ascii'),
                'source_edge_alpha_base64': __import__('base64').b64encode(alpha_u8.tobytes()).decode('ascii'),
                'source_alpha_report': edge_report,
            }
            archives.append(archive)
            target_records.append({
                'request_index': request_index,
                'source': str(item['source']),
                'replacement': str(item['replacement']),
                'target_component_label': label,
                'target_bbox_xywh': box[:4],
                'target_anchor_xy': [float(glyph.cx), float(glyph.cy)],
                'rendered_bbox_xywh': rendered_box,
                'render_mode': str(render_detail.get('render_mode', 'unknown')),
                'donor_bbox_xywh': donor_box,
                'render_report': render_detail,
            })
        row_reports.append({
            'row_index': row_index,
            'baseline': row['baseline'],
            'target_count': len(row_targets),
            'status': 'PASS',
            'algorithm': row_report.get('algorithm'),
            'batch_render_strategy': row_report.get('batch_render_strategy', {}),
            'shape_preserving_geometry': row_report.get('shape_preserving_geometry'),
            'uniform_foreground_colour': row_report.get('uniform_foreground_colour'),
            'pixel_audit': audit,
            'targets': target_records[-len(row_targets):],
        })
    archives.sort(key=lambda item: item['request_index'])
    target_records.sort(key=lambda item: item['request_index'])
    if len(archives) != len(normalized):
        raise RuntimeError(f'ANDROID_TARGET_ARCHIVE_TOTAL_MISMATCH expected={len(normalized)} actual={len(archives)}')
    changed = np.any(merged != source, axis=2)
    allowed = np.zeros(source.shape[:2], dtype=bool)
    for archive in archives:
        x, y, w, h = archive['target_bbox_xywh']
        x0, y0, x1, y1 = max(0, x-1), max(0, y-1), min(source.shape[1], x+w+1), min(source.shape[0], y+h+1)
        allowed[y0:y1, x0:x1] = True
        rx, ry, rw, rh = archive['rendered_bbox_xywh']
        allowed[ry:ry+rh, rx:rx+rw] = True
    outside = int(np.count_nonzero(changed & ~allowed))
    target_changes = []
    for archive in archives:
        x, y, w, h = archive['target_bbox_xywh']
        target_changes.append(int(np.count_nonzero(changed[y:y+h, x:x+w])))
    final_audit = {
        'pass': outside == 0 and donor_changed_total == 0 and all(v > 0 for v in target_changes),
        'changed_pixels': int(np.count_nonzero(changed)),
        'outside_allowed_pixels': outside,
        'donor_source_changed_pixels': donor_changed_total,
        'target_changed_pixels': target_changes,
        'all_targets_have_pixels': all(v > 0 for v in target_changes),
        'union_repair_pixels': repair_pixels_total,
        'union_inpaint_passes': len(rows),
        'component_scan_count': 1,
        'protected_glyph_collision': collision_records,
        'row_group_merge_conflicts': 0,
        'final_target_geometry': [
            item for row_report in row_reports
            for item in row_report.get('pixel_audit', {}).get('final_target_geometry', [])
        ],
        'final_target_color': [
            item for row_report in row_reports
            for item in row_report.get('pixel_audit', {}).get('final_target_color', [])
        ],
    }
    if not final_audit['pass']:
        raise RuntimeError('ANDROID_FINAL_PIXEL_AUDIT_FAILED: ' + json.dumps(final_audit, ensure_ascii=False))
    ok, output_png = cv2.imencode('.png', merged)
    if not ok:
        raise RuntimeError('ANDROID_OUTPUT_PNG_ENCODE_FAILED')
    report = {
        'algorithm': (
            'gpt_native_shape_preserving_row_colour_translation_v5'
            if row_reports and all(r.get('shape_preserving_geometry') is not None for r in row_reports)
            else 'gpt_independent_reference_v4_android_port_plus_01_exact_native_5_6'
        ),
        'source_size': [int(source.shape[1]), int(source.shape[0])],
        'source_sha256': prepared['source_sha256'],
        'component_count': int(prepared['component_count']),
        'segmentation': {
            'method': 'adaptive_gaussian_8_connected_components',
            'polarity': prepared.get('segmentation_polarity', 'dark_on_light'),
            'polarity_diagnostics': prepared.get('polarity_diagnostics', {}),
            'threshold_type': ('THRESH_BINARY_INV' if prepared.get('segmentation_polarity', 'dark_on_light') == 'dark_on_light' else 'THRESH_BINARY'),
            'block_size': int(block_size), 'C': int(threshold_c),
            'scan_count': 1, 'connected_components': int(prepared['component_count']),
        },
        'background_repair': {'method': 'Telea', 'radius_px': float(inpaint_radius),
                              'repair_pass_count': len(rows), 'union_mask_pixels': repair_pixels_total},
        'target_count': len(normalized),
        'visual_row_count': len(rows),
        'targets': target_records,
        'row_reports': row_reports,
        'shape_preserving_geometry': (
            row_reports[0].get('shape_preserving_geometry') if len(row_reports)==1
            else [r.get('shape_preserving_geometry') for r in row_reports]
        ),
        'uniform_foreground_colour': (
            row_reports[0].get('uniform_foreground_colour') if len(row_reports)==1
            else [r.get('uniform_foreground_colour') for r in row_reports]
        ),
        'pixel_audit': final_audit,
        'final_pixel_audit': final_audit,
        'strict_ocr': [{'expected': t['replacement'], 'actual': None, 'pass': None,
                        'reason': 'PENDING_ANDROID_PADDLEOCR_READBACK'} for t in normalized],
        'strict_ocr_report': {'method': 'APK_PaddleOCR_external_strict_readback',
                              'status': 'PENDING_ANDROID_PADDLEOCR', 'targets': len(normalized)},
        'strict_ocr_pending': True,
        'pass': final_audit['pass'],
    }
    return {
        'output_png': output_png.tobytes(),
        'report_json': json.dumps(report, ensure_ascii=False),
        'target_geometry_json': json.dumps(archives, ensure_ascii=False),
    }
