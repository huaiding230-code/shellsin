// Copyright (c) 2026 PaddlePaddle Authors. All Rights Reserved.
//
// Licensed under the Apache License, Version 2.0 (the "License");
// you may not use this file except in compliance with the License.
// You may obtain a copy of the License at
//
//     http://www.apache.org/licenses/LICENSE-2.0

package com.paddle.ocr.postprocess

import android.graphics.PointF

/**
 * Projects a CTC token's actual time-step center onto the original detector quad.
 *
 * The midpoint of a character's Voronoi cell is a layout boundary, not the
 * character's recognition anchor. Using it as the anchor can shift narrow
 * characters into whitespace or the neighbouring glyph.
 */
object CharacterAnchorGeometry {
    @JvmStatic
    fun atNormalizedStep(
        points: List<PointF>,
        normalizedStep: Float,
        isVertical: Boolean,
    ): PointF {
        require(points.size == 4) { "OCR_CHARACTER_ANCHOR_REQUIRES_QUADRILATERAL" }
        require(normalizedStep.isFinite()) { "OCR_CHARACTER_ANCHOR_STEP_INVALID" }
        val fraction = normalizedStep.coerceIn(0f, 1f)

        fun interpolate(first: PointF, second: PointF): PointF = PointF(
            first.x + (second.x - first.x) * fraction,
            first.y + (second.y - first.y) * fraction,
        )

        val first: PointF
        val second: PointF
        if (isVertical) {
            first = interpolate(points[0], points[3])
            second = interpolate(points[1], points[2])
        } else {
            first = interpolate(points[0], points[1])
            second = interpolate(points[3], points[2])
        }
        return PointF(
            (first.x + second.x) * 0.5f,
            (first.y + second.y) * 0.5f,
        )
    }
}
