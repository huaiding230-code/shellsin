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
    val sourceAlphaMean: Float, // 原字符裁剪区域 alpha 平均值，范围 0～255。
    val sourceAlphaMin: Int, // 原字符裁剪区域最小 alpha。
    val sourceAlphaMax: Int, // 原字符裁剪区域最大 alpha。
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
    val edgeBlurRadiusPx: Float,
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
 * 分析目标字符及其附近未修改的参考字符。
 *
 * 邻近字符按图像中的实际几何位置查找，不依赖 OCR 检测框编号。
 * 即使同一行文字被 OCR 拆成多个检测区域，也能找到相邻字形。
 * 参考字符只读取像素；只有 [characters] 中选中的字符会进入背景清理和重绘流程。
 */
internal fun captureTextCharacterSnapshots(
    image: ImageBitmap,
    characters: List<OcrCharacterRegion>,
    referenceCharacters: List<OcrCharacterRegion>,
): List<TextCharacterSnapshot> {
    require(characters.isNotEmpty()) { "No characters selected" }

    val source = image.asAndroidBitmap()
    // 目标字符使用已经左移的选中坐标；其余字符仍使用原始 OCR 坐标作为参考。
    val allCharacters = (characters + referenceCharacters).distinctBy { it.id }
    // 此时原图中的所有字符都还没有被清理，包括本次准备替换的字符。
    // 因为在背景修复之前就采集档案，所以选中的原字符仍然可以作为字形参考。
    val neighboursById = characters.associate { character ->
        character.id to findNearbyReferenceCharacters(
            target = character,
            allCharacters = allCharacters,
        )
    }
    val selectedCharacterIds = characters.mapTo(mutableSetOf()) { it.id }
    val requiredIds = selectedCharacterIds +
        neighboursById.values.flatten().map { it.id }
    val statsById = allCharacters
        .filter { it.id in requiredIds }
        .associate { character ->
            // 选中字符的原始像素裁剪框额外向四周扩展，避免 OCR 框漏掉边缘笔画。
            // 未选中的邻字仍按原始框分析，避免把邻字笔画混进样式参考。
            val cropPadding = if (character.id in selectedCharacterIds) {
                max(2, (character.bounds.height * 0.10f).roundToInt())
            } else {
                0
            }
            character.id to analyzeCharacter(source, character, cropPadding)
        }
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

        // 用相邻数字或字母作为整行文字的统一样式参考。
        // 冒号等标点的实际笔画高度很短，不能用它自己的墨迹高度决定整行字号。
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
        // 只有邻字去除整行倾斜后确实符合斜体轮廓，才选择斜体。
        // 直接使用原始像素上下边缘的重心，会把整行旋转误判成字体倾斜。
        val fallbackStyle = if (estimatedBold) Typeface.BOLD else Typeface.NORMAL

        // 将相邻字符的实际像素轮廓与 Android 已安装字体逐一比较，寻找最接近的字体。
        // 参考字符的文字内容已由 OCR 提供，比单纯根据笔画密度猜测字体更可靠。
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
        // 横向比例只按当前目标字符的原始墨迹宽度计算，不借用相邻字符的宽度。
        val targetGlyphBounds = android.graphics.Rect()
        sizingPaint.getTextBounds(
            target.character.text,
            0,
            target.character.text.length,
            targetGlyphBounds,
        )
        val horizontalScale = target.inkBounds.width /
            targetGlyphBounds.width().coerceAtLeast(1).toFloat()
        val fontMetrics = sizingPaint.fontMetrics
        // 每个被替换字符保留自己的原始笔画厚度，不用整行中位数覆盖。
        val referenceStrokeWidth = target.strokeWidthPx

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

        // 原字符“1”本身很窄，不能直接用它的笔画宽度限制替换字符。
        // 参考相邻字符的字形宽度，同时用目标字符格和相邻间距防止新字符互相覆盖。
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

        // 新字符的可用宽度按相邻字符中心间距计算，不再按原字符笔画宽度限制。
        // 这样原字符即使是很窄的“1”或“5”，也不会把替换数字一起压窄。
        val fallbackCellAdvance = if (character.isVertical) target.boxHeight else target.boxWidth
        val slotWidth = (if (nearestGap > 0f) nearestGap * 0.92f else fallbackCellAdvance)
            .coerceAtLeast(1f)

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
            // 清理范围参考完整的 OCR 字符框，而不只依据高对比度的实心笔画。
            // 这样可以覆盖较淡的抗锯齿边缘，减少阈值分割漏掉残留笔画的情况。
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

        val snapshot = TextCharacterSnapshot(
            schemaVersion = 3,
            originalText = character.text,
            sourceImageWidthPx = source.width,
            sourceImageHeightPx = source.height,
            sourceBitmapConfig = source.config?.name ?: "UNKNOWN",
            sourceBitmapDensityDpi = source.density,
            sourceAlphaMean = target.sourceAlphaMean,
            sourceAlphaMin = target.sourceAlphaMin,
            sourceAlphaMax = target.sourceAlphaMax,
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
            sourceEdgeBlurRadiusPx = target.edgeBlurRadiusPx,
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
        // 清理背景之前逐字段封存档案指纹，后续重绘逐项核对。
        sealOriginalCharacterArchive(snapshot)
    }
}

