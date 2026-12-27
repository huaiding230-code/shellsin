/*
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.shell.photoeditor.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.IntRect
import java.text.BreakIterator
import java.util.Locale

internal enum class ReplacementOccurrence {
    UNSPECIFIED, FIRST, LAST, ALL, INDEX
}

internal data class ReplacementInstruction(
    val sourceText: String,
    val replacementText: String,
    val contextText: String?,
    val occurrence: ReplacementOccurrence,
    val occurrenceIndex: Int?,
    val originalCommand: String,
)

internal sealed interface InstructionParseResult {
    data class Success(val instruction: ReplacementInstruction) : InstructionParseResult
    data class Error(val message: String) : InstructionParseResult
}

/** Deterministic parsing for explicit edits; ambiguous targets are returned for user selection. */
internal object ReplacementInstructionParser {
    private val operations = listOf("替换成", "替换为", "改成", "换成")

    fun parse(command: String): InstructionParseResult {
        val normalized = command.trim()
            .removePrefix("请")
            .replace("　", " ")
            .trim()
        if (normalized.isBlank()) return InstructionParseResult.Error("请先输入要修改的内容。")

        val operation = operations.firstNotNullOfOrNull { token ->
            val index = normalized.indexOf(token)
            if (index >= 0) Triple(token, index, normalized.substring(index + token.length)) else null
        } ?: return InstructionParseResult.Error(
            "指令格式不明确。请使用“把合计金额里的5改成7”这样的表达。"
        )

        var left = normalized.substring(0, operation.second).trim()
        left = left.removePrefix("把").removePrefix("将").trim()
        val replacement = stripClause(cleanReplacement(operation.third))
        val contextSplit = Regex("^(.*?)(?:中的|里面的|里的|上面的|位置的|角的|里面|里|中)(.+)$").matchEntire(left)
        val context = contextSplit?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
        var source = contextSplit?.groupValues?.get(2)?.trim() ?: left

        val indexMatch = Regex("第\\s*(\\d+)\\s*个").find(left)
        val occurrence = when {
            Regex("全部|所有|每一个|每个").containsMatchIn(left) -> ReplacementOccurrence.ALL
            "最后一个" in left -> ReplacementOccurrence.LAST
            indexMatch != null -> ReplacementOccurrence.INDEX
            "第一个" in left -> ReplacementOccurrence.FIRST
            else -> ReplacementOccurrence.UNSPECIFIED
        }
        if (occurrence == ReplacementOccurrence.INDEX) {
            source = source.replaceFirst(Regex("^第\\s*\\d+\\s*个"), "")
        } else if (occurrence == ReplacementOccurrence.FIRST) {
            source = source.replaceFirst("第一个", "")
        } else if (occurrence == ReplacementOccurrence.LAST) {
            source = source.replaceFirst("最后一个", "")
        } else if (occurrence == ReplacementOccurrence.ALL) {
            source = source.replaceFirst(Regex("^(全部|所有|每一个|每个)"), "")
        }

        source = cleanToken(source)
        val sourceGrapheme = singleGrapheme(source)
            ?: return InstructionParseResult.Error("请明确指出一个要替换的字符，例如“5”。")
        val replacementGrapheme = singleGrapheme(replacement)
            ?: return InstructionParseResult.Error("当前版本一次替换一个字符，请把新字符写成单个字素。")

        val occurrenceIndex = indexMatch?.groupValues?.get(1)?.toIntOrNull()
        if (occurrence == ReplacementOccurrence.INDEX &&
            (occurrenceIndex == null || occurrenceIndex < 1)
        ) {
            return InstructionParseResult.Error("第几个字符的序号无效。")
        }

        return InstructionParseResult.Success(
            ReplacementInstruction(
                sourceText = sourceGrapheme,
                replacementText = replacementGrapheme,
                contextText = context?.let(::cleanContext)?.takeIf(String::isNotBlank),
                occurrence = occurrence,
                occurrenceIndex = occurrenceIndex,
                originalCommand = normalized,
            )
        )
    }

    private fun cleanReplacement(value: String): String = stripClause(
        value.trim().trimEnd('。', '，', ',', ';', '；', '!')
    )

    private fun stripClause(value: String): String {
        val cutTokens = listOf("，", ",", "。", "；", ";", " 只", " 其他")
        val cut = cutTokens.map { value.indexOf(it) }.filter { it >= 0 }.minOrNull()
        return (if (cut == null) value else value.substring(0, cut)).trim()
    }

    private fun cleanContext(value: String): String {
        var result = value.trim()
        listOf("图片中的", "图片里的", "小票", "收据", "发票", "订单", "账单").forEach { prefix ->
            if (result.startsWith(prefix) && result.length > prefix.length) {
                result = result.removePrefix(prefix)
            }
        }
        return result.removeSuffix("区域").removeSuffix("位置").trim()
    }

    private fun cleanToken(value: String): String {
        var result = value.trim()
        listOf("这个字符", "该字符", "字符", "文字", "这个字").forEach { suffix ->
            if (result.endsWith(suffix) && result.length > suffix.length) {
                result = result.removeSuffix(suffix).trim()
            }
        }
        return result
    }

