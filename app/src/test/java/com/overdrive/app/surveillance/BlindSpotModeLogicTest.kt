package com.overdrive.app.surveillance

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class BlindSpotModeLogicTest {

    @Test
    fun resolvesOdFallbackForBlindSpotViews() {
        assertEquals(7, BlindSpotModeLogic.resolveSupportedViewMode(7, true))
        assertEquals(8, BlindSpotModeLogic.resolveSupportedViewMode(8, true))
        assertEquals(4, BlindSpotModeLogic.resolveSupportedViewMode(7, false))
        assertEquals(2, BlindSpotModeLogic.resolveSupportedViewMode(8, false))
        assertEquals(9, BlindSpotModeLogic.resolveSupportedViewMode(9, false))
    }

    @Test
    fun manualSelectableViewsIncludeWheelPresets() {
        for (mode in listOf(1, 2, 3, 4, 7, 8, 9, 10, 11, 12)) {
            assertTrue("expected selectable mode $mode", BlindSpotModeLogic.isSelectableManualView(mode))
        }
        assertFalse(BlindSpotModeLogic.isSelectableManualView(0))
        assertFalse(BlindSpotModeLogic.isSelectableManualView(6))
        assertFalse(BlindSpotModeLogic.isSelectableManualView(13))
    }

    @Test
    fun reverseAutoPrefersRearAtCenterOrUnknown() {
        assertEquals(3, BlindSpotModeLogic.computeReverseAutoView(Double.NaN, 90, 20, 3, true))
        assertEquals(3, BlindSpotModeLogic.computeReverseAutoView(0.0, 90, 20, 7, true))
        assertEquals(3, BlindSpotModeLogic.computeReverseAutoView(69.0, 90, 20, 8, true))
    }

    @Test
    fun reverseAutoSelectsSideWhenThresholdExceeded() {
        assertEquals(7, BlindSpotModeLogic.computeReverseAutoView(-120.0, 90, 20, 3, true))
        assertEquals(8, BlindSpotModeLogic.computeReverseAutoView(120.0, 90, 20, 3, true))
    }

    @Test
    fun reverseAutoFallsBackToPlainSideWithoutOd() {
        assertEquals(4, BlindSpotModeLogic.computeReverseAutoView(-120.0, 90, 20, 3, false))
        assertEquals(2, BlindSpotModeLogic.computeReverseAutoView(120.0, 90, 20, 3, false))
    }

    @Test
    fun reverseAutoKeepsCurrentSideInsideHysteresisBand() {
        assertEquals(7, BlindSpotModeLogic.computeReverseAutoView(-75.0, 90, 20, 7, true))
        assertEquals(8, BlindSpotModeLogic.computeReverseAutoView(75.0, 90, 20, 8, true))
        assertEquals(3, BlindSpotModeLogic.computeReverseAutoView(75.0, 90, 20, 3, true))
    }

    @Test
    fun reverseExitCanResetManualOverride() {
        assertFalse(BlindSpotModeLogic.clearManualOverrideOnReverseExit(true, true))
        assertTrue(BlindSpotModeLogic.clearManualOverrideOnReverseExit(true, false))
        assertFalse(BlindSpotModeLogic.clearManualOverrideOnReverseExit(false, true))
    }
}
