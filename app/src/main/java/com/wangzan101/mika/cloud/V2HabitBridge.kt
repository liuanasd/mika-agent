package com.wangzan101.mika.cloud

import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.core.learn.memory.PortraitCategory
import com.wangzan101.mika.core.learn.memory.PortraitEntry
import com.wangzan101.mika.core.learn.memory.SensitiveFilter
import java.util.Locale

/**
 * Bridges confirmed `UserPortraitStore` core habits into V2 candidate app ranking and UI.
 *
 * Strict priority order:
 * 1. Explicit user goal mention & explicit prohibitions / `OperationTaboos`
 * 2. Current live `foregroundPkg`
 * 3. Confirmed personal habits (`isCore == true` ONLY — never 1-time candidate noise)
 * 4. Verified `V2ExperienceStore` entries
 */
internal object V2HabitBridge {

    fun activeHabits(entries: List<PortraitEntry>): List<PortraitEntry> = entries
        .filter { it.isCore }
        .filter { SensitiveFilter.hitPortrait(it.content) == null }
        .sortedWith(
            compareBy<PortraitEntry>(
                { it.category.ordinal },
                { !it.pinned },
                { !it.explicitInstruction },
                { -it.confirmCount },
                { it.createdAtMs },
            ),
        )

    fun loadCoreHabits(app: MikaApp): List<PortraitEntry> = runCatching {
        activeHabits(app.memory.portraitStore().state.value.entries)
    }.getOrDefault(emptyList())

    fun rankCandidates(
        goal: String,
        foregroundPkg: String?,
        candidates: List<Pair<String, String>>,
        coreHabits: List<PortraitEntry>,
        recalledExperiences: List<RecalledExperience> = emptyList(),
    ): List<Pair<String, String>> {
        if (candidates.isEmpty()) return emptyList()
        val habits = activeHabits(coreHabits)
        val taboos = habits.filter { it.category == PortraitCategory.OperationTaboos }
        val prefs = habits.filter {
            it.category == PortraitCategory.AppsAndHabits || it.category == PortraitCategory.BasicPreference
        }
        val foldedGoal = goal.lowercase(Locale.ROOT)
        val verifiedExpPkgs = recalledExperiences
            .filter { !it.requiresReverify && it.entry.kind == ExperienceKind.SUCCESS_ROUTE && !it.entry.disabled }
            .associate { it.entry.packageName to (it.entry.successCount - it.entry.failureCount) }

        return candidates.withIndex().filterNot { (_, cand) ->
            val (pkg, label) = cand
            PlanPrivacy.prohibits(goal, label) || PlanPrivacy.prohibits(goal, pkg) ||
                taboos.any { isTabooMatch(it.content, pkg, label, foldedGoal) }
        }.sortedWith(
            compareByDescending<IndexedValue<Pair<String, String>>> { (_, cand) ->
                val (pkg, label) = cand
                val foldedLabel = label.lowercase(Locale.ROOT)
                val explicitMention = (foldedLabel.length >= 2 && foldedGoal.contains(foldedLabel)) ||
                    foldedGoal.contains(pkg.lowercase(Locale.ROOT))
                val isForeground = !foregroundPkg.isNullOrBlank() && pkg == foregroundPkg
                val habitScore = prefs.count { habit -> matchesPreference(habit.content, pkg, label) }
                val expScore = verifiedExpPkgs[pkg]?.coerceAtLeast(0) ?: 0
                when {
                    explicitMention -> 1_000_000
                    isForeground -> 500_000
                    habitScore > 0 -> 100_000 + habitScore * 1_000 + expScore
                    expScore > 0 -> 10_000 + expScore
                    else -> 0
                }
            }.thenBy { it.index },
        ).map { it.value }
    }

    private fun isTabooMatch(tabooContent: String, pkg: String, label: String, foldedGoal: String): Boolean {
        val folded = tabooContent.lowercase(Locale.ROOT)
        // Explicit user request in the current goal always overrides a historical taboo habit.
        val labelFolded = label.lowercase(Locale.ROOT)
        if ((labelFolded.length >= 2 && foldedGoal.contains(labelFolded)) ||
            foldedGoal.contains(pkg.lowercase(Locale.ROOT))
        ) {
            return false
        }
        val negations = listOf("不要用", "不用", "禁用", "别用", "避免", "禁止")
        if (negations.none { folded.contains(it) }) return false
        return (labelFolded.length >= 2 && folded.contains(labelFolded)) ||
            folded.contains(pkg.lowercase(Locale.ROOT))
    }

    private fun matchesPreference(content: String, pkg: String, label: String): Boolean {
        val folded = content.lowercase(Locale.ROOT)
        val labelFolded = label.lowercase(Locale.ROOT)
        return (labelFolded.length >= 2 && folded.contains(labelFolded)) ||
            folded.contains(pkg.lowercase(Locale.ROOT))
    }
}