/**
 * 根据相邻字符测得的基线，计算横排字符的背景清理区域。
 * 清理区域左右边缘限制在目标字符与未修改相邻字符的中点之前。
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

    // 清理区域的下边缘以相邻字符基线为准，不简单地围绕 OCR 框上下居中。
    // 只增加少量单侧边距，用于清除抗锯齿残留，同时避免扩展到下一行。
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
    // OCR 字符框有时会漏掉低对比度的抗锯齿像素和笔画外缘。
    // 因此按字体高度增加少量保护边距，但仍受相邻字符中点限制。
    val eraseMargin = max(3f, glyphHeight.coerceAtLeast(1f) * 0.10f)
    val eraseLeft = min(safeLeft, (inkAlong.minOrNull() ?: safeLeft) - eraseMargin)
        .coerceAtLeast(leftLimit)
    val eraseRight = max(safeRight, (inkAlong.maxOrNull() ?: safeRight) + eraseMargin)
        .coerceAtMost(rightLimit)

    // 清理遮罩在原字形上方和下方各扩展一个参考字高，避免上下边缘残留。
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
 * 根据相邻字形的测量值生成单字符清理遮罩。
 * 对“1”这类很窄的 OCR 字符框，可以适当扩大遮罩以容纳替换字符，
 * 但扩大范围仍然不能越过未修改相邻字符的中点。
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
 * 查找同一视觉行或列中距离目标最近的字符，即使 OCR 将它们拆成了不同区域也可以查找。
 * 只取最近的少量字符来估计字体样式，避免把远处无关文字混入参考。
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
    cropPaddingPx: Int = 0,
): CharacterInkStats {
    require(character.quadrilateral.size == 4) { "Invalid character quadrilateral" }
    val bounds = character.bounds
    val padding = cropPaddingPx.coerceAtLeast(0)
    val left = (bounds.left - padding).coerceIn(0, source.width - 1)
    val top = (bounds.top - padding).coerceIn(0, source.height - 1)
    val right = (bounds.right + padding).coerceIn(left + 1, source.width)
    val bottom = (bounds.bottom + padding).coerceIn(top + 1, source.height)
    val width = right - left
    val height = bottom - top
    val crop = Bitmap.createBitmap(source, left, top, width, height)

    try {
        val pixels = IntArray(width * height)
        crop.getPixels(pixels, 0, width, 0, 0, width, height)
        val sourceAlphaValues = pixels.map { (it ushr 24) and 0xFF }
        val sourceAlphaMean = sourceAlphaValues.average().toFloat()
        val sourceAlphaMin = sourceAlphaValues.minOrNull() ?: 255
        val sourceAlphaMax = sourceAlphaValues.maxOrNull() ?: 255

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
        val foregroundRed = (color.toArgb() shr 16) and 0xFF
        val foregroundGreen = (color.toArgb() shr 8) and 0xFF
        val foregroundBlue = color.toArgb() and 0xFF
        val vectorRed = (foregroundRed - backgroundRed).toFloat()
        val vectorGreen = (foregroundGreen - backgroundGreen).toFloat()
        val vectorBlue = (foregroundBlue - backgroundBlue).toFloat()
        val colorVectorLengthSquared =
            vectorRed * vectorRed + vectorGreen * vectorGreen + vectorBlue * vectorBlue
        // 按原图像素在背景色到实心文字色之间的位置，估计每个像素的前景覆盖率。
        // 这样保存的是抗锯齿边缘的覆盖程度，而不是简单按对比度重复归一化。
        val edgeCoverage = ByteArray(contrasts.size) { index ->
            if (colorVectorLengthSquared <= 1f) {
                0
            } else {
                val pixel = pixels[index]
                val deltaRed = ((pixel shr 16) and 0xFF) - backgroundRed
                val deltaGreen = ((pixel shr 8) and 0xFF) - backgroundGreen
                val deltaBlue = (pixel and 0xFF) - backgroundBlue
                val projection = (
                    deltaRed * vectorRed +
                        deltaGreen * vectorGreen +
                        deltaBlue * vectorBlue
                    ) / colorVectorLengthSquared
                (projection.coerceIn(0f, 1f) * 255f).roundToInt().toByte()
            }
        }
        val edgePixelCount = edgeCoverage.count { (it.toInt() and 0xFF) in 1..254 }
        val meanEdgeCoverage = edgeCoverage.asSequence()
            .map { it.toInt() and 0xFF }
            .filter { it in 1..254 }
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

        // 根据实心笔画遮罩的像素面积与边缘周长，估算平均笔画厚度。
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
        // 用原图部分覆盖像素的总宽度与实心笔画周长估算边缘过渡宽度。
        // 锐利边缘接近一个像素；模糊边缘会形成更宽的过渡带。
        val edgeTransitionWidthPx = edgePixelCount.toFloat() / inkPerimeterPx.coerceAtLeast(1f)
        val edgeBlurRadiusPx = ((edgeTransitionWidthPx - 1f) * 0.5f).coerceAtLeast(0f)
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
            sourceAlphaMean = sourceAlphaMean,
            sourceAlphaMin = sourceAlphaMin,
            sourceAlphaMax = sourceAlphaMax,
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
            edgeBlurRadiusPx = edgeBlurRadiusPx,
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

/** 将观察到的字形缩放到统一高度，同时保留宽高比例，用于字体轮廓比较。 */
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

    // 比较字体轮廓前，先把原字符像素旋转回字符自身的基线方向。
    // 这样可以去除照片或整行文字的倾斜，同时保留字体本身真正的斜体角度。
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
 * 将已知相邻字符的实际像素轮廓与系统字体渲染结果进行比较，找出最接近的字体。
 * 替换字符随后使用该字体系列和字重绘制。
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
 * 只绘制用户选中的替换字符。
 * 新字符的宽度不直接沿用旧字符的宽度；背景修复范围仍只限于选中的字符区域。
 */
/**
 * 档案逐字段回读结果。每个字段独立计算校验值；一个字段失败不会中断其他字段的读取。
 */
private data class CharacterArchiveFieldValue(
    val fingerprint: Long,
    val summary: String,
)

private data class CharacterArchiveReadback(
    val fingerprint: Long,
    val fieldFingerprints: Map<String, Long>,
    val fieldSummaries: Map<String, String>,
    val readErrors: Map<String, String>,
)

