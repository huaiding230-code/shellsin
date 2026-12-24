/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import android.graphics.Bitmap
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.Typeface
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import dev.shell.photoeditor.ext.EraserPatch
import dev.shell.photoeditor.models.TextCharacterSnapshot
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

private const val SHAPE_WIDTH = 64
private const val SHAPE_HEIGHT = 48
private const val SHAPE_GLYPH_HEIGHT = 40
private const val MAX_STYLE_REFERENCES = 6

private data class CharacterInkStats(
    val character: OcrCharacterRegion,
    val bounds: IntRect,
    val inkBounds: Rect,
    val color: Color,
    val inkHeight: Float,
    val density: Float,
    val inkPixelCount: Int,
    val edgePixelCount: Int,
    val inkMask: ByteArray,
    val edgeCoverage: ByteArray,
    val inkThreshold: Int,
    val inkPerimeterPx: Float,
    val strokeWidthPx: Float,
    val edgeSoftness: Float,
    val meanEdgeCoverage: Float,
    val meanContrast: Float,
    val backgroundColor: Color,
    val colorStdDev: Float,
    val foregroundLuminance: Float,
    val backgroundLuminance: Float,
    val inkCentroid: Offset,
    val isBold: Boolean,
    val center: Offset,
    val inkBottomCenter: Offset,
    val angleDegrees: Float,
    val boxWidth: Float,
    val boxHeight: Float,
    val silhouette: BooleanArray,
)

private data class TypefaceMatch(
    val family: String,
    val style: Int,
    val similarity: Float,
)

internal data class TextReplacementRenderResult(
    val bitmap: ImageBitmap,
    val snapshots: List<TextCharacterSnapshot>,
)

/**
 * Analyse the target glyph and its nearest unmodified neighbours.
 *
 * Neighbours are found geometrically, not by OCR detection-box ID. This also works when a
 * single text line is split into multiple OCR detection regions. Neighbour pixels are read-only:
 * only [characters] are passed to the background-removal and drawing stages.
 */
