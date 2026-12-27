package com.wangzan101.mika.cloud

import org.junit.Assert.*
import org.junit.Test

class ResultFrameTest {
    @Test fun shellBoundsAreNotTextEvidence() {
        for (display in listOf(0, 56)) {
            val frame = PlanFrame("test.app", "1", "shell", 1, 1L, emptyList(), id = "test",
                boundDisplay = display, visualGate = VisualGate.ELIGIBLE)
            assertTrue(frame.needsResultText())
            assertTrue(frame.verificationLabels().isEmpty())
        }
    }

    @Test fun skipWhenBlockedOrEvidenceAlreadyPresent() {
        assertFalse(needsResultText(false, false, true, false))
        assertFalse(needsResultText(true, true, true, false))
        assertFalse(needsResultText(true, false, false, false))
        assertFalse(needsResultText(true, false, true, true))
    }
}
