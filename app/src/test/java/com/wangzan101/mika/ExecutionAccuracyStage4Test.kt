package com.wangzan101.mika

import com.wangzan101.mika.cloud.AntiBanController
import com.wangzan101.mika.cloud.PlanControl
import com.wangzan101.mika.cloud.PlanStatus
import com.wangzan101.mika.cloud.SubgoalState
import com.wangzan101.mika.cloud.V2AdReroute
import com.wangzan101.mika.cloud.V2PlanEngine
import com.wangzan101.mika.cloud.V2RunAuditBridge
import com.wangzan101.mika.cloud.V2SubgoalTracker
import com.wangzan101.mika.cloud.V2Subgoals
import com.wangzan101.mika.cloud.V2TurnMemory
import com.wangzan101.mika.cloud.V2VisualMemory
import com.wangzan101.mika.core.run.record.RunEvent
import java.nio.file.Files
import kotlinx.coroutines.CompletableDeferred
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import com.wangzan101.mika.core.cap.phone.SplashAd
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/**
 * Stage 4 regression suite:
 * 1. Normal mode zero simulated wait vs Anti-Ban 2–6s click interval & unified 4–10s reading/rest.
 * 2. Elapsed AI inference subtraction & zero wait stacking.
 * 3. Interruptible wait gate wakes immediately (< 250ms) on amend/pause/stop/toggle_display.
 * 4. Honest wait copy (ordinary page-load wait NEVER mislabeled as anti-ban cooldown).
 * 5. BOSS risk-control keyword precision (zero false positives on JD/negation/long text).
 */
class ExecutionAccuracyStage4Test {
    @Test fun frameRetryIsOnlyForUnissuedPlanningRequests() {
        val policy = com.wangzan101.mika.cloud.DisplaySwitchPolicy
        assertTrue(policy.retryFrame(400, "APP_FRAME_CHANGED", false, false, "PLAN"))
        assertFalse(policy.retryFrame(400, "APP_FRAME_CHANGED", true, false, "PLAN"))
        assertFalse(policy.retryFrame(400, "APP_FRAME_CHANGED", false, true, "PLAN"))
        assertFalse(policy.retryFrame(400, "APP_FRAME_CHANGED", false, false, "POST_EVIDENCE"))
        assertFalse(policy.retryFrame(400, "INVALID_PLAN_GOAL", false, false, "PLAN"))
    }

    @Test fun mainHandoffWaitsThroughActivityDeathAndBindsReplacement() = runBlocking {
        val samples = listOf(1585, 1585, 1585, null, null, null, 1590, 1590, 1590, 1590, 1590)
        var tick = 0
        var launches = 0
        val result = com.wangzan101.mika.cloud.DisplaySwitchPolicy.awaitMainTarget(
            active = { true }, top = { samples[tick] }, launch = { launches++ }, sleep = { tick++ })
        assertEquals(1590, result)
        assertEquals(1, launches)
        assertEquals(10, tick)
    }

    @Test fun missingMainTaskDoesNotRelaunchRepeatedlyOrAfterStop() = runBlocking {
        var launches = 0
        var tick = 0
        suspend fun sample(limit: Int) = com.wangzan101.mika.cloud.DisplaySwitchPolicy.awaitMainTarget(
            active = { tick < limit }, top = { null }, launch = { launches++ }, sleep = { tick++ })
        assertEquals(null, sample(3))
        assertEquals(0, launches)
        assertEquals(null, sample(100))
        assertEquals(1, launches)
    }

    @Test fun exitedOrReplacedTaskCannotConfirmATapOnTheOldFrame() {
        fun matches(task: Int, pkg: String) =
            com.wangzan101.mika.cloud.ShellPureVisionScreen.matchesLiveTask(17, "game", task, pkg)
        assertTrue(matches(17, "game"))
        assertFalse(matches(-1, "game"))
        assertFalse(matches(18, "game"))
        assertFalse(matches(17, "other"))
        val before = com.wangzan101.mika.cloud.PlanFrame("game", "1", "shell", 17, 1L,
            emptyList(), id = "before", boundDisplay = 7)
        val empty = com.wangzan101.mika.cloud.PlanFrame("dashboard", "1", "shell", 0, 2L,
            emptyList(), id = "empty", boundDisplay = 7)
        assertFalse(com.wangzan101.mika.cloud.V2PlanEngine.didScreenActuallyChange(before, empty))
    }

    @Test fun captureOnlyTheUniqueBoundVirtualDisplay() {
        fun match(list: String, name: String) = com.wangzan101.mika.cloud.secondarySurfaceId(list, name)
        val agent = "Display 11529215046971253461 (Virtual display): displayName=\"mika-agent-1\" uniqueId=\"virtual:test\""
        val island = "Display 57 (Virtual display): displayName=\"mika-island-3\""
        val listing = "$agent\n$island"
        assertEquals("11529215046971253461", match(listing, "mika-agent-1"))
        assertEquals("57", match(listing, "mika-island-3"))
        assertEquals(null, match(listing, "mika-agent-10"))
        assertEquals(null, match("$listing\n$agent", "mika-agent-1"))
        assertEquals(null, match(island.replace("57", "0"), "mika-island-3"))
        assertEquals(null, match(agent.replace("Virtual", "Physical"), "mika-agent-1"))
    }