internal fun captureTextCharacterSnapshots(
    image: ImageBitmap,
    characters: List<OcrCharacterRegion>,
    referenceCharacters: List<OcrCharacterRegion>,
): List<TextCharacterSnapshot> {
    require(characters.isNotEmpty()) { "No characters selected" }

    val source = image.asAndroidBitmap()
    val allCharacters = (referenceCharacters + characters).distinctBy { it.id }
    // All source glyphs are still intact at this stage, including glyphs selected for replacement.
    // They remain valid style references because snapshots are captured before any inpainting.
    val neighboursById = characters.associate { character ->
        character.id to findNearbyReferenceCharacters(
            target = character,
            allCharacters = allCharacters,
        )
    }
    val requiredIds = characters.mapTo(mutableSetOf()) { it.id } +
        neighboursById.values.flatten().map { it.id }
    val statsById = allCharacters
        .filter { it.id in requiredIds }
        .associate { character -> character.id to analyzeCharacter(source, character) }
    val typefaceSilhouetteCache = mutableMapOf<Triple<String, Int, String>, BooleanArray>()

    return characters.map { character ->
        val target = statsById[character.id]
            ?: error("Selected character statistics are missing")

        val neighbours = neighboursById[character.id].orEmpty()
            .mapNotNull { statsById[it.id] }
        val lineReferences = (neighbours + target).distinctBy { it.character.id }
        val glyphReferences = lineReferences.filter { reference ->
            reference.character.text.any { it.isLetterOrDigit() }
        }
        val styleReferences = glyphReferences.ifEmpty { lineReferences }.ifEmpty { listOf(target) }

        // Use actual neighbouring digits/letters as the shared text style. Punctuation such as
        // ':' must not determine line height from its much shorter ink shape.
        val referenceInkHeight = median(styleReferences.map { it.inkHeight }, target.inkHeight)
        val red = median(
            styleReferences.map { (it.color.toArgb() shr 16) and 0xFF }.map { it.toFloat() },
            (target.color.toArgb() shr 16 and 0xFF).toFloat(),
        )
        val green = median(
            styleReferences.map { (it.color.toArgb() shr 8) and 0xFF }.map { it.toFloat() },
            (target.color.toArgb() shr 8 and 0xFF).toFloat(),
        )
        val blue = median(
            styleReferences.map { it.color.toArgb() and 0xFF }.map { it.toFloat() },
            (target.color.toArgb() and 0xFF).toFloat(),
        )
        val textColor = Color(
            android.graphics.Color.rgb(red.toInt(), green.toInt(), blue.toInt())
        )

        val estimatedBold = median(
            styleReferences.map { if (it.isBold) 1f else 0f },
            if (target.isBold) 1f else 0f,
        ) >= 0.5f
        // Italic is selected only when de-skewed neighbour silhouettes actually match it.
        // Raw top/bottom pixel centroids confuse line rotation with italic slant.
        val fallbackStyle = if (estimatedBold) Typeface.BOLD else Typeface.NORMAL

        // Match actual neighbouring glyph silhouettes against installed Android typefaces.
        // Their labels are known from OCR; this is more reliable than guessing a font from density.
        val typeface = matchTypeface(
            styleReferences,
            fallbackStyle,
            typefaceSilhouetteCache,
        )
        val sizingPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            this.typeface = Typeface.create(typeface.family, typeface.style)
            textSize = 100f
        }
        val zeroBounds = android.graphics.Rect()
        sizingPaint.getTextBounds("0", 0, 1, zeroBounds)
        val zeroHeight = zeroBounds.height().coerceAtLeast(1).toFloat()
        sizingPaint.textSize = 100f * referenceInkHeight.coerceAtLeast(1f) / zeroHeight
        val horizontalScale = median(
            styleReferences.map { reference ->
                val glyphBounds = android.graphics.Rect()
                val glyph = reference.character.text
                sizingPaint.getTextBounds(glyph, 0, glyph.length, glyphBounds)
                reference.inkBounds.width / glyphBounds.width().coerceAtLeast(1).toFloat()
            },
            1f,
        ).coerceIn(0.65f, 1.6f)
        val fontMetrics = sizingPaint.fontMetrics
        val referenceStrokeWidth = median(
            styleReferences.map { it.strokeWidthPx },
            target.strokeWidthPx,
        )

        val groupAngle = median(
            styleReferences.map { it.angleDegrees },
            target.angleDegrees,
        )
        val radians = Math.toRadians(groupAngle.toDouble()).toFloat()
        val baselineAxis = Offset(-sin(radians), cos(radians))
        val targetCenter = target.center
        val baselineProjection = median(
            styleReferences.map {
                it.inkBottomCenter.x * baselineAxis.x +
                    it.inkBottomCenter.y * baselineAxis.y
            },
            target.inkBottomCenter.x * baselineAxis.x +
                target.inkBottomCenter.y * baselineAxis.y,
        )
        val baselineOffset = if (character.isVertical) {
            0f
        } else {
            baselineProjection -
                (targetCenter.x * baselineAxis.x + targetCenter.y * baselineAxis.y)
        }

        // A narrow "1" contributes no narrow width to the replacement. Use neighbour ink width,
        // with the target's character-cell spacing as a hard collision limit.
        val advanceRadians = if (character.isVertical) {
            val points = character.quadrilateral
            atan2(
                (points[3].y - points[0].y).toDouble(),
                (points[3].x - points[0].x).toDouble(),
            ).toFloat()
        } else {
            radians
        }
        val advanceAxis = Offset(cos(advanceRadians), sin(advanceRadians))
        val targetPosition = targetCenter.x * advanceAxis.x + targetCenter.y * advanceAxis.y
        val groupStats = (neighbours + target).distinctBy { it.character.id }
        val orderedPositions = groupStats
            .map { it.center.x * advanceAxis.x + it.center.y * advanceAxis.y }
            .sorted()
        val previousPosition = orderedPositions.filter { it < targetPosition - 1f }.maxOrNull()
        val nextPosition = orderedPositions.filter { it > targetPosition + 1f }.minOrNull()
        val previousGap = previousPosition?.let { targetPosition - it } ?: 0f
        val nextGap = nextPosition?.let { it - targetPosition } ?: 0f
        val nearestGap = listOf(previousGap, nextGap)
            .filter { it > 0f }
            .minOrNull() ?: target.boxWidth

        val neighbourGlyphWidth = median(
            styleReferences.map { it.inkBounds.width },
            target.inkBounds.width,
        )
        val referenceCellWidth = median(
            styleReferences.map { it.boxWidth },
            target.boxWidth,
        )
        val availableCellWidth = if (character.isVertical) {
            referenceCellWidth
        } else {
            min(referenceCellWidth, nearestGap * 0.92f)
        }
        val slotWidth = min(
            neighbourGlyphWidth * 1.08f,
            availableCellWidth,
        ).coerceAtLeast(1f)

        val left = target.bounds.left.coerceIn(0, source.width - 1)
        val top = target.bounds.top.coerceIn(0, source.height - 1)
        val right = target.bounds.right.coerceIn(left + 1, source.width)
        val bottom = target.bounds.bottom.coerceIn(top + 1, source.height)
        val originalCrop = Bitmap.createBitmap(source, left, top, right - left, bottom - top)

        val eraseBounds = if (character.isVertical) {
            replacementEraseBounds(
                character = character,
                originalBounds = IntRect(left, top, right, bottom),
                slotWidth = slotWidth,
                glyphHeight = referenceInkHeight,
                imageWidth = source.width,
                imageHeight = source.height,
            )
        } else {
            val neighbourPositions = neighbours.map {
                it.center.x * advanceAxis.x + it.center.y * advanceAxis.y
            }
            // Use the complete OCR character box, not only high-contrast core pixels.
            // This includes faint antialiased edges and strokes that thresholding can miss.
            val absoluteInkBounds = Rect(
                left = target.bounds.left.toFloat(),
                top = target.bounds.top.toFloat(),
                right = target.bounds.right.toFloat(),
                bottom = target.bounds.bottom.toFloat(),
            )
            replacementEraseBoundsFromBaseline(
                targetCenter = targetCenter,
                advanceAxis = advanceAxis,
                baselineAxis = baselineAxis,
                baselineProjection = baselineProjection,
                neighbourPositions = neighbourPositions,
                fallbackCellWidth = max(slotWidth, target.boxWidth),
                glyphHeight = referenceInkHeight,
                actualInkBounds = absoluteInkBounds,
                imageWidth = source.width,
                imageHeight = source.height,
            )
        }

        TextCharacterSnapshot(
            schemaVersion = 3,
            originalText = character.text,
            sourceImageWidthPx = source.width,
            sourceImageHeightPx = source.height,
            sourceBounds = IntRect(left, top, right, bottom),
            bounds = eraseBounds,
            quadrilateral = character.quadrilateral,
            sourceCenter = target.center,
            cropOffset = IntOffset(left, top),
            cropWidthPx = right - left,
            cropHeightPx = bottom - top,
            originalCrop = originalCrop.asImageBitmap(),
            sourceInkMask = target.inkMask,
            sourceEdgeCoverage = target.edgeCoverage,
            sourceInkThreshold = target.inkThreshold,
            sourceInkBounds = target.inkBounds,
            inkBounds = target.inkBounds,
            sourceInkCentroid = target.inkCentroid,
            sourceInkWidthPx = target.inkBounds.width,
            sourceInkHeightPx = target.inkBounds.height,
            sourceInkPixelCount = target.inkPixelCount,
            sourceEdgePixelCount = target.edgePixelCount,
            sourceInkCoverage = target.density,
            sourceEdgeSoftness = target.edgeSoftness,
            sourceMeanEdgeCoverage = target.meanEdgeCoverage,
            sourceInkPerimeterPx = target.inkPerimeterPx,
            sourceStrokeWidthPx = target.strokeWidthPx,
            sourceInkAspectRatio = target.inkBounds.width /
                target.inkBounds.height.coerceAtLeast(1f),
            sourceTextColor = target.color,
            sourceBackgroundColor = target.backgroundColor,
            textColor = textColor,
            sourceColorStdDev = target.colorStdDev,
            sourceMeanContrast = target.meanContrast,
            sourceForegroundLuminance = target.foregroundLuminance,
            sourceBackgroundLuminance = target.backgroundLuminance,
            sourceCellWidthPx = target.boxWidth,
            sourceCellHeightPx = target.boxHeight,
            slotWidth = slotWidth,
            sourceAdvanceAxis = advanceAxis,
            sourceCrossAxis = baselineAxis,
            sourcePreviousNeighborGapPx = previousGap,
            sourceNextNeighborGapPx = nextGap,
            sourceLineBaselineProjectionPx = baselineProjection,
            baselineOffset = baselineOffset,
            rotationDegrees = groupAngle,
            confidence = character.confidence,
            isVertical = character.isVertical,
            fontFamily = typeface.family,
            typefaceStyle = typeface.style,
            fontMatchScore = typeface.similarity,
            fontSize = referenceInkHeight.coerceAtLeast(1f),
            sourceFontTextSizePx = sizingPaint.textSize,
            sourceFontAscentPx = -fontMetrics.ascent,
            sourceFontDescentPx = fontMetrics.descent,
            horizontalScale = horizontalScale,
            verticalScale = 1f,
            referenceStrokeWidthPx = referenceStrokeWidth,
            rendererText = "",
            rendererTextSizePx = 0f,
            rendererTextScaleXPx = 1f,
            rendererStrokeWidthPx = 0f,
            rendererColor = target.color.toArgb(),
            rendererAlpha = 255,
            rendererBaselinePx = 0f,
            rendererRotationDegrees = groupAngle,
            rendererAntiAlias = true,
            rendererSubpixelText = true,
            rendererDither = true,
            rendererFillAndStroke = false,
            rendererFakeBold = false,
            rendererSkewX = 0f,
        )
    }
}

