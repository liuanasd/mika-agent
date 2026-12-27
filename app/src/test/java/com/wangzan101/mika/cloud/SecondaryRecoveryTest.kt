package com.wangzan101.mika.cloud

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class SecondaryRecoveryTest {
    @Test fun matchBothDimensionsOnlyWithMemoryHeadroom() {
        val available = 3L shl 30
        assertTrue(DisplayRecovery.canMatchDisplay(3200, 1440, 640, available))
        assertTrue(DisplayRecovery.canMatchDisplay(1440, 3200, 640, available))
        assertFalse(DisplayRecovery.canMatchDisplay(3200, 1440, 640, 1L shl 30))
        assertFalse(DisplayRecovery.canMatchDisplay(4096, 2160, 640, available))
        assertFalse(DisplayRecovery.canMatchDisplay(1080, 2400, 0, available))
    }

    @Test fun recognizeRuntimeOrientationWithoutAssumingEveryUnspecifiedAppIsAGame() {
        assertTrue(DisplayRecovery.handlesRuntimeLayout(-1, 0x40000fff))
        assertFalse(DisplayRecovery.handlesRuntimeLayout(-1, 0))
        assertFalse(DisplayRecovery.handlesRuntimeLayout(1, 0x40000fff))
        assertFalse(DisplayRecovery.handlesRuntimeLayout(-1, 0x40001fff))
    }

    private val noPlan = PlanStatus("t", "s", 9, "PAUSED_FOR_HUMAN",
        "连续未获得可验证的云端规划，已保留进度且未重复执行。请补充方向或手动处理后继续。")

    @Test fun emptyPlanningDoesNotBecomeHumanVerification() {
        for (count in 0..1) assertSame(noPlan, DisplayRecovery.planningResult(noPlan, "STALL_NEED_HUMAN", count))
        val failed = DisplayRecovery.planningResult(noPlan, "STALL_NEED_HUMAN", 2)
        assertEquals("FAILED", failed.state)
        assertFalse(failed.resumeAllowed)
        assertFalse(failed.held)
        assertTrue(failed.message.contains("云端规划"))
        assertEquals(noPlan.taskId, failed.taskId)
        assertEquals(noPlan.step, failed.step)
    }

    @Test fun preserveActualUserHoldsAndUncertainActions() {
        for (state in listOf(noPlan.copy(message = "需要手动验证"), noPlan.copy(unresolved = true),
            noPlan.copy(state = "PAUSED"), noPlan.copy(resumeAllowed = false))) {
            assertSame(state, DisplayRecovery.planningResult(state, "STALL_NEED_HUMAN", 2))
        }
        assertSame(noPlan, DisplayRecovery.planningResult(noPlan, "NEED_HUMAN", 2))
    }

    @Test fun onlyConfirmedEmptyPlanningHoldCanReplan() {
        fun eligible(s: PlanStatus) = DisplayRecovery.canReplan(s, "STALL_NEED_HUMAN")
        assertTrue(eligible(noPlan))
        assertFalse(eligible(noPlan.copy(message = "需要手动验证")))
        assertFalse(eligible(noPlan.copy(unresolved = true)))
        assertFalse(eligible(noPlan.copy(resumeAllowed = false)))
        assertFalse(eligible(noPlan.copy(state = "PAUSED")))
        assertFalse(DisplayRecovery.canReplan(noPlan, "USER_PROHIBITION"))
    }

    @Test fun movedGameIsNotLaunchedAgain() {
        var launches = 0
        fun launch(moved: Boolean, game: Boolean) =
            DisplayRecovery.enterIsland(moved, game) { launches++; 1 }
        assertEquals(0, launch(true, true))
        assertEquals(0, launches)
        assertEquals(1, launch(false, true))
        assertEquals(1, launch(true, false))
        assertEquals(2, launches)
    }

    @Test fun launchWaitBackRequestsOnlyOneNewFrame() {
        val history = DisplayRecovery.EntryHistory()
        history.record(1, "open_app", true, "demo")
        history.record(2, "wait", true, "demo")
        history.record(3, "wait", true, "demo")
        assertFalse(history.deferOnce("demo"))
        history.record(4, "wait", true, "demo")
        assertFalse(history.deferOnce("another"))
        assertTrue(history.deferOnce("demo"))
        assertFalse(history.deferOnce("demo"))
    }

    @Test fun preserveRendererOnFirstBackAfterLaunch() {
        for (waits in 0..3) {
            val history = DisplayRecovery.EntryHistory()
            history.record(1, "open_app", true, "game")
            repeat(waits) { history.record(it + 2, "wait", true, "game") }
            assertFalse(history.deferOnce("other", preserve = true))
            assertTrue(history.deferOnce("game", preserve = true))
            assertFalse(history.deferOnce("game", preserve = true))
        }
    }

    @Test fun allowRendererBackAfterRealNavigation() {
        val history = DisplayRecovery.EntryHistory()
        history.record(1, "open_app", true, "game")
        history.record(2, "tap", true, "game")
        history.record(3, "wait", true, "game")
        assertFalse(history.deferOnce("game", preserve = true))
    }

    @Test fun neverDeferAfterNavigationOrIncompleteHistory() {
        for (mode in listOf("tap", "gap", "cross", "failed")) {
            val history = DisplayRecovery.EntryHistory()
            history.record(1, "open_app", mode != "failed", "demo")
            history.record(2, if (mode == "tap") "tap" else "wait", true, if (mode == "cross") "other" else "demo")
            for (step in (if (mode == "gap") 4 else 3)..6) history.record(step, "wait", true, "demo")
            assertFalse(history.deferOnce("demo"))
        }
    }

    private fun recover(vararg tasks: IntArray?, top: Int = -1, stop: Int = 99, display: Int = 3): Pair<Int?, Int> = runBlocking {
        var tick = 0
        var attempts = 0
        fun task() = tasks[minOf(tick, tasks.lastIndex)]
        val result = DisplayRecovery.settle(
            active = { tick < stop }, locate = ::task, display = display,
            top = { task()?.firstOrNull() ?: top }, reopen = { attempts++; true }, sleep = { tick++ },
        )
        result to attempts
    }

    private val absent = intArrayOf()
    private val live = intArrayOf(17, 3)

    @Test fun exitThenRebind() = assertEquals(17 to 1, recover(absent, absent, absent, live, live))
    @Test fun transientTransition() = assertEquals(17 to 0, recover(absent, live, live))
    @Test fun neverRepeatLaunch() = assertEquals(null to 1, recover(absent))
    @Test fun neverStealOrRelaunchOnUncertainty() {
        for (result in listOf(recover(null), recover(intArrayOf(7, 0)), recover(absent, top = 4),
            recover(absent, display = 0), recover(absent, stop = 2), recover(intArrayOf(1)))) {
            assertEquals(null to 0, result)
        }
    }

    @Test fun stopWhileLaunching() = assertEquals(null to 1, recover(absent, stop = 3))
    @Test fun lostCancelReplyReadsBack() = runBlocking {
        assertEquals("CANCELLED", DisplayRecovery.cancelAndCheck({ error("lost reply") }, { "CANCELLED" }))
        assertNull(DisplayRecovery.cancelAndCheck({ error("offline") }, { error("offline") }))
        assertEquals("FAILED", DisplayRecovery.cancelAndCheck({ error("lost reply") }, { "FAILED" }))
        assertEquals("CANCELLED", DisplayRecovery.cancelAndCheck({ "CANCELLED" }, { error("unexpected") }))
    }
    @Test fun onlyRetryWhileStillLive() = runBlocking {
        var calls = 0
        assertEquals("CANCELLED", DisplayRecovery.cancelAndCheck(
            { if (++calls == 1) error("lost request") else "CANCELLED" }, { "RUNNING" }))
        assertEquals(2, calls)
    }
}
