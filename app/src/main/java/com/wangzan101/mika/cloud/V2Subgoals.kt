package com.wangzan101.mika.cloud

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
internal enum class SubgoalState {
    PENDING,
    IN_PROGRESS,
    VERIFIED,
    BLOCKED,
    CANCELLED,
}

@Serializable
internal data class V2SubgoalSnapshot(
    val id: String,
    val text: String,
    val state: SubgoalState = SubgoalState.PENDING,
    val verifiedStep: Int = 0,
    val entityKey: String = "",
    val evidenceDigest: String = "",
)

/**
 * Matches Relay's `subgoalReceiptV1` wire schema (`plan_v2_subgoal_receipt.go`).
 * Only attached inside `receipt.subgoal_receipt_v1` — never as an undeclared top-level field.
 */
@Serializable
internal data class V2SubgoalReceipt(
    val subgoalId: String,
    val entityKey: String,
    val status: String,
    val requiredCount: Int = 1,
    val cancelled: Boolean = false,
) {
    fun wire(): JsonObject = buildJsonObject {
        put("subgoal_id", subgoalId)
        put("entity_key", entityKey)
        put("status", status)
        if (requiredCount > 0) put("required_count", requiredCount)
        if (cancelled) put("cancelled", true)
    }
}

/**
 * Ordered, checkable subgoals derived from the user's own wording.
 * Stored with the live task identity; never a grant to skip a checkpoint.
 */
internal object V2Subgoals {
    internal const val MAX_SUBGOALS = 32
    private val split = Regex("""(?:然后|接着|之后|并且|再|；|;|。|\n| then | and then )+""", RegexOption.IGNORE_CASE)
    private val numbered = Regex("""(?:^|[\s,，])(?:\d+[\.、\)]|[一二三四五六七八九十]+[、.])\s*""")
    private val filler = Regex("""^(?:请|帮我|麻烦|先|并且|然后|接着|之后|再|最后|并|在|从|到|把|将|给|用|使用|去|一下|依次|打开|启动|进入|查看|检查|浏览|搜索|查找|对比|比较|点击|选择|返回|回到)+""")
    private val cjkRuns = Regex("""[\u4e00-\u9fff]{2,}""")
    private val asciiWords = Regex("""[a-zA-Z0-9][a-zA-Z0-9_.-]{2,}""")
    private val stopWords = setOf(
        "打开", "进入", "查看", "检查", "对比", "比较", "搜索", "查找", "返回", "回到", "点击", "关闭",
        "告诉", "汇总", "总结", "页面", "设置", "应用", "一下", "内容", "信息", "详情", "分别", "依次",
        "最后", "不要", "不得", "不改变", "只查看", "仅查看", "然后", "接着", "之后", "并且", "相关",
        "open", "then", "and", "the", "view", "check", "find", "search", "back", "settings", "page",
    )

    // CloudConversationStore prefixes verified history for the model. It must not become
    // another action, a prerequisite for completion, or part of the local experience key.
    fun currentWish(goal: String): String {
        val raw = goal.trim()
        val wish = if (raw.startsWith("沿用本会话已核实事实："))
            raw.substringAfter("。新要求：", raw).trim().ifBlank { raw } else raw
        // A standalone closing instruction has no separate UI evidence.
        val end = Regex("""(?i)(?:\s+(?:and\s+)?then\s+finish|(?:然后|接着)结束任务)[.。!！]?$""")
        return end.replace(wish, "").trimEnd().ifEmpty { wish }
    }

    fun split(goal: String): List<String> {
        val clean = currentWish(goal)
        if (clean.isEmpty()) return emptyList()
        val numberedParts = numbered.split(clean).map { it.trim().trim('，', ',', '；', ';', '。') }
            .filter { it.length >= 2 }
        val raw = if (numberedParts.size >= 2) numberedParts
        else split.split(clean).map { it.trim().trim('，', ',', '；', ';', '。') }.filter { it.length >= 2 }
        val ordered = if (raw.size >= 2) raw else listOf(clean)
        if (ordered.size <= MAX_SUBGOALS) return ordered
        // Never silently discard tail requirements beyond MAX_SUBGOALS.
        val head = ordered.take(MAX_SUBGOALS - 1)
        val mergedTail = ordered.drop(MAX_SUBGOALS - 1).joinToString("；")
        return head + mergedTail
    }

    fun current(goal: String, completed: Int): String {
        val items = split(goal)
        if (items.isEmpty()) return goal.trim()
        return items.getOrElse(completed.coerceAtLeast(0)) { items.last() }
    }

