/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.models

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect

/**
 * 字符背景清理前保存的完整原始档案。
 *
 * originalCrop 保存原字符所在区域的原始像素；遮罩和测量值用于记录采集结果与重绘依据。
 * 后续出错时，可以对照这份档案判断问题来自参数采集、背景清理还是文字重绘。
 * 所有几何尺寸和像素坐标均以原图像素为单位，明确标注 local 的项目除外。
 */

/**
 * 清理前从同一文字行中保存的未修改字符样本。
 * 保存完整裁剪像素、墨迹遮罩、边缘覆盖和几何/风格测量，
 * 供替换字符使用同字形模板，并对最终栅格结果做整幅字形比较。
 */
data class TextGlyphStyleReference(
    val text: String,
    val confidence: Float,
    val isVertical: Boolean,
    val cropOffset: IntOffset,
    val cropWidthPx: Int,
    val cropHeightPx: Int,
    val originalCrop: ImageBitmap,
    val sourceAlphaMean: Float,
    val sourceAlphaMin: Int,
    val sourceAlphaMax: Int,
    val inkMask: ByteArray,
    val edgeCoverage: ByteArray,
    val inkThreshold: Int,
    val inkBounds: Rect,
    val inkWidthPx: Float,
    val inkHeightPx: Float,
    val inkPixelCount: Int,
    val edgePixelCount: Int,
    val density: Float,
    val inkPerimeterPx: Float,
    val strokeWidthPx: Float,
    val edgeSoftness: Float,
    val edgeBlurRadiusPx: Float,
    val meanEdgeCoverage: Float,
    val meanContrast: Float,
    val color: Color,
    val backgroundColor: Color,
    val colorStdDev: Float,
    val foregroundLuminance: Float,
    val backgroundLuminance: Float,
    val inkCentroid: Offset,
    val isBold: Boolean,
    val center: Offset,
    val inkBottomCenter: Offset,
    val advanceAxis: Offset,
    val crossAxis: Offset,
    val angleDegrees: Float,
    val boxWidth: Float,
    val boxHeight: Float,
)

data class TextCharacterSnapshot(
    val schemaVersion: Int,
    val originalText: String,

    // 原图尺寸、字符位置、四边形、中心点以及原始裁剪图。
    val sourceImageWidthPx: Int,
    val sourceImageHeightPx: Int,
    val sourceBitmapConfig: String, // 原图像素格式，例如 ARGB_8888。
    val sourceBitmapDensityDpi: Int, // 原图 Bitmap 的 density 值。
    val sourceAlphaMean: Float, // 原字符裁剪区域 alpha 平均值，范围 0～255。
    val sourceAlphaMin: Int, // 原字符裁剪区域最小 alpha。
    val sourceAlphaMax: Int, // 原字符裁剪区域最大 alpha。
    val sourceBounds: IntRect,
    val bounds: IntRect,
    val quadrilateral: List<Offset>,
    val sourceCenter: Offset,
    val cropOffset: IntOffset,
    val cropWidthPx: Int,
    val cropHeightPx: Int,
    val originalCrop: ImageBitmap,

    // 原始字形像素信息，数组索引为 y * cropWidthPx + x。
    // sourceInkMask 保存实心笔画遮罩；sourceEdgeCoverage 保存抗锯齿边缘覆盖率（0～255）。
    val sourceInkMask: ByteArray,
    val sourceEdgeCoverage: ByteArray,
    val sourceInkThreshold: Int,
    val sourceInkBounds: Rect,
    val inkBounds: Rect,
    val sourceInkCentroid: Offset,
    val sourceInkWidthPx: Float,
    val sourceInkHeightPx: Float,
    val sourceInkPixelCount: Int,
    val sourceEdgePixelCount: Int,
    val sourceInkCoverage: Float,
    val sourceEdgeSoftness: Float,
    val sourceEdgeBlurRadiusPx: Float, // 根据原始边缘过渡宽度估算的模糊半径。
    val sourceMeanEdgeCoverage: Float,
    val sourceInkPerimeterPx: Float,
    val sourceStrokeWidthPx: Float,
    val sourceInkAspectRatio: Float,

    // 清理前的字符颜色、局部背景颜色、对比度和透明度信息。
    val sourceTextColor: Color,
    val sourceBackgroundColor: Color,
    val textColor: Color,
    val sourceColorStdDev: Float,
    val sourceMeanContrast: Float,
    val sourceForegroundLuminance: Float,
    val sourceBackgroundLuminance: Float,

    // OCR 字符格、相邻间距、文字行方向、基线和旋转信息。
    val sourceCellWidthPx: Float,
    val sourceCellHeightPx: Float,
    val slotWidth: Float,
    val sourceAdvanceAxis: Offset,
    val sourceCrossAxis: Offset,
    val sourcePreviousNeighborGapPx: Float,
    val sourceNextNeighborGapPx: Float,
    val sourceLineBaselineProjectionPx: Float,
    val baselineOffset: Float,
    val rotationDegrees: Float,
    val confidence: Float,
    val isVertical: Boolean,

    // 字体匹配结果、字号参数以及最终实际使用的绘制参数。
    val fontFamily: String,
    val typefaceStyle: Int,
    val fontMatchScore: Float,
    val fontSize: Float,
    val sourceFontTextSizePx: Float,
    val sourceFontAscentPx: Float,
    val sourceFontDescentPx: Float,
    val horizontalScale: Float,
    val verticalScale: Float,
    val referenceStrokeWidthPx: Float,
    val rendererText: String,
    val rendererTextSizePx: Float,
    val rendererTextScaleXPx: Float,
    val rendererStrokeWidthPx: Float,
    val rendererColor: Int,
    val rendererAlpha: Int,
    val rendererBaselinePx: Float,
    val rendererRotationDegrees: Float,
    val rendererAntiAlias: Boolean,
    val rendererSubpixelText: Boolean,
    val rendererDither: Boolean,
    val rendererFillAndStroke: Boolean,
    val rendererFakeBold: Boolean,
    val rendererSkewX: Float,

    // 同行未修改字符的完整原始样本；新字符优先参考同字符的真实字形，而不是手绘通用路径。
    val sourceStyleReferences: List<TextGlyphStyleReference> = emptyList(),

    // 清理背景前封存的完整档案指纹；重绘前重新读取全部数据并逐项校验。
    val rendererReadbackHash: Long = 0L,

    // 清理前逐字段封存的校验值；用于独立定位具体哪一项数据发生变化。
    val rendererReadbackFieldHashes: Map<String, Long> = emptyMap(),

    // 保存每个字段的简短原值摘要；大数组和位图只保存尺寸、像素数与内容校验。
    val rendererReadbackFieldSummaries: Map<String, String> = emptyMap(),
)
