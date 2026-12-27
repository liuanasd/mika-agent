package com.wangzan101.mika.cloud

import com.wangzan101.mika.ui.components.FramePacingPolicy
import com.wangzan101.mika.ui.components.PacingSignals
import com.wangzan101.mika.ui.components.PacingWorkload

/** Pure, fail-closed gates, shared by planning and the local island renderer. */
internal object SecondaryPolicy {
    fun available(enabled: Boolean, sdk: Int, hasIsland: Boolean, pairedOrShizuku: Boolean,
                  paused: Boolean, rooted: Boolean, uid: Int?, unlocked: Boolean): Boolean =
        enabled && sdk >= 34 && hasIsland && pairedOrShizuku && !paused && !rooted && uid == 2000 && unlocked

    /** STEAL_TOP_FOCUS_DISABLED keeps global focus on the main display, so a bound
     * secondary window may be neither globally focused nor active. Accept that sole
     * window unless another window on the same display already holds focus. */
    fun secondaryWindowAdmissible(focused: Boolean, active: Boolean, displayHasFocusedWindow: Boolean): Boolean =
        focused || active || !displayHasFocusedWindow

    /** Some OEMs report a fullscreen VirtualDisplay window in a shifted screen
     * space. Size must still match the secondary output; a smaller dialog does not. */
    fun secondaryWindowFillsDisplay(left: Int, top: Int, right: Int, bottom: Int, width: Int, height: Int): Boolean =
        width > 0 && height > 0 && right - left == width && bottom - top == height

    /** Portrait islands letterbox landscape games into a thin strip. Swap the
     * already-scaled island edges so those activities can fill the secondary display. */
    fun islandOutputSize(width: Int, height: Int, landscape: Boolean): Pair<Int, Int> {
        if (width <= 0 || height <= 0) return width to height
        val short = minOf(width, height)
        val long = maxOf(width, height)
        return if (landscape) long to short else short to long
    }

    /** Landscape games may report swapped or letterboxed bounds on a portrait island.
     * Size must still cover the secondary output; a smaller dialog does not. */
    fun secondaryWindowCoversDisplay(left: Int, top: Int, right: Int, bottom: Int, width: Int, height: Int): Boolean {
        if (secondaryWindowFillsDisplay(left, top, right, bottom, width, height)) return true
        if (secondaryWindowFillsDisplay(left, top, right, bottom, height, width)) return true
        val winW = right - left
        val winH = bottom - top
        if (winW <= 0 || winH <= 0 || width <= 0 || height <= 0) return false
        val coveredW = minOf(right, width) - maxOf(left, 0)
        val coveredH = minOf(bottom, height) - maxOf(top, 0)
        if (coveredW <= 0 || coveredH <= 0) {
            // Shifted OEM origins still count when the reported size covers the island.
            return winW >= width && winH >= height || winW >= height && winH >= width
        }
        val displayArea = width.toLong() * height
        return coveredW.toLong() * coveredH * 100 >= displayArea * 85
    }

    /** A landscape game on a portrait island reports a wide, short strip. */
    fun landscapeLetterboxed(winW: Int, winH: Int, displayW: Int, displayH: Int): Boolean {
        if (winW <= 0 || winH <= 0 || displayW <= 0 || displayH <= 0) return false
        if (displayW >= displayH) return false
        return winW > winH && winW * 100 >= displayW * 85 && winH * 100 < displayH * 50
    }

    /** Island overlay, IME, or empty Display 0 focus must not drop a bound game.
     * A focused application window on the main display still counts as primary. */
    fun islandKeepsPrimaryFocus(applicationWindowFocused: Boolean, anyWindowFocused: Boolean): Boolean {
        if (applicationWindowFocused) return true
        if (!anyWindowFocused) return true
        // Overlay / IME / system chrome holding Display 0 focus is not a takeover.
        return !applicationWindowFocused && anyWindowFocused
    }

    /** Main-display games can rotate faster than accessibility focus. Accept the
     * remaining application window when it still occupies the visible panel. */
    fun mainWindowCoversDisplay(left: Int, top: Int, right: Int, bottom: Int, width: Int, height: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        val coveredW = minOf(right, width) - maxOf(left, 0)
        val coveredH = minOf(bottom, height) - maxOf(top, 0)
        if (coveredW <= 0 || coveredH <= 0) return false
        val displayArea = width.toLong() * height
        return coveredW.toLong() * coveredH * 100 >= displayArea * 40
    }

