package com.wangzan101.mika.cloud

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.wangzan101.mika.BuildConfig
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.GuardedMainDisplay
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.core.cloud.CloudApi
import com.wangzan101.mika.task.TaskService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** A private, immutable PendingIntent, addressed to a specific task; no user content in extras. */
class V2StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? MikaApp ?: return
        if (intent.action == ACTION) intent.data?.lastPathSegment?.let(app.cloud.plans::stop)
    }
    companion object { const val ACTION = "com.wangzan101.mika.STOP_PLAN_V2" }
}

internal class V2PlanController(private val app: MikaApp, private val coord: SharedInputCoordinator) {
    private val journal = PlanJournal(app)
    private val liveIdentity = V2LiveIdentity(app)
    private val mutable = MutableStateFlow<PlanStatus?>(null)
    val progress = mutable.asStateFlow()
    private val recoverable = MutableStateFlow<V2LiveRecord?>(null)
    val recoverableTask = recoverable.asStateFlow()
    private val recoverableOfflineState = MutableStateFlow(false)
    val recoverableOffline = recoverableOfflineState.asStateFlow()
    private val reconcileMutex = Mutex()
    private val modePrefs = app.getSharedPreferences("mika_input", Context.MODE_PRIVATE)
    val selection get() = coord.selection
    private val modeLock = Any()

    /** Local, explicit user selection, never a model or receipt field. A switch
     * to Talk synchronously fences further handoffs, including a paused task. */
    fun selectMode(value: InputMode) = synchronized(modeLock) {
        if (coord.selection.value.mode == value) return@synchronized
        coord.selectMode(value)
        next.clear()
        active.get()?.let { if (!value.permitsDevice || it.folder != null) stop(it.id) }
        modePrefs.edit().putString("mode", value.name).apply()
    }
    private val archive = V2PlanHistory(app)
    val history = archive.entries
    internal val conversations = CloudConversationStore(app)
    fun restoreHistory(scope: String) {
        archive.bind(scope) { scope == app.cloud.consentScope }
        conversations.bind(scope) { scope == app.cloud.consentScope }
    }
    private class Session(
        val scope: String,
        val goal: String,
        val folder: SafFolderTree?,
        val conversationId: String,
        val auditBridge: V2RunAuditBridge,
        existingTaskId: String? = null,
        existingStartedAt: Long? = null,
        initialTranscript: String? = null,
        initialResuming: Boolean = false,
        initialAttempted: Boolean = false,
        val resumedFromRunId: String = "",
    ) {
        val id = existingTaskId?.takeIf { Regex("^task_[0-9a-f]{32}$").matches(it) } ?: ("task_" + newPlanId())
        val started = existingStartedAt?.takeIf { it > 0L } ?: System.currentTimeMillis()
        val stopped = AtomicBoolean()
        @Volatile var paused = false
        @Volatile var nextNote: String? = null
        @Volatile var engine: V2PlanEngine? = null
        @Volatile var pendingDisplayTarget: String? = null
        var note = ""
        var transcript = initialTranscript?.ifBlank { goal } ?: goal
        var displayTurns = emptyList<PlanTurnBoundary>()
        var resuming = initialResuming
        @Volatile var retired = false
        @Volatile var job: Job? = null
        val displayChanging = AtomicBoolean()
        @Volatile var targetExited = false
        var attempted = initialAttempted
        var emptyPlanRetries = 0
        var folderWindow: FolderEditWindow? = null
        var localRunId: String = ""
        fun project(state: PlanStatus) = state.copy(
            goal = CloudDisplay.text(transcript, ""),
            startedAt = started,
            turnBoundaries = displayTurns,
            conversationId = conversationId,
        )
    }
    private val active = AtomicReference<Session?>()
    val busy get() = active.get() != null

    private val next = IslandTaskQueue(android.os.SystemClock::elapsedRealtime)
    val nextTaskReady = next.taskReady
    val dashboardNextRequested = next.dashboardRequested

    fun queueNext(id: String, text: String): Boolean {
        val goal = text.trim()
        val run = active.get()?.takeIf { it.id == id } ?: return false
        if (run.folder != null || !coord.selection.value.mode.permitsDevice || !CloudApi.validIntent(goal)) return false
        synchronized(run) {
            val current = mutable.value?.takeIf { it.taskId == id } ?: return false
            if ((!current.running && current.state != "PAUSED") || current.unresolved || !current.resumeAllowed ||
                run.retired || run.stopped.get() || active.get() !== run || run.scope != app.cloud.consentScope ||
                app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive) return false
            if (!next.enqueue(id, run.scope, goal)) return false
        }
        app.appScope.launch { delay(600_000); next.expire() }
        return true
    }

    fun startNextTask(): Boolean {
        val owner = app.cloud.consentScope ?: return false
        if (busy || app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive ||
            !next.request(owner, explicit = true)) return false
        val goal = next.take(owner) ?: return false
        app.appScope.launch {
            val error = app.cloud.submitDevicePlan(goal, coord.selection.value)
            if (error != null) next.voice(owner, goal)
        }
        return true
    }

