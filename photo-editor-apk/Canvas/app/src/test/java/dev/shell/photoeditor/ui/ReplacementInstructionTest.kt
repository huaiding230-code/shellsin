package dev.shell.photoeditor.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplacementInstructionTest {
    @Test
    fun parsesContextualInstructionAndIgnoresFollowingExplanation() {
        val parsed = ReplacementInstructionParser.parse(
            "把小票合计金额中的5改成7，只改合计金额，其他位置的5不要动"
        )
        assertTrue(parsed is InstructionParseResult.Success)
        val instruction = (parsed as InstructionParseResult.Success).instruction
        assertEquals("5", instruction.sourceText)
        assertEquals("7", instruction.replacementText)
        assertEquals("合计金额", instruction.contextText)
        assertEquals(ReplacementOccurrence.UNSPECIFIED, instruction.occurrence)
    }

    @Test
    fun duplicateCandidatesRequireExplicitSelection() {
        val instruction = successful("把金额中的5改成7")
        val hints = listOf(
            hint(1, "5", "金额：5.00", 0.2f),
            hint(2, "5", "金额小计：5.00", 0.7f),
            hint(3, "5", "商品编号：5", 0.9f),
        )
        val result = resolveReplacementInstruction(instruction, hints)
        assertEquals(listOf(1, 2), result.candidates.map { it.id })
        assertTrue(result.initialSelectionIds.isEmpty())
    }

    @Test
    fun explicitLastOccurrenceSelectsOnlyLastContextMatch() {
        val instruction = successful("把金额里的最后一个5改成7")
        val hints = listOf(
            hint(1, "5", "金额：5.00", 0.2f),
            hint(2, "5", "金额：5.50", 0.7f),
            hint(3, "5", "商品编号：5", 0.9f),
        )
        val result = resolveReplacementInstruction(instruction, hints)
        assertEquals(listOf(2), result.candidates.map { it.id })
        assertEquals(setOf(2), result.initialSelectionIds)
    }

    @Test
    fun explicitNthOccurrenceIsScopedToContext() {
        val instruction = successful("把金额里的第2个5改成7")
        val hints = listOf(
            hint(1, "5", "金额：5.00", 0.2f),
            hint(2, "5", "金额：5.50", 0.7f),
            hint(3, "5", "商品编号：5", 0.9f),
        )
        val result = resolveReplacementInstruction(instruction, hints)
        assertEquals(listOf(2), result.candidates.map { it.id })
    }

    @Test
    fun allOccurrenceSelectsOnlyContextMatches() {
        val instruction = successful("把金额中的所有5改成7")
        val hints = listOf(
            hint(1, "5", "金额：5.00", 0.2f),
            hint(2, "5", "金额小计：5.50", 0.7f),
            hint(3, "5", "商品编号：5", 0.9f),
        )
        val result = resolveReplacementInstruction(instruction, hints)
        assertEquals(listOf(1, 2), result.candidates.map { it.id })
        assertEquals(setOf(1, 2), result.initialSelectionIds)
    }

    @Test
    fun missingContextDoesNotFallBackToOtherMatchingCharacters() {
        val instruction = successful("把合计金额里的5改成7")
        val hints = listOf(hint(1, "5", "商品编号：5", 0.3f))
        val result = resolveReplacementInstruction(instruction, hints)
        assertTrue(result.candidates.isEmpty())
        assertFalse(result.error.isNullOrBlank())
    }

    @Test
    fun parsesWordStyleFindAndReplaceFields() {
        val instruction = (ReplacementInstructionParser.parseFields("26", "97")
            as InstructionParseResult.Success).instruction
        assertEquals("26", instruction.sourceText)
        assertEquals("97", instruction.replacementText)
        assertEquals(null, instruction.contextText)
    }

    @Test
    fun resolvesWholeMatchAsOneResultGroup() {
        val hints = listOf(
            hint(1, "2", "合计：26", 0.20f),
            hint(2, "6", "合计：26", 0.22f),
            hint(3, "2", "商品：26", 0.70f),
            hint(4, "6", "商品：26", 0.72f),
        ).mapIndexed { index, item ->
            item.copy(normalizedCenterY = if (index < 2) 0.3f else 0.7f)
        }
        val instruction = (ReplacementInstructionParser.parseFields("26", "97")
            as InstructionParseResult.Success).instruction
        val resolved = resolveReplacementInstruction(instruction, hints)
        assertEquals(2, resolved.candidateGroups.size)
        assertEquals(listOf("26", "26"), resolved.candidateGroups.map { group ->
            group.joinToString("") { it.text }
        })
        assertEquals(4, resolved.candidates.size)
    }

    @Test
    fun acceptsEqualLengthMultiCharacterReceiptAmountReplacement() {
        val instruction = successful("把460000.00改成123456.78")
        assertEquals("460000.00", instruction.sourceText)
        assertEquals("123456.78", instruction.replacementText)
        assertEquals(9, ReplacementInstructionParser.graphemes(instruction.sourceText).size)
        assertEquals(9, ReplacementInstructionParser.graphemes(instruction.replacementText).size)
    }

    @Test
    fun resolvesAndMapsAnEntireContinuousReceiptAmount() {
        val source = listOf("4", "6", "0", "0", "0", "0", ".", "0", "0")
        val hints = source.mapIndexed { index, glyph ->
            hint(100 + index, glyph, "应付金额460000.00", 0.20f + index * 0.012f)
        } + hint(200, "0", "商品编号：0", 0.90f).copy(normalizedCenterY = 0.65f)

        val instruction = successful("把460000.00改成123456.78")
        val resolved = resolveReplacementInstruction(instruction, hints)
        assertEquals(1, resolved.matchCount)
        assertEquals(source, resolved.candidates.map { it.text })
        assertEquals((100..108).toSet(), resolved.initialSelectionIds)
        assertEquals(
            listOf("1", "2", "3", "4", "5", "6", ".", "7", "8"),
            mapReplacementTextToSelection(instruction, resolved.candidates),
        )
        val changed = mapChangedGlyphsToReplacement(instruction, resolved.candidates)
        assertEquals("Unchanged decimal point must stay untouched", 8, changed.size)
        assertTrue(changed.none { it.first.text == "." })
    }

    @Test
    fun mapsSlightlyTiltedDateSequenceLeftToRight() {
        val instruction = (ReplacementInstructionParser.parseFields("2026", "1359")
            as InstructionParseResult.Success).instruction
        val hints = listOf(
            hint(1, "2", "水印 2026", 0.20f).copy(normalizedCenterY = 0.503f),
            hint(2, "0", "水印 2026", 0.30f).copy(normalizedCenterY = 0.507f),
            hint(3, "2", "水印 2026", 0.40f).copy(normalizedCenterY = 0.500f),
            hint(4, "6", "水印 2026", 0.50f).copy(normalizedCenterY = 0.504f),
        )

        val resolved = resolveReplacementInstruction(instruction, hints)
        assertEquals(1, resolved.matchCount)
        assertEquals("2026", resolved.candidateGroups.single().joinToString("") { it.text })
        assertEquals(
            listOf("1", "3", "5", "9"),
            mapReplacementTextToSelection(instruction, resolved.candidates.reversed()),
        )
        assertEquals(
            listOf(1, 2, 3, 4),
            mapChangedGlyphsToReplacement(instruction, resolved.candidates.reversed()).map { it.first.id },
        )
    }

    @Test
    fun rejectsDifferentSourceAndReplacementCharacterCounts() {
        assertTrue(
            ReplacementInstructionParser.parse("把金额中的460000.00改成1234567.89")
                is InstructionParseResult.Error
        )
    }

    @Test
    fun rejectsPartialOrOutOfOrderMultiCharacterSelection() {
        val instruction = successful("把460000.00改成123456.78")
        val hints = listOf(
            hint(1, "4", "金额460000.00", 0.20f),
            hint(2, "6", "金额460000.00", 0.22f),
            hint(3, "0", "金额460000.00", 0.24f),
        )
        val failure = runCatching {
            mapReplacementTextToSelection(instruction, hints)
        }.exceptionOrNull()
        assertTrue(failure is IllegalArgumentException)
    }

    private fun successful(command: String): ReplacementInstruction =
        (ReplacementInstructionParser.parse(command) as InstructionParseResult.Success).instruction

    private fun hint(id: Int, text: String, context: String, x: Float) =
        VisualCharacterHint(
            id = id,
            text = text,
            normalizedCenterX = x,
            normalizedCenterY = 0.5f,
            confidence = 0.99f,
            context = context,
            regionId = 1,
        )


    @Test
    fun separateLabelAndAmountRegionsShareSemanticRowContext() {
        val labelRegion = OcrTextRegion(
            id = 1,
            text = "合计金额",
            left = 8f,
            top = 10f,
            right = 45f,
            bottom = 22f,
        )
        val amountCharacter = OcrCharacterRegion(
            id = 2,
            text = "5",
            quadrilateral = listOf(
                androidx.compose.ui.geometry.Offset(72f, 10f),
                androidx.compose.ui.geometry.Offset(80f, 10f),
                androidx.compose.ui.geometry.Offset(80f, 22f),
                androidx.compose.ui.geometry.Offset(72f, 22f),
            ),
            confidence = 0.99f,
            isVertical = false,
            regionId = 3,
        )
        val amountRegion = OcrTextRegion(
            id = 3,
            text = "5.00",
            left = 72f,
            top = 10f,
            right = 105f,
            bottom = 22f,
            characters = listOf(amountCharacter),
        )
        val hints = buildVisualCharacterHints(
            regions = listOf(labelRegion, amountRegion),
            imageWidth = 120,
            imageHeight = 40,
        )
        val hint = hints.single { it.id == 2 }
        assertTrue("Separate text boxes on one row must share semantic context: \${hint.context}",
            hint.context.contains("合计金额"))
        val instruction = successful("把合计金额里的5改成7")
        val resolved = resolveReplacementInstruction(instruction, hints)
        assertEquals(listOf(2), resolved.candidates.map { it.id })
    }
}
