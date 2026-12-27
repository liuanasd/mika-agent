package com.wangzan101.mika.cloud

import org.junit.Assert.*
import org.junit.Test

class FinishSuffixTest {
    @Test fun finishIsNotAnotherPage() {
        val read = "Open Sample and read the center text"
        assertEquals(listOf(read), V2Subgoals.split("$read then finish"))
        assertEquals(listOf(read), V2Subgoals.split("$read THEN FINISH."))
        assertEquals(listOf("打开示例", "读取文字"), V2Subgoals.split("打开示例然后读取文字然后结束任务"))
    }

    @Test fun realFinalActionSurvives() {
        assertEquals(listOf("Open Sample", "finish the form"), V2Subgoals.split("Open Sample then finish the form"))
        assertEquals(listOf("finish"), V2Subgoals.split("finish"))
        assertEquals(listOf("打开示例", "结束通话"), V2Subgoals.split("打开示例然后结束通话"))
    }

    @Test fun independentLaunchDoesNotImportUnrelatedFacts() {
        val engine = CloudConversationEngine(clockMs = { 100L })
        val scope = "a".repeat(64)
        val id = engine.createConversation(scope).conversationId
        engine.attachTaskOutcome(id, PlanStatus(
            taskId = "task_001", scope = scope, step = 1, state = "VERIFIED_DONE",
            message = "已核对：示例编号 6258", goal = "查看编号", startedAt = 1L, endedAt = 2L, conversationId = id,
        ))
        assertTrue(engine.buildFollowUpGoal(id, "继续查看").contains("6258"))
        for (wish in listOf("Open Sample", "打开设置", "请启动示例")) {
            assertEquals(wish, engine.buildFollowUpGoal(id, wish))
        }
        assertTrue(engine.buildFollowUpGoal(id, "打开刚才那个应用").contains("6258"))
    }
}
