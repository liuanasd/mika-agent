package com.wangzan101.mika.cloud

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VisualJpegTest {
    @Test fun rejectBlackRegardlessOfAlphaAndCompressionNoise() {
        assertTrue(VisualJpeg.blackRow(intArrayOf(0, 0xff000000.toInt(), 0xff070707.toInt())))
    }

    @Test fun preserveDarkFramesWithLocalColor() {
        for (channel in listOf(8, 8 shl 8, 8 shl 16)) {
            val row = IntArray(1440)
            row[row.lastIndex] = channel
            assertEquals(false, VisualJpeg.blackRow(row))
        }
    }

    @Test fun boundBothEdgesBeforeCheckingByteCount() {
        fun size(w: Int, h: Int): Pair<Int, Int> {
            val s = VisualJpeg.uploadScale(w, h)
            return (w * s).toInt() to (h * s).toInt()
        }
        assertEquals(1600 to 720, size(3200, 1440))
        assertEquals(720 to 1600, size(1440, 3200))
        assertEquals(720 to 720, size(1080, 1080))
        assertEquals(2048 to 256, size(8192, 1024))
        assertEquals(1440 to 648, size(1440, 648))
        assertEquals(720 to 2048, size(720, 2048))
    }

    @Test(expected = IllegalArgumentException::class)
    fun invalidDimensionsCannotBeOffered() { VisualJpeg.uploadScale(0, 720) }

    private fun octets(vararg values: Int) = ByteArray(values.size) { values[it].toByte() }
    private val start = octets(255, 216)
    private val frame = octets(255, 192, 0, 11, 8, 0, 16, 0, 16, 1, 1, 17, 0)
    private val scan = octets(255, 218, 0, 8, 1, 1, 0, 0, 63, 0)
    private val data = octets(2, 255, 0, 3, 255, 208, 4, 255, 217)

    @Test fun stripsOnlyMetadataAndScrubsUnusedTail() {
        val public = start + frame + scan + data
        for (marker in (0xe0..0xef) + 0xfe) {
            val metadata = octets(255, marker, 0, 6, 90, 255, 217, 35)
            val encoded = start + metadata + frame + metadata + scan + data
            assertEquals(public.size, VisualJpeg.stripMetadata(encoded))
            assertArrayEquals(public, encoded.copyOf(public.size))
            assertTrue(encoded.drop(public.size).all { it.toInt() == 0 })
        }
        assertEquals(public.size, VisualJpeg.stripMetadata(public))
    }

    @Test fun rejectsTruncationExtraImagesAndMetadataInsideScan() {
        val head = start + frame + scan
        val complete = head + data
        for (size in complete.indices) assertNull(VisualJpeg.stripMetadata(complete.copyOf(size)))
        assertNull(VisualJpeg.stripMetadata(complete + complete))
        assertNull(VisualJpeg.stripMetadata(start + octets(255, 225, 255, 250) + frame + scan + data))
        assertNull(VisualJpeg.stripMetadata(head + octets(1, 255, 226, 0, 2) + data))
        assertNull(VisualJpeg.stripMetadata(start + scan + data))
    }
}
