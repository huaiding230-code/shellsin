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
    fun rejectsAmbiguousMultiCharacterSourceOrReplacement() {
        assertTrue(
            ReplacementInstructionParser.parse("把金额中的55改成7")
                is InstructionParseResult.Error
        )
        assertTrue(
            ReplacementInstructionParser.parse("把金额中的5改成77")
                is InstructionParseResult.Error
        )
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
