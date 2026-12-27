package com.wangzan101.mika.cloud

import com.wangzan101.mika.cap.phone.a11y.TouchRoutePolicy
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class TapPrecisionTest {
    @Test fun landscapeDwellRespectsRouteFloor() {
        val floor = TouchRoutePolicy.MIN_GAME_PRESS_MS
        for (enabled in listOf(true, false)) {
            repeat(32) {
                assertEquals(floor, AntiBanController.randomTapDwellMs(enabled, floor, Random(it)))
            }
        }
    }

    @Test fun nearEdgeVisualPointDoesNotShiftOrScaleTwice() {
        for ((width, height, px, py) in listOf(
            listOf(3200, 1440, 2714, 50), listOf(2400, 1080, 2035, 38), listOf(1440, 648, 1221, 23)
        )) {
            val x = V33PlanGesture.mapNormAxis(848, 0, width)
            val y = V33PlanGesture.mapNormAxis(35, 0, height)
            assertEquals(px to py, AntiBanController.gaussianPointInBounds(
                x, y, 0, 0, width, height, enabled = true,
            ))
        }
    }

    @Test fun isolatedGlyphRecentersEdgeButNotOutsideOrBetweenIcons() {
        val pixels = IntArray(56 * 56)
        for (y in 15..28) for (x in 24..43) {
            if (y != 21 || x % 2 == 0) pixels[y * 56 + x] = 0xffcccccc.toInt()
        }
        for (y in 10..16) for (x in 43..49) pixels[y * 56 + x] = 0xffff3333.toInt()
        fun center(x: Int, y: Int) = IconCenter.locate(pixels.copyOf(), 56, 56, x, y, 28)
        assertEquals(34 to 22, center(28, 14))
        assertEquals(34 to 22, center(33, 20))
        assertNull(center(28, 12))
        assertNull(center(49, 12))
        for (y in 15..28) for (x in 7..22) pixels[y * 56 + x] = -1
        assertNull(center(23, 19))
        pixels.fill(-1)
        assertNull(center(25, 24))
        pixels.fill(0)
        assertNull(center(25, 24))
    }
}