    @Test fun identicalOcrEvidenceCollapsesButRepeatedLabelsAtOtherPositionsRemain() {
        val item = PlanControl("o1", "", "Done", "OcrText", true, false, true,
            "", null, false, "", false, "", bounds1000 = listOf(20, 40, 110, 90))
        val other = item.copy(ref = "o2", bounds1000 = listOf(320, 40, 410, 90))
        val merged = com.wangzan101.mika.cloud.V33PlanProjection.attachIslandOcr(
            emptyList(), listOf(item, item.copy(ref = "o3"), other))
        assertEquals(listOf(item.bounds1000, other.bounds1000), merged.map { it.bounds1000 })
        assertEquals(merged, com.wangzan101.mika.cloud.V33PlanProjection.attachIslandOcr(merged, listOf(item)))
    }

    @Test fun identicalGradientsCanHideLargeColourChangesButNotNoiseOrStaleFrames() {
        fun observed(n: Int, fresh: Boolean = true) = com.wangzan101.mika.cloud.PlanFrame(
            "app", "1", "shell:page", 2, 1L, emptyList(), id = "test", boundDisplay = 7,
            localTitleDigest = "dhash:0000000000000000",
            geometry = com.wangzan101.mika.cloud.FrameGeometry(displayId = 7, displayWidth = 720,
                displayHeight = 1440, fresh = fresh),
            visualColors = IntArray(64) { if (it < n) 0x047550 else 0x1655cd })
        assertFalse(V2PlanEngine.didScreenActuallyChange(observed(0), observed(0)))
        assertFalse(V2PlanEngine.didScreenActuallyChange(observed(0), observed(5)))
        assertFalse(V2PlanEngine.didScreenActuallyChange(observed(0), observed(24, false)))
        assertTrue(V2PlanEngine.didScreenActuallyChange(observed(0), observed(24)))
    }

    @Test fun repeatedUnchangedNavigationAndInvalidPlansYieldOnlyAfterConsecutiveFailures() {
        val c = com.wangzan101.mika.cloud.V2ProgressCounter()
        repeat(3) { assertFalse(c.unchangedNavigation("a", "home", "NO_CHANGE")) }
        assertFalse(c.unchangedNavigation("a", "tap", "APPLIED"))
        repeat(3) { assertFalse(c.unchangedNavigation("a", "open_app", "NO_CHANGE")) }
        assertFalse(c.unchangedNavigation("b", "home", "NO_CHANGE"))
        repeat(2) { assertFalse(c.unchangedNavigation("b", "back", "NO_CHANGE")) }
        assertTrue(c.unchangedNavigation("b", "open_app", "NO_CHANGE"))
        repeat(5) { assertFalse(c.invalidPlan(4, "INVALID_PLAN_REPLY")) }
        assertFalse(c.invalidPlan(5, "MODEL_EMPTY_OUTPUT"))
        c.replyReceived()
        repeat(5) { assertFalse(c.invalidPlan(5, "INVALID_PLAN_REPLY")) }
        assertTrue(c.invalidPlan(5, "MODEL_EMPTY_OUTPUT"))
    }

    @Test fun shellOcrTargetRequiresUniqueCurrentReferenceAndValidBounds() {
        val item = PlanControl("e8", "", "Battery", "OcrText", true, false, true,
            "", null, false, "", false, "", bounds1000 = listOf(35, 420, 155, 460))
        fun center(vararg controls: PlanControl) =
            com.wangzan101.mika.cloud.ocrTargetCenter(controls.toList(), "e8")
        assertEquals(95 to 440, center(item))
        assertEquals(null, center(item, item))
        assertEquals(null, center(item.copy(ref = "e7")))
        assertEquals(null, center(item.copy(bounds1000 = listOf(200, 30, 100, 60))))
        assertEquals(null, center(item.copy(role = "Button")))
    }

    @Test fun secondaryVisualLabelsVerifyOnlyObservedPageWithoutCreatingTapTargets() {
        val tracker = V2SubgoalTracker.fromGoal("open browser then read Mars")
        tracker.evaluateStep(1, "browser", "open_app", "APPLIED", true, emptyList(), "first", true)
        fun frame(labels: List<String>) = com.wangzan101.mika.cloud.PlanFrame(
            "browser", "1", "shell:page", 1, 2L, emptyList(), id = "frame",
            boundDisplay = 7, evidenceText = labels,
        )
        assertFalse(tracker.canVerifyFinish("Mars", frame(emptyList()).verificationLabels(), true, true, "next"))
        val second = frame(listOf("Mars"))
        assertTrue(second.items.isEmpty())
        assertFalse(tracker.canVerifyFinish("Mars", second.verificationLabels(), true, true, "first"))
        assertTrue(tracker.verifyTerminal("Mars", second.verificationLabels(), true, true, 2, "next") != null)
        assertTrue(tracker.allVerified())
    }

    @Test fun systemHandoffRequiresMatchingSystemSignerWithinWindow() {
        fun accepts(a: Boolean, b: Boolean, key: String, now: Long) =
            com.wangzan101.mika.cloud.systemLinkAllowed(a, b, "platform", key, 10L, now)
        assertTrue(accepts(true, true, "platform", 9))
        assertFalse(accepts(true, true, "platform", 10))
        assertFalse(accepts(true, true, "other", 9))
        assertFalse(accepts(false, true, "platform", 9))
        assertFalse(accepts(true, false, "platform", 9))
    }

