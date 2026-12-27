package com.wangzan101.mika.cloud

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull

internal object DisplayRecovery {
    // Some renderers request rotation only after startup and declare no game category.
    fun handlesRuntimeLayout(orientation: Int, changes: Int): Boolean {
        val layout = android.content.pm.ActivityInfo.CONFIG_ORIENTATION or
            android.content.pm.ActivityInfo.CONFIG_SCREEN_SIZE or
            android.content.pm.ActivityInfo.CONFIG_SMALLEST_SCREEN_SIZE or
            android.content.pm.ActivityInfo.CONFIG_SCREEN_LAYOUT or
            android.content.pm.ActivityInfo.CONFIG_TOUCHSCREEN
        return orientation == android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED &&
            (changes and layout) == layout && (changes and android.content.pm.ActivityInfo.CONFIG_DENSITY) == 0
    }

    // Four RGBA capture buffers plus copies must fit with room for the target app.
    fun canMatchDisplay(width: Int, height: Int, dpi: Int, available: Long): Boolean =
        width in 320..4096 && height in 320..4096 && dpi in 120..1000 &&
            width.toLong() * height <= 4_608_000L && available >= 2L * 1024 * 1024 * 1024

    // The current Relay uses the same reason for empty output and real human holds.
    fun canReplan(status: PlanStatus, reason: String): Boolean =
        reason == "STALL_NEED_HUMAN" && status.state == "PAUSED_FOR_HUMAN" &&
            !status.unresolved && status.resumeAllowed &&
            status.message == "连续未获得可验证的云端规划，已保留进度且未重复执行。请补充方向或手动处理后继续。"

    // A technical planning failure has no action to confirm. Bound retries per task.
    fun planningResult(status: PlanStatus, reason: String, retries: Int): PlanStatus {
        if (retries < 2 || !canReplan(status, reason)) return status
        val message = "云端规划连续未返回可执行的动作，两次重新规划后仍未恢复。任务未完成。"
        return status.copy(state = "FAILED", stageLabel = "云端规划失败", message = message,
            thoughtSummary = message, modelSummaryStep = 0, resumeAllowed = false)
    }

    fun enterIsland(moved: Boolean, preserve: Boolean, launch: () -> Int): Int =
        if (moved && preserve) 0 else launch()


    // Observe completed steps only. A single fresh decision may supersede a speculative back.
    class EntryHistory {
        private var target: String? = null
        private var last = 0
        private var waits = 0

        @Synchronized fun record(step: Int, tool: String, ok: Boolean, pkg: String?) {
            if (ok && tool == "wait" && target != null && target == pkg && step == last + 1) {
                waits++
            } else {
                target = pkg?.takeIf { ok && tool == "open_app" && it.isNotBlank() }
                waits = 0
            }
            last = step
        }

        @Synchronized fun deferOnce(pkg: String, preserve: Boolean = false): Boolean {
            if (target != pkg || (!preserve && waits < 3)) return false
            target = null
            waits = 0
            return true
        }
    }

    // null means the helper could not answer. Only an empty array proves absence.
    fun settle(
        active: () -> Boolean, locate: () -> IntArray?, top: () -> Int, display: Int,
        reopen: () -> Boolean, sleep: () -> Unit,
    ): Int? {
        if (display <= 0) return null
        var empty = 0
        var launched = false
        var previous: Int? = null
        repeat(22) {
            if (!active()) return null
            val pair = locate() ?: return null
            val foreground = top()
            when {
                pair.isEmpty() && foreground < 0 -> {
                    previous = null
                    if (++empty == 3 && !launched) {
                        if (!active() || locate()?.isEmpty() != true || top() >= 0 || !reopen()) return null
                        launched = true
                    }
                }
                pair.size == 2 && pair[1] == display && pair[0] > 0 -> {
                    empty = 0
                    if (foreground == pair[0] && previous == foreground && active()) return foreground
                    previous = foreground.takeIf { it == pair[0] }
                }
                else -> return null
            }
            sleep()
        }
        return null
    }

    suspend fun cancelAndCheck(cancel: suspend () -> String, status: suspend () -> String): String? {
        suspend fun attempt(ms: Long, request: suspend () -> String) = withTimeoutOrNull(ms) {
            try { request() } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
        }
        val response = attempt(4_000, cancel)
        if (response != null && response != "RUNNING" && response != "PAUSED_FOR_HUMAN") return response
        val observed = attempt(2_500, status)
        return if (observed == "RUNNING" || observed == "PAUSED_FOR_HUMAN") attempt(3_000, cancel) else observed
    }
}
