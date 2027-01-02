package dev.shell.photoeditor.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class LocalVectorGlyphCalibrationTest {
    @Test
    fun firstDeviceFailureSeparatesCapHeightFromDescenderBottom() {
        val targetTop = 3834.3123f
        val targetCapHeight = 100.83862f
        val baseline = targetTop + targetCapHeight
        val step = calculateLocalVectorGlyphCalibrationStep(
            targetCapHeightPx = targetCapHeight,
            measuredTopProjectionPx = 3848.1619f,
            baselineProjectionPx = baseline,
            targetBottomProjectionPx = 3948.9487f,
            measuredBottomProjectionPx = 3936.5964f,
            normalizedCapHeight = 0.96f,
            localYProjectionFactor = 0.999f,
        )

        assertEquals(86.9890f, step.actualCapHeightPx, 0.002f)
        assertEquals(13.8496f, step.capHeightErrorPx, 0.002f)
        assertEquals(12.3523f, step.bottomErrorPx, 0.002f)
        assertEquals(
            step.capHeightErrorPx,
            step.pathHeightAdjustmentPx * 0.96f * 0.999f,
            0.001f,
        )
        assertEquals(
            step.bottomErrorPx,
            step.baselineShiftAdjustmentPx * 0.999f,
            0.001f,
        )
    }

    @Test
    fun secondDeviceFailureDoesNotCountDescenderAsCapHeight() {
        val targetTop = 3830.8115f
        val targetCapHeight = 101.22778f
        val baseline = targetTop + targetCapHeight
        val step = calculateLocalVectorGlyphCalibrationStep(
            targetCapHeightPx = targetCapHeight,
            measuredTopProjectionPx = 3841.9292f,
            baselineProjectionPx = baseline,
            targetBottomProjectionPx = 3943.1528f,
            measuredBottomProjectionPx = 3939.8652f,
            normalizedCapHeight = 0.96f,
            localYProjectionFactor = 0.999f,
        )

        assertEquals(90.1101f, step.actualCapHeightPx, 0.002f)
        assertEquals(11.1177f, step.capHeightErrorPx, 0.002f)
        assertEquals(3.2876f, step.bottomErrorPx, 0.002f)
    }

    @Test
    fun convergedCandidateAlwaysReplacesUnconvergedCandidate() {
        assertEquals(
            true,
            shouldSelectLocalVectorGlyphCandidate(
                candidateConverged = true,
                candidateScore = 18f,
                selectedConverged = false,
                selectedScore = 9f,
            ),
        )
    }

    @Test
    fun unconvergedCandidateCannotReplaceConvergedCandidate() {
        assertEquals(
            false,
            shouldSelectLocalVectorGlyphCandidate(
                candidateConverged = false,
                candidateScore = 1f,
                selectedConverged = true,
                selectedScore = 20f,
            ),
        )
    }

    @Test
    fun scoresBreakTiesOnlyWithinTheSameConvergenceState() {
        assertEquals(
            true,
            shouldSelectLocalVectorGlyphCandidate(
                candidateConverged = true,
                candidateScore = 5f,
                selectedConverged = true,
                selectedScore = 8f,
            ),
        )
        assertEquals(
            true,
            shouldSelectLocalVectorGlyphCandidate(
                candidateConverged = false,
                candidateScore = 5f,
                selectedConverged = false,
                selectedScore = 8f,
            ),
        )
    }

    @Test
    fun rejectsAnAxisThatCannotMapCanvasYToTheMeasuredBaseline() {
        assertThrows(IllegalArgumentException::class.java) {
            calculateLocalVectorGlyphCalibrationStep(
                targetCapHeightPx = 100f,
                measuredTopProjectionPx = 10f,
                baselineProjectionPx = 110f,
                targetBottomProjectionPx = 115f,
                measuredBottomProjectionPx = 112f,
                normalizedCapHeight = 0.96f,
                localYProjectionFactor = 0.4f,
            )
        }
    }
}