    internal fun singleGrapheme(value: String): String? {
        if (value.isBlank()) return null
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(value)
        val start = iterator.first()
        val end = iterator.next()
        if (end == BreakIterator.DONE || iterator.next() != BreakIterator.DONE) return null
        return value.substring(start, end)
    }
}

/** OCR provides semantic text and center anchors only; it never supplies pixel glyph geometry. */
internal data class VisualCharacterHint(
    val id: Int,
    val text: String,
    val normalizedCenterX: Float,
    val normalizedCenterY: Float,
    val confidence: Float,
    val context: String,
    val regionId: Int = -1,
)

internal data class ReplacementSearchResult(
    val instruction: ReplacementInstruction?,
    val candidates: List<VisualCharacterHint>,
    val references: List<VisualCharacterHint>,
    val initialSelectionIds: Set<Int>,
    val error: String? = null,
)

internal fun resolveReplacementInstruction(
    instruction: ReplacementInstruction,
    hints: List<VisualCharacterHint>,
): ReplacementSearchResult {
    fun normalize(value: String): String = value
        .lowercase(Locale.ROOT)
        .filterNot { it.isWhitespace() || it in "：:，,。.;；、()（）[]【】" }

    val matchingText = hints.filter {
        it.text == instruction.sourceText &&
            it.normalizedCenterX in 0f..1f &&
            it.normalizedCenterY in 0f..1f
    }
    val contextual = instruction.contextText?.let { context ->
        val expected = normalize(context)
        matchingText.filter { hint -> normalize(hint.context).contains(expected) }
    } ?: matchingText
    if (contextual.isEmpty()) {
        val reason = if (matchingText.isNotEmpty() && instruction.contextText != null) {
            "找到 ${matchingText.size} 个“${instruction.sourceText}”，但没有一个位于“${instruction.contextText}”对应的文字区域。"
        } else {
            "图片中没有识别到字符“${instruction.sourceText}”。"
        }
        return ReplacementSearchResult(
            instruction = instruction,
            candidates = emptyList(),
            references = hints,
            initialSelectionIds = emptySet(),
            error = reason,
        )
    }

    val selectedCandidates = when (instruction.occurrence) {
        ReplacementOccurrence.FIRST -> listOf(contextual.first())
        ReplacementOccurrence.LAST -> listOf(contextual.last())
        ReplacementOccurrence.ALL -> contextual
        ReplacementOccurrence.INDEX -> listOfNotNull(
            contextual.getOrNull((instruction.occurrenceIndex ?: 1) - 1)
        )
        ReplacementOccurrence.UNSPECIFIED -> contextual
    }
    if (selectedCandidates.isEmpty()) {
        return ReplacementSearchResult(
            instruction = instruction,
            candidates = emptyList(),
            references = hints,
            initialSelectionIds = emptySet(),
            error = "符合条件的字符不足，无法定位指定序号。",
        )
    }
    val initial = when {
        instruction.occurrence == ReplacementOccurrence.ALL -> selectedCandidates.map { it.id }.toSet()
        selectedCandidates.size == 1 -> setOf(selectedCandidates.single().id)
        else -> emptySet()
    }
    return ReplacementSearchResult(
        instruction = instruction,
        candidates = selectedCandidates,
        references = hints,
        initialSelectionIds = initial,
    )
}

internal fun buildVisualCharacterHints(
    regions: List<OcrTextRegion>,
    imageWidth: Int,
    imageHeight: Int,
): List<VisualCharacterHint> {
    require(imageWidth > 0 && imageHeight > 0) { "识别图片尺寸无效。" }
    // PaddleOCR may place a row label and its value in separate text regions.
    // Combine nearby regions on the same OCR row so a context such as “合计金额”
    // can still locate a separately detected digit. This is semantic context only.
    val contextByRegionId = groupOcrTextRegions(regions).flatMap { line ->
        val lineContext = formatOcrTextLine(line)
        line.regions.map { it.id to lineContext }
    }.toMap()
    return regions.flatMap { region ->
        region.characters.mapNotNull { character ->
            if (character.quadrilateral.size != 4 || character.text.isBlank()) return@mapNotNull null
            val centerX = character.quadrilateral.map { it.x }.average().toFloat() / imageWidth
            val centerY = character.quadrilateral.map { it.y }.average().toFloat() / imageHeight
            if (!centerX.isFinite() || !centerY.isFinite() ||
                centerX !in 0f..1f || centerY !in 0f..1f
            ) return@mapNotNull null
            VisualCharacterHint(
                id = character.id,
                text = character.text,
                normalizedCenterX = centerX,
                normalizedCenterY = centerY,
                confidence = character.confidence,
                context = contextByRegionId[region.id]?.takeIf(String::isNotBlank) ?: region.text,
                regionId = region.id,
            )
        }
    }.distinctBy { it.id }
}

internal data class ReplacementPixelCharacter(
    val id: Int,
    val text: String,
    val quadrilateral: List<Offset>,
    val confidence: Float,
    val isVertical: Boolean,
    val regionId: Int,
) {
    val bounds: IntRect
        get() = IntRect(
            kotlin.math.floor(quadrilateral.minOf { it.x }).toInt(),
            kotlin.math.floor(quadrilateral.minOf { it.y }).toInt(),
            kotlin.math.ceil(quadrilateral.maxOf { it.x }).toInt(),
            kotlin.math.ceil(quadrilateral.maxOf { it.y }).toInt(),
        )
}
