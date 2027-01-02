/*
 * SPDX-License-Identifier: Apache-2.0
 */
package dev.shell.photoeditor.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MicroCalibrationGateTest {
    @Test
    fun watermarkStrictPassAfterThreePhaseTwoTrialsIsAccepted() {
        assertTrue(
            isMicroCalibrationPhaseTwoSatisfied(
                isWatermarkRoute = true,
                initialMax = 0.02,
                finalMax = 0.008290889510590205,
                phaseTwoAttempts = 3,
                adjustmentCount = 3,
                phaseTwoComplete = true,
            )
        )
    }

    @Test
    fun watermarkStrictPassWithoutPhaseTwoTrialsIsAccepted() {
        assertTrue(
            isMicroCalibrationPhaseTwoSatisfied(
                isWatermarkRoute = true,
                initialMax = 0.000984,
                finalMax = 0.000984,
                phaseTwoAttempts = 0,
                adjustmentCount = 0,
                phaseTwoComplete = false,
            )
        )
    }

    @Test
    fun watermarkDoesNotTreatUnrefinedNearStrictTargetAsStrictPass() {
        assertFalse(
            isMicroCalibrationPhaseTwoSatisfied(
                isWatermarkRoute = true,
                initialMax = 0.02,
                finalMax = 0.009,
                phaseTwoAttempts = 0,
                adjustmentCount = 0,
                phaseTwoComplete = false,
            )
        )
    }

    @Test
    fun watermarkRejectsIncompleteOrUnloggedPhaseTwoTrials() {
        assertFalse(
            isMicroCalibrationPhaseTwoSatisfied(
                isWatermarkRoute = true,
                initialMax = 0.02,
                finalMax = 0.008,
                phaseTwoAttempts = 2,
                adjustmentCount = 2,
                phaseTwoComplete = true,
            )
        )
        assertFalse(
            isMicroCalibrationPhaseTwoSatisfied(
                isWatermarkRoute = true,
                initialMax = 0.02,
                finalMax = 0.008,
                phaseTwoAttempts = 3,
                adjustmentCount = 2,
                phaseTwoComplete = true,
            )
        )
        assertFalse(
            isMicroCalibrationPhaseTwoSatisfied(
                isWatermarkRoute = true,
                initialMax = 0.02,
                finalMax = 0.008,
                phaseTwoAttempts = 3,
                adjustmentCount = 3,
                phaseTwoComplete = false,
            )
        )
    }

    @Test
    fun nonWatermarkCompatibilityIsUnchanged() {
        assertTrue(
            isMicroCalibrationPhaseTwoSatisfied(
                isWatermarkRoute = false,
                initialMax = 0.005,
                finalMax = 0.005,
                phaseTwoAttempts = 0,
                adjustmentCount = 0,
                phaseTwoComplete = false,
            )
        )
        assertTrue(
            isMicroCalibrationPhaseTwoSatisfied(
                isWatermarkRoute = false,
                initialMax = 0.005,
                finalMax = 0.02,
                phaseTwoAttempts = 3,
                adjustmentCount = 1,
                phaseTwoComplete = false,
            )
        )
    }
}
