package com.wangzan101.mika.cloud

import android.content.Context
import android.util.AtomicFile
import com.wangzan101.mika.settings.KeystoreKeyCipher
import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/** Durable local loop state. Not an execution grant and not a replay log. */
@Serializable
internal data class V2LiveRecord(
    val scope: String,
    val taskId: String,
    val goal: String,
    val conversationId: String = "",
    val attempted: Boolean = false,
    val startedAt: Long = 0L,
    val subgoals: List<String> = emptyList(),
    val completedSubgoals: Int = 0,
    val recentTurns: List<String> = emptyList(),
    val visualIds: List<String> = emptyList(),
    val checkpoint: String = "",
    val revision: Int = 1,
    val acceptedStep: Int = 0,
    // Stage 4/5 extended durable recovery fields (backward-compatible defaults)
    val localRunId: String = "",
    val subgoalItems: List<V2SubgoalSnapshot> = emptyList(),
    val lastActionId: String = "",
    val actionIssued: Boolean = false,
    val actionConfirmed: Boolean = false,
    val uncertainEffect: Boolean = false,
    val holdReason: String = "",
    val paused: Boolean = false,
    val targetPackage: String = "",
    val appVersionCode: Int = 0,
    val terminalState: String = "",
    val updatedAtMs: Long = 0L,
    val secondaryPreferred: Boolean = false,
    val resumedFromRunId: String = "",
    val confirmedReceipt: PlanReceipt? = null,
)

internal class V2LiveIdentity(private val app: Context) {
    private val key = KeystoreKeyCipher("mika-plan-live-v2")
    private val disk = Any()
    private val json = Json { ignoreUnknownKeys = true }

    private fun file(scope: String): AtomicFile {
        require(Regex("[0-9a-f]{64}").matches(scope))
        return AtomicFile(File(app.noBackupFilesDir, "mika-plan-live-$scope.bin"))
    }

    fun read(scope: String): V2LiveRecord? = synchronized(disk) {
        if (!Regex("[0-9a-f]{64}").matches(scope)) return null
        val target = file(scope)
        if (!target.baseFile.exists()) return null
        val decoded = runCatching {
            val encrypted = target.openRead().use {
                check(it.channel.size() in 1L..32_768L)
                it.readBytes()
            }
            json.decodeFromString<V2LiveRecord>(key.decrypt(encrypted).decodeToString())
                .takeIf { it.scope == scope && it.taskId.startsWith("task_") && it.goal.isNotBlank() }
        }.getOrNull()
        if (decoded == null) {
            // Quarantine/remove corrupted or mismatched record so startup never crashes or blind-resumes.
            runCatching { target.delete() }
        }
        return decoded
    }

    fun write(record: V2LiveRecord) {
        synchronized(disk) {
            if (!Regex("[0-9a-f]{64}").matches(record.scope) || record.goal.isBlank()) return
            runCatching {
                val raw = json.encodeToString(record).encodeToByteArray()
                check(raw.size < 32_768)
                val data = key.encrypt(raw)
                val target = file(record.scope)
                val out = target.startWrite()
                try {
                    out.write(data)
                    target.finishWrite(out)
                } catch (e: Exception) {
                    target.failWrite(out)
                    throw e
                }
            }
        }
    }

    fun clear(scope: String) {
        synchronized(disk) {
            if (!Regex("[0-9a-f]{64}").matches(scope)) return
            runCatching { file(scope).delete() }
        }
    }

    fun present(scope: String): Boolean = synchronized(disk) {
        Regex("[0-9a-f]{64}").matches(scope) && file(scope).baseFile.exists()
    }
}

/**
 * Pure reconciliation policy for process-death recovery and long-task continuation.
 * Cloud SQLite checkpoint is the primary source of truth; local stop/cancel fences
 * always win; uncertain write actions are never blindly replayed.
 */
