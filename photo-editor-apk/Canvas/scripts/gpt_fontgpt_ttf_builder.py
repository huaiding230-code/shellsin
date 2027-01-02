"""Build a smooth single-glyph TrueType candidate from FontGPT pen-walk polygons."""
from __future__ import annotations

import json
from pathlib import Path

from fontTools.fontBuilder import FontBuilder
from fontTools.pens.cu2quPen import Cu2QuPen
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


def _turn_degrees(previous, current, following):
    """Return the absolute direction change at a contour vertex."""
    ax = float(current[0] - previous[0])
    ay = float(current[1] - previous[1])
    bx = float(following[0] - current[0])
    by = float(following[1] - current[1])
    al = (ax * ax + ay * ay) ** 0.5
    bl = (bx * bx + by * by) ** 0.5
    if al < 1e-6 or bl < 1e-6:
        return 0.0
    cosine = max(-1.0, min(1.0, (ax * bx + ay * by) / (al * bl)))
    # 0 degrees is a straight continuation; 180 is a reversal.
    import math
    return math.degrees(math.acos(cosine))


def _smooth_contour_to_pen(pen, polygon, corner_angle_degrees=62.0):
    """Fit smooth cubic spans to polygon samples and convert them to TTF quadratics.

    FontGPT supplies sampled outline vertices, not Bezier handles. Writing each
    vertex with lineTo freezes every sampling turn into the final glyph. Here,
    broad direction changes remain intentional font corners; the spans between
    them are interpolated as Catmull-Rom curves and converted to TrueType's
    quadratic representation. The curve passes through the supplied samples,
    so the glyph's measured extrema and target cell are retained.
    """
    points = []
    for point in polygon:
        p = (float(point[0]), float(point[1]))
        if not points or ((p[0] - points[-1][0]) ** 2 + (p[1] - points[-1][1]) ** 2) > 1e-8:
            points.append(p)
    if len(points) > 1 and (
        (points[0][0] - points[-1][0]) ** 2 +
        (points[0][1] - points[-1][1]) ** 2
    ) <= 1e-8:
        points.pop()
    if len(points) < 3:
        return 0

    n = len(points)
    corners = [
        index for index in range(n)
        if _turn_degrees(points[(index - 1) % n], points[index], points[(index + 1) % n])
        >= float(corner_angle_degrees)
    ]

    def tangent(chain, index):
        if index == 0:
            return (chain[1][0] - chain[0][0], chain[1][1] - chain[0][1])
        if index == len(chain) - 1:
            return (chain[-1][0] - chain[-2][0], chain[-1][1] - chain[-2][1])
        return (
            0.5 * (chain[index + 1][0] - chain[index - 1][0]),
            0.5 * (chain[index + 1][1] - chain[index - 1][1]),
        )

    def emit_segment(curve_pen, p0, p1, m0, m1):
        c1 = (p0[0] + m0[0] / 3.0, p0[1] + m0[1] / 3.0)
        c2 = (p1[0] - m1[0] / 3.0, p1[1] - m1[1] / 3.0)
        dx, dy = p1[0] - p0[0], p1[1] - p0[1]
        length = max(1.0, (dx * dx + dy * dy) ** 0.5)
        cross1 = abs((c1[0] - p0[0]) * dy - (c1[1] - p0[1]) * dx)
        cross2 = abs((c2[0] - p0[0]) * dy - (c2[1] - p0[1]) * dx)
        # Preserve genuine straight stems/terminals as exact lines; only curved
        # spans become Beziers. This also avoids adding unnecessary TTF points.
        if max(cross1, cross2) <= 1e-5 * length * length:
            curve_pen.lineTo(p1)
        else:
            curve_pen.curveTo(c1, c2, p1)

    curve_pen = Cu2QuPen(pen, max_err=0.75, reverse_direction=False)

    if not corners:
        # A fully curved/rounded contour: use cyclic Catmull-Rom tangents.
        start = points[0]
        curve_pen.moveTo(start)
        for index in range(n):
            p0 = points[index]
            p1 = points[(index + 1) % n]
            previous = points[(index - 1) % n]
            following = points[(index + 2) % n]
            m0 = (0.5 * (p1[0] - previous[0]), 0.5 * (p1[1] - previous[1]))
            m1 = (0.5 * (following[0] - p0[0]), 0.5 * (following[1] - p0[1]))
            emit_segment(curve_pen, p0, p1, m0, m1)
        curve_pen.closePath()
        return n

    # Split the closed path at real corners. Each span is smooth internally,
    # while adjacent spans may meet with the original deliberate corner angle.
    corners.sort()
    curve_pen.moveTo(points[corners[0]])
    for corner_position, start_index in enumerate(corners):
        end_index = corners[(corner_position + 1) % len(corners)]
        chain = [points[start_index]]
        cursor = (start_index + 1) % n
        while cursor != end_index:
            chain.append(points[cursor])
            cursor = (cursor + 1) % n
        chain.append(points[end_index])
        for index in range(len(chain) - 1):
            p0, p1 = chain[index], chain[index + 1]
            m0 = tangent(chain, index)
            m1 = tangent(chain, index + 1)
            emit_segment(curve_pen, p0, p1, m0, m1)
    curve_pen.closePath()
    return n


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
        point_count += _smooth_contour_to_pen(pen, polygon)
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