/**
 * Horizontal text erase cell aligned to the neighbours' measured baseline.
 * Left/right edges stop before the midpoint to untouched adjacent glyphs.
 */
private fun replacementEraseBoundsFromBaseline(
    targetCenter: Offset,
    advanceAxis: Offset,
    baselineAxis: Offset,
    baselineProjection: Float,
    neighbourPositions: List<Float>,
    fallbackCellWidth: Float,
    glyphHeight: Float,
    actualInkBounds: Rect,
    imageWidth: Int,
    imageHeight: Int,
): IntRect {
    val targetPosition =
        targetCenter.x * advanceAxis.x + targetCenter.y * advanceAxis.y
    val previousPosition = neighbourPositions
        .filter { it < targetPosition - 1f }
        .maxOrNull()
    val nextPosition = neighbourPositions
        .filter { it > targetPosition + 1f }
        .minOrNull()

    val fallbackHalf = (fallbackCellWidth / 2f).coerceAtLeast(2f)
    val leftBoundary = previousPosition?.let {
        (it + targetPosition) / 2f + 1.25f
    } ?: (targetPosition - fallbackHalf)
    val rightBoundary = nextPosition?.let {
        (it + targetPosition) / 2f - 1.25f
    } ?: (targetPosition + fallbackHalf)

    val safeLeft: Float
    val safeRight: Float
    if (rightBoundary > leftBoundary) {
        safeLeft = leftBoundary
        safeRight = rightBoundary
    } else {
        safeLeft = targetPosition - fallbackHalf
        safeRight = targetPosition + fallbackHalf
    }

    // Use the neighbour baseline for the bottom edge instead of centring the mask on an OCR box.
    // A small one-sided margin clears antialiased descenders without expanding into the next row.
    val topProjection = baselineProjection - glyphHeight.coerceAtLeast(1f) - 3f
    val bottomProjection = baselineProjection + 4f

    val inkCorners = listOf(
        Offset(actualInkBounds.left, actualInkBounds.top),
        Offset(actualInkBounds.right, actualInkBounds.top),
        Offset(actualInkBounds.right, actualInkBounds.bottom),
        Offset(actualInkBounds.left, actualInkBounds.bottom),
    )
    val inkAlong = inkCorners.map {
        it.x * advanceAxis.x + it.y * advanceAxis.y
    }
    val inkCross = inkCorners.map {
        it.x * baselineAxis.x + it.y * baselineAxis.y
    }

    val leftLimit = previousPosition?.let { (it + targetPosition) / 2f + 0.75f }
        ?: Float.NEGATIVE_INFINITY
    val rightLimit = nextPosition?.let { (it + targetPosition) / 2f - 0.75f }
        ?: Float.POSITIVE_INFINITY
    // OCR character boxes may exclude low-contrast antialiasing and outer stroke pixels.
    // Add a small font-relative guard band, while retaining the midpoint limits to neighbours.
    val eraseMargin = max(3f, glyphHeight.coerceAtLeast(1f) * 0.10f)
    val eraseLeft = min(safeLeft, (inkAlong.minOrNull() ?: safeLeft) - eraseMargin)
        .coerceAtLeast(leftLimit)
    val eraseRight = max(safeRight, (inkAlong.maxOrNull() ?: safeRight) + eraseMargin)
        .coerceAtMost(rightLimit)

    // Extend the mask by one complete glyph height above AND below the OCR glyph.
    val verticalExpansion = glyphHeight.coerceAtLeast(1f)
    val crossTop = min(
        topProjection,
        (inkCross.minOrNull() ?: topProjection) - verticalExpansion,
    )
    val crossBottom = max(
        bottomProjection,
        (inkCross.maxOrNull() ?: bottomProjection) + verticalExpansion,
    )

    val finalLeft = if (eraseRight > eraseLeft) eraseLeft else safeLeft
    val finalRight = if (eraseRight > eraseLeft) eraseRight else safeRight
    val corners = listOf(
        Offset(finalLeft, crossTop),
        Offset(finalRight, crossTop),
        Offset(finalRight, crossBottom),
        Offset(finalLeft, crossBottom),
    ).map { (along, across) ->
        Offset(
            advanceAxis.x * along + baselineAxis.x * across,
            advanceAxis.y * along + baselineAxis.y * across,
        )
    }

    val left = kotlin.math.floor(corners.minOf { it.x }).toInt().coerceIn(0, imageWidth - 1)
    val top = kotlin.math.floor(corners.minOf { it.y }).toInt().coerceIn(0, imageHeight - 1)
    val right = kotlin.math.ceil(corners.maxOf { it.x }).toInt().coerceIn(left + 1, imageWidth)
    val bottom = kotlin.math.ceil(corners.maxOf { it.y }).toInt().coerceIn(top + 1, imageHeight)
    return IntRect(left, top, right, bottom)
}

