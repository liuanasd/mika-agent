package com.wangzan101.mika.cloud

import android.graphics.BitmapFactory
import android.graphics.Rect
import android.util.Base64
import java.lang.ref.WeakReference
import kotlin.math.abs
import kotlin.math.roundToInt

/** Only the image already retained by the planner for this exact frame can refine a visual tap. */
internal object IconCenter {
    private class Sample(frame: PlanFrame, jpeg: String) {
        val source = WeakReference(frame)
        val data = WeakReference(jpeg)
    }
    @Volatile private var last: Sample? = null

    fun remember(frame: PlanFrame, jpeg: String) {
        val prev = last
        if (prev == null || prev.source.get() !== frame || prev.data.get() == null) last = Sample(frame, jpeg)
    }

    fun point(frame: PlanFrame, bounds: Rect, x: Int, y: Int): Pair<Int, Int>? {
        val sample = last ?: return null
        if (sample.source.get() !== frame || bounds.width() <= bounds.height() || bounds.height() <= 0) return null
        val data = sample.data.get() ?: return null
        if (minOf(y - bounds.top, bounds.bottom - y) > bounds.height() / 6) return null
        val bytes = Base64.decode(data, Base64.NO_WRAP)
        val bmp = try { BitmapFactory.decodeByteArray(bytes, 0, bytes.size) } finally { bytes.fill(0) } ?: return null
        try {
            val sx = bmp.width.toDouble() / bounds.width()
            val sy = bmp.height.toDouble() / bounds.height()
            if (abs(sx / sy - 1.0) > 0.01) return null
            val px = ((x - bounds.left) * sx).roundToInt()
            val py = ((y - bounds.top) * sy).roundToInt()
            val r = (bmp.height / 17).coerceIn(14, 64)
            val left = (px - r).coerceAtLeast(0)
            val top = (py - r).coerceAtLeast(0)
            val w = minOf(px + r + 1, bmp.width) - left
            val h = minOf(py + r + 1, bmp.height) - top
            if (w < r || h < r) return null
            val pixels = IntArray(w * h)
            bmp.getPixels(pixels, 0, w, left, top, w, h)
            val (cx, cy) = locate(pixels, w, h, px - left, py - top, r) ?: return null
            return (bounds.left + ((cx + left) / sx).roundToInt()) to
                (bounds.top + ((cy + top) / sy).roundToInt())
        } finally { bmp.recycle() }
    }

    // A compact light glyph must be isolated on all four sides. Ignore colored badges and sparse text.
    fun locate(pixels: IntArray, w: Int, h: Int, x: Int, y: Int, radius: Int): Pair<Int, Int>? {
        val cols = IntArray(w)
        val rows = IntArray(h)
        for (i in pixels.indices) {
            val p = pixels[i]
            val r = p ushr 16 and 255
            val g = p ushr 8 and 255
            val b = p and 255
            if (minOf(r, g, b) >= 142 && maxOf(r, g, b) - minOf(r, g, b) <= 54) {
                pixels[i] = 1
                cols[i % w]++
                rows[i / w]++
            } else pixels[i] = 0
        }
        val threshold = maxOf(2, radius / 9)
        fun extent(counts: IntArray, anchor: Int): IntRange? {
            if (anchor !in 2 until counts.size - 2) return null
            val seed = (anchor - 1..anchor + 1).firstOrNull { counts[it] >= threshold } ?: return null
            var lo = seed
            var hi = seed
            while (lo > 0 && counts[lo - 1] >= threshold) lo--
            while (hi < counts.lastIndex && counts[hi + 1] >= threshold) hi++
            if (lo < 2 || hi >= counts.size - 2 || hi - lo !in radius / 4..radius ||
                counts[lo - 2] >= threshold || counts[hi + 2] >= threshold) return null
            return lo..hi
        }
        val a = extent(cols, x) ?: return null
        val b = extent(rows, y) ?: return null
        val width = a.last - a.first + 1
        val height = b.last - b.first + 1
        if (width.toDouble() / height !in 0.8..1.8) return null
        val density = b.sumOf { row -> a.sumOf { col -> pixels[row * w + col] } }.toDouble() / (width * height)
        if (density !in 0.54..0.96) return null
        return (a.first + a.last + 1) / 2 to (b.first + b.last + 1) / 2
    }
}
