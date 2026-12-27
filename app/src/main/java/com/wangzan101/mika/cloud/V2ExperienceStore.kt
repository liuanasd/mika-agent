package com.wangzan101.mika.cloud

import android.content.Context
import android.content.SharedPreferences
import android.util.AtomicFile
import com.wangzan101.mika.core.learn.memory.SensitiveFilter
import com.wangzan101.mika.settings.KeystoreKeyCipher
import java.io.File
import java.security.MessageDigest
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

internal data class V2ExperienceControlState(
    val learningEnabled: Boolean = true,
    val reuseEnabled: Boolean = true,
)

/**
 * Independent local preferences for Stage 6 experience learning and reuse.
 * Both default ON and strictly honor explicit user opt-out.
 */
internal class V2ExperiencePrefs(private val prefs: SharedPreferences) {
    private val mutable = MutableStateFlow(read())
    val state: StateFlow<V2ExperienceControlState> = mutable.asStateFlow()

    @Volatile var generation: Long = 0
        private set
    val learningEnabled: Boolean get() = mutable.value.learningEnabled
    val reuseEnabled: Boolean get() = mutable.value.reuseEnabled

    private fun read(): V2ExperienceControlState = V2ExperienceControlState(
        learningEnabled = try { prefs.getBoolean(KEY_LEARNING, true) } catch (_: Exception) { true },
        reuseEnabled = try { prefs.getBoolean(KEY_REUSE, true) } catch (_: Exception) { true },
    )

    @Synchronized fun setLearningEnabled(enabled: Boolean): Boolean {
        val ok = try { prefs.edit().putBoolean(KEY_LEARNING, enabled).commit() } catch (_: Exception) { false }
        if (ok) {
            if (!enabled) generation++
            mutable.value = mutable.value.copy(learningEnabled = enabled)
        }
        return ok
    }

    @Synchronized fun setReuseEnabled(enabled: Boolean): Boolean {
        val ok = try { prefs.edit().putBoolean(KEY_REUSE, enabled).commit() } catch (_: Exception) { false }
        if (ok) {
            if (!enabled) generation++
            mutable.value = mutable.value.copy(reuseEnabled = enabled)
        }
        return ok
    }

    companion object {
        const val KEY_LEARNING = "v2_learning_enabled"
        const val KEY_REUSE = "v2_reuse_enabled"
    }
}

@Serializable
internal enum class ExperienceKind {
    SUCCESS_ROUTE,
    FAILURE_REFLECTION,
}

@Serializable
internal data class ExperienceEntry(
    val id: String,
    val packageName: String,
    val signingDigest: String,
    val appVersion: String,
    val locale: String,
    val orientation: String,
    val intentTag: String,
    val pageStructureDigest: String = "",
    val kind: ExperienceKind,
    val entryWaypoints: List<String> = emptyList(),
    val rerouteHints: List<String> = emptyList(),
    val verifiableCondition: String = "",
    val failureReason: String = "",
    val successCount: Int = 0,
    val failureCount: Int = 0,
    val consecutiveFailures: Int = 0,
    val lastRecordedTaskId: String = "",
    val lastVerifiedAtMs: Long = 0L,
    val disabled: Boolean = false,
)

internal enum class ExperienceLifecycleState {
    RECALLED,
    ELIGIBLE,
    APPLIED,
    VERIFIED,
    REJECTED,
}

