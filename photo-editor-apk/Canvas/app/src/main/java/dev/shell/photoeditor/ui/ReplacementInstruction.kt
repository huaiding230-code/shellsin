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
        val sourceGraphemes = graphemes(source)
        val replacementGraphemes = graphemes(replacement)
        if (sourceGraphemes.isEmpty()) {
            return InstructionParseResult.Error("请明确指出要替换的原文字。")
        }
        if (replacementGraphemes.isEmpty()) {
            return InstructionParseResult.Error("请明确写出要替换成的新文字。")
        }
        if (sourceGraphemes.size != replacementGraphemes.size) {
            return InstructionParseResult.Error(
                "原文字有 ${sourceGraphemes.size} 个字符，新文字有 ${replacementGraphemes.size} 个字符；" +
                    "当前像素替换按字格一对一对应，请保持新旧字符数量一致。"
            )
        }

        val occurrenceIndex = indexMatch?.groupValues?.get(1)?.toIntOrNull()
        if (occurrence == ReplacementOccurrence.INDEX &&
            (occurrenceIndex == null || occurrenceIndex < 1)
        ) {
            return InstructionParseResult.Error("第几个字符的序号无效。")
        }

        return InstructionParseResult.Success(
            ReplacementInstruction(
                sourceText = sourceGraphemes.joinToString(""),
                replacementText = replacementGraphemes.joinToString(""),
                contextText = context?.let(::cleanContext)?.takeIf(String::isNotBlank),
                occurrence = occurrence,
                occurrenceIndex = occurrenceIndex,
                originalCommand = normalized,
            )
        )
    }

    fun parseFields(sourceText: String, replacementText: String): InstructionParseResult {
        val source = sourceText.trim()
        val replacement = replacementText.trim()
        if (source.isEmpty()) return InstructionParseResult.Error("请输入原字符。")
        if (replacement.isEmpty()) return InstructionParseResult.Error("请输入改成什么字符。")

        val sourceGraphemes = graphemes(source)
        val replacementGraphemes = graphemes(replacement)
        if (sourceGraphemes.isEmpty() || replacementGraphemes.isEmpty()) {
            return InstructionParseResult.Error("原字符和新字符不能为空。")
        }
        if (sourceGraphemes.size != replacementGraphemes.size) {
            return InstructionParseResult.Error(
                "原字符有 ${sourceGraphemes.size} 个字格，新字符有 ${replacementGraphemes.size} 个字格；请保持数量一致。"
            )
        }
        return InstructionParseResult.Success(
            ReplacementInstruction(
                sourceText = sourceGraphemes.joinToString(""),
                replacementText = replacementGraphemes.joinToString(""),
                contextText = null,
                occurrence = ReplacementOccurrence.UNSPECIFIED,
                occurrenceIndex = null,
                originalCommand = "$source → $replacement",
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

    internal fun graphemes(value: String): List<String> {
        if (value.isBlank()) return emptyList()
        val iterator = BreakIterator.getCharacterInstance(Locale.ROOT)
        iterator.setText(value)
        val result = mutableListOf<String>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            val item = value.substring(start, end)
            if (item.isNotBlank()) result += item
            start = end
            end = iterator.next()
        }
        return result
    }

    internal fun singleGrapheme(value: String): String? =
        graphemes(value).singleOrNull()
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
    /** True when OCR reported a digit tightly between two Latin letters in one word. */
    val suspectedLetterMisread: Boolean = false,
    /** Original-image OCR character cell, used only to bound semantic anchor search. */
    val ocrBoxXYWH: List<Float>? = null,
) {
    val anchorSearchRadiusPx: Float
        get() {
            val box = ocrBoxXYWH
            if (box == null || box.size != 4) return 10f
            val width = box[2].takeIf { it.isFinite() && it > 0f } ?: return 10f
            val height = box[3].takeIf { it.isFinite() && it > 0f } ?: return 10f
            return minOf(
                24f,
                maxOf(10f, 0.36f * maxOf(width, height), 0.55f * width + 2f),
            )
        }
}

private const val VISUAL_ROW_CENTER_TOLERANCE = 0.014f

/** Group OCR hints into visual rows, then read each row strictly left-to-right. */
internal fun groupVisualCharacterRows(
    characters: List<VisualCharacterHint>,
): List<List<VisualCharacterHint>> {
    if (characters.isEmpty()) return emptyList()
    val clusters = mutableListOf<MutableList<VisualCharacterHint>>()
    characters.sortedWith(
        compareBy<VisualCharacterHint> { it.normalizedCenterY }
            .thenBy { it.normalizedCenterX }
            .thenBy { it.id },
    ).forEach { hint ->
        val matchingRow = clusters.mapIndexedNotNull { index, row ->
            val centerY = row.map { it.normalizedCenterY }.average().toFloat()
            val delta = kotlin.math.abs(hint.normalizedCenterY - centerY)
            if (delta <= VISUAL_ROW_CENTER_TOLERANCE) index to delta else null
        }.minByOrNull { it.second }?.first
        if (matchingRow == null) clusters += mutableListOf(hint)
        else clusters[matchingRow] += hint
    }
    return clusters.sortedBy { row ->
        row.map { it.normalizedCenterY }.average()
    }.map { row ->
        row.sortedWith(
            compareBy<VisualCharacterHint> { it.normalizedCenterX }
                .thenBy { it.normalizedCenterY }
                .thenBy { it.id },
        )
    }
}

/** Flatten visual rows in reading order; same-row horizontal position is authoritative. */
internal fun sortVisualCharactersInReadingOrder(
    characters: List<VisualCharacterHint>,
): List<VisualCharacterHint> = groupVisualCharacterRows(characters).flatten()

internal data class ReplacementSearchResult(
    val instruction: ReplacementInstruction?,
    val candidates: List<VisualCharacterHint>,
    val references: List<VisualCharacterHint>,
    val initialSelectionIds: Set<Int>,
    val error: String? = null,
    val matchCount: Int = candidates.size,
    val candidateGroups: List<List<VisualCharacterHint>> = candidates.map { listOf(it) },
)

/** Find either a single glyph or a complete, consecutive source string on one visual row. */
internal fun resolveReplacementInstruction(
    instruction: ReplacementInstruction,
    hints: List<VisualCharacterHint>,
): ReplacementSearchResult {
    fun normalize(value: String): String = value
        .lowercase(Locale.ROOT)
        .filterNot { it.isWhitespace() || it in "：:，,。.;；、()（）[]【】" }

    val sourceGraphemes = ReplacementInstructionParser.graphemes(instruction.sourceText)
    val validHints = hints.filter {
        it.normalizedCenterX in 0f..1f && it.normalizedCenterY in 0f..1f
    }
    // OCR occasionally reads a lowercase Latin "i" as digit "1". A candidate
    // tightly enclosed by Latin letters has already been marked at pixel-box level.
    // Keep it out of both the target search and the reference hints passed to Python.
    val safeReferences = hints.filterNot { it.suspectedLetterMisread }
    val suspectTargetHints = validHints.filter {
        it.suspectedLetterMisread && it.text in sourceGraphemes
    }
    val suspectTargetInContext = instruction.contextText?.let { context ->
        val expected = normalize(context)
        suspectTargetHints.filter { normalize(it.context).contains(expected) }
    } ?: suspectTargetHints
    val candidateHints = validHints.filterNot { it.suspectedLetterMisread }
    val contextual = instruction.contextText?.let { context ->
        val expected = normalize(context)
        candidateHints.filter { normalize(it.context).contains(expected) }
    } ?: candidateHints

    if (contextual.isEmpty()) {
        val warning = suspectTargetInContext.firstOrNull()?.let {
            "候选字符“${it.text}”被左右紧邻的英文字母夹住，疑似 OCR 字母误识，已排除以避免误改英文单词。"
        }
        return ReplacementSearchResult(
            instruction = instruction,
            candidates = emptyList(),
            references = safeReferences,
            initialSelectionIds = emptySet(),
            error = warning ?: "没有找到位于“${instruction.contextText}”对应区域的目标文字。",
            matchCount = 0,
        )
    }

    val matchedGroups: List<List<VisualCharacterHint>> = if (sourceGraphemes.size == 1) {
        contextual.filter { it.text == sourceGraphemes.single() }
            .sortedWith(compareBy<VisualCharacterHint> { it.normalizedCenterY }.thenBy { it.normalizedCenterX })
            .map { listOf(it) }
    } else {
        val rows = contextual.groupBy { normalize(it.context) }.values
            .flatMap(::groupVisualCharacterRows)

        val sequences = mutableListOf<List<VisualCharacterHint>>()
        rows.forEach { row ->
            val ordered = row.sortedWith(
                compareBy<VisualCharacterHint> { it.normalizedCenterX }
                    .thenBy { it.normalizedCenterY }
                    .thenBy { it.id },
            )
            var start = 0
            while (start <= ordered.size - sourceGraphemes.size) {
                val candidate = ordered.subList(start, start + sourceGraphemes.size)
                val textMatches = candidate.map { it.text } == sourceGraphemes
                val ySpan = candidate.maxOf { it.normalizedCenterY } -
                    candidate.minOf { it.normalizedCenterY }
                if (textMatches && ySpan <= VISUAL_ROW_CENTER_TOLERANCE) {
                    sequences += candidate.toList()
                    // Matches are non-overlapping so "ALL" can never select a glyph twice.
                    start += sourceGraphemes.size
                } else {
                    start += 1
                }
            }
        }
        sequences.distinctBy { group -> group.joinToString(",") { it.id.toString() } }
            .sortedWith(
                compareBy<List<VisualCharacterHint>> { group ->
                    group.map { it.normalizedCenterY }.average()
                }.thenBy { group -> group.minOf { it.normalizedCenterX } },
            )
    }

    if (matchedGroups.isEmpty()) {
        val target = instruction.sourceText
        val warning = suspectTargetInContext.firstOrNull()?.let {
            "候选字符“${it.text}”被左右紧邻的英文字母夹住，疑似 OCR 字母误识，已排除以避免误改英文单词。"
        }
        val message = warning ?: if (sourceGraphemes.size == 1) {
            "图片中没有识别到字符“$target”。"
        } else {
            "没有找到完整、连续的“$target”字符序列；请核对原图文字或补充位置。"
        }
        return ReplacementSearchResult(
            instruction = instruction,
            candidates = emptyList(),
            references = safeReferences,
            initialSelectionIds = emptySet(),
            error = message,
            matchCount = 0,
        )
    }

    val selectedGroups = when (instruction.occurrence) {
        ReplacementOccurrence.FIRST -> listOf(matchedGroups.first())
        ReplacementOccurrence.LAST -> listOf(matchedGroups.last())
        ReplacementOccurrence.ALL -> matchedGroups
        ReplacementOccurrence.INDEX -> listOfNotNull(
            matchedGroups.getOrNull((instruction.occurrenceIndex ?: 1) - 1)
        )
        ReplacementOccurrence.UNSPECIFIED -> matchedGroups
    }
    if (selectedGroups.isEmpty()) {
        return ReplacementSearchResult(
            instruction = instruction,
            candidates = emptyList(),
            references = safeReferences,
            initialSelectionIds = emptySet(),
            error = "符合条件的字符序列不足，无法定位指定序号。",
            matchCount = 0,
        )
    }

    val selectedCandidates = selectedGroups.flatten().distinctBy { it.id }
    val initial = when {
        instruction.occurrence == ReplacementOccurrence.ALL -> selectedCandidates.map { it.id }.toSet()
        selectedGroups.size == 1 -> selectedCandidates.map { it.id }.toSet()
        else -> emptySet()
    }
    return ReplacementSearchResult(
        instruction = instruction,
        candidates = selectedCandidates,
        references = safeReferences,
        initialSelectionIds = initial,
        matchCount = selectedGroups.size,
        candidateGroups = selectedGroups,
    )
}

/** Map each selected source glyph to its corresponding replacement grapheme in reading order. */
internal fun mapReplacementTextToSelection(
    instruction: ReplacementInstruction,
    selectedCharacters: List<VisualCharacterHint>,
): List<String> {
    val sourceGraphemes = ReplacementInstructionParser.graphemes(instruction.sourceText)
    val replacementGraphemes = ReplacementInstructionParser.graphemes(instruction.replacementText)
    require(sourceGraphemes.isNotEmpty() && sourceGraphemes.size == replacementGraphemes.size) {
        "原文字与新文字的字符数量不一致，无法逐字对应。"
    }
    require(selectedCharacters.isNotEmpty() &&
        selectedCharacters.size % sourceGraphemes.size == 0
    ) {
        "请选择完整的一组“${instruction.sourceText}”字符，不要只选其中一部分。"
    }

    val ordered = sortVisualCharactersInReadingOrder(selectedCharacters)
    val groups = ordered.chunked(sourceGraphemes.size)
    groups.forEach { group ->
        require(group.map { it.text } == sourceGraphemes) {
            "所选字符与“${instruction.sourceText}”不连续或顺序不正确，请重新选择完整字符序列。"
        }
        val ySpan = group.maxOf { it.normalizedCenterY } - group.minOf { it.normalizedCenterY }
        require(ySpan <= 0.014f) {
            "所选字符不在同一文字行，请按完整行内字符序列选择。"
        }
    }
    return buildList {
        repeat(groups.size) { addAll(replacementGraphemes) }
    }
}


/** Keep unchanged glyphs in the validated sequence, but do not send them to the renderer. */
internal fun mapChangedGlyphsToReplacement(
    instruction: ReplacementInstruction,
    selectedCharacters: List<VisualCharacterHint>,
): List<Pair<VisualCharacterHint, String>> {
    val ordered = sortVisualCharactersInReadingOrder(selectedCharacters)
    val mapped = mapReplacementTextToSelection(instruction, ordered)
    return ordered.zip(mapped).filter { (target, replacement) ->
        target.text != replacement
    }
}

private data class OcrCharacterGeometry(
    val character: OcrCharacterRegion,
    val left: Float,
    val right: Float,
    val top: Float,
    val bottom: Float,
) {
    val height: Float get() = (bottom - top).coerceAtLeast(1f)
}

private fun isAsciiLatinLetter(text: String): Boolean =
    text.length == 1 && (text[0] in 'a'..'z' || text[0] in 'A'..'Z')

/**
 * Mark only a digit that sits inside a tightly spaced Latin-letter run in the same
 * OCR region. A quantity such as "1 kg" is kept because its whitespace becomes
 * a large gap between the digit and the neighboring letters.
 */
private fun suspectedLatinLetterDigitConfusions(region: OcrTextRegion): Set<Int> {
    val glyphs = region.characters.mapNotNull { character ->
        if (character.isVertical || character.quadrilateral.size != 4) {
            null
        } else {
            val xs = character.quadrilateral.map { it.x }
            val ys = character.quadrilateral.map { it.y }
            OcrCharacterGeometry(
                character = character,
                left = xs.minOrNull() ?: return@mapNotNull null,
                right = xs.maxOrNull() ?: return@mapNotNull null,
                top = ys.minOrNull() ?: return@mapNotNull null,
                bottom = ys.maxOrNull() ?: return@mapNotNull null,
            )
        }
    }.sortedBy { (it.left + it.right) / 2f }

    return glyphs.mapIndexedNotNull { index, current ->
        val text = current.character.text
        // This guard addresses the specific lowercase Latin "i" -> "1" confusion.
        // Do not suppress other digits in letter-containing identifiers.
        if (text != "1" || index == 0 || index == glyphs.lastIndex) {
            return@mapIndexedNotNull null
        }
        val previous = glyphs[index - 1]
        val next = glyphs[index + 1]
        if (!isAsciiLatinLetter(previous.character.text) ||
            !isAsciiLatinLetter(next.character.text)
        ) return@mapIndexedNotNull null

        val minimumHeight = minOf(previous.height, current.height, next.height)
        val maximumGap = maxOf(1.5f, minimumHeight * 0.35f)
        val baselineTolerance = maxOf(2f, minimumHeight * 0.35f)
        val leftGap = (current.left - previous.right).coerceAtLeast(0f)
        val rightGap = (next.left - current.right).coerceAtLeast(0f)
        val alignedBaseline =
            kotlin.math.abs(previous.bottom - current.bottom) <= baselineTolerance &&
                kotlin.math.abs(next.bottom - current.bottom) <= baselineTolerance

        if (leftGap <= maximumGap && rightGap <= maximumGap && alignedBaseline) {
            current.character.id
        } else {
            null
        }
    }.toSet()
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
        val suspectedLetterMisreads = suspectedLatinLetterDigitConfusions(region)
        region.characters.mapNotNull { character ->
            if (character.quadrilateral.size != 4 || character.text.isBlank()) return@mapNotNull null
            val semanticAnchor = character.anchor ?: androidx.compose.ui.geometry.Offset(
                character.quadrilateral.map { it.x }.average().toFloat(),
                character.quadrilateral.map { it.y }.average().toFloat(),
            )
            val centerX = semanticAnchor.x / imageWidth
            val centerY = semanticAnchor.y / imageHeight
            if (!centerX.isFinite() || !centerY.isFinite() ||
                centerX !in 0f..1f || centerY !in 0f..1f
            ) return@mapNotNull null
            val quadLeft = character.quadrilateral.minOf { it.x }
            val quadTop = character.quadrilateral.minOf { it.y }
            val quadRight = character.quadrilateral.maxOf { it.x }
            val quadBottom = character.quadrilateral.maxOf { it.y }
            val ocrSearchBox = listOf(
                quadLeft,
                quadTop,
                (quadRight - quadLeft).coerceAtLeast(1f),
                (quadBottom - quadTop).coerceAtLeast(1f),
            )
            VisualCharacterHint(
                id = character.id,
                text = character.text,
                normalizedCenterX = centerX,
                normalizedCenterY = centerY,
                confidence = character.confidence,
                context = contextByRegionId[region.id]?.takeIf(String::isNotBlank) ?: region.text,
                regionId = region.id,
                suspectedLetterMisread = character.id in suspectedLetterMisreads,
                ocrBoxXYWH = ocrSearchBox,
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