internal object V2RecoveryReconciler {
    enum class Decision {
        NONE,
        CLEAR_TERMINAL,
        CLEAR_CANCELLED_STOP_FENCE,
        CLEAR_CORRUPTED,
        ACCOUNT_MISMATCH,
        HOLD_UNCERTAIN_ACTION,
        WAIT_OFFLINE,
        RESUME_READY,
    }

    data class CloudSnapshot(
        val taskId: String,
        val state: String,
        val step: Int = 0,
        val checkpointId: String = "",
        val revision: Int = 1,
        val checkpointMode: String = "",
    )

    data class Outcome(
        val decision: Decision,
        val mergedRecord: V2LiveRecord? = null,
        val requiresFreshObservation: Boolean = true,
        val requiresFreshDisplay: Boolean = false,
        val versionChanged: Boolean = false,
        val reason: String = "",
    )

    private val terminalStates = setOf("VERIFIED_DONE", "CANCELLED", "FAILED", "FALSE_DONE", "PARTIAL_DONE")
    private val taskIdPattern = Regex("^task_[0-9a-f]{32}$")
    private val checkpointPattern = Regex("^cp_[0-9a-f]{32}$")

    fun reconcile(
        saved: V2LiveRecord?,
        expectedScope: String,
        locallyStopped: Boolean,
        journalUnresolved: Boolean,
        cloud: CloudSnapshot?,
        cloudOffline: Boolean,
        currentAppVersion: Int,
        alreadyActiveTaskId: String? = null,
    ): Outcome {
        if (saved == null) {
            return Outcome(Decision.NONE, reason = "no_local_record")
        }
        if (!taskIdPattern.matches(saved.taskId) || saved.goal.isBlank() ||
            !Regex("[0-9a-f]{64}").matches(saved.scope)
        ) {
            return Outcome(Decision.CLEAR_CORRUPTED, reason = "invalid_local_identity")
        }
        if (saved.scope != expectedScope) {
            return Outcome(Decision.ACCOUNT_MISMATCH, reason = "scope_mismatch")
        }
        // Prevent duplicate recovery when the same task is already active in this process.
        if (alreadyActiveTaskId != null && alreadyActiveTaskId == saved.taskId) {
            return Outcome(Decision.NONE, reason = "already_running")
        }
        // Stop/cancel always has highest priority: never resurrect a stopped task.
        if (locallyStopped) {
            return Outcome(Decision.CLEAR_CANCELLED_STOP_FENCE, reason = "local_stop_fence")
        }
        if (saved.terminalState in terminalStates) {
            return Outcome(Decision.CLEAR_TERMINAL, reason = "local_terminal_${saved.terminalState.lowercase()}")
        }
        if (cloud != null && cloud.taskId == saved.taskId && cloud.state in terminalStates) {
            return Outcome(Decision.CLEAR_TERMINAL, reason = "cloud_terminal_${cloud.state.lowercase()}")
        }
        // Never blindly replay a write operation whose native outcome is uncertain.
        val uncertainAction = saved.uncertainEffect || journalUnresolved ||
            (saved.actionIssued && !saved.actionConfirmed)
        if (uncertainAction) {
            return Outcome(
                decision = Decision.HOLD_UNCERTAIN_ACTION,
                mergedRecord = saved.copy(uncertainEffect = true, holdReason = "UNCERTAIN_ACTION"),
                requiresFreshObservation = true,
                requiresFreshDisplay = false,
                reason = "uncertain_write_effect",
            )
        }
        if (cloudOffline || cloud == null) {
            return Outcome(
                decision = Decision.WAIT_OFFLINE,
                mergedRecord = saved,
                requiresFreshObservation = true,
                requiresFreshDisplay = saved.secondaryPreferred,
                reason = "cloud_unreachable",
            )
        }
        if (cloud.taskId != saved.taskId) {
            return Outcome(Decision.CLEAR_CORRUPTED, reason = "cloud_task_id_mismatch")
        }
        if (cloud.state == "NOT_FOUND") {
            // The first exchange may never have reached Relay. Only a pristine task
            // can restart at step one. Recheck status on resume using its original ID.
            // Folder grants belong to the original picker session, never a GUI restart.
            if (!picksFolder(saved.goal) && !isGroupedFolderWish(saved.goal) &&
                saved.acceptedStep == 0 && saved.checkpoint.isEmpty() && saved.revision == 1 &&
                !saved.actionIssued && !saved.actionConfirmed && saved.lastActionId.isBlank() &&
                saved.confirmedReceipt == null && saved.completedSubgoals == 0) {
                return Outcome(Decision.RESUME_READY, saved.copy(attempted = true, visualIds = emptyList()),
                    requiresFreshDisplay = saved.secondaryPreferred, reason = "unclaimed_first_step")
            }
            return Outcome(Decision.HOLD_UNCERTAIN_ACTION,
                saved.copy(uncertainEffect = true, visualIds = emptyList(), holdReason = "CHECKPOINT_MISSING"),
                reason = "missing_remote_checkpoint")
        }
        if (cloud.state !in setOf("RUNNING", "PAUSED_FOR_HUMAN")) {
            return Outcome(Decision.CLEAR_TERMINAL, reason = "cloud_non_resumable_${cloud.state.lowercase()}")
        }
        val validCloudCp = cloud.checkpointId.takeIf { checkpointPattern.matches(it) }.orEmpty()
        val validSavedCp = saved.checkpoint.takeIf { checkpointPattern.matches(it) }.orEmpty()
        // Cloud SQLite checkpoint is the authoritative source of truth.
        // If local phone progressed past cloud's accepted step, NEVER skip ahead via maxOf:
        // hold as uncertain so no unconfirmed step is skipped or blindly replayed.
        if (saved.attempted && saved.acceptedStep > cloud.step) {
            return Outcome(
                decision = Decision.HOLD_UNCERTAIN_ACTION,
                mergedRecord = saved.copy(
                    checkpoint = validCloudCp.ifBlank { validSavedCp },
                    acceptedStep = cloud.step,
                    revision = cloud.revision.coerceAtLeast(1),
                    uncertainEffect = true,
                    holdReason = "LOCAL_AHEAD_OF_CLOUD",
                    visualIds = emptyList(),
                ),
                requiresFreshObservation = true,
                requiresFreshDisplay = false,
                reason = "local_ahead_of_cloud_step",
            )
        }
        val receipt = saved.confirmedReceipt?.takeIf {
            cloud.checkpointMode == "RECEIPT" && validCloudCp.isNotBlank() && validSavedCp == validCloudCp &&
                saved.acceptedStep == cloud.step && saved.revision == cloud.revision && saved.actionConfirmed &&
                it.id.isNotBlank() && it.result in setOf("APPLIED", "NO_CHANGE")
        }
        if (cloud.checkpointMode == "RECEIPT" && receipt == null) {
            return Outcome(Decision.HOLD_UNCERTAIN_ACTION,
                mergedRecord = saved.copy(uncertainEffect = true, holdReason = "MISSING_RECEIPT"),
                reason = "missing_bound_receipt")
        }
        val mergedCp = validCloudCp.ifBlank { validSavedCp }
        val mergedStep = cloud.step.coerceAtLeast(0)
        val mergedRevision = cloud.revision.coerceAtLeast(1)
        val versionChanged = saved.appVersionCode > 0 && currentAppVersion > 0 && saved.appVersionCode != currentAppVersion
        val merged = saved.copy(
            attempted = true,
            confirmedReceipt = receipt,
            checkpoint = mergedCp,
            acceptedStep = mergedStep,
            revision = mergedRevision,
            paused = saved.paused || cloud.state == "PAUSED_FOR_HUMAN",
            // Old frame IDs and Display IDs are NEVER reused after process restart.
            visualIds = emptyList(),
        )
        return Outcome(
            decision = Decision.RESUME_READY,
            mergedRecord = merged,
            requiresFreshObservation = true,
            requiresFreshDisplay = saved.secondaryPreferred,
            versionChanged = versionChanged,
            reason = if (cloud.state == "PAUSED_FOR_HUMAN") "cloud_paused" else "cloud_running",
        )
    }
}