    @Test
    fun normalModeZeroWaitAndAntiBanSynced2To6sClickAnd4To10sReadRest() {
        var now = 2_000_000L
        val ctl = AntiBanController(rng = Random(12345), clockMs = { now })

        // Normal mode: zero simulated waits
        assertEquals(0L, ctl.browsePaceDelayMs(false))
        assertEquals(0L, ctl.preActionDelayMs(false, "tap", "立即沟通"))
        assertEquals(0L, ctl.skipDetailDwellMs(false, "com.hpbr.bosszhipin"))
        assertEquals(0L, ctl.onDeliveryCompleted(false).first)

        // Anti-ban mode: click interval 2-6s (with occasional 4-10s hesitation)
        var sawClickBand = false
        for (i in 0 until 100) {
            val d = ctl.browsePaceDelayMs(true)
            assertTrue("browsePaceDelayMs=$d must be within 2000..10000ms", d in 2_000L..10_000L)
            if (d in 2_000L..6_000L) sawClickBand = true
        }
        assertTrue("expected samples in 2-6s click interval band", sawClickBand)

        // Unified 4-10s pure reading / skip-dwell / post-delivery / batch-rest
        for (i in 0 until 20) {
            val read = ctl.preActionDelayMs(true, "tap", "立即沟通")
            assertTrue("deliveryRead=$read must be in 4000..10000ms", read in 4_000L..10_000L)
            val skip = ctl.skipDetailDwellMs(true, "com.hpbr.bosszhipin")
            assertTrue("skipDwell=$skip must be in 4000..10000ms", skip in 4_000L..10_000L)
        }

        // Apply synced server profile (ConfigVersion 3) and confirm clamps do NOT push values back up!
        val syncedProfile = buildJsonObject {
            put("browse_pace_min_ms", 2000L)
            put("browse_pace_max_ms", 6000L)
            put("hesitation_min_ms", 4000L)
            put("hesitation_max_ms", 10000L)
            put("delivery_read_min_ms", 4000L)
            put("delivery_read_max_ms", 10000L)
            put("post_delivery_min_ms", 4000L)
            put("post_delivery_max_ms", 10000L)
            put("batch_size", 4)
            put("batch_rest_min_ms", 4000L)
            put("batch_rest_max_ms", 10000L)
            put("skip_detail_dwell_min_ms", 4000L)
            put("skip_detail_dwell_max_ms", 10000L)
        }
        ctl.applyServerProfile(syncedProfile)
        for (i in 1..4) {
            val (cd, _) = ctl.onDeliveryCompleted(true)
            assertTrue("delivery #$i cooldown=$cd must be in 4000..10000ms (never clamped to 15000+)", cd in 4_000L..10_000L)
            now += cd
        }

        // Finger press dwell stays normal millisecond range (55..115ms)
        for (i in 0 until 50) {
            val dwell = AntiBanController.randomTapDwellMs(enabled = true, minFloorMs = 65L, rng = Random(i))
            assertTrue("tap dwell=$dwell must stay in 65..115ms", dwell in 65L..115L)
        }
    }

    @Test
    fun elapsedInferenceSubtractedAndSimulatedWaitsNeverStack() {
        assertEquals(1_800L, AntiBanController.computeRemainingWaitMs(targetWaitMs = 5_000L, elapsedSinceLastActionMs = 3_200L))
        assertEquals(0L, AntiBanController.computeRemainingWaitMs(targetWaitMs = 4_000L, elapsedSinceLastActionMs = 4_500L))
        assertEquals(0L, AntiBanController.computeRemainingWaitMs(targetWaitMs = 6_000L, elapsedSinceLastActionMs = 2_000L, alreadyWaitedMs = 4_000L))
        assertEquals(3_000L, AntiBanController.computeRemainingWaitMs(targetWaitMs = 3_000L, elapsedSinceLastActionMs = -100L))
    }

    @Test
    fun interruptibleWaitGateWakesImmediatelyOnControlEvents() = runBlocking {
        for (reason in listOf("amend", "pause", "stop", "toggle_display")) {
            val registered = CompletableDeferred<Unit>()
            val gate = V2PlanEngine.Companion.InterruptibleWaitGate(
                onWaiterRegistered = { registered.complete(Unit) },
            )
            val waiter = async { gate.awaitMs(10_000L) }
            // Deterministic synchronization: wait until the waiter is registered.
            registered.await()
            assertFalse("waiter finished before wake for $reason", waiter.isCompleted)
            val start = System.nanoTime()
            gate.wake(reason)
            val woke = waiter.await()
            val elapsedMs = (System.nanoTime() - start) / 1_000_000L
            assertEquals(reason, woke)
            assertTrue("wait should abort immediately on $reason, took ${elapsedMs}ms", elapsedMs < 500L)
        }
    }

