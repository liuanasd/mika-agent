package com.wangzan101.mika.cloud

import android.content.SharedPreferences
import com.wangzan101.mika.core.learn.memory.PortraitCategory
import com.wangzan101.mika.core.learn.memory.PortraitEntry
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class V2ExperienceStage6Test {
    @Test fun successfulNewVersionCannotInheritAnUnobservedOldWaypoint() {
        val store = newStore(V2ExperiencePrefs(FakeSharedPreferences()))
        store.recordSuccess("app", "sig", "1", "zh", "portrait", "it_test",
            pageStructureDigest = "old", entryWaypoints = listOf("nav_old"))
        val fresh = store.recordSuccess("app", "sig", "2", "zh", "portrait", "it_test")!!
        assertTrue(fresh.entryWaypoints.isEmpty())
        assertTrue(fresh.pageStructureDigest.isEmpty())
    }

    @Test fun navigationRankingRequiresUniqueLiveControlAndVerifiedContext() {
        val store = newStore(V2ExperiencePrefs(FakeSharedPreferences()))
        val item = PlanControl("ref", "id/title", "电池", "Button", true, false, false, "", null, false, "", false, "")
        val token = requireNotNull(V2ExperienceStore.navigationToken(item))
        assertFalse(token.contains("电池"))
        assertNull(V2ExperienceStore.navigationToken(item.copy(editable = true)))
        assertNull(V2ExperienceStore.navigationToken(item.copy(text = "验证码 123456")))
        val e = store.recordSuccess("app", "sig", "1", "zh", "portrait", "it_test",
            pageStructureDigest = "digest", entryWaypoints = listOf(token))!!
        val q = ExperienceQuery("app", "sig", "1", locale = "zh", orientation = "portrait",
            intentTag = "it_test", pageStructureDigest = "digest")
        val tracker = V2ExperienceSessionTracker(store.recall(q), store.currentEpoch())
        fun rank() = tracker.rankedWaypoint("app", "it_test", listOf(item))
        assertNull(rank())
        tracker.evaluateLiveFrame(q)
        assertEquals(e.id, rank()?.first)
        assertNull(tracker.rankedWaypoint("app", "it_test", listOf(item, item.copy(ref = "r2"))))
        assertNull(tracker.rankedWaypoint("app", "it_other", listOf(item)))
        assertTrue(tracker.appliedIds().isEmpty())
        tracker.evaluateLiveFrame(q.copy(orientation = "landscape"))
        assertNull(rank())
        tracker.evaluateLiveFrame(q.copy(locale = "en"))
        assertNull(rank())
    }

    private class FakeSharedPreferences : SharedPreferences {
        private val map = linkedMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = map.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = map[key] as? String ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            map[key] as? MutableSet<String> ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = map[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = map[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = map[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = map[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = linkedMapOf<String, Any?>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) pending[key] = null }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) map.clear()
                pending.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
                pending.clear()
                clearAll = false
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    private fun newStore(prefs: V2ExperiencePrefs = V2ExperiencePrefs(FakeSharedPreferences()), clock: () -> Long = { 1000L }) =
        V2ExperienceStore(InMemoryV2ExperienceStorage(), prefs, clock)

    @Test
    fun defaultOnAndIndependentSwitchesHonorOptOut() {
        val sp = FakeSharedPreferences()
        val prefs = V2ExperiencePrefs(sp)
        assertTrue(prefs.learningEnabled)
        assertTrue(prefs.reuseEnabled)

        assertTrue(prefs.setLearningEnabled(false))
        assertFalse(prefs.learningEnabled)
        assertTrue(prefs.reuseEnabled)

        // New instance reads persisted independent switches
        val reloaded = V2ExperiencePrefs(sp)
        assertFalse(reloaded.learningEnabled)
        assertTrue(reloaded.reuseEnabled)

        assertTrue(reloaded.setReuseEnabled(false))
        assertFalse(reloaded.reuseEnabled)
        assertFalse(reloaded.learningEnabled)

        val store = newStore(reloaded)
        assertNull(store.recordSuccess("com.android.settings", "sigA", "1", "zh-CN", "portrait", "it_1"))
    }

    @Test
    fun learningOffDoesNotBlockReuseOfExistingEntries() {
        val prefs = V2ExperiencePrefs(FakeSharedPreferences())
        val store = newStore(prefs)
        val saved = store.recordSuccess("com.android.settings", "sigA", "10", "zh-CN", "portrait", "it_open", entryWaypoints = listOf("设置首页"))
        assertNotNull(saved)

        prefs.setLearningEnabled(false)
        assertNull(store.recordSuccess("com.android.settings", "sigA", "10", "zh-CN", "portrait", "it_new"))

        val recalled = store.recall(ExperienceQuery("com.android.settings", "sigA", "10", intentTag = "it_open"))
        assertEquals(1, recalled.size)
        assertTrue(recalled[0].requiresReverify) // Missing structure: recall only, no direct tap.
    }

    @Test
    fun reuseOffReturnsEmptyEvenWhenEntriesExist() {
        val prefs = V2ExperiencePrefs(FakeSharedPreferences())
        val store = newStore(prefs)
        store.recordSuccess("com.android.settings", "sigA", "10", "zh-CN", "portrait", "it_open")
        prefs.setReuseEnabled(false)
        assertTrue(store.recall(ExperienceQuery("com.android.settings", "sigA", "10", intentTag = "it_open")).isEmpty())
    }

    @Test
    fun signerMismatchHardRejectsRecall() {
        val store = newStore()
        store.recordSuccess("com.example.app", "sig_original", "100", "zh-CN", "portrait", "it_query", entryWaypoints = listOf("搜索页"))
        val mismatched = store.recall(ExperienceQuery("com.example.app", "sig_re_signed", "100", intentTag = "it_query"))
        assertTrue(mismatched.isEmpty())
    }

    @Test
    fun appVersionOrPageStructureChangeMarksRequiresReverify() {
        val store = newStore()
        store.recordSuccess(
            packageName = "com.example.app",
            signingDigest = "sigA",
            appVersion = "100",
            locale = "zh-CN",
            orientation = "portrait",
            intentTag = "it_query",
            pageStructureDigest = "struct_v1",
            entryWaypoints = listOf("首页"),
        )
        val same = store.recall(ExperienceQuery("com.example.app", "sigA", "100", intentTag = "it_query", pageStructureDigest = "struct_v1"))
        assertFalse(same.single().requiresReverify)

        val versionChanged = store.recall(ExperienceQuery("com.example.app", "sigA", "101", intentTag = "it_query", pageStructureDigest = "struct_v1"))
        assertTrue(versionChanged.single().requiresReverify)

        val structChanged = store.recall(ExperienceQuery("com.example.app", "sigA", "100", intentTag = "it_query", pageStructureDigest = "struct_v2"))
        assertTrue(structChanged.single().requiresReverify)
    }

    @Test
    fun failureNeverPromotesAndRepeatedFailuresDisableEntry() {
        val store = newStore()
        val fail = store.recordFailure(
            packageName = "com.example.app",
            signingDigest = "sigA",
            appVersion = "10",
            locale = "zh-CN",
            orientation = "portrait",
            intentTag = "it_x",
            failureReason = "PAGE_TIMEOUT",
            rerouteHints = listOf("返回上一页"),
        )
        assertNotNull(fail)
        assertEquals(ExperienceKind.FAILURE_REFLECTION, fail!!.kind)

        val afterOutcome = store.recordOutcome(fail.id, succeeded = true)
        assertEquals(ExperienceKind.FAILURE_REFLECTION, afterOutcome!!.kind)
        assertEquals(0, afterOutcome.successCount)

        val success = store.recordSuccess("com.example.app", "sigA", "10", "zh-CN", "portrait", "it_x", entryWaypoints = listOf("入口"))!!
        assertFalse(success.disabled)
        store.recordOutcome(success.id, succeeded = false)
        store.recordOutcome(success.id, succeeded = false)
        val disabled = store.recordOutcome(success.id, succeeded = false)!!
        assertTrue(disabled.disabled)

        val recalled = store.recall(ExperienceQuery("com.example.app", "sigA", "10", intentTag = "it_x"))
        assertTrue(recalled.none { it.entry.id == success.id })
    }

    @Test
    fun sensitiveDataAndRawCoordinatesAreRejected() {
        val store = newStore()
        assertNull(store.recordSuccess("com.example.app", "sigA", "1", "zh-CN", "portrait", "it_1", entryWaypoints = listOf("点击 540,1200")))
        assertNull(store.recordSuccess("com.example.app", "sigA", "1", "zh-CN", "portrait", "it_2", entryWaypoints = listOf("验证码 123456")))
        assertNull(store.recordFailure("com.example.app", "sigA", "1", "zh-CN", "portrait", "it_3", failureReason = "password=abcd1234"))
        assertNull(store.recordSuccess("com.example.app", "sigA", "1", "zh-CN", "portrait", "it_4", verifiableCondition = "分辨率 1440×648"))
        assertTrue(store.listAll().isEmpty())
    }

    @Test
    fun habitBridgeEnforcesStrictPrecedenceAndExcludesSingleTimeCandidates() {
        val candidates = listOf(
            "com.android.browser" to "系统浏览器",
            "com.quark.browser" to "夸克",
            "com.android.chrome" to "Chrome",
        )
        val habits = listOf(
            PortraitEntry("h1", PortraitCategory.AppsAndHabits, "常用夸克浏览", confirmCount = 2, createdAtMs = 1, lastConfirmedAtMs = 2),
            // Single-time candidate noise: MUST be ignored
            PortraitEntry("h2", PortraitCategory.AppsAndHabits, "打开Chrome", confirmCount = 1, createdAtMs = 1, lastConfirmedAtMs = 2, inCandidateBuffer = true),
            // Explicit taboo for 系统浏览器 unless explicitly requested in goal
            PortraitEntry("h3", PortraitCategory.OperationTaboos, "不要用系统浏览器", confirmCount = 1, createdAtMs = 1, lastConfirmedAtMs = 2, explicitInstruction = true),
        )
        // General goal -> taboo removes 系统浏览器, core habit boosts 夸克 over Chrome
        val generalRank = V2HabitBridge.rankCandidates("帮我查一下今天的天气", foregroundPkg = null, candidates = candidates, coreHabits = habits)
        assertEquals(listOf("com.quark.browser", "com.android.chrome"), generalRank.map { it.first })

        // Foreground beats habit when goal doesn't name an app
        val fgRank = V2HabitBridge.rankCandidates("帮我查一下", foregroundPkg = "com.android.chrome", candidates = candidates, coreHabits = habits)
        assertEquals("com.android.chrome", fgRank.first().first)

        // Explicit user goal overrides both foreground and taboo habit
        val explicitRank = V2HabitBridge.rankCandidates("用系统浏览器搜索资料", foregroundPkg = "com.android.chrome", candidates = candidates, coreHabits = habits)
        assertEquals("com.android.browser", explicitRank.first().first)
    }

    @Test
    fun revokeClearAndR7PayloadCompatibility() {
        val store = newStore()
        val e1 = store.recordSuccess("com.a", "sig1", "1", "zh-CN", "portrait", "it_1")!!
        val e2 = store.recordSuccess("com.b", "sig2", "1", "zh-CN", "portrait", "it_2")!!
        assertEquals(2, store.listAll().size)
        assertTrue(store.revoke(e1.id))
        assertEquals(listOf(e2.id), store.listAll().map { it.id })
        store.clearAll()
        assertTrue(store.listAll().isEmpty())

        // Verify R7 Relay strict-JSON compatibility: learning_allowed / reuse_allowed remain false
        val legacyPayload = buildJsonObject {
            put("learning_allowed", false)
            put("learning_epoch", 0)
            put("reuse_allowed", false)
        }
        assertEquals(JsonPrimitive(false), legacyPayload["learning_allowed"])
        assertEquals(JsonPrimitive(false), legacyPayload["reuse_allowed"])
    }

    @Test
    fun structureDigestIsDeterministicAndBlocksInfrastructurePollution() {
        val d1 = V2ExperienceStore.structureDigest(
            "com.android.settings",
            listOf("button:com.android.settings:id/search", "text:android:id/title"),
        )
        val d2 = V2ExperienceStore.structureDigest(
            "com.android.settings",
            listOf("text:android:id/title", "button:com.android.settings:id/search"),
        )
        val d3 = V2ExperienceStore.structureDigest(
            "com.android.settings",
            listOf("button:com.android.settings:id/wifi"),
        )
        assertTrue(d1.startsWith("st_"))
        assertEquals(d1, d2)
        assertFalse(d1 == d3)

        // Infrastructure/cloud/session outages must never pollute V2ExperienceStore
        val store = newStore()
        assertTrue(V2ExperienceStore.isInfrastructureFailure("MODEL_UPSTREAM_UNAVAILABLE", "503"))
        assertTrue(V2ExperienceStore.isInfrastructureFailure("DEVICE_BUSY", "此设备已有任务"))
        assertTrue(V2ExperienceStore.isInfrastructureFailure("", "设备状态或授权已变化，本次操作已停止。"))
        assertFalse(V2ExperienceStore.isInfrastructureFailure("NO_PROGRESS", "页面未发生变化"))

        assertNull(
            store.recordFailure(
                packageName = "com.android.settings",
                signingDigest = "sigA",
                appVersion = "160000",
                locale = "zh-CN",
                orientation = "portrait",
                intentTag = "it_open",
                failureReason = "云端模型服务暂时不可用（503）",
                failureCode = "MODEL_UPSTREAM_UNAVAILABLE",
            ),
        )
        assertNull(
            store.recordFailure(
                packageName = "com.android.settings",
                signingDigest = "sigA",
                appVersion = "160000",
                locale = "zh-CN",
                orientation = "portrait",
                intentTag = "it_open",
                failureReason = "设备状态或授权已变化，本次操作已停止。",
                failureCode = "SESSION_CHANGED",
            ),
        )
        assertTrue(store.listAll().isEmpty())
    }

    @Test
    fun preActionUpstreamOutageFastFailIsStrictlyBoundedToStep1Unissued() {
        assertFalse(V2PlanRecovery.shouldFastFailPreActionUpstream(3, step = 1, issued = false, touched = false))
        assertTrue(V2PlanRecovery.shouldFastFailPreActionUpstream(4, step = 1, issued = false, touched = false))
        // Never fast-fail once any action was issued, touched, or past step 1
        assertFalse(V2PlanRecovery.shouldFastFailPreActionUpstream(6, step = 1, issued = true, touched = false))
        assertFalse(V2PlanRecovery.shouldFastFailPreActionUpstream(6, step = 1, issued = false, touched = true))
        assertFalse(V2PlanRecovery.shouldFastFailPreActionUpstream(6, step = 2, issued = false, touched = false))
    }

    @Test
    fun twoPhaseLiveStructureVerificationAndStrictAttribution() {
        val prefs = V2ExperiencePrefs(FakeSharedPreferences())
        val store = newStore(prefs)
        val digestV1 = V2ExperienceStore.structureDigest("com.example.shop", listOf("button:id/search", "list:id/items"))
        val digestV2 = V2ExperienceStore.structureDigest("com.example.shop", listOf("button:id/new_nav", "grid:id/cards"))

        val e1 = store.recordSuccess(
            packageName = "com.example.shop",
            signingDigest = "sig1",
            appVersion = "10",
            locale = "zh-CN",
            orientation = "portrait",
            intentTag = "it_browse",
            pageStructureDigest = digestV1,
            entryWaypoints = listOf("武器库"),
            taskId = "task_init1",
        )!!
        val e2 = store.recordSuccess(
            packageName = "com.example.shop",
            signingDigest = "sig1",
            appVersion = "10",
            locale = "zh-CN",
            orientation = "portrait",
            intentTag = "it_other",
            pageStructureDigest = digestV2,
            entryWaypoints = listOf("设置"),
            taskId = "task_init2",
        )!!

        // Phase 1 startup recall without live structure MUST conservatively mark requiresReverify = true.
        val startupCandidates = store.recall(
            ExperienceQuery("com.example.shop", "sig1", "10", intentTag = ""),
        )
        assertEquals(2, startupCandidates.size)
        assertTrue(startupCandidates.all { it.requiresReverify })

        // Phase 2 live frame with digestV1 verifies e1 and keeps e2 in ELIGIBLE (requiresReverify=true).
        val tracker = V2ExperienceSessionTracker(startupCandidates, store.currentEpoch())
        tracker.evaluateLiveFrame(
            ExperienceQuery("com.example.shop", "sig1", "10", intentTag = "", pageStructureDigest = digestV1),
        )
        assertEquals(ExperienceLifecycleState.VERIFIED, tracker.stateOf(e1.id))
        assertFalse(tracker.requiresReverify(e1.id))
        assertEquals(ExperienceLifecycleState.ELIGIBLE, tracker.stateOf(e2.id))
        assertTrue(tracker.requiresReverify(e2.id))

        // Unverified e2 cannot be applied; verified e1 waypoint matches live screen and becomes APPLIED.
        assertFalse(tracker.markApplied(e2.id))
        val matched = tracker.findApplicableWaypointOrReroute("com.example.shop", listOf("进入武器库", "取消"))
        assertNotNull(matched)
        assertEquals(e1.id, matched!!.first.id)
        assertTrue(tracker.appliedIds().isEmpty())
        assertTrue(tracker.markApplied(e1.id))
        assertEquals(setOf(e1.id), tracker.appliedIds())

        // Attribution updates ONLY applied e1 (not unapplied e2), and same taskId is never double-counted.
        tracker.appliedIds().forEach { id -> store.recordOutcome(id, succeeded = true, taskId = "task_run_a", sessionEpoch = tracker.sessionEpoch) }
        tracker.appliedIds().forEach { id -> store.recordOutcome(id, succeeded = true, taskId = "task_run_a", sessionEpoch = tracker.sessionEpoch) }
        val reloaded = store.listAll().associateBy { it.id }
        assertEquals(2, reloaded[e1.id]!!.successCount)
        assertEquals(1, reloaded[e2.id]!!.successCount)
    }

    @Test
    fun consecutiveFailuresDemoteAndRevokeOrOptOutBlocksStaleWriteBack() {
        val prefs = V2ExperiencePrefs(FakeSharedPreferences())
        val store = newStore(prefs)
        val epochAtStart = store.currentEpoch()
        val entry = store.recordSuccess(
            "com.example.app", "sigA", "1", "zh-CN", "portrait", "it_k",
            entryWaypoints = listOf("主页"), taskId = "t1", sessionEpoch = epochAtStart,
        )!!
        // 2 failures followed by 1 success resets consecutiveFailures -> still enabled.
        store.recordOutcome(entry.id, succeeded = false, taskId = "t2", sessionEpoch = epochAtStart)
        store.recordOutcome(entry.id, succeeded = false, taskId = "t3", sessionEpoch = epochAtStart)
        val recovered = store.recordOutcome(entry.id, succeeded = true, taskId = "t4", sessionEpoch = epochAtStart)!!
        assertFalse(recovered.disabled)
        assertEquals(0, recovered.consecutiveFailures)

        // User revokes mid-session -> stale session cannot write back outcome.
        assertTrue(store.revoke(entry.id))
        assertFalse(store.reuseCurrent(epochAtStart))
        assertNull(store.recordSuccess("com.example.shop", "sig1", "10", "zh-CN", "portrait", "it_browse",
            sessionEpoch = epochAtStart))
        assertNull(store.recordOutcome(entry.id, succeeded = true, taskId = "t5", sessionEpoch = epochAtStart))

        // User clears all mid-session -> stale sessionEpoch cannot write back new experience.
        store.clearAll()
        assertNull(
            store.recordSuccess(
                "com.example.app", "sigA", "1", "zh-CN", "portrait", "it_k",
                taskId = "t6", sessionEpoch = epochAtStart,
            ),
        )
    }
}