    fun startFromIsland(text: String): Boolean {
        val goal = text.trim()
        val owner = app.cloud.consentScope ?: return false
        if (busy || app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive ||
            !CloudApi.validIntent(goal)) return false
        val selected = coord.selection.value
        app.appScope.launch {
            app.cloud.submitDevicePlan(goal, selected)
        }
        return owner.isNotEmpty()
    }

    fun takeIslandTaskOnDashboard(scope: String): String? {
        if (busy || scope != app.cloud.consentScope || app.appAccess.sensitiveUi ||
            app.phone.smsLogin.privateLoginActive) return null
        return next.take(scope)
    }

    private fun show(run: Session, state: PlanStatus) = synchronized(run) {
        if (active.get() === run && !run.stopped.get() && !run.paused && !run.retired) {
            val visible = if (DisplayRecovery.canReplan(state, run.engine?.currentHoldReason().orEmpty()))
                state.copy(state = "RUNNING", stageLabel = "核对进度", message = "云端未给出下一步，正在核对进度。", thoughtSummary = "")
            else state
            mutable.value = run.project(visible)
        }
    }

    /** Reconcile persisted live task identity against cloud checkpoint after process restart.
     * Single-flight guarded so repeated app opens never trigger duplicate tasks or resumptions. */
    suspend fun reconcileRecoverableTask(
        scope: String,
        api: CloudApi,
        stopFenced: (String) -> Boolean,
    ): V2LiveRecord? = reconcileMutex.withLock {
        if (busy) return@withLock null
        val saved = withContext(Dispatchers.IO) { liveIdentity.read(scope) } ?: run {
            recoverable.value = null
            return@withLock null
        }
        val locallyStopped = runCatching { stopFenced(saved.taskId) }.getOrDefault(false)
        val journalUnresolved = runCatching { journal.unresolved(scope, saved.taskId) }.getOrDefault(true)
        var cloudOffline = false
        val cloudSnapshot = if (!locallyStopped) {
            try {
                val raw = withTimeoutOrNull(5_000L) { api.planStatusV2(saved.taskId) }
                if (raw == null) {
                    cloudOffline = true
                    null
                } else {
                    val state = planState(raw, saved.taskId)
                    val step = (raw["step"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 0
                    val cp = (raw["checkpoint_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    val rev = (raw["goal_revision_id"] as? kotlinx.serialization.json.JsonPrimitive)?.content?.toIntOrNull() ?: 1
                    val mode = (raw["checkpoint_mode"] as? kotlinx.serialization.json.JsonPrimitive)?.content.orEmpty()
                    V2RecoveryReconciler.CloudSnapshot(saved.taskId, state, step, cp, rev, mode)
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (error: com.wangzan101.mika.core.cloud.CloudHttpError) {
                if (error.status == 404 && error.code == "TASK_NOT_FOUND") {
                    V2RecoveryReconciler.CloudSnapshot(saved.taskId, "NOT_FOUND")
                } else {
                    cloudOffline = true
                    null
                }
            } catch (_: Exception) {
                cloudOffline = true
                null
            }
        } else null
        val outcome = V2RecoveryReconciler.reconcile(
            saved = saved,
            expectedScope = scope,
            locallyStopped = locallyStopped,
            journalUnresolved = journalUnresolved,
            cloud = cloudSnapshot,
            cloudOffline = cloudOffline,
            currentAppVersion = BuildConfig.VERSION_CODE,
            alreadyActiveTaskId = active.get()?.id,
        )
        when (outcome.decision) {
            V2RecoveryReconciler.Decision.CLEAR_TERMINAL,
            V2RecoveryReconciler.Decision.CLEAR_CANCELLED_STOP_FENCE,
            V2RecoveryReconciler.Decision.CLEAR_CORRUPTED,
            V2RecoveryReconciler.Decision.ACCOUNT_MISMATCH -> {
                liveIdentity.clear(scope)
                recoverable.value = null
                recoverableOfflineState.value = false
                null
            }
            V2RecoveryReconciler.Decision.HOLD_UNCERTAIN_ACTION,
            V2RecoveryReconciler.Decision.RESUME_READY -> {
                val merged = outcome.mergedRecord
                if (merged != null) {
                    withContext(Dispatchers.IO) { liveIdentity.write(merged) }
                }
                recoverableOfflineState.value = false
                recoverable.value = merged
                merged
            }
            V2RecoveryReconciler.Decision.WAIT_OFFLINE -> {
                recoverableOfflineState.value = true
                recoverable.value = outcome.mergedRecord
                outcome.mergedRecord
            }
            V2RecoveryReconciler.Decision.NONE -> {
                recoverableOfflineState.value = false
                recoverable.value = outcome.mergedRecord
                outcome.mergedRecord
            }
        }
    }

    /** Resume a previously interrupted task using its ORIGINAL `task_id` and cloud checkpoint.
     * Never creates a duplicate task or replays an uncertain write action. */
    suspend fun resumeRecoveredTask(
        scope: String,
        source: ScreenAccessibility?,
        api: CloudApi,
        ticket: String,
        selected: InputSelection,
        stopFenced: (String) -> Boolean,
        bindingCurrent: () -> Boolean,
    ): String? {
        val saved = recoverable.value?.takeIf { it.scope == scope } ?: return "TASK_CHANGED"
        if (recoverableOfflineState.value) return "DEVICE_NOT_READY"
        if (stopFenced(saved.taskId)) {
            liveIdentity.clear(scope)
            recoverable.value = null
            recoverableOfflineState.value = false
            return "TASK_FENCED"
        }
        if (saved.uncertainEffect || runCatching { journal.unresolved(scope, saved.taskId) }.getOrDefault(true)) {
            return "UNCERTAIN_ACTION"
        }
        val convId = saved.conversationId.ifBlank {
            withContext(Dispatchers.IO) {
                conversations.ensureActive(scope) { scope == app.cloud.consentScope }.conversationId
            }
        }
        val run = Session(
            scope = scope,
            goal = saved.goal,
            folder = null,
            conversationId = convId,
            auditBridge = V2RunAuditBridge(app),
            existingTaskId = saved.taskId,
            existingStartedAt = saved.startedAt,
            initialTranscript = saved.goal,
            initialResuming = true,
            initialAttempted = saved.attempted,
            resumedFromRunId = saved.localRunId,
        )
        synchronized(modeLock) {
            if (!selected.canStart(coord.selection.value)) return "TASK_CHANGED"
            if (!active.compareAndSet(null, run)) return "DEVICE_BUSY"
        }
        recoverable.value = null
        recoverableOfflineState.value = false
        next.clear()
        val localRunId = run.auditBridge.open(saved.goal, run.id)
        run.localRunId = localRunId
        android.util.Log.i("MikaPlanV2", "resume task_id=${run.id} local_run_id=$localRunId resumed_from_run_id=${saved.localRunId} step=${saved.acceptedStep}")
        launchSessionLoop(run, source, api, ticket, bindingCurrent)
        return null
    }

    suspend fun discardRecoveredTask(scope: String, api: CloudApi, latchStop: (String) -> Unit) {
        val saved = recoverable.value?.takeIf { it.scope == scope } ?: liveIdentity.read(scope) ?: return
        latchStop(saved.taskId)
        withTimeoutOrNull(5_000L) {
            runCatching { api.cancelPlanV2(saved.taskId) }
        }
        liveIdentity.clear(scope)
        recoverable.value = null
        recoverableOfflineState.value = false
    }

    /** One device lease, one task and one engine across all revisions. The user's
     * steering gesture fences the old call before the editor receives input. */
    suspend fun start(goal: String, scope: String, source: ScreenAccessibility?, api: CloudApi,
                      ticket: String, selected: InputSelection, folder: SafFolderTree? = null,
                      bindingCurrent: () -> Boolean): String? {
        val convId = withContext(Dispatchers.IO) {
            conversations.ensureActive(scope) { scope == app.cloud.consentScope }.conversationId
        }
        val run = Session(scope, goal, folder, convId, V2RunAuditBridge(app))
        synchronized(modeLock) {
            if (!selected.canStart(coord.selection.value)) return "TASK_CHANGED"
            if (!active.compareAndSet(null, run)) return "DEVICE_BUSY"
        }
        recoverable.value = null
        recoverableOfflineState.value = false
        next.clear()
        val localRunId = run.auditBridge.open(goal, run.id)
        run.localRunId = localRunId
        android.util.Log.i("MikaPlanV2", "task_id=${run.id} local_run_id=$localRunId")
        liveIdentity.write(V2LiveRecord(
            scope = scope,
            taskId = run.id,
            goal = goal,
            conversationId = convId,
            attempted = false,
            startedAt = run.started,
            subgoals = V2Subgoals.split(goal),
            localRunId = localRunId,
            subgoalItems = V2SubgoalTracker.fromGoal(goal).snapshot(),
            updatedAtMs = System.currentTimeMillis(),
        ))
        launchSessionLoop(run, source, api, ticket, bindingCurrent)
        return null
    }

    private fun launchSessionLoop(
        run: Session,
        source: ScreenAccessibility?,
        api: CloudApi,
        ticket: String,
        bindingCurrent: () -> Boolean,
    ) {
        val scope = run.scope
        app.appScope.launch(Dispatchers.IO, start = CoroutineStart.UNDISPATCHED) {
            var lease: AutoCloseable? = null
            try {
                show(run, PlanStatus(run.id, scope, 0, "RUNNING", if (run.resuming) "正在核对上次进度与当前页面" else "正在确认本次目标应用", stageLabel = if (run.resuming) "恢复任务" else "理解目标"))
                V2PlanService.attach(app, run.id)
                lease = GuardedMainDisplay.acquire()
                do {
                    val next = executeOne(run, source, api, bindingCurrent)
                } while (next && !run.stopped.get())
            } catch (_: CancellationException) {
                run.stopped.set(true)
            } catch (_: Exception) {
                show(run, PlanStatus(run.id, scope, 0, "FAILED", "手机执行环境已变化，请稍后重试。", stageLabel = "未能完成"))
            } finally {
                run.engine?.secondary?.finish(false)
                V2PlanService.release(run.id)
                runCatching { lease?.close() }
                active.compareAndSet(run, null)
                TaskService.releaseStartReservation(ticket)
                val ended = mutable.value?.takeIf { it.taskId == run.id }
                run.auditBridge.finish(
                    ended ?: PlanStatus(run.id, scope, 0, "CANCELLED", "任务已结束"),
                    run.engine?.currentTargetPackage()?.ifBlank { null },
                )
                val verified = ended?.verifiedOutcome == true &&
                    !run.stopped.get() && !run.retired && run.scope == app.cloud.consentScope &&
                    runCatching(bindingCurrent).getOrDefault(false)
                next.settle(run.id, run.scope, verified)
                if (verified) app.appScope.launch(Dispatchers.Main.immediate) {
                    // A home already visible after this task can dispatch the
                    // earlier explicit queue request; another app cannot.
                    val root = runCatching { source?.rootInActiveWindow }.getOrNull()
                    val onHome = root?.packageName?.toString() == app.packageName
                    @Suppress("DEPRECATION")
                    root?.recycle()
                    if (onHome) next.request(run.scope, explicit = false)
                    delay(300_000)
                    next.expire()
                }
                app.appScope.launch(Dispatchers.IO) { runCatching { app.cloud.refresh() } }
            }
        }
    }

    private suspend fun executeOne(run: Session, source: ScreenAccessibility?, api: CloudApi,
                                   bindingCurrent: () -> Boolean): Boolean = supervisorScope {
        fun bound() = coord.selection.value.mode.permitsDevice && active.get() === run && !run.stopped.get() && !run.retired && bindingCurrent()
        fun valid() = !run.paused && bound()
        val work = async(start = CoroutineStart.LAZY) {
            planRequire(valid(), "TASK_CHANGED", "设备或任务已变化。")
            run.engine?.let { existing ->
                val note = run.note
                run.note = ""
                V2PlanService.attach(app, run.id)
                return@async existing.execute(note, resuming = true)
            }
            run.folder?.let { tree ->
                val svc = source ?: return@async PlanStatus(run.id, run.scope, 0, "FAILED", "目录批处理需要开启无障碍服务。", stageLabel = "未能完成")
                val lock = app.getSystemService(android.app.KeyguardManager::class.java)
                fun foreground(): Boolean {
                    if (!valid() || lock == null || lock.isKeyguardLocked || app.appAccess.sensitiveUi ||
                        app.phone.smsLogin.privateLoginActive || ScreenAccessibility.instance.value !== svc) return false
                    val window = svc.rootInActiveWindow ?: return false
                    @Suppress("DEPRECATION")
                    return try { window.packageName?.toString() == app.packageName } finally { window.recycle() }
                }
                var verified = 0
                var confirmed: FolderBatch? = null
                val count = folderCount(run.goal) ?: requireNotNull(folderGroups(run.goal)).sum()
                fun status(state: String, message: String, window: FolderEditWindow? = null): PlanStatus {
                    val batch = confirmed
                    val steps = batch?.owners.orEmpty().mapIndexed { index, owner ->
                        val group = requireNotNull(batch).goals.indexOfFirst { it.id == owner } + 1
                        PlanTimelineStep(index + 1, "第${group}组", "已独立读回第${index + 1}个空文件夹。",
                            result = "手机已复核")
                    }
                    return PlanStatus(run.id, run.scope, verified, state, message,
                        stageLabel = if (window == null) "新建空文件夹" else "可暂停修改分组",
                        thoughtSummary = message, timeline = steps, goalRevision = batch?.revision ?: 1,
                        folderWindow = window?.id, resumeAllowed = window != null)
                }
                suspend fun proposal(batch: FolderBatch): String? {
                    confirmed = batch
                    val window = FolderEditWindow(batch)
                    check(valid())
                    synchronized(run) {
                        check(active.get() === run && !run.stopped.get() && !run.retired)
                        run.folderWindow = window
                        show(run, status("RUNNING", "本机读回：${batch.summary}。可暂停修改尚未执行的分组。", window))
                    }
                    return try {
                        window.await(::foreground)
                    } finally {
                        synchronized(run) {
                            run.folderWindow = null
                            show(run, status("RUNNING", "正在核对本次要求与操作回执。"))
                        }
                    }
                }
                try {
                    // Allow the system picker to finish closing. No re-opening or automatic retry.
                    withTimeoutOrNull(1_500) { while (valid() && !foreground()) delay(60) }
                    val runner = FolderOutcome(tree, journal, api, DeviceIdentity()::sign,
                        ::foreground, android.os.SystemClock::elapsedRealtime, ::proposal)
                    val result = runner.execute(run.id, run.scope, run.goal, app.packageName, BuildConfig.VERSION_CODE.toString()) {
                        run.attempted = true
                        verified = it
                        val label = if (confirmed == null) "$it/$count" else "$it"
                        show(run, status("RUNNING", "本机已读回 ${label} 个空文件夹，正在验证回执。"))
                    }
                    if (result != null) {
                        confirmed = result
                        return@async status(result.verdict, result.finalMessage)
                    }
                    return@async status("VERIFIED_DONE", "已在所选目录新建并核实 $count 个空文件夹。")
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    val pending = verified > 0 || runCatching { journal.unresolved(run.scope, run.id) }.getOrDefault(true)
                    return@async if (pending) status("UNKNOWN", "上次本机读回 $verified 个，未取得完整终态。请核对所选目录，未自动重试。")
                    else status("FAILED", "未能核实本机目录授权、设备状态或云端支持，未自动重试。")
                }
            }
            val apps = PlanApplications.resolve(app, V2Subgoals.currentWish(run.goal))
            planRequire(apps.isNotEmpty(), "APP_UNAVAILABLE", "没有找到可核验的应用入口。")
            planRequire(valid(), "TASK_CHANGED", "设备或任务已变化。")
            planRequire(valid() && !app.appAccess.sensitiveUi, "TASK_CHANGED", "任务权限或设备状态有变化。")
            val runner = V2PlanEngine(app, source, run.scope, run.id, run.goal, apps, api,
                journal, ::valid, ::bound, persistLive = { attempted ->
                    run.attempted = run.attempted || attempted
                    val engine = run.engine
                    val currentGoal = run.transcript.ifBlank { run.goal }
                    liveIdentity.write(V2LiveRecord(
                        scope = run.scope,
                        taskId = run.id,
                        goal = currentGoal,
                        conversationId = run.conversationId,
                        attempted = run.attempted,
                        startedAt = run.started,
                        subgoals = V2Subgoals.split(currentGoal),
                        completedSubgoals = engine?.completedSubgoalCount ?: 0,
                        recentTurns = engine?.recentTurnLines().orEmpty(),
                        visualIds = engine?.visualFrameIds().orEmpty(),
                        checkpoint = engine?.localCheckpoint().orEmpty(),
                        revision = engine?.localRevision() ?: 1,
                        acceptedStep = engine?.localAcceptedStep() ?: 0,
                        localRunId = run.localRunId,
                        subgoalItems = engine?.subgoalSnapshots().orEmpty(),
                        lastActionId = engine?.lastActionIdValue().orEmpty(),
                        actionIssued = engine?.isActionIssued() ?: false,
                        actionConfirmed = engine?.isActionConfirmed() ?: false,
                        uncertainEffect = engine?.unresolved ?: false,
                        holdReason = engine?.currentHoldReason().orEmpty(),
                        paused = run.paused,
                        targetPackage = engine?.currentTargetPackage().orEmpty(),
                        appVersionCode = BuildConfig.VERSION_CODE,
                        updatedAtMs = System.currentTimeMillis(),
                        secondaryPreferred = engine?.secondary?.running ?: false,
                        resumedFromRunId = run.resumedFromRunId,
                        confirmedReceipt = engine?.durableReceipt(),
                    ))
                }, auditBridge = run.auditBridge) { show(run, it) }
            run.engine = runner
            liveIdentity.read(run.scope)?.takeIf { it.taskId == run.id }?.let { saved ->
                saved.recentTurns.takeIf { it.isNotEmpty() }?.let(runner::restoreTurns)
                if (!run.resuming) {
                    saved.visualIds.takeIf { it.isNotEmpty() }?.let(runner::restoreVisual)
                }
                saved.subgoalItems.takeIf { it.isNotEmpty() }?.let(runner::restoreSubgoals)
                if (run.resuming && saved.attempted) runner.restoreCheckpoint(saved)
            }
            run.pendingDisplayTarget?.let { requested ->
                run.pendingDisplayTarget = null
                app.appScope.launch(Dispatchers.IO) {
                    val wantSecondary = requested == "SECONDARY"
                    if (wantSecondary != runner.secondary.running) {
                        runCatching { runner.toggleDisplay() }
                    } else {
                        SecondarySession.clearSwitchState()
                    }
                }
            }
            val note = run.note
            run.note = ""
            runner.execute(note, resuming = run.resuming)
        }
        run.job = work
        if (run.stopped.get() || run.paused) work.cancel()
        val outcome = try {
            work.await()
        } catch (_: CancellationException) {
            if (!run.paused) run.stopped.set(true)
            null
        } catch (e: Exception) {
            PlanStatus(run.id, run.scope, 0, "FAILED",
                (e as? PlanHalt)?.userMessage ?: "未能核验目标应用、设备授权或本机记录，已停止。", stageLabel = "未能完成")
        }
        withContext(NonCancellable) {
            // Never replace the session until the old coroutine has left the
            // Android handoff and all its single-use reservations are settled.
            work.join()
            // Pause, preview takeover and login hold keep the secondary lease.
            // Terminal stop/complete still reclaims it in the outer finally.
            if (!run.paused && outcome?.held != true) {
                run.engine?.secondary?.finish(false)
            }
            run.attempted = run.attempted || run.engine?.attempted == true
            settle(run, api, outcome, ::bound)
        }
    }

    private suspend fun settle(run: Session, api: CloudApi, reported: PlanStatus?, bound: () -> Boolean): Boolean {
        val pending = run.engine?.unresolved == true
        val outcome = if (reported != null && !pending && !run.paused && run.nextNote == null &&
            run.engine?.isActionIssued() == false) {
            DisplayRecovery.planningResult(reported, run.engine?.currentHoldReason().orEmpty(), run.emptyPlanRetries)
        } else reported
        val terminal = outcome != null && !outcome.held
        if (pending || outcome?.held == true) next.clear(run.id)
        if (!terminal && !run.stopped.get() && (run.paused || outcome?.held == true)) {
            V2PlanService.release(run.id)
            synchronized(run) {
                if (outcome != null && !run.paused && !run.retired && !run.stopped.get()) {
                    val engine = run.engine
                    if (!pending && engine != null && !engine.isActionIssued() &&
                        DisplayRecovery.canReplan(outcome, engine.currentHoldReason()) &&
                        run.nextNote == null && !run.displayChanging.get() && bound() &&
                        !app.appAccess.sensitiveUi && !app.phone.smsLogin.privateLoginActive &&
                        app.getSystemService(android.app.KeyguardManager::class.java)?.isKeyguardLocked == false) {
                        // Reuse executeOne's checkpoint resume. Never resubmit a gesture or amend the goal.
                        run.emptyPlanRetries++
                        android.util.Log.i("MikaPlanV2", "task_id=${run.id} recovery=EMPTY_PLAN retry=${run.emptyPlanRetries}")
                        run.note = ""
                        run.resuming = true
                        mutable.value = run.project(outcome.copy(state = "RUNNING", stageLabel = "重新规划",
                            message = "云端未返回有效动作，正在重新读取页面并规划（${run.emptyPlanRetries}/2）。", thoughtSummary = "", modelSummaryStep = 0))
                        return true
                    }
                    mutable.value = run.project(outcome.copy(unresolved = pending || outcome.unresolved))
                } else if (run.paused && pending) {
                    mutable.value = mutable.value?.copy(unresolved = true,
                        message = "之前的操作结果待核实，未重复执行。")
                }
            }
            // Screen sleep is expected during takeover. Keep the checkpoint and the STOP
            // fence; re-check identity, screen lock, scope and device permissions on resume.
            withTimeoutOrNull(8 * 60 * 60_000L) {
                while (!run.retired && !run.stopped.get() && run.nextNote == null &&
                    run.scope == app.cloud.consentScope) delay(350)
            }
            if (!pending && run.nextNote != null && outcome?.resumeAllowed != false && bound()) {
                synchronized(run) {
                    val next = run.nextNote
                    if (next != null && !run.retired && !run.stopped.get() && active.get() === run) {
                        run.paused = false
                        run.note = next
                        run.nextNote = null
                        run.resuming = true
                        if (next.isNotEmpty()) {
                            // A planning frame without a receipt can be replaced on steering.
                            // Remember the last settled step, not a guessed revision number.
                            val after = mutable.value?.timeline?.lastOrNull { it.result.isNotBlank() }?.step ?: 0
                            run.displayTurns += PlanTurnBoundary(run.transcript.length, after)
                            run.transcript += DISPLAY_AMENDMENT + next
                        }
                        val info = if (next.isEmpty()) "正在核对上次进度和当前页面。" else "已收到补充，保留刚才的发现并调整目标。"
                        mutable.value = mutable.value?.copy(state = "RUNNING", message = info,
                            goal = run.transcript, turnBoundaries = run.displayTurns,
                            stageLabel = "核对进度", thoughtSummary = info, modelSummaryStep = 0)
                        return true
                    }
                }
            }
        }
        V2PlanService.release(run.id)
        val uncertain = pending || runCatching { journal.unresolved(run.scope, run.id) }.getOrDefault(true)
        val cancel = run.stopped.get() || !terminal || outcome?.state in setOf("UNKNOWN", "FAILED")
        val remote = if (cancel && run.attempted) DisplayRecovery.cancelAndCheck(
            cancel = { planState(api.cancelPlanV2(run.id), run.id) },
            status = { planState(api.planStatusV2(run.id), run.id) },
        ) else null
        val result = if (outcome != null && terminal && !run.stopped.get()) {
            if (uncertain && run.folder != null) {
                val reason = "目录操作结果待核实，未自动重试。"
                run.project(outcome.copy(state = "UNKNOWN", unresolved = true, message = reason, thoughtSummary = reason))
            } else run.project(outcome.copy(unresolved = uncertain))
        } else {
            val released = !run.attempted || remote == "CANCELLED"
            val message = when {
                uncertain -> "已有操作的结果需要核实，未重复执行。"
                remote == "FAILED" -> "云端任务已失败，本机已停止操作。"
                remote == "VERIFIED_DONE" -> "云端已完成，本机停止时未取得完整回执，请核对结果。"
                run.targetExited && released -> "目标应用已退出副屏，任务未完成，已停止后续操作。"
                !released -> "已停止后续操作，尚未确认云端取消。"
                !run.attempted -> "已停止，未向云端提交。"
                else -> "本机已停止后续操作，云端已确认取消。"
            }
            val base = mutable.value?.takeIf { it.taskId == run.id }
                ?: PlanStatus(run.id, run.scope, 0, "CANCELLED", message)
            val stoppedState = when {
                uncertain -> "UNKNOWN"
                remote == "FAILED" || (run.targetExited && released) -> "FAILED"
                released -> "CANCELLED"
                else -> "UNKNOWN"
            }
            run.project(base.copy(state = stoppedState, message = message,
                unresolved = uncertain, folderWindow = null, stageLabel = "任务停止", thoughtSummary = message))
        }
        synchronized(run) {
            if (run.scope == app.cloud.consentScope && !run.retired) mutable.value = result
        }
        archive.record(result) { !run.retired && run.scope == app.cloud.consentScope }
        conversations.attachTaskOutcome(run.conversationId, result) { !run.retired && run.scope == app.cloud.consentScope }
        run.auditBridge.finish(result, run.engine?.currentTargetPackage()?.ifBlank { null })
        if (result.verifiedOutcome || result.state in setOf("FAILED", "CANCELLED", "UNKNOWN", "FALSE_DONE", "PARTIAL_DONE")) {
            liveIdentity.clear(run.scope)
        }
        return false
    }

    /** A live, unspent ticket is the only point at which the user's existing
     * tree choice can be amended. Generic history and model replies have no window. */
    fun holdFolder(id: String, marker: String): Boolean {
        val run = active.get()?.takeIf { it.id == id } ?: return false
        synchronized(run) {
            val state = mutable.value?.takeIf { it.taskId == id && it.folderWindow == marker } ?: return false
            val window = run.folderWindow?.takeIf { it.id == marker } ?: return false
            if (active.get() !== run || run.retired || run.stopped.get() || (!state.running && !state.paused) ||
                !window.hold()) return false
            mutable.value = state.copy(state = "PAUSED", stageLabel = "修改分组",
                message = "已暂停 · ${window.batch.summary}。可减少未做数量、取消未开始组、另加一组，或按现状结单。超时会停止。")
            V2PlanService.release(id)
            return true
        }
    }

    fun answerFolder(id: String, marker: String, text: String?): Boolean {
        val run = active.get()?.takeIf { it.id == id } ?: return false
        synchronized(run) {
            val state = mutable.value?.takeIf { it.taskId == id && it.folderWindow == marker && it.paused } ?: return false
            val window = run.folderWindow?.takeIf { it.id == marker } ?: return false
            if (active.get() !== run || run.retired || run.stopped.get() || !state.canResume ||
                run.scope != app.cloud.consentScope || !coord.selection.value.mode.permitsDevice ||
                app.appAccess.sensitiveUi || app.phone.smsLogin.privateLoginActive ||
                text != null && (text.length !in 1..64 || !CloudApi.validIntent(text))) return false
            if (!window.submit(text)) return false
            if (text != null) {
                run.displayTurns += PlanTurnBoundary(run.transcript.length, state.step)
                run.transcript += DISPLAY_AMENDMENT + text
            }
            mutable.value = run.project(state.copy(state = "RUNNING", folderWindow = null, resumeAllowed = false,
                stageLabel = "核对分组", message = "已收到要求，正在核对回执。"))
            return true
        }
    }

    /** Close the handoff fence before the UI opens its correction keyboard.
     * OS calls already issued cannot be recalled or assumed to have failed. */
    fun pause(id: String) = pause(id, securityHold = false)

    internal fun pause(id: String, securityHold: Boolean) {
        val run = active.get()?.takeIf { it.id == id } ?: return
        if (run.folder != null) {
            val marker = mutable.value?.folderWindow
            if (!securityHold && marker != null && holdFolder(id, marker)) return
            stop(id)
            return
        }
        synchronized(run) {
            val state = mutable.value?.takeIf { it.taskId == id && it.running } ?: return
            if (run.stopped.get() || run.paused || run.retired || active.get() !== run) return
            run.paused = true
            run.engine?.wakeForControl("pause")
            run.job?.cancel()
            mutable.value = if (securityHold) state.copy(state = "PAUSED_FOR_HUMAN",
                message = SecondarySession.LOGIN_PREVIEW_HOLD, stageLabel = "安全接管", thoughtSummary = "")
            else state.copy(state = "PAUSED", message = "已暂停，由你接管。继续时会重新查看当前画面。",
                stageLabel = "等待接管", thoughtSummary = "已暂停，保留目标和上次进度。")
            V2PlanService.release(id)
        }
    }

    fun resume(id: String) { request(id, null) }

    fun amend(id: String, text: String): Boolean =
        text.isNotBlank() && request(id, text.trim())

    private fun request(id: String, addition: String?): Boolean {
        val run = active.get()?.takeIf { it.id == id } ?: return false
        // A new wish must never inherit the transient authority of a previous picker.
        if (run.folder != null) {
            val marker = mutable.value?.folderWindow
            if (addition == null && marker != null) return answerFolder(id, marker, null)
            stop(id)
            return false
        }
        synchronized(run) {
            val state = mutable.value?.takeIf { it.taskId == id } ?: return false
            if (!coord.selection.value.mode.permitsDevice || run.stopped.get() || run.retired || run.nextNote != null || active.get() !== run ||
                run.scope != app.cloud.consentScope || state.unresolved) return false
            if (!state.held && (!state.running || addition == null)) return false
            if (!state.resumeAllowed) return false
            if (addition != null && (run.engine?.acceptingRevision == false ||
                    !MikaSafety.permits(ReviewPoint.AMENDMENT, addition) ||
                    !CloudApi.validIntent(addition) || addition.codePointCount(0, addition.length) > 512 ||
                    run.transcript.codePointCount(0, run.transcript.length) + addition.codePointCount(0, addition.length) > 3072))
                return false
            if (state.running && addition != null && run.engine != null) {
                // Live steering without pausing or tearing down VirtualDisplay:
                // client NEVER pre-increments goal_revision_id; Relay increments it cleanly.
                if (run.engine!!.submitLiveRevision(addition)) {
                    val after = state.timeline.lastOrNull { it.result.isNotBlank() }?.step ?: state.step
                    run.displayTurns += PlanTurnBoundary(run.transcript.length, after)
                    run.transcript += DISPLAY_AMENDMENT + addition
                    mutable.value = state.copy(
                        goal = run.transcript,
                        turnBoundaries = run.displayTurns,
                        message = "已收到补充，正在切换方向…",
                        stageLabel = "更新目标",
                        thoughtSummary = "已收到补充，正在切换方向…",
                        modelSummaryStep = 0,
                    )
                    return true
                }
            }
            if (state.running) pause(id)
            run.nextNote = addition.orEmpty()
            return true
        }
    }

    fun toggleDisplay(id: String) {
        val run = active.get()?.takeIf { it.id == id } ?: run {
            SecondarySession.reportSwitchFailed(toSecondary = !SecondarySession.active.value, reason = "当前没有运行中的任务")
            return
        }
        if (run.stopped.get() || run.retired) {
            SecondarySession.reportSwitchFailed(toSecondary = !SecondarySession.active.value, reason = "任务已停止")
            return
        }
        val engine = run.engine
        if (engine == null) {
            val wantSecondary = !SecondarySession.active.value
            run.pendingDisplayTarget = if (wantSecondary) "SECONDARY" else "MAIN"
            SecondarySession.reportPendingSwitch(toSecondary = wantSecondary)
            synchronized(run) {
                val cur = mutable.value?.takeIf { it.taskId == id && it.running }
                if (cur != null) {
                    mutable.value = cur.copy(
                        message = if (wantSecondary) "任务初始化中，就绪后自动切到副屏…" else "任务初始化中，就绪后自动切到主屏…",
                    )
                }
            }
            return
        }
        if (!run.displayChanging.compareAndSet(false, true)) return
        app.appScope.launch(Dispatchers.IO) {
            try {
                if (active.get() === run && !run.stopped.get() && !run.retired && run.engine === engine)
                    engine.toggleDisplay()
            } catch (err: CancellationException) {
                throw err
            } catch (err: Exception) {
                SecondarySession.reportSwitchFailed(
                    toSecondary = !engine.secondary.running,
                    reason = "切换屏幕异常（${err.javaClass.simpleName}）",
                )
            } finally {
                run.displayChanging.set(false)
            }
        }
    }

    internal fun deferEntryBack(id: String, pkg: String, preserve: Boolean): Boolean {
        val run = active.get() ?: return false
        if (run.id != id || run.paused || run.stopped.get() || run.retired) return false
        return run.auditBridge.entryHistory.deferOnce(pkg, preserve)
    }

    internal fun targetExited(id: String) {
        val run = active.get()?.takeIf { it.id == id } ?: return
        synchronized(run) {
            if (active.get() !== run || run.stopped.get() || run.paused || run.retired ||
                mutable.value?.running != true || run.displayChanging.get()) return
            run.targetExited = true
            stop(id)
        }
    }

    fun stop(id: String) {
        next.clear(id)
        val run = active.get()?.takeIf { it.id == id } ?: return
        synchronized(run) {
            if (active.get() !== run || !run.stopped.compareAndSet(false, true)) return
            run.nextNote = null
            run.engine?.wakeForControl("stop")
            run.engine?.secondary?.revoke()
            V2PlanService.release(id)
            val state = mutable.value?.takeIf { it.taskId == id && (it.running || it.held) }
            if (state != null && !run.retired) mutable.value = state.copy(state = "STOPPING",
                stageLabel = "正在停止", folderWindow = null, message = "已停止后续操作，正在核对回执。", thoughtSummary = "")
            run.job?.cancel()
        }
    }

    fun retire() {
        next.clear()
        active.get()?.let { it.retired = true; stop(it.id) }
        mutable.value = null
        recoverable.value = null
        recoverableOfflineState.value = false
        archive.unbind()
        conversations.unbind()
    }

}