/**
 * Build a character-cell mask from the neighbouring glyph measurements. It can widen a narrow
 * OCR box (for example the digit 1) enough to clear the replacement's footprint, while keeping
 * the opposite edge inside the midpoint to the untouched neighbour.
 */
private fun replacementEraseBounds(
    character: OcrCharacterRegion,
    originalBounds: IntRect,
    slotWidth: Float,
    glyphHeight: Float,
    imageWidth: Int,
    imageHeight: Int,
): IntRect {
    val points = character.quadrilateral
    val center = centerOf(points)
    val advanceVector = if (character.isVertical) {
        Offset(points[3].x - points[0].x, points[3].y - points[0].y)
    } else {
        Offset(points[1].x - points[0].x, points[1].y - points[0].y)
    }
    val advanceLength = hypot(advanceVector.x, advanceVector.y).coerceAtLeast(1f)
    val advanceAxis = Offset(advanceVector.x / advanceLength, advanceVector.y / advanceLength)
    val crossVector = if (character.isVertical) {
        Offset(points[1].x - points[0].x, points[1].y - points[0].y)
    } else {
        Offset(points[3].x - points[0].x, points[3].y - points[0].y)
    }
    val crossLength = hypot(crossVector.x, crossVector.y).coerceAtLeast(1f)
    val crossAxis = if (character.isVertical) {
        Offset(advanceAxis.y, -advanceAxis.x)
    } else {
        Offset(-advanceAxis.y, advanceAxis.x)
    }

    val eraseMargin = max(3f, min(slotWidth, glyphHeight).coerceAtLeast(1f) * 0.10f)
    val halfAdvance = if (character.isVertical) {
        max(advanceLength / 2f, glyphHeight / 2f) + glyphHeight + eraseMargin
    } else {
        max(advanceLength / 2f, slotWidth / 2f) + eraseMargin
    }
    val halfCross = if (character.isVertical) {
        max(crossLength / 2f, slotWidth / 2f) + eraseMargin
    } else {
        max(crossLength / 2f, glyphHeight / 2f) + glyphHeight + eraseMargin
    }

    val corners = listOf(
        Offset(
            center.x - advanceAxis.x * halfAdvance - crossAxis.x * halfCross,
            center.y - advanceAxis.y * halfAdvance - crossAxis.y * halfCross,
        ),
        Offset(
            center.x + advanceAxis.x * halfAdvance - crossAxis.x * halfCross,
            center.y + advanceAxis.y * halfAdvance - crossAxis.y * halfCross,
        ),
        Offset(
            center.x + advanceAxis.x * halfAdvance + crossAxis.x * halfCross,
            center.y + advanceAxis.y * halfAdvance + crossAxis.y * halfCross,
        ),
        Offset(
            center.x - advanceAxis.x * halfAdvance + crossAxis.x * halfCross,
            center.y - advanceAxis.y * halfAdvance + crossAxis.y * halfCross,
        ),
    )
    val left = kotlin.math.floor(minOf(corners.minOf { it.x }, originalBounds.left.toFloat()))
        .toInt().coerceIn(0, imageWidth - 1)
    val top = kotlin.math.floor(minOf(corners.minOf { it.y }, originalBounds.top.toFloat()))
        .toInt().coerceIn(0, imageHeight - 1)
    val right = kotlin.math.ceil(maxOf(corners.maxOf { it.x }, originalBounds.right.toFloat()))
        .toInt().coerceIn(left + 1, imageWidth)
    val bottom = kotlin.math.ceil(maxOf(corners.maxOf { it.y }, originalBounds.bottom.toFloat()))
        .toInt().coerceIn(top + 1, imageHeight)
    return IntRect(left, top, right, bottom)
}

/**
 * Find close glyphs on the same visual line/column even if OCR split them into different regions.
 * The nearest few are enough to estimate type style while avoiding unrelated distant text.
 */
private fun findNearbyReferenceCharacters(
    target: OcrCharacterRegion,
    allCharacters: List<OcrCharacterRegion>,
): List<OcrCharacterRegion> {
    val points = target.quadrilateral
    if (points.size != 4) return emptyList()

    val advanceVector = if (target.isVertical) {
        Offset(points[3].x - points[0].x, points[3].y - points[0].y)
    } else {
        Offset(points[1].x - points[0].x, points[1].y - points[0].y)
    }
    val advanceLength = hypot(advanceVector.x, advanceVector.y).coerceAtLeast(1f)
    val advanceAxis = Offset(advanceVector.x / advanceLength, advanceVector.y / advanceLength)
    val baselineAxis = if (target.isVertical) {
        Offset(advanceAxis.y, -advanceAxis.x)
    } else {
        Offset(-advanceAxis.y, advanceAxis.x)
    }
    val targetCenter = centerOf(points)
    val targetCrossSize = if (target.isVertical) {
        distance(points[0], points[1])
    } else {
        distance(points[0], points[3])
    }.coerceAtLeast(1f)

    return allCharacters.asSequence()
        .filter { it.id != target.id && it.isVertical == target.isVertical }
        .mapNotNull { candidate ->
            if (candidate.quadrilateral.size != 4) return@mapNotNull null
            val candidatePoints = candidate.quadrilateral
            val candidateAdvance = if (candidate.isVertical) {
                Offset(
                    candidatePoints[3].x - candidatePoints[0].x,
                    candidatePoints[3].y - candidatePoints[0].y,
                )
            } else {
                Offset(
                    candidatePoints[1].x - candidatePoints[0].x,
                    candidatePoints[1].y - candidatePoints[0].y,
                )
            }
            val candidateLength = hypot(candidateAdvance.x, candidateAdvance.y)
                .coerceAtLeast(1f)
            val candidateAxis = Offset(
                candidateAdvance.x / candidateLength,
                candidateAdvance.y / candidateLength,
            )
            val directionAgreement = candidateAxis.x * advanceAxis.x +
                candidateAxis.y * advanceAxis.y
            if (directionAgreement < 0.75f) return@mapNotNull null

            val candidateCenter = centerOf(candidatePoints)
            val delta = Offset(
                candidateCenter.x - targetCenter.x,
                candidateCenter.y - targetCenter.y,
            )
            val along = abs(delta.x * advanceAxis.x + delta.y * advanceAxis.y)
            val across = abs(delta.x * baselineAxis.x + delta.y * baselineAxis.y)
            val candidateCrossSize = if (candidate.isVertical) {
                distance(candidatePoints[0], candidatePoints[1])
            } else {
                distance(candidatePoints[0], candidatePoints[3])
            }.coerceAtLeast(1f)
            val lineTolerance = max(6f, (targetCrossSize + candidateCrossSize) * 0.42f)
            val maxNeighbourDistance = max(advanceLength, candidateLength) * 5.5f

            if (along <= 1f || along > maxNeighbourDistance || across > lineTolerance) {
                null
            } else {
                val score = along / max(advanceLength, candidateLength) +
                    across / lineTolerance
                candidate to score
            }
        }
        .sortedBy { it.second }
        .take(MAX_STYLE_REFERENCES)
        .map { it.first }
        .toList()
}

