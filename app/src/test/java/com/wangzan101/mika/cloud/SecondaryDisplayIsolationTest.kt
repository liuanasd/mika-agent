package com.wangzan101.mika.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SecondaryDisplayIsolationTest {
    @Test
    fun rejectsMainDisplayLeakage() {
        assertTrue(SecondaryGuard.verifyActionDisplay(2, 2))
        assertFalse(SecondaryGuard.verifyActionDisplay(2, 0))
        assertFalse(SecondaryGuard.verifyActionDisplay(0, 0))
        assertFalse(SecondaryGuard.verifyActionDisplay(2, 3))
        assertFalse(SecondaryGuard.verifyActionDisplay(-1, -1))
    }

    @Test
    fun reportsUnsupportedHonestyWithoutFaking() {
        fun held(expected: String, result: SecondarySupportResult) {
            val unsupported = result as SecondarySupportResult.Unsupported
            assertEquals("UNSUPPORTED_SECONDARY_DISPLAY", unsupported.status)
            assertEquals(expected, unsupported.code)
            val halt = unsupported.hold()
            assertEquals("NATIVE_HOLD", halt.reason)
            assertEquals("HELD", halt.verdict)
            assertEquals(unsupported.fallbackHint, halt.userMessage)
            assertTrue(halt.userMessage.contains("点继续可改用主屏"))
        }

        for (sdk in 29..33) held("SDK_TOO_OLD", SecondaryGuard.checkSupport(sdk, true))
        held("SHELL_HELPER_UNAVAILABLE", SecondaryGuard.checkSupport(34, false))
        held("ROM_UNSUPPORTED", SecondaryGuard.checkSupport(34, true, supportsActivities = false))
        held("ROM_UNCONFIRMED", SecondaryGuard.checkSupport(34, true, supportsActivities = null))
        held("ISLAND_DISABLED", SecondaryGuard.checkSupport(36, true, islandEnabled = false))
        assertTrue(SecondaryGuard.checkSupport(34, true) is SecondarySupportResult.Supported)
        assertTrue(SecondaryGuard.checkSupport(36, true) is SecondarySupportResult.Supported)

        // The probe can pass and the subsequent display allocation, launch,
        // or independent focus proof can still fail. None implies main-screen consent.
        held("DISPLAY_UNAVAILABLE", SecondaryGuard.noDisplay)
        held("LAUNCH_DECLINED", SecondaryGuard.declined)
        val uncertain = SecondaryGuard.uncertainLaunch()
        assertEquals("SECONDARY_HANDOFF", uncertain.reason)
        assertEquals("HELD", uncertain.verdict)
        assertFalse(uncertain.userMessage.contains("点继续"))
        held("FOCUS_UNCONFIRMED", SecondaryGuard.noFocus)
    }

    @Test
    fun acceptsUnfocusedSecondaryWindowWhenDisplayDidNotStealFocus() {
        assertTrue(SecondaryPolicy.secondaryWindowAdmissible(focused = true, active = true, displayHasFocusedWindow = true))
        assertTrue(SecondaryPolicy.secondaryWindowAdmissible(focused = false, active = true, displayHasFocusedWindow = false))
        assertTrue(SecondaryPolicy.secondaryWindowAdmissible(focused = false, active = false, displayHasFocusedWindow = false))
        assertFalse(SecondaryPolicy.secondaryWindowAdmissible(focused = false, active = false, displayHasFocusedWindow = true))
    }

    @Test
    fun unfocusedSecondaryProofStaysAdmissibleWhenDisplayDidNotStealFocus() {
        val admitted = SecondaryPolicy.secondaryWindowAdmissible(
            focused = false, active = false, displayHasFocusedWindow = false)
        assertTrue(admitted)
        val proof = SecondaryPolicy.Proof(2, 7, 11, 19, admitted, true, true, true, true)
        assertTrue(proof.admissible())
        assertFalse(proof.copy(focused = false).admissible())
    }

    @Test
    fun acceptsFullscreenSecondaryWindowEvenWhenOriginIsShifted() {
        assertTrue(SecondaryPolicy.secondaryWindowFillsDisplay(0, 0, 648, 1440, 648, 1440))
        assertTrue(SecondaryPolicy.secondaryWindowFillsDisplay(292, 0, 940, 1440, 648, 1440))
        assertFalse(SecondaryPolicy.secondaryWindowFillsDisplay(292, 0, 900, 1440, 648, 1440))
        assertFalse(SecondaryPolicy.secondaryWindowFillsDisplay(0, 0, 648, 1400, 648, 1440))
        assertTrue(SecondaryPolicy.secondaryWindowCoversDisplay(0, 0, 1440, 648, 648, 1440))
        assertTrue(SecondaryPolicy.secondaryWindowCoversDisplay(0, 0, 1080, 720, 1080, 720))
        assertFalse(SecondaryPolicy.secondaryWindowCoversDisplay(80, 80, 400, 400, 648, 1440))
        assertTrue(SecondaryPolicy.mainWindowCoversDisplay(0, 0, 3200, 1440, 1440, 3200))
        assertFalse(SecondaryPolicy.mainWindowCoversDisplay(0, 0, 200, 200, 1440, 3200))
        assertEquals(1440 to 648, SecondaryPolicy.islandOutputSize(648, 1440, landscape = true))
        assertEquals(648 to 1440, SecondaryPolicy.islandOutputSize(648, 1440, landscape = false))
        assertTrue(SecondaryPolicy.landscapeLetterboxed(648, 292, 648, 1440))
        assertFalse(SecondaryPolicy.landscapeLetterboxed(648, 1440, 648, 1440))
        assertFalse(SecondaryPolicy.landscapeLetterboxed(1440, 648, 1440, 648))
        assertEquals(1440 to 648, SecondaryPolicy.islandOutputSize(648, 1440, landscape = true))
    }

    @Test
    fun settingsMenuPasswordLabelDoesNotHoldSecondaryCapture() {
        assertFalse(SecondaryTree.holdsSensitiveSurface(
            challenge = false, sensitive = true, editable = false, focused = false,
            password = false, nodeCount = 40))
        assertTrue(SecondaryTree.holdsSensitiveSurface(
            challenge = false, sensitive = true, editable = true, focused = false,
            password = false, nodeCount = 40))
        assertTrue(SecondaryTree.holdsSensitiveSurface(
            challenge = false, sensitive = true, editable = false, focused = false,
            password = false, nodeCount = 6))
        assertTrue(SecondaryTree.holdsSensitiveSurface(
            challenge = true, sensitive = false, editable = false, focused = false,
            password = false, nodeCount = 40))
        assertTrue(SecondaryTree.holdsSensitiveSurface(
            challenge = false, sensitive = false, editable = false, focused = false,
            password = true, nodeCount = 40))
    }
}