    internal fun extractKeywords(text: String): Set<String> {
        val cleaned = filler.replace(text.trim(), "").lowercase()
        val out = linkedSetOf<String>()
        for (m in cjkRuns.findAll(cleaned)) {
            val w = m.value
            if (w.length == 2) {
                if (w !in stopWords) out += w
            } else {
                if (w.length <= 4 && w !in stopWords) out += w
                for (i in 0..w.length - 2) {
                    val bi = w.substring(i, i + 2)
                    if (bi !in stopWords) out += bi
                    if (out.size >= 16) break
                }
            }
            if (out.size >= 16) break
        }
        for (m in asciiWords.findAll(cleaned)) {
            val w = m.value.lowercase()
            if (w !in stopWords) out += w
            if (out.size >= 20) break
        }
        return out
    }

    internal fun isOpenIntent(text: String): Boolean {
        val t = text.trim().lowercase()
        return t.startsWith("打开") || t.startsWith("启动") || t.startsWith("open ")
    }

    internal fun isBackIntent(text: String): Boolean {
        val t = text.trim().lowercase()
        return t.startsWith("返回") || t.startsWith("回到") || t.contains("返回大厅") ||
            t.contains("回到大厅") || t.startsWith("back") || t.startsWith("return")
    }
}

/**
 * Stateful, idempotent tracker for ordered subgoals.
 * Each subgoal transitions PENDING -> IN_PROGRESS -> VERIFIED only on independent
 * observed evidence (never solely from a final model finish claim).
 */
internal class V2SubgoalTracker(initial: List<V2SubgoalSnapshot>) {
    private val items = initial.toMutableList()
    private val processedSteps = mutableSetOf<Int>()
    private val usedEvidenceDigests = mutableSetOf<String>()
    private val multiViewDigests = mutableMapOf<String, MutableSet<String>>()
    private var nextIdSeq = items.size + 1

    init {
        items.forEach {
            if (it.verifiedStep > 0) processedSteps.add(it.verifiedStep)
            if (it.evidenceDigest.isNotBlank()) usedEvidenceDigests.add(it.evidenceDigest)
        }
        ensureActiveMarked()
    }

    companion object {
        fun fromGoal(goal: String): V2SubgoalTracker {
            val parts = V2Subgoals.split(goal)
            val snaps = parts.mapIndexed { idx, text ->
                V2SubgoalSnapshot(
                    id = "sg_${idx + 1}",
                    text = text,
                    state = if (idx == 0) SubgoalState.IN_PROGRESS else SubgoalState.PENDING,
                )
            }
            return V2SubgoalTracker(snaps)
        }

        fun fromSnapshots(saved: List<V2SubgoalSnapshot>, fallbackGoal: String): V2SubgoalTracker {
            return if (saved.isEmpty()) fromGoal(fallbackGoal) else V2SubgoalTracker(saved)
        }
    }

    @Synchronized fun size(): Int = items.size
    @Synchronized fun snapshot(): List<V2SubgoalSnapshot> = items.toList()
    @Synchronized fun verifiedCount(): Int = items.count { it.state == SubgoalState.VERIFIED }
    @Synchronized fun activeCount(): Int = items.count { it.state != SubgoalState.CANCELLED }
    @Synchronized fun allVerified(): Boolean =
        items.isNotEmpty() && items.filter { it.state != SubgoalState.CANCELLED }.all { it.state == SubgoalState.VERIFIED }

    @Synchronized fun activeIndex(): Int =
        items.indexOfFirst { it.state == SubgoalState.IN_PROGRESS || it.state == SubgoalState.PENDING || it.state == SubgoalState.BLOCKED }

    @Synchronized fun current(): V2SubgoalSnapshot? = activeIndex().takeIf { it >= 0 }?.let { items[it] }

    @Synchronized fun currentText(fallback: String = ""): String =
        current()?.text ?: items.lastOrNull()?.text ?: fallback.trim()

    @Synchronized fun restore(saved: List<V2SubgoalSnapshot>) {
        if (saved.isEmpty()) return
        items.clear()
        items.addAll(saved)
        processedSteps.clear()
        usedEvidenceDigests.clear()
        items.forEach {
            if (it.verifiedStep > 0) processedSteps.add(it.verifiedStep)
            if (it.evidenceDigest.isNotBlank()) usedEvidenceDigests.add(it.evidenceDigest)
        }
        nextIdSeq = maxOf(nextIdSeq, items.size + 1)
        ensureActiveMarked()
    }