private class CharacterArchiveMismatchException(
    val mismatches: List<IllegalStateException>,
) : IllegalStateException(
    buildString {
        append("字符档案发现 ")
        append(mismatches.size)
        append(" 项异常：")
        mismatches.forEachIndexed { index, failure ->
            append(10.toChar())
            append(index + 1)
            append(". ")
            append(failure.message ?: failure.javaClass.simpleName)
        }
    },
) {
    init {
        mismatches.forEach { addSuppressed(it) }
    }
}

private const val CHARACTER_ARCHIVE_HASH_SEED = -3750763034362895579L

private fun formatCharacterArchiveHash(value: Long): String =
    "0x" + java.lang.Long.toHexString(value)

private fun mixCharacterArchiveHash(hash: Long, value: Long): Long {
    var result = hash
    for (shift in 0 until 64 step 8) {
        result = (result xor ((value ushr shift) and 0xFFL)) * 1099511628211L
    }
    return result
}

private fun hashCharacterArchiveValue(value: Any?): Long {
    var hash = CHARACTER_ARCHIVE_HASH_SEED
    fun mix(value: Long) {
        hash = mixCharacterArchiveHash(hash, value)
    }
    when (value) {
        null -> mix(0L)
        is String -> {
            mix(value.length.toLong())
            value.forEach { mix(it.code.toLong()) }
        }
        is ByteArray -> {
            mix(value.size.toLong())
            value.forEach { mix((it.toInt() and 0xFF).toLong()) }
        }
        is IntArray -> {
            mix(value.size.toLong())
            value.forEach { mix(it.toLong()) }
        }
        is Float -> mix(value.toBits().toLong())
        is Double -> mix(value.toBits())
        is Int -> mix(value.toLong())
        is Long -> mix(value)
        is Boolean -> mix(if (value) 1L else 0L)
        is Enum<*> -> {
            mix(value.name.length.toLong())
            value.name.forEach { mix(it.code.toLong()) }
        }
        else -> mix(value.hashCode().toLong())
    }
    return hash
}

private fun archiveFieldValue(value: Any?): CharacterArchiveFieldValue {
    val fingerprint = hashCharacterArchiveValue(value)
    val summary = when (value) {
        null -> "null"
        is ByteArray ->
            "ByteArray(size=${value.size}, checksum=${formatCharacterArchiveHash(fingerprint)})"
        is IntArray ->
            "IntArray(size=${value.size}, checksum=${formatCharacterArchiveHash(fingerprint)})"
        is String -> "String(length=${value.length}, value=${value.take(120)})"
        else -> value.toString().take(220)
    }
    return CharacterArchiveFieldValue(fingerprint, summary)
}

private fun readOriginalCharacterCrop(
    snapshot: TextCharacterSnapshot,
): CharacterArchiveFieldValue {
    val crop = snapshot.originalCrop.asAndroidBitmap()
    require(!crop.isRecycled) { "原始裁剪图已释放" }
    require(crop.width == snapshot.cropWidthPx && crop.height == snapshot.cropHeightPx) {
        "原始裁剪图尺寸与档案尺寸不一致"
    }
    val expectedPixelCount = snapshot.cropWidthPx.toLong() * snapshot.cropHeightPx
    require(expectedPixelCount <= Int.MAX_VALUE) { "原始裁剪图像素数量无效" }

    val pixels = IntArray(expectedPixelCount.toInt())
    crop.getPixels(pixels, 0, crop.width, 0, 0, crop.width, crop.height)

    var hash = CHARACTER_ARCHIVE_HASH_SEED
    hash = mixCharacterArchiveHash(hash, crop.width.toLong())
    hash = mixCharacterArchiveHash(hash, crop.height.toLong())
    hash = mixCharacterArchiveHash(hash, crop.density.toLong())
    hash = mixCharacterArchiveHash(hash, crop.config?.name?.hashCode()?.toLong() ?: 0L)
    hash = mixCharacterArchiveHash(hash, pixels.size.toLong())
    pixels.forEach { hash = mixCharacterArchiveHash(hash, it.toLong()) }
    return CharacterArchiveFieldValue(
        fingerprint = hash,
        summary = "Bitmap(width=${crop.width}, height=${crop.height}, " +
            "density=${crop.density}, config=${crop.config}, pixels=${pixels.size}, " +
            "checksum=${formatCharacterArchiveHash(hash)})",
    )
}

/**
 * 对 77 项档案内容分别计算校验值。
 *
 * rendererReadbackHash 和 rendererReadbackFieldHashes 是校验元数据，不参与自身哈希。
 * 每个字段单独 try/catch：某个字段读取失败只记录该字段，剩余字段继续读取。
 */
