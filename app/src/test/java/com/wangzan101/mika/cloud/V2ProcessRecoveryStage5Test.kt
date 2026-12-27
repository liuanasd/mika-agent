package com.wangzan101.mika.cloud

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Stage 5 recovery & conflict matrix unit tests covering all 15 scenarios:
 * 1. Offline recovery waits without clearing or blind replay.
 * 2. Pre-receipt disconnect (actionIssued=false) stays resumable.
 * 3. Post-receipt-loss (actionIssued=true, actionConfirmed=false) holds as UNCERTAIN.
 * 4. Background -> foreground with already-running task does not duplicate.
 * 5. Screen lock -> unlock resumes with fresh observation required.
 * 6. Process death -> restart keeps original task_id and merges cloud checkpoint.
 * 7. Paused state + process death keeps paused=true & original checkpoint.
 * 8. Manual stop + restart respects local stop fence (never resurrects).
 * 9. Completed task + restart clears local record (never replays).
 * 10. Mid-task amendment + process death preserves goal transcript & revision.
 * 11. VirtualDisplay destroyed -> requiresFreshDisplay=true & clears visualIds.
 * 12. Target page changed externally -> forces fresh observation (no stale frames).
 * 13. Uncertain write effect (journal unresolved) holds as HOLD_UNCERTAIN_ACTION.
 * 14. Cloud checkpoint ahead of local merges forward safely.
 * 15. Duplicate open / corrupted record / account mismatch / app version change.
 */
class V2ProcessRecoveryStage5Test {
    private val scope = "a".repeat(64)
    private val otherScope = "b".repeat(64)
    private val taskId = "task_0123456789abcdef0123456789abcdef"
    private val cp1 = "cp_11111111111111111111111111111111"
    private val cp2 = "cp_22222222222222222222222222222222"

    private fun baseRecord(
        state: String = "",
        step: Int = 3,
        cp: String = cp1,
        rev: Int = 1,
        issued: Boolean = false,
        confirmed: Boolean = true,
        uncertain: Boolean = false,
        paused: Boolean = false,
        secondary: Boolean = false,
        version: Int = 111,
        goal: String = "打开设置然后查看电池",
    ) = V2LiveRecord(
        scope = scope,
        taskId = taskId,
        goal = goal,
        attempted = true,
        startedAt = 1_766_000_000_000L,
        subgoals = V2Subgoals.split(goal),
        completedSubgoals = 1,
        checkpoint = cp,
        revision = rev,
        acceptedStep = step,
        actionIssued = issued,
        actionConfirmed = confirmed,
        uncertainEffect = uncertain,
        paused = paused,
        appVersionCode = version,
        terminalState = state,
        secondaryPreferred = secondary,
        visualIds = listOf("frame_old_1", "frame_old_2"),
    )

    @Test
    fun scenario1_offlineWaitsWithoutClearingOrReplaying() {
        val out = V2RecoveryReconciler.reconcile(
            saved = baseRecord(),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = null,
            cloudOffline = true,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.WAIT_OFFLINE, out.decision)
        assertTrue(out.requiresFreshObservation)
    }

