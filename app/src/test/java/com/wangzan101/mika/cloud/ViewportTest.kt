package com.wangzan101.mika.cloud

import org.junit.Assert.*
import org.junit.Test

class ViewportTest {
    @Test fun fullLandscapeUsesTheCapturedWindow() {
        val inset = V33VisualWindow.insetWindow(36, 3200, 1440, true)
        val x = if (inset) 114 else 0
        val y = if (inset) 144 else 0
        assertEquals(52, V33PlanGesture.mapNormAxis(36, y, 1440 - y))
        assertEquals(2714, V33PlanGesture.mapNormAxis(848, x, 3200 - x))
        assertFalse(V33VisualWindow.insetWindow(34, 1280, 720, true))
    }

    @Test fun keepInsetsOnLegacyScreensPortraitAndMultiWindow() {
        assertTrue(V33VisualWindow.insetWindow(33, 3200, 1440, true))
        assertTrue(V33VisualWindow.insetWindow(36, 1440, 3200, true))
        assertTrue(V33VisualWindow.insetWindow(36, 3200, 1440, false))
    }
}
