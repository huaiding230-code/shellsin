"""TrueType candidate builder for FontGPT v2.6 contour polygons."""
from __future__ import annotations

import json
import math
from pathlib import Path

from fontTools.fontBuilder import FontBuilder
from fontTools.pens.ttGlyphPen import TTGlyphPen


def _signed_area(points):
    return sum(
        points[i][0] * points[(i + 1) % len(points)][1]
        - points[(i + 1) % len(points)][0] * points[i][1]
        for i in range(len(points))
    ) * 0.5


def _inside(point, polygon):
    x, y = point
    inside = False
    previous = polygon[-1]
    for current in polygon:
        x1, y1 = previous
        x2, y2 = current
        if (y1 > y) != (y2 > y):
            crossing = (x2 - x1) * (y - y1) / ((y2 - y1) or 1e-30) + x1
            if x < crossing:
                inside = not inside
        previous = current
    return inside


def _nesting_depth(index, polygons):
    probe = polygons[index][0]
    return sum(
        1 for other, polygon in enumerate(polygons)
        if other != index and _inside(probe, polygon)
    )


def write_ttf(spec_json: str, output_path: str) -> str:
    spec = json.loads(str(spec_json))
    character = str(spec.get("character", ""))
    if len(character) != 1 or not (0x21 <= ord(character) <= 0x7e):
        raise ValueError("FONTGPT_TTF_CHARACTER_INVALID")

    raw_contours = spec.get("contours")
    if not isinstance(raw_contours, list) or not raw_contours:
        raise ValueError("FONTGPT_TTF_CONTOURS_EMPTY")

    advance = float(spec.get("advance", 0.6))
    if not math.isfinite(advance) or not (0.05 <= advance <= 4.0):
        raise ValueError("FONTGPT_TTF_ADVANCE_INVALID")

    polygons = []
    for raw in raw_contours:
        if not isinstance(raw, list) or len(raw) < 3:
            continue
        points = []
        for pair in raw:
            if not isinstance(pair, (list, tuple)) or len(pair) != 2:
                raise ValueError("FONTGPT_TTF_POINT_SHAPE_INVALID")
            x, y = float(pair[0]), float(pair[1])
            if not math.isfinite(x) or not math.isfinite(y) or abs(x) >= 4.0 or abs(y) >= 4.0:
                raise ValueError("FONTGPT_TTF_POINT_OUT_OF_RANGE")
            points.append((round(x * 1000), round(-y * 1000)))
        if len(points) >= 3 and abs(_signed_area(points)) > 0:
            polygons.append(points)

    if not polygons:
        raise ValueError("FONTGPT_TTF_NO_VALID_POLYGONS")

    glyph_name = "uni%04X" % ord(character)
    pen = TTGlyphPen(None)
    point_count = 0
    left_side_bearing = min(min(point[0] for point in polygon) for polygon in polygons)

    for index, polygon in enumerate(polygons):
        # In y-up font coordinates, outer boundaries are clockwise (negative
        # area), holes counter-clockwise (positive area).
        is_outer = (_nesting_depth(index, polygons) % 2) == 0
        want_negative = is_outer
        area = _signed_area(polygon)
        if (area < 0) != want_negative:
            polygon = list(reversed(polygon))
        pen.moveTo(polygon[0])
        for point in polygon[1:]:
            pen.lineTo(point)
        pen.closePath()
        point_count += len(polygon)

    if point_count < 8:
        raise ValueError("FONTGPT_TTF_TOO_FEW_OUTLINE_POINTS")

    empty_glyph = TTGlyphPen(None).glyph()
    candidate_glyph = pen.glyph()
    builder = FontBuilder(1000, isTTF=True)
    builder.setupGlyphOrder([".notdef", glyph_name])
    builder.setupCharacterMap({ord(character): glyph_name})
    builder.setupGlyf({".notdef": empty_glyph, glyph_name: candidate_glyph})
    builder.setupHorizontalMetrics({
        ".notdef": (2000, 0),
        glyph_name: (round(advance * 1000), left_side_bearing),
    })
    builder.setupHorizontalHeader(ascent=1000, descent=-300)
    builder.setupNameTable({
        "familyName": "FontGPT v2.6 Candidate",
        "styleName": "Regular",
        "uniqueFontIdentifier": "FontGPT-v2.6-" + str(ord(character)),
        "fullName": "FontGPT v2.6 Candidate " + character,
        "psName": "FontGPTv26Candidate" + str(ord(character)),
        "version": "Version 2.6",
    })
    builder.setupOS2(
        sTypoAscender=1000,
        sTypoDescender=-300,
        sTypoLineGap=0,
        usWinAscent=1000,
        usWinDescent=300,
    )
    builder.setupPost()
    builder.setupMaxp()

    destination = Path(output_path)
    destination.parent.mkdir(parents=True, exist_ok=True)
    builder.save(str(destination))
    if not destination.is_file() or destination.stat().st_size == 0:
        raise RuntimeError("FONTGPT_TTF_WRITE_FAILED")
    return str(destination)