    private fun ensureActiveMarked() {
        if (items.any { it.state == SubgoalState.IN_PROGRESS }) return
        val nextIdx = items.indexOfFirst { it.state == SubgoalState.PENDING }
        if (nextIdx >= 0) {
            items[nextIdx] = items[nextIdx].copy(state = SubgoalState.IN_PROGRESS)
        }
    }

    @Synchronized fun applyAmendment(addition: String) {
        val added = V2Subgoals.split(addition)
        if (added.isEmpty()) return
        // Unblock a paused/blocked item only if user appended clarifying instructions.
        for (i in items.indices) {
            if (items[i].state == SubgoalState.BLOCKED) {
                items[i] = items[i].copy(state = SubgoalState.PENDING)
            }
        }
        for (text in added) {
            if (items.size >= V2Subgoals.MAX_SUBGOALS) {
                val lastIdx = items.lastIndex
                if (lastIdx >= 0 && items[lastIdx].state != SubgoalState.VERIFIED) {
                    items[lastIdx] = items[lastIdx].copy(text = "${items[lastIdx].text}；$text")
                }
                continue
            }
            val newId = "sg_${nextIdSeq++}"
            items.add(V2SubgoalSnapshot(id = newId, text = text, state = SubgoalState.PENDING))
        }
        ensureActiveMarked()
    }

    /**
     * Evaluate one settled execution step against the currently active subgoal.
     * Strictly idempotent per [step]. Never advances on NO_CHANGE/FAILED/UNKNOWN/HELD,
     * and never double-verifies two subgoals from the same unchanged page digest.
     */
    @Synchronized fun evaluateStep(
        step: Int,
        pkg: String,
        actionType: String,
        receiptResult: String,
        frameChanged: Boolean,
        visibleLabels: List<String>,
        pageDigest: String,
        isTargetApp: Boolean,
    ): V2SubgoalReceipt? {
        if (step <= 0 || !processedSteps.add(step)) return null
        val idx = activeIndex()
        if (idx < 0) return null
        val cur = items[idx]

        if (receiptResult in setOf("FAILED", "REJECTED", "HELD", "UNKNOWN")) {
            items[idx] = cur.copy(state = SubgoalState.BLOCKED)
            return V2SubgoalReceipt(
                subgoalId = cur.id,
                entityKey = safeEntityKey(cur.id, step, "blocked"),
                status = "FAILED",
                requiredCount = 1,
            )
        }
        if (receiptResult !in setOf("APPLIED", "VERIFIED")) {
            return null
        }

        val normDigest = pageDigest.trim().take(32)
        val joinedLabels = visibleLabels.joinToString(" ").lowercase()
        // Never advance any subgoal when the observed page is an ad, splash, or privacy popup.
        if (isAdOrPopupScreen(visibleLabels)) {
            if (cur.state == SubgoalState.PENDING || cur.state == SubgoalState.BLOCKED) {
                items[idx] = cur.copy(state = SubgoalState.IN_PROGRESS)
            }
            return null
        }

        val openGoal = V2Subgoals.isOpenIntent(cur.text)
        val backGoal = V2Subgoals.isBackIntent(cur.text)
        val detailGoal = isDetailIntent(cur.text)
        val compareGoal = isComparisonIntent(cur.text)
        val keywords = V2Subgoals.extractKeywords(cur.text)

        val labelHit = keywords.isNotEmpty() && keywords.any { kw ->
            joinedLabels.contains(kw) || pkg.lowercase().contains(kw)
        }
        val reusedSamePage = normDigest.isNotBlank() && normDigest in usedEvidenceDigests

        val evidenced = when {
            openGoal -> isTargetApp && pkg.isNotBlank() && (actionType == "open_app" || frameChanged) &&
                (!reusedSamePage || actionType == "open_app")
            backGoal -> actionType in setOf("back", "home", "tap") && frameChanged && !reusedSamePage &&
                returnEvidence(cur.text, joinedLabels)
            compareGoal -> {
                // Multi-item comparison requires at least 2 distinct observed detail/entity pages.
                val hasSignal = frameChanged && !reusedSamePage && actionType != "input_text" &&
                    (labelHit || hasDetailSignal(joinedLabels))
                if (hasSignal && hasDetailSignal(joinedLabels) && !isSearchListOnly(joinedLabels) && normDigest.isNotBlank()) {
                    val seen = multiViewDigests.getOrPut(cur.id) { mutableSetOf() }
                    seen.add(normDigest)
                    seen.size >= 2
                } else {
                    false
                }
            }
            detailGoal -> {
                // Typing a search query or landing on a search list alone is NOT viewing item/hero details.
                val onSearchListOnly = isSearchListOnly(joinedLabels)
                frameChanged && !reusedSamePage && actionType != "input_text" && labelHit &&
                    !onSearchListOnly && hasDetailSignal(joinedLabels)
            }
            keywords.isNotEmpty() -> frameChanged && !reusedSamePage && labelHit && actionType != "scroll"
            else -> frameChanged && !reusedSamePage && visibleLabels.isNotEmpty() &&
                actionType in setOf("tap", "double_tap", "long_press", "input_text", "open_app")
        }

        if (!evidenced) {
            if (cur.state == SubgoalState.PENDING || cur.state == SubgoalState.BLOCKED) {
                items[idx] = cur.copy(state = SubgoalState.IN_PROGRESS)
            }
            return null
        }

        val entityKey = safeEntityKey(cur.id, step, normDigest.ifBlank { pkg.replace('.', '_') })
        items[idx] = cur.copy(
            state = SubgoalState.VERIFIED,
            verifiedStep = step,
            entityKey = entityKey,
            evidenceDigest = normDigest,
        )
        if (normDigest.isNotBlank()) usedEvidenceDigests.add(normDigest)
        ensureActiveMarked()
        return V2SubgoalReceipt(
            subgoalId = cur.id,
            entityKey = entityKey,
            status = "VERIFIED",
            requiredCount = 1,
        )
    }

