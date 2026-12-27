package com.wangzan101.mika.cloud

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.cap.phone.a11y.OverlayExclusion
import com.wangzan101.mika.capsule.ControlBorder
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream

/** Only for the single, locally rendered baseline JPEG from Bitmap.compress.
 * Android encoders may append APP segments (e.g. ICC profiles). The Relay
 * rejects metadata. Strip it on the phone without retaining a second frame. */
internal object VisualJpeg {
    const val MAX_BYTES = 80 * 1024

    private val mainCapture = Mutex()

    internal fun hideDuringCapture(accessibility: Boolean, banner: Boolean) = accessibility || banner

    // Shell captures the whole display even on Android 14+, unlike window capture.
    suspend fun captureMain(shell: IMikaShell): ByteArray? = mainCapture.withLock {
        // The island has its own secure layer. Keep it attached while the
        // helper encodes the display, unless a legacy banner must be excluded.
        val hide = hideDuringCapture(ScreenAccessibility.instance.value != null,
            !OverlayExclusion.currentRect().isEmpty)
        val overlay = OverlayExclusion.temporaryHideOverlay
        try {
            if (hide) withContext(Dispatchers.Main.immediate) {
                overlay?.invoke(true)
                ControlBorder.setCaptureHidden(true)
            }
            if (hide) delay(64)
            repeat(2) { attempt ->
                val raw = shell.captureMainScreen() ?: return@withLock null
                val frame = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return@withLock null
                val black = try { isBlack(frame) } finally { frame.recycle() }
                if (!black) return@withLock raw
                raw.fill(0)
                android.util.Log.w("MikaCapture", "main_black attempt=${attempt + 1}")
                if (attempt == 0) delay(160)
            }
            null
        } finally {
            if (hide) withContext(NonCancellable + Dispatchers.Main.immediate) {
                ControlBorder.setCaptureHidden(false)
                overlay?.invoke(false)
            }
        }
    }

    internal fun blackRow(row: IntArray): Boolean =
        row.all { (it and 0x00f8f8f8) == 0 }

    private fun isBlack(frame: Bitmap): Boolean {
        // A narrow decorative edge must not turn an otherwise black frame into evidence.
        val edge = if (ControlBorder.visible) minOf(16, minOf(frame.width, frame.height) / 12) else 0
        val row = IntArray(frame.width - 2 * edge)
        for (y in edge until frame.height - edge) {
            frame.getPixels(row, 0, row.size, edge, y, row.size, 1)
            if (!blackRow(row)) return false
        }
        return true
    }

    fun stripMetadata(bytes: ByteArray): Int? {
        fun octet(i: Int) = bytes[i].toInt() and 255
        if (bytes.size < 6 || octet(0) != 0xff || octet(1) != 0xd8) return null
        var read = 2
        var write = 2
        var baseline = false
        while (read + 4 <= bytes.size) {
            if (octet(read) != 0xff) return null
            val marker = octet(read + 1)
            val length = (octet(read + 2) shl 8) or octet(read + 3)
            val end = read + 2 + length
            if (length < 2 || end > bytes.size) return null
            when (marker) {
                in 0xe0..0xef, 0xfe -> {
                    read = end
                    continue
                }
                0xc0 -> {
                    if (baseline || length < 11) return null
                    baseline = true
                }
                0xc4, 0xdb, 0xdd -> Unit // Huffman, quantization and restart tables.
                0xda -> {
                    if (!baseline || length < 8 || end >= bytes.size - 2) return null
                    // A single scan may contain stuffed bytes and restart markers only.
                    var i = end
                    while (i < bytes.size - 2) {
                        if (octet(i++) != 0xff) continue
                        if (i >= bytes.size - 2) return null
                        val code = octet(i++)
                        if (code != 0 && code !in 0xd0..0xd7) return null
                    }
                    if (octet(i) != 0xff || octet(i + 1) != 0xd9) return null
                    bytes.copyInto(bytes, write, read)
                    val size = write + bytes.size - read
                    bytes.fill(0, size)
                    return size
                }
                else -> return null
            }
            bytes.copyInto(bytes, write, read, end)
            write += end - read
            read = end
        }
        return null
    }

    // The Relay validates dimensions independently of byte count, even for a flat loading screen.
    internal fun uploadScale(width: Int, height: Int): Float {
        require(width > 0 && height > 0)
        return minOf(1f, V33VisualPolicy.MAX_SHORT.toFloat() / minOf(width, height),
            2048f / maxOf(width, height))
    }

    /** v4.4 C08-1: encode a privacy-safe frame to a baseline JPEG bounded by maxBytes
     * (default 80 KiB). Scales down and lowers quality until it fits; every temporary
     * Bitmap copy is recycled in finally so native memory never leaks. The caller
     * retains ownership of [source]; it is never recycled or mutated here. */
    fun encodeBounded(source: Bitmap, maxBytes: Int = MAX_BYTES): ByteArray? {
        require(maxBytes in 1..MAX_BYTES)
        if (isBlack(source)) return null
        val initial = uploadScale(source.width, source.height)
        var scale = initial
        while (scale >= initial * 0.2f) {
            val w = maxOf(1, (source.width * scale).toInt())
            val h = maxOf(1, (source.height * scale).toInt())
            val scaled = if (scale == 1.0f) source else Bitmap.createScaledBitmap(source, w, h, true)
            val owned = scaled !== source
            try {
                val stream = object : ByteArrayOutputStream() {
                    fun scrub() { buf.fill(0); reset() }
                }
                for (quality in listOf(76, 60, 42, 28)) {
                    try {
                        if (!scaled.compress(Bitmap.CompressFormat.JPEG, quality, stream)) continue
                        val encoded = stream.toByteArray()
                        try {
                            val length = stripMetadata(encoded) ?: return null
                            if (length > maxBytes) continue
                            return encoded.copyOf(length)
                        } finally { encoded.fill(0) }
                    } finally { stream.scrub() }
                }
            } finally {
                if (owned && !scaled.isRecycled) scaled.recycle()
            }
            scale *= 0.75f
        }
        return null
    }

}