    // This is a budget for the local preview, not an assertion about panel speed.
    fun previewHz(expanded: Boolean, recentAction: Boolean, constrained: Boolean): Int {
        val workload = when {
            !expanded -> PacingWorkload.IDLE
            recentAction -> PacingWorkload.STREAMING
            else -> PacingWorkload.AMBIENT
        }
        // Keep the more conservative side-preview cap, never the producer rate.
        val cap = if (constrained) 5 else if (recentAction) 30 else 8
        return minOf(cap, FramePacingPolicy.targetFps(
            PacingSignals(workload, powerSave = constrained), panelHz = 30f,
        ))
    }

    /** Driven exclusively by actual producer callbacks. Keep the original phase rather than
     * rounding 33.33 ms up on each callback (34 ms can select only every third 60 Hz frame).
     * Drop missed slots after a stall; never schedule a timer or a catch-up burst. */
    class PreviewCadence {
        private var current = 0
        private var nextNs = 0L
        fun reset() { current = 0; nextNs = 0L }
        fun due(nowNs: Long, hz: Int): Boolean {
            if (hz <= 0) { reset(); return false }
            val periodNs = 1_000_000_000L / hz
            if (hz == current && nowNs < nextNs - 500_000L) return false
            nextNs = if (current != hz || nowNs - nextNs >= periodNs / 2)
                nowNs + periodNs else nextNs + periodNs
            current = hz
            return true
        }
    }

    /** Serialized by the output's monitor. A content change invalidates a frame, but
     * must not cancel the pending Binder installation of a freshly opened surface. */
    class PreviewLease {
        class Binding
        class Frame
        private var binding: Binding? = null
        var frame: Frame? = null
            private set

        fun begin(): Binding = Binding().also { binding = it; frame = null }
        fun owns(ticket: Binding) = binding === ticket
        fun installed(ticket: Binding) {
            if (owns(ticket)) frame = Frame()
        }
        fun invalidate() {
            if (frame != null) frame = Frame()
        }
        fun detach() {
            binding = null
            frame = null
        }
    }

    /** Coalesce bursts without losing the final window change between the last
     * check and releasing the worker. No frame data or accessibility events are kept. */
    class InspectionGate {
        private var running = false
        private var again = false

        @Synchronized fun request(): Boolean {
            if (running) { again = true; return false }
            running = true
            return true
        }

        @Synchronized fun next(): Boolean {
            if (again) { again = false; return true }
            running = false
            return false
        }
    }

    enum class Handoff { NOT_BOUND, UNCONFIRMED, CONFIRMED }

    /** The helper can acknowledge a move before Android changes the foreground task.
     * Never select a replacement task, even if it belongs to the same package. */
    fun handoff(display: Int, task: Int?, topForTarget: (Int) -> Int?, move: (Int) -> Boolean): Handoff {
        if (display <= 0 || task == null || task <= 0) return Handoff.NOT_BOUND
        return try {
            when {
                topForTarget(display) != task -> Handoff.NOT_BOUND
                !move(task) || topForTarget(0) != task -> Handoff.UNCONFIRMED
                else -> Handoff.CONFIRMED
            }
        } catch (_: Exception) {
            Handoff.UNCONFIRMED
        }
    }

    data class Proof(
        val display: Int, val task: Int, val window: Int, val epoch: Long,
        val focused: Boolean, val primaryFocused: Boolean, val exclusive: Boolean, val bound: Boolean,
        val publicTree: Boolean,
    ) {
        fun admissible(): Boolean = display > 0 && task > 0 && window >= 0 && focused && primaryFocused &&
            exclusive && bound && publicTree
    }

    /** Both proofs must belong to the same enrollment, target and accessibility epoch.
     * Frames queued before the preview was explicitly opened are never presented. */
    fun show(before: Proof?, after: Proof?, openedAtNs: Long, frameNs: Long, nowNs: Long): Boolean =
        before != null && before.admissible() && before == after && openedAtNs > 0 && frameNs >= openedAtNs &&
            frameNs <= nowNs && nowNs - frameNs <= 250_000_000L
}
