package com.wangzan101.mika.cloud

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.run.record.Redactor
import com.wangzan101.mika.core.run.record.RunEvent
import com.wangzan101.mika.core.run.record.StepTiming
import com.wangzan101.mika.record.RunHandle
import com.wangzan101.mika.record.RunStore
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Minimal local audit bridge for V2 cloud-planned tasks.
 *
 * Writes an independent local `runId` (`yyyyMMdd-HHmmss-<6 chars>`) via the existing
 * [RunStore] (`files/runs/<runId>/run.json` + `events.jsonl`, screenshots disabled)
 * and forwards matching [RunEvent] records to `RuntimeAuditMonitor` (`files/monitor/audit.jsonl`).
 *
 * Cloud `task_id` is NEVER used as the local `runId`. Zero raw screenshots, credentials,
 * or unredacted user targets are written to disk.
 */
internal class V2RunAuditBridge internal constructor(
    private val runStore: RunStore,
    private val auditSink: (runId: String, event: RunEvent, appPackage: String?) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    constructor(app: MikaApp) : this(
        runStore = RunStore(
            filesDir = app.applicationContext.filesDir,
            externalDir = { null },
            keep = 30,
            clock = System::currentTimeMillis,
            encode = { null }, // Never persist raw screenshots for V2 audit runs.
        ),
        auditSink = { runId, event, pkg -> app.telemetry.audit.recordRunEvent(runId, event, pkg) },
        clock = System::currentTimeMillis,
    )

    internal companion object {
        internal fun forTest(
            filesDir: File,
            auditSink: (runId: String, event: RunEvent, appPackage: String?) -> Unit,
            clock: () -> Long = System::currentTimeMillis,
        ): V2RunAuditBridge = V2RunAuditBridge(
            runStore = RunStore(
                filesDir = filesDir,
                externalDir = { null },
                keep = 30,
                clock = clock,
                encode = { null },
            ),
            auditSink = auditSink,
            clock = clock,
        )
    }

    val entryHistory = DisplayRecovery.EntryHistory()
    private var handle: RunHandle? = null
    private val lastTs = AtomicLong(0L)
    private val closed = AtomicBoolean(false)

    @Volatile var localRunId: String = ""
        private set

    @Volatile var boundTaskId: String = ""
        private set

    private fun nextTsMs(): Long {
        while (true) {
            val prev = lastTs.get()
            val candidate = maxOf(clock(), prev + 1L)
            if (lastTs.compareAndSet(prev, candidate)) return candidate
        }
    }

    private fun emit(event: RunEvent, appPackage: String?) {
        val h = handle ?: return
        if (closed.get()) return
        h.event(event)
        runCatching { auditSink(h.runId, event, appPackage) }
    }

    @Synchronized fun open(goal: String, taskId: String, model: String = "cloud_plan_v2"): String {
        if (handle != null) return localRunId
        val safeGoal = Redactor.text(goal).take(200)
        val created = runStore.open(safeGoal)
        handle = created
        localRunId = created.runId
        boundTaskId = taskId
        closed.set(false)
        // Ensure task.start timestamp is >= run.json startedAtMs.
        lastTs.set(maxOf(clock(), runStore.summary(created.runId)?.startedAtMs ?: clock()))
        emit(
            RunEvent.TaskStarted(
                atMs = lastTs.get(),
                goal = safeGoal,
                model = model,
            ),
            appPackage = null,
        )
        return created.runId
    }

    fun recordPlanReply(step: Int, latencyMs: Long, tool: String, appPackage: String?) {
        if (step <= 0 || tool.isBlank() || closed.get()) return
        val ts = nextTsMs()
        emit(
            RunEvent.ModelReply(
                atMs = ts,
                step = step,
                text = "",
                tool = tool,
                argsJson = null,
                inputTokens = null,
                outputTokens = null,
                cachedTokens = null,
                latencyMs = latencyMs.coerceAtLeast(0L),
                model = "cloud_plan_v2",
                repliedAtMs = ts,
            ),
            appPackage = appPackage,
        )
    }

    fun recordToolExecution(
        step: Int,
        tool: String,
        durationMs: Long,
        ok: Boolean,
        changed: Boolean?,
        waitMs: Long,
        appPackage: String?,
    ) {
        if (step <= 0 || tool.isBlank() || closed.get()) return
        entryHistory.record(step, tool, ok, appPackage)
        val safeDur = durationMs.coerceAtLeast(0L)
        val safeWait = waitMs.coerceIn(0L, safeDur)
        val actMs = (safeDur - safeWait).coerceAtLeast(0L)
        emit(
            RunEvent.ToolResult(
                atMs = nextTsMs(),
                step = step,
                tool = tool,
                resultJson = if (ok) """{"ok":true}""" else """{"ok":false}""",
                changed = changed,
                screenshotId = null,
                durationMs = safeDur,
                waitMs = safeWait,
                source = "model",
                timing = StepTiming(
                    settleMs = 0L,
                    paceMs = safeWait,
                    gestureMs = actMs,
                ),
            ),
            appPackage = appPackage,
        )
    }

    @Synchronized fun finish(status: PlanStatus, appPackage: String?) {
        val h = handle ?: return
        if (!closed.compareAndSet(false, true)) return
        val outcome = when {
            status.verifiedOutcome -> "succeeded"
            status.state == "CANCELLED" -> "cancelled"
            status.held -> "cancelled"
            else -> "failed"
        }
        val safeMsg = Redactor.text(status.message).take(160).ifBlank { outcome }
        val endTs = nextTsMs()
        val endEvent = RunEvent.TaskEnded(
            atMs = endTs,
            outcome = outcome,
            answerOrReason = safeMsg,
            kind = if (outcome == "succeeded") null else status.state.lowercase(),
        )
        h.event(endEvent)
        runCatching { auditSink(h.runId, endEvent, appPackage) }
        if (status.verifiedOutcome) {
            val judgeTs = nextTsMs()
            h.event(RunEvent.Verifier(atMs = judgeTs, verdict = "pass", detailJson = """{"source":"v2_native_receipt"}"""))
            h.event(RunEvent.OutcomeJudged(atMs = judgeTs, outcome = "done", reason = safeMsg))
        }
        runCatching { h.close() }
    }
}