    @Test
    fun honestWaitCopyNeverMislabeledOrdinaryPageLoadAsAntiBan() {
        val pageLoad = V2PlanEngine.describeWait(V2PlanEngine.Companion.WaitOrigin.MODEL_PAGE_LOAD, 5_000L)
        assertTrue("expected page-load copy, got: $pageLoad", pageLoad.contains("页面加载中"))
        assertFalse("ordinary wait must NEVER be mislabeled as anti-ban: $pageLoad", pageLoad.contains("防封"))

        val clickInterval = V2PlanEngine.describeWait(V2PlanEngine.Companion.WaitOrigin.ANTI_BAN_CLICK_INTERVAL, 3_000L)
        assertTrue(clickInterval.contains("拟人点击间隔"))

        val humanRead = V2PlanEngine.describeWait(V2PlanEngine.Companion.WaitOrigin.ANTI_BAN_HUMAN_READ, 6_000L)
        assertTrue(humanRead.contains("模拟阅读停留"))

        val userWait = V2PlanEngine.describeWait(V2PlanEngine.Companion.WaitOrigin.USER_REQUESTED, 8_000L)
        assertTrue(userWait.contains("按你的要求等待"))
        assertFalse(userWait.contains("防封"))

        val platformLimit = V2PlanEngine.describeWait(V2PlanEngine.Companion.WaitOrigin.PLATFORM_LIMIT, 60_000L)
        assertTrue(platformLimit.contains("平台频率保护"))
    }

    @Test
    fun bossRiskControlZeroFalsePositiveOnJobDescriptionsAndNegations() {
        // Benign JD / negation / long body paragraphs -> MUST return false
        assertFalse(AntiBanController.isRiskControlPrompt("岗位职责：负责账号异常申诉工单的处理"))
        assertFalse(AntiBanController.isRiskControlPrompt("系统检查通过，没有发现账号异常"))
        assertFalse(AntiBanController.isRiskControlPrompt("这是一段超过六十个字的详细岗位描述正文内容，里面提到工作职责包括协助风控团队分析账号异常日志、优化C++后台服务稳定性以及编写自动化监控脚本，绝不应当误判为平台弹窗风控。"))

        // Real short risk-control / CAPTCHA banners -> MUST return true
        assertTrue(AntiBanController.isRiskControlPrompt("账号异常，请完成安全验证"))
        assertTrue(AntiBanController.isRiskControlPrompt("请拖动滑块完成拼图验证"))
        assertTrue(AntiBanController.isRiskControlPrompt("操作过于频繁，请稍后再试"))
        assertTrue(AntiBanController.isRiskControlPrompt("首次验证通过即注册BOSS直聘账号"))
    }

    @Test
    fun orderedSubgoalsSplitOnUserWording() {
        val parts = com.wangzan101.mika.cloud.V2Subgoals.split("打开设置然后查看电池再返回")
        assertTrue(parts.size >= 2)
        assertEquals(parts.first(), com.wangzan101.mika.cloud.V2Subgoals.current("打开设置然后查看电池再返回", 0))
        assertEquals(listOf("open com.android.settings"),
            com.wangzan101.mika.cloud.V2Subgoals.split("open com.android.settings"))
    }

    @Test
    fun turnMemoryKeepsOnlyLastFiveSanitizedTurns() {
        val memory = com.wangzan101.mika.cloud.V2TurnMemory()
        repeat(7) { index ->
            memory.record(index + 1, "com.android.settings", "tap", "APPLIED", listOf("电池", "显示"))
        }
        val snap = memory.snapshot()
        assertEquals(5, snap.size)
        assertEquals(3, snap.first().step)
        assertEquals(7, snap.last().step)
        assertTrue(memory.summary().contains("第7步"))
        memory.restore(listOf("第3步 settings tap APPLIED", "第4步 settings tap APPLIED"))
        assertEquals(2, memory.snapshot().size)
    }

    @Test
    fun visualMemoryKeepsFrameIdsWithoutClaimingOldImages() {
        val memory = com.wangzan101.mika.cloud.V2VisualMemory()
        repeat(6) { memory.record("frame-$it") }
        assertEquals(listOf("frame-1", "frame-2", "frame-3", "frame-4", "frame-5"), memory.snapshot())
        assertTrue(memory.lostAfterRelayRestart())
        memory.restore(listOf("keep-a", "keep-b"))
        assertEquals(listOf("keep-a", "keep-b"), memory.snapshot())
    }