private fun analyzeCharacter(
    source: Bitmap,
    character: OcrCharacterRegion,
): CharacterInkStats {
    require(character.quadrilateral.size == 4) { "Invalid character quadrilateral" }
    val bounds = character.bounds
    val left = bounds.left.coerceIn(0, source.width - 1)
    val top = bounds.top.coerceIn(0, source.height - 1)
    val right = bounds.right.coerceIn(left + 1, source.width)
    val bottom = bounds.bottom.coerceIn(top + 1, source.height)
    val width = right - left
    val height = bottom - top
    val crop = Bitmap.createBitmap(source, left, top, width, height)

    try {
        val pixels = IntArray(width * height)
        crop.getPixels(pixels, 0, width, 0, 0, width, height)

        val border = ArrayList<Int>()
        val borderX = max(1, width / 10)
        val borderY = max(1, height / 10)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (x < borderX || y < borderY ||
                    x >= width - borderX || y >= height - borderY
                ) {
                    border += pixels[y * width + x]
                }
            }
        }

        fun medianChannel(selector: (Int) -> Int): Int {
            val values = border.map(selector)
            return median(values.map { it.toFloat() }, 255f).toInt()
        }

        val backgroundRed = medianChannel { (it ushr 16) and 0xFF }
        val backgroundGreen = medianChannel { (it ushr 8) and 0xFF }
        val backgroundBlue = medianChannel { it and 0xFF }
        val backgroundColor = Color(
            android.graphics.Color.rgb(backgroundRed, backgroundGreen, backgroundBlue)
        )
        fun luminance(red: Int, green: Int, blue: Int): Float =
            (0.2126f * red + 0.7152f * green + 0.0722f * blue) / 255f
        val backgroundLuminance = luminance(backgroundRed, backgroundGreen, backgroundBlue)

        val contrasts = IntArray(pixels.size)
        for (index in pixels.indices) {
            val pixel = pixels[index]
            val red = ((pixel ushr 16) and 0xFF) - backgroundRed
            val green = ((pixel ushr 8) and 0xFF) - backgroundGreen
            val blue = (pixel and 0xFF) - backgroundBlue
            contrasts[index] = red * red + green * green + blue * blue
        }

        val sortedContrasts = contrasts.sorted()
        val threshold = max(
            28 * 28,
            if (sortedContrasts.isEmpty()) 0
            else sortedContrasts[
                (sortedContrasts.size * 0.58f).toInt().coerceIn(0, sortedContrasts.lastIndex)
            ],
        )

        var inkLeft = width
        var inkTop = height
        var inkRight = -1
        var inkBottom = -1
        val inkPixels = ArrayList<Int>()

        for (index in pixels.indices) {
            if (contrasts[index] >= threshold) {
                val x = index % width
                val y = index / width
                inkLeft = min(inkLeft, x)
                inkTop = min(inkTop, y)
                inkRight = max(inkRight, x)
                inkBottom = max(inkBottom, y)
                inkPixels += pixels[index]
            }
        }

        val hasInk = inkRight >= inkLeft && inkBottom >= inkTop
        val inkBounds = if (hasInk) {
            Rect(
                left = inkLeft.toFloat(),
                top = inkTop.toFloat(),
                right = (inkRight + 1).toFloat(),
                bottom = (inkBottom + 1).toFloat(),
            )
        } else {
            Rect(0f, 0f, width.toFloat(), height.toFloat())
        }

        val strongestCount = max(1, inkPixels.size / 3)
        val strongest = inkPixels.sortedByDescending { pixel ->
            val red = ((pixel ushr 16) and 0xFF) - backgroundRed
            val green = ((pixel ushr 8) and 0xFF) - backgroundGreen
            val blue = (pixel and 0xFF) - backgroundBlue
            red * red + green * green + blue * blue
        }.take(strongestCount)
        val color = if (strongest.isEmpty()) {
            Color.Black
        } else {
            val red = strongest.map { (it ushr 16) and 0xFF }.average().toInt()
            val green = strongest.map { (it ushr 8) and 0xFF }.average().toInt()
            val blue = strongest.map { it and 0xFF }.average().toInt()
            Color(android.graphics.Color.rgb(red, green, blue))
        }

        val inkWidth = inkBounds.width.coerceAtLeast(1f)
        val inkHeight = inkBounds.height.coerceAtLeast(1f)
        val inkPixelCount = inkPixels.size
        val density = inkPixelCount.toFloat() / (inkWidth * inkHeight).coerceAtLeast(1f)
        val inkMask = ByteArray(contrasts.size) { index ->
            if (contrasts[index] >= threshold) 0xFF.toByte() else 0
        }
        val meanContrast = contrasts.asSequence()
            .filter { it >= threshold }
            .map { sqrt(it.toFloat()) }
            .average()
            .takeIf { it.isFinite() }?.toFloat() ?: 0f
        val edgeSoftThreshold = max(28 * 28, (threshold * 0.20f).toInt())
        val edgePixelCount = contrasts.count { it >= edgeSoftThreshold && it < threshold }
        val edgeCoverage = ByteArray(contrasts.size) { index ->
            val contrast = contrasts[index]
            if (contrast < edgeSoftThreshold) {
                0
            } else {
                (sqrt(contrast.toFloat()) / meanContrast.coerceAtLeast(1f) * 255f)
                    .roundToInt().coerceIn(0, 255).toByte()
            }
        }
        val meanEdgeCoverage = edgeCoverage.asSequence()
            .map { it.toInt() and 0xFF }
            .filter { it > 0 }
            .average().takeIf { it.isFinite() }?.toFloat() ?: 0f
        var weightedX = 0f
        var weightedY = 0f
        var centroidWeight = 0f
        for (index in contrasts.indices) {
            if (contrasts[index] < threshold) continue
            val weight = sqrt(contrasts[index].toFloat())
            weightedX += (index % width + 0.5f) * weight
            weightedY += (index / width + 0.5f) * weight
            centroidWeight += weight
        }
        val inkCentroid = if (centroidWeight > 0f) {
            Offset(weightedX / centroidWeight, weightedY / centroidWeight)
        } else {
            Offset(width / 2f, height / 2f)
        }

        // Estimate mean stroke thickness from the solid mask's area/perimeter ratio.
        var perimeter = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * width + x
                if (contrasts[index] < threshold) continue
                if (x == 0 || contrasts[index - 1] < threshold) perimeter++
                if (x == width - 1 || contrasts[index + 1] < threshold) perimeter++
                if (y == 0 || contrasts[index - width] < threshold) perimeter++
                if (y == height - 1 || contrasts[index + width] < threshold) perimeter++
            }
        }
        val inkPerimeterPx = perimeter.toFloat()
        val strokeWidthPx = if (perimeter > 0) {
            (2f * inkPixelCount / perimeter).coerceAtLeast(0.5f)
        } else {
            min(inkWidth, inkHeight).coerceAtLeast(0.5f)
        }
        val edgeSoftness = edgePixelCount.toFloat() /
            (edgePixelCount + inkPixelCount).coerceAtLeast(1)
        val foregroundLuminance = luminance(
            (color.toArgb() shr 16) and 0xFF,
            (color.toArgb() shr 8) and 0xFF,
            color.toArgb() and 0xFF,
        )
        val colorStdDev = if (strongest.isEmpty()) 0f else {
            val meanR = strongest.map { (it shr 16) and 0xFF }.average()
            val meanG = strongest.map { (it shr 8) and 0xFF }.average()
            val meanB = strongest.map { it and 0xFF }.average()
            val variance = strongest.map { pixel ->
                val dr = ((pixel shr 16) and 0xFF) - meanR
                val dg = ((pixel shr 8) and 0xFF) - meanG
                val db = (pixel and 0xFF) - meanB
                (dr * dr + dg * dg + db * db) / 3.0
            }.average()
            sqrt(variance).toFloat()
        }

        val silhouette = buildObservedSilhouette(
            contrasts = contrasts,
            threshold = threshold,
            width = width,
            originX = left,
            originY = top,
            character = character,
        )

        val points = character.quadrilateral
        val angle = Math.toDegrees(
            atan2(
                (points[1].y - points[0].y).toDouble(),
                (points[1].x - points[0].x).toDouble(),
            )
        ).toFloat()
        val center = centerOf(points)
        val bottomX = if (hasInk) {
            var bottomSum = 0f
            var bottomCount = 0
            for (x in inkLeft..inkRight) {
                if (contrasts[inkBottom * width + x] >= threshold) {
                    bottomSum += x + 0.5f
                    bottomCount++
                }
            }
            if (bottomCount > 0) bottomSum / bottomCount
            else (inkLeft + inkRight + 1) / 2f
        } else {
            width / 2f
        }
        val inkBottomCenter = Offset(
            left + bottomX,
            top + if (hasInk) inkBottom + 0.5f else height.toFloat(),
        )
        val boxWidth = distance(points[0], points[1]).coerceAtLeast(1f)

        return CharacterInkStats(
            character = character,
            bounds = IntRect(left, top, right, bottom),
            inkBounds = inkBounds,
            color = color,
            inkHeight = inkHeight,
            density = density,
            inkPixelCount = inkPixelCount,
            edgePixelCount = edgePixelCount,
            inkMask = inkMask,
            edgeCoverage = edgeCoverage,
            inkThreshold = threshold,
            inkPerimeterPx = inkPerimeterPx,
            strokeWidthPx = strokeWidthPx,
            edgeSoftness = edgeSoftness,
            meanEdgeCoverage = meanEdgeCoverage,
            meanContrast = meanContrast,
            backgroundColor = backgroundColor,
            colorStdDev = colorStdDev,
            foregroundLuminance = foregroundLuminance,
            backgroundLuminance = backgroundLuminance,
            inkCentroid = inkCentroid,
            isBold = density >= 0.20f,
            center = center,
            inkBottomCenter = inkBottomCenter,
            angleDegrees = angle,
            boxWidth = boxWidth,
            boxHeight = distance(points[0], points[3]).coerceAtLeast(1f),
            silhouette = silhouette,
        )
    } finally {
        crop.recycle()
    }
}

