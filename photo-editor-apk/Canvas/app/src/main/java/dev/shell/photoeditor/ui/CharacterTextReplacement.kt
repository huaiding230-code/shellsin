/*
 * SPDX-FileCopyrightText: The LineageOS Project
 * SPDX-License-Identifier: Apache-2.0
 */

package dev.shell.photoeditor.ui

import android.graphics.Bitmap
import android.graphics.BlurMaskFilter
import android.graphics.Canvas as AndroidCanvas
import android.graphics.Paint
import android.graphics.Matrix
import android.graphics.Path
import android.graphics.RectF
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
import dev.shell.photoeditor.models.TextGlyphReference
import dev.shell.photoeditor.models.TextStyleReferenceContext
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import org.opencv.imgproc.Imgproc
import org.opencv.core.Size as CvSize
import org.opencv.core.Mat
import org.opencv.core.CvType
import org.opencv.core.Core
import org.opencv.android.Utils

private fun Float.formatDiagnostic(decimals: Int = 2): String =
    java.lang.String.format(java.util.Locale.ROOT, "%.${decimals}f", this)

private fun colorHex(color: Int): String =
    "#" + Integer.toHexString(color and 0x00FFFFFF).uppercase().padStart(6, '0')

/** Returns the text only when it contains exactly one Unicode grapheme cluster. */
private fun singleGrapheme(text: String): String? {
    if (text.isEmpty()) return null
    val iterator = java.text.BreakIterator.getCharacterInstance(java.util.Locale.ROOT)
    iterator.setText(text)
    val start = iterator.first()
    val end = iterator.next()
    if (end == java.text.BreakIterator.DONE ||
        iterator.next() != java.text.BreakIterator.DONE
    ) return null
    return text.substring(start, end)
}

private fun firstGraphemeCodePoint(text: String): Int? =
    singleGrapheme(text)?.codePointAt(0)

private fun characterSpacingClass(text: String): Int {
    val codePoint = firstGraphemeCodePoint(text) ?: return -1
    return when {
        Character.isDigit(codePoint) -> 0
        Character.isLetter(codePoint) -> 1
        else -> 2
    }
}

private fun baselineCharacterClass(text: String): Int {
    val codePoint = firstGraphemeCodePoint(text) ?: return -1
    val script = Character.UnicodeScript.of(codePoint)
    val isCjkScript = script in setOf(
        Character.UnicodeScript.HAN,
        Character.UnicodeScript.HIRAGANA,
        Character.UnicodeScript.KATAKANA,
        Character.UnicodeScript.HANGUL,
        Character.UnicodeScript.BOPOMOFO,
    )
    return when {
        Character.isDigit(codePoint) -> 0
        Character.isUpperCase(codePoint) -> 1
        Character.isLowerCase(codePoint) -> 2
        isCjkScript -> 3
        Character.isLetterOrDigit(codePoint) -> 4
        else -> 5
    }
}

private fun isTypographicDescender(text: String): Boolean {
    val codePoint = firstGraphemeCodePoint(text) ?: return false
    return Character.isLowerCase(codePoint) &&
        codePoint in intArrayOf('g'.code, 'j'.code, 'p'.code, 'q'.code, 'y'.code)
}

private fun matchesPremultipliedColor(pixel: Int, expectedColor: Int): Boolean {
    val alpha = (pixel ushr 24) and 0xFF
    if (alpha == 0) return true
    fun premultiplied(channel: Int): Int = (channel * alpha + 127) / 255
    val actualRed = premultiplied((pixel ushr 16) and 0xFF)
    val actualGreen = premultiplied((pixel ushr 8) and 0xFF)
    val actualBlue = premultiplied(pixel and 0xFF)
    val expectedRed = premultiplied((expectedColor ushr 16) and 0xFF)
    val expectedGreen = premultiplied((expectedColor ushr 8) and 0xFF)
    val expectedBlue = premultiplied(expectedColor and 0xFF)
    return abs(actualRed - expectedRed) <= 1 &&
        abs(actualGreen - expectedGreen) <= 1 &&
        abs(actualBlue - expectedBlue) <= 1
}

private data class CharacterInkStats(
    val character: OcrCharacterRegion,
    val bounds: IntRect,
    val sourceAlphaMean: Float, // 原字符裁剪区域 alpha 平均值，范围 0～255。
    val sourceAlphaMin: Int, // 原字符裁剪区域最小 alpha。
    val sourceAlphaMax: Int, // 原字符裁剪区域最大 alpha。
    val inkBounds: Rect,
    val color: Color,
    val inkWidth: Float,
    val inkHeight: Float,
    val density: Float,
    val inkPixelCount: Int,
    val edgePixelCount: Int,
    val inkMask: ByteArray,
    val edgeCoverage: ByteArray,
    val sourceAlphaCoverage: ByteArray,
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
    val advanceAxis: Offset,
    val crossAxis: Offset,
    val isVertical: Boolean,
    val boxWidth: Float,
    val boxHeight: Float,
)

internal data class TextReplacementRenderReport(
    val characterCount: Int,
    val verifiedArchiveFields: Int,
    val expectedArchiveFields: Int,
    val checks: List<String>,
    val issues: List<String>,
) {
    fun toDisplayText(): String = buildString {
        append("重绘完成：")
        append(characterCount)
        append(" 个字符")
        append('\n')
        append("原始档案完整性：")
        append(verifiedArchiveFields)
        append("/")
        append(expectedArchiveFields)
        append(" 项")
        append('\n')
        val passed = issues.isEmpty() && verifiedArchiveFields == expectedArchiveFields &&
            characterCount > 0
        append("验收结论：")
        append(if (passed) "PASS" else "FAIL")
        append("（档案完整、最终像素审计通过、绘制校准收敛才算通过）")
        checks.forEach {
            append('\n')
            append("- ")
            append(it)
        }
        append('\n')
        if (passed) {
            append("结果：档案字段完整，所有非空新字形通过最终像素审计，实际绘制校准收敛。")
        } else {
            val totalProblems = issues.size +
                if (verifiedArchiveFields != expectedArchiveFields) 1 else 0
            append("发现 ")
            append(totalProblems)
            append(" 项未通过条件：")
            if (verifiedArchiveFields != expectedArchiveFields) {
                append('\n')
                append("档案回读字段不完整：")
                append(verifiedArchiveFields)
                append("/")
                append(expectedArchiveFields)
            }
            issues.forEachIndexed { index, issue ->
                append('\n')
                append(index + 1)
                append(". ")
                append(issue)
            }
        }
    }
}

internal data class TextReplacementRenderResult(
    val bitmap: ImageBitmap,
    val snapshots: List<TextCharacterSnapshot>,
    val report: TextReplacementRenderReport,
)

internal data class TextReplacementCaptureResult(
    val snapshots: List<TextCharacterSnapshot>,
    val diagnostics: List<String>,
)

internal class TextReplacementCaptureException(
    message: String,
    val diagnostics: List<String>,
    cause: Throwable? = null,
) : IllegalArgumentException(message, cause)

/**
 * 先从整张原图像素发现文字行、字符格和真实字形，再把 OCR 标签关联到像素字符。
 * OCR 仅提供用户选中的目标文字和字符类别，不决定行、边界、尺寸、方向或间距。
 */
internal fun captureTextCharacterSnapshots(
    image: ImageBitmap,
    characters: List<OcrCharacterRegion>,
    referenceCharacters: List<OcrCharacterRegion>,
    replacements: List<String>,
): TextReplacementCaptureResult {
    val diagnostics = mutableListOf(
        "字符采集入口：原图 " + image.width + "×" + image.height + "px；" +
            "选中字符 " + characters.size + " 个；参考 OCR 标签 " +
            referenceCharacters.size + " 个；替换字符 " + replacements.joinToString(""),
    )
    return try {
        captureTextCharacterSnapshotsImpl(
            image = image,
            characters = characters,
            referenceCharacters = referenceCharacters,
            replacements = replacements,
            diagnostics = diagnostics,
        )
    } catch (failure: TextReplacementCaptureException) {
        val completeDiagnostics = (diagnostics + failure.diagnostics).distinct().toMutableList()
        completeDiagnostics += "采集异常完整堆栈：\n" + failure.stackTraceToString()
        throw TextReplacementCaptureException(
            message = failure.message ?: "字符采集失败",
            diagnostics = completeDiagnostics,
            cause = failure.cause ?: failure,
        )
    } catch (failure: Throwable) {
        diagnostics += "字符采集阶段未捕获异常：" + failure.javaClass.name +
            "：" + (failure.message ?: "无异常详情")
        diagnostics += "采集异常完整堆栈：\n" + failure.stackTraceToString()
        throw TextReplacementCaptureException(
            message = "字符采集失败：" + (failure.message ?: failure.javaClass.simpleName),
            diagnostics = diagnostics.toList(),
            cause = failure,
        )
    }
}

private fun captureTextCharacterSnapshotsImpl(
    image: ImageBitmap,
    characters: List<OcrCharacterRegion>,
    referenceCharacters: List<OcrCharacterRegion>,
    replacements: List<String>,
    diagnostics: MutableList<String>,
): TextReplacementCaptureResult {
    require(characters.isNotEmpty()) { "No characters selected" }
    require(characters.size == replacements.size) {
        "Replacement character count does not match the selection"
    }

    val source = image.asAndroidBitmap()
    val originalOcrCharacters = (characters + referenceCharacters).distinctBy { it.id }
    val selectedOcrIds = characters.mapTo(mutableSetOf()) { it.id }

    // 保留全图视觉扫描；若方向/行分组或语义匹配不完整，则按目标锚点独立执行局部像素精扫。
    val scanDiagnostics = diagnostics
    var initiallyScannedGlyphs: List<ScannedImageGlyph> = emptyList()
    var globalScanFailure: Throwable? = null
    try {
        initiallyScannedGlyphs = scanWholeImageForGlyphs(source, scanDiagnostics)
        scanDiagnostics += if (initiallyScannedGlyphs.isEmpty()) {
            "全图扫描返回 0 个字符格；继续尝试目标局部精扫。"
        } else {
            "全图扫描成功：字符格 " + initiallyScannedGlyphs.size + " 个。"
        }
    } catch (failure: Throwable) {
        globalScanFailure = failure
        scanDiagnostics += "全图扫描失败但不立即终止：" + failure.javaClass.name +
            ": " + (failure.message ?: "无异常详情")
        scanDiagnostics += "保留全图已产生的统计，继续尝试目标局部精扫。"
    }

    fun associateLabels(
        glyphs: List<ScannedImageGlyph>,
        labels: List<OcrCharacterRegion>,
        phase: String,
    ): PixelSemanticAssociationResult? {
        if (glyphs.isEmpty()) {
            TextReplacementStageTrace.record(
                scanDiagnostics,
                TextReplacementStage.OCR_ASSOCIATION,
                TextReplacementStageState.FALLBACK,
                phase + "像素字符格=0；OCR 标签=" + labels.size,
                "本次尝试未进入标签关联；等待局部/备用扫描",
            )
            return null
        }
        return try {
            associateOcrLabelsWithPixelGlyphs(
                glyphs = glyphs,
                ocrCharacters = labels,
                selectedIds = selectedOcrIds,
                sourceWidth = source.width,
                sourceHeight = source.height,
            ).also { result ->
                val uniquelyMatchedSelected = result.labelsByGlyphIndex.values
                    .count { it.id in selectedOcrIds }
                val selectedPassed = uniquelyMatchedSelected == characters.size
                scanDiagnostics += phase + "语义关联：像素字格 " + result.glyphs.size +
                    " 个；唯一 OCR 匹配 " + result.labelsByGlyphIndex.size +
                    " 个；粘连拆分 " + result.splitMergedPixelRuns +
                    " 次；恢复标签 " + result.recoveredCharacterLabels +
                    " 个；歧义标签 " + result.ambiguousCharacterLabels + " 个。"
                TextReplacementStageTrace.record(
                    scanDiagnostics,
                    TextReplacementStage.OCR_ASSOCIATION,
                    if (selectedPassed) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
                    phase + "像素字格=" + glyphs.size + "；OCR 标签=" + labels.size,
                    "唯一匹配=" + result.labelsByGlyphIndex.size +
                        "；选中唯一关联=" + uniquelyMatchedSelected + "/" + characters.size,
                    "粘连拆分=" + result.splitMergedPixelRuns +
                        "；恢复标签=" + result.recoveredCharacterLabels +
                        "；歧义标签=" + result.ambiguousCharacterLabels,
                )
            }
        } catch (failure: Throwable) {
            scanDiagnostics += phase + "语义关联异常：" + failure.javaClass.name +
                ": " + (failure.message ?: "无异常详情")
            TextReplacementStageTrace.record(
                scanDiagnostics,
                TextReplacementStage.OCR_ASSOCIATION,
                TextReplacementStageState.FAIL,
                phase + "像素字符格=" + glyphs.size + "；OCR 标签=" + labels.size,
                "关联异常：" + failure.javaClass.simpleName,
                failure.message ?: "无异常详情",
            )
            null
        }
    }

    var labelsForAssociation = originalOcrCharacters
    var semanticAssociation = associateLabels(
        initiallyScannedGlyphs,
        labelsForAssociation,
        "全图",
    )
    if (needsTargetLocalPixelScan(characters, replacements, semanticAssociation)) {
        scanDiagnostics += "触发目标局部精扫：选中字未唯一匹配，或缺少替换字符的真实像素样本。"
        val localScan = try {
            scanTargetLocalRoisForGlyphs(
                source = source,
                selectedCharacters = characters,
                allOcrCharacters = originalOcrCharacters,
                diagnostics = scanDiagnostics,
            )
        } catch (failure: Throwable) {
            scanDiagnostics += "目标局部精扫异常：" + failure.javaClass.name +
                ": " + (failure.message ?: "无异常详情")
            TargetLocalPixelScan(emptyList(), emptyList())
        }
        if (localScan.glyphs.isNotEmpty()) {
            initiallyScannedGlyphs = localScan.glyphs
            labelsForAssociation = localScan.ocrCharacters
            semanticAssociation = associateLabels(
                initiallyScannedGlyphs,
                labelsForAssociation,
                "目标局部",
            )
        } else {
            scanDiagnostics += "目标局部精扫没有产生字符格；保留所有 ROI 扫描原因。"
        }
    }

    val finalAssociation = semanticAssociation
    if (finalAssociation == null) {
        throw TextReplacementCaptureException(
            message = "全图扫描和目标局部精扫均未能建立可靠像素字符格；已取消替换，没有使用 OCR 框伪造边界。",
            diagnostics = scanDiagnostics.toList(),
            cause = globalScanFailure,
        )
    }
    val semanticMissingSelected = characters.filter { selected ->
        finalAssociation.labelsByGlyphIndex.values.none { it.id == selected.id }
    }
    if (semanticMissingSelected.isNotEmpty()) {
        throw TextReplacementCaptureException(
            message = "像素扫描已产生字符格，但选中字符仍未能唯一关联：" +
                semanticMissingSelected.joinToString { "「" + it.text + "」#" + it.id } +
                "；像素格 " + initiallyScannedGlyphs.size +
                " 个；未使用 OCR 框代替真实像素边界。",
            diagnostics = scanDiagnostics.toList(),
            cause = globalScanFailure,
        )
    }
    val ocrLabelsByGlyphIndex = finalAssociation.labelsByGlyphIndex
    val scannedGlyphs = applyPixelGapVotes(
        glyphs = finalAssociation.glyphs,
        labelsByGlyphIndex = ocrLabelsByGlyphIndex,
        sourceWidth = source.width,
        sourceHeight = source.height,
    )
    // 未能附加文字标签的像素候选仍由扫描器发现，但不进入字形/颜色/字号投票，
    // 避免照片纹理和孤立噪点被当作未知字符参考。
    val labelledGlyphIndices = ocrLabelsByGlyphIndex.keys.sorted()
    val pixelRegionsByIndex = labelledGlyphIndices.map { index ->
        val glyph = scannedGlyphs[index]
        val label = checkNotNull(ocrLabelsByGlyphIndex[index])
        OcrCharacterRegion(
            id = label.id,
            text = label.text,
            quadrilateral = pixelCellQuadrilateral(glyph.cell),
            confidence = label.confidence,
            isVertical = glyph.cell.isVertical,
            regionId = label.regionId,
        )
    }
    val allCharacters = pixelRegionsByIndex
    val selectedPixelCharacters = characters.map { selected ->
        pixelRegionsByIndex.firstOrNull { it.id == selected.id }
            ?: error("所选字符没有对应的全图像素区域")
    }
    val selectedCharacterIds = selectedPixelCharacters.mapTo(mutableSetOf()) { it.id }
    // 全图检测到的所有像素格仍保留其像素档案；只有已贴标签的格子参与语义参考。
    val pixelCellsById = scannedGlyphs.indices.associate { index ->
        val id = ocrLabelsByGlyphIndex[index]?.id ?: (Int.MIN_VALUE + index)
        id to scannedGlyphs[index].cell
    }
    val lineIdByCharacterId = labelledGlyphIndices.associate { index ->
        checkNotNull(ocrLabelsByGlyphIndex[index]).id to scannedGlyphs[index].lineId
    }
    val pixelCharactersByLineId = pixelRegionsByIndex.groupBy { character ->
        lineIdByCharacterId.getValue(character.id)
    }

    // 候选字形按 OCR 标签匹配，几何仍全部来自像素扫描结果。
    val imageGlyphCandidatesByTargetId = selectedPixelCharacters.mapIndexed { index, target ->
        target.id to allCharacters.filter { candidate ->
            candidate.id !in selectedCharacterIds &&
                candidate.text == replacements[index]
        }
    }.toMap()
    val imageGlyphCandidateIds = imageGlyphCandidatesByTargetId.values
        .flatten()
        .mapTo(mutableSetOf()) { it.id }

    // 同行完全来自像素行分组；不再按 OCR 中心距离、框宽高或区域编号找邻居。
    val geometryTargets = (selectedPixelCharacters +
        allCharacters.filter { it.id in imageGlyphCandidateIds })
        .distinctBy { it.id }
    val layoutNeighboursById = geometryTargets.associate { target ->
        val lineId = lineIdByCharacterId[target.id]
        target.id to pixelCharactersByLineId[lineId].orEmpty()
    }
    val neighboursById = geometryTargets.associate { target ->
        target.id to pixelCharactersByLineId[lineIdByCharacterId[target.id]]
            .orEmpty()
            .filter { it.id != target.id }
    }
    val requiredIds = selectedCharacterIds +
        layoutNeighboursById.values.flatten().map { it.id } +
        imageGlyphCandidateIds

    selectedPixelCharacters.forEach { target ->
        require(pixelCellsById[target.id]?.sourceInkPixelIndices?.isNotEmpty() == true) {
            "目标字符未找到对应的真实墨迹像素；已停止替换，没有使用 OCR 框代替字符边界。"
        }
    }

    val statsById = allCharacters
        .filter { it.id in requiredIds && pixelCellsById[it.id] != null }
        .associate { candidate ->
            candidate.id to analyzeCharacter(
                source = source,
                character = candidate,
                glyphSampleCell = checkNotNull(pixelCellsById[candidate.id]),
            )
        }

    val capturedSnapshots = selectedPixelCharacters.mapIndexed { characterIndex, character ->
        val target = statsById[character.id]
            ?: error("Pixel-derived target character statistics are missing")
        val targetCell = checkNotNull(pixelCellsById[character.id])
        val isVertical = target.isVertical

        // OCR 邻近位置只缩小像素搜索范围；是否属于当前行完全由真实墨迹和基线确认。
        val rowLayoutRegions = layoutNeighboursById[character.id].orEmpty()
            .distinctBy { it.id }
        val targetAdvanceAxis = target.advanceAxis
        val targetBaselineAxis = target.crossAxis
        fun inkCenter(stats: CharacterInkStats): Offset = Offset(
            stats.bounds.left + stats.inkBounds.center.x,
            stats.bounds.top + stats.inkBounds.center.y,
        )
        fun crossProjection(point: Offset): Float =
            point.x * targetBaselineAxis.x + point.y * targetBaselineAxis.y
        fun spacingClass(text: String): Int = characterSpacingClass(text)
        val targetSpacingClass = spacingClass(replacements[characterIndex])
        // 只有小写 g/j/p/q/y 属于下伸字母；对应大写字符不能被误判为下伸字形。
        fun isDescender(stats: CharacterInkStats): Boolean =
            isTypographicDescender(stats.character.text)
        fun isBaselineBearing(stats: CharacterInkStats): Boolean {
            val codePoint = firstGraphemeCodePoint(stats.character.text) ?: return false
            return Character.isLetterOrDigit(codePoint) && !isDescender(stats)
        }
        // 字距统计仍按数字/字母/符号三类；字形高度和上边线另区分数字、大写、小写。
        // 小写 g/j/p/q/y 仍归入小写组，上下伸展由独立的下伸量处理。
        fun baselineMetricClass(text: String): Int = baselineCharacterClass(text)
        // 新字的上/下边线类别由替换后的字符决定，不能沿用被替换原字的类别。
        val targetBaselineMetricClass = baselineMetricClass(replacements[characterIndex])
        // 上/下边界都按最终会被复制的可见遮罩计算：实心核心或 alpha 覆盖率达到 128。
        // 不能只看实心 inkMask，否则会漏掉参与最终绘制的抗锯齿边缘像素。
        fun visibleInkBoundaryCenter(stats: CharacterInkStats, top: Boolean): Offset {
            val width = stats.bounds.width
            val height = stats.bounds.height
            val expectedPixels = width.toLong() * height
            if (width <= 0 || height <= 0 ||
                expectedPixels != stats.inkMask.size.toLong() ||
                expectedPixels != stats.edgeCoverage.size.toLong()
            ) {
                val fallback = stats.inkBounds
                return Offset(
                    stats.bounds.left + fallback.center.x,
                    stats.bounds.top + fallback.center.y,
                )
            }

            var boundaryProjection = if (top) Float.POSITIVE_INFINITY else Float.NEGATIVE_INFINITY
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val index = y * width + x
                    val solid = (stats.inkMask[index].toInt() and 0xFF) >= 128
                    val edge = (stats.edgeCoverage[index].toInt() and 0xFF) >= 128
                    if (!solid && !edge) continue
                    val globalX = stats.bounds.left + x + 0.5f
                    val globalY = stats.bounds.top + y + 0.5f
                    val projection = globalX * stats.crossAxis.x + globalY * stats.crossAxis.y
                    boundaryProjection = if (top) min(boundaryProjection, projection)
                        else max(boundaryProjection, projection)
                }
            }
            if (!boundaryProjection.isFinite()) {
                return Offset(
                    stats.bounds.left + stats.inkBounds.center.x,
                    stats.bounds.top + stats.inkBounds.center.y,
                )
            }

            var sumX = 0f
            var sumY = 0f
            var count = 0
            for (y in 0 until height) {
                for (x in 0 until width) {
                    val index = y * width + x
                    val solid = (stats.inkMask[index].toInt() and 0xFF) >= 128
                    val edge = (stats.edgeCoverage[index].toInt() and 0xFF) >= 128
                    if (!solid && !edge) continue
                    val globalX = stats.bounds.left + x + 0.5f
                    val globalY = stats.bounds.top + y + 0.5f
                    val projection = globalX * stats.crossAxis.x + globalY * stats.crossAxis.y
                    if (abs(projection - boundaryProjection) <= 0.75f) {
                        sumX += globalX
                        sumY += globalY
                        count++
                    }
                }
            }
            return if (count > 0) {
                Offset(sumX / count, sumY / count)
            } else {
                Offset(
                    stats.bounds.left + stats.inkBounds.center.x,
                    stats.bounds.top + stats.inkBounds.center.y,
                )
            }
        }
        fun inkTopCenter(stats: CharacterInkStats): Offset =
            visibleInkBoundaryCenter(stats, top = true)
        fun inkBottomCenter(stats: CharacterInkStats): Offset =
            visibleInkBoundaryCenter(stats, top = false)

        val candidateLayoutStats = rowLayoutRegions.mapNotNull { statsById[it.id] }
        val targetInkCenter = inkCenter(target)
        val targetInkCenterCross = crossProjection(targetInkCenter)
        val targetInkBottomProjection = crossProjection(target.inkBottomCenter)
        val targetInkTopProjection =
            crossProjection(inkTopCenter(target)) - pixelHalfExtentOnAxis(targetBaselineAxis)
        val targetAlongProjectionForClass =
            targetInkCenter.x * targetAdvanceAxis.x + targetInkCenter.y * targetAdvanceAxis.y
        val targetCrossSpan = if (isVertical) target.inkWidth else target.inkHeight
        val sameLineTolerance = max(3f, targetCrossSpan * 0.22f)

        // 先按目标字符类别找同行基线；数字只参考数字，字母只参考字母。
        // 该初筛只用于排除其它行，最终上/下边线会再按左右最近的同类字符确定。
        val typedBaselineCandidates = candidateLayoutStats.filter {
            spacingClass(it.character.text) == targetSpacingClass && isBaselineBearing(it)
        }
        val allBaselineCandidates = candidateLayoutStats.filter(::isBaselineBearing)
        val candidateBaselineProjections = (
            typedBaselineCandidates.ifEmpty { allBaselineCandidates }
            ).map { crossProjection(it.inkBottomCenter) }
        val baselineSeed = median(candidateBaselineProjections, targetInkBottomProjection)
        val rowLayoutStats = candidateLayoutStats.filter { candidate ->
            if (isVertical) {
                abs(crossProjection(inkCenter(candidate)) - targetInkCenterCross) <=
                    max(3f, targetCrossSpan * 0.28f)
            } else {
                val bottomDelta = crossProjection(candidate.inkBottomCenter) - baselineSeed
                if (isDescender(candidate)) {
                    bottomDelta >= -sameLineTolerance &&
                        bottomDelta <= max(3f, targetCrossSpan * 0.35f)
                } else {
                    abs(bottomDelta) <= sameLineTolerance
                }
            }
        }.ifEmpty {
            // 参考不足时只回退到同类、基线最接近的真实字形；不把其它行混进来。
            (typedBaselineCandidates.ifEmpty { allBaselineCandidates })
                .minByOrNull { abs(crossProjection(it.inkBottomCenter) - baselineSeed) }
                ?.let(::listOf)
                .orEmpty()
        }
        val rowCharacters = (rowLayoutStats + target).distinctBy { it.character.id }
        val rowPositionStats = (
            rowLayoutStats + candidateLayoutStats.filter { candidate ->
                if (isVertical) {
                    abs(crossProjection(inkCenter(candidate)) - targetInkCenterCross) <=
                        max(3f, targetCrossSpan * 0.28f)
                } else {
                    val bottomDelta = crossProjection(candidate.inkBottomCenter) - baselineSeed
                    if (isDescender(candidate)) {
                        bottomDelta >= -sameLineTolerance &&
                            bottomDelta <= max(3f, targetCrossSpan * 0.35f)
                    } else {
                        abs(bottomDelta) <= sameLineTolerance
                    }
                }
            } + target
            ).distinctBy { it.character.id }

        val neighbours = (
            neighboursById[character.id].orEmpty() +
                layoutNeighboursById[character.id].orEmpty()
            ).distinctBy { it.id }
            .mapNotNull { statsById[it.id] }
            .filter { candidate -> rowLayoutStats.any { it.character.id == candidate.character.id } }
        val typedGlyphReferences = rowPositionStats.filter {
            baselineMetricClass(it.character.text) == targetBaselineMetricClass
        }
        val fallbackGlyphReferences = rowPositionStats.filter(::isBaselineBearing)
        val styleReferences = typedGlyphReferences.ifEmpty {
            fallbackGlyphReferences.ifEmpty { listOf(target) }
        }
        val styleMetrics = styleReferences.ifEmpty { listOf(target) }

        // 基础高度按目标类别取值；之后若左右同类字符都存在，会用两侧上下边线的中值修正。
        var referenceInkHeight = median(styleMetrics.map { it.inkHeight }, target.inkHeight)
        // 同行所有字符都参与颜色投票（数字、大小写字母、符号均包括），每个字符一票。
        // 每个字符的颜色已从其自身实心像素的中间明暗区提取，不取最深/最浅两端。
        val rowColorCandidates = rowCharacters.map { it.color.toArgb() and 0x00FFFFFF }
        fun colorLuminance(rgb: Int): Float =
            (0.2126f * ((rgb ushr 16) and 0xFF) +
                0.7152f * ((rgb ushr 8) and 0xFF) +
                0.0722f * (rgb and 0xFF)) / 255f
        val rowMedianLuminance = median(
            rowColorCandidates.map(::colorLuminance),
            colorLuminance(target.color.toArgb()),
        )
        // 近似颜色允许每通道 4 级误差，以吸收压缩噪声；最终仍选择同行真实存在的完整 RGB。
        // 平票时取明度最接近同行中位明度的真实样本色，不拼接 RGB 通道。
        val majorityRowColor = rowColorCandidates.maxWithOrNull(
            compareBy<Int> { candidate ->
                rowColorCandidates.count { peer ->
                    abs(((candidate ushr 16) and 0xFF) - ((peer ushr 16) and 0xFF)) <= 4 &&
                        abs(((candidate ushr 8) and 0xFF) - ((peer ushr 8) and 0xFF)) <= 4 &&
                        abs((candidate and 0xFF) - (peer and 0xFF)) <= 4
                }
            }.thenBy { -abs(colorLuminance(it) - rowMedianLuminance) }
        ) ?: (target.color.toArgb() and 0x00FFFFFF)
        val textColor = Color(
            android.graphics.Color.rgb(
                (majorityRowColor ushr 16) and 0xFF,
                (majorityRowColor ushr 8) and 0xFF,
                majorityRowColor and 0xFF,
            )
        )
        val referenceStrokeWidth = median(styleMetrics.map { it.strokeWidthPx }, target.strokeWidthPx)
        val referenceInkWidth = median(
            styleMetrics.map { it.inkWidth },
            target.inkWidth,
        ).coerceAtLeast(1f)
        val normalizedReferenceWidths = styleReferences.mapNotNull { reference ->
            val sourceCharacter = reference.character.text.singleOrNull()
                ?: return@mapNotNull null
            val sourceGlyphWidthFactor = LOCAL_VECTOR_GLYPHS[sourceCharacter]
                ?.widthEm
                ?.div(0.66f)
                ?: return@mapNotNull null
            if (sourceGlyphWidthFactor <= 0f) return@mapNotNull null
            (reference.inkWidth / reference.inkHeight.coerceAtLeast(1f)) /
                sourceGlyphWidthFactor
        }
        val fallbackHorizontalScale = if (styleReferences.isEmpty()) {
            1f
        } else {
            referenceInkWidth / referenceInkHeight.coerceAtLeast(1f)
        }
        val referenceHorizontalScale = median(
            normalizedReferenceWidths,
            fallbackHorizontalScale,
        ).coerceIn(0.45f, 1.6f)

        val groupAngle = median(
            styleReferences.map { it.angleDegrees },
            target.angleDegrees,
        )
        val advanceAxis = targetAdvanceAxis
        val baselineAxis = targetBaselineAxis
        // 同类字符的上下边线与间距分别计算。空格没有 OCR 字符框，因此直接向左右寻找
        // 最近的同类字符；左右都有时分别对上边线、下边线取中值，只有一侧时跟随该侧。
        fun alongProjection(point: Offset): Float =
            point.x * advanceAxis.x + point.y * advanceAxis.y
        val targetAlongProjection = alongProjection(targetInkCenter)
        val rowSameClassEntries = rowPositionStats
            .filter { spacingClass(it.character.text) == targetSpacingClass }
            .map { stats -> stats to alongProjection(inkCenter(stats)) }
            .sortedBy { it.second }
        val previousClassEntry = rowSameClassEntries.lastOrNull {
            it.first.character.id != target.character.id && it.second < targetAlongProjection - 0.5f
        }
        val nextClassEntry = rowSameClassEntries.firstOrNull {
            it.first.character.id != target.character.id && it.second > targetAlongProjection + 0.5f
        }
        val previousGap = previousClassEntry?.let { targetAlongProjection - it.second } ?: 0f
        val nextGap = nextClassEntry?.let { it.second - targetAlongProjection } ?: 0f

        // 间距只来自同行同类别字符的真实相邻中心距；目标原字符若属于该类，也参与投票。
        val typicalClassCellAdvance = median(
            styleMetrics.map { if (isVertical) it.boxHeight else it.boxWidth },
            if (isVertical) target.boxHeight else target.boxWidth,
        ).coerceAtLeast(1f)
        val classPitchSamples = rowSameClassEntries.zipWithNext().map { pair ->
            pair.second.second - pair.first.second
        }.filter { pitch ->
            pitch >= max(1f, referenceInkHeight * 0.42f) &&
                pitch <= max(referenceInkHeight * 1.8f, typicalClassCellAdvance * 2.2f)
        }
        // 按 0.75px 或字格宽度 2.5% 的容差投票；最终取票数最多的原始间距样本。
        // 平票时选该组中最有代表性的现有样本，不对多个间距求平均或中位数。
        val pitchVoteTolerance = max(0.75f, typicalClassCellAdvance * 0.025f)
        val sameClassPitch = classPitchSamples.minWithOrNull(
            compareByDescending<Float> { candidate ->
                classPitchSamples.count { abs(it - candidate) <= pitchVoteTolerance }
            }.thenBy { candidate ->
                classPitchSamples.asSequence()
                    .filter { abs(it - candidate) <= pitchVoteTolerance }
                    .sumOf { abs(it - candidate).toDouble() }
            }.thenBy { it }
        )
        val slotWidth = (sameClassPitch ?: typicalClassCellAdvance).coerceAtLeast(1f)

        // 只有目标到最近同类字符的距离与实测投票字距接近时，才允许反推字符中心。
        // 若中间隔着空格/缺字，距离明显大于正常字距，则保留原 OCR 字格位置，不跨空白外推。
        val maximumPitchDeviation = sameClassPitch?.let {
            max(pitchVoteTolerance * 2f, it * 0.20f)
        } ?: 0f
        val previousGapMatchesPitch = previousClassEntry != null &&
            sameClassPitch != null &&
            abs(previousGap - sameClassPitch) <= maximumPitchDeviation
        val nextGapMatchesPitch = nextClassEntry != null &&
            sameClassPitch != null &&
            abs(nextGap - sameClassPitch) <= maximumPitchDeviation
        val previousPredictedCenter = previousClassEntry
            ?.takeIf { previousGapMatchesPitch }
            ?.let { entry -> sameClassPitch?.let { entry.second + it } }
        val nextPredictedCenter = nextClassEntry
            ?.takeIf { nextGapMatchesPitch }
            ?.let { entry -> sameClassPitch?.let { entry.second - it } }
        val resolvedAlongProjection = when {
            previousPredictedCenter != null && nextPredictedCenter != null ->
                (previousPredictedCenter + nextPredictedCenter) * 0.5f
            previousPredictedCenter != null -> previousPredictedCenter
            nextPredictedCenter != null -> nextPredictedCenter
            else -> targetAlongProjection
        }

        // 字高、笔画和横向比例也只从目标类别的字符读取，避免数字与小写字母互相拉偏。
        fun renderCrossProjection(point: Offset): Float =
            point.x * baselineAxis.x + point.y * baselineAxis.y
        val targetInkBottomOnRenderAxis = renderCrossProjection(inkBottomCenter(target)) +
            pixelHalfExtentOnAxis(baselineAxis)
        fun topProjection(stats: CharacterInkStats): Float =
            renderCrossProjection(inkTopCenter(stats)) - pixelHalfExtentOnAxis(baselineAxis)
        val targetInkTopOnRenderAxis = topProjection(target)
        val peerInkCenters = styleReferences.asSequence()
            .filter { it.character.id != target.character.id }
            .map(::inkCenter)
            .toList()
        val sameMetricBaselinePeers = rowPositionStats.filter {
            it.character.id != target.character.id &&
                baselineMetricClass(it.character.text) == targetBaselineMetricClass &&
                isBaselineBearing(it)
        }
        val classBaselinePeers = sameMetricBaselinePeers.ifEmpty {
            // 当前大小写/数字类没有邻居时，才退回同一字距大类的可用基线字符。
            rowPositionStats.filter {
                it.character.id != target.character.id &&
                    spacingClass(it.character.text) == targetSpacingClass &&
                    isBaselineBearing(it)
            }
        }
        fun alongPosition(stats: CharacterInkStats): Float =
            alongProjection(inkCenter(stats))
        val leftBaselinePeer = classBaselinePeers
            .filter { alongPosition(it) < targetAlongProjection - 0.5f }
            .maxByOrNull(::alongPosition)
        val rightBaselinePeer = classBaselinePeers
            .filter { alongPosition(it) > targetAlongProjection + 0.5f }
            .minByOrNull(::alongPosition)
        val baselineAnchors = listOfNotNull(leftBaselinePeer, rightBaselinePeer)

        // 左右均有同类字符时，上边线和下边线分别取中值；只有一侧时直接跟随该侧。
        val baselineAnchorBottom = median(
            baselineAnchors.map {
                renderCrossProjection(inkBottomCenter(it)) + pixelHalfExtentOnAxis(baselineAxis)
            },
            median(
                styleReferences.filter { it.character.id != target.character.id && isBaselineBearing(it) }
                    .map {
                        renderCrossProjection(inkBottomCenter(it)) + pixelHalfExtentOnAxis(baselineAxis)
                    },
                targetInkBottomOnRenderAxis,
            ),
        )
        val baselineAnchorTop = median(
            baselineAnchors.map(::topProjection),
            targetInkTopOnRenderAxis,
        )
        if (!isVertical && baselineAnchors.isNotEmpty()) {
            val measuredClassHeight = abs(baselineAnchorBottom - baselineAnchorTop)
            if (measuredClassHeight > 1f) referenceInkHeight = measuredClassHeight
        }
        val peerBaselineProjections = styleReferences.asSequence()
            .filter { it.character.id != target.character.id }
            .filter(::isBaselineBearing)
            .map {
                renderCrossProjection(inkBottomCenter(it)) + pixelHalfExtentOnAxis(baselineAxis)
            }
            .toList()
        val peerCrossCenters = peerInkCenters.map(::renderCrossProjection)
        val baselineProjection = if (isVertical) {
            median(peerCrossCenters, renderCrossProjection(targetInkCenter))
        } else {
            median(
                baselineAnchors.map {
                renderCrossProjection(inkBottomCenter(it)) + pixelHalfExtentOnAxis(baselineAxis)
            },
                median(peerBaselineProjections, targetInkBottomOnRenderAxis),
            )
        }
        // 目标字格由同行左右邻字间距推导；横排上下位置直接落在同行共同基线上。
        val targetCenter = Offset(
            advanceAxis.x * resolvedAlongProjection + baselineAxis.x * baselineProjection,
            advanceAxis.y * resolvedAlongProjection + baselineAxis.y * baselineProjection,
        )
        // sourceCenter 已定位在真实像素同行基线上，矢量回退不再读取 OCR 框中心偏移。
        val baselineOffset = 0f

        val savedImageGlyphReferences = imageGlyphCandidatesByTargetId[character.id].orEmpty().mapNotNull { candidate ->
            // 没有找到左右两侧真实像素分隔符的候选，仅可作为行布局参考，不能作为字形来源。
            if (pixelCellsById[candidate.id] == null) return@mapNotNull null
            val reference = statsById[candidate.id] ?: return@mapNotNull null
            if (reference.inkPixelCount <= 0 || reference.inkBounds.width <= 0f || reference.inkBounds.height <= 0f) return@mapNotNull null
            val sampleAdvanceAxis = reference.advanceAxis
            val sampleCrossAxis = reference.crossAxis
            val sampleLineNeighbours = layoutNeighboursById[candidate.id].orEmpty()
            val sampleInkBottomCenter = visibleInkBoundaryCenter(reference, top = false)
            val sampleInkBottomProjection =
                sampleInkBottomCenter.x * sampleCrossAxis.x +
                    sampleInkBottomCenter.y * sampleCrossAxis.y +
                    pixelHalfExtentOnAxis(sampleCrossAxis)
            val sameClassSampleNeighbours = sampleLineNeighbours.filter {
                spacingClass(it.text) == spacingClass(candidate.text)
            }
            val baselineSampleNeighbours = sameClassSampleNeighbours.ifEmpty { sampleLineNeighbours }
            val sampleBaselineValues = baselineSampleNeighbours.mapNotNull { neighbour ->
                val neighbourStats = statsById[neighbour.id] ?: return@mapNotNull null
                if (!isBaselineBearing(neighbourStats)) return@mapNotNull null
                visibleInkBoundaryCenter(neighbourStats, top = false).let { bottomCenter ->
                    bottomCenter.x * sampleCrossAxis.x +
                        bottomCenter.y * sampleCrossAxis.y +
                        pixelHalfExtentOnAxis(sampleCrossAxis)
                }
            }
            val sampleBaseline = median(sampleBaselineValues, sampleInkBottomProjection)
            // 数字也必须保留实际测得的底边偏移；不再把所有数字强制当作 0px 下伸。
            val maximumBaselineOffset = max(2f, reference.inkHeight * 0.25f)
            val bottomOffsetFromBaseline = if (reference.isVertical) {
                0f
            } else {
                (sampleInkBottomProjection - sampleBaseline)
                    .coerceIn(-maximumBaselineOffset, maximumBaselineOffset)
            }
            TextGlyphReference(
                text = reference.character.text,
                confidence = reference.character.confidence,
                cropOffset = IntOffset(reference.bounds.left, reference.bounds.top),
                cropWidthPx = reference.bounds.width,
                cropHeightPx = reference.bounds.height,
                inkMask = reference.inkMask.copyOf(),
                edgeCoverage = reference.edgeCoverage.copyOf(),
                sourceAlphaCoverage = reference.sourceAlphaCoverage.copyOf(),
                inkBounds = reference.inkBounds,
                inkWidthPx = reference.inkWidth,
                inkHeightPx = reference.inkHeight,
                inkDensity = reference.density,
                strokeWidthPx = reference.strokeWidthPx,
                edgeBlurRadiusPx = reference.edgeBlurRadiusPx,
                bottomOffsetFromBaselinePx = bottomOffsetFromBaseline,
                edgeSoftness = reference.edgeSoftness,
                meanEdgeCoverage = reference.meanEdgeCoverage,
                meanContrast = reference.meanContrast,
                color = reference.color,
                backgroundColor = reference.backgroundColor,
                colorStdDev = reference.colorStdDev,
                foregroundLuminance = reference.foregroundLuminance,
                backgroundLuminance = reference.backgroundLuminance,
                isBold = reference.isBold,
                angleDegrees = reference.angleDegrees,
                cellWidthPx = reference.boxWidth,
                cellHeightPx = reference.boxHeight,
                isVertical = reference.isVertical,
            )
        }

        val rowBounds = rowCharacters.map { it.bounds }
        val rowPadding = max(2, (referenceInkHeight * 0.16f).roundToInt())
        val referenceLeft = (rowBounds.minOf { it.left } - rowPadding).coerceIn(0, source.width - 1)
        val referenceTop = (rowBounds.minOf { it.top } - rowPadding).coerceIn(0, source.height - 1)
        val referenceRight = (rowBounds.maxOf { it.right } + rowPadding).coerceIn(referenceLeft + 1, source.width)
        val referenceBottom = (rowBounds.maxOf { it.bottom } + rowPadding).coerceIn(referenceTop + 1, source.height)
        val referenceRowBounds = IntRect(referenceLeft, referenceTop, referenceRight, referenceBottom)
        val referenceRowPixels = IntArray(referenceRowBounds.width * referenceRowBounds.height)
        source.getPixels(
            referenceRowPixels, 0, referenceRowBounds.width,
            referenceRowBounds.left, referenceRowBounds.top,
            referenceRowBounds.width, referenceRowBounds.height,
        )
        // 只遮掉选中的真实像素字格，不读取 OCR 框的四边。
        selectedPixelCharacters.forEach { selected ->
            val selectedCell = pixelCellsById[selected.id] ?: return@forEach
            for (y in 0 until referenceRowBounds.height) {
                for (x in 0 until referenceRowBounds.width) {
                    val globalX = referenceRowBounds.left + x + 0.5f
                    val globalY = referenceRowBounds.top + y + 0.5f
                    if (selectedCell.contains(globalX, globalY)) {
                        referenceRowPixels[y * referenceRowBounds.width + x] = 0
                    }
                }
            }
        }
        val referenceRowBitmap = Bitmap.createBitmap(
            referenceRowBounds.width, referenceRowBounds.height, Bitmap.Config.ARGB_8888,
        )
        referenceRowBitmap.setPixels(
            referenceRowPixels, 0, referenceRowBounds.width,
            0, 0, referenceRowBounds.width, referenceRowBounds.height,
        )
        val referenceBackground = Color(
            android.graphics.Color.rgb(
                median(styleMetrics.map { ((it.backgroundColor.toArgb() shr 16) and 0xFF).toFloat() },
                    ((target.backgroundColor.toArgb() shr 16) and 0xFF).toFloat()).roundToInt(),
                median(styleMetrics.map { ((it.backgroundColor.toArgb() shr 8) and 0xFF).toFloat() },
                    ((target.backgroundColor.toArgb() shr 8) and 0xFF).toFloat()).roundToInt(),
                median(styleMetrics.map { (it.backgroundColor.toArgb() and 0xFF).toFloat() },
                    (target.backgroundColor.toArgb() and 0xFF).toFloat()).roundToInt(),
            )
        )
        val referenceStyleContext = TextStyleReferenceContext(
            bounds = referenceRowBounds,
            crop = referenceRowBitmap.asImageBitmap(),
            isWholeLine = true,
            referenceCharacterCount = styleReferences.size,
            inkHeightPx = referenceInkHeight,
            inkWidthPx = referenceInkWidth,
            strokeWidthPx = referenceStrokeWidth,
            edgeBlurRadiusPx = median(styleMetrics.map { it.edgeBlurRadiusPx }, target.edgeBlurRadiusPx),
            edgeSoftness = median(styleMetrics.map { it.edgeSoftness }, target.edgeSoftness),
            meanEdgeCoverage = median(styleMetrics.map { it.meanEdgeCoverage }, target.meanEdgeCoverage),
            meanContrast = median(styleMetrics.map { it.meanContrast }, target.meanContrast),
            foregroundColor = textColor,
            backgroundColor = referenceBackground,
            colorStdDev = median(styleMetrics.map { it.colorStdDev }, target.colorStdDev),
            foregroundLuminance = median(styleMetrics.map { it.foregroundLuminance }, target.foregroundLuminance),
            backgroundLuminance = median(styleMetrics.map { it.backgroundLuminance }, target.backgroundLuminance),
            isBold = styleMetrics.count { it.isBold } * 2 >= styleMetrics.size,
            angleDegrees = groupAngle,
            baselineProjectionPx = baselineProjection,
            topEdgeProjectionPx = if (isVertical) Float.NaN else baselineAnchorTop,
            cellWidthPx = median(styleMetrics.map { it.boxWidth }, target.boxWidth),
            cellHeightPx = median(styleMetrics.map { it.boxHeight }, target.boxHeight),
        )

        val left = target.bounds.left.coerceIn(0, source.width - 1)
        val top = target.bounds.top.coerceIn(0, source.height - 1)
        val right = target.bounds.right.coerceIn(left + 1, source.width)
        val bottom = target.bounds.bottom.coerceIn(top + 1, source.height)
        val originalCrop = Bitmap.createBitmap(source, left, top, right - left, bottom - top)

        val neighbourPositions = neighbours.map { stats ->
            val center = inkCenter(stats)
            center.x * advanceAxis.x + center.y * advanceAxis.y
        }
        val actualInkAlongBounds = visibleInkProjectionBounds(target, advanceAxis)
        val actualInkCrossBounds = visibleInkProjectionBounds(target, baselineAxis)
        val eraseBounds = replacementEraseBoundsFromBaseline(
            targetCenter = targetCenter,
            advanceAxis = advanceAxis,
            baselineAxis = baselineAxis,
            baselineProjection = baselineProjection,
            neighbourPositions = neighbourPositions,
            cellMinAdvance = targetCell.minAdvance,
            cellMaxAdvance = targetCell.maxAdvance,
            glyphHeight = referenceInkHeight,
            actualInkAlongBounds = actualInkAlongBounds,
            actualInkCrossBounds = actualInkCrossBounds,
            imageWidth = source.width,
            imageHeight = source.height,
        )

        val snapshot = TextCharacterSnapshot(
            schemaVersion = 5,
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
            // OCR 四边形仅作识别溯源；重绘位置和尺寸均来自原图像素。
            sourceCenter = targetCenter,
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
            sourceInkWidthPx = target.inkWidth,
            sourceInkHeightPx = target.inkHeight,
            sourceInkPixelCount = target.inkPixelCount,
            sourceEdgePixelCount = target.edgePixelCount,
            sourceInkCoverage = target.density,
            sourceEdgeSoftness = target.edgeSoftness,
            sourceEdgeBlurRadiusPx = target.edgeBlurRadiusPx,
            sourceMeanEdgeCoverage = target.meanEdgeCoverage,
            sourceInkPerimeterPx = target.inkPerimeterPx,
            sourceStrokeWidthPx = target.strokeWidthPx,
            sourceInkAspectRatio = target.inkWidth /
                target.inkHeight.coerceAtLeast(1f),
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
            isVertical = isVertical,
            fontFamily = "saved-pixel-mask/local-vector-glyph-v2",
            typefaceStyle = 0,
            fontMatchScore = 1f,
            fontSize = referenceInkHeight.coerceAtLeast(1f),
            sourceFontTextSizePx = referenceInkHeight.coerceAtLeast(1f),
            sourceFontAscentPx = referenceInkHeight.coerceAtLeast(1f),
            sourceFontDescentPx = 0f,
            horizontalScale = referenceHorizontalScale,
            verticalScale = 1f,
            referenceStrokeWidthPx = referenceStrokeWidth,
            rendererText = "",
            rendererTextSizePx = 0f,
            rendererTextScaleXPx = 1f,
            rendererStrokeWidthPx = 0f,
            // 直接使用被替换原字采集的真实前景 RGB。
            rendererColor = textColor.toArgb(),
            rendererAlpha = 255,
            rendererBaselinePx = 0f,
            rendererRotationDegrees = groupAngle,
            rendererAntiAlias = true,
            rendererSubpixelText = true,
            rendererDither = true,
            rendererFillAndStroke = false,
            rendererFakeBold = false,
            rendererSkewX = 0f,
            sourceReferenceContext = referenceStyleContext,
            sourceImageGlyphReferences = savedImageGlyphReferences,
        )
        val requestedReplacement = replacements[characterIndex]
        if (requestedReplacement != character.text && requestedReplacement.isNotBlank()) {
            require(singleGrapheme(requestedReplacement) != null) {
                "每个 OCR 字符格只能替换为一个 Unicode 字素簇"
            }
            val vectorGlyphAvailable = requestedReplacement.singleOrNull()
                ?.let { LOCAL_VECTOR_GLYPHS[it]?.pathData?.isNotEmpty() }
                ?: false
            require(
                matchingImageGlyphReference(snapshot, requestedReplacement) != null ||
                    vectorGlyphAvailable
            ) {
                "整张图片没有找到可用的「$requestedReplacement」真实像素样本，且本地矢量字形库也不支持该字符；" +
                    "已在背景清理前停止，避免生成错误结果。"
            }
        }
        // 清理背景之前逐字段封存档案指纹，后续重绘逐项核对。
        sealOriginalCharacterArchive(snapshot)
    }

    val archiveExpectedFields = capturedSnapshots.size * 79
    val archiveStoredFields = capturedSnapshots.sumOf { it.rendererReadbackFieldHashes.size }
    val glyphArchiveValid = capturedSnapshots.size == characters.size &&
        capturedSnapshots.all { snapshot ->
            snapshot.cropWidthPx > 0 && snapshot.cropHeightPx > 0 &&
                snapshot.sourceInkMask.size.toLong() ==
                    snapshot.cropWidthPx.toLong() * snapshot.cropHeightPx &&
                snapshot.sourceEdgeCoverage.size.toLong() ==
                    snapshot.cropWidthPx.toLong() * snapshot.cropHeightPx
        } &&
        archiveStoredFields == archiveExpectedFields
    TextReplacementStageTrace.record(
        scanDiagnostics,
        TextReplacementStage.GLYPH_ARCHIVE,
        if (glyphArchiveValid) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
        "已唯一关联选中字符=" + selectedPixelCharacters.size + "/" + characters.size,
        "字形档案=" + capturedSnapshots.size +
            "；字段校验=" + archiveStoredFields + "/" + archiveExpectedFields,
        "原始墨迹遮罩、边缘覆盖和裁剪尺寸均需一致",
    )
    require(glyphArchiveValid) {
        "第7阶段字形采集与档案验收失败；没有把不完整档案交给背景修复和绘制。"
    }
    val mappedCharacters = ocrLabelsByGlyphIndex.size
    val mappedSelectedCharacters = characters.size - semanticMissingSelected.size
    val lineCount = scannedGlyphs.map { it.lineId }.distinct().size
    val diagnostics = scanDiagnostics + listOf(
        "扫描源图：${source.width}×${source.height}px；原始 OCR 字素标签：${originalOcrCharacters.size}；选中：${characters.size}。",
        "全图像素字符段：${initiallyScannedGlyphs.size}；连通词段动态拆分：${finalAssociation.splitMergedPixelRuns}；拆分恢复字素标签：${finalAssociation.recoveredCharacterLabels}。",
        "像素行/列：${lineCount}；最终唯一匹配字素：${mappedCharacters}/${originalOcrCharacters.size}；选中字素关联：${mappedSelectedCharacters}/${characters.size}；未唯一匹配：${finalAssociation.ambiguousCharacterLabels}。",
        "字符间距：只使用同一行/列、同类别字符的真实空白投票；至少两票且唯一最高票才生效。",
        "像素几何来源：整图 RGB 前景扫描、连通墨迹、方向投影与像素谷值；OCR 框只用于文字标签匹配和歧义校验。",
    )
    return TextReplacementCaptureResult(
        snapshots = capturedSnapshots,
        diagnostics = diagnostics,
    )
}

/**
 * 根据相邻字符测得的基线，计算横排字符的背景清理区域。
 * 清理区域左右边缘限制在目标字符与未修改相邻字符的中点之前。
 */
private fun visibleInkProjectionBounds(
    stats: CharacterInkStats,
    axis: Offset,
): Pair<Float, Float> {
    val width = stats.bounds.width
    val height = stats.bounds.height
    val expectedPixels = width.toLong() * height
    if (width <= 0 || height <= 0 ||
        expectedPixels != stats.inkMask.size.toLong() ||
        expectedPixels != stats.edgeCoverage.size.toLong()
    ) {
        val bounds = stats.inkBounds
        val corners = arrayOf(
            Offset(stats.bounds.left + bounds.left, stats.bounds.top + bounds.top),
            Offset(stats.bounds.left + bounds.right, stats.bounds.top + bounds.top),
            Offset(stats.bounds.left + bounds.right, stats.bounds.top + bounds.bottom),
            Offset(stats.bounds.left + bounds.left, stats.bounds.top + bounds.bottom),
        )
        val extent = pixelHalfExtentOnAxis(axis)
        return (corners.minOf { it.x * axis.x + it.y * axis.y } - extent) to
            (corners.maxOf { it.x * axis.x + it.y * axis.y } + extent)
    }

    var minimum = Float.POSITIVE_INFINITY
    var maximum = Float.NEGATIVE_INFINITY
    for (y in 0 until height) {
        for (x in 0 until width) {
            val index = y * width + x
            val solid = (stats.inkMask[index].toInt() and 0xFF) >= 128
            val edge = (stats.edgeCoverage[index].toInt() and 0xFF) >= 128
            if (!solid && !edge) continue
            val globalX = stats.bounds.left + x + 0.5f
            val globalY = stats.bounds.top + y + 0.5f
            val projection = globalX * axis.x + globalY * axis.y
            minimum = min(minimum, projection)
            maximum = max(maximum, projection)
        }
    }

    if (!minimum.isFinite() || !maximum.isFinite()) {
        val bounds = stats.inkBounds
        val corners = arrayOf(
            Offset(stats.bounds.left + bounds.left, stats.bounds.top + bounds.top),
            Offset(stats.bounds.left + bounds.right, stats.bounds.top + bounds.top),
            Offset(stats.bounds.left + bounds.right, stats.bounds.top + bounds.bottom),
            Offset(stats.bounds.left + bounds.left, stats.bounds.top + bounds.bottom),
        )
        val extent = pixelHalfExtentOnAxis(axis)
        return (corners.minOf { it.x * axis.x + it.y * axis.y } - extent) to
            (corners.maxOf { it.x * axis.x + it.y * axis.y } + extent)
    }

    val halfExtent = pixelHalfExtentOnAxis(axis)
    return (minimum - halfExtent) to (maximum + halfExtent)
}

/**
 * 根据相邻字符测得的字格间隔计算局部背景清理区域。
 * 左右边缘受相邻字符中点保护；上下边界直接来自真实墨迹/抗锯齿像素投影，
 * 避免倾斜字符的轴对齐包围框把清理范围扩展到相邻文字行。
 */
private fun replacementEraseBoundsFromBaseline(
    targetCenter: Offset,
    advanceAxis: Offset,
    baselineAxis: Offset,
    baselineProjection: Float,
    neighbourPositions: List<Float>,
    cellMinAdvance: Float,
    cellMaxAdvance: Float,
    glyphHeight: Float,
    actualInkAlongBounds: Pair<Float, Float>,
    actualInkCrossBounds: Pair<Float, Float>,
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

    // 清理边界来自真实像素分隔符之间的字符格，邻字中点只负责保护相邻笔画。
    val leftLimit = previousPosition?.let { (it + targetPosition) * 0.5f + 0.75f }
        ?: cellMinAdvance
    val rightLimit = nextPosition?.let { (it + targetPosition) * 0.5f - 0.75f }
        ?: cellMaxAdvance
    val eraseMargin = max(2f, min(4f, glyphHeight.coerceAtLeast(1f) * 0.10f))
    val eraseLeft = min(cellMinAdvance, actualInkAlongBounds.first) - eraseMargin
    val eraseRight = max(cellMaxAdvance, actualInkAlongBounds.second) + eraseMargin
    val intervalIsValid = leftLimit < rightLimit
    val finalLeft = if (intervalIsValid) eraseLeft.coerceAtLeast(leftLimit) else cellMinAdvance
    val finalRight = if (intervalIsValid) eraseRight.coerceAtMost(rightLimit) else cellMaxAdvance

    val crossPadding = max(2f, min(3f, glyphHeight.coerceAtLeast(1f) * 0.08f))
    val fallbackTop = baselineProjection - glyphHeight.coerceAtLeast(1f)
    val fallbackBottom = baselineProjection
    val crossTop = (actualInkCrossBounds.first.takeIf { it.isFinite() } ?: fallbackTop) -
        crossPadding
    val crossBottom = (actualInkCrossBounds.second.takeIf { it.isFinite() } ?: fallbackBottom) +
        crossPadding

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

private data class GlyphSampleCell(
    val cropBounds: IntRect,
    val advanceAxis: Offset,
    val crossAxis: Offset,
    val minAdvance: Float,
    val maxAdvance: Float,
    val minCross: Float,
    val maxCross: Float,
    val isVertical: Boolean,
    // 首次像素分割确认的原图前景像素，后续统计直接复用，避免小数点被二次阈值漏掉。
    val sourceInkPixelIndices: IntArray,
) {
    fun contains(globalX: Float, globalY: Float): Boolean {
        val along = globalX * advanceAxis.x + globalY * advanceAxis.y
        val across = globalX * crossAxis.x + globalY * crossAxis.y
        return along >= minAdvance && along < maxAdvance &&
            across >= minCross && across < maxCross
    }
}


private data class ScannedImageGlyph(
    val cell: GlyphSampleCell,
    val lineId: Int,
    val inkStart: Float,
    val inkEnd: Float,
)

private data class PixelTextComponent(
    val label: Int,
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
    val area: Int,
    val centerX: Float,
    val centerY: Float,
    val minCross: Float,
    val maxCross: Float,
)

private class IntArrayBuffer(initialCapacity: Int = 256) {
    private var values = IntArray(initialCapacity.coerceAtLeast(8))
    var size: Int = 0
        private set

    fun add(value: Int) {
        if (size == values.size) values = values.copyOf(values.size * 2)
        values[size++] = value
    }

    fun toIntArray(): IntArray = values.copyOf(size)
}

/**
 * 只从整张原图像素建立文字行和字符格。OCR 坐标不会传入此函数。
 * 先估计局部背景，再按墨迹连通组件聚合文字行，最后用行内真实空白分割字符。
 */

private data class TargetLocalPixelScan(
    val glyphs: List<ScannedImageGlyph>,
    val ocrCharacters: List<OcrCharacterRegion>,
)

/**
 * OCR 四边形只用于确定局部搜索邻域；ROI 内的真实字符格仍由原始像素建立。
 * 全图扫描失败时，此路径能独立定位目标所在行/列，不用 OCR 框伪造字形边界。
 */
/**
 * The receipt reference uses adaptive Gaussian foreground extraction (block=25, C=11).
 * Android applies the same local preprocessing, then reuses the common geometric
 * projection/blank-gap segmenter on a binary view. Returned pixel indices still
 * address the original-resolution ROI; later glyph sampling reads the original image.
 */
private fun scanTargetRoiWithAdaptiveGaussianMask(
    source: Bitmap,
    left: Int,
    top: Int,
    width: Int,
    height: Int,
    diagnostics: MutableList<String>,
): List<ScannedImageGlyph> {
    require(width >= 3 && height >= 3) {
        "LOCAL_ADAPTIVE_ROI_TOO_SMALL: " + width + "x" + height
    }
    var sourceRoi: Bitmap? = null
    val rgba = Mat()
    val gray = Mat()
    val foreground = Mat()
    try {
        val roiBitmap = Bitmap.createBitmap(source, left, top, width, height)
        sourceRoi = roiBitmap
        Utils.bitmapToMat(roiBitmap, rgba)
        when (rgba.channels()) {
            4 -> Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGBA2GRAY)
            3 -> Imgproc.cvtColor(rgba, gray, Imgproc.COLOR_RGB2GRAY)
            else -> error("LOCAL_ADAPTIVE_CHANNELS_INVALID: " + rgba.channels())
        }
        var blockSize = min(25, min(width, height))
        if (blockSize % 2 == 0) blockSize--
        blockSize = blockSize.coerceAtLeast(3)
        Imgproc.adaptiveThreshold(
            gray,
            foreground,
            255.0,
            Imgproc.ADAPTIVE_THRESH_GAUSSIAN_C,
            Imgproc.THRESH_BINARY_INV,
            blockSize,
            11.0,
        )
        val foregroundCount = Core.countNonZero(foreground)
        val totalPixels = width.toLong() * height
        val foregroundBytes = ByteArray(width * height)
        val bytesRead = foreground.get(0, 0, foregroundBytes)
        check(bytesRead == foregroundBytes.size) {
            "LOCAL_ADAPTIVE_MASK_READ_SHORT: expected " + foregroundBytes.size +
                " bytes, got " + bytesRead
        }
        diagnostics += "局部前景提取：Adaptive Gaussian；blockSize=" + blockSize +
            "；C=11；前景像素=" + foregroundCount + "/" + totalPixels +
            "（" + (foregroundCount * 100f / totalPixels.toFloat()).formatDiagnostic(2) + "%）。"
        if (foregroundCount == 0) {
            diagnostics += "局部前景提取失败：自适应阈值没有任何前景像素。"
            return emptyList()
        }

        diagnostics += "局部几何分割：直接使用 Adaptive Gaussian 原始掩码，在原尺寸前景像素上执行连通组件、阅读方向、行列投影与真实空白段分析；不重新扫描黑白预览图。"
        return scanWholeImageForGlyphs(roiBitmap, diagnostics, foregroundBytes)
    } finally {
        sourceRoi?.takeIf { !it.isRecycled }?.recycle()
        rgba.release()
        gray.release()
        foreground.release()
    }
}

private fun scanTargetLocalRoisForGlyphs(
    source: Bitmap,
    selectedCharacters: List<OcrCharacterRegion>,
    allOcrCharacters: List<OcrCharacterRegion>,
    diagnostics: MutableList<String>,
): TargetLocalPixelScan {
    val collectedGlyphs = ArrayList<ScannedImageGlyph>()
    val collectedLabels = LinkedHashMap<Int, OcrCharacterRegion>()
    val maxRoiPixels = 3_000_000L

    selectedCharacters.forEachIndexed { targetIndex, target ->
        val points = target.quadrilateral
        if (points.size != 4) {
            diagnostics += "局部精扫跳过目标 " + target.text + "#" + target.id +
                "：OCR 四边形不是 4 个点。"
            return@forEachIndexed
        }
        val advanceVector = if (target.isVertical) {
            Offset(points[3].x - points[0].x, points[3].y - points[0].y)
        } else {
            Offset(points[1].x - points[0].x, points[1].y - points[0].y)
        }
        val advanceLength = hypot(advanceVector.x, advanceVector.y)
        if (!advanceLength.isFinite() || advanceLength < 1f) {
            diagnostics += "局部精扫跳过目标 " + target.text + "#" + target.id +
                "：推进轴长度无效 " + advanceLength.formatDiagnostic() + "px。"
            return@forEachIndexed
        }
        val advanceAxis = Offset(advanceVector.x / advanceLength, advanceVector.y / advanceLength)
        val crossAxis = Offset(-advanceAxis.y, advanceAxis.x)
        fun along(point: Offset) = point.x * advanceAxis.x + point.y * advanceAxis.y
        fun across(point: Offset) = point.x * crossAxis.x + point.y * crossAxis.y

        val alongValues = points.map(::along)
        val crossValues = points.map(::across)
        val minAlong = alongValues.minOrNull() ?: return@forEachIndexed
        val maxAlong = alongValues.maxOrNull() ?: return@forEachIndexed
        val minCross = crossValues.minOrNull() ?: return@forEachIndexed
        val maxCross = crossValues.maxOrNull() ?: return@forEachIndexed
        val crossSpan = (maxCross - minCross).coerceAtLeast(4f)
        val alongPadding = max(120f, crossSpan * 10f)
        val crossPadding = max(18f, crossSpan * 0.85f)

        val roiCorners = listOf(
            Offset(advanceAxis.x * (minAlong - alongPadding) + crossAxis.x * (minCross - crossPadding),
                advanceAxis.y * (minAlong - alongPadding) + crossAxis.y * (minCross - crossPadding)),
            Offset(advanceAxis.x * (maxAlong + alongPadding) + crossAxis.x * (minCross - crossPadding),
                advanceAxis.y * (maxAlong + alongPadding) + crossAxis.y * (minCross - crossPadding)),
            Offset(advanceAxis.x * (maxAlong + alongPadding) + crossAxis.x * (maxCross + crossPadding),
                advanceAxis.y * (maxAlong + alongPadding) + crossAxis.y * (maxCross + crossPadding)),
            Offset(advanceAxis.x * (minAlong - alongPadding) + crossAxis.x * (maxCross + crossPadding),
                advanceAxis.y * (minAlong - alongPadding) + crossAxis.y * (maxCross + crossPadding)),
        )
        val left = kotlin.math.floor(roiCorners.minOf { it.x }).toInt().coerceIn(0, source.width - 1)
        val top = kotlin.math.floor(roiCorners.minOf { it.y }).toInt().coerceIn(0, source.height - 1)
        val right = kotlin.math.ceil(roiCorners.maxOf { it.x }).toInt().coerceIn(left + 1, source.width)
        val bottom = kotlin.math.ceil(roiCorners.maxOf { it.y }).toInt().coerceIn(top + 1, source.height)
        val roiWidth = right - left
        val roiHeight = bottom - top
        val roiPixels = roiWidth.toLong() * roiHeight
        diagnostics += "局部 ROI " + (targetIndex + 1) + "/" + selectedCharacters.size +
            "：目标 " + target.text + "#" + target.id +
            "；范围 (" + left + "," + top + ")–(" + right + "," + bottom + ")" +
            "；尺寸 " + roiWidth + "×" + roiHeight + "px；像素 " + roiPixels + "。"
        if (roiPixels !in 9..maxRoiPixels) {
            diagnostics += "局部 ROI 拒绝：像素数超出 9.." + maxRoiPixels + " 安全范围。"
            return@forEachIndexed
        }

        val localDiagnostics = mutableListOf<String>()
        val localGlyphs = try {
            scanTargetRoiWithAdaptiveGaussianMask(
                source = source,
                left = left,
                top = top,
                width = roiWidth,
                height = roiHeight,
                diagnostics = localDiagnostics,
            )
        } catch (failure: Throwable) {
            diagnostics += "局部 ROI 自适应阈值/扫描异常：" +
                failure.javaClass.name + ": " + failure.message
            diagnostics += "局部异常堆栈：\\n" + failure.stackTraceToString()
            emptyList()
        }
        diagnostics += localDiagnostics.map { "局部扫描：" + it }
        if (localGlyphs.isEmpty()) {
            diagnostics += "局部 ROI 扫描仍为 0 字格；此 ROI 的阶段统计已完整保留。"
            return@forEachIndexed
        }

        val localLabels = allOcrCharacters.filter { label ->
            if (label.quadrilateral.size != 4) return@filter false
            val anchor = centerOf(label.quadrilateral)
            anchor.x >= left && anchor.x < right && anchor.y >= top && anchor.y < bottom
        }
        if (localLabels.none { it.id == target.id }) {
            diagnostics += "局部 ROI 没有包含选中标签 " + target.text + "#" + target.id +
                "；单独保留目标锚点用于关联。"
            collectedLabels[target.id] = target
        }
        localLabels.forEach { collectedLabels[it.id] = it }

        val targetCenter = centerOf(points)
        val targetCross = across(targetCenter)
        val lineToken = (targetCross / 4f).roundToInt() * 100_000
        localGlyphs.forEach { glyph ->
            val cell = glyph.cell
            val advanceOffset = left * cell.advanceAxis.x + top * cell.advanceAxis.y
            val crossOffset = left * cell.crossAxis.x + top * cell.crossAxis.y
            val globalInkIndices = IntArray(cell.sourceInkPixelIndices.size) { index ->
                val localIndex = cell.sourceInkPixelIndices[index]
                val localY = localIndex / roiWidth
                val localX = localIndex - localY * roiWidth
                require(localX in 0 until roiWidth && localY in 0 until roiHeight) {
                    "局部像素索引越界：" + localIndex + "，ROI=" + roiWidth + "x" + roiHeight
                }
                (top + localY) * source.width + left + localX
            }
            val globalCell = cell.copy(
                cropBounds = IntRect(
                    cell.cropBounds.left + left,
                    cell.cropBounds.top + top,
                    cell.cropBounds.right + left,
                    cell.cropBounds.bottom + top,
                ),
                minAdvance = cell.minAdvance + advanceOffset,
                maxAdvance = cell.maxAdvance + advanceOffset,
                minCross = cell.minCross + crossOffset,
                maxCross = cell.maxCross + crossOffset,
                sourceInkPixelIndices = globalInkIndices,
            )
            collectedGlyphs += glyph.copy(
                cell = globalCell,
                lineId = lineToken + glyph.lineId,
                inkStart = glyph.inkStart + advanceOffset,
                inkEnd = glyph.inkEnd + advanceOffset,
            )
        }
        diagnostics += "局部 ROI 成功：像素字符格 " + localGlyphs.size +
            " 个；OCR 标签 " + localLabels.size + " 个；坐标已映射回原图。"
    }

    val uniqueGlyphs = ArrayList<ScannedImageGlyph>()
    collectedGlyphs.forEach { candidate ->
        val candidateCenter = pixelCellCenter(candidate.cell)
        val duplicateIndex = uniqueGlyphs.indexOfFirst { existing ->
            val existingCenter = pixelCellCenter(existing.cell)
            hypot(candidateCenter.x - existingCenter.x, candidateCenter.y - existingCenter.y) < 1.25f &&
                candidate.cell.isVertical == existing.cell.isVertical
        }
        if (duplicateIndex < 0) uniqueGlyphs += candidate
        else if (candidate.cell.sourceInkPixelIndices.size >
            uniqueGlyphs[duplicateIndex].cell.sourceInkPixelIndices.size
        ) uniqueGlyphs[duplicateIndex] = candidate
    }
    diagnostics += "局部精扫汇总：合并前 " + collectedGlyphs.size +
        " 个字符格；去重后 " + uniqueGlyphs.size + " 个；OCR 标签 " +
        collectedLabels.size + " 个。"
    return TargetLocalPixelScan(
        glyphs = uniqueGlyphs.sortedWith(compareBy<ScannedImageGlyph> { it.lineId }.thenBy { it.inkStart }),
        ocrCharacters = collectedLabels.values.toList(),
    )
}

private fun needsTargetLocalPixelScan(
    selectedCharacters: List<OcrCharacterRegion>,
    replacements: List<String>,
    association: PixelSemanticAssociationResult?,
): Boolean {
    if (association == null) return true
    val matchedIds = association.labelsByGlyphIndex.values.mapTo(mutableSetOf()) { it.id }
    if (selectedCharacters.any { it.id !in matchedIds }) return true
    return selectedCharacters.zip(replacements).any { (target, replacement) ->
        if (replacement.isBlank() || replacement == target.text) {
            false
        } else {
            association.labelsByGlyphIndex.any { (glyphIndex, label) ->
                glyphIndex in association.glyphs.indices &&
                    label.text == replacement && label.id != target.id
            }.not()
        }
    }
}

private fun scanWholeImageForGlyphs(
    source: Bitmap,
    diagnostics: MutableList<String>,
    foregroundMaskOverride: ByteArray? = null,
): List<ScannedImageGlyph> {
    val width = source.width
    val height = source.height
    val pixelCountLong = width.toLong() * height
    if (width < 3 || height < 3 || pixelCountLong !in 1..Int.MAX_VALUE.toLong()) {
        diagnostics += "输入图像尺寸无效：${width}×${height}px。"
        return emptyList()
    }
    val pixelCount = pixelCountLong.toInt()

    try {
        System.loadLibrary("opencv_java4")
    } catch (failure: Throwable) {
        throw IllegalStateException(
            "无法加载 OpenCV 图像分析引擎：${failure.message ?: failure.javaClass.simpleName}",
            failure,
        )
    }

    val rgba = Mat()
    val backgroundFine = Mat()
    val background = Mat()
    val backgroundVeryWide = Mat()
    val deltaFine = Mat()
    val deltaBroad = Mat()
    val deltaVeryWide = Mat()
    val binaryMask = Mat()
    val labels = Mat()
    val stats = Mat()
    val centroids = Mat()

    return try {
        if (foregroundMaskOverride == null) {
        Utils.bitmapToMat(source, rgba)

        // 双尺度 RGB 局部背景：细尺度捕获窄笔画，宽尺度适应渐变、阴影和不均匀纸面。
        val shortSide = min(width, height)
        var fineKernelSize = (shortSide * 0.0075f).roundToInt().coerceIn(5, 31)
        if (fineKernelSize % 2 == 0) fineKernelSize++
        var broadKernelSize = (shortSide * 0.022f).roundToInt().coerceIn(11, 81)
        if (broadKernelSize % 2 == 0) broadKernelSize++
        if (broadKernelSize <= fineKernelSize) broadKernelSize = fineKernelSize + 2
        var veryWideKernelSize = (shortSide * 0.06f).roundToInt().coerceIn(21, 255)
        if (veryWideKernelSize % 2 == 0) veryWideKernelSize++
        if (veryWideKernelSize <= broadKernelSize) veryWideKernelSize = broadKernelSize + 2
        diagnostics += "背景估计核尺寸：细尺度 ${fineKernelSize}px，宽尺度 ${broadKernelSize}px，超宽尺度 ${veryWideKernelSize}px。"

        Imgproc.GaussianBlur(
            rgba,
            backgroundFine,
            CvSize(fineKernelSize.toDouble(), fineKernelSize.toDouble()),
            0.0,
        )
        Imgproc.GaussianBlur(
            rgba,
            background,
            CvSize(broadKernelSize.toDouble(), broadKernelSize.toDouble()),
            0.0,
        )
        Imgproc.GaussianBlur(
            rgba,
            backgroundVeryWide,
            CvSize(veryWideKernelSize.toDouble(), veryWideKernelSize.toDouble()),
            0.0,
        )
        // 三种背景尺度分别保留细笔画、普通字号和超大/粗体笔画的局部 RGB 对比。
        Core.absdiff(backgroundFine, rgba, deltaFine)
        Core.absdiff(background, rgba, deltaBroad)
        Core.absdiff(backgroundVeryWide, rgba, deltaVeryWide)

        val channels = rgba.channels()
        check(channels >= 3) { "原图颜色通道不足，无法执行 RGB 像素分割" }
        val rowBytes = width * channels
        val fineRow = ByteArray(rowBytes)
        val broadRow = ByteArray(rowBytes)
        val veryWideRow = ByteArray(rowBytes)
        val sourceRow = ByteArray(rowBytes)
        // 每个原图像素保留完整 16 位 RGB 对比距离；不因节省内存而降低扫描精度。
        val contrastByPixel = ShortArray(pixelCount)
        val contrastHistogram = IntArray(443)
        for (y in 0 until height) {
            check(deltaFine.get(y, 0, fineRow) > 0)
            check(deltaBroad.get(y, 0, broadRow) > 0)
            check(deltaVeryWide.get(y, 0, veryWideRow) > 0)
            if (channels >= 4) check(rgba.get(y, 0, sourceRow) > 0)
            val rowOffset = y * width
            for (x in 0 until width) {
                val offset = x * channels
                val sourceAlpha = if (channels >= 4) {
                    sourceRow[offset + 3].toInt() and 0xFF
                } else {
                    255
                }
                if (sourceAlpha < 8) {
                    // 透明像素可能保留任意隐藏 RGB；不可见颜色不能成为前景候选。
                    contrastByPixel[rowOffset + x] = 0
                    contrastHistogram[0]++
                    continue
                }
                val fineRed = fineRow[offset].toInt() and 0xFF
                val fineGreen = fineRow[offset + 1].toInt() and 0xFF
                val fineBlue = fineRow[offset + 2].toInt() and 0xFF
                val broadRed = broadRow[offset].toInt() and 0xFF
                val broadGreen = broadRow[offset + 1].toInt() and 0xFF
                val broadBlue = broadRow[offset + 2].toInt() and 0xFF
                val veryWideRed = veryWideRow[offset].toInt() and 0xFF
                val veryWideGreen = veryWideRow[offset + 1].toInt() and 0xFF
                val veryWideBlue = veryWideRow[offset + 2].toInt() and 0xFF
                val fineDistance = sqrt(
                    (fineRed * fineRed + fineGreen * fineGreen + fineBlue * fineBlue).toFloat()
                ).roundToInt()
                val broadDistance = sqrt(
                    (broadRed * broadRed + broadGreen * broadGreen + broadBlue * broadBlue).toFloat()
                ).roundToInt()
                val veryWideDistance = sqrt(
                    (veryWideRed * veryWideRed + veryWideGreen * veryWideGreen +
                        veryWideBlue * veryWideBlue).toFloat()
                ).roundToInt()
                // 细尺度是主要前景证据；宽尺度只补偿粗笔画与渐变背景，
                // 不再直接取三尺度最大值，否则纸纹、虚线和边框会被放大成整片前景。
                val multiscaleContrast = max(
                    fineDistance,
                    max(
                        (broadDistance * 0.35f).roundToInt(),
                        (veryWideDistance * 0.15f).roundToInt(),
                    ),
                )
                val contrast = (multiscaleContrast * sourceAlpha / 255f)
                    .roundToInt()
                    .coerceIn(0, 442)
                contrastByPixel[rowOffset + x] = contrast.toShort()
                contrastHistogram[contrast]++
            }
        }

        // 全图 Otsu 提供统一基准；随后按局部图块分别估计阈值，适应不同区域的对比度。
        fun otsuThreshold(histogram: IntArray, sampleCount: Int): Int {
            if (sampleCount <= 0) return 12
            val totalWeighted = histogram.indices.sumOf { it.toLong() * histogram[it] }
            var backgroundSamples = 0L
            var backgroundWeighted = 0L
            var maximumVariance = -1.0
            var threshold = 12
            for (candidate in histogram.indices) {
                backgroundSamples += histogram[candidate]
                backgroundWeighted += candidate.toLong() * histogram[candidate]
                val foregroundSamples = sampleCount.toLong() - backgroundSamples
                if (backgroundSamples == 0L || foregroundSamples == 0L) continue
                val backgroundMean = backgroundWeighted.toDouble() / backgroundSamples
                val foregroundMean =
                    (totalWeighted - backgroundWeighted).toDouble() / foregroundSamples
                val difference = backgroundMean - foregroundMean
                val variance = backgroundSamples.toDouble() * foregroundSamples *
                    difference * difference
                if (variance > maximumVariance) {
                    maximumVariance = variance
                    threshold = candidate
                }
            }
            return threshold
        }

        val globalContrastFloor = otsuThreshold(contrastHistogram, pixelCount).coerceIn(8, 28)
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.IMAGE_ANALYSIS,
            TextReplacementStageState.PASS,
            "原图 ${width}×${height}px；RGB 通道 ${channels}；三尺度局部背景模型",
            "全局 Otsu=${globalContrastFloor}；背景细/宽/超宽核=${fineKernelSize}/${broadKernelSize}/${veryWideKernelSize}px",
        )
        val thresholdTileSize = (shortSide / 10).coerceIn(64, 256)
        val thresholdColumns = (width + thresholdTileSize - 1) / thresholdTileSize
        val thresholdRows = (height + thresholdTileSize - 1) / thresholdTileSize
        val thresholdGrid = Array(thresholdRows) { IntArray(thresholdColumns) }

        for (tileY in 0 until thresholdRows) {
            val top = tileY * thresholdTileSize
            val bottom = min(height, top + thresholdTileSize)
            for (tileX in 0 until thresholdColumns) {
                val left = tileX * thresholdTileSize
                val right = min(width, left + thresholdTileSize)
                val localHistogram = IntArray(443)
                var localCount = 0
                for (y in top until bottom) {
                    val rowOffset = y * width
                    for (x in left until right) {
                        localHistogram[contrastByPixel[rowOffset + x].toInt() and 0xFFFF]++
                        localCount++
                    }
                }
                val localThreshold = otsuThreshold(localHistogram, localCount).coerceIn(6, 30)
                // 局部数据占多数，全图基准保留稳定性；避免极端纹理让单块阈值跳变。
                thresholdGrid[tileY][tileX] =
                    (globalContrastFloor * 0.35f + localThreshold * 0.65f)
                        .roundToInt()
                        .coerceIn(6, 30)
            }
        }

        // 在阈值图块中心之间双线性插值，消除硬切块边缘造成的字符断裂。
        val localThresholdMap = ByteArray(pixelCount)
        for (y in 0 until height) {
            val gridY = ((y + 0.5f) / thresholdTileSize - 0.5f)
                .coerceIn(0f, (thresholdRows - 1).toFloat())
            val y0 = kotlin.math.floor(gridY).toInt()
            val y1 = min(thresholdRows - 1, y0 + 1)
            val fy = gridY - y0
            val rowOffset = y * width
            for (x in 0 until width) {
                val gridX = ((x + 0.5f) / thresholdTileSize - 0.5f)
                    .coerceIn(0f, (thresholdColumns - 1).toFloat())
                val x0 = kotlin.math.floor(gridX).toInt()
                val x1 = min(thresholdColumns - 1, x0 + 1)
                val fx = gridX - x0
                val topThreshold = thresholdGrid[y0][x0] * (1f - fx) +
                    thresholdGrid[y0][x1] * fx
                val bottomThreshold = thresholdGrid[y1][x0] * (1f - fx) +
                    thresholdGrid[y1][x1] * fx
                val interpolated = topThreshold * (1f - fy) + bottomThreshold * fy
                localThresholdMap[rowOffset + x] = interpolated.roundToInt().toByte()
            }
        }

        val foregroundPixels = ByteArray(pixelCount) { index ->
            val contrast = contrastByPixel[index].toInt() and 0xFFFF
            val threshold = localThresholdMap[index].toInt() and 0xFF
            if (contrast >= threshold) 0xFF.toByte() else 0
        }
        val foregroundPixelCount = foregroundPixels.count { (it.toInt() and 0xFF) > 0 }
        diagnostics += "前景分割：全局 Otsu ${globalContrastFloor}；局部网格 ${thresholdColumns}×${thresholdRows}；前景像素 ${foregroundPixelCount}/${pixelCount}（${(foregroundPixelCount * 100f / pixelCount).formatDiagnostic(2)}%）。"
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.FOREGROUND_EXTRACTION,
            if (foregroundPixelCount > 0) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "原图 RGB 对比度与局部阈值图",
            "前景像素 ${foregroundPixelCount}/${pixelCount}",
        )

        // 生成单通道二值掩码供连通组件分析；原图与颜色对比数据不被改写。
        binaryMask.create(height, width, CvType.CV_8UC1)
        binaryMask.put(0, 0, foregroundPixels)
        } else {
            require(foregroundMaskOverride.size == pixelCount) {
                "FOREGROUND_MASK_SIZE_MISMATCH: expected " + pixelCount +
                    " bytes, got " + foregroundMaskOverride.size
            }
            val foregroundCount = foregroundMaskOverride.count {
                (it.toInt() and 0xFF) > 0
            }
            diagnostics += "前景分割：直接使用局部 Adaptive Gaussian 原始掩码；前景像素 " +
                foregroundCount + "/" + pixelCount + "（" +
                (foregroundCount * 100f / pixelCount.toFloat()).formatDiagnostic(2) + "%）；未进行二次 RGB 阈值化。"
            TextReplacementStageTrace.record(
                diagnostics,
                TextReplacementStage.IMAGE_ANALYSIS,
                TextReplacementStageState.PASS,
                "局部 ROI 原始像素；Adaptive Gaussian block/C 已在前序局部预处理完成",
                "局部灰度矩阵 ${width}×${height}px",
            )
            TextReplacementStageTrace.record(
                diagnostics,
                TextReplacementStage.FOREGROUND_EXTRACTION,
                if (foregroundCount > 0) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
                "Adaptive Gaussian 原始掩码",
                "前景像素 ${foregroundCount}/${pixelCount}",
            )
            binaryMask.create(height, width, CvType.CV_8UC1)
            binaryMask.put(0, 0, foregroundMaskOverride)
        }
        deltaFine.release()
        deltaBroad.release()
        deltaVeryWide.release()
        backgroundFine.release()
        background.release()
        backgroundVeryWide.release()
        Imgproc.connectedComponentsWithStats(
            binaryMask,
            labels,
            stats,
            centroids,
            8,
            CvType.CV_32S,
        )
        val labelCount = stats.rows()
        diagnostics += "连通组件：${(labelCount - 1).coerceAtLeast(0)} 个前景组件。"
        if (labelCount <= 1) return emptyList()

        val components = ArrayList<PixelTextComponent>(labelCount - 1)
        // connectedComponentsWithStats 的统计矩阵是 CV_32S，必须用 IntArray 读取。
        val statValues = IntArray(5)
        var unreadableStatsRows = 0
        var invalidStatsRows = 0
        var excludedGlobalBackgroundComponents = 0
        var fallbackComponentCenters = 0
        for (label in 1 until labelCount) {
            if (stats.get(label, 0, statValues) <= 0) {
                unreadableStatsRows++
                continue
            }
            val left = statValues[Imgproc.CC_STAT_LEFT]
            val top = statValues[Imgproc.CC_STAT_TOP]
            val componentWidth = statValues[Imgproc.CC_STAT_WIDTH]
            val componentHeight = statValues[Imgproc.CC_STAT_HEIGHT]
            val area = statValues[Imgproc.CC_STAT_AREA]
            if (componentWidth <= 0 || componentHeight <= 0 || area <= 0) {
                invalidStatsRows++
                continue
            }

            // 该稀疏整幅背景/页面边框保护只适用于全图扫描。
            // 局部 ROI 已经是围绕目标截取的有效搜索区域，不能再把覆盖 ROI 的真实文字行当背景删掉。
            val componentDensity = area.toFloat() /
                (componentWidth.toLong() * componentHeight).coerceAtLeast(1L)
            val coversWholeImage =
                componentWidth >= (width * 0.90f) &&
                componentHeight >= (height * 0.90f) &&
                componentDensity < 0.12f
            if (coversWholeImage && foregroundMaskOverride == null) {
                excludedGlobalBackgroundComponents++
                continue
            }

            // 个别 OpenCV 构建可能无法读取某个组件的浮点质心。
            // 使用真实组件包围盒中心作为方向/行分组的定位后备值；字符轮廓和边界仍只取原始前景像素。
            val center = centroids.get(label, 0)
            val centerX = center?.getOrNull(0)?.toFloat()?.takeIf { it.isFinite() }
            val centerY = center?.getOrNull(1)?.toFloat()?.takeIf { it.isFinite() }
            val componentCenterX: Float
            val componentCenterY: Float
            if (centerX != null && centerY != null) {
                componentCenterX = centerX
                componentCenterY = centerY
            } else {
                fallbackComponentCenters++
                componentCenterX = left + componentWidth * 0.5f
                componentCenterY = top + componentHeight * 0.5f
            }
            components += PixelTextComponent(
                label = label,
                left = left,
                top = top,
                width = componentWidth,
                height = componentHeight,
                area = area,
                centerX = componentCenterX,
                centerY = componentCenterY,
                minCross = 0f,
                maxCross = 0f,
            )
        }
        diagnostics += "组件元数据：有效 ${components.size}；统计读取失败 ${unreadableStatsRows}；统计值无效 ${invalidStatsRows}；全图背景组件排除 ${excludedGlobalBackgroundComponents}；包围盒中心回退 ${fallbackComponentCenters}。"
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.CONNECTED_COMPONENTS,
            if (components.isNotEmpty()) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "二值前景掩码；连通性=8 邻域",
            "有效组件 ${components.size}；标签组件 ${(labelCount - 1).coerceAtLeast(0)}",
            "统计读取失败=${unreadableStatsRows}；无效统计=${invalidStatsRows}；全图背景排除=${excludedGlobalBackgroundComponents}；质心回退=${fallbackComponentCenters}",
        )
        if (components.isEmpty()) {
            diagnostics += if (foregroundMaskOverride != null) {
                "局部掩码已有前景连通标签，但组件统计均无效；保留组件元数据计数用于诊断。"
            } else {
                "全图背景/透明像素过滤后没有可用前景组件。"
            }
            return emptyList()
        }

        // 方向候选只使用有一定面积的主体组件；小数点、标点仍保留在 components，
        // 但不让单像素噪点参与方向估计。
        val initialDirectionComponents = components.filter {
            it.area >= 2 && max(it.width, it.height) >= 2
        }
        val bodyScaleSamples = initialDirectionComponents
            .filter { it.area >= 4 && max(it.width, it.height) >= 3 }
            .map { max(it.width, it.height).toFloat() }
        val componentScale = median(
            bodyScaleSamples.ifEmpty {
                initialDirectionComponents.map { max(it.width, it.height).toFloat() }
            },
            6f,
        ).coerceAtLeast(2f)

        // 长度远超主体字号、厚度又极小的连通组件更像分隔线/边框，而非字符笔画。
        // 仅排除极端长细装饰线；大字号字符、宽字形和粘连文字仍保留。
        val decorativeLineLabels = initialDirectionComponents
            .filter { component ->
                val major = max(component.width, component.height).toFloat()
                val minor = min(component.width, component.height).toFloat()
                val aspectRatio = major / minor.coerceAtLeast(1f)
                major >= max(componentScale * 8f, width * 0.24f) &&
                    minor <= max(3f, componentScale * 1.05f) &&
                    aspectRatio >= 12f
            }
            .mapTo(mutableSetOf()) { it.label }
        val textComponents = components.filter { it.label !in decorativeLineLabels }
        val directionComponents = initialDirectionComponents.filter {
            it.label !in decorativeLineLabels
        }
        diagnostics += "组件筛选：主体组件 ${initialDirectionComponents.size}；装饰线/边框排除 ${decorativeLineLabels.size}；方向估计组件 ${directionComponents.size}。"

        // 允许任意倾斜角度，而不是只在“横向 ±38° / 纵向 ±38°”之间二选一。
        // 同时把两张相互独立的文字方向分开处理，例如横排正文旁边的竖排注释。
        data class NeighborPair(
            val firstLabel: Int,
            val secondLabel: Int,
            val angleDegrees: Float,
            val scale: Float,
        )
        val pairByLabels = LinkedHashMap<Long, NeighborPair>()

        fun addDirectionPair(first: PixelTextComponent, second: PixelTextComponent) {
            if (first.label == second.label) return
            val firstScale = max(first.width, first.height).toFloat().coerceAtLeast(2f)
            val secondScale = max(second.width, second.height).toFloat().coerceAtLeast(2f)
            val sizeRatio = max(firstScale, secondScale) / min(firstScale, secondScale)
            if (sizeRatio > 3.5f) return

            val pairScale = sqrt(firstScale * secondScale).coerceAtLeast(2f)
            val dx = second.centerX - first.centerX
            val dy = second.centerY - first.centerY
            val distance = hypot(dx, dy)
            if (distance < pairScale * 0.45f || distance > pairScale * 4.5f) return

            // 文字行方向按 180° 轴向归一化，正反方向视为同一方向。
            val rawAngle = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble())).toFloat()
            val angle = ((rawAngle % 180f) + 180f) % 180f
            val lowLabel = min(first.label, second.label)
            val highLabel = max(first.label, second.label)
            val key = (lowLabel.toLong() shl 32) or (highLabel.toLong() and 0xFFFFFFFFL)
            pairByLabels.putIfAbsent(
                key,
                NeighborPair(lowLabel, highLabel, angle, pairScale),
            )
        }

        // 从横向、纵向两个空间排序中收集局部邻居，再用标签对去重。
        // 不用固定的全局距离门槛，以免不同字号互相挤掉邻接关系。
        val byX = directionComponents.sortedWith(compareBy<PixelTextComponent> { it.centerX }
            .thenBy { it.centerY })
        for (i in byX.indices) {
            val first = byX[i]
            for (j in i + 1 until min(byX.size, i + 25)) {
                addDirectionPair(first, byX[j])
            }
        }
        val byY = directionComponents.sortedWith(compareBy<PixelTextComponent> { it.centerY }
            .thenBy { it.centerX })
        for (i in byY.indices) {
            val first = byY[i]
            for (j in i + 1 until min(byY.size, i + 25)) {
                addDirectionPair(first, byY[j])
            }
        }
        val directionPairs = pairByLabels.values.toList()

        fun axialAngleDistance(first: Float, second: Float): Float {
            val difference = abs(first - second) % 180f
            return min(difference, 180f - difference)
        }

        data class DirectionMode(
            val components: List<PixelTextComponent>,
            val advanceAxis: Offset,
            val isVertical: Boolean,
        )

        // 用 5° 方向直方图找峰值，再对峰值附近的实际邻接角取轴向平均。
        // 方向峰至少需要 4 条邻接证据；低票数纹理方向不会单独形成文字行。
        val directionHistogram = IntArray(36)
        directionPairs.forEach { pair ->
            val bin = (pair.angleDegrees / 5f).roundToInt().coerceIn(0, 35)
            directionHistogram[bin]++
        }

        fun directionPeakScore(bin: Int): Int {
            var score = 0
            for (offset in -1..1) {
                score += directionHistogram[(bin + offset + 36) % 36]
            }
            return score
        }

        fun directionAxis(angleDegrees: Float): Offset {
            val normalized = if (angleDegrees > 90f) angleDegrees - 180f else angleDegrees
            val radians = Math.toRadians(normalized.toDouble())
            return Offset(cos(radians).toFloat(), sin(radians).toFloat())
        }

        val selectedDirectionAngles = mutableListOf<Float>()
        for (attempt in 0 until 3) {
            val peak = (0 until 36)
                .filter { bin ->
                    selectedDirectionAngles.all { selected ->
                        axialAngleDistance(bin * 5f, selected) >= 25f
                    }
                }
                .maxByOrNull(::directionPeakScore)
                ?: break
            val peakCenter = peak * 5f
            val inliers = directionPairs.filter {
                axialAngleDistance(it.angleDegrees, peakCenter) <= 12f
            }
            val minimumSupport = if (selectedDirectionAngles.isEmpty()) {
                4
            } else {
                max(4, (directionPairs.count {
                    axialAngleDistance(it.angleDegrees, selectedDirectionAngles.first()) <= 12f
                } * 0.60f).roundToInt())
            }
            if (inliers.size < minimumSupport) break

            // 轴向角平均使用双角度，避免 1° 与 179° 被错误平均成 90°。
            val doubleAngles = inliers.map {
                Math.toRadians(it.angleDegrees.toDouble() * 2.0)
            }
            val meanCos = doubleAngles.map(::cos).average()
            val meanSin = doubleAngles.map(::sin).average()
            val angle = (
                Math.toDegrees(atan2(meanSin, meanCos)) * 0.5
            ).let { value -> if (value < 0.0) (value + 180.0).toFloat() else value.toFloat() }

            if (selectedDirectionAngles.none { axialAngleDistance(it, angle) < 25f }) {
                selectedDirectionAngles += angle
            } else {
                break
            }
        }

        // 没有足够邻接证据时，不猜方向，按水平默认轴继续扫描；之后仍要求 OCR 标签
        // 能唯一落到像素字符格，否则停止替换，不会回退使用 OCR 框画字符。
        if (selectedDirectionAngles.isEmpty()) selectedDirectionAngles += 0f

        val supportsByLabel = Array(directionComponents.size) { IntArray(selectedDirectionAngles.size) }
        val directionComponentIndex = directionComponents.withIndex().associate { it.value.label to it.index }
        directionPairs.forEach { pair ->
            selectedDirectionAngles.forEachIndexed { modeIndex, angle ->
                if (axialAngleDistance(pair.angleDegrees, angle) <= 12f) {
                    directionComponentIndex[pair.firstLabel]?.let { supportsByLabel[it][modeIndex]++ }
                    directionComponentIndex[pair.secondLabel]?.let { supportsByLabel[it][modeIndex]++ }
                }
            }
        }

        val modeComponentLists = Array(selectedDirectionAngles.size) { mutableListOf<PixelTextComponent>() }
        val undecidedComponents = mutableListOf<PixelTextComponent>()
        directionComponents.forEachIndexed { index, component ->
            val scores = supportsByLabel[index]
            val highest = scores.maxOrNull() ?: 0
            val bestModes = scores.indices.filter { scores[it] == highest && highest > 0 }
            if (bestModes.size == 1) {
                modeComponentLists[bestModes.single()] += component
            } else {
                undecidedComponents += component
            }
        }

        // 标点/小数点等没有方向邻居的组件，按像素距离并入最近的已确认文字方向。
        undecidedComponents.forEach { component ->
            val nearestMode = modeComponentLists.indices.mapNotNull { modeIndex ->
                val peers = modeComponentLists[modeIndex]
                val nearest = peers.minOfOrNull { peer ->
                    hypot(peer.centerX - component.centerX, peer.centerY - component.centerY)
                } ?: return@mapNotNull null
                modeIndex to nearest
            }.minByOrNull { it.second }
            if (nearestMode != null && nearestMode.second <= componentScale * 5f) {
                modeComponentLists[nearestMode.first] += component
            } else {
                val fallback = selectedDirectionAngles.indices.maxByOrNull { modeIndex ->
                    modeComponentLists[modeIndex].size
                } ?: 0
                modeComponentLists[fallback] += component
            }
        }

        // 极小组件（例如单像素点）不能参加方向投票，但若紧邻真实文字，
        // 仍可能是低分辨率小数点或标点；只在近邻范围内保留，远处孤立噪点丢弃。
        val directionalLabels = directionComponentIndex.keys
        textComponents.filter {
            it.label !in directionalLabels && it.label !in decorativeLineLabels
        }.forEach { component ->
            val nearestMode = modeComponentLists.indices.mapNotNull { modeIndex ->
                val nearest = modeComponentLists[modeIndex].minOfOrNull { peer ->
                    hypot(peer.centerX - component.centerX, peer.centerY - component.centerY)
                } ?: return@mapNotNull null
                modeIndex to nearest
            }.minByOrNull { it.second }
            if (nearestMode != null &&
                nearestMode.second <= max(4f, componentScale * 2.5f)
            ) {
                modeComponentLists[nearestMode.first] += component
            }
        }

        diagnostics += "方向主峰：${selectedDirectionAngles.joinToString { "${it.formatDiagnostic(1)}°" }.ifBlank { "无（水平保守回退）" }}。"

        // 方向相邻关系可能来自表格列对齐，不代表真实竖排文字。
        // 用每个连通字形包围框在候选 advance/cross 轴上的延展比例作独立校验。
        fun modeGlyphElongation(component: PixelTextComponent, axis: Offset): Float {
            val cross = Offset(-axis.y, axis.x)
            val corners = arrayOf(
                Offset(component.left.toFloat(), component.top.toFloat()),
                Offset((component.left + component.width).toFloat(), component.top.toFloat()),
                Offset(
                    (component.left + component.width).toFloat(),
                    (component.top + component.height).toFloat(),
                ),
                Offset(component.left.toFloat(), (component.top + component.height).toFloat()),
            )
            val advanceSpan = corners.maxOf { it.x * axis.x + it.y * axis.y } -
                corners.minOf { it.x * axis.x + it.y * axis.y }
            val crossSpan = corners.maxOf { it.x * cross.x + it.y * cross.y } -
                corners.minOf { it.x * cross.x + it.y * cross.y }
            return advanceSpan / crossSpan.coerceAtLeast(1f)
        }

        val modeElongation = selectedDirectionAngles.mapIndexed { index, angle ->
            val axis = directionAxis(angle)
            val samples = modeComponentLists[index]
                .filter { it.area >= 4 && max(it.width, it.height) >= 3 }
                .map { modeGlyphElongation(it, axis) }
                .filter { it.isFinite() && it > 0f }
            median(samples, 0f)
        }
        val minimumModeElongation = 0.85f
        val geometricallyValidModes = selectedDirectionAngles.indices.filter { index ->
            modeComponentLists[index].size >= 2 &&
                modeElongation[index] >= minimumModeElongation
        }
        val primaryValidMode = geometricallyValidModes.maxByOrNull { index ->
            modeComponentLists[index].size * modeElongation[index]
        } ?: selectedDirectionAngles.indices.maxByOrNull { modeIndex ->
            modeComponentLists[modeIndex].size
        } ?: 0
        val rejectedModeComponents = selectedDirectionAngles.indices
            .filter { it !in geometricallyValidModes || modeComponentLists[it].size < 2 }
            .flatMap { modeComponentLists[it] }
        val acceptedModeIndices = geometricallyValidModes.ifEmpty { listOf(primaryValidMode) }
        val effectiveModeLists = acceptedModeIndices.map { modeComponentLists[it].toMutableList() }
        val primaryAcceptedIndex = acceptedModeIndices.indexOf(primaryValidMode)
            .takeIf { it >= 0 } ?: 0
        effectiveModeLists[primaryAcceptedIndex].addAll(
            rejectedModeComponents.filter { rejected ->
                effectiveModeLists.none { accepted -> accepted.any { it.label == rejected.label } }
            },
        )
        diagnostics += "方向几何复核：候选 ${selectedDirectionAngles.mapIndexed { i, angle -> "${angle.formatDiagnostic(1)}°=${modeComponentLists[i].size} 组件、形状延展比 ${modeElongation[i].formatDiagnostic(2)}" }.joinToString("；")}；保留 ${acceptedModeIndices.size} 个真实阅读方向；将 ${rejectedModeComponents.size} 个列对齐/弱方向组件合并回主方向。"

        val orientationModes = acceptedModeIndices.mapIndexed { acceptedIndex, modeIndex ->
            val angle = selectedDirectionAngles[modeIndex]
            val axis = directionAxis(angle)
            DirectionMode(
                components = effectiveModeLists[acceptedIndex],
                advanceAxis = axis,
                isVertical = abs(axis.y) > abs(axis.x),
            )
        }.ifEmpty {
            val axis = directionAxis(selectedDirectionAngles[primaryValidMode])
            listOf(
                DirectionMode(
                    components = (modeComponentLists[primaryValidMode] + rejectedModeComponents)
                        .distinctBy { it.label },
                    advanceAxis = axis,
                    isVertical = abs(axis.y) > abs(axis.x),
                )
            )
        }

        // 每个方向独立建立行/列带，允许一张图片同时包含横排和竖排文字。
        data class PixelLineDraft(
            val components: MutableList<PixelTextComponent>,
            var minCross: Float,
            var maxCross: Float,
            var anchorCross: Float,
            var advanceAxis: Offset,
            var crossAxis: Offset,
            var isVertical: Boolean,
        )
        val lineDrafts = ArrayList<PixelLineDraft>()

        fun appendDirectionLines(mode: DirectionMode) {
            val advanceAxis = mode.advanceAxis
            val crossAxis = Offset(-advanceAxis.y, advanceAxis.x)
            fun across(x: Float, y: Float): Float = x * crossAxis.x + y * crossAxis.y

            fun componentCrossBounds(component: PixelTextComponent): Pair<Float, Float> {
                val corners = arrayOf(
                    Offset(component.left.toFloat(), component.top.toFloat()),
                    Offset((component.left + component.width).toFloat(), component.top.toFloat()),
                    Offset(
                        (component.left + component.width).toFloat(),
                        (component.top + component.height).toFloat(),
                    ),
                    Offset(component.left.toFloat(), (component.top + component.height).toFloat()),
                )
                return corners.minOf { across(it.x, it.y) } to
                    corners.maxOf { across(it.x, it.y) }
            }

            val projectedComponents = mode.components.map { component ->
                val bounds = componentCrossBounds(component)
                component.copy(minCross = bounds.first, maxCross = bounds.second)
            }.sortedBy { it.minCross }

            val bodyCrossSpans = projectedComponents
                .filter { it.area >= 4 && max(it.width, it.height) >= 3 }
                .map { (it.maxCross - it.minCross).coerceAtLeast(1f) }
            // 背景碎点数量可能远超文字组件；行宽度以主体笔画统计，避免噪点把行间合并距离压成 1–2px。
            val typicalCrossSpan = median(
                bodyCrossSpans.ifEmpty {
                    projectedComponents.map { (it.maxCross - it.minCross).coerceAtLeast(1f) }
                },
                componentScale,
            ).coerceAtLeast(2f)
            // 先用主体笔画建立所有稳定行带，再把小标点分配给最近且沿文字轴对齐的行。
            // 两阶段处理避免第二行主体尚未出现时，小数点提前被吸收到上一行。
            val typicalBodyArea = median(
                projectedComponents
                    .filter { it.area >= 4 && max(it.width, it.height) >= 3 }
                    .map { it.area.toFloat() },
                8f,
            ).coerceAtLeast(4f)
            val bodyAreaFloor = max(6f, typicalBodyArea * 0.12f)
            val bodyCrossFloor = max(2f, typicalCrossSpan * 0.45f)
            val bodyComponents = projectedComponents.filter { component ->
                val crossSpan = (component.maxCross - component.minCross).coerceAtLeast(1f)
                crossSpan >= bodyCrossFloor || component.area >= bodyAreaFloor
            }
            val markComponents = projectedComponents.filter { it !in bodyComponents }

            // 横排字符以真实墨迹下边缘作为行锚点；竖排字符以横截中心作为列锚点。
            // 不使用不断扩张的 min/max 区间做匹配，避免相邻行通过重叠框逐步串成一行。
            fun componentLineAnchor(component: PixelTextComponent, vertical: Boolean): Float =
                if (vertical) {
                    (component.minCross + component.maxCross) * 0.5f
                } else {
                    component.maxCross
                }

            val bodyJoinGap = max(3f, typicalCrossSpan * 0.45f)
            val markJoinGap = max(4f, typicalCrossSpan * 0.70f)
            val modeLines = ArrayList<PixelLineDraft>()

            // 第一阶段：主体组件按固定基线/列锚点聚合；新增组件只微调中位锚点，
            // 不会因行框向外扩张而吸收下一行。
            for (component in bodyComponents) {
                val componentAnchor = componentLineAnchor(component, mode.isVertical)
                val match = modeLines
                    .filter { line ->
                        abs(componentAnchor - line.anchorCross) <= bodyJoinGap
                    }
                    .minByOrNull { line ->
                        abs(componentAnchor - line.anchorCross)
                    }

                if (match == null) {
                    val line = PixelLineDraft(
                        components = mutableListOf(component),
                        minCross = component.minCross,
                        maxCross = component.maxCross,
                        anchorCross = componentAnchor,
                        advanceAxis = advanceAxis,
                        crossAxis = crossAxis,
                        isVertical = mode.isVertical,
                    )
                    modeLines += line
                } else {
                    match.components += component
                    match.minCross = min(match.minCross, component.minCross)
                    match.maxCross = max(match.maxCross, component.maxCross)
                    match.anchorCross = median(
                        match.components.map {
                            componentLineAnchor(it, match.isVertical)
                        },
                        componentAnchor,
                    )
                }
            }

            // 第二阶段：所有主体行已存在，小点画可以在相邻行之间选择真正最近的一行。
            val unattachedMarks = ArrayList<PixelTextComponent>()
            val alignmentLimit = max(4f, typicalCrossSpan * 0.80f)
            markComponents.forEach { component ->
                val componentAlong = component.centerX * advanceAxis.x +
                    component.centerY * advanceAxis.y
                val componentAnchor = componentLineAnchor(component, mode.isVertical)
                val lineMatch = modeLines.mapNotNull { line ->
                    val anchorDistance = abs(componentAnchor - line.anchorCross)
                    if (anchorDistance > markJoinGap) return@mapNotNull null

                    val nearestAlong = line.components.minOfOrNull { peer ->
                        val peerAlong = peer.centerX * advanceAxis.x +
                            peer.centerY * advanceAxis.y
                        abs(componentAlong - peerAlong)
                    } ?: return@mapNotNull null
                    if (nearestAlong > alignmentLimit) return@mapNotNull null

                    val score = anchorDistance / markJoinGap +
                        nearestAlong / alignmentLimit * 0.25f
                    line to score
                }.minByOrNull { it.second }?.first

                if (lineMatch != null) {
                    lineMatch.components += component
                    lineMatch.minCross = min(lineMatch.minCross, component.minCross)
                    lineMatch.maxCross = max(lineMatch.maxCross, component.maxCross)
                    lineMatch.anchorCross = median(
                        lineMatch.components.map {
                            componentLineAnchor(it, lineMatch.isVertical)
                        },
                        lineMatch.anchorCross,
                    )
                } else {
                    unattachedMarks += component
                }
            }

            // 没有可依附主体行的相邻小点画仍可互相组成一行（例如冒号上下两点）；
            // 远离文字的孤立小噪点保留在独立候选行，不强行并入最大文字行。
            val markOnlyLines = ArrayList<PixelLineDraft>()
            unattachedMarks.sortedBy {
                componentLineAnchor(it, mode.isVertical)
            }.forEach { component ->
                val componentAlong = component.centerX * advanceAxis.x +
                    component.centerY * advanceAxis.y
                val componentAnchor = componentLineAnchor(component, mode.isVertical)
                val match = markOnlyLines
                    .filter { line ->
                        val anchorDistance = abs(componentAnchor - line.anchorCross)
                        val nearestAlong = line.components.minOfOrNull { peer ->
                            val peerAlong = peer.centerX * advanceAxis.x +
                                peer.centerY * advanceAxis.y
                            abs(componentAlong - peerAlong)
                        } ?: Float.POSITIVE_INFINITY
                        anchorDistance <= markJoinGap && nearestAlong <= alignmentLimit
                    }
                    .minByOrNull { line ->
                        abs(componentAnchor - line.anchorCross)
                    }

                if (match == null) {
                    val line = PixelLineDraft(
                        components = mutableListOf(component),
                        minCross = component.minCross,
                        maxCross = component.maxCross,
                        anchorCross = componentAnchor,
                        advanceAxis = advanceAxis,
                        crossAxis = crossAxis,
                        isVertical = mode.isVertical,
                    )
                    markOnlyLines += line
                } else {
                    match.components += component
                    match.minCross = min(match.minCross, component.minCross)
                    match.maxCross = max(match.maxCross, component.maxCross)
                    match.anchorCross = median(
                        match.components.map {
                            componentLineAnchor(it, match.isVertical)
                        },
                        match.anchorCross,
                    )
                }
            }
            lineDrafts += markOnlyLines

            // 不同文字行可能有轻微透视或拍摄倾斜差异；每条行带再用主体组件中心 PCA
            // 做一次局部方向拟合。小数点、标点和细碎组件只参与行归属，不参与角度估计。
            modeLines.forEach { line ->
                val bodyComponents = line.components.filter {
                    it.area >= 3 && max(it.width, it.height) >= 3
                }
                val fittedComponents = if (bodyComponents.size >= 3) {
                    bodyComponents
                } else {
                    line.components
                }
                val centers = fittedComponents.map {
                    Offset(it.centerX, it.centerY)
                }
                if (centers.size >= 3) {
                    val meanX = centers.map { it.x }.average().toFloat()
                    val meanY = centers.map { it.y }.average().toFloat()
                    var covarianceXX = 0f
                    var covarianceYY = 0f
                    var covarianceXY = 0f
                    centers.forEach { point ->
                        val dx = point.x - meanX
                        val dy = point.y - meanY
                        covarianceXX += dx * dx
                        covarianceYY += dy * dy
                        covarianceXY += dx * dy
                    }
                    val eigenDifference = hypot(
                        covarianceXX - covarianceYY,
                        2f * covarianceXY,
                    )
                    val majorVariance = (covarianceXX + covarianceYY + eigenDifference) * 0.5f
                    val minorVariance = (covarianceXX + covarianceYY - eigenDifference) * 0.5f
                    if (majorVariance > max(1f, minorVariance) * 1.35f) {
                        val angle = 0.5 * atan2(
                            (2f * covarianceXY).toDouble(),
                            (covarianceXX - covarianceYY).toDouble(),
                        )
                        var fittedAxis = Offset(cos(angle).toFloat(), sin(angle).toFloat())
                        if (fittedAxis.x * advanceAxis.x + fittedAxis.y * advanceAxis.y < 0f) {
                            fittedAxis = Offset(-fittedAxis.x, -fittedAxis.y)
                        }
                        val alignment = (
                            fittedAxis.x * advanceAxis.x + fittedAxis.y * advanceAxis.y
                        ).coerceIn(-1f, 1f)
                        val deviation = Math.toDegrees(kotlin.math.acos(alignment.toDouble()))
                        if (deviation <= 15.0) {
                            line.advanceAxis = fittedAxis
                            line.crossAxis = Offset(-fittedAxis.y, fittedAxis.x)
                            line.isVertical = abs(fittedAxis.y) > abs(fittedAxis.x)

                            var refinedMinCross = Float.POSITIVE_INFINITY
                            var refinedMaxCross = Float.NEGATIVE_INFINITY
                            line.components.indices.forEach { index ->
                                val component = line.components[index]
                                val corners = arrayOf(
                                    Offset(component.left.toFloat(), component.top.toFloat()),
                                    Offset((component.left + component.width).toFloat(), component.top.toFloat()),
                                    Offset(
                                        (component.left + component.width).toFloat(),
                                        (component.top + component.height).toFloat(),
                                    ),
                                    Offset(component.left.toFloat(), (component.top + component.height).toFloat()),
                                )
                                val minimum = corners.minOf {
                                    it.x * line.crossAxis.x + it.y * line.crossAxis.y
                                }
                                val maximum = corners.maxOf {
                                    it.x * line.crossAxis.x + it.y * line.crossAxis.y
                                }
                                line.components[index] = component.copy(
                                    minCross = minimum,
                                    maxCross = maximum,
                                )
                                refinedMinCross = min(refinedMinCross, minimum)
                                refinedMaxCross = max(refinedMaxCross, maximum)
                            }
                            line.minCross = refinedMinCross
                            line.maxCross = refinedMaxCross
                            line.anchorCross = median(
                                line.components.map { component ->
                                    if (line.isVertical) {
                                        (component.minCross + component.maxCross) * 0.5f
                                    } else {
                                        component.maxCross
                                    }
                                },
                                line.anchorCross,
                            )
                        }
                    }
                }
            }
            lineDrafts += modeLines
        }

        orientationModes.forEach(::appendDirectionLines)
        val usableLines = lineDrafts
            .filter { line ->
                line.components.size >= 2 || line.components.sumOf { it.area } >= 8
            }
        diagnostics += "文字行/列：候选带 ${lineDrafts.size} 个，有效带 ${usableLines.size} 个；方向模式 ${orientationModes.size} 组；候选组件 ${lineDrafts.sumOf { it.components.size }} 个。"
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.ORIENTATION_AND_LINES,
            if (usableLines.isNotEmpty()) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "真实连通组件中心、尺寸与相邻方向证据",
            "方向模式 ${orientationModes.size}；候选行列 ${lineDrafts.size}；有效行列 ${usableLines.size}",
        )
        if (usableLines.isEmpty()) {
            diagnostics += "行分组失败：没有任何方向带满足最少字符/像素面积条件。"
            return emptyList()
        }

        val lineByLabel = IntArray(labelCount) { -1 }
        usableLines.forEachIndexed { lineId, line ->
            line.components.forEach { component -> lineByLabel[component.label] = lineId }
        }
        val linePixels = Array(usableLines.size) { IntArrayBuffer() }
        // 按行读取 OpenCV 标签矩阵，只保存真实文字像素索引，避免复制整幅 CV_32S 标签图。
        val labelRow = IntArray(width)
        for (y in 0 until height) {
            check(labels.get(y, 0, labelRow) > 0)
            val rowOffset = y * width
            for (x in 0 until width) {
                val label = labelRow[x]
                if (label <= 0 || label >= lineByLabel.size) continue
                val lineId = lineByLabel[label]
                if (lineId >= 0) linePixels[lineId].add(rowOffset + x)
            }
        }

        val projectionScale = 4f
        val result = ArrayList<ScannedImageGlyph>()
        var emptyPixelLines = 0
        var emptyProjectionLines = 0
        var oversizedProjectionLines = 0
        var emptyRunLines = 0
        var projectedLinePixelCount = 0L
        var occupiedProjectionBinCount = 0L
        var blankRunCount = 0
        usableLines.forEachIndexed { lineId, line ->
            val advanceAxis = line.advanceAxis
            val crossAxis = line.crossAxis
            val vertical = line.isVertical
            fun along(x: Float, y: Float): Float =
                x * advanceAxis.x + y * advanceAxis.y
            fun across(x: Float, y: Float): Float =
                x * crossAxis.x + y * crossAxis.y
            val indices = linePixels[lineId].toIntArray()
            if (indices.isEmpty()) {
                emptyPixelLines++
                return@forEachIndexed
            }
            projectedLinePixelCount += indices.size

            // 投影后的像素外沿随方向变化；45° 时半像素方格投影大于 0.5px。
            val lineCrossPadding = pixelHalfExtentOnAxis(crossAxis)
            val lineMinCross = line.minCross - lineCrossPadding
            val lineMaxCross = line.maxCross + lineCrossPadding
            var minimumAlong = Float.POSITIVE_INFINITY
            var maximumAlong = Float.NEGATIVE_INFINITY
            for (index in indices) {
                val x = index % width + 0.5f
                val y = index / width + 0.5f
                val cross = across(x, y)
                if (cross < lineMinCross || cross >= lineMaxCross) continue
                val value = along(x, y)
                minimumAlong = min(minimumAlong, value)
                maximumAlong = max(maximumAlong, value)
            }
            if (!minimumAlong.isFinite() || !maximumAlong.isFinite()) {
                emptyProjectionLines++
                return@forEachIndexed
            }

            // 每个像素是一个有面积的方格，不是 0.25px 的单点。
            // 投影到前进轴后，它会覆盖 pixelHalfExtentOnAxis 个像素长度。
            // 原逻辑只点亮像素中心所在的一个 0.25px bin，相邻像素之间因此被人为
            // 制造出三个空 bin，导致笔画被拆成大量碎片。
            val halfAdvanceExtent = pixelHalfExtentOnAxis(advanceAxis)
            val axisOrigin = kotlin.math.floor(
                (minimumAlong - halfAdvanceExtent) * projectionScale
            ) / projectionScale
            val maximumAlongEdge = maximumAlong + halfAdvanceExtent
            val binCount = (
                kotlin.math.ceil((maximumAlongEdge - axisOrigin) * projectionScale).toInt() + 1
            ).coerceAtLeast(1)
            if (binCount > max(width, height) * 8) {
                oversizedProjectionLines++
                diagnostics += "行 ${lineId} 投影范围异常：${binCount} 个 bin，超过安全上限 ${max(width, height) * 8}；行组件 ${line.components.size} 个。"
                return@forEachIndexed
            }
            val occupied = BooleanArray(binCount)
            val columnInkCounts = IntArray(binCount)
            // pixelBins 保存真实像素中心所在 bin；用于分段结束后回收原始像素。
            val pixelBins = IntArray(indices.size) { -1 }
            for (position in indices.indices) {
                val index = indices[position]
                val x = index % width + 0.5f
                val y = index / width + 0.5f
                val cross = across(x, y)
                if (cross < lineMinCross || cross >= lineMaxCross) continue

                val centerAlong = along(x, y)
                val centerBin = kotlin.math.floor(
                    (centerAlong - axisOrigin) * projectionScale
                ).toInt()
                val firstCoveredBin = kotlin.math.floor(
                    (centerAlong - halfAdvanceExtent - axisOrigin) * projectionScale
                ).toInt().coerceAtLeast(0)
                val endCoveredBin = kotlin.math.ceil(
                    (centerAlong + halfAdvanceExtent - axisOrigin) * projectionScale
                ).toInt().coerceAtMost(binCount)
                if (firstCoveredBin >= endCoveredBin) continue
                for (bin in firstCoveredBin until endCoveredBin) {
                    occupied[bin] = true
                    columnInkCounts[bin]++
                }
                if (centerBin in occupied.indices) pixelBins[position] = centerBin
            }

            data class PixelRun(val firstBin: Int, val endBin: Int)

            // 先按真实留白建立字符段；最多合并 0.5 像素的投影断裂，不吞掉可见间隔。
            val blankSeparatedRuns = ArrayList<PixelRun>()
            var cursor = 0
            while (cursor < occupied.size) {
                if (!occupied[cursor]) {
                    cursor++
                    continue
                }
                val startBin = cursor
                while (cursor < occupied.size && occupied[cursor]) cursor++
                var endBin = cursor
                while (cursor < occupied.size) {
                    var next = cursor
                    while (next < occupied.size && !occupied[next]) next++
                    if (next >= occupied.size || next - cursor > 2) break
                    cursor = next
                    while (cursor < occupied.size && occupied[cursor]) cursor++
                    endBin = cursor
                }
                blankSeparatedRuns += PixelRun(startBin, endBin)
            }
            if (blankSeparatedRuns.isEmpty()) {
                emptyRunLines++
                return@forEachIndexed
            }
            blankRunCount += blankSeparatedRuns.size
            occupiedProjectionBinCount += occupied.count { it }.toLong()

            val typicalCrossSpan = (lineMaxCross - lineMinCross).coerceAtLeast(1f)
            val separatedAdvanceWidths = blankSeparatedRuns
                .map { (it.endBin - it.firstBin) / projectionScale }
                .filter { it >= typicalCrossSpan * 0.28f }
            // 只有一个连续长段时，它可能已经包含多个粘连字符，不能把整段宽度当作单字宽度。
            val typicalAdvance = if (separatedAdvanceWidths.size >= 2) {
                median(separatedAdvanceWidths, typicalCrossSpan * 0.82f)
            } else {
                typicalCrossSpan * 0.82f
            }.coerceIn(1.5f, typicalCrossSpan * 2.5f)
            val minimumCutSeparation = max(2, (typicalAdvance * 0.42f * projectionScale).roundToInt())
            val valleySearchRadius = max(
                minimumCutSeparation * 2,
                (typicalAdvance * 0.72f * projectionScale).roundToInt(),
            )

            fun smoothedColumnInk(bin: Int): Float {
                val left = columnInkCounts.getOrElse(bin - 1) { 0 }
                val center = columnInkCounts.getOrElse(bin) { 0 }
                val right = columnInkCounts.getOrElse(bin + 1) { 0 }
                return (left + center * 2f + right) * 0.25f
            }

            // 若两个字符粘连导致投影没有完全断开，再寻找“低墨迹谷”。
            // 只在两侧都有明显笔画峰值、谷底低于两侧较弱峰值的 18% 时切分；
            // 不满足条件就保留原段，宁可报无法唯一匹配，也不凭字数平均切开字形。
            val runs = ArrayList<PixelRun>()
            blankSeparatedRuns.forEach { run ->
                val runWidthPx = (run.endBin - run.firstBin) / projectionScale
                if (runWidthPx < typicalAdvance * 1.55f) {
                    runs += run
                    return@forEach
                }

                data class ValleyCandidate(
                    val bin: Int,
                    val ratio: Float,
                )
                val candidates = ArrayList<ValleyCandidate>()
                val firstCandidate = run.firstBin + minimumCutSeparation
                val lastCandidate = run.endBin - minimumCutSeparation - 1
                for (bin in firstCandidate..lastCandidate) {
                    val valley = smoothedColumnInk(bin)
                    val leftStart = max(run.firstBin, bin - valleySearchRadius)
                    val rightEnd = min(run.endBin, bin + valleySearchRadius + 1)
                    var leftPeak = 0f
                    var rightPeak = 0f
                    for (sample in leftStart until bin - minimumCutSeparation / 2) {
                        leftPeak = max(leftPeak, smoothedColumnInk(sample))
                    }
                    for (sample in bin + minimumCutSeparation / 2 + 1 until rightEnd) {
                        rightPeak = max(rightPeak, smoothedColumnInk(sample))
                    }
                    val weakerPeak = min(leftPeak, rightPeak)
                    if (weakerPeak < 2f) continue
                    val ratio = valley / weakerPeak.coerceAtLeast(1f)
                    if (ratio <= 0.18f) candidates += ValleyCandidate(bin, ratio)
                }

                // 同一个宽谷可能连续很多个投影 bin 都低于阈值；
                // 先把相邻低谷合并成一个候选，再选择谷底中心，不能在同一谷重复切割。
                val valleyClusters = ArrayList<MutableList<ValleyCandidate>>()
                val clusterJoinDistance = max(2, minimumCutSeparation / 3)
                candidates.sortedBy { it.bin }.forEach { candidate ->
                    val current = valleyClusters.lastOrNull()
                    if (current != null &&
                        candidate.bin - current.last().bin <= clusterJoinDistance
                    ) {
                        current += candidate
                    } else {
                        valleyClusters += mutableListOf(candidate)
                    }
                }
                val representativeValleys = valleyClusters.map { cluster ->
                    val bestRatio = cluster.minOf { it.ratio }
                    val nearBest = cluster.filter { it.ratio <= bestRatio + 0.015f }
                    nearBest[nearBest.size / 2]
                }

                val maximumCuts = (
                    runWidthPx / (typicalAdvance * 0.78f)
                ).toInt().coerceAtLeast(1).coerceAtMost(8)
                val selectedCuts = ArrayList<Int>()
                representativeValleys.sortedBy { it.ratio }.forEach { candidate ->
                    if (selectedCuts.size >= maximumCuts) return@forEach
                    if (selectedCuts.all {
                        abs(candidate.bin - it) >= minimumCutSeparation
                    }) {
                        selectedCuts += candidate.bin
                    }
                }
                val orderedCuts = selectedCuts.sorted()
                if (orderedCuts.isEmpty()) {
                    runs += run
                } else {
                    val proposedSegments = ArrayList<PixelRun>()
                    var segmentStart = run.firstBin
                    orderedCuts.forEach { cut ->
                        if (cut + 1 - segmentStart >= minimumCutSeparation) {
                            proposedSegments += PixelRun(segmentStart, cut + 1)
                            segmentStart = cut + 1
                        }
                    }
                    if (run.endBin - segmentStart > 0) {
                        proposedSegments += PixelRun(segmentStart, run.endBin)
                    }

                    val runInkCount = columnInkCounts
                        .slice(run.firstBin until run.endBin)
                        .sum()
                    val minimumSegmentInk = max(2, (runInkCount * 0.15f).roundToInt())
                    val minimumSegmentWidth = max(1.5f, typicalAdvance * 0.30f)
                    val splitHasEnoughEvidence = proposedSegments.size >= 2 &&
                        proposedSegments.all { segment ->
                            val segmentInk = columnInkCounts
                                .slice(segment.firstBin until segment.endBin)
                                .sum()
                            val segmentWidth = (segment.endBin - segment.firstBin) / projectionScale
                            segmentInk >= minimumSegmentInk &&
                                segmentWidth >= minimumSegmentWidth
                        }

                    // 防止把 M、W、8 等单个宽字形内部的细腰误判成字符边界；
                    // 每一段都必须有足够的真实墨迹和合理宽度，否则保留原始连通段。
                    if (splitHasEnoughEvidence) {
                        runs += proposedSegments
                    } else {
                        runs += run
                    }
                }
            }

            runs.forEach { run ->
                val inkIndices = IntArrayBuffer()
                var inkStartCenter = Float.POSITIVE_INFINITY
                var inkEndCenter = Float.NEGATIVE_INFINITY
                for (position in indices.indices) {
                    val bin = pixelBins[position]
                    if (bin !in run.firstBin until run.endBin) continue
                    val index = indices[position]
                    val x = index % width + 0.5f
                    val y = index / width + 0.5f
                    val alongValue = along(x, y)
                    inkIndices.add(index)
                    inkStartCenter = min(inkStartCenter, alongValue)
                    inkEndCenter = max(inkEndCenter, alongValue)
                }
                val sourceInkIndices = inkIndices.toIntArray()
                if (sourceInkIndices.isEmpty() || !inkStartCenter.isFinite() ||
                    !inkEndCenter.isFinite()
                ) return@forEach

                val inkStart = inkStartCenter - halfAdvanceExtent
                val inkEnd = inkEndCenter + halfAdvanceExtent
                val cropBounds = pixelCellCropBounds(
                    minAdvance = inkStart,
                    maxAdvance = inkEnd,
                    minCross = lineMinCross,
                    maxCross = lineMaxCross,
                    advanceAxis = advanceAxis,
                    crossAxis = crossAxis,
                    imageWidth = width,
                    imageHeight = height,
                )
                result += ScannedImageGlyph(
                    cell = GlyphSampleCell(
                        cropBounds = cropBounds,
                        advanceAxis = advanceAxis,
                        crossAxis = crossAxis,
                        minAdvance = inkStart,
                        maxAdvance = inkEnd,
                        minCross = lineMinCross,
                        maxCross = lineMaxCross,
                        isVertical = vertical,
                        sourceInkPixelIndices = sourceInkIndices,
                    ),
                    lineId = lineId,
                    inkStart = inkStart,
                    inkEnd = inkEnd,
                )
            }
        }
        diagnostics += "字符投影汇总：参与投影 ${usableLines.size} 行；有墨迹像素 ${projectedLinePixelCount}；占用 bin ${occupiedProjectionBinCount}；独立留白段 ${blankRunCount}；无像素行 ${emptyPixelLines}；无有效投影行 ${emptyProjectionLines}；超限行 ${oversizedProjectionLines}；无留白段行 ${emptyRunLines}。"
        val sortedResult = result.sortedWith(
            compareBy<ScannedImageGlyph> { it.lineId }.thenBy { it.inkStart }
        )
        val lineGlyphCounts = sortedResult.groupingBy { it.lineId }.eachCount().values
        val medianGlyphsPerLine = if (lineGlyphCounts.isEmpty()) 0f else median(
            lineGlyphCounts.map { it.toFloat() },
            0f,
        )
        val copiedInkPixels = sortedResult.sumOf { it.cell.sourceInkPixelIndices.size }
        val averageInkPixels = if (sortedResult.isEmpty()) 0f
            else copiedInkPixels.toFloat() / sortedResult.size
        diagnostics += "字符像素格：${sortedResult.size} 个；原图墨迹像素 ${copiedInkPixels} 个；平均 ${averageInkPixels.formatDiagnostic(1)} 像素/格；每行字符格中位数 ${medianGlyphsPerLine.formatDiagnostic(1)}。"
        TextReplacementStageTrace.record(
            diagnostics,
            TextReplacementStage.CHARACTER_SEGMENTATION,
            if (sortedResult.isNotEmpty()) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
            "已确认方向与有效文字行列；行列投影及真实空白/谷值",
            "真实像素字符格 ${sortedResult.size}；墨迹像素 ${copiedInkPixels}",
        )
        sortedResult
    } catch (failure: Exception) {
        diagnostics += "整图扫描异常：${failure.message ?: failure.javaClass.simpleName}。"
        throw IllegalStateException(
            "整张原图像素扫描失败：${failure.message ?: failure.javaClass.simpleName}",
            failure,
        )
    } finally {
        rgba.release()
        backgroundFine.release()
        background.release()
        backgroundVeryWide.release()
        deltaFine.release()
        deltaBroad.release()
        deltaVeryWide.release()
        binaryMask.release()
        labels.release()
        stats.release()
        centroids.release()
    }
}

private fun pixelCellCropBounds(
    minAdvance: Float,
    maxAdvance: Float,
    minCross: Float,
    maxCross: Float,
    advanceAxis: Offset,
    crossAxis: Offset,
    imageWidth: Int,
    imageHeight: Int,
): IntRect {
    fun pointAt(along: Float, across: Float) = Offset(
        advanceAxis.x * along + crossAxis.x * across,
        advanceAxis.y * along + crossAxis.y * across,
    )
    val padding = 2f
    val corners = listOf(
        pointAt(minAdvance - padding, minCross - padding),
        pointAt(maxAdvance + padding, minCross - padding),
        pointAt(maxAdvance + padding, maxCross + padding),
        pointAt(minAdvance - padding, maxCross + padding),
    )
    val left = kotlin.math.floor(corners.minOf { it.x }).toInt().coerceIn(0, imageWidth - 1)
    val top = kotlin.math.floor(corners.minOf { it.y }).toInt().coerceIn(0, imageHeight - 1)
    val right = kotlin.math.ceil(corners.maxOf { it.x }).toInt().coerceIn(left + 1, imageWidth)
    val bottom = kotlin.math.ceil(corners.maxOf { it.y }).toInt().coerceIn(top + 1, imageHeight)
    return IntRect(left, top, right, bottom)
}

private fun pixelCellQuadrilateral(cell: GlyphSampleCell): List<Offset> {
    fun pointAt(along: Float, across: Float) = Offset(
        cell.advanceAxis.x * along + cell.crossAxis.x * across,
        cell.advanceAxis.y * along + cell.crossAxis.y * across,
    )
    return listOf(
        pointAt(cell.minAdvance, cell.minCross),
        pointAt(cell.maxAdvance, cell.minCross),
        pointAt(cell.maxAdvance, cell.maxCross),
        pointAt(cell.minAdvance, cell.maxCross),
    )
}

private fun pixelCellCenter(cell: GlyphSampleCell): Offset =
    Offset(
        cell.advanceAxis.x * ((cell.minAdvance + cell.maxAdvance) * 0.5f) +
            cell.crossAxis.x * ((cell.minCross + cell.maxCross) * 0.5f),
        cell.advanceAxis.y * ((cell.minAdvance + cell.maxAdvance) * 0.5f) +
            cell.crossAxis.y * ((cell.minCross + cell.maxCross) * 0.5f),
    )

private fun ocrAnchorDistanceToPixelCell(anchor: Offset, cell: GlyphSampleCell): Float {
    val along = anchor.x * cell.advanceAxis.x + anchor.y * cell.advanceAxis.y
    val across = anchor.x * cell.crossAxis.x + anchor.y * cell.crossAxis.y
    val alongDistance = when {
        along < cell.minAdvance -> cell.minAdvance - along
        along > cell.maxAdvance -> along - cell.maxAdvance
        else -> 0f
    }
    val crossDistance = when {
        across < cell.minCross -> cell.minCross - across
        across > cell.maxCross -> across - cell.maxCross
        else -> 0f
    }
    return hypot(alongDistance, crossDistance)
}

/** OCR 只给像素字符贴文字标签；一个 OCR 标签最多关联一个全图像素字符。 */
private data class PixelSemanticAssociationResult(
    val glyphs: List<ScannedImageGlyph>,
    val labelsByGlyphIndex: Map<Int, OcrCharacterRegion>,
    val splitMergedPixelRuns: Int,
    val recoveredCharacterLabels: Int,
    val ambiguousCharacterLabels: Int,
)

/**
 * 根据真实像素投影密度谷值拆开连在一起的字符。
 * OCR 只提供字素数量和阅读顺序；切割位置、字符宽度和像素归属全部来自原图。
 */
private fun splitMergedPixelGlyphByDensity(
    glyph: ScannedImageGlyph,
    labelsInReadingOrder: List<OcrCharacterRegion>,
    sourceWidth: Int,
    sourceHeight: Int,
): List<ScannedImageGlyph>? {
    val characterCount = labelsInReadingOrder.size
    val sourceIndices = glyph.cell.sourceInkPixelIndices
    if (characterCount < 2 || sourceIndices.size < characterCount * 2) return null
    if (labelsInReadingOrder.map { it.regionId }.distinct().size != 1) return null

    val cell = glyph.cell
    val advanceAxis = cell.advanceAxis
    val crossAxis = cell.crossAxis
    val halfExtent = pixelHalfExtentOnAxis(advanceAxis)
    val projectionScale = 4f

    var minCenter = Float.POSITIVE_INFINITY
    var maxCenter = Float.NEGATIVE_INFINITY
    val pixelAdvance = FloatArray(sourceIndices.size) { Float.NaN }
    for (position in sourceIndices.indices) {
        val index = sourceIndices[position]
        if (index !in 0 until sourceWidth * sourceHeight) return null
        val x = index % sourceWidth + 0.5f
        val y = index / sourceWidth + 0.5f
        val along = x * advanceAxis.x + y * advanceAxis.y
        val across = x * crossAxis.x + y * crossAxis.y
        if (across < cell.minCross - 0.01f || across > cell.maxCross + 0.01f) continue
        pixelAdvance[position] = along
        minCenter = min(minCenter, along)
        maxCenter = max(maxCenter, along)
    }
    if (!minCenter.isFinite() || !maxCenter.isFinite()) return null

    val axisOrigin = kotlin.math.floor((minCenter - halfExtent) * projectionScale) /
        projectionScale
    val binCount = (
        kotlin.math.ceil((maxCenter + halfExtent - axisOrigin) * projectionScale).toInt() + 1
    ).coerceAtLeast(1)
    if (binCount < characterCount * 4 || binCount > max(sourceWidth, sourceHeight) * 8) {
        return null
    }

    val profile = IntArray(binCount)
    for (position in sourceIndices.indices) {
        val along = pixelAdvance[position]
        if (!along.isFinite()) continue
        val first = kotlin.math.floor(
            (along - halfExtent - axisOrigin) * projectionScale
        ).toInt().coerceAtLeast(0)
        val end = kotlin.math.ceil(
            (along + halfExtent - axisOrigin) * projectionScale
        ).toInt().coerceAtMost(binCount)
        for (bin in first until end) profile[bin]++
    }

    val firstOccupied = profile.indexOfFirst { it > 0 }
    val lastOccupied = profile.indexOfLast { it > 0 }
    if (firstOccupied < 0 || lastOccupied <= firstOccupied) return null
    val activeProfile = profile.copyOfRange(firstOccupied, lastOccupied + 1)
    val activeBins = activeProfile.size
    val totalAdvance = activeBins / projectionScale
    val expectedWidth = totalAdvance / characterCount
    val crossSpan = (cell.maxCross - cell.minCross).coerceAtLeast(1f)

    // 允许窄字母（如 i/l）和宽字母（如 M/W），但不允许分割出近乎空白的小段。
    val minimumWidth = max(1f, min(crossSpan * 0.12f, expectedWidth * 0.48f))
    val maximumWidth = max(crossSpan * 1.85f, expectedWidth * 1.65f)
    val minimumBins = max(2, kotlin.math.ceil(minimumWidth * projectionScale).toInt())
    val maximumBins = kotlin.math.floor(maximumWidth * projectionScale)
        .toInt().coerceAtMost(activeBins)

    val prefixInk = IntArray(activeBins + 1)
    for (i in activeProfile.indices) prefixInk[i + 1] = prefixInk[i] + activeProfile[i]
    val minimumInkPerSegment = max(
        characterCount,
        (prefixInk.last() * 0.035f / characterCount).roundToInt(),
    )

    val radius = max(3, (expectedWidth * 0.42f * projectionScale).roundToInt())
    // 每个候选边界的谷值只计算一次；不能在 DP 的每个转移中重复扫描邻域。
    val valleyRatios = FloatArray(activeBins + 1) { 1f }
    for (boundary in 1 until activeBins) {
        var leftPeak = 0
        var rightPeak = 0
        for (i in max(0, boundary - radius) until max(0, boundary - 1)) {
            leftPeak = max(leftPeak, activeProfile[i])
        }
        for (i in min(activeBins, boundary + 1) until min(activeBins, boundary + radius)) {
            rightPeak = max(rightPeak, activeProfile[i])
        }
        val weakerPeak = min(leftPeak, rightPeak)
        if (weakerPeak > 0) {
            val valley = min(activeProfile[boundary - 1], activeProfile[boundary])
            valleyRatios[boundary] = valley.toFloat() / weakerPeak
        }
    }

    val infinity = Float.POSITIVE_INFINITY
    val costs = Array(characterCount + 1) { FloatArray(activeBins + 1) { infinity } }
    val previous = Array(characterCount + 1) { IntArray(activeBins + 1) { -1 } }
    costs[0][0] = 0f

    for (segmentCount in 1..characterCount) {
        for (endBin in 1..activeBins) {
            val earliestStart = max(
                if (segmentCount == 1) 0 else (segmentCount - 1) * minimumBins,
                endBin - maximumBins,
            )
            val latestStart = endBin - minimumBins
            if (earliestStart > latestStart) continue

            for (startBin in earliestStart..latestStart) {
                val priorCost = costs[segmentCount - 1][startBin]
                if (!priorCost.isFinite()) continue
                val segmentInk = prefixInk[endBin] - prefixInk[startBin]
                if (segmentInk < minimumInkPerSegment) continue

                val width = (endBin - startBin) / projectionScale
                // 字符宽度允许有明显差异，但对过宽/过窄段增加二次惩罚，
                // 避免为了追逐一个浅谷把首字切得过宽、把窄字符挤成碎片。
                val relativeWidthError =
                    (width - expectedWidth) / expectedWidth.coerceAtLeast(0.5f)
                val widthPenalty = 0.40f * relativeWidthError * relativeWidthError
                val cutPenalty = if (segmentCount == 1) {
                    0f
                } else {
                    valleyRatios[startBin] * 1.65f
                }
                val score = priorCost + widthPenalty + cutPenalty
                if (score < costs[segmentCount][endBin]) {
                    costs[segmentCount][endBin] = score
                    previous[segmentCount][endBin] = startBin
                }
            }
        }
    }

    if (!costs[characterCount][activeBins].isFinite()) return null
    val cutBins = ArrayList<Int>(characterCount - 1)
    var cursor = activeBins
    for (segmentCount in characterCount downTo 1) {
        val startBin = previous[segmentCount][cursor]
        if (startBin < 0) return null
        if (segmentCount > 1) cutBins += startBin
        cursor = startBin
    }
    if (cursor != 0) return null
    val orderedCuts = cutBins.sorted()
    if (orderedCuts.size != characterCount - 1) return null

    val cutRatios = orderedCuts.map { valleyRatios[it] }
    // 允许抗锯齿/轻微粘连形成的浅谷，但不接受没有任何谷形证据的任意等分。
    if (cutRatios.any { it > 0.95f } || cutRatios.average() > 0.70) return null

    val boundaries = listOf(0) + orderedCuts + activeBins
    val pixelBuffers = Array(characterCount) { IntArrayBuffer() }
    for (position in sourceIndices.indices) {
        val along = pixelAdvance[position]
        if (!along.isFinite()) continue
        val bin = kotlin.math.floor((along - axisOrigin) * projectionScale).toInt()
        val activeBin = bin - firstOccupied
        val segment = (0 until characterCount).firstOrNull { segmentIndex ->
            activeBin >= boundaries[segmentIndex] && activeBin < boundaries[segmentIndex + 1]
        } ?: (characterCount - 1)
        pixelBuffers[segment].add(sourceIndices[position])
    }

    val result = ArrayList<ScannedImageGlyph>(characterCount)
    val halfExtentForAxis = pixelHalfExtentOnAxis(advanceAxis)
    for (segmentIndex in 0 until characterCount) {
        val pixelIndices = pixelBuffers[segmentIndex].toIntArray()
        if (pixelIndices.size < 2) return null
        var segmentMin = Float.POSITIVE_INFINITY
        var segmentMax = Float.NEGATIVE_INFINITY
        for (index in pixelIndices) {
            val x = index % sourceWidth + 0.5f
            val y = index / sourceWidth + 0.5f
            val along = x * advanceAxis.x + y * advanceAxis.y
            segmentMin = min(segmentMin, along)
            segmentMax = max(segmentMax, along)
        }
        if (!segmentMin.isFinite() || !segmentMax.isFinite()) return null

        val inkStart = segmentMin - halfExtentForAxis
        val inkEnd = segmentMax + halfExtentForAxis
        val cropBounds = pixelCellCropBounds(
            minAdvance = inkStart,
            maxAdvance = inkEnd,
            minCross = cell.minCross,
            maxCross = cell.maxCross,
            advanceAxis = advanceAxis,
            crossAxis = crossAxis,
            imageWidth = sourceWidth,
            imageHeight = sourceHeight,
        )
        result += ScannedImageGlyph(
            cell = cell.copy(
                cropBounds = cropBounds,
                minAdvance = inkStart,
                maxAdvance = inkEnd,
                sourceInkPixelIndices = pixelIndices,
            ),
            lineId = glyph.lineId,
            inkStart = inkStart,
            inkEnd = inkEnd,
        )
    }

    // OCR 中心只用于校验文本顺序能否贴到切好的像素格，不参与 cutBins 的选择。
    val ocrProjections = labelsInReadingOrder.map { label ->
        val anchor = centerOf(label.quadrilateral)
        anchor.x * advanceAxis.x + anchor.y * advanceAxis.y
    }
    val directionDelta = ocrProjections.last() - ocrProjections.first()
    if (abs(directionDelta) < 0.5f) return null
    val orderedSegments = if (directionDelta < 0f) result.reversed() else result

    orderedSegments.zip(labelsInReadingOrder).forEach { (segment, label) ->
        val distance = ocrAnchorDistanceToPixelCell(
            centerOf(label.quadrilateral),
            segment.cell,
        )
        if (distance > max(18f, crossSpan * 1.25f)) return null
    }
    return orderedSegments
}

/**
 * OCR 标签先尝试一对一贴到像素字符格。
 * 当多个同区域字素唯一落在同一个宽像素段时，先按像素密度谷值拆段，再贴语义标签。
 */
private fun associateOcrLabelsWithPixelGlyphs(
    glyphs: List<ScannedImageGlyph>,
    ocrCharacters: List<OcrCharacterRegion>,
    selectedIds: Set<Int>,
    sourceWidth: Int,
    sourceHeight: Int,
): PixelSemanticAssociationResult {
    data class LabelCandidate(
        val ocr: OcrCharacterRegion,
        val glyphIndex: Int,
        val distance: Float,
        val tolerance: Float,
    )
    data class OcrLabelPlan(
        val ocr: OcrCharacterRegion,
        val candidates: List<LabelCandidate>,
        val selected: Boolean,
    )

    val plans = ocrCharacters
        // 空格是阅读顺序的分隔符，不对应任何真实墨迹像素，不能抢占字符格。
        .filter { it.quadrilateral.size == 4 &&
            singleGrapheme(it.text) != null && !it.text.isBlank()
        }
        .distinctBy { it.id }
        .mapNotNull { ocr ->
            val anchor = centerOf(ocr.quadrilateral)
            val candidates = glyphs.indices.mapNotNull { index ->
                val cell = glyphs[index].cell
                val distance = ocrAnchorDistanceToPixelCell(anchor, cell)
                val tolerance = max(
                    16f,
                    max(
                        (cell.maxCross - cell.minCross) * 1.15f,
                        (cell.maxAdvance - cell.minAdvance) * 0.85f,
                    ),
                )
                val character = checkNotNull(singleGrapheme(ocr.text))
                val isTinyAlphanumeric =
                    Character.isLetterOrDigit(character.codePointAt(0)) &&
                        cell.sourceInkPixelIndices.size < 2
                if (distance <= tolerance && !isTinyAlphanumeric) {
                    LabelCandidate(ocr, index, distance, tolerance)
                } else {
                    null
                }
            }.sortedBy { it.distance }
            if (candidates.isEmpty()) null else OcrLabelPlan(
                ocr = ocr,
                candidates = candidates,
                selected = ocr.id in selectedIds,
            )
        }

    // 先找多个字素是否共同落在同一个像素连通段上；只处理同一 OCR 检测区域。
    val nearestPlanByGlyph = plans
        .filter { plan ->
            val second = plan.candidates.getOrNull(1)
            second == null || second.distance - plan.candidates.first().distance >= 0.75f
        }
        .groupBy { it.candidates.first().glyphIndex }

    val splitByOriginalGlyph = LinkedHashMap<Int, Pair<List<OcrCharacterRegion>, List<ScannedImageGlyph>>>()
    val splitLabelIds = mutableSetOf<Int>()
    val blockedOriginalGlyphs = mutableSetOf<Int>()
    nearestPlanByGlyph.forEach { (glyphIndex, group) ->
        if (group.size < 2) return@forEach

        // 多个字素共同落在一个像素段上，若不能可靠拆分，必须整体标为歧义；
        // 不能让其中一个标签抢占整段，再把整词误当成单字绘制。
        blockedOriginalGlyphs += glyphIndex
        val regionIds = group.map { it.ocr.regionId }.distinct()
        if (regionIds.size != 1) return@forEach
        val orderedLabels = group.map { it.ocr }.sortedBy { it.id }
        val splitSegments = splitMergedPixelGlyphByDensity(
            glyph = glyphs[glyphIndex],
            labelsInReadingOrder = orderedLabels,
            sourceWidth = sourceWidth,
            sourceHeight = sourceHeight,
        ) ?: return@forEach
        splitByOriginalGlyph[glyphIndex] = orderedLabels to splitSegments
        orderedLabels.forEach { splitLabelIds += it.id }
    }

    val expandedGlyphs = ArrayList<ScannedImageGlyph>(glyphs.size + splitLabelIds.size)
    val assignments = LinkedHashMap<Int, OcrCharacterRegion>()
    val newIndexByOriginalIndex = mutableMapOf<Int, Int>()
    var recoveredLabels = 0
    glyphs.indices.forEach { oldIndex ->
        val split = splitByOriginalGlyph[oldIndex]
        if (split != null) {
            val (labels, segments) = split
            segments.zip(labels).forEach { (segment, label) ->
                assignments[expandedGlyphs.size] = label
                expandedGlyphs += segment
                recoveredLabels++
            }
        } else {
            newIndexByOriginalIndex[oldIndex] = expandedGlyphs.size
            expandedGlyphs += glyphs[oldIndex]
        }
    }

    val candidatesByGlyph = plans
        .filter { it.ocr.id !in splitLabelIds }
        .flatMap { plan ->
            plan.candidates.mapNotNull { candidate ->
                if (candidate.glyphIndex in blockedOriginalGlyphs) return@mapNotNull null
                val newIndex = newIndexByOriginalIndex[candidate.glyphIndex]
                    ?: return@mapNotNull null
                candidate.copy(glyphIndex = newIndex)
            }
        }
        .groupBy { it.glyphIndex }
        .mapValues { (_, values) ->
            values.sortedWith(
                compareBy<LabelCandidate> { it.distance }
                    .thenByDescending { it.ocr.confidence }
            )
        }

    val orderedPlans = plans
        .filter { plan ->
            plan.ocr.id !in splitLabelIds &&
                plan.candidates.first().glyphIndex !in blockedOriginalGlyphs
        }
        .sortedWith(
            compareByDescending<OcrLabelPlan> { it.selected }
                .thenBy { it.candidates.first().distance }
                .thenByDescending { it.ocr.confidence }
        )
    val assignedOcrIds = assignments.values.mapTo(mutableSetOf()) { it.id }

    for (plan in orderedPlans) {
        if (plan.ocr.id in assignedOcrIds) continue
        val originalCandidate = plan.candidates.firstOrNull() ?: continue
        val newGlyphIndex = newIndexByOriginalIndex[originalCandidate.glyphIndex] ?: continue
        if (newGlyphIndex in assignments) continue
        val second = plan.candidates.getOrNull(1)
        if (second != null &&
            second.distance - originalCandidate.distance < 0.75f
        ) continue

        val nearestLabels = candidatesByGlyph[newGlyphIndex].orEmpty()
        val bestLabel = nearestLabels.firstOrNull() ?: continue
        val secondLabel = nearestLabels.getOrNull(1)
        if (bestLabel.ocr.id != plan.ocr.id) continue
        if (secondLabel != null &&
            secondLabel.distance - bestLabel.distance < 0.75f
        ) continue

        assignments[newGlyphIndex] = plan.ocr
        assignedOcrIds += plan.ocr.id
    }

    val ambiguous = plans.size - assignments.size
    return PixelSemanticAssociationResult(
        glyphs = expandedGlyphs,
        labelsByGlyphIndex = assignments,
        splitMergedPixelRuns = splitByOriginalGlyph.size,
        recoveredCharacterLabels = recoveredLabels,
        ambiguousCharacterLabels = ambiguous,
    )
}

/**
 * 只统计同行相邻、且两端均有 OCR 文字标签的同类真实空白。
 * 至少两票且唯一最高票才生效；没有可靠票时保留墨迹外缘，不把 0 当作间距。
 */
private fun applyPixelGapVotes(
    glyphs: List<ScannedImageGlyph>,
    labelsByGlyphIndex: Map<Int, OcrCharacterRegion>,
    sourceWidth: Int,
    sourceHeight: Int,
): List<ScannedImageGlyph> {
    fun spacingClass(text: String): Int = characterSpacingClass(text)

    val result = glyphs.toMutableList()
    glyphs.indices.groupBy { glyphs[it].lineId }.forEach { (_, lineIndices) ->
        val ordered = lineIndices.sortedBy { glyphs[it].inkStart }
        if (ordered.size < 2) return@forEach
        val rowHeight = median(
            ordered.map { (glyphs[it].cell.maxCross - glyphs[it].cell.minCross).coerceAtLeast(1f) },
            1f,
        )
        val gapSamplesByClass = mutableMapOf<Int, MutableList<Int>>()
        ordered.zipWithNext().forEach { (firstIndex, secondIndex) ->
            val firstClass = labelsByGlyphIndex[firstIndex]?.text?.let(::spacingClass) ?: -1
            val secondClass = labelsByGlyphIndex[secondIndex]?.text?.let(::spacingClass) ?: -1
            if (firstClass < 0 || firstClass != secondClass) return@forEach
            val gap = glyphs[secondIndex].inkStart - glyphs[firstIndex].inkEnd
            if (!gap.isFinite() || gap < 0.25f || gap > max(2f, rowHeight * 2f)) {
                return@forEach
            }
            // 与整图投影分辨率一致，按 0.25px 票箱保存真实空白，不提前压成整数像素。
            val vote = (gap * 4f).roundToInt()
            if (vote > 0) gapSamplesByClass.getOrPut(firstClass) { mutableListOf() }.add(vote)
        }

        val votedMinimumGap = gapSamplesByClass.mapValues { (_, samples) ->
            val votes = samples.groupingBy { it }.eachCount()
            val top = votes.entries.maxByOrNull { it.value }
            val tied = top?.let { candidate -> votes.values.count { it == candidate.value } > 1 } ?: true
            if (top != null && top.value >= 2 && !tied) top.key.toFloat() / 4f else 0f
        }

        ordered.forEachIndexed { position, glyphIndex ->
            val glyph = glyphs[glyphIndex]
            val textClass = labelsByGlyphIndex[glyphIndex]?.text?.let(::spacingClass) ?: -1
            val votedGap = votedMinimumGap[textClass] ?: 0f
            val previousIndex = ordered.getOrNull(position - 1)
            val nextIndex = ordered.getOrNull(position + 1)
            val previous = previousIndex?.let(glyphs::get)
            val next = nextIndex?.let(glyphs::get)
            val previousClass = previousIndex?.let { labelsByGlyphIndex[it]?.text }
                ?.let(::spacingClass) ?: -1
            val nextClass = nextIndex?.let { labelsByGlyphIndex[it]?.text }
                ?.let(::spacingClass) ?: -1
            // 数字间距只能影响数字—数字边界，字母/符号边界不得借用该投票结果。
            val leftGap = if (previousClass == textClass) {
                previous?.let { glyph.inkStart - it.inkEnd } ?: 0f
            } else {
                0f
            }
            val rightGap = if (nextClass == textClass) {
                next?.let { it.inkStart - glyph.inkEnd } ?: 0f
            } else {
                0f
            }
            val minAdvance = glyph.inkStart -
                if (votedGap > 0f && leftGap > 0f) min(leftGap * 0.5f, votedGap * 0.5f) else 0f
            val maxAdvance = glyph.inkEnd +
                if (votedGap > 0f && rightGap > 0f) min(rightGap * 0.5f, votedGap * 0.5f) else 0f
            val cell = glyph.cell.copy(
                cropBounds = pixelCellCropBounds(
                    minAdvance = minAdvance,
                    maxAdvance = maxAdvance,
                    minCross = glyph.cell.minCross,
                    maxCross = glyph.cell.maxCross,
                    advanceAxis = glyph.cell.advanceAxis,
                    crossAxis = glyph.cell.crossAxis,
                    imageWidth = sourceWidth,
                    imageHeight = sourceHeight,
                ),
                minAdvance = minAdvance,
                maxAdvance = maxAdvance,
            )
            result[glyphIndex] = glyph.copy(cell = cell)
        }
    }
    return result
}

private fun analyzeCharacter(
    source: Bitmap,
    character: OcrCharacterRegion,
    glyphSampleCell: GlyphSampleCell,
): CharacterInkStats {
    // 分析裁切框只能来自真实像素分隔符之间的字符格，绝不退回 OCR bounds。
    val bounds = glyphSampleCell.cropBounds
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
        val sourceAlphaCoverage = ByteArray(pixels.size) { index ->
            ((pixels[index] ushr 24) and 0xFF).toByte()
        }
        var sourceAlphaTotal = 0L
        var sourceAlphaCount = 0
        var sourceAlphaMin = 255
        var sourceAlphaMax = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                if (!glyphSampleCell.contains(left + x + 0.5f, top + y + 0.5f)) continue
                val alpha = (pixels[y * width + x] ushr 24) and 0xFF
                sourceAlphaTotal += alpha.toLong()
                sourceAlphaCount++
                sourceAlphaMin = min(sourceAlphaMin, alpha)
                sourceAlphaMax = max(sourceAlphaMax, alpha)
            }
        }
        val sourceAlphaMean = if (sourceAlphaCount > 0) {
            sourceAlphaTotal.toFloat() / sourceAlphaCount
        } else {
            255f
        }
        if (sourceAlphaCount == 0) {
            sourceAlphaMin = 255
            sourceAlphaMax = 255
        }

        // 先建立全图扫描阶段已经确认的真实前景像素位置。
        // 背景样本只从当前倾斜字格内部、且离墨迹/抗锯齿边缘至少 2px 的区域取，
        // 避免旋转字符的轴对齐裁切角落采到邻行文字或相邻字符。
        val sourceInkMask = BooleanArray(pixels.size)
        for (sourcePixelIndex in glyphSampleCell.sourceInkPixelIndices) {
            val globalY = sourcePixelIndex / source.width
            val globalX = sourcePixelIndex - globalY * source.width
            if (globalX !in left until right || globalY !in top until bottom) continue
            if (!glyphSampleCell.contains(globalX + 0.5f, globalY + 0.5f)) continue
            sourceInkMask[(globalY - top) * width + (globalX - left)] = true
        }
        val inkSafetyMargin = BooleanArray(pixels.size)
        for (index in sourceInkMask.indices) {
            if (!sourceInkMask[index]) continue
            val centerX = index % width
            val centerY = index / width
            for (dy in -2..2) {
                val y = centerY + dy
                if (y !in 0 until height) continue
                for (dx in -2..2) {
                    val x = centerX + dx
                    if (x in 0 until width) inkSafetyMargin[y * width + x] = true
                }
            }
        }

        val localBackgroundSamples = ArrayList<Int>()
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * width + x
                if (inkSafetyMargin[index]) continue
                val globalX = left + x + 0.5f
                val globalY = top + y + 0.5f
                if (!glyphSampleCell.contains(globalX, globalY)) continue
                if (((pixels[index] ushr 24) and 0xFF) == 0) continue
                localBackgroundSamples += pixels[index]
            }
        }

        // 极小标点可能没有足够宽的内部背景环；样本不足时才使用外围四角回退。
        val cornerWidth = min(2, max(1, width / 6))
        val cornerHeight = min(2, max(1, height / 6))
        val cornerSamples = ArrayList<Int>(cornerWidth * cornerHeight * 4)
        for (y in 0 until cornerHeight) {
            for (x in 0 until cornerWidth) {
                cornerSamples += pixels[y * width + x]
                cornerSamples += pixels[y * width + (width - 1 - x)]
                cornerSamples += pixels[(height - 1 - y) * width + x]
                cornerSamples += pixels[(height - 1 - y) * width + (width - 1 - x)]
            }
        }
        // 只要字格内有真实背景像素，就优先使用它们；即使只有 1–3 个，
        // 也比倾斜裁切框外、可能属于邻行文字的角点更可靠。
        val border = localBackgroundSamples.ifEmpty { cornerSamples }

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

        val borderDistances = border.map { pixel ->
            val red = ((pixel ushr 16) and 0xFF) - backgroundRed
            val green = ((pixel ushr 8) and 0xFF) - backgroundGreen
            val blue = (pixel and 0xFF) - backgroundBlue
            sqrt((red * red + green * green + blue * blue).toFloat())
        }.sorted()
        val borderMedian = borderDistances.getOrNull(borderDistances.size / 2) ?: 0f
        val borderDeviations = borderDistances.map { abs(it - borderMedian) }.sorted()
        val borderMad = borderDeviations.getOrNull(borderDeviations.size / 2) ?: 0f
        val histogram = IntArray(443)
        contrasts.forEach { value ->
            histogram[sqrt(value.toFloat()).roundToInt().coerceIn(0, 442)]++
        }
        val totalWeight = contrasts.size.toLong()
        val totalWeightedSum = histogram.indices.sumOf { it.toLong() * histogram[it] }
        var backgroundWeight = 0L
        var backgroundWeightedSum = 0L
        var maximumBetweenClassVariance = -1.0
        var otsuThreshold = 18
        for (candidate in histogram.indices) {
            backgroundWeight += histogram[candidate]
            backgroundWeightedSum += candidate.toLong() * histogram[candidate]
            val foregroundWeight = totalWeight - backgroundWeight
            if (backgroundWeight == 0L || foregroundWeight == 0L) continue
            val backgroundMean = backgroundWeightedSum.toDouble() / backgroundWeight
            val foregroundMean =
                (totalWeightedSum - backgroundWeightedSum).toDouble() / foregroundWeight
            val meanDifference = backgroundMean - foregroundMean
            val betweenClassVariance =
                backgroundWeight.toDouble() * foregroundWeight * meanDifference * meanDifference
            if (betweenClassVariance > maximumBetweenClassVariance) {
                maximumBetweenClassVariance = betweenClassVariance
                otsuThreshold = candidate
            }
        }
        val backgroundNoiseFloor = borderMedian + max(6f, borderMad * 5.93f)
        val thresholdDistance = max(18f, max(otsuThreshold.toFloat(), backgroundNoiseFloor))
        val threshold = (thresholdDistance * thresholdDistance).roundToInt()

        // 墨迹定位以整图扫描结果为准；局部阈值只用于背景/边缘统计，不重新删改源字形。
        val filteredInkMask = sourceInkMask.copyOf()

        var inkLeft = width
        var inkTop = height
        var inkRight = -1
        var inkBottom = -1
        val inkPixels = ArrayList<Int>()
        for (index in filteredInkMask.indices) {
            if (!filteredInkMask[index]) continue
            val x = index % width
            val y = index / width
            inkLeft = min(inkLeft, x)
            inkTop = min(inkTop, y)
            inkRight = max(inkRight, x)
            inkBottom = max(inkBottom, y)
            inkPixels += pixels[index]
        }

        val hasInk = inkRight >= inkLeft && inkBottom >= inkTop
        if (!hasInk) {
            throw IllegalStateException("真实像素字符格中没有检测到墨迹；没有回退到 OCR 框。")
        }
        val inkBounds = Rect(
            left = inkLeft.toFloat(),
            top = inkTop.toFloat(),
            right = (inkRight + 1).toFloat(),
            bottom = (inkBottom + 1).toFloat(),
        )

        // 颜色只从真实前景像素中选取，不合成同行中不存在的 RGB。
        val sortedInkIndices = filteredInkMask.indices
            .filter { filteredInkMask[it] }
            .sortedBy { contrasts[it] }
        val middleInkIndices = if (sortedInkIndices.isEmpty()) {
            emptyList()
        } else {
            val lastIndex = sortedInkIndices.lastIndex
            val percentileBandStart = (lastIndex * 0.74f)
                .roundToInt()
                .coerceIn(0, lastIndex)
            val percentileBandEndInclusive = (lastIndex * 0.76f)
                .roundToInt()
                .coerceIn(percentileBandStart, lastIndex)
            sortedInkIndices.subList(percentileBandStart, percentileBandEndInclusive + 1)
        }
        val middleContrast = median(
            middleInkIndices.map { contrasts[it].toFloat() },
            0f,
        )
        val dominantInkRgb = middleInkIndices
            .groupingBy { pixels[it] and 0x00FFFFFF }
            .eachCount()
            .entries
            .minWithOrNull(
                compareByDescending<Map.Entry<Int, Int>> { it.value }
                    .thenBy { entry ->
                        val representativeContrast = middleInkIndices
                            .asSequence()
                            .filter { (pixels[it] and 0x00FFFFFF) == entry.key }
                            .map { contrasts[it].toFloat() }
                            .average()
                            .toFloat()
                        abs(representativeContrast - middleContrast)
                    }
            )
            ?.key
        val color = dominantInkRgb?.let {
            Color(android.graphics.Color.rgb(
                (it ushr 16) and 0xFF,
                (it ushr 8) and 0xFF,
                it and 0xFF,
            ))
        } ?: Color.Black

        // 用文字的真实前进轴/横截轴测量墨迹尺寸；斜排文字不会因轴对齐包围框变高。
        var minimumAdvanceInk = Float.POSITIVE_INFINITY
        var maximumAdvanceInk = Float.NEGATIVE_INFINITY
        var minimumCrossInk = Float.POSITIVE_INFINITY
        var maximumCrossInk = Float.NEGATIVE_INFINITY
        for (index in filteredInkMask.indices) {
            if (!filteredInkMask[index]) continue
            val globalX = left + index % width + 0.5f
            val globalY = top + index / width + 0.5f
            val along = globalX * glyphSampleCell.advanceAxis.x +
                globalY * glyphSampleCell.advanceAxis.y
            val across = globalX * glyphSampleCell.crossAxis.x +
                globalY * glyphSampleCell.crossAxis.y
            minimumAdvanceInk = min(minimumAdvanceInk, along)
            maximumAdvanceInk = max(maximumAdvanceInk, along)
            minimumCrossInk = min(minimumCrossInk, across)
            maximumCrossInk = max(maximumCrossInk, across)
        }
        val advanceInkExtent = if (
            minimumAdvanceInk.isFinite() && maximumAdvanceInk.isFinite()
        ) {
            maximumAdvanceInk - minimumAdvanceInk +
                2f * pixelHalfExtentOnAxis(glyphSampleCell.advanceAxis)
        } else {
            inkBounds.width
        }.coerceAtLeast(1f)
        val crossInkExtent = if (
            minimumCrossInk.isFinite() && maximumCrossInk.isFinite()
        ) {
            maximumCrossInk - minimumCrossInk +
                2f * pixelHalfExtentOnAxis(glyphSampleCell.crossAxis)
        } else {
            inkBounds.height
        }.coerceAtLeast(1f)
        val inkWidth = if (glyphSampleCell.isVertical) crossInkExtent else advanceInkExtent
        val inkHeight = if (glyphSampleCell.isVertical) advanceInkExtent else crossInkExtent
        val inkPixelCount = inkPixels.size
        val density = inkPixelCount.toFloat() / (inkWidth * inkHeight).coerceAtLeast(1f)
        val inkMask = ByteArray(contrasts.size) { index ->
            if (filteredInkMask[index]) 0xFF.toByte() else 0
        }
        val meanContrast = contrasts.indices.asSequence()
            .filter { filteredInkMask[it] }
            .map { sqrt(contrasts[it].toFloat()) }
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
        val inkSupport = BooleanArray(contrasts.size)
        for (y in 0 until height) {
            for (x in 0 until width) {
                if ((inkMask[y * width + x].toInt() and 0xFF) < 128) continue
                for (dy in -1..1) {
                    val ny = y + dy
                    if (ny !in 0 until height) continue
                    for (dx in -1..1) {
                        val nx = x + dx
                        if (nx in 0 until width) inkSupport[ny * width + nx] = true
                    }
                }
            }
        }
        val edgeCoverage = ByteArray(contrasts.size) { index ->
            val globalX = left + index % width + 0.5f
            val globalY = top + index / width + 0.5f
            if (!inkSupport[index] ||
                !glyphSampleCell.contains(globalX, globalY) ||
                (inkMask[index].toInt() and 0xFF) >= 128 ||
                colorVectorLengthSquared <= 1f
            ) {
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
            if (!filteredInkMask[index]) continue
            val weight = sqrt(contrasts[index].toFloat())
            weightedX += (index % width + 0.5f) * weight
            weightedY += (index / width + 0.5f) * weight
            centroidWeight += weight
        }
        val inkCentroid = if (centroidWeight > 0f) {
            Offset(weightedX / centroidWeight, weightedY / centroidWeight)
        } else {
            inkBounds.center
        }

        var perimeter = 0
        for (y in 0 until height) {
            for (x in 0 until width) {
                val index = y * width + x
                if (!filteredInkMask[index]) continue
                if (x == 0 || !filteredInkMask[index - 1]) perimeter++
                if (x == width - 1 || !filteredInkMask[index + 1]) perimeter++
                if (y == 0 || !filteredInkMask[index - width]) perimeter++
                if (y == height - 1 || !filteredInkMask[index + width]) perimeter++
            }
        }
        val inkPerimeterPx = perimeter.toFloat()
        val coarseStrokeEstimate = if (perimeter > 0) {
            (2f * inkPixelCount / perimeter).coerceAtLeast(0.5f)
        } else {
            min(inkWidth, inkHeight).coerceAtLeast(0.5f)
        }
        val strokeMaskPixels = IntArray(inkMask.size) { index ->
            if ((inkMask[index].toInt() and 0xFF) >= 128) -1 else 0
        }
        val strokeWidthPx = estimateStrokeWidthFromCrossSections(
            maskPixels = strokeMaskPixels,
            outputWidth = width,
            outputHeight = height,
            expectedStrokeWidthPx = coarseStrokeEstimate,
        ).takeIf { it > 0f } ?: coarseStrokeEstimate
        val edgeTransitionWidthPx = edgePixelCount.toFloat() / inkPerimeterPx.coerceAtLeast(1f)
        val edgeBlurRadiusPx = ((edgeTransitionWidthPx - 1f) * 0.5f).coerceAtLeast(0f)
        val edgeSoftness = edgePixelCount.toFloat() /
            (edgePixelCount + inkPixelCount).coerceAtLeast(1)
        val foregroundLuminance = luminance(
            (color.toArgb() shr 16) and 0xFF,
            (color.toArgb() shr 8) and 0xFF,
            color.toArgb() and 0xFF,
        )
        val colorStdDev = if (inkPixels.isEmpty()) 0f else {
            val meanR = inkPixels.map { (it shr 16) and 0xFF }.average()
            val meanG = inkPixels.map { (it shr 8) and 0xFF }.average()
            val meanB = inkPixels.map { it and 0xFF }.average()
            val variance = inkPixels.map { pixel ->
                val dr = ((pixel shr 16) and 0xFF) - meanR
                val dg = ((pixel shr 8) and 0xFF) - meanG
                val db = (pixel and 0xFF) - meanB
                (dr * dr + dg * dg + db * db) / 3.0
            }.average()
            sqrt(variance).toFloat()
        }

        val inkPoints = ArrayList<Offset>(inkPixelCount)
        for (index in filteredInkMask.indices) {
            if (!filteredInkMask[index]) continue
            inkPoints += Offset(
                left + index % width + 0.5f,
                top + index / width + 0.5f,
            )
        }
        var maximumCross = Float.NEGATIVE_INFINITY
        inkPoints.forEach { point ->
            val projection = point.x * glyphSampleCell.crossAxis.x +
                point.y * glyphSampleCell.crossAxis.y
            maximumCross = max(maximumCross, projection)
        }
        var bottomSumX = 0f
        var bottomSumY = 0f
        var bottomCount = 0
        inkPoints.forEach { point ->
            val projection = point.x * glyphSampleCell.crossAxis.x +
                point.y * glyphSampleCell.crossAxis.y
            if (maximumCross - projection <= 0.75f) {
                bottomSumX += point.x
                bottomSumY += point.y
                bottomCount++
            }
        }
        val inkBottomCenter = if (bottomCount > 0) {
            Offset(bottomSumX / bottomCount, bottomSumY / bottomCount)
        } else {
            Offset(left + inkBounds.center.x, top + inkBounds.center.y)
        }
        val center = Offset(left + inkBounds.center.x, top + inkBounds.center.y)
        val angle = Math.toDegrees(
            atan2(
                glyphSampleCell.advanceAxis.y.toDouble(),
                glyphSampleCell.advanceAxis.x.toDouble(),
            )
        ).toFloat()
        val boxAlong = (glyphSampleCell.maxAdvance - glyphSampleCell.minAdvance).coerceAtLeast(1f)
        val boxAcross = (glyphSampleCell.maxCross - glyphSampleCell.minCross).coerceAtLeast(1f)
        val boxWidth = if (glyphSampleCell.isVertical) boxAcross else boxAlong
        val boxHeight = if (glyphSampleCell.isVertical) boxAlong else boxAcross

        return CharacterInkStats(
            character = character,
            bounds = IntRect(left, top, right, bottom),
            sourceAlphaMean = sourceAlphaMean,
            sourceAlphaMin = sourceAlphaMin,
            sourceAlphaMax = sourceAlphaMax,
            inkBounds = inkBounds,
            color = color,
            inkWidth = inkWidth,
            inkHeight = inkHeight,
            density = density,
            inkPixelCount = inkPixelCount,
            edgePixelCount = edgePixelCount,
            inkMask = inkMask,
            edgeCoverage = edgeCoverage,
            sourceAlphaCoverage = sourceAlphaCoverage,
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
            advanceAxis = glyphSampleCell.advanceAxis,
            crossAxis = glyphSampleCell.crossAxis,
            isVertical = glyphSampleCell.isVertical,
            boxWidth = boxWidth,
            boxHeight = boxHeight,
        )
    } finally {
        crop.recycle()
    }
}


// 半个像素方格沿任意单位轴的投影半径，用于把像素中心换算成真实外边界。
private fun pixelHalfExtentOnAxis(axis: Offset): Float =
    (abs(axis.x) + abs(axis.y)) * 0.5f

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
 * 对 79 项档案内容分别计算校验值（包含整行参照和可复制的同行目标字符样本）（包含整行参照像素与样式参数）。
 *
 * rendererReadbackHash 和 rendererReadbackFieldHashes 是校验元数据，不参与自身哈希。
 * 每个字段单独 try/catch：某个字段读取失败只记录该字段，剩余字段继续读取。
 */
private fun archiveReferenceContextValue(
    context: TextStyleReferenceContext?,
): CharacterArchiveFieldValue {
    requireNotNull(context) { "缺少清理前保存的整行参照档案" }
    require(context.isWholeLine) { "参照档案不是整行范围" }
    val crop = context.crop.asAndroidBitmap()
    require(!crop.isRecycled && crop.width == context.bounds.width && crop.height == context.bounds.height) {
        "整行参照图尺寸或生命周期异常"
    }
    val pixels = IntArray(crop.width * crop.height)
    crop.getPixels(pixels, 0, crop.width, 0, 0, crop.width, crop.height)
    var hash = CHARACTER_ARCHIVE_HASH_SEED
    fun mix(value: Any?) {
        hash = mixCharacterArchiveHash(hash, hashCharacterArchiveValue(value))
    }
    mix(context.bounds); mix(context.isWholeLine); mix(context.referenceCharacterCount)
    mix(context.inkHeightPx); mix(context.inkWidthPx); mix(context.strokeWidthPx)
    mix(context.edgeBlurRadiusPx); mix(context.edgeSoftness); mix(context.meanEdgeCoverage)
    mix(context.meanContrast); mix(context.foregroundColor); mix(context.backgroundColor)
    mix(context.colorStdDev); mix(context.foregroundLuminance); mix(context.backgroundLuminance)
    mix(context.isBold); mix(context.angleDegrees); mix(context.baselineProjectionPx)
    mix(context.topEdgeProjectionPx)
    mix(context.cellWidthPx); mix(context.cellHeightPx)
    mix(crop.width); mix(crop.height); mix(crop.density)
    pixels.forEach { hash = mixCharacterArchiveHash(hash, it.toLong()) }
    return CharacterArchiveFieldValue(
        fingerprint = hash,
        summary = "整行参照 ${crop.width}×${crop.height}px；同行样本 ${context.referenceCharacterCount} 个；" +
            "字高/参考宽 ${context.inkHeightPx}/${context.inkWidthPx}px；笔画 ${context.strokeWidthPx}px；" +
            "边缘扩散 ${context.edgeBlurRadiusPx}px；颜色 ${colorHex(context.foregroundColor.toArgb())}；" +
            "上边线 ${context.topEdgeProjectionPx}px；背景 ${colorHex(context.backgroundColor.toArgb())}；原始像素 ${pixels.size}；校验 ${formatCharacterArchiveHash(hash)}",
    )
}
private fun archiveImageGlyphReferencesValue(
    references: List<TextGlyphReference>,
): CharacterArchiveFieldValue {
    var hash = CHARACTER_ARCHIVE_HASH_SEED
    fun mix(value: Any?) {
        hash = mixCharacterArchiveHash(hash, hashCharacterArchiveValue(value))
    }
    references.forEach { reference ->
        require(reference.text.isNotEmpty()) { "全图 OCR 字形样本不能是空字符" }
        val expected = reference.cropWidthPx.toLong() * reference.cropHeightPx
        require(expected in 1..Int.MAX_VALUE.toLong() &&
            reference.inkMask.size.toLong() == expected &&
            reference.edgeCoverage.size.toLong() == expected &&
            reference.sourceAlphaCoverage.size.toLong() == expected
        ) { "同行字形遮罩/边缘数组尺寸不匹配：${reference.text}" }
        mix(reference.text); mix(reference.confidence); mix(reference.cropOffset)
        mix(reference.cropWidthPx); mix(reference.cropHeightPx)
        mix(reference.inkMask); mix(reference.edgeCoverage)
        mix(reference.sourceAlphaCoverage); mix(reference.inkBounds)
        mix(reference.inkWidthPx); mix(reference.inkHeightPx); mix(reference.inkDensity)
        mix(reference.strokeWidthPx); mix(reference.edgeBlurRadiusPx)
        mix(reference.bottomOffsetFromBaselinePx); mix(reference.edgeSoftness); mix(reference.meanEdgeCoverage); mix(reference.meanContrast)
        mix(reference.color); mix(reference.backgroundColor); mix(reference.colorStdDev)
        mix(reference.foregroundLuminance); mix(reference.backgroundLuminance)
        mix(reference.isBold); mix(reference.angleDegrees); mix(reference.cellWidthPx)
        mix(reference.cellHeightPx); mix(reference.isVertical)
    }
    return CharacterArchiveFieldValue(
        fingerprint = hash,
        summary = "整张图片 OCR 中可复制的目标字符样本 ${references.size} 个：" +
            references.joinToString { "「${it.text}」${it.cropWidthPx}×${it.cropHeightPx}px/墨迹${it.inkWidthPx}×${it.inkHeightPx}px" } +
            "；像素遮罩、边缘覆盖与源 alpha 均已校验。",
    )
}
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
    record("sourceReferenceContext") { archiveReferenceContextValue(snapshot.sourceReferenceContext) }
    record("sourceImageGlyphReferences") { archiveImageGlyphReferencesValue(snapshot.sourceImageGlyphReferences) }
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
    } else if (expectedSummaries.size != 79) {
        failures += IllegalStateException(
            "清理前逐字段原值摘要数量异常：应为 79，实际为 ${expectedSummaries.size}"
        )
    }
    if (expected.isEmpty()) {
        failures += IllegalStateException("缺少清理前保存的逐字段校验表")
    } else if (expected.size != 79) {
        failures += IllegalStateException(
            "清理前逐字段校验表数量异常：应为 79，实际为 ${expected.size}"
        )
    }
    if (actual.size + readback.readErrors.size != 79) {
        failures += IllegalStateException(
            "本次完整回读数量异常：成功 ${actual.size} 项，失败 ${readback.readErrors.size} 项"
        )
    }
    if (actualSummaries.size + readback.readErrors.size != 79) {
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
    if (readback.fieldFingerprints.size != 79) {
        failures += IllegalStateException(
            "保存档案时成功生成的字段校验值应为 79 项，实际为 ${readback.fieldFingerprints.size} 项。"
        )
    }
    if (readback.fieldSummaries.size != 79) {
        failures += IllegalStateException(
            "保存档案时成功生成的字段原值摘要应为 79 项，实际为 ${readback.fieldSummaries.size} 项。"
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
    val sourcePixelCoverage: FloatArray? = null,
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

/**
 * 新字符使用整行统一边缘参数，而不是目标旧字或外部样本各自的边缘曲线。
 * meanEdgeCoverage 表示同行边缘像素平均覆盖；edgeBlurRadiusPx 决定过渡带宽。
 */
private fun buildRowStyleEdgeCoverageProfile(
    snapshot: TextCharacterSnapshot,
): SourceEdgeCoverageProfile {
    val rowStyle = requireNotNull(snapshot.sourceReferenceContext) {
        "缺少整行样式档案，不能生成新字符"
    }
    require(rowStyle.referenceCharacterCount > 0) {
        "整行没有可验证的字符样式参照，不能生成新字符"
    }
    val meanEdge = rowStyle.meanEdgeCoverage.coerceIn(1f, 254f)
    val outsideExtent = max(1f, rowStyle.edgeBlurRadiusPx.coerceAtLeast(0f) + 1f)
    val firstBin = -max(2, kotlin.math.ceil(outsideExtent * 2f).toInt())
    val lastBin = 0
    val coverage = FloatArray(lastBin - firstBin + 1) { index ->
        val distance = (firstBin + index) * 0.5f
        when {
            distance <= -outsideExtent -> 0f
            distance < -0.5f -> {
                val fraction = (distance + outsideExtent) /
                    (outsideExtent - 0.5f).coerceAtLeast(0.5f)
                meanEdge * fraction.coerceIn(0f, 1f)
            }
            distance <= 0f -> meanEdge
            else -> 255f
        }
    }
    return SourceEdgeCoverageProfile(
        firstHalfPixelBin = firstBin,
        coverageByHalfPixelBin = coverage,
        outsideExtentPx = outsideExtent,
        distanceScale = 1f,
        solidThresholdAlpha = 128,
        sourcePixelCoverage = null,
    )
}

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
    val sourcePixelCoverage = FloatArray(pixelCount) { index ->
        val stored = (snapshot.sourceEdgeCoverage[index].toInt() and 0xFF).toFloat()
        val alpha = ((originalPixels[index] ushr 24) and 0xFF) / 255f
        stored * alpha
    }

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
            sourcePixelCoverage = sourcePixelCoverage,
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
        val coverage = sourcePixelCoverage[index]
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
            sourcePixelCoverage = sourcePixelCoverage,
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
        sourcePixelCoverage = sourcePixelCoverage,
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
    sourcePixelCoverage: FloatArray? = null,
    sourceCropWidth: Int = 0,
    sourceCropHeight: Int = 0,
    sourceCropOutputLeft: Int = 0,
    sourceCropOutputTop: Int = 0,
    useMaskCoverageAsAlpha: Boolean = false,
    coverageMaskOutput: IntArray? = null,
): Bitmap {
    val pixelCount = outputWidth * outputHeight
    require(coverageMaskOutput == null || coverageMaskOutput.size == pixelCount) {
        "输出覆盖率审计遮罩尺寸不匹配"
    }
    if (sourcePixelCoverage != null) {
        require(sourceCropWidth > 0 && sourceCropHeight > 0)
        require(sourcePixelCoverage.size == sourceCropWidth * sourceCropHeight)
    }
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
            val index = y * outputWidth + x
            val sourceCoverage = if (useMaskCoverageAsAlpha) {
                // 新路径栅格化时已经生成了自己的抗锯齿覆盖率，直接使用该像素 alpha。
                // 不再把原字符（例如窄笔画“1”）的边缘曲线错误套用到新字符上。
                ((maskPixels[index] ushr 24) and 0xFF).toFloat()
            } else {
                var nearestDistanceSquared = Float.POSITIVE_INFINITY
                for (contourIndex in contour) {
                    val dx = x - contourIndex % outputWidth
                    val dy = y - contourIndex / outputWidth
                    val distanceSquared = (dx * dx + dy * dy).toFloat()
                    if (distanceSquared < nearestDistanceSquared) {
                        nearestDistanceSquared = distanceSquared
                    }
                }
                val distance = sqrt(nearestDistanceSquared)
                // 轮廓像素到边界按半像素处理：实心侧 +0.5px，背景侧 -0.5px，
                // 避免内外边界同时落在距离 0 并被当成同一种覆盖率。
                val signedDistance = if (solidMask[index]) {
                    distance + 0.5f
                } else {
                    -distance - 0.5f
                }
                if (sourcePixelCoverage != null) {
                    val sourceX = x - sourceCropOutputLeft
                    val sourceY = y - sourceCropOutputTop
                    if (sourceX in 0 until sourceCropWidth && sourceY in 0 until sourceCropHeight) {
                        sourcePixelCoverage[sourceY * sourceCropWidth + sourceX]
                    } else {
                        0f
                    }
                } else {
                    profile.sample(signedDistance).toFloat()
                }
            }
            val normalizedCoverage = sourceCoverage.roundToInt().coerceIn(0, 255)
            coverageMaskOutput?.set(
                index,
                (normalizedCoverage shl 24) or 0x00FFFFFF,
            )
            val alpha = (sourceCoverage * alphaScale).roundToInt().coerceIn(0, 255)
            if (alpha > 0) outputPixels[index] = (alpha shl 24) or color
        }
    }

    layer.setPixels(outputPixels, 0, outputWidth, 0, 0, outputWidth, outputHeight)
    return layer
}

private fun estimateStrokeWidthFromCrossSections(
    maskPixels: IntArray,
    outputWidth: Int,
    outputHeight: Int,
    expectedStrokeWidthPx: Float,
): Float {
    var left = outputWidth
    var top = outputHeight
    var right = -1
    var bottom = -1
    for (index in maskPixels.indices) {
        if (((maskPixels[index] ushr 24) and 0xFF) < 128) continue
        val x = index % outputWidth
        val y = index / outputWidth
        left = min(left, x)
        top = min(top, y)
        right = max(right, x)
        bottom = max(bottom, y)
    }
    if (right < left || bottom < top) return 0f

    val width = right - left + 1
    val height = bottom - top + 1
    val solid = BooleanArray(width * height)
    for (y in 0 until height) {
        for (x in 0 until width) {
            val sourceIndex = (top + y) * outputWidth + left + x
            solid[y * width + x] =
                ((maskPixels[sourceIndex] ushr 24) and 0xFF) >= 128
        }
    }

    // 搜索半径同时覆盖墨迹尺寸的一半，避免样本端与输出端因传入的粗略
    // expectedStrokeWidth 不同而使用不同邻域；相同二值字形必须得到相同测量值。
    val sizeBasedRadius = (min(width, height) / 2f).roundToInt()
    val styleBasedRadius = (expectedStrokeWidthPx * 1.5f + 2f).roundToInt()
    val searchRadius = max(sizeBasedRadius, styleBasedRadius).coerceIn(2, 32)
    val distanceToBackground = FloatArray(solid.size)
    for (y in 0 until height) {
        for (x in 0 until width) {
            val index = y * width + x
            if (!solid[index]) continue
            var nearestSquared = Float.POSITIVE_INFINITY
            for (dy in -searchRadius..searchRadius) {
                val ny = y + dy
                for (dx in -searchRadius..searchRadius) {
                    val nx = x + dx
                    if (nx in 0 until width && ny in 0 until height &&
                        solid[ny * width + nx]
                    ) continue
                    val distanceSquared = (dx * dx + dy * dy).toFloat()
                    if (distanceSquared < nearestSquared) nearestSquared = distanceSquared
                }
            }
            distanceToBackground[index] = sqrt(nearestSquared)
        }
    }

    val widths = mutableListOf<Float>()
    for (y in 0 until height) {
        for (x in 0 until width) {
            val index = y * width + x
            if (!solid[index]) continue
            val radius = distanceToBackground[index]
            if (radius < 1f || !radius.isFinite()) continue

            // 只从距离场的局部脊线上采样，避免把边缘像素当成笔画中心。
            var isRidge = true
            for (dy in -1..1) {
                for (dx in -1..1) {
                    if (dx == 0 && dy == 0) continue
                    val nx = x + dx
                    val ny = y + dy
                    if (nx !in 0 until width || ny !in 0 until height) continue
                    val neighbourRadius = distanceToBackground[ny * width + nx]
                    if (neighbourRadius > radius + 0.001f) isRidge = false
                }
            }
            if (!isRidge) continue

            // 在脊线两侧寻找近似相反的边界点，测量真正的横截面跨度。
            val boundaryPoints = mutableListOf<Triple<Int, Int, Float>>()
            for (dy in -searchRadius..searchRadius) {
                val ny = y + dy
                for (dx in -searchRadius..searchRadius) {
                    val nx = x + dx
                    if (nx in 0 until width && ny in 0 until height &&
                        solid[ny * width + nx]
                    ) continue
                    val distanceSquared = (dx * dx + dy * dy).toFloat()
                    val distance = sqrt(distanceSquared)
                    if (distance <= radius + 1.25f) {
                        boundaryPoints += Triple(nx, ny, distance)
                    }
                }
            }

            var bestWidth = Float.POSITIVE_INFINITY
            var bestBalance = Float.POSITIVE_INFINITY
            for (firstIndex in boundaryPoints.indices) {
                val first = boundaryPoints[firstIndex]
                val firstDx = first.first - x
                val firstDy = first.second - y
                for (secondIndex in firstIndex + 1 until boundaryPoints.size) {
                    val second = boundaryPoints[secondIndex]
                    val secondDx = second.first - x
                    val secondDy = second.second - y
                    val dot = firstDx * secondDx + firstDy * secondDy
                    val lengthProduct = first.third * second.third
                    if (lengthProduct <= 0f || dot > -0.25f * lengthProduct) continue
                    val span = hypot(
                        (first.first - second.first).toFloat(),
                        (first.second - second.second).toFloat(),
                    )
                    val balance = abs(first.third - second.third)
                    val widthEstimate = (span - 1f).coerceAtLeast(0.5f)
                    if (balance < bestBalance ||
                        (balance == bestBalance && widthEstimate < bestWidth)
                    ) {
                        bestBalance = balance
                        bestWidth = widthEstimate
                    }
                }
            }
            if (bestWidth.isFinite()) widths += bestWidth
        }
    }
    if (widths.isEmpty()) return 0f
    val sorted = widths.sorted()
    return sorted[sorted.size / 2]
}

private data class ReplacementPixelAudit(
    val summary: String,
    val issues: List<String>,
)

private fun auditReplacementPixelLayer(
    pixelLayer: Bitmap,
    maskPixels: IntArray,
    snapshot: TextCharacterSnapshot,
    isOriginalGlyph: Boolean,
    patchOffset: IntOffset,
    sourcePixelCoverage: FloatArray?,
    expectedGlyphWidthPx: Float?,
    expectedGlyphHeightPx: Float?,
    expectedGlyphTopOffsetPx: Float?,
    expectedGlyphBottomOffsetPx: Float?,
    expectEmptyGlyph: Boolean,
    expectedStyleStrokeWidthPx: Float?,
    expectedStyleBlurRadiusPx: Float?,
    expectedStyleMeanEdgeCoverage: Float?,
    nativePixelCopyMismatchPixels: Int?,
    useMaskCoverageAsAlpha: Boolean,
): ReplacementPixelAudit {
    val outputWidth = pixelLayer.width
    val outputHeight = pixelLayer.height
    val outputPixels = IntArray(outputWidth * outputHeight)
    pixelLayer.getPixels(outputPixels, 0, outputWidth, 0, 0, outputWidth, outputHeight)

    val expectedColor = snapshot.rendererColor and 0x00FFFFFF
    val alphaScale =
        (snapshot.rendererAlpha.coerceIn(0, 255) / 255f) *
            (((snapshot.rendererColor ushr 24) and 0xFF) / 255f)
    var comparedPixels = 0
    var alphaMismatchPixels = 0
    var colorMismatchPixels = 0
    var maskMismatchPixels = 0
    var maskPixelsCount = 0
    var visiblePixels = 0
    var corePixels = 0
    var coreAlphaMin = 255
    var coreAlphaTotal = 0L
    var actualMinX = outputWidth
    var actualMinY = outputHeight
    var actualMaxX = -1
    var actualMaxY = -1
    var minAdvance = Float.POSITIVE_INFINITY
    var maxAdvance = Float.NEGATIVE_INFINITY
    var minCross = Float.POSITIVE_INFINITY
    var maxCross = Float.NEGATIVE_INFINITY
    var solidAreaPixels = 0
    var solidPerimeterPixels = 0
    var edgePixelCount = 0
    var edgeAlphaTotal = 0L
    val coreRed = mutableListOf<Int>()
    val coreGreen = mutableListOf<Int>()
    val coreBlue = mutableListOf<Int>()

    if (isOriginalGlyph) {
        require(sourcePixelCoverage != null &&
            sourcePixelCoverage.size == snapshot.cropWidthPx * snapshot.cropHeightPx
        ) { "原始字符逐像素覆盖率数据缺失或尺寸不匹配" }
    }

    val sourceLeft = snapshot.cropOffset.x - patchOffset.x
    val sourceTop = snapshot.cropOffset.y - patchOffset.y
    val total = min(maskPixels.size, outputPixels.size)
    for (index in 0 until total) {
        val maskAlpha = (maskPixels[index] ushr 24) and 0xFF
        val outputPixel = outputPixels[index]
        val outputAlpha = (outputPixel ushr 24) and 0xFF
        if (maskAlpha > 0) {
            maskPixelsCount++
            if (maskAlpha in 1..249) {
                edgePixelCount++
                edgeAlphaTotal += maskAlpha.toLong()
            }
            val expectedAlpha = (maskAlpha * alphaScale).roundToInt().coerceIn(0, 255)
            if (abs(outputAlpha - expectedAlpha) > 2) alphaMismatchPixels++
            if (outputAlpha > 0) {
                visiblePixels++
                if (!matchesPremultipliedColor(outputPixel, expectedColor)) colorMismatchPixels++
                val x = index % outputWidth
                val y = index / outputWidth
                actualMinX = min(actualMinX, x)
                actualMinY = min(actualMinY, y)
                actualMaxX = max(actualMaxX, x)
                actualMaxY = max(actualMaxY, y)
            }
            if (maskAlpha >= 128) {
                val x = index % outputWidth
                val y = index / outputWidth
                val globalX = x + patchOffset.x + 0.5f
                val globalY = y + patchOffset.y + 0.5f
                val advance = globalX * snapshot.sourceAdvanceAxis.x +
                    globalY * snapshot.sourceAdvanceAxis.y
                val cross = globalX * snapshot.sourceCrossAxis.x +
                    globalY * snapshot.sourceCrossAxis.y
                minAdvance = min(minAdvance, advance)
                maxAdvance = max(maxAdvance, advance)
                minCross = min(minCross, cross)
                maxCross = max(maxCross, cross)

                solidAreaPixels++
                if (x == 0 || ((maskPixels[index - 1] ushr 24) and 0xFF) < 128) {
                    solidPerimeterPixels++
                }
                if (x == outputWidth - 1 || ((maskPixels[index + 1] ushr 24) and 0xFF) < 128) {
                    solidPerimeterPixels++
                }
                if (y == 0 || ((maskPixels[index - outputWidth] ushr 24) and 0xFF) < 128) {
                    solidPerimeterPixels++
                }
                if (y == outputHeight - 1 || ((maskPixels[index + outputWidth] ushr 24) and 0xFF) < 128) {
                    solidPerimeterPixels++
                }
            }
            if (maskAlpha >= 250) {
                if (outputAlpha >= 250) {
                    coreRed += (outputPixel ushr 16) and 0xFF
                    coreGreen += (outputPixel ushr 8) and 0xFF
                    coreBlue += outputPixel and 0xFF
                }
                corePixels++
                coreAlphaMin = min(coreAlphaMin, outputAlpha)
                coreAlphaTotal += outputAlpha.toLong()
            }
        }
    }

    if (isOriginalGlyph) {
        val coverage = sourcePixelCoverage!!
        for (y in 0 until snapshot.cropHeightPx) {
            for (x in 0 until snapshot.cropWidthPx) {
                val outputX = sourceLeft + x
                val outputY = sourceTop + y
                if (outputX !in 0 until outputWidth || outputY !in 0 until outputHeight) {
                    maskMismatchPixels++
                    continue
                }
                val sourceIndex = y * snapshot.cropWidthPx + x
                val outputIndex = outputY * outputWidth + outputX
                val expectedInk =
                    (snapshot.sourceInkMask[sourceIndex].toInt() and 0xFF) >= 128
                val actualInk = ((maskPixels[outputIndex] ushr 24) and 0xFF) > 0
                if (expectedInk != actualInk) maskMismatchPixels++

                val expectedAlpha = (coverage[sourceIndex] * alphaScale)
                    .roundToInt().coerceIn(0, 255)
                val actualAlpha = (outputPixels[outputIndex] ushr 24) and 0xFF
                comparedPixels++
                if (abs(actualAlpha - expectedAlpha) > 2) alphaMismatchPixels++
                if (expectedAlpha > 0 &&
                    !matchesPremultipliedColor(outputPixels[outputIndex], expectedColor)
                ) {
                    colorMismatchPixels++
                }
            }
        }
    }

    val issues = mutableListOf<String>()
    if (!expectEmptyGlyph && (maskPixelsCount == 0 || visiblePixels == 0)) {
        issues += "字形没有生成可见像素。"
    }
    if (alphaMismatchPixels > 0) {
        issues += "像素透明度与应使用的覆盖率不一致：$alphaMismatchPixels 个像素。"
    }
    if (colorMismatchPixels > 0) {
        issues += "输出 RGB 与封存绘制颜色不一致：$colorMismatchPixels 个像素。"
    }
    // 将实心像素中心投影换算成像素外沿，再与同行保存的上下边线比较。
    // 这样目标和实测都代表真实边界，不会把半个像素的中心偏移误判成上移/下移。
    val advanceHalfExtent = pixelHalfExtentOnAxis(snapshot.sourceAdvanceAxis)
    val crossHalfExtent = pixelHalfExtentOnAxis(snapshot.sourceCrossAxis)
    val advanceExtent = if (minAdvance.isFinite() && maxAdvance.isFinite()) {
        (maxAdvance - minAdvance + 2f * advanceHalfExtent).coerceAtLeast(0f)
    } else {
        0f
    }
    val crossExtent = if (minCross.isFinite() && maxCross.isFinite()) {
        (maxCross - minCross + 2f * crossHalfExtent).coerceAtLeast(0f)
    } else {
        0f
    }
    val actualInkWidth = if (snapshot.isVertical) crossExtent else advanceExtent
    val actualInkHeight = if (snapshot.isVertical) advanceExtent else crossExtent
    val actualTopEdgeProjection = minCross - crossHalfExtent
    val actualBottomEdgeProjection = maxCross + crossHalfExtent
    val expectedGlyphBottomProjection = snapshot.sourceLineBaselineProjectionPx +
        (expectedGlyphBottomOffsetPx ?: 0f)
    val baselineDelta = if (!snapshot.isVertical && maxCross.isFinite()) {
        actualBottomEdgeProjection - expectedGlyphBottomProjection
    } else {
        0f
    }
    val expectedGlyphTopProjection = snapshot.sourceLineBaselineProjectionPx +
        (expectedGlyphTopOffsetPx ?: 0f)
    val topEdgeDelta = if (!snapshot.isVertical && expectedGlyphTopOffsetPx != null &&
        minCross.isFinite()
    ) {
        actualTopEdgeProjection - expectedGlyphTopProjection
    } else {
        0f
    }
    val targetStyleStrokeWidth = expectedStyleStrokeWidthPx
        ?: snapshot.sourceReferenceContext?.strokeWidthPx
        ?: snapshot.referenceStrokeWidthPx
    val targetStyleBlurRadius = expectedStyleBlurRadiusPx
        ?: snapshot.sourceReferenceContext?.edgeBlurRadiusPx
        ?: snapshot.sourceEdgeBlurRadiusPx
    // 样本提取与最终图层都使用 estimateStrokeWidthFromCrossSections；
    // 只要二值墨迹相同，算法输出就必须可直接比较。
    val actualStrokeWidth = estimateStrokeWidthFromCrossSections(
        maskPixels = maskPixels,
        outputWidth = outputWidth,
        outputHeight = outputHeight,
        expectedStrokeWidthPx = targetStyleStrokeWidth,
    )
    val actualBlurRadius = if (solidPerimeterPixels > 0) {
        ((edgePixelCount.toFloat() / solidPerimeterPixels - 1f) * 0.5f)
            .coerceAtLeast(0f)
    } else {
        0f
    }
    val actualMeanEdgeCoverage = if (edgePixelCount > 0) {
        edgeAlphaTotal.toFloat() / edgePixelCount
    } else {
        0f
    }
    fun channelMedian(values: List<Int>): Int {
        if (values.isEmpty()) return 0
        val sorted = values.sorted()
        return sorted[sorted.size / 2]
    }
    val actualCoreColor = if (coreRed.isNotEmpty()) {
        android.graphics.Color.rgb(
            channelMedian(coreRed),
            channelMedian(coreGreen),
            channelMedian(coreBlue),
        )
    } else {
        0
    }
    val expectedCoreColor = snapshot.rendererColor
    val colorDeltaRed = abs(
        ((actualCoreColor ushr 16) and 0xFF) - ((expectedCoreColor ushr 16) and 0xFF)
    )
    val colorDeltaGreen = abs(
        ((actualCoreColor ushr 8) and 0xFF) - ((expectedCoreColor ushr 8) and 0xFF)
    )
    val colorDeltaBlue = abs(
        (actualCoreColor and 0xFF) - (expectedCoreColor and 0xFF)
    )
    if (!isOriginalGlyph && expectedGlyphHeightPx != null &&
        abs(actualInkHeight - expectedGlyphHeightPx) > 1.5f
    ) {
        issues += "实际墨迹高度没有达到保存的目标高度：目标 ${expectedGlyphHeightPx}px，像素实测 ${actualInkHeight}px。"
    }
    if (!isOriginalGlyph && expectedGlyphWidthPx != null &&
        abs(actualInkWidth - expectedGlyphWidthPx) > 1.5f
    ) {
        issues += "实际墨迹宽度没有达到保存的参考宽度：目标 ${expectedGlyphWidthPx}px，像素实测 ${actualInkWidth}px。"
    }
    if (!isOriginalGlyph && !snapshot.isVertical && expectedGlyphTopOffsetPx != null &&
        abs(topEdgeDelta) > 0.001f
    ) {
        issues += "实际字形顶部没有对齐同行同类别字符的上边线：目标投影 ${expectedGlyphTopProjection}px，像素外沿实测 ${actualTopEdgeProjection}px，偏差 ${topEdgeDelta}px。"
    }
    if (!isOriginalGlyph && !snapshot.isVertical && abs(baselineDelta) > 0.001f) {
        issues += "实际字形底部没有对齐同行同类别字符的下边线（已计入该字形下伸笔画）：目标投影 ${expectedGlyphBottomProjection}px，像素外沿实测 ${actualBottomEdgeProjection}px，偏差 ${baselineDelta}px。"
    }
    if (nativePixelCopyMismatchPixels != null && nativePixelCopyMismatchPixels > 0) {
        issues += "同行原始字形逐像素复制不一致：${nativePixelCopyMismatchPixels} 个 alpha 像素与源样本不同。"
    }
    if (nativePixelCopyMismatchPixels == null && !useMaskCoverageAsAlpha &&
        !isOriginalGlyph && !expectEmptyGlyph && targetStyleStrokeWidth > 0f &&
        abs(actualStrokeWidth - targetStyleStrokeWidth) >
        max(0.9f, targetStyleStrokeWidth * 0.25f)
    ) {
        issues += "最终像素笔画粗细与本次实际采用的原始样本/整行参照不符：目标 ${targetStyleStrokeWidth}px，像素实测 ${actualStrokeWidth}px。"
    }
    if (nativePixelCopyMismatchPixels == null && !useMaskCoverageAsAlpha &&
        !isOriginalGlyph && !expectEmptyGlyph &&
        abs(actualBlurRadius - targetStyleBlurRadius) > 0.55f
    ) {
        issues += "最终像素边缘扩散与本次实际采用的原始样本/整行参照不符：目标 ${targetStyleBlurRadius}px，像素实测 ${actualBlurRadius}px。"
    }
    if (nativePixelCopyMismatchPixels == null && !useMaskCoverageAsAlpha &&
        !isOriginalGlyph && !expectEmptyGlyph && expectedStyleMeanEdgeCoverage != null &&
        edgePixelCount > 0 &&
        abs(actualMeanEdgeCoverage - expectedStyleMeanEdgeCoverage) > 45f
    ) {
        issues += "最终抗锯齿边缘覆盖率与本次实际采用的参照不符：目标 ${expectedStyleMeanEdgeCoverage}，像素实测 ${actualMeanEdgeCoverage}。"
    }
    if (!isOriginalGlyph && coreRed.isNotEmpty() &&
        max(colorDeltaRed, max(colorDeltaGreen, colorDeltaBlue)) > 2
    ) {
        issues += "实心像素颜色与封存参考颜色不符：目标 ${colorHex(expectedCoreColor)}，实测 ${colorHex(actualCoreColor)}，RGB 差值 $colorDeltaRed/$colorDeltaGreen/$colorDeltaBlue。"
    }
    if (isOriginalGlyph && maskMismatchPixels > 0) {
        issues += "原字形遮罩位置/数量恢复不一致：$maskMismatchPixels 个像素。"
    }
    val bounds = if (visiblePixels > 0) {
        "${actualMaxX - actualMinX + 1}×${actualMaxY - actualMinY + 1}"
    } else {
        "无"
    }
    val averageCoreAlpha = if (corePixels > 0) {
        (coreAlphaTotal / corePixels).toInt()
    } else {
        0
    }
    val summary = if (isOriginalGlyph) {
        "原字形像素：封存实心遮罩 $maskPixelsCount；输出可见像素 $visiblePixels；遮罩差异 $maskMismatchPixels；边缘/颜色像素差异 $alphaMismatchPixels/$colorMismatchPixels；输出边界 $bounds。"
    } else if (expectEmptyGlyph) {
        "空白字符：按替换要求不生成字形像素；输出可见像素 $visiblePixels。"
    } else {
        val edgePixels = maskPixels.count { alpha ->
            val value = (alpha ushr 24) and 0xFF
            value in 1..249
        }
        if (nativePixelCopyMismatchPixels != null) {
            "同行原样像素复制：源/输出 alpha 不一致 ${nativePixelCopyMismatchPixels} 个；覆盖 $maskPixelsCount 像素；可见 $visiblePixels；目标/实测宽度 ${expectedGlyphWidthPx ?: 0f}/${actualInkWidth}px；目标/实测高度 ${expectedGlyphHeightPx ?: 0f}/${actualInkHeight}px；上边线偏差 ${topEdgeDelta}px；下边线偏差 ${baselineDelta}px；目标/实测颜色 ${colorHex(expectedCoreColor)}/${colorHex(actualCoreColor)}；RGB 差值 $colorDeltaRed/$colorDeltaGreen/$colorDeltaBlue；透明度差异 $alphaMismatchPixels；输出边界 $bounds。"
        } else if (useMaskCoverageAsAlpha) {
            "OCR 样本边缘覆盖直接合成：已复用保存的真实抗锯齿 alpha；覆盖 $maskPixelsCount 像素；可见 $visiblePixels；目标/实测宽度 ${expectedGlyphWidthPx ?: 0f}/${actualInkWidth}px；目标/实测高度 ${expectedGlyphHeightPx ?: 0f}/${actualInkHeight}px；实测边缘平均覆盖率 ${actualMeanEdgeCoverage.roundToInt()}；上边线偏差 ${topEdgeDelta}px；下边线偏差 ${baselineDelta}px；透明度差异 $alphaMismatchPixels；输出边界 $bounds。"
        } else {
            "新字形像素实测：覆盖 $maskPixelsCount 像素；可见 $visiblePixels；实心核心 $corePixels；抗锯齿边缘 $edgePixels；目标/实测宽度 ${expectedGlyphWidthPx ?: 0f}/${actualInkWidth}px；目标/实测高度 ${expectedGlyphHeightPx ?: 0f}/${actualInkHeight}px；目标/实测笔画宽度 ${targetStyleStrokeWidth}/${actualStrokeWidth}px；目标/实测边缘扩散 ${targetStyleBlurRadius}/${actualBlurRadius}px；实测边缘平均覆盖率 ${actualMeanEdgeCoverage.roundToInt()}；上边线偏差 ${topEdgeDelta}px；下边线偏差 ${baselineDelta}px；目标/实测颜色 ${colorHex(expectedCoreColor)}/${colorHex(actualCoreColor)}；RGB 差值 $colorDeltaRed/$colorDeltaGreen/$colorDeltaBlue；透明度差异 $alphaMismatchPixels；输出边界 $bounds。"
        }
    }
    return ReplacementPixelAudit(summary, issues)
}

/**
 * 将清理前保存的原字形实心遮罩映射回原图坐标。
 * 这里只恢复字形几何；颜色与每个像素的透明度仍经过统一的输出合成。
 */
private fun fillSavedSourceGlyphMask(
    outputPixels: IntArray,
    outputWidth: Int,
    outputHeight: Int,
    snapshot: TextCharacterSnapshot,
    patchOffset: IntOffset,
) {
    val expected = snapshot.cropWidthPx * snapshot.cropHeightPx
    require(snapshot.sourceInkMask.size == expected) {
        "保存的原字形遮罩尺寸与原始裁剪图不一致"
    }
    var inkPixels = 0
    val outputLeft = snapshot.cropOffset.x - patchOffset.x
    val outputTop = snapshot.cropOffset.y - patchOffset.y
    for (y in 0 until snapshot.cropHeightPx) {
        for (x in 0 until snapshot.cropWidthPx) {
            val sourceIndex = y * snapshot.cropWidthPx + x
            if ((snapshot.sourceInkMask[sourceIndex].toInt() and 0xFF) < 128) continue
            val outputX = outputLeft + x
            val outputY = outputTop + y
            if (outputX !in 0 until outputWidth || outputY !in 0 until outputHeight) continue
            outputPixels[outputY * outputWidth + outputX] = -1
            inkPixels++
        }
    }
    check(inkPixels > 0) { "保存的原字形遮罩没有可用于还原的笔画像素" }
}

/**
 * 单字符本地矢量字形定义。
 * 坐标以字高为单位：y=0 是大写字顶，y=1 是基线；小写字母使用 x-height，
 * g/j/p/q/y 等下伸笔画允许超过 y=1。路径只保存几何，不读取系统字体。
 */
private data class LocalVectorGlyph(
    val widthEm: Float,
    val pathData: String,
)

private val LOCAL_VECTOR_GLYPHS: Map<Char, LocalVectorGlyph> = mapOf(
    // Uppercase Latin
    'A' to LocalVectorGlyph(0.72f, "M 0.08 1 L 0.50 0 L 0.92 1 M 0.25 0.62 L 0.75 0.62"),
    'B' to LocalVectorGlyph(0.68f, "M 0.12 1 L 0.12 0 L 0.52 0 C 0.94 0 0.94 0.48 0.52 0.50 L 0.12 0.50 M 0.52 0.50 C 0.98 0.50 0.98 1 0.52 1 L 0.12 1"),
    'C' to LocalVectorGlyph(0.76f, "M 0.90 0.16 C 0.72 -0.02 0.31 -0.04 0.13 0.24 C -0.04 0.55 0.08 0.94 0.48 1 C 0.66 1.03 0.82 0.95 0.91 0.84"),
    'D' to LocalVectorGlyph(0.76f, "M 0.12 1 L 0.12 0 L 0.47 0 C 0.96 0 0.98 1 0.47 1 L 0.12 1"),
    'E' to LocalVectorGlyph(0.66f, "M 0.86 0 L 0.12 0 L 0.12 1 L 0.88 1 M 0.12 0.50 L 0.72 0.50"),
    'F' to LocalVectorGlyph(0.66f, "M 0.12 1 L 0.12 0 L 0.88 0 M 0.12 0.50 L 0.72 0.50"),
    'G' to LocalVectorGlyph(0.78f, "M 0.88 0.17 C 0.70 -0.02 0.30 -0.03 0.13 0.25 C -0.04 0.58 0.10 0.96 0.49 1 C 0.68 1.02 0.84 0.94 0.91 0.82 L 0.91 0.57 L 0.56 0.57"),
    'H' to LocalVectorGlyph(0.76f, "M 0.12 0 L 0.12 1 M 0.88 0 L 0.88 1 M 0.12 0.50 L 0.88 0.50"),
    'I' to LocalVectorGlyph(0.30f, "M 0.50 0 L 0.50 1 M 0.20 0 L 0.80 0 M 0.20 1 L 0.80 1"),
    'J' to LocalVectorGlyph(0.66f, "M 0.84 0 L 0.84 0.72 C 0.84 1.12 0.16 1.14 0.12 0.78"),
    'K' to LocalVectorGlyph(0.74f, "M 0.12 0 L 0.12 1 M 0.88 0 L 0.16 0.55 L 0.91 1"),
    'L' to LocalVectorGlyph(0.64f, "M 0.14 0 L 0.14 1 L 0.88 1"),
    'M' to LocalVectorGlyph(0.90f, "M 0.08 1 L 0.08 0 L 0.50 0.58 L 0.92 0 L 0.92 1"),
    'N' to LocalVectorGlyph(0.78f, "M 0.12 1 L 0.12 0 L 0.88 1 L 0.88 0"),
    'O' to LocalVectorGlyph(0.78f, "M 0.50 0 C 0.18 0 0.08 0.22 0.08 0.50 C 0.08 0.79 0.22 1 0.50 1 C 0.79 1 0.92 0.79 0.92 0.50 C 0.92 0.22 0.79 0 0.50 0"),
    'P' to LocalVectorGlyph(0.70f, "M 0.12 1 L 0.12 0 L 0.53 0 C 0.96 0 0.96 0.52 0.53 0.52 L 0.12 0.52"),
    'Q' to LocalVectorGlyph(0.80f, "M 0.50 0 C 0.18 0 0.08 0.22 0.08 0.50 C 0.08 0.79 0.22 1 0.50 1 C 0.79 1 0.92 0.79 0.92 0.50 C 0.92 0.22 0.79 0 0.50 0 M 0.62 0.76 L 0.96 1.12"),
    'R' to LocalVectorGlyph(0.72f, "M 0.12 1 L 0.12 0 L 0.53 0 C 0.96 0 0.96 0.51 0.53 0.52 L 0.12 0.52 M 0.50 0.52 L 0.91 1"),
    'S' to LocalVectorGlyph(0.72f, "M 0.88 0.14 C 0.70 -0.04 0.22 -0.07 0.12 0.22 C 0.02 0.48 0.88 0.48 0.88 0.77 C 0.88 1.08 0.30 1.08 0.10 0.86"),
    'T' to LocalVectorGlyph(0.72f, "M 0.08 0 L 0.92 0 M 0.50 0 L 0.50 1"),
    'U' to LocalVectorGlyph(0.76f, "M 0.12 0 L 0.12 0.70 C 0.12 1.12 0.88 1.12 0.88 0.70 L 0.88 0"),
    'V' to LocalVectorGlyph(0.76f, "M 0.08 0 L 0.50 1 L 0.92 0"),
    'W' to LocalVectorGlyph(0.94f, "M 0.06 0 L 0.25 1 L 0.50 0.48 L 0.75 1 L 0.94 0"),
    'X' to LocalVectorGlyph(0.74f, "M 0.10 0 L 0.90 1 M 0.90 0 L 0.10 1"),
    'Y' to LocalVectorGlyph(0.76f, "M 0.08 0 L 0.50 0.50 L 0.92 0 M 0.50 0.50 L 0.50 1"),
    'Z' to LocalVectorGlyph(0.72f, "M 0.10 0 L 0.90 0 L 0.10 1 L 0.90 1"),

    // Lowercase Latin. x-height is approximately 0.68 em.
    'a' to LocalVectorGlyph(0.64f, "M 0.76 0.33 L 0.76 1 M 0.76 0.63 C 0.68 0.30 0.18 0.25 0.10 0.62 C 0.00 1.05 0.60 1.15 0.76 0.83"),
    'b' to LocalVectorGlyph(0.66f, "M 0.14 0 L 0.14 1 M 0.14 0.68 C 0.25 0.25 0.76 0.24 0.86 0.62 C 0.98 1.04 0.36 1.16 0.14 0.84"),
    'c' to LocalVectorGlyph(0.62f, "M 0.83 0.42 C 0.62 0.22 0.20 0.25 0.12 0.62 C 0.02 1.04 0.58 1.13 0.84 0.91"),
    'd' to LocalVectorGlyph(0.66f, "M 0.84 0 L 0.84 1 M 0.84 0.68 C 0.72 0.25 0.22 0.24 0.12 0.62 C 0.00 1.04 0.60 1.15 0.84 0.84"),
    'e' to LocalVectorGlyph(0.64f, "M 0.12 0.68 L 0.84 0.68 C 0.84 0.25 0.20 0.20 0.12 0.63 C 0.03 1.05 0.60 1.14 0.86 0.91"),
    'f' to LocalVectorGlyph(0.42f, "M 0.27 1 L 0.27 0.20 C 0.27 -0.06 0.58 -0.08 0.72 0.08 M 0.08 0.37 L 0.62 0.37"),
    'g' to LocalVectorGlyph(0.66f, "M 0.82 0.33 L 0.82 1.12 C 0.82 1.42 0.25 1.47 0.12 1.18 M 0.82 0.64 C 0.70 0.25 0.22 0.24 0.12 0.62 C 0.00 1.04 0.60 1.15 0.82 0.84"),
    'h' to LocalVectorGlyph(0.66f, "M 0.14 0 L 0.14 1 M 0.14 0.61 C 0.26 0.21 0.82 0.25 0.82 0.65 L 0.82 1"),
    'i' to LocalVectorGlyph(0.28f, "M 0.50 0.34 L 0.50 1 M 0.50 0.08 L 0.50 0.10"),
    'j' to LocalVectorGlyph(0.34f, "M 0.65 0.34 L 0.65 1.12 C 0.65 1.39 0.30 1.42 0.16 1.20 M 0.65 0.08 L 0.65 0.10"),
    'k' to LocalVectorGlyph(0.64f, "M 0.14 0 L 0.14 1 M 0.84 0.32 L 0.18 0.70 L 0.88 1"),
    'l' to LocalVectorGlyph(0.28f, "M 0.50 0 L 0.50 1"),
    'm' to LocalVectorGlyph(0.94f, "M 0.10 1 L 0.10 0.34 M 0.10 0.62 C 0.18 0.23 0.48 0.24 0.48 0.65 L 0.48 1 M 0.48 0.62 C 0.58 0.23 0.88 0.24 0.88 0.65 L 0.88 1"),
    'n' to LocalVectorGlyph(0.66f, "M 0.14 1 L 0.14 0.34 M 0.14 0.62 C 0.26 0.22 0.82 0.24 0.82 0.65 L 0.82 1"),
    'o' to LocalVectorGlyph(0.66f, "M 0.50 0.28 C 0.20 0.28 0.10 0.45 0.10 0.66 C 0.10 0.92 0.25 1.04 0.50 1.04 C 0.76 1.04 0.90 0.90 0.90 0.66 C 0.90 0.44 0.77 0.28 0.50 0.28"),
    'p' to LocalVectorGlyph(0.66f, "M 0.14 0.34 L 0.14 1.22 M 0.14 0.64 C 0.27 0.24 0.78 0.24 0.86 0.63 C 0.96 1.04 0.35 1.14 0.14 0.84"),
    'q' to LocalVectorGlyph(0.66f, "M 0.84 0.34 L 0.84 1.22 M 0.84 0.64 C 0.72 0.24 0.22 0.24 0.12 0.63 C 0.02 1.04 0.62 1.14 0.84 0.84"),
    'r' to LocalVectorGlyph(0.46f, "M 0.16 1 L 0.16 0.34 M 0.16 0.66 C 0.24 0.27 0.55 0.23 0.78 0.39"),
    's' to LocalVectorGlyph(0.60f, "M 0.80 0.40 C 0.62 0.20 0.16 0.26 0.14 0.52 C 0.12 0.72 0.82 0.64 0.82 0.88 C 0.82 1.13 0.30 1.14 0.12 0.94"),
    't' to LocalVectorGlyph(0.44f, "M 0.48 0.08 L 0.48 0.82 C 0.48 1.08 0.70 1.08 0.82 0.96 M 0.12 0.38 L 0.78 0.38"),
    'u' to LocalVectorGlyph(0.66f, "M 0.14 0.34 L 0.14 0.74 C 0.14 1.14 0.82 1.14 0.82 0.74 L 0.82 0.34 M 0.82 0.70 L 0.82 1"),
    'v' to LocalVectorGlyph(0.66f, "M 0.10 0.34 L 0.48 1 L 0.88 0.34"),
    'w' to LocalVectorGlyph(0.92f, "M 0.08 0.34 L 0.27 1 L 0.50 0.62 L 0.73 1 L 0.92 0.34"),
    'x' to LocalVectorGlyph(0.62f, "M 0.12 0.34 L 0.84 1 M 0.84 0.34 L 0.12 1"),
    'y' to LocalVectorGlyph(0.66f, "M 0.10 0.34 L 0.48 1.02 L 0.86 0.34 M 0.48 1.02 L 0.28 1.24"),
    'z' to LocalVectorGlyph(0.62f, "M 0.12 0.34 L 0.86 0.34 L 0.12 1 L 0.86 1"),

    // Digits
    '0' to LocalVectorGlyph(0.66f, "M 0.50 0.02 C 0.22 0.02 0.10 0.22 0.10 0.50 C 0.10 0.80 0.24 0.98 0.50 0.98 C 0.77 0.98 0.90 0.80 0.90 0.50 C 0.90 0.22 0.77 0.02 0.50 0.02"),
    '1' to LocalVectorGlyph(0.42f, "M 0.22 0.22 L 0.52 0.04 L 0.52 0.98 M 0.18 0.98 L 0.82 0.98"),
    '2' to LocalVectorGlyph(0.70f, "M 0.12 0.24 C 0.18 0.02 0.78 0.00 0.88 0.26 C 0.98 0.54 0.32 0.72 0.12 0.96 L 0.90 0.96"),
    '3' to LocalVectorGlyph(0.64f, "M 0.14 0.16 C 0.42 -0.02 0.82 0.04 0.86 0.28 C 0.90 0.46 0.67 0.50 0.50 0.50 C 0.74 0.50 0.92 0.62 0.88 0.80 C 0.84 1.04 0.35 1.08 0.12 0.86"),
    '4' to LocalVectorGlyph(0.68f, "M 0.70 1 L 0.70 0.04 L 0.08 0.66 L 0.92 0.66"),
    '5' to LocalVectorGlyph(0.64f, "M 0.86 0.04 L 0.18 0.04 L 0.14 0.46 C 0.36 0.34 0.80 0.37 0.88 0.62 C 0.98 0.94 0.39 1.10 0.10 0.86"),
    '6' to LocalVectorGlyph(0.66f, "M 0.80 0.08 C 0.46 -0.04 0.14 0.30 0.12 0.66 C 0.10 1.10 0.78 1.14 0.88 0.76 C 0.98 0.40 0.30 0.34 0.14 0.70"),
    '7' to LocalVectorGlyph(0.66f, "M 0.08 0.04 L 0.92 0.04 L 0.38 1"),
    '8' to LocalVectorGlyph(0.66f, "M 0.50 0.49 C 0.20 0.49 0.17 0.25 0.25 0.13 C 0.34 -0.02 0.68 -0.02 0.76 0.13 C 0.84 0.26 0.80 0.49 0.50 0.49 C 0.17 0.49 0.10 0.72 0.20 0.88 C 0.32 1.08 0.70 1.08 0.80 0.88 C 0.90 0.70 0.83 0.49 0.50 0.49"),
    '9' to LocalVectorGlyph(0.66f, "M 0.86 0.42 C 0.86 0.12 0.64 0.02 0.46 0.04 C 0.16 0.07 0.08 0.36 0.20 0.54 C 0.36 0.77 0.76 0.68 0.86 0.42 M 0.86 0.42 C 0.88 0.70 0.72 0.92 0.54 1"),

    // Common punctuation and symbols
    '.' to LocalVectorGlyph(0.24f, "M 0.50 0.94 L 0.50 0.96"),
    ',' to LocalVectorGlyph(0.28f, "M 0.58 0.92 L 0.42 1.14"),
    ':' to LocalVectorGlyph(0.26f, "M 0.50 0.38 L 0.50 0.40 M 0.50 0.92 L 0.50 0.94"),
    ';' to LocalVectorGlyph(0.28f, "M 0.55 0.38 L 0.55 0.40 M 0.58 0.92 L 0.42 1.14"),
    '!' to LocalVectorGlyph(0.28f, "M 0.50 0.02 L 0.50 0.70 M 0.50 0.94 L 0.50 0.96"),
    '?' to LocalVectorGlyph(0.62f, "M 0.12 0.22 C 0.22 -0.02 0.82 -0.03 0.88 0.28 C 0.92 0.50 0.50 0.57 0.50 0.76 M 0.50 0.94 L 0.50 0.96"),
    '-' to LocalVectorGlyph(0.48f, "M 0.16 0.58 L 0.84 0.58"),
    '_' to LocalVectorGlyph(0.66f, "M 0.08 1.13 L 0.92 1.13"),
    '+' to LocalVectorGlyph(0.66f, "M 0.50 0.20 L 0.50 0.92 M 0.12 0.56 L 0.88 0.56"),
    '=' to LocalVectorGlyph(0.66f, "M 0.12 0.43 L 0.88 0.43 M 0.12 0.72 L 0.88 0.72"),
    '/' to LocalVectorGlyph(0.64f, "M 0.12 1 L 0.88 0"),
    '\\' to LocalVectorGlyph(0.64f, "M 0.12 0 L 0.88 1"),
    '(' to LocalVectorGlyph(0.40f, "M 0.76 0 C 0.18 0.24 0.18 0.76 0.76 1"),
    ')' to LocalVectorGlyph(0.40f, "M 0.24 0 C 0.82 0.24 0.82 0.76 0.24 1"),
    '[' to LocalVectorGlyph(0.40f, "M 0.76 0 L 0.28 0 L 0.28 1 L 0.76 1"),
    ']' to LocalVectorGlyph(0.40f, "M 0.24 0 L 0.72 0 L 0.72 1 L 0.24 1"),
    '{' to LocalVectorGlyph(0.48f, "M 0.78 0 C 0.38 0 0.56 0.43 0.22 0.50 C 0.56 0.57 0.38 1 0.78 1"),
    '}' to LocalVectorGlyph(0.48f, "M 0.22 0 C 0.62 0 0.44 0.43 0.78 0.50 C 0.44 0.57 0.62 1 0.22 1"),
    '*' to LocalVectorGlyph(0.56f, "M 0.50 0.12 L 0.50 0.82 M 0.16 0.30 L 0.84 0.68 M 0.84 0.30 L 0.16 0.68"),
    '&' to LocalVectorGlyph(0.82f, "M 0.78 1 L 0.24 0.38 C -0.04 0.08 0.55 -0.10 0.68 0.18 C 0.80 0.42 0.12 0.68 0.12 0.86 C 0.12 1.18 0.68 1.13 0.92 0.78"),
    '%' to LocalVectorGlyph(0.90f, "M 0.14 0.12 C 0.02 0.12 0.02 0.42 0.18 0.42 C 0.34 0.42 0.34 0.12 0.14 0.12 M 0.82 0.60 C 0.64 0.60 0.64 0.92 0.82 0.92 C 1.00 0.92 1.00 0.60 0.82 0.60 M 0.12 1 L 0.90 0"),
    '$' to LocalVectorGlyph(0.66f, "M 0.86 0.18 C 0.65 -0.02 0.16 0.02 0.14 0.30 C 0.12 0.55 0.86 0.46 0.86 0.74 C 0.86 1.05 0.28 1.08 0.10 0.84 M 0.50 -0.12 L 0.50 1.12"),
    '#' to LocalVectorGlyph(0.82f, "M 0.34 0 L 0.18 1 M 0.72 0 L 0.56 1 M 0.08 0.38 L 0.90 0.38 M 0.04 0.70 L 0.86 0.70"),
    '@' to LocalVectorGlyph(0.92f, "M 0.78 0.72 C 0.78 0.98 0.36 1.04 0.18 0.80 C -0.02 0.54 0.14 0.12 0.50 0.08 C 0.88 0.04 0.98 0.36 0.88 0.78 C 0.82 1.02 0.58 0.96 0.58 0.72 L 0.58 0.38 C 0.58 0.20 0.34 0.20 0.28 0.42"),
    '^' to LocalVectorGlyph(0.62f, "M 0.10 0.42 L 0.50 0.06 L 0.90 0.42"),
    '|' to LocalVectorGlyph(0.24f, "M 0.50 -0.08 L 0.50 1.10"),
    '<' to LocalVectorGlyph(0.66f, "M 0.84 0.12 L 0.16 0.56 L 0.84 1"),
    '>' to LocalVectorGlyph(0.66f, "M 0.16 0.12 L 0.84 0.56 L 0.16 1"),
    '~' to LocalVectorGlyph(0.70f, "M 0.10 0.62 C 0.30 0.32 0.48 0.88 0.68 0.58 C 0.78 0.42 0.86 0.44 0.92 0.50"),
    0x27.toChar() to LocalVectorGlyph(0.22f, "M 0.50 0.02 L 0.44 0.25"),
    0x22.toChar() to LocalVectorGlyph(0.42f, "M 0.30 0.02 L 0.24 0.24 M 0.70 0.02 L 0.64 0.24"),
    0x20.toChar() to LocalVectorGlyph(0.34f, ""),
)

private fun createLocalVectorGlyphPath(
    glyph: LocalVectorGlyph,
    left: Float,
    top: Float,
    width: Float,
    height: Float,
): Path {
    val tokens = glyph.pathData.trim().split(Regex("\\s+"))
    val path = Path()
    var index = 0
    fun readX(): Float = left + width * tokens[index++].toFloat()
    fun readY(): Float = top + height * tokens[index++].toFloat()

    while (index < tokens.size) {
        when (tokens[index++]) {
            "M" -> path.moveTo(readX(), readY())
            "L" -> path.lineTo(readX(), readY())
            "Q" -> path.quadTo(readX(), readY(), readX(), readY())
            "C" -> path.cubicTo(
                readX(), readY(), readX(), readY(), readX(), readY()
            )
            "Z" -> path.close()
            else -> error("本地字形路径数据格式错误")
        }
    }
    return path
}

private data class LocalGlyphRenderMetrics(
    val targetInkWidthPx: Float,
    val targetInkHeightPx: Float,
    val strokeWidthPx: Float,
    val blurRadiusPx: Float,
    // 下列字段在实际绘制调用点采集，不从报告对象回填。
    val usedFontSizePx: Float,
    val usedHorizontalScale: Float,
    val usedSlotWidthPx: Float,
    val usedBaselineOffsetPx: Float,
    val pathBaselineAnchorPx: Float,
    val usedRotationDegrees: Float,
    val actualPaintStrokeWidthPx: Float,
    val actualBlurFilterRadiusPx: Float,
    val actualInkWidthPx: Float,
    val actualInkHeightPx: Float,
    val actualInkBottomProjectionPx: Float,
    val descenderExtentPx: Float,
    val calibrationIterations: Int,
    val calibrationConverged: Boolean,
    val renderMethod: String = "vector",
    val copiedReferenceText: String? = null,
    val referenceSelectionScore: Float = 0f,
    val candidateAttempts: Int = 1,
    val selectedCandidate: Int = 1,
    val candidateScore: Float = 0f,
    val selectedStrokeMultiplier: Float = 1f,
    val selectedBlurMultiplier: Float = 1f,
    val targetInkAnchorOffsetPx: Float = 0f,
    val targetInkBottomProjectionPx: Float = 0f,
    val nativePixelCopyMismatchPixels: Int? = null,
    val edgeCoverageAreaErrorRatio: Float = 0f,
    val edgeCoreAreaErrorRatio: Float = 0f,
    val edgePerimeterErrorRatio: Float = 0f,
    val edgeCompactnessErrorRatio: Float = 0f,
    val edgeMeanAlphaError: Float = 0f,
    val edgeQualityPassed: Boolean = true,
)

private data class ImageGlyphTargetGeometry(
    val widthPx: Float,
    val heightPx: Float,
    val scale: Float,
    val sameVisualLine: Boolean,
)

private data class GlyphMaskShapeMetrics(
    val corePixelCount: Long,
    val perimeterEdgeCount: Long,
    val horizontalPerimeterEdgeCount: Long,
    val verticalPerimeterEdgeCount: Long,
    val partialPixelCount: Long,
    val partialAlphaMean: Float,
    val coverageAlphaSum: Long,
)

private data class GlyphMaskFidelity(
    val coverageAreaErrorRatio: Float,
    val coreAreaErrorRatio: Float,
    val perimeterErrorRatio: Float,
    val compactnessErrorRatio: Float,
    val meanEdgeAlphaError: Float,
    val passed: Boolean,
)

private fun measureGlyphMaskShape(
    width: Int,
    height: Int,
    fillArgbRow: (row: Int, destination: IntArray) -> Unit,
): GlyphMaskShapeMetrics {
    require(width > 0 && height > 0) { "Glyph mask dimensions must be positive" }
    var previous = IntArray(width)
    var current = IntArray(width)
    var next = IntArray(width)
    val argbRow = IntArray(width)

    fun readAlphaRow(y: Int, destination: IntArray) {
        if (y !in 0 until height) {
            destination.fill(0)
            return
        }
        fillArgbRow(y, argbRow)
        for (x in 0 until width) {
            destination[x] = (argbRow[x] ushr 24) and 0xFF
        }
    }

    readAlphaRow(0, current)
    readAlphaRow(1, next)
    var corePixels = 0L
    var perimeterEdges = 0L
    var horizontalPerimeterEdges = 0L
    var verticalPerimeterEdges = 0L
    var partialPixels = 0L
    var partialAlphaSum = 0L
    var coverageSum = 0L

    for (y in 0 until height) {
        for (x in 0 until width) {
            val alpha = current[x]
            coverageSum += alpha
            if (alpha in 1..254) {
                partialPixels++
                partialAlphaSum += alpha
            }
            if (alpha < 128) continue
            corePixels++
            if (x == 0 || current[x - 1] < 128) {
                perimeterEdges++
                verticalPerimeterEdges++
            }
            if (x == width - 1 || current[x + 1] < 128) {
                perimeterEdges++
                verticalPerimeterEdges++
            }
            if (y == 0 || previous[x] < 128) {
                perimeterEdges++
                horizontalPerimeterEdges++
            }
            if (y == height - 1 || next[x] < 128) {
                perimeterEdges++
                horizontalPerimeterEdges++
            }
        }

        val recycledRow = previous
        previous = current
        current = next
        next = recycledRow
        readAlphaRow(y + 2, next)
    }

    return GlyphMaskShapeMetrics(
        corePixelCount = corePixels,
        perimeterEdgeCount = perimeterEdges,
        horizontalPerimeterEdgeCount = horizontalPerimeterEdges,
        verticalPerimeterEdgeCount = verticalPerimeterEdges,
        partialPixelCount = partialPixels,
        partialAlphaMean = if (partialPixels > 0L) {
            partialAlphaSum.toFloat() / partialPixels
        } else {
            0f
        },
        coverageAlphaSum = coverageSum,
    )
}

private fun compareGlyphMaskFidelity(
    source: GlyphMaskShapeMetrics,
    rendered: GlyphMaskShapeMetrics,
    scaleX: Float,
    scaleY: Float,
): GlyphMaskFidelity {
    val determinant = abs(scaleX * scaleY).coerceAtLeast(0.0001f)
    fun relativeError(actual: Double, expected: Double): Float {
        if (expected <= 0.0) return if (actual <= 0.0) 0f else 1f
        return (abs(actual - expected) / expected).toFloat()
    }

    val coverageAreaError = relativeError(
        rendered.coverageAlphaSum.toDouble(),
        source.coverageAlphaSum.toDouble() * determinant,
    )
    val coreAreaError = relativeError(
        rendered.corePixelCount.toDouble(),
        source.corePixelCount.toDouble() * determinant,
    )
    // 水平边段和垂直边段沿仿射矩阵两条基向量分别缩放，避免非等比缩放
    // 被误判成轮廓损伤。
    val expectedPerimeter =
        source.horizontalPerimeterEdgeCount.toDouble() * abs(scaleX) +
            source.verticalPerimeterEdgeCount.toDouble() * abs(scaleY)
    val perimeterError = relativeError(
        rendered.perimeterEdgeCount.toDouble(),
        expectedPerimeter,
    )
    val sourceCompactness = if (source.corePixelCount > 0L) {
        source.perimeterEdgeCount.toDouble() * source.perimeterEdgeCount /
            source.corePixelCount
    } else {
        0.0
    }
    val renderedCompactness = if (rendered.corePixelCount > 0L) {
        rendered.perimeterEdgeCount.toDouble() * rendered.perimeterEdgeCount /
            rendered.corePixelCount
    } else {
        0.0
    }
    val compactnessError = relativeError(renderedCompactness, sourceCompactness)
    val edgeMeanError = when {
        source.partialPixelCount > 0L && rendered.partialPixelCount > 0L ->
            abs(source.partialAlphaMean - rendered.partialAlphaMean)
        source.partialPixelCount > 0L -> 255f
        else -> 0f
    }

    // 复制后的覆盖面积、核心面积、轮廓复杂度和原有半透明边缘必须保持稳定。
    val passed = coverageAreaError <= 0.08f &&
        coreAreaError <= 0.12f &&
        perimeterError <= 0.18f &&
        compactnessError <= 0.18f &&
        edgeMeanError <= 24f

    return GlyphMaskFidelity(
        coverageAreaErrorRatio = coverageAreaError,
        coreAreaErrorRatio = coreAreaError,
        perimeterErrorRatio = perimeterError,
        compactnessErrorRatio = compactnessError,
        meanEdgeAlphaError = edgeMeanError,
        passed = passed,
    )
}

private data class ProjectedImageGlyph(
    val advanceAxis: Offset,
    val crossAxis: Offset,
    val minAdvance: Float,
    val maxAdvance: Float,
    val minCross: Float,
    val maxCross: Float,
    val advanceHalfExtent: Float,
    val crossHalfExtent: Float,
    val center: Offset,
    val baselineAnchor: Offset,
    val inkWidthPx: Float,
    val inkHeightPx: Float,
    val aboveBaselineHeightPx: Float,
    val belowBaselineExtentPx: Float,
)

private fun projectImageGlyph(reference: TextGlyphReference): ProjectedImageGlyph {
    val radians = Math.toRadians(reference.angleDegrees.toDouble())
    val advanceAxis = Offset(cos(radians).toFloat(), sin(radians).toFloat())
    val crossAxis = Offset(-advanceAxis.y, advanceAxis.x)
    val advanceHalfExtent = pixelHalfExtentOnAxis(advanceAxis)
    val crossHalfExtent = pixelHalfExtentOnAxis(crossAxis)
    val pixelCount = reference.cropWidthPx.toLong() * reference.cropHeightPx
    val validMask = pixelCount in 1..Int.MAX_VALUE.toLong() &&
        reference.inkMask.size.toLong() == pixelCount &&
        reference.edgeCoverage.size.toLong() == pixelCount &&
        reference.sourceAlphaCoverage.size.toLong() == pixelCount

    var minimumAdvance = Float.POSITIVE_INFINITY
    var maximumAdvance = Float.NEGATIVE_INFINITY
    var minimumCross = Float.POSITIVE_INFINITY
    var maximumCross = Float.NEGATIVE_INFINITY

    if (validMask) {
        for (index in 0 until pixelCount.toInt()) {
            val solid = (reference.inkMask[index].toInt() and 0xFF) >= 128
            val edge = (reference.edgeCoverage[index].toInt() and 0xFF) >= 128
            if (!solid && !edge) continue

            val x = reference.cropOffset.x + index % reference.cropWidthPx + 0.5f
            val y = reference.cropOffset.y + index / reference.cropWidthPx + 0.5f
            val advance = x * advanceAxis.x + y * advanceAxis.y
            val cross = x * crossAxis.x + y * crossAxis.y
            minimumAdvance = min(minimumAdvance, advance)
            maximumAdvance = max(maximumAdvance, advance)
            minimumCross = min(minimumCross, cross)
            maximumCross = max(maximumCross, cross)
        }
    }

    if (!minimumAdvance.isFinite() || !maximumAdvance.isFinite() ||
        !minimumCross.isFinite() || !maximumCross.isFinite()
    ) {
        // 档案遮罩损坏时只用保存的墨迹矩形作有限回退；不会借用 OCR 框。
        val bounds = reference.inkBounds
        val corners = arrayOf(
            Offset(reference.cropOffset.x + bounds.left, reference.cropOffset.y + bounds.top),
            Offset(reference.cropOffset.x + bounds.right, reference.cropOffset.y + bounds.top),
            Offset(reference.cropOffset.x + bounds.right, reference.cropOffset.y + bounds.bottom),
            Offset(reference.cropOffset.x + bounds.left, reference.cropOffset.y + bounds.bottom),
        )
        minimumAdvance = corners.minOf { it.x * advanceAxis.x + it.y * advanceAxis.y }
        maximumAdvance = corners.maxOf { it.x * advanceAxis.x + it.y * advanceAxis.y }
        minimumCross = corners.minOf { it.x * crossAxis.x + it.y * crossAxis.y }
        maximumCross = corners.maxOf { it.x * crossAxis.x + it.y * crossAxis.y }
    }

    val advanceExtent = (maximumAdvance - minimumAdvance + 2f * advanceHalfExtent)
        .coerceAtLeast(1f)
    val crossExtent = (maximumCross - minimumCross + 2f * crossHalfExtent)
        .coerceAtLeast(1f)
    val centerAdvance = (minimumAdvance + maximumAdvance) * 0.5f

    // 下伸量只由真正的下伸字母保留；数字、普通字母及符号统一落到共同基线。
    val descenderOffset = if (
        !reference.isVertical &&
        isTypographicDescender(reference.text) &&
        reference.bottomOffsetFromBaselinePx.isFinite()
    ) {
        reference.bottomOffsetFromBaselinePx.coerceAtLeast(0f)
    } else {
        0f
    }
    val baselineCross = maximumCross + crossHalfExtent - descenderOffset
    val topCross = minimumCross - crossHalfExtent
    val aboveBaseline = (baselineCross - topCross).coerceAtLeast(1f)
    val belowBaseline = (descenderOffset).coerceAtLeast(0f)

    fun pointAt(advance: Float, cross: Float) = Offset(
        advanceAxis.x * advance + crossAxis.x * cross,
        advanceAxis.y * advance + crossAxis.y * cross,
    )

    return ProjectedImageGlyph(
        advanceAxis = advanceAxis,
        crossAxis = crossAxis,
        minAdvance = minimumAdvance - advanceHalfExtent,
        maxAdvance = maximumAdvance + advanceHalfExtent,
        minCross = topCross,
        maxCross = maximumCross + crossHalfExtent,
        advanceHalfExtent = advanceHalfExtent,
        crossHalfExtent = crossHalfExtent,
        center = pointAt(centerAdvance, (minimumCross + maximumCross) * 0.5f),
        baselineAnchor = if (reference.isVertical) {
            pointAt(centerAdvance, (minimumCross + maximumCross) * 0.5f)
        } else {
            pointAt(centerAdvance, baselineCross)
        },
        inkWidthPx = if (reference.isVertical) crossExtent else advanceExtent,
        inkHeightPx = if (reference.isVertical) advanceExtent else aboveBaseline,
        aboveBaselineHeightPx = if (reference.isVertical) advanceExtent else aboveBaseline,
        belowBaselineExtentPx = belowBaseline,
    )
}

private fun imageGlyphBaselineProjection(
    snapshot: TextCharacterSnapshot,
    reference: TextGlyphReference,
): Float {
    val projected = projectImageGlyph(reference)
    return projected.baselineAnchor.x * snapshot.sourceCrossAxis.x +
        projected.baselineAnchor.y * snapshot.sourceCrossAxis.y
}

private fun imageGlyphReferenceScore(
    snapshot: TextCharacterSnapshot,
    reference: TextGlyphReference,
): Float {
    val context = snapshot.sourceReferenceContext
    val targetHeight = (context?.inkHeightPx ?: snapshot.fontSize).coerceAtLeast(1f)
    val targetStroke = (context?.strokeWidthPx ?: snapshot.referenceStrokeWidthPx).coerceAtLeast(0.5f)
    val projected = projectImageGlyph(reference)
    val sourceCapHeight = projected.aboveBaselineHeightPx.coerceAtLeast(1f)
    val heightError = abs(sourceCapHeight - targetHeight) / targetHeight
    val crossDistanceForWidth = abs(
        imageGlyphBaselineProjection(snapshot, reference) -
            snapshot.sourceLineBaselineProjectionPx
    )
    val sameVisualLineForWidth = crossDistanceForWidth <= max(3f, targetHeight * 0.18f)
    // 同一视觉行/列直接复用原始像素，不能只保留宽度却单独拉伸高度。
    // 跨行/列才按目标字号做等比例缩放。
    val scaleToRow = if (sameVisualLineForWidth) 1f else targetHeight / sourceCapHeight
    val resamplingPenalty = abs(scaleToRow - 1f) * 1.4f +
        max(0f, scaleToRow - 1f) * 0.8f
    // OCR 样本的边缘质量也参与选样，因为最终直接复用的是该样本的真实边缘覆盖率。
    val targetEdgeSoftness = context?.edgeSoftness ?: reference.edgeSoftness
    val edgeSoftnessPenalty = abs(reference.edgeSoftness - targetEdgeSoftness) * 0.35f
    val targetMeanEdgeCoverage = context?.meanEdgeCoverage ?: reference.meanEdgeCoverage
    val edgeCoveragePenalty =
        abs(reference.meanEdgeCoverage - targetMeanEdgeCoverage) / 255f * 0.35f
    val naturalWidthScale = if (sameVisualLineForWidth) 1f else scaleToRow
    val maximumTargetWidth = maximumImageGlyphInkWidth(snapshot)
    val naturalTargetWidth = projected.inkWidthPx * naturalWidthScale
    val widthOverflowPenalty = if (maximumTargetWidth.isFinite()) {
        (max(0f, naturalTargetWidth - maximumTargetWidth) /
            maximumTargetWidth.coerceAtLeast(1f)) * 1.5f
    } else {
        0f
    }
    val strokeError = abs(reference.strokeWidthPx * scaleToRow - targetStroke) / targetStroke
    val boldPenalty = if (context != null && reference.isBold != context.isBold) 0.20f else 0f

    // 同图取样时先选同一视觉行/列的真实字形，优先保留当前文字的透视、字号和基线。
    // 只把位置作为次级评分：若同一行没有合适样本，仍允许从整张图片其它位置取样。
    val sampleCenter = projected.center
    val deltaX = sampleCenter.x - snapshot.sourceCenter.x
    val deltaY = sampleCenter.y - snapshot.sourceCenter.y
    val sampleBaselineProjection = projected.baselineAnchor.x * snapshot.sourceCrossAxis.x +
        projected.baselineAnchor.y * snapshot.sourceCrossAxis.y
    val crossDistance = abs(sampleBaselineProjection - snapshot.sourceLineBaselineProjectionPx)
    val advanceDistance = abs(
        deltaX * snapshot.sourceAdvanceAxis.x + deltaY * snapshot.sourceAdvanceAxis.y
    )
    val lineDistancePenalty =
        (crossDistance / targetHeight).coerceIn(0f, 4f) * 0.9f
    val nearbyGlyphPenalty =
        (advanceDistance / targetHeight).coerceIn(0f, 8f) * 0.035f

    return heightError * 0.8f + resamplingPenalty +
        strokeError * 2f +
        edgeSoftnessPenalty + edgeCoveragePenalty +
        widthOverflowPenalty + boldPenalty + lineDistancePenalty + nearbyGlyphPenalty +
        (1f - reference.confidence.coerceIn(0f, 1f)) * 0.05f
}

private fun maximumImageGlyphInkWidth(snapshot: TextCharacterSnapshot): Float {
    if (snapshot.isVertical) return Float.POSITIVE_INFINITY
    val observedGaps = listOf(
        snapshot.sourcePreviousNeighborGapPx,
        snapshot.sourceNextNeighborGapPx,
    ).filter { it.isFinite() && it > 1f }
    val nearestObservedGap = observedGaps.minOrNull()
    val slotAdvance = snapshot.slotWidth.takeIf { it.isFinite() && it > 1f }
    val availableAdvance = when {
        nearestObservedGap != null && slotAdvance != null ->
            min(nearestObservedGap, slotAdvance)
        nearestObservedGap != null -> nearestObservedGap
        slotAdvance != null -> slotAdvance
        else -> return Float.POSITIVE_INFINITY
    }
    // 给两侧抗锯齿边缘预留空间，核心墨迹至少比最近字距窄 2px。
    return (availableAdvance - 2f).coerceAtLeast(1f)
}

private fun imageGlyphVisibleBounds(reference: TextGlyphReference): Rect {
    val pixelCount = reference.cropWidthPx.toLong() * reference.cropHeightPx
    if (pixelCount <= 0L ||
        pixelCount > Int.MAX_VALUE.toLong() ||
        reference.inkMask.size.toLong() != pixelCount ||
        reference.edgeCoverage.size.toLong() != pixelCount
    ) return reference.inkBounds

    var minX = reference.cropWidthPx
    var minY = reference.cropHeightPx
    var maxX = -1
    var maxY = -1
    for (index in 0 until pixelCount.toInt()) {
        val solid = (reference.inkMask[index].toInt() and 0xFF) >= 128
        val visibleEdge = (reference.edgeCoverage[index].toInt() and 0xFF) >= 128
        if (!solid && !visibleEdge) continue
        val x = index % reference.cropWidthPx
        val y = index / reference.cropWidthPx
        minX = min(minX, x)
        minY = min(minY, y)
        maxX = max(maxX, x)
        maxY = max(maxY, y)
    }
    return if (maxX >= minX && maxY >= minY) {
        Rect(minX.toFloat(), minY.toFloat(), (maxX + 1).toFloat(), (maxY + 1).toFloat())
    } else {
        reference.inkBounds
    }
}

private fun normalizedGlyphShapeSignature(
    reference: TextGlyphReference,
): FloatArray? {
    val expectedPixels = reference.cropWidthPx.toLong() * reference.cropHeightPx
    if (expectedPixels <= 0L ||
        expectedPixels > Int.MAX_VALUE ||
        reference.inkMask.size.toLong() != expectedPixels
    ) return null

    val projection = projectImageGlyph(reference)
    val gridWidth = 16
    val gridHeight = 24
    val inkCounts = IntArray(gridWidth * gridHeight)
    val pixelCounts = IntArray(gridWidth * gridHeight)
    val advanceExtent = (projection.maxAdvance - projection.minAdvance).coerceAtLeast(1f)
    val crossExtent = (projection.maxCross - projection.minCross).coerceAtLeast(1f)

    for (y in 0 until reference.cropHeightPx) {
        for (x in 0 until reference.cropWidthPx) {
            val index = y * reference.cropWidthPx + x
            val globalX = reference.cropOffset.x + x + 0.5f
            val globalY = reference.cropOffset.y + y + 0.5f
            val advance = globalX * projection.advanceAxis.x +
                globalY * projection.advanceAxis.y
            val cross = globalX * projection.crossAxis.x +
                globalY * projection.crossAxis.y
            if (advance < projection.minAdvance || advance >= projection.maxAdvance ||
                cross < projection.minCross || cross >= projection.maxCross
            ) continue

            val advanceFraction = ((advance - projection.minAdvance) / advanceExtent)
                .coerceIn(0f, 0.999999f)
            val crossFraction = ((cross - projection.minCross) / crossExtent)
                .coerceIn(0f, 0.999999f)
            val gridX = if (reference.isVertical) {
                (crossFraction * gridWidth).toInt()
            } else {
                (advanceFraction * gridWidth).toInt()
            }
            val gridY = if (reference.isVertical) {
                (advanceFraction * gridHeight).toInt()
            } else {
                (crossFraction * gridHeight).toInt()
            }
            val bin = gridY * gridWidth + gridX
            pixelCounts[bin]++
            if ((reference.inkMask[index].toInt() and 0xFF) >= 128) {
                inkCounts[bin]++
            }
        }
    }

    return FloatArray(inkCounts.size) { index ->
        if (pixelCounts[index] > 0) {
            inkCounts[index].toFloat() / pixelCounts[index]
        } else {
            0f
        }
    }
}

private fun glyphShapeDistance(first: FloatArray, second: FloatArray): Float {
    if (first.size != second.size || first.isEmpty()) return 1f
    var total = 0f
    for (index in first.indices) total += abs(first[index] - second[index])
    return total / first.size
}

private fun glyphShapeConsensusScores(
    candidates: List<TextGlyphReference>,
): List<Pair<TextGlyphReference, Float>> {
    if (candidates.size <= 1) return candidates.map { it to 0f }
    val signatures = candidates.mapNotNull { candidate ->
        normalizedGlyphShapeSignature(candidate)?.let { candidate to it }
    }
    if (signatures.size <= 1) return candidates.map { it to 0f }
    return signatures.map { (candidate, signature) ->
        val peerSignatures = signatures.filter { it.first !== candidate }
        val score = peerSignatures.map { glyphShapeDistance(signature, it.second) }
            .average()
            .toFloat()
        candidate to score
    }
}

private fun imageGlyphSizeSimilarityScore(
    snapshot: TextCharacterSnapshot,
    reference: TextGlyphReference,
): Float {
    val context = snapshot.sourceReferenceContext
    val targetInkWidth = (context?.inkWidthPx ?: snapshot.sourceInkWidthPx).coerceAtLeast(1f)
    val targetInkHeight = (context?.inkHeightPx ?: snapshot.sourceInkHeightPx).coerceAtLeast(1f)
    val targetCellWidth = (context?.cellWidthPx ?: snapshot.slotWidth).coerceAtLeast(1f)
    val targetCellHeight = (context?.cellHeightPx ?: snapshot.fontSize).coerceAtLeast(1f)
    val projected = projectImageGlyph(reference)

    fun relativeDifference(first: Float, second: Float): Float =
        abs(first - second) / max(max(first, second), 1f)

    // 比较方向投影后的真实墨迹宽度与基线以上主体高度，不用旋转包围框夸大字高。
    val inkWidthError = relativeDifference(projected.inkWidthPx, targetInkWidth)
    val inkHeightError = relativeDifference(projected.aboveBaselineHeightPx, targetInkHeight)
    val cellWidthError = relativeDifference(reference.cellWidthPx, targetCellWidth)
    val cellHeightError = relativeDifference(reference.cellHeightPx, targetCellHeight)
    return inkHeightError * 0.35f +
        inkWidthError * 0.25f +
        cellHeightError * 0.25f +
        cellWidthError * 0.15f
}

private fun matchingImageGlyphReference(
    snapshot: TextCharacterSnapshot,
    replacement: String,
): TextGlyphReference? {
    if (replacement.isEmpty()) return null
    val candidates = snapshot.sourceImageGlyphReferences
        .filter { it.text == replacement && it.isVertical == snapshot.isVertical }
    if (candidates.isEmpty()) return null

    // 所有字符共用同一条宽度合理性检查，避免 OCR 把多个相邻字符误框成一个字形样本。
    // 宽度以目标字符格为基准；若所有样本都超出阈值，则保留全部候选继续评分，不因此退回矢量绘制。
    val maximumGlyphInkWidth = max(
        snapshot.slotWidth * 1.30f,
        (snapshot.sourceReferenceContext?.inkHeightPx ?: snapshot.fontSize) * 0.98f,
    )
    val widthPlausibleCandidates = candidates.filter {
        projectImageGlyph(it).inkWidthPx <= maximumGlyphInkWidth
    }.ifEmpty {
        candidates
    }

    // 第一优先级：只要存在同行/同列样本，就先排除跨行样本；同行真实像素不应被远处小字替代后放大。
    // 只有当前视觉行确实没有目标字符时，才允许从其它行寻找样本并按目标尺寸缩放。
    val sameVisualLineCandidates = widthPlausibleCandidates.filter {
        imageGlyphTargetGeometry(snapshot, it).sameVisualLine
    }
    val preferredCandidates = sameVisualLineCandidates.ifEmpty {
        widthPlausibleCandidates
    }

    // 第二优先级：先在同行候选中对完整轮廓投票，避免尺寸恰好接近的异形样本抢先胜出。
    val shapeScores = glyphShapeConsensusScores(preferredCandidates)
    val minimumShapeScore = shapeScores.minOfOrNull { it.second } ?: 0f
    val consensusCandidates = shapeScores
        .filter { it.second <= minimumShapeScore + 0.015f }
        .map { it.first }
        .ifEmpty { preferredCandidates }

    // 第三优先级：只在多数轮廓样本中比较尺寸，优先使用无需缩放或缩放最少的真实像素。
    val sizeScores = consensusCandidates.map { candidate ->
        candidate to imageGlyphSizeSimilarityScore(snapshot, candidate)
    }
    val minimumSizeScore = sizeScores.minOfOrNull { it.second } ?: 0f
    val sizeMatchedCandidates = sizeScores
        .filter { it.second <= minimumSizeScore + 0.08f }
        .map { it.first }
        .ifEmpty { consensusCandidates }

    // 尺寸评分相同才再比较同行、笔画和基线。
    return sizeMatchedCandidates.minWithOrNull(
        compareBy<TextGlyphReference> { imageGlyphSizeSimilarityScore(snapshot, it) }
            .thenBy { if (imageGlyphTargetGeometry(snapshot, it).sameVisualLine) 0 else 1 }
            .thenBy { imageGlyphReferenceScore(snapshot, it) }
    )
}

private fun imageGlyphTargetGeometry(
    snapshot: TextCharacterSnapshot,
    reference: TextGlyphReference,
): ImageGlyphTargetGeometry {
    val context = snapshot.sourceReferenceContext
    val savedTop = context?.topEdgeProjectionPx?.takeIf { it.isFinite() }
    val preferredHeight = if (!snapshot.isVertical && savedTop != null) {
        abs(snapshot.sourceLineBaselineProjectionPx - savedTop)
    } else {
        (context?.inkHeightPx ?: snapshot.fontSize)
    }.coerceAtLeast(1f)

    // 真实样本先投影到自身文字轴，再映射到目标文字轴；AABB 不再参与字号计算。
    val source = projectImageGlyph(reference)
    val sampleBaselineInTargetAxis = imageGlyphBaselineProjection(snapshot, reference)
    val targetBaseline = snapshot.sourceLineBaselineProjectionPx
    val crossDistance = if (snapshot.isVertical) {
        abs(
            source.center.x * snapshot.sourceCrossAxis.x +
                source.center.y * snapshot.sourceCrossAxis.y -
                snapshot.sourceCenter.x * snapshot.sourceCrossAxis.x -
                snapshot.sourceCenter.y * snapshot.sourceCrossAxis.y
        )
    } else {
        abs(sampleBaselineInTargetAxis - targetBaseline)
    }
    val sameVisualLine = crossDistance <= max(3f, preferredHeight * 0.18f)

    // 同一视觉行/列的原始字形尺寸是最终基准：宽度和高度都不得被分别拉伸。
    // 只有跨行/列取样时才使用一个统一比例缩放，避免中文等全角字形被意外放大。
    val heightScale = if (sameVisualLine) {
        1f
    } else {
        (preferredHeight / source.aboveBaselineHeightPx).coerceAtLeast(0.01f)
    }
    val scaledDescender = if (isTypographicDescender(reference.text)) {
        source.belowBaselineExtentPx * heightScale
    } else {
        0f
    }

    // 同行保留原始像素宽度；跨行使用与高度相同的比例，避免单独横向挤压字形。
    val naturalWidthScale = if (sameVisualLine) 1f else heightScale
    val naturalWidth = source.inkWidthPx * naturalWidthScale
    return ImageGlyphTargetGeometry(
        widthPx = naturalWidth.coerceAtLeast(1f),
        heightPx = (
            if (sameVisualLine) {
                source.aboveBaselineHeightPx + source.belowBaselineExtentPx
            } else {
                preferredHeight + scaledDescender
            }
        ).coerceAtLeast(1f),
        scale = heightScale,
        sameVisualLine = sameVisualLine,
    )
}

private fun expectedReplacementGlyphWidthFromArchive(
    snapshot: TextCharacterSnapshot,
    replacement: String,
): Float? {
    if (replacement.isBlank()) return 0f
    val reference = matchingImageGlyphReference(snapshot, replacement)
    if (reference != null) {
        return imageGlyphTargetGeometry(snapshot, reference).widthPx
    }
    // 全图没有同字符样本时，矢量回退宽度由整行字号比例推导，并受真实字格宽度限制。
    val targetHeight = expectedReplacementGlyphHeightFromArchive(snapshot, replacement)
        ?: snapshot.fontSize.coerceAtLeast(1f)
    val inferredWidth = (targetHeight * snapshot.horizontalScale.coerceIn(0.20f, 1.60f))
        .coerceAtLeast(1f)
    val maximumWidth = maximumImageGlyphInkWidth(snapshot)
    return if (maximumWidth.isFinite()) min(inferredWidth, maximumWidth) else inferredWidth
}

private fun expectedReplacementGlyphHeightFromArchive(
    snapshot: TextCharacterSnapshot,
    replacement: String,
): Float? {
    if (replacement.isBlank()) return 0f
    val reference = matchingImageGlyphReference(snapshot, replacement)
    if (reference != null) return imageGlyphTargetGeometry(snapshot, reference).heightPx
    val context = snapshot.sourceReferenceContext
    val top = context?.topEdgeProjectionPx?.takeIf { it.isFinite() }
    return if (!snapshot.isVertical && top != null) {
        abs(snapshot.sourceLineBaselineProjectionPx - top).coerceAtLeast(1f)
    } else {
        (context?.inkHeightPx ?: snapshot.fontSize).coerceAtLeast(1f)
    }
}

private data class LocalGlyphMaskMeasurement(
    val inkWidthPx: Float,
    val inkHeightPx: Float,
    val minCrossProjectionPx: Float,
    val maxCrossProjectionPx: Float,
)

private fun measureLocalGlyphMask(
    bitmap: Bitmap,
    centerX: Float,
    centerY: Float,
    snapshot: TextCharacterSnapshot,
): LocalGlyphMaskMeasurement? {
    val scanRadius = max(
        snapshot.fontSize * 3f,
        max(snapshot.slotWidth * 3f, snapshot.referenceStrokeWidthPx * 4f),
    ).roundToInt() + 8
    val left = (centerX - scanRadius).toInt().coerceIn(0, bitmap.width - 1)
    val top = (centerY - scanRadius).toInt().coerceIn(0, bitmap.height - 1)
    val right = (centerX + scanRadius).roundToInt().coerceIn(left + 1, bitmap.width)
    val bottom = (centerY + scanRadius).roundToInt().coerceIn(top + 1, bitmap.height)
    val scanWidth = right - left
    val scanHeight = bottom - top
    val pixels = IntArray(scanWidth * scanHeight)
    bitmap.getPixels(pixels, 0, scanWidth, left, top, scanWidth, scanHeight)
    val maximumAlpha = pixels.maxOfOrNull { (it ushr 24) and 0xFF } ?: 0
    if (maximumAlpha == 0) return null

    var minAdvance = Float.POSITIVE_INFINITY
    var maxAdvance = Float.NEGATIVE_INFINITY
    var minCross = Float.POSITIVE_INFINITY
    var maxCross = Float.NEGATIVE_INFINITY
    for (index in pixels.indices) {
        // 直接使用真实输出 alpha；不能把很淡的抗锯齿像素归一化放大成实心笔画。
        val alpha = (pixels[index] ushr 24) and 0xFF
        if (alpha < 128) continue
        val x = left + index % scanWidth + 0.5f
        val y = top + index / scanWidth + 0.5f
        val advance = x * snapshot.sourceAdvanceAxis.x +
            y * snapshot.sourceAdvanceAxis.y
        val cross = x * snapshot.sourceCrossAxis.x +
            y * snapshot.sourceCrossAxis.y
        minAdvance = min(minAdvance, advance)
        maxAdvance = max(maxAdvance, advance)
        minCross = min(minCross, cross)
        maxCross = max(maxCross, cross)
    }
    if (!minAdvance.isFinite() || !maxAdvance.isFinite() ||
        !minCross.isFinite() || !maxCross.isFinite()
    ) return null
    // 投影边界必须从像素中心换算成像素外沿；不能拿像素中心去比较行边界。
    val advanceHalfExtent = pixelHalfExtentOnAxis(snapshot.sourceAdvanceAxis)
    val crossHalfExtent = pixelHalfExtentOnAxis(snapshot.sourceCrossAxis)
    val advanceExtent = (maxAdvance - minAdvance + 2f * advanceHalfExtent).coerceAtLeast(0f)
    val crossExtent = (maxCross - minCross + 2f * crossHalfExtent).coerceAtLeast(0f)
    return LocalGlyphMaskMeasurement(
        inkWidthPx = if (snapshot.isVertical) crossExtent else advanceExtent,
        inkHeightPx = if (snapshot.isVertical) advanceExtent else crossExtent,
        minCrossProjectionPx = minCross - crossHalfExtent,
        maxCrossProjectionPx = maxCross + crossHalfExtent,
    )
}

private fun normalizeMaskAlpha(maskPixels: IntArray) {
    val maximumAlpha = maskPixels.maxOfOrNull { (it ushr 24) and 0xFF } ?: 0
    if (maximumAlpha <= 0 || maximumAlpha >= 255) return
    val scale = 255f / maximumAlpha
    for (index in maskPixels.indices) {
        val alpha = (maskPixels[index] ushr 24) and 0xFF
        if (alpha == 0) continue
        val normalized = (alpha * scale).roundToInt().coerceIn(1, 255)
        maskPixels[index] = (normalized shl 24) or (maskPixels[index] and 0x00FFFFFF)
    }
}

/**
 * 绘制单个本地矢量字符，不调用 Typeface、系统字体或 drawText。
 * 字高、字格宽度、笔画宽度、基线和旋转均读取清理前封存的字符档案。
 */
/** 直接复制整张图片 OCR 中同目标字符的真实像素，保留笔画结构和抗锯齿覆盖。 */
private fun drawImageGlyphReferenceMask(
    canvas: AndroidCanvas,
    maskBitmap: Bitmap,
    snapshot: TextCharacterSnapshot,
    replacement: String,
    centerX: Float,
    centerY: Float,
): LocalGlyphRenderMetrics? {
    val reference = matchingImageGlyphReference(snapshot, replacement) ?: return null
    val geometry = imageGlyphTargetGeometry(snapshot, reference)
    val source = projectImageGlyph(reference)
    val pixelCount = reference.cropWidthPx.toLong() * reference.cropHeightPx
    require(pixelCount in 1..Int.MAX_VALUE.toLong() &&
        reference.inkMask.size.toLong() == pixelCount &&
        reference.edgeCoverage.size.toLong() == pixelCount &&
        reference.sourceAlphaCoverage.size.toLong() == pixelCount &&
        snapshot.sourceInkMask.size.toLong() ==
            snapshot.cropWidthPx.toLong() * snapshot.cropHeightPx
    ) { "全图真实字形样本或目标原字形的遮罩尺寸不匹配" }

    // 只复制真实墨迹核心和原始抗锯齿覆盖率；源样本没有的颜色/边缘不在这里合成。
    val sourcePixels = IntArray(pixelCount.toInt())
    for (index in sourcePixels.indices) {
        val core = (reference.inkMask[index].toInt() and 0xFF) >= 128
        val edge = reference.edgeCoverage[index].toInt() and 0xFF
        val sourceAlpha = reference.sourceAlphaCoverage[index].toInt() and 0xFF
        val coverage = if (core) 255 else edge
        val effectiveAlpha = (coverage * sourceAlpha + 127) / 255
        sourcePixels[index] = (effectiveAlpha shl 24) or 0x00FFFFFF
    }

    val sourceMask = Bitmap.createBitmap(
        reference.cropWidthPx,
        reference.cropHeightPx,
        Bitmap.Config.ARGB_8888,
    )
    try {
        sourceMask.setPixels(
            sourcePixels,
            0,
            reference.cropWidthPx,
            0,
            0,
            reference.cropWidthPx,
            reference.cropHeightPx,
        )

        val targetAdvance = snapshot.sourceAdvanceAxis
        val targetCross = snapshot.sourceCrossAxis
        val sourceAdvance = source.advanceAxis
        val sourceCross = source.crossAxis
        val sourceCenterAdvance = source.center.x * sourceAdvance.x +
            source.center.y * sourceAdvance.y
        val sourceAnchorCross = if (snapshot.isVertical) {
            source.center.x * sourceCross.x + source.center.y * sourceCross.y
        } else {
            source.baselineAnchor.x * sourceCross.x +
                source.baselineAnchor.y * sourceCross.y
        }

        val targetCenterAdvance = centerX * targetAdvance.x + centerY * targetAdvance.y
        val patchCenterCross = centerX * targetCross.x + centerY * targetCross.y
        val originalCenterCross = snapshot.sourceCenter.x * targetCross.x +
            snapshot.sourceCenter.y * targetCross.y

        // 横排文字以共同基线作锚点；竖排文字以字符格中心作锚点。
        val targetBaselineCross = if (snapshot.isVertical) {
            patchCenterCross
        } else {
            patchCenterCross +
                snapshot.sourceLineBaselineProjectionPx - originalCenterCross
        }
        val descender = if (snapshot.isVertical) {
            0f
        } else {
            source.belowBaselineExtentPx * geometry.scale
        }
        val targetTopCross = if (snapshot.isVertical) {
            patchCenterCross - geometry.widthPx * 0.5f
        } else {
            val savedTop = snapshot.sourceReferenceContext
                ?.topEdgeProjectionPx
                ?.takeIf { it.isFinite() }
                ?: (snapshot.sourceLineBaselineProjectionPx -
                    (snapshot.sourceReferenceContext?.inkHeightPx ?: snapshot.fontSize))
            patchCenterCross + savedTop - originalCenterCross
        }
        val targetBottomCross = if (snapshot.isVertical) {
            patchCenterCross + geometry.widthPx * 0.5f
        } else {
            targetBaselineCross + descender
        }

        // 把源字形的前进轴和横截轴分别映射到目标文字行的两条轴。
        // 这样跨行取样时会对齐目标行倾斜角，而不会把斜字拉回水平。
        val scaleAdvance = if (snapshot.isVertical) {
            geometry.scale
        } else {
            geometry.widthPx / source.inkWidthPx.coerceAtLeast(1f)
        }
        val scaleCross = if (snapshot.isVertical) {
            geometry.widthPx / source.inkWidthPx.coerceAtLeast(1f)
        } else {
            geometry.scale
        }
        var activeScaleAdvance = scaleAdvance.coerceAtLeast(0.01f)
        var activeScaleCross = scaleCross.coerceAtLeast(0.01f)
        var activeAnchorCross = if (snapshot.isVertical) {
            patchCenterCross
        } else {
            targetBaselineCross
        }

        val originX = reference.cropOffset.x.toFloat()
        val originY = reference.cropOffset.y.toFloat()
        val originAdvance = originX * sourceAdvance.x + originY * sourceAdvance.y
        val originCross = originX * sourceCross.x + originY * sourceCross.y

        fun createMappingMatrix(): Matrix {
            val a = activeScaleAdvance * targetAdvance.x * sourceAdvance.x +
                activeScaleCross * targetCross.x * sourceCross.x
            val b = activeScaleAdvance * targetAdvance.x * sourceAdvance.y +
                activeScaleCross * targetCross.x * sourceCross.y
            val c = activeScaleAdvance * targetAdvance.y * sourceAdvance.x +
                activeScaleCross * targetCross.y * sourceCross.x
            val d = activeScaleAdvance * targetAdvance.y * sourceAdvance.y +
                activeScaleCross * targetCross.y * sourceCross.y

            val mappedOriginAdvance = targetCenterAdvance +
                (originAdvance - sourceCenterAdvance) * activeScaleAdvance
            val mappedOriginCross = activeAnchorCross +
                (originCross - sourceAnchorCross) * activeScaleCross
            val tx = targetAdvance.x * mappedOriginAdvance +
                targetCross.x * mappedOriginCross
            val ty = targetAdvance.y * mappedOriginAdvance +
                targetCross.y * mappedOriginCross

            return Matrix().apply {
                setValues(
                    floatArrayOf(
                        a, b, tx,
                        c, d, ty,
                        0f, 0f, 1f,
                    )
                )
            }
        }

        fun drawCurrentTransform(paint: Paint): Matrix {
            val matrix = createMappingMatrix()
            canvas.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR)
            canvas.drawBitmap(sourceMask, matrix, paint)
            return matrix
        }

        val firstMatrix = createMappingMatrix()
        val firstValues = FloatArray(9)
        firstMatrix.getValues(firstValues)
        val exactPixelCopy =
            abs(firstValues[0] - 1f) <= 0.001f &&
                abs(firstValues[1]) <= 0.001f &&
                abs(firstValues[3]) <= 0.001f &&
                abs(firstValues[4] - 1f) <= 0.001f &&
                abs(firstValues[2] - firstValues[2].roundToInt()) <= 0.001f &&
                abs(firstValues[5] - firstValues[5].roundToInt()) <= 0.001f

        var nativePixelCopyMismatchPixels: Int? = null
        var measurement: LocalGlyphMaskMeasurement? = null
        var calibrationIterations = 0

        if (exactPixelCopy) {
            drawCurrentTransform(Paint())
            val destinationLeft = firstValues[2].roundToInt()
            val destinationTop = firstValues[5].roundToInt()
            val expectedPixels = IntArray(pixelCount.toInt())
            sourceMask.getPixels(
                expectedPixels,
                0,
                reference.cropWidthPx,
                0,
                0,
                reference.cropWidthPx,
                reference.cropHeightPx,
            )
            var mismatches = 0
            for (y in 0 until reference.cropHeightPx) {
                for (x in 0 until reference.cropWidthPx) {
                    val outX = destinationLeft + x
                    val outY = destinationTop + y
                    val expectedAlpha =
                        (expectedPixels[y * reference.cropWidthPx + x] ushr 24) and 0xFF
                    val actualAlpha = if (
                        outX in 0 until maskBitmap.width &&
                        outY in 0 until maskBitmap.height
                    ) {
                        (maskBitmap.getPixel(outX, outY) ushr 24) and 0xFF
                    } else {
                        0
                    }
                    if (actualAlpha != expectedAlpha) mismatches++
                }
            }
            nativePixelCopyMismatchPixels = mismatches
            measurement = measureLocalGlyphMask(maskBitmap, centerX, centerY, snapshot)
            calibrationIterations = 1
        } else {
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
                color = android.graphics.Color.WHITE
            }
            // 最终像素审计的上下边线要求为 0.001px；绘制校准不能再提前使用
            // 0.55/0.75px 的宽松条件退出，否则会把残余偏差留给最终审计。
            for (iteration in 0 until 12) {
                calibrationIterations = iteration + 1
                drawCurrentTransform(paint)
                val measured = measureLocalGlyphMask(maskBitmap, centerX, centerY, snapshot)
                    ?: break
                measurement = measured

                val sizeError = geometry.heightPx - measured.inkHeightPx
                val measuredCrossCenter =
                    (measured.minCrossProjectionPx + measured.maxCrossProjectionPx) * 0.5f
                val crossError = if (snapshot.isVertical) {
                    patchCenterCross - measuredCrossCenter
                } else {
                    targetBottomCross - measured.maxCrossProjectionPx
                }
                val oppositeEdgeError = if (snapshot.isVertical) {
                    0f
                } else {
                    targetTopCross - measured.minCrossProjectionPx
                }
                if (abs(sizeError) <= 0.001f &&
                    abs(crossError) <= 0.001f &&
                    abs(oppositeEdgeError) <= 0.001f
                ) {
                    break
                }
                if (iteration == 11) break

                // 两轴按相同比例微调，避免校准改变字符宽高比；再单独平移基线/中心。
                if (measured.inkHeightPx > 0.5f) {
                    val factor = (geometry.heightPx / measured.inkHeightPx)
                        .coerceIn(0.85f, 1.15f)
                    activeScaleAdvance *= factor
                    activeScaleCross *= factor
                }
                activeAnchorCross += crossError
            }
        }

        val measured = measurement
        val actualWidth = measured?.inkWidthPx ?: 0f
        val actualHeight = measured?.inkHeightPx ?: 0f
        val actualTop = measured?.minCrossProjectionPx ?: 0f
        val actualBottom = measured?.maxCrossProjectionPx ?: 0f
        val crossBoundaryAligned = if (snapshot.isVertical) {
            measured != null &&
                abs((actualTop + actualBottom) * 0.5f - patchCenterCross) <= 0.75f
        } else {
            measured != null &&
                abs(actualTop - targetTopCross) <= 0.001f &&
                abs(actualBottom - targetBottomCross) <= 0.001f
        }
        val converged = measured != null &&
            abs(actualWidth - geometry.widthPx) <= 1f &&
            abs(actualHeight - geometry.heightPx) <= 1f &&
            crossBoundaryAligned
        val targetBottomProjectionInSourceImage = if (snapshot.isVertical) {
            snapshot.sourceCenter.x * targetCross.x +
                snapshot.sourceCenter.y * targetCross.y
        } else {
            snapshot.sourceLineBaselineProjectionPx + descender
        }

        val sourceShape = measureGlyphMaskShape(
            width = reference.cropWidthPx,
            height = reference.cropHeightPx,
        ) { row, destination ->
            val start = row * reference.cropWidthPx
            for (x in 0 until reference.cropWidthPx) {
                destination[x] = sourcePixels[start + x]
            }
        }
        val renderedShape = measureGlyphMaskShape(
            width = maskBitmap.width,
            height = maskBitmap.height,
        ) { row, destination ->
            maskBitmap.getPixels(
                destination,
                0,
                maskBitmap.width,
                0,
                row,
                maskBitmap.width,
                1,
            )
        }
        val finalMatrixValues = FloatArray(9)
        createMappingMatrix().getValues(finalMatrixValues)
        val edgeFidelity = compareGlyphMaskFidelity(
            source = sourceShape,
            rendered = renderedShape,
            scaleX = hypot(finalMatrixValues[0], finalMatrixValues[3]),
            scaleY = hypot(finalMatrixValues[1], finalMatrixValues[4]),
        )
        val selectionScore = imageGlyphReferenceScore(snapshot, reference)
        val targetAngle = Math.toDegrees(
            atan2(targetAdvance.y.toDouble(), targetAdvance.x.toDouble())
        ).toFloat()
        val averageScale = (activeScaleAdvance + activeScaleCross) * 0.5f
        return LocalGlyphRenderMetrics(
            targetInkWidthPx = geometry.widthPx,
            targetInkHeightPx = geometry.heightPx,
            strokeWidthPx = reference.strokeWidthPx * averageScale,
            blurRadiusPx = snapshot.sourceReferenceContext?.edgeBlurRadiusPx
                ?: reference.edgeBlurRadiusPx * averageScale,
            // 这些字段要与档案推导目标完全一致；实际像素宽高另行报告并参与校验。
            usedFontSizePx = geometry.heightPx,
            usedHorizontalScale = geometry.widthPx / geometry.heightPx.coerceAtLeast(1f),
            usedSlotWidthPx = snapshot.slotWidth,
            usedBaselineOffsetPx = snapshot.baselineOffset,
            pathBaselineAnchorPx = targetBottomCross - patchCenterCross,
            usedRotationDegrees = targetAngle,
            actualPaintStrokeWidthPx = reference.strokeWidthPx * averageScale,
            actualBlurFilterRadiusPx = 0f,
            actualInkWidthPx = actualWidth,
            actualInkHeightPx = actualHeight,
            actualInkBottomProjectionPx = actualBottom,
            descenderExtentPx = descender,
            calibrationIterations = calibrationIterations,
            calibrationConverged = converged,
            renderMethod = "image-ocr-copy",
            copiedReferenceText = reference.text,
            referenceSelectionScore = selectionScore,
            targetInkAnchorOffsetPx = 0f,
            targetInkBottomProjectionPx = targetBottomProjectionInSourceImage,
            nativePixelCopyMismatchPixels = nativePixelCopyMismatchPixels,
            edgeCoverageAreaErrorRatio = edgeFidelity.coverageAreaErrorRatio,
            edgeCoreAreaErrorRatio = edgeFidelity.coreAreaErrorRatio,
            edgePerimeterErrorRatio = edgeFidelity.perimeterErrorRatio,
            edgeCompactnessErrorRatio = edgeFidelity.compactnessErrorRatio,
            edgeMeanAlphaError = edgeFidelity.meanEdgeAlphaError,
            edgeQualityPassed = edgeFidelity.passed,
        )
    } finally {
        sourceMask.recycle()
    }
}

private fun drawLocalVectorGlyphCandidate(
    canvas: AndroidCanvas,
    maskBitmap: Bitmap,
    snapshot: TextCharacterSnapshot,
    replacement: String,
    centerX: Float,
    centerY: Float,
    strokeMultiplier: Float,
    blurMultiplier: Float,
): LocalGlyphRenderMetrics {
    val character = replacement.singleOrNull()
        ?: throw IllegalArgumentException("每个 OCR 字符框只能替换为一个字符")
    val glyph = LOCAL_VECTOR_GLYPHS[character]
        ?: throw IllegalArgumentException("当前本地字形引擎暂不支持字符：$character")
    if (glyph.pathData.isEmpty()) {
        return LocalGlyphRenderMetrics(
            targetInkWidthPx = 0f,
            targetInkHeightPx = snapshot.fontSize.coerceAtLeast(1f),
            strokeWidthPx = snapshot.referenceStrokeWidthPx.coerceAtLeast(0.5f),
            blurRadiusPx = 0f,
            usedFontSizePx = snapshot.fontSize.coerceAtLeast(1f),
            usedHorizontalScale = snapshot.horizontalScale,
            usedSlotWidthPx = snapshot.slotWidth,
            usedBaselineOffsetPx = snapshot.baselineOffset,
            pathBaselineAnchorPx = snapshot.baselineOffset,
            usedRotationDegrees = snapshot.rendererRotationDegrees,
            actualPaintStrokeWidthPx = snapshot.referenceStrokeWidthPx.coerceAtLeast(0.5f),
            actualBlurFilterRadiusPx = 0f,
            actualInkWidthPx = 0f,
            actualInkHeightPx = 0f,
            actualInkBottomProjectionPx = 0f,
            descenderExtentPx = 0f,
            calibrationIterations = 0,
            calibrationConverged = false,
        )
    }

    val targetInkHeight = expectedReplacementGlyphHeightFromArchive(snapshot, replacement)
        ?: throw IllegalArgumentException("替换字符没有可用的档案高度参数")
    val rowStyle = snapshot.sourceReferenceContext
    val baseStrokeWidth = (rowStyle?.strokeWidthPx ?: snapshot.referenceStrokeWidthPx).coerceAtLeast(0.5f)
    val strokeWidth = (baseStrokeWidth * strokeMultiplier).coerceAtLeast(0.5f)
    // 找不到全图同字符时，矢量生成的笔画和边缘参数也从整行未选中字符读取。
    val baseBlurExtent = (rowStyle?.edgeBlurRadiusPx ?: snapshot.sourceEdgeBlurRadiusPx).coerceAtLeast(0f)
    val targetBlurExtent = baseBlurExtent * blurMultiplier
    val blurFilterRadius = targetBlurExtent / 3f
    val normalizedPath = createLocalVectorGlyphPath(
        glyph = glyph,
        left = 0f,
        top = 0f,
        width = 1f,
        height = 1f,
    )
    val normalizedBounds = RectF()
    normalizedPath.computeBounds(normalizedBounds, true)
    val normalizedWidth = normalizedBounds.width().coerceAtLeast(0.01f)
    val normalizedHeight = normalizedBounds.height().coerceAtLeast(0.01f)

    // 目标宽度只由清理前档案中的字号、横向比例和字格限制计算。
    val targetInkWidth = expectedReplacementGlyphWidthFromArchive(snapshot, replacement)
        ?: throw IllegalArgumentException("替换字符没有可用的档案宽度参数")
    val pathWidthInitial = (
        targetInkWidth - strokeWidth - 2f * targetBlurExtent
    ).coerceAtLeast(1f) / normalizedWidth
    val pathHeightInitial = (
        targetInkHeight - strokeWidth - 2f * targetBlurExtent
    ).coerceAtLeast(1f) / normalizedHeight

    // 真实可见底边是路径下缘（含下伸笔画）加上描边扩展，不是统一把 y=1 当成底边。
    val baselineAnchorY = if (normalizedBounds.bottom > 1f) 1f else normalizedBounds.bottom
    val descenderFactor = (normalizedBounds.bottom - baselineAnchorY).coerceAtLeast(0f)
    val appliedBlurFilterRadius = if (blurFilterRadius >= 0.05f) blurFilterRadius else 0f
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = android.graphics.Color.WHITE
        style = Paint.Style.STROKE
        this.strokeWidth = strokeWidth
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        isDither = snapshot.rendererDither
        if (appliedBlurFilterRadius > 0f) {
            maskFilter = BlurMaskFilter(appliedBlurFilterRadius, BlurMaskFilter.Blur.NORMAL)
        }
    }
    val usedRotationDegrees = snapshot.rendererRotationDegrees
    var pathWidth = pathWidthInitial
    var pathHeight = pathHeightInitial
    var baselineShift = 0f
    var finalMeasurement: LocalGlyphMaskMeasurement? = null
    var finalPathTop = snapshot.baselineOffset -
        baselineAnchorY * pathHeight -
        strokeWidth / 2f -
        targetBlurExtent
    var calibrationConverged = false
    var calibrationIterations = 0
    val centerCrossProjection =
        centerX * snapshot.sourceCrossAxis.x + centerY * snapshot.sourceCrossAxis.y

    // 对每个字形使用同一套闭环：实际栅格化 -> 测量 alpha>=128 的像素 -> 修正路径尺寸/底边。
    // 这样字形路径的控制点范围不同，也不会让 2、7、g、逗号等字符套用同一个错误比例。
    // 矢量回退也必须满足同一严格校准门槛；不能让 0.55px 的残差进入最终合成。
    for (iteration in 0 until 12) {
        calibrationIterations = iteration + 1
        val pathTop = snapshot.baselineOffset -
            baselineAnchorY * pathHeight -
            strokeWidth / 2f -
            targetBlurExtent +
            baselineShift
        val path = createLocalVectorGlyphPath(
            glyph = glyph,
            left = -((normalizedBounds.left + normalizedBounds.right) / 2f) * pathWidth,
            top = pathTop,
            width = pathWidth,
            height = pathHeight,
        )

        canvas.drawColor(0, android.graphics.PorterDuff.Mode.CLEAR)
        canvas.save()
        canvas.translate(centerX, centerY)
        canvas.rotate(usedRotationDegrees)
        canvas.drawPath(path, paint)
        canvas.restore()

        val measurement = measureLocalGlyphMask(maskBitmap, centerX, centerY, snapshot)
        finalMeasurement = measurement
        if (measurement == null) break

        val descenderExtent = descenderFactor * pathHeight
        val expectedBottom = centerCrossProjection +
            snapshot.baselineOffset +
            if (snapshot.isVertical) 0f else descenderExtent
        val baselineError = if (snapshot.isVertical) {
            0f
        } else {
            expectedBottom - measurement.maxCrossProjectionPx
        }
        val widthError = targetInkWidth - measurement.inkWidthPx
        val heightError = targetInkHeight - measurement.inkHeightPx
        if (abs(widthError) <= 0.001f &&
            abs(heightError) <= 0.001f &&
            abs(baselineError) <= 0.001f
        ) {
            calibrationConverged = true
            finalPathTop = pathTop
            break
        }
        finalPathTop = pathTop
        if (iteration == 11) break

        // 固定的描边/模糊扩展不随路径尺寸变化，因此用像素误差除以真实路径范围修正。
        pathWidth = (pathWidth + widthError / normalizedWidth).coerceAtLeast(0.5f)
        pathHeight = (pathHeight + heightError / normalizedHeight).coerceAtLeast(0.5f)
        if (!snapshot.isVertical) baselineShift += baselineError
    }

    val finalDescenderExtent = descenderFactor * pathHeight
    val finalPathBaselineAnchor = finalPathTop +
        baselineAnchorY * pathHeight +
        strokeWidth / 2f +
        targetBlurExtent
    return LocalGlyphRenderMetrics(
        targetInkWidthPx = targetInkWidth,
        targetInkHeightPx = targetInkHeight,
        strokeWidthPx = strokeWidth,
        blurRadiusPx = targetBlurExtent,
        usedFontSizePx = targetInkHeight,
        usedHorizontalScale = snapshot.horizontalScale,
        usedSlotWidthPx = snapshot.slotWidth,
        usedBaselineOffsetPx = snapshot.baselineOffset,
        pathBaselineAnchorPx = finalPathBaselineAnchor,
        usedRotationDegrees = usedRotationDegrees,
        actualPaintStrokeWidthPx = paint.strokeWidth,
        actualBlurFilterRadiusPx = appliedBlurFilterRadius,
        actualInkWidthPx = finalMeasurement?.inkWidthPx ?: 0f,
        actualInkHeightPx = finalMeasurement?.inkHeightPx ?: 0f,
        actualInkBottomProjectionPx = finalMeasurement?.maxCrossProjectionPx ?: 0f,
        descenderExtentPx = if (snapshot.isVertical) 0f else finalDescenderExtent,
        calibrationIterations = calibrationIterations,
        calibrationConverged = calibrationConverged,
    )
}

private fun drawLocalVectorGlyphMask(
    canvas: AndroidCanvas,
    maskBitmap: Bitmap,
    snapshot: TextCharacterSnapshot,
    replacement: String,
    centerX: Float,
    centerY: Float,
): LocalGlyphRenderMetrics {
    val character = replacement.singleOrNull()
        ?: throw IllegalArgumentException("每个 OCR 字符框只能替换为一个字符")
    val glyph = LOCAL_VECTOR_GLYPHS[character]
        ?: throw IllegalArgumentException("当前空白字符处理不支持字符：$character")
    // 全图没有可用的同字符 OCR 样本时，才使用本地矢量路径作为回退。
    val rowStyle = snapshot.sourceReferenceContext
    if (glyph.pathData.isEmpty()) {
        return drawLocalVectorGlyphCandidate(canvas, maskBitmap, snapshot, replacement, centerX, centerY, 1f, 1f)
    }
    val expectedStroke = (rowStyle?.strokeWidthPx ?: snapshot.referenceStrokeWidthPx).coerceAtLeast(0.5f)
    val expectedBlur = (rowStyle?.edgeBlurRadiusPx ?: snapshot.sourceEdgeBlurRadiusPx).coerceAtLeast(0f)
    val expectedEdgeCoverage = rowStyle?.meanEdgeCoverage ?: snapshot.sourceMeanEdgeCoverage
    val targetWidth = expectedReplacementGlyphWidthFromArchive(snapshot, replacement) ?: 0f
    val targetHeight = expectedReplacementGlyphHeightFromArchive(snapshot, replacement) ?: 0f
    val strokeCandidates = listOf(0.82f, 0.91f, 1f, 1.09f, 1.18f)
    val blurCandidates = if (expectedBlur < 0.05f) listOf(1f) else listOf(0.70f, 0.85f, 1f, 1.15f)
    var bestMetrics: LocalGlyphRenderMetrics? = null
    var bestPixels: IntArray? = null
    var bestScore = Float.POSITIVE_INFINITY
    var selectedTrial = 0
    var trial = 0
    val totalTrials = strokeCandidates.size * blurCandidates.size
    for (strokeMultiplier in strokeCandidates) {
        for (blurMultiplier in blurCandidates) {
            trial++
            val metrics = drawLocalVectorGlyphCandidate(
                canvas = canvas, maskBitmap = maskBitmap, snapshot = snapshot, replacement = replacement,
                centerX = centerX, centerY = centerY,
                strokeMultiplier = strokeMultiplier, blurMultiplier = blurMultiplier,
            )
            val pixels = IntArray(maskBitmap.width * maskBitmap.height)
            maskBitmap.getPixels(pixels, 0, maskBitmap.width, 0, 0, maskBitmap.width, maskBitmap.height)
            normalizeMaskAlpha(pixels)
            var solidPerimeter = 0
            var edgeCount = 0
            var edgeAlphaTotal = 0L
            for (y in 0 until maskBitmap.height) {
                for (x in 0 until maskBitmap.width) {
                    val index = y * maskBitmap.width + x
                    val alpha = (pixels[index] ushr 24) and 0xFF
                    if (alpha in 1..249) { edgeCount++; edgeAlphaTotal += alpha.toLong() }
                    if (alpha < 128) continue
                    if (x == 0 || ((pixels[index - 1] ushr 24) and 0xFF) < 128) solidPerimeter++
                    if (x == maskBitmap.width - 1 || ((pixels[index + 1] ushr 24) and 0xFF) < 128) solidPerimeter++
                    if (y == 0 || ((pixels[index - maskBitmap.width] ushr 24) and 0xFF) < 128) solidPerimeter++
                    if (y == maskBitmap.height - 1 || ((pixels[index + maskBitmap.width] ushr 24) and 0xFF) < 128) solidPerimeter++
                }
            }
            val measuredStroke = estimateStrokeWidthFromCrossSections(
                maskPixels = pixels, outputWidth = maskBitmap.width, outputHeight = maskBitmap.height,
                expectedStrokeWidthPx = expectedStroke,
            )
            val measuredBlur = if (solidPerimeter > 0) ((edgeCount.toFloat() / solidPerimeter - 1f) * 0.5f).coerceAtLeast(0f) else 0f
            val measuredEdgeCoverage = if (edgeCount > 0) edgeAlphaTotal.toFloat() / edgeCount else 0f
            val baselineProjection = centerX * snapshot.sourceCrossAxis.x + centerY * snapshot.sourceCrossAxis.y
            val expectedBottom = baselineProjection + snapshot.baselineOffset + metrics.descenderExtentPx
            val baselineError = abs(expectedBottom - metrics.actualInkBottomProjectionPx)
            val widthError = abs(targetWidth - metrics.actualInkWidthPx)
            val heightError = abs(targetHeight - metrics.actualInkHeightPx)
            val strokeError = abs(expectedStroke - measuredStroke)
            val blurError = abs(expectedBlur - measuredBlur)
            val edgeError = abs(expectedEdgeCoverage - measuredEdgeCoverage) / 64f
            val convergencePenalty = if (metrics.calibrationConverged) 0f else 4f
            val score = widthError * 2f + heightError * 2f + baselineError * 1.5f + strokeError * 2f + blurError + edgeError + convergencePenalty
            if (score < bestScore) {
                bestScore = score
                selectedTrial = trial
                bestMetrics = metrics.copy(
                    candidateAttempts = totalTrials, selectedCandidate = trial, candidateScore = score,
                    selectedStrokeMultiplier = strokeMultiplier, selectedBlurMultiplier = blurMultiplier,
                )
                bestPixels = pixels
            }
        }
    }
    val chosenPixels = bestPixels ?: throw IllegalStateException("目标字符的矢量生成候选均未生成有效像素")
    maskBitmap.setPixels(chosenPixels, 0, maskBitmap.width, 0, 0, maskBitmap.width, maskBitmap.height)
    val selectedMetrics = bestMetrics ?: throw IllegalStateException("没有选出目标字符的最佳绘制候选")
    check(selectedMetrics.calibrationConverged) {
        "矢量字符候选均未达到 0.001px 校准标准；已取消合成，未使用未收敛字形。"
    }
    return selectedMetrics
}

/**
 * Measure the rendered glyph center along the row advance axis.
 * A wrong destination that drifts into a distant cell is rejected before pixel compositing.
 */
private fun measureReplacementGlyphCenterOffset(
    maskPixels: IntArray,
    width: Int,
    height: Int,
    centerX: Float,
    centerY: Float,
    advanceAxis: Offset,
): Float? {
    var minAdvance = Float.POSITIVE_INFINITY
    var maxAdvance = Float.NEGATIVE_INFINITY
    for (index in maskPixels.indices) {
        if (((maskPixels[index] ushr 24) and 0xFF) < 128) continue
        val x = index % width + 0.5f
        val y = index / width + 0.5f
        val advance = x * advanceAxis.x + y * advanceAxis.y
        minAdvance = min(minAdvance, advance)
        maxAdvance = max(maxAdvance, advance)
    }
    if (!minAdvance.isFinite() || !maxAdvance.isFinite()) return null
    val targetCenterAdvance = centerX * advanceAxis.x + centerY * advanceAxis.y
    return (minAdvance + maxAdvance) * 0.5f - targetCenterAdvance
}

internal fun renderTextReplacementPatch(
    repaired: EraserPatch,
    snapshots: List<TextCharacterSnapshot>,
    replacements: List<String>,
    captureDiagnostics: List<String> = emptyList(),
): TextReplacementRenderResult {
    require(snapshots.isNotEmpty() && snapshots.size == replacements.size) {
        "Replacement character count does not match the selection"
    }

    val patchSource = repaired.bitmap.asAndroidBitmap()
    val output = patchSource.copy(Bitmap.Config.ARGB_8888, true)
        ?: throw IllegalStateException("Could not create replacement patch")
    val canvas = AndroidCanvas(output)
    val renderedSnapshots = mutableListOf<TextCharacterSnapshot>()
    val reportChecks = captureDiagnostics.toMutableList()
    val reportIssues = mutableListOf<String>()
    var verifiedArchiveFields = 0

    snapshots.zip(replacements).forEachIndexed { index, (snapshot, replacement) ->
        val label = "第${index + 1} 个字符「${snapshot.originalText}→$replacement」"
        val archiveReadback = readAllCharacterArchiveForRedraw(snapshot)
        val archiveFailure = runCatching {
            verifyOriginalCharacterArchive(snapshot, archiveReadback)
        }.exceptionOrNull()
        val matchingFields = snapshot.rendererReadbackFieldHashes.count { (field, hash) ->
            hash == archiveReadback.fieldFingerprints[field] &&
                snapshot.rendererReadbackFieldSummaries[field] == archiveReadback.fieldSummaries[field]
        }
        verifiedArchiveFields += matchingFields
        reportChecks += "$label：原始档案完整性校验 $matchingFields/79 项（只表示档案未损坏，不代表重绘通过）。"
        if (archiveFailure != null) {
            val detail = (archiveFailure as? CharacterArchiveMismatchException)
                ?.mismatches
                ?.joinToString("\n") { it.message ?: it.javaClass.simpleName }
                ?: (archiveFailure.message ?: archiveFailure.javaClass.simpleName)
            reportIssues += "$label：档案回读异常：$detail"
        }

        // 使用清理前独立推导并封存的整行字格中心；四边形仍保留原始 OCR 检测坐标用于溯源。
        val centerX = snapshot.sourceCenter.x - repaired.offset.x
        val centerY = snapshot.sourceCenter.y - repaired.offset.y
        val isOriginalGlyph = replacement == snapshot.originalText
        val isEmptyGlyph = replacement.isBlank() || replacement.singleOrNull()?.let {
            LOCAL_VECTOR_GLYPHS[it]?.pathData?.isEmpty()
        } == true
        val maskBitmap = Bitmap.createBitmap(output.width, output.height, Bitmap.Config.ARGB_8888)
        val maskPixels = IntArray(output.width * output.height)
        var drawnGlyphMetrics: LocalGlyphRenderMetrics? = null

        try {
            if (isOriginalGlyph) {
                fillSavedSourceGlyphMask(
                    outputPixels = maskPixels,
                    outputWidth = output.width,
                    outputHeight = output.height,
                    snapshot = snapshot,
                    patchOffset = repaired.offset,
                )
            } else {
                val maskCanvas = AndroidCanvas(maskBitmap)
                val imageGlyphReference = matchingImageGlyphReference(snapshot, replacement)
                drawnGlyphMetrics = if (imageGlyphReference != null) {
                    drawImageGlyphReferenceMask(
                        canvas = maskCanvas,
                        maskBitmap = maskBitmap,
                        snapshot = snapshot,
                        replacement = replacement,
                        centerX = centerX,
                        centerY = centerY,
                    ) ?: throw IllegalStateException(
                        "已选中的 OCR 同字符样本无法生成像素遮罩；已停止合成，未回退到矢量生成。"
                    )
                } else {
                    // 先搜索整张图片的同字符 OCR 像素；确实没有合格样本时才回退到本地矢量绘制。
                    drawLocalVectorGlyphMask(
                        canvas = maskCanvas,
                        maskBitmap = maskBitmap,
                        snapshot = snapshot,
                        replacement = replacement,
                        centerX = centerX,
                        centerY = centerY,
                    )
                }
                maskBitmap.getPixels(
                    maskPixels, 0, output.width, 0, 0, output.width, output.height
                )
                // 矢量 BlurMaskFilter 可能需要归一化；图片样本的每像素 alpha 必须原样保留。
                if (drawnGlyphMetrics?.renderMethod != "image-ocr-copy") {
                    normalizeMaskAlpha(maskPixels)
                }
                if (!isEmptyGlyph) {
                    val measuredCenterOffset = measureReplacementGlyphCenterOffset(
                        maskPixels = maskPixels,
                        width = output.width,
                        height = output.height,
                        centerX = centerX,
                        centerY = centerY,
                        advanceAxis = snapshot.sourceAdvanceAxis,
                    ) ?: throw IllegalStateException("新字形没有实心像素，已中止合成")
                    val maximumCenterError = max(1f, snapshot.slotWidth * 0.5f)
                    if (abs(measuredCenterOffset) > maximumCenterError) {
                        throw IllegalStateException(
                            "新字形中心偏离目标字符格：实测 ${measuredCenterOffset}px，" +
                                "允许范围 ±${maximumCenterError}px；已中止合成，防止覆盖其它位置"
                        )
                    }
                    drawnGlyphMetrics = drawnGlyphMetrics?.copy(
                        targetInkAnchorOffsetPx = measuredCenterOffset,
                    )
                }
            }

            val renderedSolidPixels = maskPixels.count {
                ((it ushr 24) and 0xFF) >= 128
            }
            val renderStagePassed = isEmptyGlyph ||
                (renderedSolidPixels > 0 && drawnGlyphMetrics?.calibrationConverged == true)
            TextReplacementStageTrace.record(
                reportChecks,
                TextReplacementStage.GLYPH_RENDERING,
                if (renderStagePassed) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
                "目标字符「${snapshot.originalText}→${replacement}」；真实像素样本优先",
                "方法=${drawnGlyphMetrics?.renderMethod ?: if (isOriginalGlyph) "原字形遮罩恢复" else "空白字符"}；实心像素=${renderedSolidPixels}",
                drawnGlyphMetrics?.let {
                    "校准迭代=${it.calibrationIterations}；校准收敛=${it.calibrationConverged}；实际尺寸=${it.actualInkWidthPx}×${it.actualInkHeightPx}px；样本=${it.copiedReferenceText ?: "无"}"
                } ?: "没有需要绘制的非空新字形",
            )
            if (!renderStagePassed) {
                throw TextReplacementStageException(
                    "第9阶段替换字形绘制失败：没有生成可靠的实心像素。",
                    reportChecks.toList(),
                )
            }

            val edgeProfile = if (isOriginalGlyph) {
                buildSourceEdgeCoverageProfile(snapshot)
            } else {
                buildRowStyleEdgeCoverageProfile(snapshot)
            }
            // OCR 样本已经保存真实边缘 alpha：直接合成，不再用平均覆盖率/模糊半径重建边缘。
            val useReferenceEdgeCoverage =
                drawnGlyphMetrics?.renderMethod == "image-ocr-copy"
            // 独立保留最终生成的覆盖率遮罩，供像素审计检查真正输出的边缘，而不是检查输入样本边缘。
            val auditCoverageMask = if (isOriginalGlyph) null else IntArray(output.width * output.height)
            val pixelLayer = createReplacementPixelLayer(
                outputWidth = output.width,
                outputHeight = output.height,
                maskPixels = maskPixels,
                paintColor = snapshot.rendererColor,
                // 透明度保持原图目标字符的原始值，不再人为降低。
                rendererAlpha = snapshot.rendererAlpha,
                profile = edgeProfile,
                sourcePixelCoverage = if (isOriginalGlyph) {
                    edgeProfile.sourcePixelCoverage
                } else {
                    null
                },
                sourceCropWidth = snapshot.cropWidthPx,
                sourceCropHeight = snapshot.cropHeightPx,
                sourceCropOutputLeft = snapshot.cropOffset.x - repaired.offset.x,
                sourceCropOutputTop = snapshot.cropOffset.y - repaired.offset.y,
                useMaskCoverageAsAlpha = useReferenceEdgeCoverage,
                coverageMaskOutput = auditCoverageMask,
            )
            try {
                val glyphMetrics = drawnGlyphMetrics
                val audit = auditReplacementPixelLayer(
                    pixelLayer = pixelLayer,
                    maskPixels = auditCoverageMask ?: maskPixels,
                    snapshot = snapshot,
                    isOriginalGlyph = isOriginalGlyph,
                    patchOffset = repaired.offset,
                    sourcePixelCoverage = edgeProfile.sourcePixelCoverage,
                    expectedGlyphWidthPx = if (isOriginalGlyph || isEmptyGlyph) {
                        null
                    } else {
                        expectedReplacementGlyphWidthFromArchive(snapshot, replacement)
                    },
                    expectedGlyphHeightPx = if (isOriginalGlyph || isEmptyGlyph) {
                        null
                    } else {
                        expectedReplacementGlyphHeightFromArchive(snapshot, replacement)
                    },
                    expectedGlyphTopOffsetPx = if (isOriginalGlyph || isEmptyGlyph) {
                        null
                    } else {
                        snapshot.sourceReferenceContext?.topEdgeProjectionPx
                            ?.takeIf { it.isFinite() }
                            ?.minus(snapshot.sourceLineBaselineProjectionPx)
                            ?: expectedReplacementGlyphHeightFromArchive(snapshot, replacement)?.let { -it }
                    },
                    expectedGlyphBottomOffsetPx = if (isOriginalGlyph || isEmptyGlyph) {
                        null
                    } else if (glyphMetrics?.renderMethod == "image-ocr-copy") {
                        glyphMetrics.targetInkBottomProjectionPx -
                            snapshot.sourceLineBaselineProjectionPx
                    } else {
                        glyphMetrics?.descenderExtentPx
                    },
                    expectEmptyGlyph = isEmptyGlyph,
                    expectedStyleStrokeWidthPx =
                        snapshot.sourceReferenceContext?.strokeWidthPx ?: snapshot.referenceStrokeWidthPx,
                    expectedStyleBlurRadiusPx =
                        snapshot.sourceReferenceContext?.edgeBlurRadiusPx ?: snapshot.sourceEdgeBlurRadiusPx,
                    expectedStyleMeanEdgeCoverage =
                        snapshot.sourceReferenceContext?.meanEdgeCoverage ?: snapshot.sourceMeanEdgeCoverage,
                    nativePixelCopyMismatchPixels = glyphMetrics?.nativePixelCopyMismatchPixels,
                    useMaskCoverageAsAlpha = useReferenceEdgeCoverage,
                )
                reportChecks += "$label：${audit.summary}"
                if (glyphMetrics?.renderMethod == "image-ocr-copy") {
                    reportChecks += "$label：真实字形边缘保真审计：覆盖面积偏差 ${(glyphMetrics.edgeCoverageAreaErrorRatio * 100f).formatDiagnostic(2)}%；实心面积偏差 ${(glyphMetrics.edgeCoreAreaErrorRatio * 100f).formatDiagnostic(2)}%；轮廓周长偏差 ${(glyphMetrics.edgePerimeterErrorRatio * 100f).formatDiagnostic(2)}%；轮廓复杂度偏差 ${(glyphMetrics.edgeCompactnessErrorRatio * 100f).formatDiagnostic(2)}%；半透明边缘平均 alpha 偏差 ${glyphMetrics.edgeMeanAlphaError.formatDiagnostic(2)}；${if (glyphMetrics.edgeQualityPassed) "PASS" else "FAIL"}。"
                    if (!glyphMetrics.edgeQualityPassed) {
                        reportIssues += "$label：真实样本经过绘制变换后边缘保真度未通过，已记录覆盖面积/实心面积/轮廓/抗锯齿偏差；不能将本次绘制视为质量合格。"
                    }
                }
                val pixelAuditPassed = audit.issues.isEmpty()
                TextReplacementStageTrace.record(
                    reportChecks,
                    TextReplacementStage.PIXEL_AUDIT,
                    if (pixelAuditPassed) TextReplacementStageState.PASS else TextReplacementStageState.FAIL,
                    "最终输出覆盖率、透明度、颜色、几何边界、笔画和边缘",
                    if (pixelAuditPassed) "PASS：全部像素审计项目通过" else "FAIL：" + audit.issues.joinToString("；"),
                    audit.summary,
                )
                if (!isOriginalGlyph && !isEmptyGlyph && !pixelAuditPassed) {
                    throw TextReplacementStageException(
                        "第10阶段最终像素验收失败，已取消合成：${audit.issues.joinToString("；")}",
                        reportChecks.toList(),
                    )
                }
                audit.issues.forEach { reportIssues += "$label：$it" }

                if (glyphMetrics?.renderMethod == "image-ocr-copy") {
                    val copiedReference = matchingImageGlyphReference(snapshot, replacement)
                    val copiedInkBounds = copiedReference?.let { reference ->
                        IntRect(
                            reference.cropOffset.x + reference.inkBounds.left.toInt(),
                            reference.cropOffset.y + reference.inkBounds.top.toInt(),
                            reference.cropOffset.x + reference.inkBounds.right.roundToInt(),
                            reference.cropOffset.y + reference.inkBounds.bottom.roundToInt(),
                        )
                    }
                    reportChecks += "$label：全图匹配候选 ${snapshot.sourceImageGlyphReferences.size} 个；选中「${glyphMetrics.copiedReferenceText}」实际墨迹范围 ${copiedInkBounds}；墨迹宽高 ${copiedReference?.inkWidthPx}×${copiedReference?.inkHeightPx}px；笔画 ${copiedReference?.strokeWidthPx}px；边缘扩散 ${copiedReference?.edgeBlurRadiusPx}px；抗锯齿柔和度 ${copiedReference?.edgeSoftness}；颜色 ${copiedReference?.color?.let { colorHex(it.toArgb()) }}；角度 ${copiedReference?.angleDegrees}°；下伸量 ${copiedReference?.bottomOffsetFromBaselinePx}px；选择评分 ${glyphMetrics.referenceSelectionScore}；目标尺寸 ${glyphMetrics.targetInkWidthPx}×${glyphMetrics.targetInkHeightPx}px；缩放比例 ${if (copiedReference != null && copiedReference.inkHeightPx > 0f) glyphMetrics.targetInkHeightPx / copiedReference.inkHeightPx else 0f}。同一行/列按真实像素尺寸复制，跨行才缩放。"
                    val originalOcrCenter = centerOf(snapshot.quadrilateral)
                    val slotCorrection = hypot(
                        snapshot.sourceCenter.x - originalOcrCenter.x,
                        snapshot.sourceCenter.y - originalOcrCenter.y,
                    )
                    reportChecks += "$label：原始 OCR 框中心 ${originalOcrCenter.x},${originalOcrCenter.y}px；整行字格中心 ${snapshot.sourceCenter.x},${snapshot.sourceCenter.y}px；布局校正 ${slotCorrection}px；前后邻距 ${snapshot.sourcePreviousNeighborGapPx}/${snapshot.sourceNextNeighborGapPx}px；新字不再进行第二次位置外推；统一行基线投影 ${glyphMetrics.targetInkBottomProjectionPx}px；已直接使用所选 OCR 样本保存的边缘覆盖率，同视觉行保留原像素，跨行仅进行抗锯齿滤波缩放，不再重建平均边缘曲线。"
                } else if (!isOriginalGlyph && !isEmptyGlyph) {
                    reportChecks += "$label：整张图片 OCR 中没有找到目标字符「$replacement」的可用样本（候选 ${snapshot.sourceImageGlyphReferences.size} 个）；使用本地矢量生成，并以整行样式作为目标。"
                }
                if (glyphMetrics?.renderMethod != "image-ocr-copy" && glyphMetrics != null && glyphMetrics.candidateAttempts > 1) {
                    reportChecks += "$label：矢量生成尝试 ${glyphMetrics.candidateAttempts} 组参数；选中第 ${glyphMetrics.selectedCandidate} 组；综合评分 ${glyphMetrics.candidateScore}；笔画倍率 ${glyphMetrics.selectedStrokeMultiplier}；边缘倍率 ${glyphMetrics.selectedBlurMultiplier}。" 
                }
                val actualMetrics = glyphMetrics
                val renderedSnapshot = snapshot.copy(
                    rendererText = replacement,
                    rendererTextSizePx = actualMetrics?.usedFontSizePx ?: 0f,
                    rendererTextScaleXPx = actualMetrics?.usedHorizontalScale ?: 0f,
                    rendererStrokeWidthPx = actualMetrics?.actualPaintStrokeWidthPx ?: 0f,
                    // 使用目标原字的 RGB 和 alpha，不做人为颜色或透明度补偿。
                    rendererColor = snapshot.rendererColor,
                    rendererAlpha = snapshot.rendererAlpha,
                    rendererBaselinePx = actualMetrics?.pathBaselineAnchorPx ?: Float.NaN,
                    rendererRotationDegrees = actualMetrics?.usedRotationDegrees ?: Float.NaN,
                    rendererAntiAlias = true,
                    rendererSubpixelText = false,
                    rendererDither = snapshot.rendererDither,
                    rendererFillAndStroke = false,
                    rendererFakeBold = false,
                    rendererSkewX = 0f,
                    rendererReadbackHash = 0L,
                )

                val parameterIssues = mutableListOf<String>()
                if (actualMetrics == null) {
                    parameterIssues += "没有取得实际字符绘制调用参数。"
                } else {
                    if (!isEmptyGlyph && !actualMetrics.calibrationConverged) {
                        parameterIssues += "该字符经过 ${actualMetrics.calibrationIterations} 次像素反馈校准仍未同时达到目标宽高和底边，必须按最终像素结果继续定位，不能视为重绘成功。"
                    }
                    val archivedGlyphHeight = expectedReplacementGlyphHeightFromArchive(
                        snapshot,
                        replacement,
                    ) ?: 0f
                    if (actualMetrics.usedFontSizePx != archivedGlyphHeight) {
                        parameterIssues += "绘制调用字高与原始档案推导目标不一致：目标 ${archivedGlyphHeight}px，实际调用 ${actualMetrics.usedFontSizePx}px。"
                    }
                    if (actualMetrics.renderMethod != "image-ocr-copy" &&
                        actualMetrics.usedHorizontalScale != snapshot.horizontalScale
                    ) {
                        parameterIssues += "矢量生成横向比例与整行参照档案不一致：保存 ${snapshot.horizontalScale}，实际调用 ${actualMetrics.usedHorizontalScale}。"
                    }
                    if (actualMetrics.usedSlotWidthPx != snapshot.slotWidth) {
                        parameterIssues += "绘制调用字格宽度与原始档案不一致：保存 ${snapshot.slotWidth}px，实际调用 ${actualMetrics.usedSlotWidthPx}px。"
                    }
                    val archivedStrokeWidth = actualMetrics.strokeWidthPx.coerceAtLeast(0.5f)
                    if (abs(actualMetrics.actualPaintStrokeWidthPx - archivedStrokeWidth) > 0.05f) {
                        parameterIssues += "实际绘制所采用的有效笔画宽度与样本/行参照不一致：目标 ${archivedStrokeWidth}px，实际 ${actualMetrics.actualPaintStrokeWidthPx}px。"
                    }
                    val expectedFilterExtent = if (actualMetrics.renderMethod == "image-ocr-copy") {
                        0f
                    } else {
                        actualMetrics.blurRadiusPx
                    }
                    val actualBlurExtent = actualMetrics.actualBlurFilterRadiusPx * 3f
                    if (abs(actualBlurExtent - expectedFilterExtent) > 0.15f) {
                        parameterIssues += "实际模糊滤镜参数与绘制路径不一致：目标滤镜扩散 ${expectedFilterExtent}px，按实际滤镜半径折算 ${actualBlurExtent}px。"
                    }
                    if (actualMetrics.usedBaselineOffsetPx != snapshot.baselineOffset) {
                        parameterIssues += "实际绘制输入基线偏移与原始档案不一致：保存 ${snapshot.baselineOffset}px，实际调用 ${actualMetrics.usedBaselineOffsetPx}px。"
                    }
                    if (actualMetrics.renderMethod != "image-ocr-copy" &&
                        (actualMetrics.usedRotationDegrees != snapshot.rotationDegrees ||
                            actualMetrics.usedRotationDegrees != snapshot.rendererRotationDegrees)
                    ) {
                        parameterIssues += "实际 Canvas 旋转角度与原始档案不一致：保存 ${snapshot.rotationDegrees}°，实际调用 ${actualMetrics.usedRotationDegrees}°。"
                    }
                }
                reportChecks += "$label：实际绘制调用 字高 ${renderedSnapshot.rendererTextSizePx}px；横向比例 ${renderedSnapshot.rendererTextScaleXPx}；字格 ${actualMetrics?.usedSlotWidthPx ?: 0f}px；有效笔画宽度 ${renderedSnapshot.rendererStrokeWidthPx}px；BlurMaskFilter 半径 ${actualMetrics?.actualBlurFilterRadiusPx ?: 0f}px；路径基线 ${renderedSnapshot.rendererBaselinePx}px；校准后像素宽高 ${actualMetrics?.actualInkWidthPx ?: 0f}×${actualMetrics?.actualInkHeightPx ?: 0f}px；校准迭代 ${actualMetrics?.calibrationIterations ?: 0} 次；${if (actualMetrics?.calibrationConverged == true) "尺寸与底边已收敛" else "尺寸与底边未完全收敛"}；Canvas 旋转 ${renderedSnapshot.rendererRotationDegrees}°。"
                parameterIssues.forEach { reportIssues += "$label：$it" }

                val renderedReadback = readAllCharacterArchiveForRedraw(renderedSnapshot)
                createArchiveReadExceptions(renderedReadback).forEach {
                    reportIssues += "$label：重绘参数记录完整性检查失败：${it.message}"
                }
                renderedSnapshots += renderedSnapshot.copy(
                    rendererReadbackHash = renderedReadback.fingerprint,
                    rendererReadbackFieldHashes = renderedReadback.fieldFingerprints,
                    rendererReadbackFieldSummaries = renderedReadback.fieldSummaries,
                )
                canvas.drawBitmap(pixelLayer, 0f, 0f, null)
            } finally {
                pixelLayer.recycle()
            }
        } finally {
            maskBitmap.recycle()
        }
    }

    return TextReplacementRenderResult(
        bitmap = output.asImageBitmap(),
        snapshots = renderedSnapshots,
        report = TextReplacementRenderReport(
            characterCount = snapshots.size,
            verifiedArchiveFields = verifiedArchiveFields,
            expectedArchiveFields = snapshots.size * 79,
            checks = reportChecks,
            issues = reportIssues,
        ),
    )
}