private fun readAllCharacterArchiveForRedraw(
    snapshot: TextCharacterSnapshot,
): CharacterArchiveReadback {
    val fieldFingerprints = linkedMapOf<String, Long>()
    val fieldSummaries = linkedMapOf<String, String>()
    val readErrors = linkedMapOf<String, String>()

    fun record(name: String, read: () -> CharacterArchiveFieldValue) {
        try {
            val value = read()
            fieldFingerprints[name] = value.fingerprint
            fieldSummaries[name] = value.summary
        } catch (failure: Exception) {
            val detail = failure.message?.takeIf { it.isNotBlank() } ?: "没有提供错误信息"
            readErrors[name] = "${failure.javaClass.simpleName}：$detail"
        }
    }

    record("schemaVersion") { archiveFieldValue(snapshot.schemaVersion) }
    record("originalText") { archiveFieldValue(snapshot.originalText) }
    record("sourceImageWidthPx") { archiveFieldValue(snapshot.sourceImageWidthPx) }
    record("sourceImageHeightPx") { archiveFieldValue(snapshot.sourceImageHeightPx) }
    record("sourceBitmapConfig") { archiveFieldValue(snapshot.sourceBitmapConfig) }
    record("sourceBitmapDensityDpi") { archiveFieldValue(snapshot.sourceBitmapDensityDpi) }
    record("sourceAlphaMean") { archiveFieldValue(snapshot.sourceAlphaMean) }
    record("sourceAlphaMin") { archiveFieldValue(snapshot.sourceAlphaMin) }
    record("sourceAlphaMax") { archiveFieldValue(snapshot.sourceAlphaMax) }
    record("sourceBounds") { archiveFieldValue(snapshot.sourceBounds) }
    record("bounds") { archiveFieldValue(snapshot.bounds) }
    record("quadrilateral") { archiveFieldValue(snapshot.quadrilateral) }
    record("sourceCenter") { archiveFieldValue(snapshot.sourceCenter) }
    record("cropOffset") { archiveFieldValue(snapshot.cropOffset) }
    record("cropWidthPx") { archiveFieldValue(snapshot.cropWidthPx) }
    record("cropHeightPx") { archiveFieldValue(snapshot.cropHeightPx) }
    record("originalCrop") { readOriginalCharacterCrop(snapshot) }
    record("sourceInkMask") {
        val expected = snapshot.cropWidthPx.toLong() * snapshot.cropHeightPx
        require(expected in 1..Int.MAX_VALUE.toLong()) { "原始笔画遮罩对应的裁剪尺寸无效" }
        require(snapshot.sourceInkMask.size.toLong() == expected) {
            "原始笔画遮罩数量与裁剪图像素数量不一致"
        }
        archiveFieldValue(snapshot.sourceInkMask)
    }
    record("sourceEdgeCoverage") {
        val expected = snapshot.cropWidthPx.toLong() * snapshot.cropHeightPx
        require(expected in 1..Int.MAX_VALUE.toLong()) { "边缘覆盖数组对应的裁剪尺寸无效" }
        require(snapshot.sourceEdgeCoverage.size.toLong() == expected) {
            "边缘覆盖数组数量与裁剪图像素数量不一致"
        }
        archiveFieldValue(snapshot.sourceEdgeCoverage)
    }
    record("sourceInkThreshold") { archiveFieldValue(snapshot.sourceInkThreshold) }
    record("sourceInkBounds") { archiveFieldValue(snapshot.sourceInkBounds) }
    record("inkBounds") { archiveFieldValue(snapshot.inkBounds) }
    record("sourceInkCentroid") { archiveFieldValue(snapshot.sourceInkCentroid) }
    record("sourceInkWidthPx") { archiveFieldValue(snapshot.sourceInkWidthPx) }
    record("sourceInkHeightPx") { archiveFieldValue(snapshot.sourceInkHeightPx) }
    record("sourceInkPixelCount") { archiveFieldValue(snapshot.sourceInkPixelCount) }
    record("sourceEdgePixelCount") { archiveFieldValue(snapshot.sourceEdgePixelCount) }
    record("sourceInkCoverage") { archiveFieldValue(snapshot.sourceInkCoverage) }
    record("sourceEdgeSoftness") { archiveFieldValue(snapshot.sourceEdgeSoftness) }
    record("sourceEdgeBlurRadiusPx") { archiveFieldValue(snapshot.sourceEdgeBlurRadiusPx) }
    record("sourceMeanEdgeCoverage") { archiveFieldValue(snapshot.sourceMeanEdgeCoverage) }
    record("sourceInkPerimeterPx") { archiveFieldValue(snapshot.sourceInkPerimeterPx) }
    record("sourceStrokeWidthPx") { archiveFieldValue(snapshot.sourceStrokeWidthPx) }
    record("sourceInkAspectRatio") { archiveFieldValue(snapshot.sourceInkAspectRatio) }
    record("sourceTextColor") { archiveFieldValue(snapshot.sourceTextColor) }
    record("sourceBackgroundColor") { archiveFieldValue(snapshot.sourceBackgroundColor) }
    record("textColor") { archiveFieldValue(snapshot.textColor) }
    record("sourceColorStdDev") { archiveFieldValue(snapshot.sourceColorStdDev) }
    record("sourceMeanContrast") { archiveFieldValue(snapshot.sourceMeanContrast) }
    record("sourceForegroundLuminance") { archiveFieldValue(snapshot.sourceForegroundLuminance) }
    record("sourceBackgroundLuminance") { archiveFieldValue(snapshot.sourceBackgroundLuminance) }
    record("sourceCellWidthPx") { archiveFieldValue(snapshot.sourceCellWidthPx) }
    record("sourceCellHeightPx") { archiveFieldValue(snapshot.sourceCellHeightPx) }
    record("slotWidth") { archiveFieldValue(snapshot.slotWidth) }
    record("sourceAdvanceAxis") { archiveFieldValue(snapshot.sourceAdvanceAxis) }
    record("sourceCrossAxis") { archiveFieldValue(snapshot.sourceCrossAxis) }
    record("sourcePreviousNeighborGapPx") { archiveFieldValue(snapshot.sourcePreviousNeighborGapPx) }
    record("sourceNextNeighborGapPx") { archiveFieldValue(snapshot.sourceNextNeighborGapPx) }
    record("sourceLineBaselineProjectionPx") { archiveFieldValue(snapshot.sourceLineBaselineProjectionPx) }
    record("baselineOffset") { archiveFieldValue(snapshot.baselineOffset) }
    record("rotationDegrees") { archiveFieldValue(snapshot.rotationDegrees) }
    record("confidence") { archiveFieldValue(snapshot.confidence) }
    record("isVertical") { archiveFieldValue(snapshot.isVertical) }
    record("fontFamily") { archiveFieldValue(snapshot.fontFamily) }
    record("typefaceStyle") { archiveFieldValue(snapshot.typefaceStyle) }
    record("fontMatchScore") { archiveFieldValue(snapshot.fontMatchScore) }
    record("fontSize") { archiveFieldValue(snapshot.fontSize) }
    record("sourceFontTextSizePx") { archiveFieldValue(snapshot.sourceFontTextSizePx) }
    record("sourceFontAscentPx") { archiveFieldValue(snapshot.sourceFontAscentPx) }
    record("sourceFontDescentPx") { archiveFieldValue(snapshot.sourceFontDescentPx) }
    record("horizontalScale") { archiveFieldValue(snapshot.horizontalScale) }
    record("verticalScale") { archiveFieldValue(snapshot.verticalScale) }
    record("referenceStrokeWidthPx") { archiveFieldValue(snapshot.referenceStrokeWidthPx) }
    record("rendererText") { archiveFieldValue(snapshot.rendererText) }
    record("rendererTextSizePx") { archiveFieldValue(snapshot.rendererTextSizePx) }
    record("rendererTextScaleXPx") { archiveFieldValue(snapshot.rendererTextScaleXPx) }
    record("rendererStrokeWidthPx") { archiveFieldValue(snapshot.rendererStrokeWidthPx) }
    record("rendererColor") { archiveFieldValue(snapshot.rendererColor) }
    record("rendererAlpha") { archiveFieldValue(snapshot.rendererAlpha) }
    record("rendererBaselinePx") { archiveFieldValue(snapshot.rendererBaselinePx) }
    record("rendererRotationDegrees") { archiveFieldValue(snapshot.rendererRotationDegrees) }
    record("rendererAntiAlias") { archiveFieldValue(snapshot.rendererAntiAlias) }
    record("rendererSubpixelText") { archiveFieldValue(snapshot.rendererSubpixelText) }
    record("rendererDither") { archiveFieldValue(snapshot.rendererDither) }
    record("rendererFillAndStroke") { archiveFieldValue(snapshot.rendererFillAndStroke) }
    record("rendererFakeBold") { archiveFieldValue(snapshot.rendererFakeBold) }
    record("rendererSkewX") { archiveFieldValue(snapshot.rendererSkewX) }

    var fingerprint = CHARACTER_ARCHIVE_HASH_SEED
    fieldFingerprints.toSortedMap().forEach { (name, value) ->
        fingerprint = mixCharacterArchiveHash(
            fingerprint,
            hashCharacterArchiveValue(name),
        )
        fingerprint = mixCharacterArchiveHash(fingerprint, value)
    }
    readErrors.toSortedMap().forEach { (name, error) ->
        fingerprint = mixCharacterArchiveHash(fingerprint, hashCharacterArchiveValue(name))
        fingerprint = mixCharacterArchiveHash(fingerprint, hashCharacterArchiveValue(error))
    }

    return CharacterArchiveReadback(
        fingerprint = fingerprint,
        fieldFingerprints = fieldFingerprints,
        fieldSummaries = fieldSummaries,
        readErrors = readErrors,
    )
}