/** Normalise observed glyph height, retaining its width-to-height ratio for font comparison. */
private fun buildObservedSilhouette(
    contrasts: IntArray,
    threshold: Int,
    width: Int,
    originX: Int,
    originY: Int,
    character: OcrCharacterRegion,
): BooleanArray {
    val output = BooleanArray(SHAPE_WIDTH * SHAPE_HEIGHT)
    val quad = character.quadrilateral
    if (quad.size != 4) return output

    // Rotate the observed pixels back to the glyph's local baseline before font comparison.
    // This removes page/photo tilt while preserving true italic slant within each glyph.
    val center = centerOf(quad)
    val angle = atan2(
        (quad[1].y - quad[0].y).toDouble(),
        (quad[1].x - quad[0].x).toDouble(),
    ).toFloat()
    val cosine = cos(angle)
    val sine = sin(angle)

    val coordinates = ArrayList<Pair<Float, Float>>()
    var minX = Float.POSITIVE_INFINITY
    var minY = Float.POSITIVE_INFINITY
    var maxX = Float.NEGATIVE_INFINITY
    var maxY = Float.NEGATIVE_INFINITY

    for (index in contrasts.indices) {
        if (contrasts[index] < threshold) continue
        val x = index % width
        val y = index / width
        val dx = originX + x + 0.5f - center.x
        val dy = originY + y + 0.5f - center.y
        val localX = dx * cosine + dy * sine
        val localY = -dx * sine + dy * cosine
        coordinates += localX to localY
        minX = min(minX, localX)
        minY = min(minY, localY)
        maxX = max(maxX, localX)
        maxY = max(maxY, localY)
    }

    if (coordinates.isEmpty()) return output

    val inkWidth = (maxX - minX).coerceAtLeast(1f)
    val inkHeight = (maxY - minY).coerceAtLeast(1f)
    val scale = min(
        56f / inkWidth,
        SHAPE_GLYPH_HEIGHT.toFloat() / inkHeight,
    )
    val scaledWidth = (inkWidth * scale).roundToInt().coerceAtLeast(1)
    val scaledHeight = (inkHeight * scale).roundToInt().coerceAtLeast(1)
    val offsetX = (SHAPE_WIDTH - scaledWidth) / 2
    val offsetY = (SHAPE_HEIGHT - scaledHeight) / 2

    coordinates.forEach { (x, y) ->
        val outX = (offsetX + (x - minX) * scale)
            .toInt().coerceIn(0, SHAPE_WIDTH - 1)
        val outY = (offsetY + (y - minY) * scale)
            .toInt().coerceIn(0, SHAPE_HEIGHT - 1)
        output[outY * SHAPE_WIDTH + outX] = true
    }
    return output
}
/**
 * Find the closest installed system typeface by comparing rendered known neighbours with their
 * actual pixel silhouettes. The new glyph then uses that same family and weight.
 */