    /**
     * Terminal check before accepting a model `finish` proposal.
     * Single-item tasks verify normally when live evidence exists.
     * Multi-item tasks may verify ONLY the final remaining active item using live
     * final-frame evidence; if 2+ items remain unverified, refuse completion so a
     * bare model claim can never mark all subgoals complete.
     */
    @Synchronized fun verifyTerminal(
        finishText: String,
        visibleLabels: List<String>,
        landed: Boolean,
        hasObservedEvidence: Boolean,
        step: Int,
        pageDigest: String,
    ): V2SubgoalReceipt? {
        val labels = NumberReadback.localized(current()?.text, finishText, visibleLabels)
        if (!canVerifyFinish(finishText, labels, landed, hasObservedEvidence, pageDigest)) return null
        val remaining = items.withIndex().filter { (_, s) ->
            s.state != SubgoalState.VERIFIED && s.state != SubgoalState.CANCELLED
        }
        if (remaining.isEmpty()) {
            val last = items.lastOrNull { it.state == SubgoalState.VERIFIED } ?: return null
            return V2SubgoalReceipt(last.id, last.entityKey.ifBlank { safeEntityKey(last.id, step, "done") }, "VERIFIED", 1)
        }
        if (items.size == 1 && remaining.size == 1) {
            val (idx, cur) = remaining.single()
            val normDigest = pageDigest.trim().take(32)
            val key = safeEntityKey(cur.id, step, normDigest.ifBlank { "final" })
            items[idx] = cur.copy(state = SubgoalState.VERIFIED, verifiedStep = step, entityKey = key, evidenceDigest = normDigest)
            if (normDigest.isNotBlank()) usedEvidenceDigests.add(normDigest)
            return V2SubgoalReceipt(cur.id, key, "VERIFIED", 1)
        }
        if (remaining.size > 1) {
            // Never mark multiple unverified subgoals complete solely from a model finish claim.
            return null
        }
        val (idx, cur) = remaining.single()
        val normDigest = pageDigest.trim().take(32)
        val key = safeEntityKey(cur.id, step, normDigest.ifBlank { "final" })
        items[idx] = cur.copy(state = SubgoalState.VERIFIED, verifiedStep = step, entityKey = key, evidenceDigest = normDigest)
        if (normDigest.isNotBlank()) usedEvidenceDigests.add(normDigest)
        return V2SubgoalReceipt(cur.id, key, "VERIFIED", 1)
    }