private fun createArchiveReadExceptions(
    readback: CharacterArchiveReadback,
): List<IllegalStateException> = readback.readErrors.map { (field, reason) ->
    IllegalStateException(
        "字段 $field 读取失败：$reason；该字段没有生成当前校验值，其他字段已继续读取。"
    )
}

private fun verifyOriginalCharacterArchive(
    snapshot: TextCharacterSnapshot,
    readback: CharacterArchiveReadback,
) {
    val failures = createArchiveReadExceptions(readback).toMutableList()
    val expected = snapshot.rendererReadbackFieldHashes
    val actual = readback.fieldFingerprints
    val expectedSummaries = snapshot.rendererReadbackFieldSummaries
    val actualSummaries = readback.fieldSummaries

    if (expectedSummaries.isEmpty()) {
        failures += IllegalStateException("缺少清理前保存的逐字段原值摘要表")
    } else if (expectedSummaries.size != 77) {
        failures += IllegalStateException(
            "清理前逐字段原值摘要数量异常：应为 77，实际为 ${expectedSummaries.size}"
        )
    }
    if (expected.isEmpty()) {
        failures += IllegalStateException("缺少清理前保存的逐字段校验表")
    } else if (expected.size != 77) {
        failures += IllegalStateException(
            "清理前逐字段校验表数量异常：应为 77，实际为 ${expected.size}"
        )
    }
    if (actual.size + readback.readErrors.size != 77) {
        failures += IllegalStateException(
            "本次完整回读数量异常：成功 ${actual.size} 项，失败 ${readback.readErrors.size} 项"
        )
    }
    if (actualSummaries.size + readback.readErrors.size != 77) {
        failures += IllegalStateException(
            "本次原值摘要数量异常：成功 ${actualSummaries.size} 项，失败 ${readback.readErrors.size} 项"
        )
    }

    (
        expected.keys + actual.keys + expectedSummaries.keys + actualSummaries.keys
    ).toSortedSet().forEach { field ->
        if (field in readback.readErrors) return@forEach
        val expectedHash = expected[field]
        val actualHash = actual[field]
        val savedValue = expectedSummaries[field]
        val currentValue = actualSummaries[field]
        val mismatch = when {
            expectedHash == null ->
                "清理前没有保存该字段的校验记录。"
            actualHash == null ->
                "本次没有生成该字段的校验结果。"
            savedValue == null ->
                "清理前没有保存该字段的原值摘要。"
            currentValue == null ->
                "本次没有生成该字段的原值摘要。"
            expectedHash != actualHash || savedValue != currentValue -> {
                val difference = if (expectedHash != actualHash) {
                    "字段内容校验值不同"
                } else {
                    "字段摘要不同但校验值相同，请检查该字段的摘要/校验实现"
                }
                "$difference。保存值：$savedValue；当前读取值：$currentValue。" +
                    "保存校验值=${formatCharacterArchiveHash(expectedHash)}，" +
                    "当前校验值=${formatCharacterArchiveHash(actualHash)}。"
            }
            else -> null
        }
        if (mismatch != null) {
            failures += IllegalStateException("字段 $field：$mismatch")
        }
    }

    if (snapshot.rendererReadbackHash != readback.fingerprint) {
        failures += IllegalStateException(
            "完整档案总指纹不匹配：清理前保存值=" +
                formatCharacterArchiveHash(snapshot.rendererReadbackHash) +
                "，本次读取值=" + formatCharacterArchiveHash(readback.fingerprint) +
                "。请结合上面的字段异常定位具体差异。"
        )
    }

    if (failures.isNotEmpty()) {
        throw CharacterArchiveMismatchException(failures)
    }
}