private fun matchTypeface(
    references: List<CharacterInkStats>,
    fallbackStyle: Int,
    silhouetteCache: MutableMap<Triple<String, Int, String>, BooleanArray>,
): TypefaceMatch {
    val usableReferences = references.filter {
        it.character.text.isNotBlank() && it.silhouette.any { pixel -> pixel }
    }
    if (usableReferences.isEmpty()) return TypefaceMatch("sans-serif", fallbackStyle, 0f)

    val families = listOf(
        "sans-serif",
        "sans-serif-condensed",
        "sans-serif-light",
        "sans-serif-medium",
        "sans-serif-black",
        "serif",
        "monospace",
        "casual",
        "sans-serif-smallcaps",
        "sans-serif-thin",
    )
    val styles = listOf(Typeface.NORMAL, Typeface.BOLD)

    var best = TypefaceMatch("sans-serif", fallbackStyle, 0f)
    var bestScore = Float.NEGATIVE_INFINITY

    for (family in families) {
        for (style in styles) {
            var score = 0f
            var used = 0
            for (reference in usableReferences) {
                val cacheKey = Triple(family, style, reference.character.text)
                val candidate = silhouetteCache.getOrPut(cacheKey) {
                    renderTypefaceSilhouette(
                        text = reference.character.text,
                        family = family,
                        style = style,
                    )
                }
                score += silhouetteSimilarity(reference.silhouette, candidate)
                used++
            }
            if (used > 0) {
                score /= used
                if (score > bestScore) {
                    bestScore = score
                    best = TypefaceMatch(family, style, score)
                }
            }
        }
    }
    return best
}

private fun renderTypefaceSilhouette(
    text: String,
    family: String,
    style: Int,
): BooleanArray {
    val bitmap = Bitmap.createBitmap(SHAPE_WIDTH, SHAPE_HEIGHT, Bitmap.Config.ARGB_8888)
    try {
        val canvas = AndroidCanvas(bitmap)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            color = android.graphics.Color.WHITE
            typeface = Typeface.create(family, style)
            textSize = 100f
        }
        val bounds = android.graphics.Rect()
        paint.getTextBounds(text, 0, text.length, bounds)
        if (bounds.height() <= 0) return BooleanArray(SHAPE_WIDTH * SHAPE_HEIGHT)

        val scale = min(
            SHAPE_GLYPH_HEIGHT.toFloat() / bounds.height().toFloat(),
            56f / bounds.width().coerceAtLeast(1).toFloat(),
        )
        paint.textSize *= scale
        paint.getTextBounds(text, 0, text.length, bounds)
        val x = SHAPE_WIDTH / 2f - bounds.exactCenterX()
        val baseline = SHAPE_HEIGHT / 2f - bounds.exactCenterY()
        canvas.drawText(text, x, baseline, paint)

        val pixels = IntArray(SHAPE_WIDTH * SHAPE_HEIGHT)
        bitmap.getPixels(pixels, 0, SHAPE_WIDTH, 0, 0, SHAPE_WIDTH, SHAPE_HEIGHT)
        return BooleanArray(pixels.size) { index ->
            ((pixels[index] ushr 24) and 0xFF) > 48
        }
    } finally {
        bitmap.recycle()
    }
}

private fun silhouetteSimilarity(first: BooleanArray, second: BooleanArray): Float {
    var intersection = 0
    var union = 0
    for (index in first.indices) {
        if (first[index] || second[index]) {
            union++
            if (first[index] && second[index]) intersection++
        }
    }
    return if (union == 0) 0f else intersection.toFloat() / union.toFloat()
}

private fun centerOf(points: List<Offset>): Offset = Offset(
    points.map { it.x }.average().toFloat(),
    points.map { it.y }.average().toFloat(),
)

private fun distance(first: Offset, second: Offset): Float =
    hypot(second.x - first.x, second.y - first.y)

private fun median(values: List<Float>, fallback: Float): Float {
    if (values.isEmpty()) return fallback
    val sorted = values.sorted()
    val middle = sorted.size / 2
    return if (sorted.size % 2 == 0) {
        (sorted[middle - 1] + sorted[middle]) / 2f
    } else {
        sorted[middle]
    }
}