    @Test
    fun adSkipAndFailRetryAreRecognizedWithoutPackageHardcode() {
        assertTrue(com.wangzan101.mika.core.cap.phone.SplashAd.isSkipText("跳过"))
        val skip = com.wangzan101.mika.cloud.PlanControl(
            "e1", "", "跳过", "Button", true, false, false, "", null, false, "", false, "")
        assertEquals("跳过", com.wangzan101.mika.cloud.V2AdReroute.skipControl(listOf(skip))?.text)
        val fail = listOf(
            com.wangzan101.mika.cloud.PlanControl("e2", "", "加载失败", "TextView", false, false, false, "", null, false, "", false, ""),
            com.wangzan101.mika.cloud.PlanControl("e3", "", "重试", "Button", true, false, false, "", null, false, "", false, ""),
        )
        assertEquals("重试", com.wangzan101.mika.cloud.V2AdReroute.failRetry(fail)?.text)
        val privacy = listOf(
            com.wangzan101.mika.cloud.PlanControl("o1", "", "拒绝", "OcrText", true, false, false, "", null, false, "", false, "", bounds1000 = listOf(400, 740, 440, 780)),
            com.wangzan101.mika.cloud.PlanControl("o2", "", "同意", "OcrText", true, false, false, "", null, false, "", false, "", bounds1000 = listOf(560, 740, 600, 780)),
            com.wangzan101.mika.cloud.PlanControl("o3", "", "当您点击同意并开始使用", "OcrText", true, false, false, "", null, false, "", false, "", bounds1000 = listOf(280, 560, 720, 600)),
        )
        assertEquals("同意", com.wangzan101.mika.cloud.V2AdReroute.gamePrivacyAgree(privacy)?.text)
        assertEquals(null, com.wangzan101.mika.cloud.V2AdReroute.gamePrivacyAgree(privacy.take(1)))
        val canvas = com.wangzan101.mika.cloud.PlanFrame(
            "com.tencent.tmgp.sgame", "1", "canvas", 1, 1L, emptyList(),
            visualGate = com.wangzan101.mika.cloud.VisualGate.ELIGIBLE,
            boundDisplay = 7,
        )
        val enriched = com.wangzan101.mika.cloud.PlanFrame(
            canvas.pkg, canvas.version, canvas.stamp, canvas.window, canvas.generation,
            privacy, visualGate = canvas.visualGate, region = null, boundDisplay = canvas.boundDisplay,
        )
        assertEquals(null, enriched.region)
        assertEquals("同意", com.wangzan101.mika.cloud.V2AdReroute.gamePrivacyAgree(enriched.items)?.text)
        val stripped = com.wangzan101.mika.cloud.V33PlanProjection.withoutOrphanOcr(enriched)
        assertTrue(stripped.items.none { it.role == "OcrText" })
        assertEquals(null, com.wangzan101.mika.cloud.V2AdReroute.gamePrivacyAgree(stripped.items))
        val native = listOf(
            com.wangzan101.mika.cloud.PlanControl("e1", "", "unitySurfaceView", "View", false, false, false, "", null, false, "", false, ""),
        )
        val wired = com.wangzan101.mika.cloud.V33PlanProjection.attachIslandOcr(native, privacy)
        assertEquals(listOf("e1", "e2", "e3", "e4"), wired.map { it.ref })
        assertTrue(wired.drop(1).all { it.role == "OcrText" && it.scrollable && it.ref.matches(Regex("^e[0-9]{1,4}$")) })
        assertEquals("同意", com.wangzan101.mika.cloud.V2AdReroute.gamePrivacyAgree(wired)?.text)
    }

    @Test
    fun sparseGameWindowsStayConfirmableOnIslandAndMain() {
        assertTrue(com.wangzan101.mika.cloud.SecondaryPolicy.secondaryWindowCoversDisplay(
            0, 0, 1440, 648, 648, 1440))
        assertTrue(com.wangzan101.mika.cloud.SecondaryPolicy.mainWindowCoversDisplay(
            0, 0, 3200, 1440, 1440, 3200))
        assertFalse(com.wangzan101.mika.cloud.SecondaryPolicy.secondaryWindowCoversDisplay(
            40, 40, 200, 200, 648, 1440))
        assertEquals(1440 to 648, com.wangzan101.mika.cloud.SecondaryPolicy.islandOutputSize(648, 1440, true))
        assertTrue(com.wangzan101.mika.cloud.SecondaryPolicy.secondaryWindowCoversDisplay(
            0, 0, 1440, 648, 1440, 648))
        val catalog = com.wangzan101.mika.cloud.PlanApplications.prioritizeCatalog(
            preferred = listOf("com.tencent.tmgp.sgame" to "王者荣耀", "com.tencent.tmgp.cf" to "穿越火线-枪战王者"),
            catalog = (1..90).map { "com.example.app$it" to "App$it" },
            limit = 80,
        )
        assertEquals(80, catalog.size)
        assertEquals("com.tencent.tmgp.sgame", catalog[0].first)
        assertEquals("com.tencent.tmgp.cf", catalog[1].first)
        assertTrue(catalog.any { it.first == "com.tencent.tmgp.sgame" })
        assertEquals(120L, com.wangzan101.mika.cap.phone.a11y.TouchRoutePolicy.MIN_GAME_PRESS_MS)
        assertTrue(com.wangzan101.mika.cloud.SecondaryPolicy.islandKeepsPrimaryFocus(
            applicationWindowFocused = false, anyWindowFocused = true))
        assertTrue(com.wangzan101.mika.cloud.SecondaryPolicy.islandKeepsPrimaryFocus(
            applicationWindowFocused = true, anyWindowFocused = true))
        assertTrue(com.wangzan101.mika.cloud.SecondaryPolicy.islandKeepsPrimaryFocus(
            applicationWindowFocused = false, anyWindowFocused = false))
    }

    @Test
    fun localCheckpointRestoreDoesNotInventAGrant() {
        val recovery = com.wangzan101.mika.cloud.V2PlanRecovery("task_local", 1_000L) { 1_000L }
        recovery.restoreLocal("not-a-checkpoint", 4, 9)
        assertEquals("", recovery.checkpoint)
        recovery.restoreLocal("cp_0123456789abcdef0123456789abcdef", 3, 6)
        assertEquals("cp_0123456789abcdef0123456789abcdef", recovery.checkpoint)
        assertEquals(3, recovery.revision)
        assertEquals(6, recovery.acceptedStep)
    }