internal class V2ExperienceSessionTracker(
    val candidates: List<RecalledExperience>,
    val sessionEpoch: Long,
) {
    private val states = linkedMapOf<String, ExperienceLifecycleState>()
    private val reverifyFlags = linkedMapOf<String, Boolean>()
    private val entryById = linkedMapOf<String, ExperienceEntry>()

    init { includeCandidates(candidates) }

    @Synchronized fun includeCandidates(entries: List<RecalledExperience>) {
        entries.forEach { recalled ->
            if (entryById.containsKey(recalled.entry.id)) return@forEach
            entryById[recalled.entry.id] = recalled.entry
            states[recalled.entry.id] = ExperienceLifecycleState.RECALLED
            reverifyFlags[recalled.entry.id] = recalled.requiresReverify
        }
    }

    /** Phase 2: validate recalled candidates against the ACTUAL observed live frame & structure digest. */
    @Synchronized fun evaluateLiveFrame(liveQuery: ExperienceQuery): List<RecalledExperience> {
        val verifiedOrEligible = mutableListOf<RecalledExperience>()
        for (entry in entryById.values) {
            if (entry.packageName != liveQuery.packageName) continue
            val current = states[entry.id]
            val eval = V2ExperienceStore.verifyAgainstLiveFrame(entry, liveQuery)
            if (eval == null) {
                states[entry.id] = ExperienceLifecycleState.REJECTED
                reverifyFlags[entry.id] = true
            } else {
                reverifyFlags[entry.id] = eval.requiresReverify
                if (current != ExperienceLifecycleState.APPLIED) {
                    states[entry.id] = if (eval.requiresReverify) ExperienceLifecycleState.ELIGIBLE else ExperienceLifecycleState.VERIFIED
                }
                verifiedOrEligible.add(eval)
            }
        }
        return verifiedOrEligible
    }

    /** Match a verified/eligible entry's rerouteHints or entryWaypoints against live visible controls.
     * Only verified entries (requiresReverify == false) may be directly applied without re-verification. */
    @Synchronized fun findApplicableWaypointOrReroute(
        packageName: String,
        visibleLabels: List<String>,
    ): Pair<ExperienceEntry, String>? {
        val normLabels = visibleLabels.map { it.trim().lowercase() }.filter { it.length in 2..48 }
        if (normLabels.isEmpty()) return null
        for ((id, entry) in entryById) {
            if (entry.packageName != packageName) continue
            if (states[id] == ExperienceLifecycleState.REJECTED) continue
            if (reverifyFlags[id] != false) continue // Conservative: never blindly apply unverified/structure-changed entries
            val hints = (entry.rerouteHints + entry.entryWaypoints).filter { it.length in 2..48 }
            for (hint in hints) {
                val h = hint.lowercase()
                if (normLabels.any { it == h || it.contains(h) }) {
                    return entry to hint
                }
            }
        }
        return null
    }

    // Only rank an existing unique live control. A prior success never authorizes input.
    @Synchronized fun rankedWaypoint(pkg: String, tag: String, items: List<PlanControl>): Pair<String, PlanControl>? {
        for ((id, entry) in entryById) {
            if (entry.packageName != pkg || tag.isBlank() || entry.intentTag != tag ||
                entry.kind != ExperienceKind.SUCCESS_ROUTE || states[id] != ExperienceLifecycleState.VERIFIED ||
                reverifyFlags[id] != false) continue
            val hint = entry.entryWaypoints.singleOrNull()?.takeIf { it.startsWith("nav_") } ?: continue
            val item = items.singleOrNull { V2ExperienceStore.navigationToken(it) == hint } ?: continue
            return id to item
        }
        return null
    }

    @Synchronized fun markApplied(entryId: String): Boolean {
        val st = states[entryId] ?: return false
        if (st == ExperienceLifecycleState.REJECTED) return false
        if (reverifyFlags[entryId] != false) return false
        states[entryId] = ExperienceLifecycleState.APPLIED
        return true
    }

    @Synchronized fun stateOf(entryId: String): ExperienceLifecycleState? = states[entryId]
    @Synchronized fun requiresReverify(entryId: String): Boolean = reverifyFlags[entryId] ?: true
    @Synchronized fun appliedIds(): Set<String> = states.filterValues { it == ExperienceLifecycleState.APPLIED }.keys.toSet()

    @Synchronized fun telemetrySummary(): String {
        val recalled = states.size
        val eligible = states.values.count { it == ExperienceLifecycleState.ELIGIBLE }
        val applied = states.values.count { it == ExperienceLifecycleState.APPLIED }
        val verified = states.values.count { it == ExperienceLifecycleState.VERIFIED }
        val rejected = states.values.count { it == ExperienceLifecycleState.REJECTED }
        return "recalled=$recalled eligible=$eligible applied=$applied verified=$verified rejected=$rejected"
    }
}

internal data class ExperienceQuery(
    val packageName: String,
    val signingDigest: String,
    val appVersion: String,
    val locale: String = "",
    val orientation: String = "",
    val intentTag: String = "",
    val pageStructureDigest: String = "",
)

internal data class RecalledExperience(
    val entry: ExperienceEntry,
    val requiresReverify: Boolean,
)

internal interface V2ExperienceStorage {
    fun load(): List<ExperienceEntry>
    fun save(entries: List<ExperienceEntry>)
    fun clear()
}