/**
 * Draw only selected replacements. The old glyph's width is not used as the new glyph width.
 * Background restoration remains restricted to the selected character rectangles.
 */
internal fun renderTextReplacementPatch(
    repaired: EraserPatch,
    snapshots: List<TextCharacterSnapshot>,
    replacements: List<String>,
): TextReplacementRenderResult {
    require(snapshots.isNotEmpty() && snapshots.size == replacements.size) {
        "Replacement character count does not match the selection"
    }

    val patchSource = repaired.bitmap.asAndroidBitmap()
    val output = patchSource.copy(Bitmap.Config.ARGB_8888, true)
        ?: throw IllegalStateException("Could not create replacement patch")
    val canvas = AndroidCanvas(output)
    val renderedSnapshots = mutableListOf<TextCharacterSnapshot>()

    snapshots.zip(replacements).forEach { (snapshot, replacement) ->
        val quad = snapshot.quadrilateral
        val centerX = quad.map { it.x }.average().toFloat() - repaired.offset.x
        val centerY = quad.map { it.y }.average().toFloat() - repaired.offset.y

        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            // Use the exact per-character source color captured before the background is erased.
            color = snapshot.sourceTextColor.toArgb()
            typeface = Typeface.create(snapshot.fontFamily, snapshot.typefaceStyle)
            textAlign = Paint.Align.CENTER
            isDither = true
            isAntiAlias = true
            textSize = 100f
        }

        // All replacement glyphs use the same line-derived em height. Punctuation is not
        // measured against its own short ink bounds, so ':' cannot inflate the font size.
        val referenceBounds = android.graphics.Rect()
        paint.getTextBounds("0", 0, 1, referenceBounds)
        val referenceHeight = referenceBounds.height().coerceAtLeast(1).toFloat()
        paint.textSize = 100f * snapshot.fontSize.coerceAtLeast(1f) / referenceHeight
        paint.textScaleX = snapshot.horizontalScale.coerceIn(0.65f, 1.6f)

        // Match the recorded source stroke profile by adding only the missing outline thickness.
        // The original pixel coverage/edge metrics remain in the snapshot; antialiasing stays on
        // so the replacement is rasterized cleanly at the source image's pixel resolution.
        val measuredStrokeWidth = estimateAverageStrokeWidth(paint)
        val additionalStroke =
            ((snapshot.referenceStrokeWidthPx - measuredStrokeWidth) / 2f).coerceAtLeast(0f)
        if (additionalStroke > 0.08f) {
            paint.style = Paint.Style.FILL_AND_STROKE
            paint.strokeWidth = additionalStroke
        }

        // Width fitting changes horizontal scale only. It never reduces textSize and therefore
        // cannot make one replacement digit shorter than the others.
        val maximumWidth = snapshot.slotWidth.coerceAtLeast(1f) * 0.96f
        val measuredWidth = paint.measureText(replacement) + paint.strokeWidth * 2f
        if (measuredWidth > maximumWidth) {
            val availableWidth = (maximumWidth - paint.strokeWidth * 2f).coerceAtLeast(1f)
            paint.textScaleX *= availableWidth / measuredWidth
        }

        val baseline = if (snapshot.isVertical) {
            val metrics = paint.fontMetrics
            -(metrics.ascent + metrics.descent) / 2f
        } else {
            snapshot.baselineOffset
        }

        canvas.save()
        canvas.translate(centerX, centerY)
        canvas.rotate(snapshot.rotationDegrees)
        canvas.drawText(replacement, 0f, baseline, paint)
        canvas.restore()

        renderedSnapshots += snapshot.copy(
            rendererText = replacement,
            rendererTextSizePx = paint.textSize,
            rendererTextScaleXPx = paint.textScaleX,
            rendererStrokeWidthPx = paint.strokeWidth,
            rendererColor = paint.color,
            rendererAlpha = paint.alpha,
            rendererBaselinePx = baseline,
            rendererRotationDegrees = snapshot.rotationDegrees,
            rendererAntiAlias = paint.isAntiAlias,
            rendererSubpixelText = (paint.flags and Paint.SUBPIXEL_TEXT_FLAG) != 0,
            rendererDither = paint.isDither,
            rendererFillAndStroke = paint.style == Paint.Style.FILL_AND_STROKE,
            rendererFakeBold = paint.isFakeBoldText,
            rendererSkewX = paint.textSkewX,
        )
    }

    return TextReplacementRenderResult(
        bitmap = output.asImageBitmap(),
        snapshots = renderedSnapshots,
    )
}


/** Estimate average stroke thickness of a rendered reference zero using area/perimeter. */
private fun estimateAverageStrokeWidth(sourcePaint: Paint): Float {
    val paint = Paint(sourcePaint).apply {
        color = android.graphics.Color.WHITE
        style = Paint.Style.FILL
        strokeWidth = 0f
        alpha = 255
    }
    val bounds = android.graphics.Rect()
    paint.getTextBounds("0", 0, 1, bounds)
    if (bounds.width() <= 0 || bounds.height() <= 0) return 1f

    val padding = 8
    val width = (bounds.width() + padding * 2).coerceAtLeast(16)
    val height = (bounds.height() + padding * 2).coerceAtLeast(16)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        AndroidCanvas(bitmap).drawText(
            "0",
            padding.toFloat() - bounds.left,
            padding.toFloat() - bounds.top,
            paint,
        )
        val pixels = IntArray(width * height)
        bitmap.getPixels(pixels, 0, width, 0, 0, width, height)
        var area = 0
        var perimeter = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * width + x
                if (((pixels[index] ushr 24) and 0xFF) < 128) continue
                area++
                if (x == 0 || ((pixels[index - 1] ushr 24) and 0xFF) < 128) perimeter++
                if (x == width - 1 || ((pixels[index + 1] ushr 24) and 0xFF) < 128) perimeter++
                if (y == 0 || ((pixels[index - width] ushr 24) and 0xFF) < 128) perimeter++
                if (y == height - 1 || ((pixels[index + width] ushr 24) and 0xFF) < 128) perimeter++
            }
        }
        return if (perimeter > 0) (2f * area / perimeter).coerceAtLeast(0.5f) else 1f
    } finally {
        bitmap.recycle()
    }
}