    @Test
    fun subgoalsAdvanceStepByStepAcrossThreeItems() {
        val tracker = V2SubgoalTracker.fromGoal("打开设置然后查看电池再查看显示")
        assertEquals(3, tracker.size())
        assertEquals(0, tracker.verifiedCount())

        val r1 = tracker.evaluateStep(1, "com.android.settings", "open_app", "APPLIED", true, listOf("设置"), "p1", true)
        assertEquals("VERIFIED", r1?.status)
        assertEquals(1, tracker.verifiedCount())
        assertEquals(SubgoalState.VERIFIED, tracker.snapshot()[0].state)
        assertEquals(SubgoalState.IN_PROGRESS, tracker.snapshot()[1].state)

        val r2 = tracker.evaluateStep(2, "com.android.settings", "tap", "APPLIED", true, listOf("电池", "电量"), "p2", true)
        assertEquals("VERIFIED", r2?.status)
        assertEquals(2, tracker.verifiedCount())

        val r3 = tracker.evaluateStep(3, "com.android.settings", "tap", "APPLIED", true, listOf("显示", "亮度"), "p3", true)
        assertEquals("VERIFIED", r3?.status)
        assertEquals(3, tracker.verifiedCount())
        assertTrue(tracker.allVerified())
    }

    @Test
    fun subgoalFailureOnSecondItemKeepsFirstAndBlocksThird() {
        val tracker = V2SubgoalTracker.fromGoal("打开设置然后查看电池再查看显示")
        tracker.evaluateStep(1, "com.android.settings", "open_app", "APPLIED", true, listOf("设置"), "p1", true)
        val r2 = tracker.evaluateStep(2, "com.android.settings", "tap", "FAILED", false, emptyList(), "p1", true)
        assertEquals("FAILED", r2?.status)
        val snap = tracker.snapshot()
        assertEquals(SubgoalState.VERIFIED, snap[0].state)
        assertEquals(SubgoalState.BLOCKED, snap[1].state)
        assertEquals(SubgoalState.PENDING, snap[2].state)
        assertEquals(1, tracker.verifiedCount())
    }

    @Test
    fun subgoalRestoreContinuesFromSecondItem() {
        val original = V2SubgoalTracker.fromGoal("打开设置然后查看电池再查看显示")
        original.evaluateStep(1, "com.android.settings", "open_app", "APPLIED", true, listOf("设置"), "p1", true)
        val saved = original.snapshot()

        val restored = V2SubgoalTracker.fromSnapshots(saved, "打开设置然后查看电池再查看显示")
        assertEquals(1, restored.verifiedCount())
        assertTrue(restored.currentText().contains("电池"))
        val r2 = restored.evaluateStep(2, "com.android.settings", "tap", "APPLIED", true, listOf("电池"), "p2", true)
        assertEquals("VERIFIED", r2?.status)
        assertEquals(2, restored.verifiedCount())
    }

    @Test
    fun subgoalDuplicateStepDoesNotDoubleAdvanceAndSamePageDoesNotDoubleVerify() {
        val tracker = V2SubgoalTracker.fromGoal("打开设置然后查看电池再查看显示")
        val first = tracker.evaluateStep(1, "com.android.settings", "open_app", "APPLIED", true, listOf("设置", "电池", "显示"), "p1", true)
        val dup = tracker.evaluateStep(1, "com.android.settings", "open_app", "APPLIED", true, listOf("设置", "电池", "显示"), "p2", true)
        assertEquals("VERIFIED", first?.status)
        assertEquals(null, dup)
        assertEquals(1, tracker.verifiedCount())

        // Same unchanged page digest must NOT advance the second subgoal.
        val samePage = tracker.evaluateStep(2, "com.android.settings", "tap", "APPLIED", true, listOf("电池"), "p1", true)
        assertEquals(null, samePage)
        assertEquals(1, tracker.verifiedCount())
    }

    @Test
    fun subgoalAmendmentPreservesVerifiedAndAppendsNewItems() {
        val tracker = V2SubgoalTracker.fromGoal("打开设置然后查看电池")
        tracker.evaluateStep(1, "com.android.settings", "open_app", "APPLIED", true, listOf("设置"), "p1", true)
        tracker.applyAmendment("再查看蓝牙然后查看关于手机")
        val snap = tracker.snapshot()
        assertEquals(4, snap.size)
        assertEquals(SubgoalState.VERIFIED, snap[0].state)
        assertEquals(1, tracker.verifiedCount())
        assertTrue(snap[2].text.contains("蓝牙"))
        assertTrue(snap[3].text.contains("关于手机"))
    }

    @Test
    fun subgoalsMoreThanEightNeverSilentlyDropTail() {
        val goal = (1..12).joinToString("；") { "步骤${it}检查项${it}" }
        val parts = V2Subgoals.split(goal)
        assertEquals(12, parts.size)
        assertTrue(parts.last().contains("检查项12"))
        val tracker = V2SubgoalTracker.fromGoal(goal)
        assertEquals(12, tracker.size())
    }

    @Test
    fun bareModelFinishClaimCannotVerifyMultipleUnexecutedSubgoals() {
        val tracker = V2SubgoalTracker.fromGoal("打开设置然后查看电池再查看显示")
        val rejected = tracker.verifyTerminal("已完成全部任务", listOf("设置"), landed = true, hasObservedEvidence = true, step = 1, pageDigest = "p1")
        assertEquals(null, rejected)
        assertEquals(0, tracker.verifiedCount())
        assertFalse(tracker.allVerified())
    }