    @Test
    fun scenario2_preReceiptDisconnectStaysResumable() {
        val out = V2RecoveryReconciler.reconcile(
            saved = baseRecord(issued = false, confirmed = false),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", step = 3, checkpointId = cp1),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.RESUME_READY, out.decision)
        assertEquals(taskId, out.mergedRecord?.taskId)
    }

    @Test
    fun scenario3_postSendReceiptLostHoldsUncertainNeverReplays() {
        val out = V2RecoveryReconciler.reconcile(
            saved = baseRecord(issued = true, confirmed = false),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", step = 3, checkpointId = cp1),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.HOLD_UNCERTAIN_ACTION, out.decision)
        assertTrue(out.mergedRecord?.uncertainEffect == true)
    }

    @Test
    fun scenario4_alreadyActiveInProcessNeverDuplicates() {
        val out = V2RecoveryReconciler.reconcile(
            saved = baseRecord(),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", step = 3, checkpointId = cp1),
            cloudOffline = false,
            currentAppVersion = 111,
            alreadyActiveTaskId = taskId,
        )
        assertEquals(V2RecoveryReconciler.Decision.NONE, out.decision)
    }

    @Test
    fun scenario5_and_6_processDeathAndLockUnlockKeepOriginalTaskAndClearOldVisuals() {
        val out = V2RecoveryReconciler.reconcile(
            saved = baseRecord(step = 3, cp = cp1),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", step = 4, checkpointId = cp2, revision = 1),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.RESUME_READY, out.decision)
        val merged = out.mergedRecord!!
        assertEquals(taskId, merged.taskId)
        assertEquals(4, merged.acceptedStep)
        assertEquals(cp2, merged.checkpoint)
        assertTrue(merged.visualIds.isEmpty())
        assertTrue(out.requiresFreshObservation)
    }

    @Test
    fun scenario7_pausedStateSurvivesProcessDeath() {
        val out = V2RecoveryReconciler.reconcile(
            saved = baseRecord(paused = true),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "PAUSED_FOR_HUMAN", step = 3, checkpointId = cp1),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.RESUME_READY, out.decision)
        assertTrue(out.mergedRecord?.paused == true)
    }

    @Test
    fun scenario8_manualStopNeverResurrectsEvenIfCloudStillSaysRunning() {
        val out = V2RecoveryReconciler.reconcile(
            saved = baseRecord(),
            expectedScope = scope,
            locallyStopped = true,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", step = 3, checkpointId = cp1),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.CLEAR_CANCELLED_STOP_FENCE, out.decision)
        assertNull(out.mergedRecord)
    }

    @Test
    fun scenario9_completedOrCloudCancelledClearsAndNeverReplays() {
        val done = V2RecoveryReconciler.reconcile(
            saved = baseRecord(),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "VERIFIED_DONE", step = 5, checkpointId = cp2),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.CLEAR_TERMINAL, done.decision)

        val cancelled = V2RecoveryReconciler.reconcile(
            saved = baseRecord(),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "CANCELLED", step = 3, checkpointId = cp1),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.CLEAR_TERMINAL, cancelled.decision)
    }

    @Test
    fun scenario10_midTaskAmendmentPreservedAcrossProcessDeath() {
        val amendedGoal = "打开设置然后查看电池；补充要求：再查看蓝牙"
        val out = V2RecoveryReconciler.reconcile(
            saved = baseRecord(goal = amendedGoal, rev = 2, step = 4),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", step = 4, checkpointId = cp2, revision = 2),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.RESUME_READY, out.decision)
        assertEquals(2, out.mergedRecord?.revision)
        assertEquals(amendedGoal, out.mergedRecord?.goal)
    }

    @Test
    fun scenario11_and_12_virtualDisplayRebuildAndFreshObservationForced() {
        val out = V2RecoveryReconciler.reconcile(
            saved = baseRecord(secondary = true),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", step = 3, checkpointId = cp1),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.RESUME_READY, out.decision)
        assertTrue(out.requiresFreshDisplay)
        assertTrue(out.requiresFreshObservation)
        assertTrue(out.mergedRecord?.visualIds?.isEmpty() == true)
    }

    @Test
    fun scenario13_journalUnresolvedHoldsAsUncertain() {
        val out = V2RecoveryReconciler.reconcile(
            saved = baseRecord(issued = false, confirmed = true),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = true,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", step = 3, checkpointId = cp1),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.HOLD_UNCERTAIN_ACTION, out.decision)
    }

    @Test
    fun scenario14_cloudCheckpointAheadMergesWithoutLosingLocalSubgoals() {
        val snaps = listOf(
            V2SubgoalSnapshot("sg_1", "打开设置", SubgoalState.VERIFIED, verifiedStep = 1, entityKey = "e1", evidenceDigest = "d1"),
            V2SubgoalSnapshot("sg_2", "查看电池", SubgoalState.IN_PROGRESS),
        )
        val saved = baseRecord(step = 2, cp = cp1).copy(subgoalItems = snaps)
        val out = V2RecoveryReconciler.reconcile(
            saved = saved,
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", step = 5, checkpointId = cp2, revision = 2),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.RESUME_READY, out.decision)
        val merged = out.mergedRecord!!
        assertEquals(5, merged.acceptedStep)
        assertEquals(cp2, merged.checkpoint)
        assertEquals(2, merged.revision)
        assertEquals(SubgoalState.VERIFIED, merged.subgoalItems[0].state)
    }

    @Test
    fun scenario15_corruptedAccountMismatchAndVersionChangeHandledSafely() {
        val corrupted = V2RecoveryReconciler.reconcile(
            saved = baseRecord().copy(taskId = "bad_id"),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = null,
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.CLEAR_CORRUPTED, corrupted.decision)

        val mismatch = V2RecoveryReconciler.reconcile(
            saved = baseRecord(),
            expectedScope = otherScope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = null,
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.ACCOUNT_MISMATCH, mismatch.decision)

        val verChanged = V2RecoveryReconciler.reconcile(
            saved = baseRecord(version = 110),
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", step = 3, checkpointId = cp1),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.RESUME_READY, verChanged.decision)
        assertTrue(verChanged.versionChanged)
        assertFalse(verChanged.mergedRecord == null)
    }

    @Test
    fun scenario16_localStepAheadOfCloudHoldsInsteadOfSkippingViaMaxOf() {
        // Local recorded acceptedStep=4, but cloud checkpoint is only at step=2.
        // Must NEVER jump ahead to step=4 via maxOf; must hold as uncertain aligned to cloud.step=2.
        val saved = baseRecord(step = 4, cp = cp2).copy(resumedFromRunId = "20261223-180000-abc123")
        val out = V2RecoveryReconciler.reconcile(
            saved = saved,
            expectedScope = scope,
            locallyStopped = false,
            journalUnresolved = false,
            cloud = V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", step = 2, checkpointId = cp1, revision = 1),
            cloudOffline = false,
            currentAppVersion = 111,
        )
        assertEquals(V2RecoveryReconciler.Decision.HOLD_UNCERTAIN_ACTION, out.decision)
        assertEquals("local_ahead_of_cloud_step", out.reason)
        assertEquals(2, out.mergedRecord?.acceptedStep)
        assertEquals("20261223-180000-abc123", out.mergedRecord?.resumedFromRunId)
        assertTrue(out.mergedRecord?.uncertainEffect == true)
    }

    @Test fun firstExchangeDeathChecksOriginalIdBeforeResume() {
        val initial = baseRecord(step = 0, cp = "", confirmed = false)
            .copy(attempted = false, completedSubgoals = 0)
        fun check(r: V2LiveRecord, cloud: V2RecoveryReconciler.CloudSnapshot?) =
            V2RecoveryReconciler.reconcile(r, scope, false, false, cloud, cloud == null, 111)
        val missing = V2RecoveryReconciler.CloudSnapshot(taskId, "NOT_FOUND")
        assertEquals(V2RecoveryReconciler.Decision.WAIT_OFFLINE, check(initial, null).decision)
        val picker = initial.copy(goal = "在我选择的目录中新建2组空文件夹，分别为1个、2个")
        assertEquals(V2RecoveryReconciler.Decision.HOLD_UNCERTAIN_ACTION, check(picker, missing).decision)
        for (sent in listOf(true, false)) {
            val pending = initial.copy(attempted = sent)
            val ready = check(pending, missing)
            assertEquals(V2RecoveryReconciler.Decision.RESUME_READY, ready.decision)
            assertTrue(ready.mergedRecord!!.attempted)
            assertEquals(taskId, ready.mergedRecord!!.taskId)
            assertTrue(ready.mergedRecord!!.visualIds.isEmpty())
            val claimed = check(pending, V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", 1, cp1))
            assertTrue(claimed.mergedRecord!!.attempted)
            assertEquals(cp1, claimed.mergedRecord!!.checkpoint)
        }
        for (r in listOf(baseRecord(), initial.copy(actionIssued = true), initial.copy(revision = 2),
            initial.copy(checkpoint = cp1), initial.copy(lastActionId = "prior"))) {
            assertEquals(V2RecoveryReconciler.Decision.HOLD_UNCERTAIN_ACTION, check(r, missing).decision)
        }
    }

    @Test fun receiptMustBelongToTheExactCloudCheckpoint() {
        val record = baseRecord().copy(confirmedReceipt = PlanReceipt("act_test", "APPLIED"))
        fun check(cp: String, mode: String) = V2RecoveryReconciler.reconcile(
            record, scope, false, false,
            V2RecoveryReconciler.CloudSnapshot(taskId, "RUNNING", 3, cp, 1, mode), false, 111)
        assertEquals(record.confirmedReceipt, check(cp1, "RECEIPT").mergedRecord?.confirmedReceipt)
        assertEquals(V2RecoveryReconciler.Decision.HOLD_UNCERTAIN_ACTION, check(cp2, "RECEIPT").decision)
        assertNull(check(cp1, "REPLAN").mergedRecord?.confirmedReceipt)
    }
}
