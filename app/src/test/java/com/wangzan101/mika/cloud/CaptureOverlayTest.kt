package com.wangzan101.mika.cloud

import org.junit.Assert.*
import org.junit.Test

class CaptureOverlayTest {
    @Test fun keepShellDecorationsVisible() {
        assertFalse(VisualJpeg.hideDuringCapture(accessibility = false, banner = false))
    }

    @Test fun stillExcludeLegacyBannerAndSecureAccessibilityRim() {
        assertTrue(VisualJpeg.hideDuringCapture(accessibility = false, banner = true))
        assertTrue(VisualJpeg.hideDuringCapture(accessibility = true, banner = false))
        assertTrue(VisualJpeg.hideDuringCapture(accessibility = true, banner = true))
    }
}