private fun sealOriginalCharacterArchive(
    snapshot: TextCharacterSnapshot,
): TextCharacterSnapshot {
    val readback = readAllCharacterArchiveForRedraw(snapshot)
    val failures = createArchiveReadExceptions(readback).toMutableList()
    if (readback.fieldFingerprints.size != 77) {
        failures += IllegalStateException(
            "保存档案时成功生成的字段校验值应为 77 项，实际为 ${readback.fieldFingerprints.size} 项。"
        )
    }
    if (readback.fieldSummaries.size != 77) {
        failures += IllegalStateException(
            "保存档案时成功生成的字段原值摘要应为 77 项，实际为 ${readback.fieldSummaries.size} 项。"
        )
    }
    if (failures.isNotEmpty()) {
        throw CharacterArchiveMismatchException(failures)
    }
    return snapshot.copy(
        rendererReadbackHash = readback.fingerprint,
        rendererReadbackFieldHashes = readback.fieldFingerprints,
        rendererReadbackFieldSummaries = readback.fieldSummaries,
    )
}

private data class SourceEdgeCoverageProfile(
    val firstHalfPixelBin: Int,
    val coverageByHalfPixelBin: FloatArray,
    val outsideExtentPx: Float,
    val distanceScale: Float,
    val solidThresholdAlpha: Int,
) {
    fun sample(signedDistancePx: Float): Int {
        if (coverageByHalfPixelBin.size == 1) {
            return coverageByHalfPixelBin[0].roundToInt().coerceIn(0, 255)
        }
        val position = signedDistancePx * distanceScale * 2f - firstHalfPixelBin
        if (position < 0f) return 0
        val lastIndex = coverageByHalfPixelBin.lastIndex
        if (position > lastIndex) {
            return if (signedDistancePx >= 0f) 255 else 0
        }
        if (position == lastIndex.toFloat()) {
            return coverageByHalfPixelBin[lastIndex].roundToInt().coerceIn(0, 255)
        }
        val left = position.toInt().coerceIn(0, lastIndex - 1)
        val fraction = position - left
        val value = coverageByHalfPixelBin[left] * (1f - fraction) +
            coverageByHalfPixelBin[left + 1] * fraction
        return value.roundToInt().coerceIn(0, 255)
    }
}

/** 找出二值字形遮罩的内外轮廓像素，距离计算以原始像素为单位。 */
private fun findMaskContour(
    mask: BooleanArray,
    width: Int,
    height: Int,
): IntArray {
    val contour = ArrayList<Int>()
    for (y in 0 until height) {
        for (x in 0 until width) {
            val index = y * width + x
            val inside = mask[index]
            val differsFromNeighbour =
                (x == 0 || mask[index - 1] != inside) ||
                (x == width - 1 || mask[index + 1] != inside) ||
                (y == 0 || mask[index - width] != inside) ||
                (y == height - 1 || mask[index + width] != inside)
            if (differsFromNeighbour) contour += index
        }
    }
    return contour.toIntArray()
}

/**
 * 从原字符真实像素、实心笔画遮罩和边缘覆盖率建立有符号距离剖面。
 * 新字形只提供形状；边缘每一圈的覆盖程度来自原字符，不使用统一模糊半径代替。
 */
