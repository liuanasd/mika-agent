package com.wangzan101.mika.cloud

import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Last-five sanitized turn memory kept on the phone.
 * After a Relay restart the phone can still describe recent steps without
 * claiming to hold old screenshots. No JPEG, node tree or typed secrets.
 */
internal class V2TurnMemory {
    @Serializable
    data class Turn(
        val step: Int,
        val pkg: String,
        val action: String,
        val result: String,
        val labelDigest: String,
        val subgoalId: String = "",
    )

    private val turns = ArrayDeque<Turn>()

    @Synchronized fun record(
        step: Int,
        pkg: String,
        action: String,
        result: String,
        labels: List<String>,
        subgoalId: String = "",
        obscured: Boolean = false,
    ) {
        if (step <= 0 || obscured) return
        if (pkg.isBlank() && action.isBlank()) return
        val digest = labels.asSequence()
            .map { it.trim() }
            .filter { it.length in 2..24 && PlanPrivacy.safeLabel(it, 24) && !PlanPrivacy.protected(it) }
            .take(6)
            .joinToString("|")
            .take(96)
        val next = Turn(
            step = step,
            pkg = pkg.take(80),
            action = action.take(24),
            result = result.take(24),
            labelDigest = digest,
            subgoalId = subgoalId.take(32),
        )
        val existing = turns.indexOfFirst { it.step == step }
        if (existing >= 0) turns[existing] = next else turns.addLast(next)
        while (turns.size > 5) turns.removeFirst()
    }

    @Synchronized fun snapshot(): List<Turn> = turns.toList()

    @Synchronized fun serialize(): List<String> =
        turns.map { Json.encodeToString(it) }

    @Synchronized fun summary(): String =
        turns.joinToString("；") { "第${it.step}步 ${it.pkg} ${it.action} ${it.result}" }.take(240)

    @Synchronized fun restore(lines: List<String>) {
        turns.clear()
        lines.takeLast(5).forEachIndexed { index, line ->
            val decoded = if (line.trimStart().startsWith("{")) {
                runCatching { Json.decodeFromString<Turn>(line) }.getOrNull()
            } else null
            if (decoded != null && decoded.step > 0) {
                turns.addLast(decoded)
            } else if (line.isNotBlank()) {
                turns.addLast(Turn(index + 1, "", "resume", "TEXT", line.take(96)))
            }
        }
    }
}

/**
 * Last-five visual frame identities kept on the phone. Never stores JPEG bytes.
 * Strictly distinguishes phone-side frame references from Relay in-memory JPEG cache;
 * after a Relay restart or reconnect, old references are invalidated and the first
 * resumed step MUST capture a fresh live frame.
 */
internal class V2VisualMemory {
    @Serializable
    data class FrameRef(
        val frameId: String,
        val step: Int = 0,
        val displayId: Int = 0,
        val dHash: String = "",
        val valid: Boolean = true,
    )

    private val refs = ArrayDeque<FrameRef>()
    private var relayInvalidated = false

    @Synchronized fun record(frameId: String) {
        recordFrame(frameId = frameId, step = 0, displayId = 0, dHash = "", obscured = false)
    }

    @Synchronized fun recordFrame(
        frameId: String,
        step: Int,
        displayId: Int,
        dHash: String = "",
        obscured: Boolean = false,
    ): Boolean {
        if (frameId.isBlank() || obscured) return false
        val cleanId = frameId.take(64)
        val cleanHash = dHash.take(64)
        val last = refs.lastOrNull()
        if (last != null && last.valid && (last.frameId == cleanId ||
                (cleanHash.isNotBlank() && last.dHash == cleanHash && last.displayId == displayId))) {
            return false
        }
        refs.addLast(FrameRef(cleanId, step, displayId, cleanHash, valid = true))
        relayInvalidated = false
        while (refs.size > 5) refs.removeFirst()
        return true
    }

    @Synchronized fun snapshot(): List<String> = refs.map { it.frameId }
    @Synchronized fun frameRefs(): List<FrameRef> = refs.toList()
    @Synchronized fun validFrameCount(): Int = refs.count { it.valid }

    @Synchronized fun invalidateAfterRelayRestart() {
        if (refs.isNotEmpty()) {
            val invalidated = refs.map { it.copy(valid = false) }
            refs.clear()
            invalidated.forEach { refs.addLast(it) }
        }
        relayInvalidated = true
    }

    @Synchronized fun requiresFreshObservation(): Boolean =
        relayInvalidated || (refs.isNotEmpty() && refs.lastOrNull()?.valid != true)

    @Synchronized fun restore(frameIds: List<String>) {
        refs.clear()
        frameIds.takeLast(5).forEach { id ->
            if (id.isNotBlank()) refs.addLast(FrameRef(id.take(64), valid = false))
        }
        if (refs.isNotEmpty()) relayInvalidated = true
    }

    @Synchronized fun restoreRefs(saved: List<FrameRef>) {
        refs.clear()
        saved.takeLast(5).forEach { ref ->
            if (ref.frameId.isNotBlank()) refs.addLast(ref.copy(valid = false))
        }
        if (refs.isNotEmpty()) relayInvalidated = true
    }

    @Synchronized fun lostAfterRelayRestart(): Boolean =
        relayInvalidated || refs.isNotEmpty()
}