    @Test
    fun visualMemoryInvalidatesAfterRelayRestartAndFiltersDuplicatesAndObscured() {
        val memory = V2VisualMemory()
        assertTrue(memory.recordFrame("f1", 1, 0, "dhash:1111", obscured = false))
        assertFalse(memory.recordFrame("f2", 2, 0, "dhash:1111", obscured = false)) // duplicate dHash
        assertFalse(memory.recordFrame("f3", 3, 0, "dhash:2222", obscured = true))  // obscured
        assertEquals(1, memory.validFrameCount())
        memory.invalidateAfterRelayRestart()
        assertTrue(memory.requiresFreshObservation())
        assertEquals(0, memory.validFrameCount())
        assertTrue(memory.recordFrame("f4", 4, 0, "dhash:3333", obscured = false))
        assertFalse(memory.requiresFreshObservation())
    }

    @Test
    fun turnMemoryPreservesStructuredFieldsAcrossRestore() {
        val memory = V2TurnMemory()
        memory.record(2, "com.android.settings", "tap", "APPLIED", listOf("电池"), subgoalId = "sg_2")
        memory.record(3, "com.android.settings", "back", "APPLIED", listOf("设置"), subgoalId = "sg_3", obscured = true)
        val encoded = memory.serialize()
        val restored = V2TurnMemory()
        restored.restore(encoded)
        assertEquals(1, restored.snapshot().size)
        val turn = restored.snapshot().single()
        assertEquals(2, turn.step)
        assertEquals("com.android.settings", turn.pkg)
        assertEquals("tap", turn.action)
        assertEquals("sg_2", turn.subgoalId)
    }

    @Test
    fun adRerouteRejectsAuthPermissionPaymentDialogsAndDedupesRetries() {
        val loginDialog = listOf(
            PlanControl("e1", "", "拒绝", "Button", true, false, false, "", null, false, "", false, "", bounds1000 = listOf(200, 700, 400, 760)),
            PlanControl("e2", "", "同意", "Button", true, false, false, "", null, false, "", false, "", bounds1000 = listOf(600, 700, 800, 760)),
            PlanControl("e3", "", "请先完成实名认证与账号登录", "TextView", false, false, false, "", null, false, "", false, ""),
        )
        assertEquals(null, V2AdReroute.gamePrivacyAgree(loginDialog))

        val tracker = V2AdReroute.RerouteTracker(maxTotal = 3)
        assertTrue(tracker.canAttempt("com.example", "pageA", "跳过"))
        tracker.record("com.example", "pageA", "跳过")
        assertFalse(tracker.canAttempt("com.example", "pageA", "跳过"))
        assertTrue(tracker.canAttempt("com.example", "pageB", "跳过"))
    }

    @Test
    fun runAuditBridgeProducesObserverCompatibleSummaryAndHonestFailure() {
        val tmpDir = Files.createTempDirectory("mika_v2_audit_test").toFile()
        try {
            var now = 1_766_000_000_000L
            val events = mutableListOf<RunEvent>()
            val bridge = V2RunAuditBridge.forTest(tmpDir, { _, e, _ -> events += e }) {
                now += 100L
                now
            }
            val runId = bridge.open("打开系统设置", "task_0123456789abcdef0123456789abcdef")
            assertTrue(Regex("""\d{8}-\d{6}-[a-z0-9]{6}""").matches(runId))
            assertFalse(runId.startsWith("task_"))
            bridge.recordPlanReply(1, 250L, "open_app", "com.android.settings")
            bridge.recordToolExecution(1, "open_app", 180L, ok = true, changed = true, waitMs = 0L, "com.android.settings")
            bridge.finish(PlanStatus("task_0123456789abcdef0123456789abcdef", "scope", 1, "VERIFIED_DONE", "已打开系统设置"), "com.android.settings")

            val runJsonFile = tmpDir.resolve("runs/$runId/run.json")
            assertTrue(runJsonFile.isFile)
            val obj = Json.parseToJsonElement(runJsonFile.readText()).jsonObject
            assertEquals(runId, obj["id"]?.jsonPrimitive?.content)
            assertEquals("succeeded", obj["outcome"]?.jsonPrimitive?.content)
            assertEquals("done", obj["judged"]?.jsonPrimitive?.content)
            assertEquals("pass", obj["verdict"]?.jsonPrimitive?.content)
            assertEquals(1, obj["steps"]?.jsonPrimitive?.content?.toInt())

            // Honest failure run must NEVER claim succeeded/pass/done.
            val failBridge = V2RunAuditBridge.forTest(tmpDir, { _, _, _ -> }) {
                now += 100L
                now
            }
            val failRunId = failBridge.open("测试失败任务", "task_abcdef0123456789abcdef0123456789")
            failBridge.finish(PlanStatus("task_abcdef0123456789abcdef0123456789", "scope", 1, "FAILED", "未达成"), "com.android.settings")
            val failObj = Json.parseToJsonElement(tmpDir.resolve("runs/$failRunId/run.json").readText()).jsonObject
            assertEquals("failed", failObj["outcome"]?.jsonPrimitive?.content)
            assertEquals(null, failObj["verdict"])
            assertEquals(null, failObj["judged"])
        } finally {
            tmpDir.deleteRecursively()
        }
    }