private fun buildSourceEdgeCoverageProfile(
    snapshot: TextCharacterSnapshot,
): SourceEdgeCoverageProfile {
    val width = snapshot.cropWidthPx
    val height = snapshot.cropHeightPx
    val pixelCount = width * height
    require(width > 0 && height > 0)
    require(snapshot.sourceInkMask.size == pixelCount)
    require(snapshot.sourceEdgeCoverage.size == pixelCount)

    val original = snapshot.originalCrop.asAndroidBitmap()
    require(!original.isRecycled && original.width == width && original.height == height)
    val originalPixels = IntArray(pixelCount)
    original.getPixels(originalPixels, 0, width, 0, 0, width, height)

    val sourceMask = BooleanArray(pixelCount) {
        (snapshot.sourceInkMask[it].toInt() and 0xFF) >= 128
    }
    val sourceContour = findMaskContour(sourceMask, width, height)
    if (sourceContour.isEmpty()) {
        return SourceEdgeCoverageProfile(
            firstHalfPixelBin = 0,
            coverageByHalfPixelBin = floatArrayOf(0f, 255f),
            outsideExtentPx = 0f,
            distanceScale = 1f,
            solidThresholdAlpha = 128,
        )
    }

    val foreground = snapshot.sourceTextColor.toArgb()
    val background = snapshot.sourceBackgroundColor.toArgb()
    val foregroundRed = ((foreground ushr 16) and 0xFF).toFloat()
    val foregroundGreen = ((foreground ushr 8) and 0xFF).toFloat()
    val foregroundBlue = (foreground and 0xFF).toFloat()
    val backgroundRed = ((background ushr 16) and 0xFF).toFloat()
    val backgroundGreen = ((background ushr 8) and 0xFF).toFloat()
    val backgroundBlue = (background and 0xFF).toFloat()
    val vectorRed = foregroundRed - backgroundRed
    val vectorGreen = foregroundGreen - backgroundGreen
    val vectorBlue = foregroundBlue - backgroundBlue
    val vectorLengthSquared =
        vectorRed * vectorRed + vectorGreen * vectorGreen + vectorBlue * vectorBlue
    // 把原图按颜色对比度计算的实心阈值，换算成新字形遮罩的 alpha 阈值。
    val solidThresholdAlpha = if (vectorLengthSquared > 1f) {
        (sqrt(snapshot.sourceInkThreshold.toFloat() / vectorLengthSquared) * 255f)
            .roundToInt().coerceIn(1, 254)
    } else {
        128
    }
    val signedDistances = FloatArray(pixelCount)
    var firstBin = Int.MAX_VALUE
    var lastBin = Int.MIN_VALUE
    for (index in 0 until pixelCount) {
        val x = index % width
        val y = index / width
        var nearestDistanceSquared = Float.POSITIVE_INFINITY
        for (contourIndex in sourceContour) {
            val dx = x - contourIndex % width
            val dy = y - contourIndex / width
            val distanceSquared = (dx * dx + dy * dy).toFloat()
            if (distanceSquared < nearestDistanceSquared) {
                nearestDistanceSquared = distanceSquared
            }
        }
        val distance = sqrt(nearestDistanceSquared)
        val signedDistance = if (sourceMask[index]) distance else -distance
        signedDistances[index] = signedDistance
        val bin = (signedDistance * 2f).roundToInt()
        firstBin = min(firstBin, bin)
        lastBin = max(lastBin, bin)
    }

    val binCount = lastBin - firstBin + 1
    val sums = FloatArray(binCount)
    val counts = IntArray(binCount)
    for (index in 0 until pixelCount) {
        val storedCoverage = (snapshot.sourceEdgeCoverage[index].toInt() and 0xFF).toFloat()
        val pixel = originalPixels[index]
        val pixelAlpha = ((pixel ushr 24) and 0xFF) / 255f
        // 已保存的覆盖率是原字符逐像素测量结果，重绘时不再用颜色投影重新估算。
        // 原始像素 alpha 只负责保留该位置本身的透明度。
        val coverage = storedCoverage * pixelAlpha
        val bin = (signedDistances[index] * 2f).roundToInt() - firstBin
        sums[bin] += coverage
        counts[bin]++
    }

    val profile = FloatArray(binCount) { index ->
        if (counts[index] == 0) Float.NaN else sums[index] / counts[index]
    }
    val knownBins = profile.indices.filter { !profile[it].isNaN() }
    if (knownBins.isEmpty()) {
        return SourceEdgeCoverageProfile(
            firstHalfPixelBin = 0,
            coverageByHalfPixelBin = floatArrayOf(0f, 255f),
            outsideExtentPx = 0f,
            distanceScale = 1f,
            solidThresholdAlpha = solidThresholdAlpha,
        )
    }
    for (index in profile.indices) {
        if (!profile[index].isNaN()) continue
        val left = knownBins.lastOrNull { it < index }
        val right = knownBins.firstOrNull { it > index }
        profile[index] = when {
            left == null -> profile[right!!]
            right == null -> profile[left]
            else -> {
                val fraction = (index - left).toFloat() / (right - left)
                profile[left] * (1f - fraction) + profile[right] * fraction
            }
        }
    }

    var outsideExtent = 0f
    for (index in profile.indices) {
        val signedDistance = (index + firstBin) * 0.5f
        if (signedDistance < 0f && profile[index] > 1f) {
            outsideExtent = max(outsideExtent, -signedDistance)
        }
    }

    // 笔画面积/周长与已保存笔画宽度共同校准距离坐标，正常采集时比例接近 1。
    val measuredStrokeWidth = if (snapshot.sourceInkPerimeterPx > 0f) {
        2f * snapshot.sourceInkPixelCount / snapshot.sourceInkPerimeterPx
    } else {
        snapshot.sourceStrokeWidthPx
    }
    val distanceScale = if (measuredStrokeWidth > 0f) {
        snapshot.sourceStrokeWidthPx / measuredStrokeWidth
    } else {
        1f
    }

    return SourceEdgeCoverageProfile(
        firstHalfPixelBin = firstBin,
        coverageByHalfPixelBin = profile,
        outsideExtentPx = outsideExtent,
        distanceScale = distanceScale,
        solidThresholdAlpha = solidThresholdAlpha,
    )
}

