package com.wangzan101.mika.cloud

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class MainReadScreenTest {
    @Test fun repeatedOcrIsOneValueButConflictingValuesAreAmbiguous() {
        val goal = "read the detail number"
        val repeated = listOf("详情已打开 编号 4816", "编号4816", "4816")
        assertTrue(NumberReadback.localized(goal, "编号 4816", repeated).size > repeated.size)
        val conflict = repeated + "编号 4817"
        assertSame(conflict, NumberReadback.localized(goal, "编号 4816", conflict))
    }

    @Test fun localizedNumberNeedsMatchingVisibleValue() {
        fun checkRead(answer: String, label: String, digest: String = "new") =
            V2SubgoalTracker(listOf(
                V2SubgoalSnapshot("a", "open app", SubgoalState.VERIFIED, 1, "app", "old"),
                V2SubgoalSnapshot("b", "read the detail number", SubgoalState.IN_PROGRESS),
            )).verifyTerminal(answer, listOf(label), true, true, 2, digest)
        assertNotNull(checkRead("The number is 4816", "详情页 编号 4816"))
        assertNull(checkRead("The number is 48160", "详情页 编号 4816"))
        assertNull(checkRead("The number is 4816", "余额 4816"))
        assertNull(checkRead("The number is 4816", "编号 4816", "old"))
        assertNull(checkRead("The number is 4816", "编号 4816 关闭广告"))
    }

    @Test fun staticImageMustBeReadAgainEvenOutsidePostAction() {
        val frame = SecondaryCaptureResult(ByteArray(18000), 9L, false, 1440, 3200)
        assertFalse(MainReadScreen.canUseBuffer(frame))
        assertTrue(MainReadScreen.canUseBuffer(frame.copy(fresh = true)))
        assertFalse(MainReadScreen.canUseBuffer(frame.copy(fresh = true, jpeg = ByteArray(40))))
        assertFalse(MainReadScreen.canUseBuffer(null))
    }

    @Test fun onlyDisplayMismatchUsesAutomaticMove() {
        val mismatch = PlanHalt("NO_SAFE_SURFACE", "显示屏与截图尺寸不一致，请接管后继续。", "HELD")
        val error = assertThrows(PlanHalt::class.java) {
            runBlocking { MainReadScreen.retryOnMain(mismatch) { true } }
        }
        assertEquals("DISPLAY_SWITCHED", error.reason)
        val missing = PlanHalt("NO_SAFE_SURFACE", "没有可核验的屏幕内容", "HELD")
        assertSame(missing, assertThrows(PlanHalt::class.java) {
            runBlocking { MainReadScreen.retryOnMain(missing) { error("unexpected move") } }
        })
    }

    @Test fun confirmedMoveRequestsFreshObservationOnce() {
        var calls = 0
        val error = assertThrows(PlanHalt::class.java) {
            runBlocking { MainReadScreen.retryOnMain(PlanHalt("SECONDARY_HANDOFF", "", "HELD")) { calls++; true } }
        }
        assertEquals(1, calls)
        assertEquals("DISPLAY_SWITCHED", error.reason)
        assertNotEquals("HELD", error.verdict)
    }

    @Test fun failedMovePreservesOriginalHold() {
        val hold = PlanHalt("SECONDARY_HANDOFF", "", "HELD")
        assertSame(hold, assertThrows(PlanHalt::class.java) {
            runBlocking { MainReadScreen.retryOnMain(hold) { false } }
        })
    }

    @Test fun unrelatedFailuresDoNotMove() {
        for (reason in listOf("PROTECTED_SCREEN", "USER_PROHIBITION", "STALE_FRAME", "SESSION_CHANGED")) {
            val hold = PlanHalt(reason, "")
            assertSame(hold, assertThrows(PlanHalt::class.java) {
                runBlocking { MainReadScreen.retryOnMain(hold) { error("unexpected move") } }
            })
        }
    }

    @Test fun onlyReadStagesCanMove() {
        assertTrue(MainReadScreen.readStage("OBSERVE"))
        for (stage in listOf("GUARD", "BEFORE_HANDOFF", "ANDROID_CALL", "FINAL_EVIDENCE", "POST_OBSERVATION"))
            assertFalse(MainReadScreen.readStage(stage))
    }
    @Test fun oldDisplayReadIsDiscardedAfterSwitchWithoutAnotherMove() {
        val hold = PlanHalt("SECONDARY_HANDOFF", "old display", "HELD")
        assertEquals("DISPLAY_SWITCHED", MainReadScreen.readFailure(hold, 43, 0, false).reason)
        assertEquals("DISPLAY_SWITCHED", MainReadScreen.readFailure(hold, 43, 44, false).reason)
    }

    @Test fun oldDisplayReadIsDiscardedDuringHandoff() {
        val hold = PlanHalt("SECONDARY_HANDOFF", "old display", "HELD")
        assertEquals("DISPLAY_SWITCHED", MainReadScreen.readFailure(hold, 43, 43, true).reason)
        assertSame(hold, MainReadScreen.readFailure(hold, 43, 43, false))
        assertSame(hold, MainReadScreen.readFailure(hold, 0, 0, false))
    }

    @Test fun unrelatedFailureSurvivesDisplayChange() {
        val halt = PlanHalt("SESSION_CHANGED", "stop")
        assertSame(halt, MainReadScreen.readFailure(halt, 43, 0, true))
    }
}