    @Synchronized fun canVerifyFinish(
        finishText: String,
        visibleLabels: List<String>,
        landed: Boolean,
        hasObservedEvidence: Boolean,
        pageDigest: String = "",
    ): Boolean {
        if (!landed || !hasObservedEvidence) return false
        val remaining = items.filter { it.state != SubgoalState.VERIFIED && it.state != SubgoalState.CANCELLED }
        if (remaining.isEmpty()) return true
        val cur = remaining.singleOrNull() ?: return false
        if (cur.state == SubgoalState.BLOCKED || isAdOrPopupScreen(visibleLabels)) return false
        val joined = visibleLabels.joinToString(" ").lowercase()
        if (isComparisonIntent(cur.text)) return false
        if (V2Subgoals.isBackIntent(cur.text)) return returnEvidence(cur.text, joined)
        val keywords = V2Subgoals.extractKeywords(cur.text)
        if (isDetailIntent(cur.text)) {
            if (isSearchListOnly(joined) || !hasDetailSignal(joined)) return false
            if (keywords.isNotEmpty() && keywords.none { joined.contains(it) }) return false
        }
        if (items.size == 1) return true
        return pageDigest.isNotBlank() && pageDigest.trim().take(32) !in usedEvidenceDigests &&
            keywords.any { joined.contains(it) }
    }

    private fun returnEvidence(goal: String, labels: String): Boolean {
        val dest = goal.substringAfter("返回", goal.substringAfter("回到", "")).trim()
        if (dest.isEmpty() || dest == "上一级") return labels.isNotBlank()
        if (LOBBY_ANCHOR.containsMatchIn(dest)) return hasLobbyOrHomeAnchor(labels)
        return labels.contains(dest)
    }

    @Synchronized fun missingSummary(): String {
        val missing = items.filter { it.state != SubgoalState.VERIFIED && it.state != SubgoalState.CANCELLED }
        if (missing.isEmpty()) return ""
        return missing.take(3).joinToString("、") { it.text.take(24) }
    }

    private fun safeEntityKey(id: String, step: Int, suffix: String): String {
        val cleanSuffix = suffix.replace(Regex("[^A-Za-z0-9._:-]"), "_").take(32).ifBlank { "ok" }
        return "${id}_s${step}_$cleanSuffix".take(96)
    }

    private fun isAdOrPopupScreen(labels: List<String>): Boolean =
        labels.any { AD_POPUP.containsMatchIn(it) }

    private fun hasLobbyOrHomeAnchor(joinedLabels: String): Boolean =
        LOBBY_ANCHOR.containsMatchIn(joinedLabels)

    private fun isDetailIntent(text: String): Boolean =
        DETAIL_INTENT.containsMatchIn(text)

    private fun isComparisonIntent(text: String): Boolean =
        COMPARE_INTENT.containsMatchIn(text)

    private fun hasDetailSignal(joinedLabels: String): Boolean =
        DETAIL_SIGNAL.containsMatchIn(joinedLabels)

    private fun isSearchListOnly(joinedLabels: String): Boolean =
        SEARCH_LIST_ONLY.containsMatchIn(joinedLabels)

    private object EvidenceRules {
        val adPopup = Regex(
            "(跳过广告|关闭广告|广告倒计时|立即下载|应用推广|隐私政策|用户协议|健康系统提示|实名认证)",
            RegexOption.IGNORE_CASE,
        )
        val lobbyAnchor = Regex(
            "(大厅|主页|首页|主界面|lobby|home)",
            RegexOption.IGNORE_CASE,
        )
        val detailIntent = Regex(
            "(详情|属性|技能|介绍|数值|规格|说明|参数|配置|特性|用途)",
            RegexOption.IGNORE_CASE,
        )
        val compareIntent = Regex(
            "(对比|比较|分别查看|前两件|两名|两个|两件|区别|差异)",
            RegexOption.IGNORE_CASE,
        )
        val detailSignal = Regex(
            "(属性|伤害|射速|稳定|穿透|便携|技能|冷却|被动|定位|特长|介绍|详情|规格|参数|用途|说明|基础设置|音画|键位|辅助瞄准)",
            RegexOption.IGNORE_CASE,
        )
        val searchListOnly = Regex(
            "(搜索结果|相关搜索|历史搜索|热门搜索|换一换|综合排序)",
            RegexOption.IGNORE_CASE,
        )
    }

    private val AD_POPUP get() = EvidenceRules.adPopup
    private val LOBBY_ANCHOR get() = EvidenceRules.lobbyAnchor
    private val DETAIL_INTENT get() = EvidenceRules.detailIntent
    private val COMPARE_INTENT get() = EvidenceRules.compareIntent
    private val DETAIL_SIGNAL get() = EvidenceRules.detailSignal
    private val SEARCH_LIST_ONLY get() = EvidenceRules.searchListOnly
}
