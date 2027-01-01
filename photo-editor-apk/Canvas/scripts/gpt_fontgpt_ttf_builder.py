"""Build a single-glyph TrueType candidate from FontGPT even-odd pen-walk polygons."""
from __future__ import annotations

import json
from pathlib import Path

from fontTools.fontBuilder import FontBuilder
from fontTools.pens.ttGlyphPen import TTGlyphPen


def _area(points):
    value = 0.0
    for index, point in enumerate(points):
        nxt = points[(index + 1) % len(points)]
        value += point[0] * nxt[1] - nxt[0] * point[1]
    return value * 0.5


def _contains(point, polygon):
    x, y = point
    inside = False
    previous = polygon[-1]
    for current in polygon:
        x1, y1 = previous
        x2, y2 = current
        if (y1 > y) != (y2 > y):
            cross_x = (x2 - x1) * (y - y1) / ((y2 - y1) or 1e-30) + x1
            if x < cross_x:
                inside = not inside
        previous = current
    return inside


def _winding_depth(index, polygons):
    # An interior contour vertex is inside each of its enclosing contours.
    probe = polygons[index][0]
    return sum(
        1 for other, polygon in enumerate(polygons)
        if other != index and _contains(probe, polygon)
    )


def write_ttf(spec_json: str, output_path: str) -> str:
    spec = json.loads(str(spec_json))
    character = str(spec.get("character", ""))
    if len(character) != 1 or not (0x21 <= ord(character) <= 0x7e):
        raise ValueError("FONTGPT_TTF_CHARACTER_INVALID")
    contours = spec.get("contours")
    if not isinstance(contours, list) or not contours:
        raise ValueError("FONTGPT_TTF_CONTOURS_EMPTY")

    advance = float(spec.get("advance", 0.6))
    if not (0.05 <= advance <= 4.0):
        raise ValueError("FONTGPT_TTF_ADVANCE_INVALID")

    polygons = []
    for contour in contours:
        if not isinstance(contour, list) or len(contour) < 3:
            continue
        points = []
        for pair in contour:
            if not isinstance(pair, (list, tuple)) or len(pair) != 2:
                raise ValueError("FONTGPT_TTF_POINT_SHAPE_INVALID")
            x, y = float(pair[0]), float(pair[1])
            if not (x == x and y == y and abs(x) < 4.0 and abs(y) < 4.0):
                raise ValueError("FONTGPT_TTF_POINT_OUT_OF_RANGE")
            points.append((round(x * 1000), round(-y * 1000)))
        if len(points) >= 3 and _area(points) != 0.0:
            polygons.append(points)
    if not polygons:
        raise ValueError("FONTGPT_TTF_NO_VALID_POLYGONS")

    name = "uni%04X" % ord(character)
    pen = TTGlyphPen(None)
    point_count = 0
    min_x = 0
    for index, polygon in enumerate(polygons):
        # FontGPT polygons use even-odd fill. Convert nested contours to
        # TrueType non-zero winding: outer clockwise, holes counter-clockwise.
        outer = (_winding_depth(index, polygons) % 2) == 0
        signed = _area(polygon)
        if (signed < 0.0) != outer:
            polygon = list(reversed(polygon))
        pen.moveTo(polygon[0])
        for point in polygon[1:]:
            pen.lineTo(point)
        pen.closePath()
        point_count += len(polygon)
        min_x = min(min_x, min(point[0] for point in polygon))
    if point_count < 8:
        raise ValueError("FONTGPT_TTF_TOO_FEW_OUTLINE_POINTS")

    builder = FontBuilder(1000, isTTF=True)
    builder.setupGlyphOrder([".notdef", name])
    builder.setupCharacterMap({ord(character): name})
    builder.setupGlyf({
        ".notdef": TTGlyphPen(None).glyph(),
        name: pen.glyph(),
    })
    builder.setupHorizontalMetrics({
        ".notdef": (2000, 0),
        name: (round(advance * 1000), min_x),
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
    output = Path(output_path)
    output.parent.mkdir(parents=True, exist_ok=True)
    builder.save(str(output))
    if not output.is_file() or output.stat().st_size <= 0:
        raise RuntimeError("FONTGPT_TTF_WRITE_FAILED")
    return str(output)