internal class InMemoryV2ExperienceStorage : V2ExperienceStorage {
    private var entries: List<ExperienceEntry> = emptyList()
    override fun load(): List<ExperienceEntry> = entries
    override fun save(entries: List<ExperienceEntry>) { this.entries = entries }
    override fun clear() { entries = emptyList() }
}

internal class EncryptedV2ExperienceStorage(context: Context) : V2ExperienceStorage {
    private val key = KeystoreKeyCipher("mika-v2-experience-v2")
    private val file = AtomicFile(File(context.noBackupFilesDir, "mika-v2-experience-v2.bin"))
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

    override fun load(): List<ExperienceEntry> {
        if (!file.baseFile.exists()) return emptyList()
        return runCatching {
            val encrypted = file.openRead().use {
                check(it.channel.size() in 1L..262_144L)
                it.readBytes()
            }
            json.decodeFromString<List<ExperienceEntry>>(key.decrypt(encrypted).decodeToString())
        }.getOrElse {
            runCatching { file.delete() }
            emptyList()
        }
    }

    override fun save(entries: List<ExperienceEntry>) {
        runCatching {
            val raw = json.encodeToString(entries).encodeToByteArray()
            check(raw.size < 262_144)
            val encrypted = key.encrypt(raw)
            val out = file.startWrite()
            try {
                out.write(encrypted)
                file.finishWrite(out)
            } catch (e: Exception) {
                file.failWrite(out)
                throw e
            }
        }
    }

    override fun clear() {
        runCatching { file.delete() }
    }
}

/**
 * Local Keystore-encrypted experience & failure-reflection store for V2 planning.
 *
 * Safety invariants:
 * - Zero credentials, OTPs, IDs, payment data, or raw screen coordinates.
 * - Signer mismatch hard-rejects recall (never reuse across re-signed apps).
 * - App version or page structure change flags `requiresReverify = true`.
 * - Failed paths are never promoted to `SUCCESS_ROUTE`.
 * - Repeated failures automatically disable the entry.
 */