/** 将原字符的边缘覆盖剖面转移到新字形轮廓，生成最终带 alpha 的替换像素层。 */
private fun createReplacementPixelLayer(
    outputWidth: Int,
    outputHeight: Int,
    maskPixels: IntArray,
    paintColor: Int,
    rendererAlpha: Int,
    profile: SourceEdgeCoverageProfile,
): Bitmap {
    val pixelCount = outputWidth * outputHeight
    val solidMask = BooleanArray(pixelCount) {
        ((maskPixels[it] ushr 24) and 0xFF) >= profile.solidThresholdAlpha
    }
    val contour = findMaskContour(solidMask, outputWidth, outputHeight)
    val layer = Bitmap.createBitmap(outputWidth, outputHeight, Bitmap.Config.ARGB_8888)
    if (contour.isEmpty()) return layer

    var minX = outputWidth
    var minY = outputHeight
    var maxX = -1
    var maxY = -1
    for (index in maskPixels.indices) {
        if (((maskPixels[index] ushr 24) and 0xFF) == 0) continue
        val x = index % outputWidth
        val y = index / outputWidth
        minX = min(minX, x)
        minY = min(minY, y)
        maxX = max(maxX, x)
        maxY = max(maxY, y)
    }
    if (maxX < minX || maxY < minY) return layer

    val padding = profile.outsideExtentPx.roundToInt() + 2
    val startX = max(0, minX - padding)
    val startY = max(0, minY - padding)
    val endX = min(outputWidth - 1, maxX + padding)
    val endY = min(outputHeight - 1, maxY + padding)
    val color = paintColor and 0x00FFFFFF
    val colorAlpha = ((paintColor ushr 24) and 0xFF) / 255f
    val alphaScale = (rendererAlpha.coerceIn(0, 255) / 255f) * colorAlpha
    val outputPixels = IntArray(pixelCount)

    for (y in startY..endY) {
        for (x in startX..endX) {
            var nearestDistanceSquared = Float.POSITIVE_INFINITY
            for (contourIndex in contour) {
                val dx = x - contourIndex % outputWidth
                val dy = y - contourIndex / outputWidth
                val distanceSquared = (dx * dx + dy * dy).toFloat()
                if (distanceSquared < nearestDistanceSquared) {
                    nearestDistanceSquared = distanceSquared
                }
            }
            val index = y * outputWidth + x
            val distance = sqrt(nearestDistanceSquared)
            val signedDistance = if (solidMask[index]) distance else -distance
            val sourceCoverage = profile.sample(signedDistance)
            val alpha = (sourceCoverage * alphaScale).roundToInt().coerceIn(0, 255)
            if (alpha > 0) outputPixels[index] = (alpha shl 24) or color
        }
    }

    layer.setPixels(outputPixels, 0, outputWidth, 0, 0, outputWidth, outputHeight)
    return layer
}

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
        // 先完整回读档案；随后原始像素、笔画遮罩和边缘覆盖率会直接参与最终像素合成。
        val archiveReadback = readAllCharacterArchiveForRedraw(snapshot)
        verifyOriginalCharacterArchive(snapshot, archiveReadback)
        // 即使输入与原字符完全相同，也走同一套字形生成与像素合成流程，不直接贴回原图。
        val quad = snapshot.quadrilateral
        val centerX = quad.map { it.x }.average().toFloat() - repaired.offset.x
        val centerY = quad.map { it.y }.average().toFloat() - repaired.offset.y

        val rendererFlags =
            (if (snapshot.rendererAntiAlias) Paint.ANTI_ALIAS_FLAG else 0) or
                (if (snapshot.rendererSubpixelText) Paint.SUBPIXEL_TEXT_FLAG else 0)
        val paint = Paint(rendererFlags).apply {
            color = snapshot.rendererColor
            typeface = Typeface.create(snapshot.fontFamily, snapshot.typefaceStyle)
            textAlign = Paint.Align.CENTER
            isDither = snapshot.rendererDither
            isAntiAlias = snapshot.rendererAntiAlias
            textSize = snapshot.sourceFontTextSizePx
            textScaleX = snapshot.horizontalScale
            isFakeBoldText = snapshot.rendererFakeBold
            textSkewX = snapshot.rendererSkewX
            alpha = 255
            style = if (snapshot.rendererFillAndStroke) {
                Paint.Style.FILL_AND_STROKE
            } else {
                Paint.Style.FILL
            }
            strokeWidth = snapshot.rendererStrokeWidthPx
        }

        val baseline = if (snapshot.isVertical) {
            (snapshot.sourceFontAscentPx - snapshot.sourceFontDescentPx) / 2f
        } else {
            snapshot.baselineOffset
        }

        // 先只生成新字形的几何遮罩，不直接把系统字体的抗锯齿结果当作最终边缘。
        val maskBitmap = Bitmap.createBitmap(output.width, output.height, Bitmap.Config.ARGB_8888)
        try {
            val maskCanvas = AndroidCanvas(maskBitmap)
            val maskPaint = Paint(paint).apply { color = android.graphics.Color.WHITE }
            maskCanvas.save()
            maskCanvas.translate(centerX, centerY)
            maskCanvas.rotate(snapshot.rendererRotationDegrees)
            maskCanvas.scale(1f, snapshot.verticalScale)
            // slotWidth 只用于背景清理范围，不参与替换字形宽度压缩。
            maskCanvas.drawText(replacement, 0f, baseline, maskPaint)
            maskCanvas.restore()

            val maskPixels = IntArray(output.width * output.height)
            maskBitmap.getPixels(
                maskPixels, 0, output.width, 0, 0, output.width, output.height
            )

            // 使用清理前保存的每个原图像素和覆盖率，建立源字符边缘分布。
            val edgeProfile = buildSourceEdgeCoverageProfile(snapshot)
            val pixelLayer = createReplacementPixelLayer(
                outputWidth = output.width,
                outputHeight = output.height,
                maskPixels = maskPixels,
                paintColor = snapshot.rendererColor,
                rendererAlpha = snapshot.rendererAlpha,
                profile = edgeProfile,
            )
            try {
                canvas.drawBitmap(pixelLayer, 0f, 0f, null)
            } finally {
                pixelLayer.recycle()
            }
        } finally {
            maskBitmap.recycle()
        }

        val renderedSnapshot = snapshot.copy(
            rendererText = replacement,
            rendererTextSizePx = paint.textSize,
            rendererTextScaleXPx = paint.textScaleX,
            rendererStrokeWidthPx = paint.strokeWidth,
            rendererColor = paint.color,
            rendererAlpha = snapshot.rendererAlpha,
            rendererBaselinePx = baseline,
            rendererRotationDegrees = snapshot.rendererRotationDegrees,
            rendererAntiAlias = paint.isAntiAlias,
            rendererSubpixelText = (paint.flags and Paint.SUBPIXEL_TEXT_FLAG) != 0,
            rendererDither = paint.isDither,
            rendererFillAndStroke = paint.style == Paint.Style.FILL_AND_STROKE,
            rendererFakeBold = paint.isFakeBoldText,
            rendererSkewX = paint.textSkewX,
            rendererReadbackHash = 0L,
        )
        val renderedReadback = readAllCharacterArchiveForRedraw(renderedSnapshot)
        val renderedReadErrors = createArchiveReadExceptions(renderedReadback)
        if (renderedReadErrors.isNotEmpty()) {
            throw CharacterArchiveMismatchException(renderedReadErrors)
        }
        renderedSnapshots += renderedSnapshot.copy(
            rendererReadbackHash = renderedReadback.fingerprint,
            rendererReadbackFieldHashes = renderedReadback.fieldFingerprints,
            rendererReadbackFieldSummaries = renderedReadback.fieldSummaries,
        )
    }

    return TextReplacementRenderResult(
        bitmap = output.asImageBitmap(),
        snapshots = renderedSnapshots,
    )
}
