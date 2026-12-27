package com.wangzan101.mika.cloud

import com.wangzan101.mika.cap.phone.a11y.TouchRoutePolicy
import org.junit.Assert.*
import org.junit.Test

class MainScreenTapTest {
    @Test fun onlyGameDurationOnMainUsesPlatformContact() {
        val dwell = TouchRoutePolicy.MIN_GAME_PRESS_MS
        assertTrue(MainScreenTap.applies(0, dwell))
        assertFalse(MainScreenTap.applies(41, dwell))
        assertFalse(MainScreenTap.applies(-1, dwell))
        assertFalse(MainScreenTap.applies(0, 90))
        assertFalse(MainScreenTap.applies(0, 650))
    }

    @Test fun contactHoldsExactPixelEvenAtTopEdge() {
        assertEquals("input touchscreen -d 0 swipe 2717 53 2717 53 120", MainScreenTap.command(2717, 53, 120))
        assertEquals("input touchscreen -d 0 swipe 0 0 0 0 120", MainScreenTap.command(0, 0, 120))
    }
}