internal class V2ExperienceStore(
    private val storage: V2ExperienceStorage,
    private val prefs: V2ExperiencePrefs,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val lock = Any()
    private val cache by lazy { storage.load().toMutableList() }
    private val revokedIds = mutableSetOf<String>()
    private var revocationEpoch = 0L
    private val clearEpoch: Long get() = revocationEpoch + prefs.generation
    fun reuseCurrent(epoch: Long) = synchronized(lock) { prefs.reuseEnabled && epoch == clearEpoch }

    fun currentEpoch(): Long = synchronized(lock) { clearEpoch }

    private fun ensureLoaded(): MutableList<ExperienceEntry> = cache

    fun recordSuccess(
        packageName: String,
        signingDigest: String,
        appVersion: String,
        locale: String,
        orientation: String,
        intentTag: String,
        pageStructureDigest: String = "",
        entryWaypoints: List<String> = emptyList(),
        verifiableCondition: String = "",
        taskId: String = "",
        sessionEpoch: Long = currentEpoch(),
    ): ExperienceEntry? = synchronized(lock) {
        // Re-check live preference and clear epoch so opt-out/clear during a task never gets overwritten.
        if (!prefs.learningEnabled || sessionEpoch < clearEpoch) return null
        val sanitizedWaypoints = entryWaypoints.map { it.trim() }.filter { it.isNotEmpty() }.take(8)
        if (!isSafeForStorage(packageName, signingDigest, intentTag, verifiableCondition, sanitizedWaypoints)) {
            return null
        }
        val list = ensureLoaded()
        val now = clock()
        // Never promote an existing FAILURE_REFLECTION directly into a SUCCESS_ROUTE.
        val existingIdx = list.indexOfFirst {
            it.kind == ExperienceKind.SUCCESS_ROUTE &&
                it.packageName == packageName &&
                it.signingDigest == signingDigest &&
                it.intentTag == intentTag
        }
        val saved = if (existingIdx >= 0) {
            val prev = list[existingIdx]
            // Never double-count the same taskId.
            if (taskId.isNotBlank() && prev.lastRecordedTaskId == taskId) return prev
            val nextSuccess = prev.successCount + 1
            val updated = prev.copy(
                appVersion = appVersion,
                locale = locale,
                orientation = orientation,
                // A previous waypoint belongs to the previous page/version only.
                pageStructureDigest = pageStructureDigest,
                entryWaypoints = sanitizedWaypoints,
                verifiableCondition = verifiableCondition.ifBlank { prev.verifiableCondition },
                successCount = nextSuccess,
                consecutiveFailures = 0,
                lastRecordedTaskId = taskId.ifBlank { prev.lastRecordedTaskId },
                lastVerifiedAtMs = now,
                disabled = shouldDisable(nextSuccess, prev.failureCount, 0),
            )
            list[existingIdx] = updated
            updated
        } else {
            val created = ExperienceEntry(
                id = "exp_" + UUID.randomUUID().toString().replace("-", "").take(16),
                packageName = packageName,
                signingDigest = signingDigest,
                appVersion = appVersion,
                locale = locale,
                orientation = orientation,
                intentTag = intentTag,
                pageStructureDigest = pageStructureDigest,
                kind = ExperienceKind.SUCCESS_ROUTE,
                entryWaypoints = sanitizedWaypoints,
                verifiableCondition = verifiableCondition.take(120),
                successCount = 1,
                failureCount = 0,
                consecutiveFailures = 0,
                lastRecordedTaskId = taskId,
                lastVerifiedAtMs = now,
                disabled = false,
            )
            list.add(created)
            trimLocked(list)
            created
        }
        storage.save(list.toList())
        saved
    }

    fun recordFailure(
        packageName: String,
        signingDigest: String,
        appVersion: String,
        locale: String,
        orientation: String,
        intentTag: String,
        failureReason: String,
        rerouteHints: List<String> = emptyList(),
        pageStructureDigest: String = "",
        failureCode: String = "",
        taskId: String = "",
        sessionEpoch: Long = currentEpoch(),
    ): ExperienceEntry? = synchronized(lock) {
        if (!prefs.learningEnabled || sessionEpoch < clearEpoch) return null
        if (isInfrastructureFailure(failureCode, failureReason)) return null
        val sanitizedHints = rerouteHints.map { it.trim() }.filter { it.isNotEmpty() }.take(6)
        if (!isSafeForStorage(packageName, signingDigest, intentTag, failureReason, sanitizedHints)) {
            return null
        }
        val list = ensureLoaded()
        val now = clock()
        val existingIdx = list.indexOfFirst {
            it.kind == ExperienceKind.FAILURE_REFLECTION &&
                it.packageName == packageName &&
                it.signingDigest == signingDigest &&
                it.intentTag == intentTag &&
                it.failureReason == failureReason.take(120)
        }
        val saved = if (existingIdx >= 0) {
            val prev = list[existingIdx]
            if (taskId.isNotBlank() && prev.lastRecordedTaskId == taskId) return prev
            val nextFail = prev.failureCount + 1
            val updated = prev.copy(
                appVersion = appVersion,
                locale = locale,
                orientation = orientation,
                pageStructureDigest = pageStructureDigest.ifBlank { prev.pageStructureDigest },
                rerouteHints = (prev.rerouteHints + sanitizedHints).distinct().take(6),
                failureCount = nextFail,
                consecutiveFailures = prev.consecutiveFailures + 1,
                lastRecordedTaskId = taskId.ifBlank { prev.lastRecordedTaskId },
                lastVerifiedAtMs = now,
            )
            list[existingIdx] = updated
            updated
        } else {
            val created = ExperienceEntry(
                id = "exp_" + UUID.randomUUID().toString().replace("-", "").take(16),
                packageName = packageName,
                signingDigest = signingDigest,
                appVersion = appVersion,
                locale = locale,
                orientation = orientation,
                intentTag = intentTag,
                pageStructureDigest = pageStructureDigest,
                kind = ExperienceKind.FAILURE_REFLECTION,
                rerouteHints = sanitizedHints,
                failureReason = failureReason.take(120),
                successCount = 0,
                failureCount = 1,
                consecutiveFailures = 1,
                lastRecordedTaskId = taskId,
                lastVerifiedAtMs = now,
                disabled = false,
            )
            list.add(created)
            trimLocked(list)
            created
        }
        storage.save(list.toList())
        saved
    }

    fun recordOutcome(
        id: String,
        succeeded: Boolean,
        taskId: String = "",
        sessionEpoch: Long = currentEpoch(),
    ): ExperienceEntry? = synchronized(lock) {
        if (!prefs.learningEnabled || sessionEpoch < clearEpoch || id in revokedIds) return null
        val list = ensureLoaded()
        val idx = list.indexOfFirst { it.id == id }
        if (idx < 0) return null
        val prev = list[idx]
        if (taskId.isNotBlank() && prev.lastRecordedTaskId == taskId) return prev
        // Never turn a FAILURE_REFLECTION into a SUCCESS_ROUTE via outcome feedback.
        val nextSuccess = if (succeeded && prev.kind == ExperienceKind.SUCCESS_ROUTE) prev.successCount + 1 else prev.successCount
        val nextFail = if (!succeeded) prev.failureCount + 1 else prev.failureCount
        val nextConsecutiveFail = if (succeeded) 0 else prev.consecutiveFailures + 1
        val disabled = prev.kind == ExperienceKind.SUCCESS_ROUTE && shouldDisable(nextSuccess, nextFail, nextConsecutiveFail)
        val updated = prev.copy(
            successCount = nextSuccess,
            failureCount = nextFail,
            consecutiveFailures = nextConsecutiveFail,
            lastRecordedTaskId = taskId.ifBlank { prev.lastRecordedTaskId },
            lastVerifiedAtMs = clock(),
            disabled = prev.disabled || disabled,
        )
        list[idx] = updated
        storage.save(list.toList())
        updated
    }

    fun recall(query: ExperienceQuery): List<RecalledExperience> = synchronized(lock) {
        if (!prefs.reuseEnabled) return emptyList()
        if (query.packageName.isBlank() || query.signingDigest.isBlank()) return emptyList()
        ensureLoaded().asSequence()
            .filter { !it.disabled }
            .filter { it.packageName == query.packageName }
            // Hard safety fence: never reuse across different signing certificates.
            .filter { it.signingDigest == query.signingDigest }
            .filter { query.intentTag.isBlank() || it.intentTag.isBlank() || it.intentTag == query.intentTag }
            .mapNotNull { entry -> verifyAgainstLiveFrame(entry, query) }
            .sortedWith(
                compareBy<RecalledExperience>(
                    { it.requiresReverify },
                    { it.entry.kind != ExperienceKind.SUCCESS_ROUTE },
                    { -(it.entry.successCount - it.entry.failureCount) },
                    { -it.entry.lastVerifiedAtMs },
                ),
            )
            .take(8)
            .toList()
    }

    fun listAll(): List<ExperienceEntry> = synchronized(lock) {
        ensureLoaded().sortedByDescending { it.lastVerifiedAtMs }
    }

    fun revoke(id: String): Boolean = synchronized(lock) {
        revocationEpoch++
        revokedIds.add(id)
        val list = ensureLoaded()
        val removed = list.removeAll { it.id == id }
        if (removed) {
            if (list.isEmpty()) storage.clear() else storage.save(list.toList())
        }
        removed
    }

    fun clearAll() = synchronized(lock) {
        revocationEpoch++
        revokedIds.clear()
        ensureLoaded().clear()
        storage.clear()
    }

    private fun trimLocked(list: MutableList<ExperienceEntry>) {
        if (list.size <= MAX_ENTRIES) return
        val keep = list.sortedWith(
            compareByDescending<ExperienceEntry> { !it.disabled }
                .thenByDescending { it.lastVerifiedAtMs },
        ).take(MAX_ENTRIES)
        list.clear()
        list.addAll(keep)
    }

    companion object {
        const val MAX_ENTRIES = 120
        private val COORD_PATTERN = Regex("""\b\d{3,4}\s*[,x×]\s*\d{3,4}\b""")
        private val SENSITIVE_WORD = Regex(
            """(?:密码|口令|验证码|动态码|校验码|支付密码|银行卡|身份证|cvv|cvc|otp|password|passcode|api[-_ ]?key|secret|token)""",
            RegexOption.IGNORE_CASE,
        )

        /** Distinguish consecutive failures (immediate demote at 3) vs cumulative failures over many runs. */
        internal fun shouldDisable(successCount: Int, failureCount: Int, consecutiveFailures: Int = failureCount): Boolean =
            consecutiveFailures >= 3 || (failureCount >= 5 && failureCount > successCount * 2)

        /** Validate one recalled entry against a live frame query. Conservative when live structure is unavailable. */
        internal fun verifyAgainstLiveFrame(entry: ExperienceEntry, query: ExperienceQuery): RecalledExperience? {
            if (entry.disabled) return null
            if (entry.packageName != query.packageName) return null
            if (entry.signingDigest.isBlank() || entry.signingDigest != query.signingDigest) return null
            val versionMismatch = query.appVersion.isBlank() || entry.appVersion != query.appVersion ||
                (query.orientation.isNotBlank() && entry.orientation != query.orientation) ||
                (query.locale.isNotBlank() && entry.locale != query.locale)
            // Conservative policy: if entry recorded a structure digest, missing or differing live structure requires re-verification.
            val structureNeedsReverify = entry.pageStructureDigest.isBlank() ||
                query.pageStructureDigest.isBlank() || entry.pageStructureDigest != query.pageStructureDigest
            return RecalledExperience(
                entry = entry,
                requiresReverify = versionMismatch || structureNeedsReverify,
            )
        }

        internal fun navigationToken(item: PlanControl): String? {
            val label = item.text.trim()
            if (!item.clickable || item.editable || item.protectedParent || item.checked != null ||
                label.length !in 2..48 || containsSensitiveOrCoordinate(label)) return null
            val key = listOf(item.resource, item.role, label).joinToString("|")
            return "nav_" + MessageDigest.getInstance("SHA-256").digest(key.toByteArray())
                .take(12).joinToString("") { "%c%c".format('a' + ((it.toInt() and 255) shr 4), 'a' + (it.toInt() and 15)) }
        }

        internal fun intentTag(goal: String): String {
            val normalized = goal.trim().lowercase().replace(Regex("""\s+"""), " ").take(120)
            if (normalized.isEmpty()) return ""
            return "it_" + MessageDigest.getInstance("SHA-256")
                .digest(normalized.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
                .take(12)
        }

        /** Structural digest of role + resource IDs only (never raw user text or PII). */
        internal fun structureDigest(packageName: String, structuralTokens: List<String>): String {
            if (packageName.isBlank()) return ""
            val normalized = structuralTokens
                .asSequence()
                .map { it.trim().take(64) }
                .filter { it.isNotEmpty() && !containsSensitiveOrCoordinate(it) }
                .distinct()
                .sorted()
                .take(32)
                .joinToString("|")
            if (normalized.isEmpty()) return ""
            val payload = "$packageName::$normalized"
            return "st_" + MessageDigest.getInstance("SHA-256")
                .digest(payload.toByteArray(Charsets.UTF_8))
                .joinToString("") { "%02x".format(it.toInt() and 255) }
                .take(16)
        }

        private val INFRA_FAILURE_CODES = setOf(
            "PROTOCOL_REJECTED",
            "MODEL_UPSTREAM_UNAVAILABLE",
            "MODEL_UNAVAILABLE",
            "MODEL_UPSTREAM_RATE_LIMITED",
            "MODEL_UPSTREAM_TIMEOUT",
            "CONVERSATION_UNAVAILABLE",
            "DEVICE_BUSY",
            "SESSION_CHANGED",
            "CLOUD_OFFLINE",
            "DEVICE_NOT_ACTIVATED",
            "DEVICE_IDENTITY_CHANGED",
        )

        private val INFRA_FAILURE_TEXT = Regex(
            """(?:502|503|504|429|409|设备状态或授权已变化|云端模型服务暂时不可用|此设备已有任务|暂时限流|未收到可核验的云端|网络|超时)""",
            RegexOption.IGNORE_CASE,
        )

        /** Cloud/transport/session outages are not app navigation lessons and must not pollute experience store. */
        internal fun isInfrastructureFailure(code: String, reason: String): Boolean {
            if (code.trim().uppercase() in INFRA_FAILURE_CODES) return true
            return INFRA_FAILURE_TEXT.containsMatchIn(reason)
        }

        internal fun containsSensitiveOrCoordinate(text: String): Boolean {
            if (text.isBlank()) return false
            return SensitiveFilter.hitPortrait(text) != null ||
                SENSITIVE_WORD.containsMatchIn(text) ||
                COORD_PATTERN.containsMatchIn(text)
        }

        private fun isSafeForStorage(
            packageName: String,
            signingDigest: String,
            intentTag: String,
            detail: String,
            items: List<String>,
        ): Boolean {
            if (packageName.isBlank() || signingDigest.isBlank() || intentTag.isBlank()) return false
            if (containsSensitiveOrCoordinate(detail)) return false
            if (items.any { containsSensitiveOrCoordinate(it) }) return false
            return true
        }
    }
}