    @Test
    fun subgoalCounterexamplesRejectWeakAdSearchListSubmenuAndSingleItemEvidence() {
        // 1. Ad / privacy popup change must NEVER advance any subgoal.
        val adTracker = V2SubgoalTracker.fromGoal("查看武器详情；然后返回大厅")
        val adReceipt = adTracker.evaluateStep(
            step = 1,
            pkg = "com.example.game",
            actionType = "tap",
            receiptResult = "APPLIED",
            frameChanged = true,
            visibleLabels = listOf("跳过广告", "武器详情推广"),
            pageDigest = "pg_ad",
            isTargetApp = true,
        )
        assertEquals(null, adReceipt)
        assertEquals(0, adTracker.verifiedCount())

        // 2. Search list showing an item name is NOT viewing item detail.
        val detailTracker = V2SubgoalTracker.fromGoal("查看王者之心手雷详情；然后返回大厅")
        val searchOnly = detailTracker.evaluateStep(
            step = 1,
            pkg = "com.example.game",
            actionType = "input_text",
            receiptResult = "APPLIED",
            frameChanged = true,
            visibleLabels = listOf("搜索结果", "王者之心手雷", "换一换"),
            pageDigest = "pg_search",
            isTargetApp = true,
        )
        assertEquals(null, searchOnly)
        assertEquals(0, detailTracker.verifiedCount())

        // Opening actual detail page with attribute signals verifies subgoal 1.
        val realDetail = detailTracker.evaluateStep(
            step = 2,
            pkg = "com.example.game",
            actionType = "tap",
            receiptResult = "APPLIED",
            frameChanged = true,
            visibleLabels = listOf("王者之心手雷", "伤害", "穿透", "介绍"),
            pageDigest = "pg_detail",
            isTargetApp = true,
        )
        assertEquals("VERIFIED", realDetail?.status)
        assertEquals(1, detailTracker.verifiedCount())

        // 3. Stepping back into a submenu without lobby anchor must NOT verify "返回大厅".
        val backSubmenu = detailTracker.evaluateStep(
            step = 3,
            pkg = "com.example.game",
            actionType = "back",
            receiptResult = "APPLIED",
            frameChanged = true,
            visibleLabels = listOf("二级分类列表", "筛选"),
            pageDigest = "pg_sub",
            isTargetApp = true,
        )
        assertEquals(null, backSubmenu)
        assertEquals(1, detailTracker.verifiedCount())

        // Returning to actual lobby with lobby anchor verifies subgoal 2.
        val realLobby = detailTracker.evaluateStep(
            step = 4,
            pkg = "com.example.game",
            actionType = "back",
            receiptResult = "APPLIED",
            frameChanged = true,
            visibleLabels = listOf("游戏大厅", "开始游戏", "武器库"),
            pageDigest = "pg_lobby",
            isTargetApp = true,
        )
        assertEquals("VERIFIED", realLobby?.status)
        assertEquals(2, detailTracker.verifiedCount())

        // 4. Multi-item comparison requires >= 2 distinct observed detail views.
        val cmpTracker = V2SubgoalTracker.fromGoal("对比亚瑟和程咬金的技能")
        val firstHero = cmpTracker.evaluateStep(
            step = 1,
            pkg = "com.example.moba",
            actionType = "tap",
            receiptResult = "APPLIED",
            frameChanged = true,
            visibleLabels = listOf("亚瑟", "技能", "冷却"),
            pageDigest = "pg_hero1",
            isTargetApp = true,
        )
        assertEquals(null, firstHero)
        assertEquals(0, cmpTracker.verifiedCount())

        val secondHero = cmpTracker.evaluateStep(
            step = 2,
            pkg = "com.example.moba",
            actionType = "tap",
            receiptResult = "APPLIED",
            frameChanged = true,
            visibleLabels = listOf("程咬金", "技能", "定位"),
            pageDigest = "pg_hero2",
            isTargetApp = true,
        )
        assertEquals("VERIFIED", secondHero?.status)
        assertEquals(1, cmpTracker.verifiedCount())
    }

    @Test fun terminalClaimCannotReplaceMissingLiveEvidence() {
        for ((goal, labels) in listOf(
            "返回大厅" to listOf("设置", "英雄", "商城"),
            "查看商品详情" to listOf("商品详情", "搜索结果"),
            "对比两个商品" to listOf("商品A", "介绍"),
        )) {
            val tr = V2SubgoalTracker.fromGoal(goal)
            assertEquals(null, tr.verifyTerminal(goal, labels, true, true, 1, "one"))
            assertEquals(0, tr.verifiedCount())
        }
    }

    @Test fun launchProofOnlyAppliesToExactSingleTarget() {
        fun launch(s: String) = V2PlanEngine.exactLaunchGoal(s, "com.example.test", "测试应用")
        assertTrue(launch("open com.example.test"))
        assertTrue(launch("打开测试应用"))
        assertFalse(launch("打开测试应用查看详情"))
        assertFalse(launch("open com.example.test and change settings"))
        assertFalse(launch("open com.example.other"))
    }

    @Test fun conversationFactsAreNotExecutableSubgoals() {
        val wish = "open com.android.settings"
        val wrapped = "沿用本会话已核实事实：已打开设置。已经查看网络；已返回。新要求：" + wish
        assertEquals(listOf(wish), com.wangzan101.mika.cloud.V2Subgoals.split(wrapped))
        assertEquals(wish, com.wangzan101.mika.cloud.V2Subgoals.currentWish(wrapped))
        assertEquals("说明。新要求：帮助", com.wangzan101.mika.cloud.V2Subgoals.currentWish("说明。新要求：帮助"))
    }
}
