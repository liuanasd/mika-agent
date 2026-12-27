package com.wangzan101.mika.cloud

import android.app.KeyguardManager
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.PowerManager
import android.os.IBinder
import android.os.SystemClock
import android.util.DisplayMetrics
import android.view.Display
import android.view.Surface
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityWindowInfo
import com.wangzan101.mika.DevPrivacyFence
import com.wangzan101.mika.MikaApp
import com.wangzan101.mika.cap.phone.a11y.ScreenAccessibility
import com.wangzan101.mika.capsule.CapsuleMode
import com.wangzan101.mika.capsule.ControlBorder
import com.wangzan101.mika.capsule.IslandPreferences
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.settings.SafetyPreferences
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/** A single, revocable lease inside the existing one-engine task. No pairing, authorization,
 * command transport, credentials or launch component may come from the model. */
internal class SecondarySession(
    private val app: MikaApp, service: ScreenAccessibility?, private val taskId: String,
    private val current: () -> Boolean,
) {
    @Volatile private var service: ScreenAccessibility? = service
    internal fun rebindService(next: ScreenAccessibility?) {
        if (next != null) service = next
    }
    private data class Route(
        val helper: IMikaShell, val displayId: Int, val output: SecondaryOutput,
        val target: PlanApp, val task: Int,
    )
    private val route = AtomicReference<Route?>()
    private data class PendingLink(val route: Route, val goal: String, val until: Long)
    @Volatile private var pendingLink: PendingLink? = null

    fun expectSystemLink(source: PlanApp?, goal: String, until: Long) {
        val r = route.get()
        pendingLink = if (r != null && r.target == source && r.target.systemApp)
            PendingLink(r, goal, until) else null
    }

    // A system setting can open a platform-signed activity with no launcher.
    // Only a visible, unprotected root may establish the new binding.
    private fun followSystemLink(win: AccessibilityWindowInfo) {
        val link = pendingLink ?: return
        val r = link.route
        if (route.get() !== r || revoked.get() || win.displayId != r.displayId ||
            SystemClock.elapsedRealtime() >= link.until) return
        val root = win.root ?: return
        val pkg = root.packageName?.toString() ?: return
        if (pkg == r.target.pkg || root.windowId != win.id || !primaryFocus()) return
        runCatching {
            if (!authorized(r.helper) || r.helper.topTaskId(r.displayId) != r.task ||
                r.helper.displayOfTask(r.task) != r.displayId || r.helper.packageOfTask(r.task) != pkg ||
                PlanApplications.sensitivePackage(app, pkg) || !app.appAccess.current().canShare(pkg)) return
            val child = PlanApplications.linked(app, pkg, link.goal, null, r.target, null) ?: return
            if (!systemLinkAllowed(r.target.systemApp, child.systemApp, r.target.signer, child.signer,
                    link.until, SystemClock.elapsedRealtime())) return
            val next = r.copy(target = child)
            if (candidateWindow(next)?.id != win.id || !sameTask(next) ||
                SecondaryTree.inspect(root, win.id, pkg) == SecondaryTree.Verdict.PROTECTED) return
            if (pendingLink === link && !revoked.get() && route.compareAndSet(r, next)) {
                generation.incrementAndGet()
                pendingLink = null
            }
        }
    }

    private fun identityMatches(target: PlanApp): Boolean =
        if (target.component.className.isEmpty())
            PlanApplications.linked(app, target.pkg, "", target, null, null) == target
        else PlanApplications.bind(app, target.pkg, target.label) == target
    private val generation = AtomicLong()
    private val checkingLoss = AtomicBoolean()
    private val inspecting = SecondaryPolicy.InspectionGate()
    private val revoked = AtomicBoolean()
    private var primaryOnResume = false
    @Volatile var userPrefersMain: Boolean = false
    @Volatile private var lastHandoffTask: Int = -1
    @Volatile private var lastHandoffPkg: String? = null
    private val switching = AtomicBoolean(false)
    private var disconnect: Job? = null
    private val death = IBinder.DeathRecipient { handBack() }
    private val power get() = app.getSystemService(PowerManager::class.java)
    private val manager get() = app.getSystemService(DisplayManager::class.java)
    val displayId get() = route.get()?.displayId ?: Display.DEFAULT_DISPLAY
    val running get() = route.get() != null
    fun currentBounds(): android.graphics.Rect? = route.get()?.output?.let { android.graphics.Rect(0, 0, it.width, it.height) }
    fun currentPackage(): String? = route.get()?.target?.pkg
    fun currentTask(): Int = route.get()?.task ?: -1
    suspend fun captureCurrentJpeg(
        maxBytes: Int = VisualJpeg.MAX_BYTES,
        preferFresh: Boolean = true,
        waitFreshMs: Long = 450L,
    ): ByteArray? = route.get()?.output?.captureJpeg(
        maxBytes = maxBytes, waitFreshMs = waitFreshMs, preferFresh = preferFresh)
    fun markActionEnd(display: Int) {
        route.get()?.takeIf { it.displayId == display }?.output?.markActionEnd()
    }

    /** User takeover on the expanded preview. Injects only into the bound secondary display. */
    fun previewTap(x: Int, y: Int): Boolean {
        val r = route.get() ?: return false
        if (!current() || revoked.get() || r.displayId <= Display.DEFAULT_DISPLAY) return false
        val bounds = currentBounds() ?: return false
        if (x !in 0 until bounds.width() || y !in 0 until bounds.height()) return false
        return runCatching { r.helper.injectTap(r.displayId, x, y) }.getOrDefault(false)
    }

    suspend fun captureCurrentResult(
        maxBytes: Int = VisualJpeg.MAX_BYTES,
        preferFresh: Boolean = true,
        waitFreshMs: Long = 450L,
    ): SecondaryCaptureResult? {
        if (ensureLandscapeIsland()) delay(700L)
        val primary = route.get()?.output?.captureResult(
            maxBytes = maxBytes, waitFreshMs = waitFreshMs, preferFresh = preferFresh)
        // A nearly empty JPEG is a blank ImageReader buffer, not the live Unity frame.
        if (MainReadScreen.canUseBuffer(primary)) return primary
        // preferFresh controls waiting, not whether an already-consumed frame is evidence.
        val live = captureHelperIslandJpeg(maxBytes)
        android.util.Log.i("MikaSideDisplay", "recovery=" + when {
            live != null -> "LIVE_ISLAND_FRAME"
            primary?.fresh == true -> "SMALL_ISLAND_FRAME"
            else -> "NO_NEW_ISLAND_FRAME"
        })
        return live ?: primary?.takeIf { it.fresh }
    }

    /** ImageReader can miss a static Unity/privacy frame after the island is already
     * visible to SurfaceFlinger. Capture only the bound task display, never
     * Display 0, and never a display that is not the current lease. */
    private suspend fun captureHelperIslandJpeg(maxBytes: Int): SecondaryCaptureResult? =
        withContext(Dispatchers.IO) {
            val r = route.get() ?: return@withContext null
            if (r.displayId <= Display.DEFAULT_DISPLAY || !current()) return@withContext null
            val listed = runCatching {
                r.helper.runCommand("dumpsys SurfaceFlinger --display-id")
            }.getOrNull() ?: return@withContext null
            if (listed.getInt("exitCode", -1) != 0) return@withContext null
            val name = manager?.getDisplay(r.displayId)?.takeIf { it.isValid }?.name
                ?: return@withContext null
            val sfId = secondarySurfaceId(listed.getString("output").orEmpty(), name)
                ?: return@withContext null
            if (route.get() !== r || !current()) return@withContext null
            val dir = app.getExternalFilesDir(null) ?: return@withContext null
            val png = java.io.File(dir, "mika-vd-" + System.nanoTime() + ".png")
            val shot = runCatching {
                r.helper.runSystemCommand(
                    r.displayId,
                    "screencap -d $sfId -p '${png.absolutePath}'",
                )
            }.getOrNull()
            if (shot == null || shot.getInt("exitCode", -1) != 0 || !png.isFile || png.length() <= 0L) {
                png.delete()
                return@withContext null
            }
            val decoded = try {
                if (route.get() !== r || !current()) return@withContext null
                android.graphics.BitmapFactory.decodeFile(png.absolutePath)
            } finally {
                png.delete()
            }
            if (decoded == null) return@withContext null
            try {
                val jpeg = VisualJpeg.encodeBounded(decoded, maxBytes.coerceIn(16 * 1024, VisualJpeg.MAX_BYTES))
                    ?: return@withContext null
                SecondaryCaptureResult(
                    jpeg = jpeg,
                    frameSeq = SystemClock.elapsedRealtime(),
                    fresh = true,
                    width = decoded.width,
                    height = decoded.height,
                )
            } finally {
                if (!decoded.isRecycled) decoded.recycle()
            }
        }

    private fun authorized(helper: IMikaShell): Boolean = runCatching {
        val control = app.phone.shellControl
        val a11yOk = service == null || service === ScreenAccessibility.instance.value
        val shellReady = control.status.value == BuiltinShellStatus.Running
        current() && !revoked.get() && app.phone.hub.shell.value === helper &&
            a11yOk && !app.appAccess.sensitiveUi &&
            !app.phone.smsLogin.privateLoginActive && helper.asBinder().isBinderAlive &&
            shellReady &&
            SecondaryPolicy.available(IslandPreferences.secondary(app), Build.VERSION.SDK_INT,
                FeatureFlags.get(app).capsuleMode() != CapsuleMode.Off,
                control.paired || control.shizukuStart || shellReady,
                control.paused, control.rootStart, helper.identity()?.firstOrNull(),
                power?.isInteractive == true && app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked == false)
    }.getOrDefault(false)

    private fun landscapeTarget(target: PlanApp): Boolean = runCatching {
        val pm = app.packageManager
        val component = target.component.takeIf { it.className.isNotBlank() }
            ?: pm.getLaunchIntentForPackage(target.pkg)?.component
            ?: return@runCatching false
        when (pm.getActivityInfo(component, 0).screenOrientation) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
            ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE -> true
            else -> false
        }
    }.getOrDefault(false)

    private fun preserveSession(target: PlanApp) = landscapeTarget(target) || runCatching {
        val info = app.packageManager.getActivityInfo(target.component, 0)
        info.applicationInfo.category == android.content.pm.ApplicationInfo.CATEGORY_GAME ||
            DisplayRecovery.handlesRuntimeLayout(info.screenOrientation, info.configChanges)
    }.getOrDefault(false)

    // Match dp bounds and density together before a game arrives. Never resize a live game here.
    @Suppress("DEPRECATION")
    private fun matchMainDisplay(helper: IMikaShell, id: Int, sink: SecondaryOutput, target: PlanApp) {
        val main = manager?.getDisplay(Display.DEFAULT_DISPLAY) ?: return
        val dm = DisplayMetrics().also(main::getRealMetrics)
        val memory = android.app.ActivityManager.MemoryInfo()
        val am = app.getSystemService(android.app.ActivityManager::class.java) ?: return
        am.getMemoryInfo(memory)
        if (am.isLowRamDevice || memory.lowMemory || !DisplayRecovery.canMatchDisplay(
                dm.widthPixels, dm.heightPixels, dm.densityDpi, memory.availMem)) return
        val alreadyLandscape = dm.widthPixels > dm.heightPixels && runCatching {
            val task = helper.topTaskId(Display.DEFAULT_DISPLAY)
            task > 0 && helper.packageOfTask(task) == target.pkg
        }.getOrDefault(false)
        val (w, h) = SecondaryPolicy.islandOutputSize(dm.widthPixels, dm.heightPixels, alreadyLandscape || sink.width > sink.height)
        val matched = sink.resizeIsland(w, h, dm.densityDpi) { surface, width, height, dpi ->
            helper.resizeDisplay(id, surface, width, height, dpi)
        }
        DevTraceLog.i("MikaSideDisplay", "match_main=$matched size=${sink.width}x${sink.height} dpi=${sink.dpi}")
    }

    private fun letterboxedWindow(r: Route, windows: List<AccessibilityWindowInfo>): Boolean {
        if (r.output.width >= r.output.height) return false
        val win = windows.firstOrNull {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.displayId == r.displayId
        } ?: return false
        val bounds = android.graphics.Rect().also(win::getBoundsInScreen)
        return SecondaryPolicy.landscapeLetterboxed(
            bounds.width(), bounds.height(), r.output.width, r.output.height)
    }

    private fun relandscapeIfLetterboxed(r: Route, windows: List<AccessibilityWindowInfo>): Boolean {
        if (!letterboxedWindow(r, windows)) return false
        val (nextW, nextH) = SecondaryPolicy.islandOutputSize(r.output.width, r.output.height, true)
        val resized = r.output.resizeIsland(nextW, nextH) { surface, w, h, dpi ->
            r.helper.resizeDisplay(r.displayId, surface, w, h, dpi)
        }
        // Let the live task redraw. A resize is not evidence of a missing activity.
        return resized
    }

    /** Runtime landscape requests can letterbox after a portrait island has already
     * been admitted. Resize from the live window, never from Display 0. */
    fun ensureLandscapeIsland(): Boolean {
        val r = route.get() ?: return false
        val windows = service?.windowsOn(r.displayId).orEmpty()
        return try {
            relandscapeIfLetterboxed(r, windows)
        } finally {
            windows.forEach { runCatching { it.recycle() } }
        }
    }

    private fun sameTask(r: Route) = runCatching {
        authorized(r.helper) && r.helper.hasDisplay(r.displayId) && r.helper.topTaskId(r.displayId) == r.task &&
            r.helper.displayOfTask(r.task) == r.displayId &&
            DisplaySwitchPolicy.taskOwnedByTarget(
                packageOfTask = r.helper.packageOfTask(r.task),
                expectedPkg = r.target.pkg,
                boundTask = true,
            ) &&
            identityMatches(r.target)
    }.getOrDefault(false)

    private fun primaryFocus(): Boolean {
        val svc = service ?: return true
        val windows = svc.windowsOn(Display.DEFAULT_DISPLAY)
        // Moving a leftover task onto the island can briefly leave Display 0 with no
        // focused window. That is not a stolen secondary focus.
        val applicationFocused = windows.any {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.isFocused
        }
        return SecondaryPolicy.islandKeepsPrimaryFocus(
            applicationWindowFocused = applicationFocused,
            anyWindowFocused = windows.any { it.isFocused },
        )
    }

    /**
     * Zero-Accessibility pure-vision Virtual Secondary Display launch via [IMikaShell].
     * Uses `createDisplay()` (TRUSTED + OWN_FOCUS + STEAL_TOP_FOCUS_DISABLED + Fullscreen +
     * IME_LOCAL + KeepAwake) so the target app runs completely isolated in the background
     * without disturbing the user's main screen (Display 0).
     * Returns `true` if the target app is live on `displayId > 0`, or `false` to fall back
     * smoothly to Display 0 (never leaving the task dead-ended).
     */
    suspend fun launchOnShell(target: PlanApp): Boolean = withContext(Dispatchers.IO) {
        if (userPrefersMain || primaryOnResume || !IslandPreferences.secondary(app)) return@withContext false
        if (!SafetyPreferences.current().allowS1 &&
            (PlanApplications.sensitivePackage(app, target.pkg) || ShellPureVisionScreen.isSensitivePackage(target.pkg))) {
            return@withContext false
        }
        val sdk = Build.VERSION.SDK_INT
        val helper = app.phone.hub.shell.value?.takeIf { sdk >= SecondaryGuard.MIN_SDK && authorized(it) }
            ?: return@withContext false
        val supportsActivities = runCatching {
            app.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)
        }.getOrDefault(false)
        val support = SecondaryGuard.checkSupport(sdk, helperReady = true,
            supportsActivities = supportsActivities,
            islandEnabled = FeatureFlags.get(app).capsuleMode() != CapsuleMode.Off)
        if (support is SecondarySupportResult.Unsupported) {
            DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision fallback=${support.code} pkg=${target.pkg}")
            return@withContext false
        }

        // Reuse existing VirtualDisplay if already active (supports multi-app switching inside the same VD).
        val existing = route.get()
        if (existing != null && existing.helper === helper && runCatching { helper.hasDisplay(existing.displayId) }.getOrDefault(false)) {
            if (existing.target.pkg == target.pkg && sameTask(existing)) {
                return@withContext true
            }
            val rc = runCatching { helper.startApp(existing.displayId, target.pkg) }.getOrDefault(2)
            if (rc == 0) {
                for (attempt in 0 until 18) {
                    if (!authorized(helper)) break
                    val task = runCatching { helper.topTaskId(existing.displayId) }.getOrDefault(-1)
                    if (task > 0 && runCatching { helper.packageOfTask(task) }.getOrNull() == target.pkg) {
                        val updated = existing.copy(target = target, task = task)
                        route.set(updated)
                        existing.output.clear()
                        DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision switched display=${existing.displayId} task=$task pkg=${target.pkg}")
                        return@withContext true
                    }
                    delay(180L)
                }
            }
            DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision switch_failed rc=$rc pkg=${target.pkg}")
            return@withContext false
        }

        val dm = app.getResources().displayMetrics
        val shortEdge = minOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(720)
        val longEdge = maxOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1280)
        val scale = minOf(1f, 720f / shortEdge, 1600f / longEdge)
        val rawWidth = ((dm.widthPixels * scale).toInt() and 1.inv()).coerceIn(360, 1080)
        val rawHeight = ((dm.heightPixels * scale).toInt() and 1.inv()).coerceIn(640, 1920)
        val (vdWidth, vdHeight) = SecondaryPolicy.islandOutputSize(rawWidth, rawHeight, landscapeTarget(target))
        val vdDpi = (dm.densityDpi * scale).toInt().coerceIn(160, 480)
        val sink = runCatching {
            SecondaryOutput(vdWidth, vdHeight, vdDpi, { proof() }, captureMode = true) {
                power?.let { it.isPowerSaveMode || it.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE } != false
            }
        }.getOrNull() ?: return@withContext false

        var id = Display.INVALID_DISPLAY
        var admitted = false
        var reserved = false
        try {
            id = runCatching { helper.createDisplay(sink.surface, sink.width, sink.height, sink.dpi) }
                .getOrDefault(Display.INVALID_DISPLAY)
            if (id <= Display.DEFAULT_DISPLAY || !authorized(helper) ||
                manager?.getDisplay(id)?.isValid != true || !helper.hasDisplay(id)) {
                DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision createDisplay_failed id=$id")
                return@withContext false
            }
            withContext(Dispatchers.Main.immediate) {
                reserved = ControlBorder.reserveSecondary(id)
            }
            if (!reserved || !authorized(helper)) return@withContext false

            if (preserveSession(target)) matchMainDisplay(helper, id, sink, target)
            val rc = runCatching { helper.startApp(id, target.pkg) }.getOrDefault(2)
            if (rc != 0) {
                DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision startApp_failed display=$id rc=$rc pkg=${target.pkg}")
                return@withContext false
            }
            for (attempt in 0 until 20) {
                if (!authorized(helper)) break
                val task = runCatching { helper.topTaskId(id) }.getOrDefault(-1)
                if (task > 0 && runCatching { helper.packageOfTask(task) }.getOrNull() == target.pkg) {
                    val r = Route(helper, id, sink, target, task)
                    if (!sameTask(r)) break
                    if (!owner.compareAndSet(null, this@SecondarySession)) break
                    synchronized(route) {
                        route.set(r)
                        admitted = true
                        ControlBorder.registerDisplayGlow(r.displayId, true)
                        visible.value = true
                        activeDisplayFlow.value = r.displayId
                    }
                    DevTraceLog.i(
                        "MikaSideDisplay",
                        "engine=shell_pure_vision route=SIDE display=$id task=$task pkg=${target.pkg} size=${sink.width}x${sink.height}@${sink.dpi}dpi",
                    )
                    try {
                        helper.asBinder().linkToDeath(death, 0)
                        disconnect = app.appScope.launch(Dispatchers.IO) {
                            app.phone.hub.shell.first { it !== helper }
                            if (route.get()?.helper === r.helper) handBack()
                        }
                        if (!authorized(helper)) handBack()
                    } catch (_: Exception) { handBack() }
                    return@withContext true
                }
                delay(180L)
            }
            DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision land_timeout display=$id pkg=${target.pkg}")
            false
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (t: Throwable) {
            DevTraceLog.i("MikaSideDisplay", "engine=shell_pure_vision launch_error=${t.javaClass.simpleName}:${t.message}")
            false
        } finally {
            if (!admitted) {
                try {
                    if (id > 0) destroy(helper, id, sink, target, move = false, task = null)
                    else sink.close()
                } finally {
                    if (reserved) ControlBorder.releaseSecondary(id)
                }
            }
        }
    }

    /** A main-screen proposal can be made only after a user-initiated resume.
     * Never turn a failed probe into an implicit launch on display 0. */
    private fun unavailable(problem: SecondarySupportResult.Unsupported): Nothing {
        primaryOnResume = true
        if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay",
            "fallback=${problem.status} cause=${problem.code}")
        throw problem.hold()
    }

    /** Returning false is reserved for the ordinary, independently checked
     * primary path. No launch is retried after an ambiguous handoff. */
    suspend fun launch(target: PlanApp, source: PlanFrame, proposal: PlanProposal, expires: Long,
                       handoff: suspend () -> Unit): Boolean {
        val active = route.get()
        if (active != null || source.boundDisplay != Display.DEFAULT_DISPLAY) {
            // This is the NEW proposal, before either handoff callback or Android launch.
            // The previous task must still be public, focused and owned on this display.
            val observed = try {
                if (active == null || source.pkg != active.target.pkg || source.version != active.target.version ||
                    proposal.packageName != target.pkg || PlanApplications.sensitivePackage(app, target.pkg) ||
                    DevPrivacyFence.privateApp(target.pkg) || PlanApplications.bind(app, target.pkg, target.label) != target)
                    null
                else proof(notifyLostTask = false)?.takeIf {
                    it.task == active.task && it.display == active.displayId && sameTask(active) &&
                        route.get() === active && it.epoch == generation.get() && !revoked.get() &&
                        source.generation == ScreenAccessibility.windowGeneration() &&
                        android.os.SystemClock.elapsedRealtime() < expires
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
            val halt = SecondaryGuard.nextAppHold(source, proposal, observed)
            // Do not bring the old task over the user's foreground window. Resume
            // consumes a new primary observation/proposal, never this launch.
            if (halt.reason == "NATIVE_HOLD") finish(handoff = false) else revoke()
            throw halt
        }
        if (primaryOnResume || !IslandPreferences.secondary(app)) return false
        if (PlanApplications.sensitivePackage(app, target.pkg) || DevPrivacyFence.privateApp(target.pkg))
            throw PlanHalt("PROTECTED_TARGET", "目标应用涉及私密内容，未开启副屏，请亲自处理。", "HELD")
        val sdk = Build.VERSION.SDK_INT
        val helper = app.phone.hub.shell.value?.takeIf { sdk >= SecondaryGuard.MIN_SDK && authorized(it) }
        val support = SecondaryGuard.checkSupport(sdk, helperReady = helper != null,
            supportsActivities = runCatching {
                app.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)
            }.getOrNull(),
            islandEnabled = FeatureFlags.get(app).capsuleMode() != CapsuleMode.Off)
        if (support is SecondarySupportResult.Unsupported) unavailable(support)
        checkNotNull(helper)
        if (!runCatching { primaryFocus() }.getOrDefault(false))
            unavailable(SecondaryGuard.noFocus)
        val svc = service ?: return false
        val dm = svc.resources.displayMetrics
        val scale = minOf(1f, 720f / minOf(dm.widthPixels, dm.heightPixels),
            1440f / maxOf(dm.widthPixels, dm.heightPixels))
        val (islandW, islandH) = SecondaryPolicy.islandOutputSize(
            (dm.widthPixels*scale).toInt(), (dm.heightPixels*scale).toInt(), landscapeTarget(target))
        val sink = runCatching { SecondaryOutput(islandW, islandH,
            (dm.densityDpi*scale).toInt().coerceIn(120,640), { proof() }, captureMode = true) {
                power?.let { it.isPowerSaveMode || it.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE } != false
            } }.getOrNull() ?: unavailable(SecondaryGuard.noDisplay)
        var id = Display.INVALID_DISPLAY
        var handed = false
        var protectedHandoff = false
        var admitted = false
        var reserved = false
        var observedTask: Int? = null
        try {
            id = helper.createIslandDisplay(sink.surface, sink.width, sink.height, sink.dpi)
            if (id <= Display.DEFAULT_DISPLAY || !authorized(helper) || !primaryFocus() ||
                manager?.getDisplay(id)?.isValid != true || !helper.hasDisplay(id)) unavailable(SecondaryGuard.noDisplay)
            if (PlanApplications.bind(app, target.pkg, target.label) != target)
                throw PlanHalt("APP_CHANGED", "目标应用已变更，未启动。")
            val preserve = preserveSession(target)
            if (preserve) matchMainDisplay(helper, id, sink, target)
            // Keep display 0 dark before the OS sees the launch. Set the
            // flag inside withContext: cancellation may discard its return.
            withContext(Dispatchers.Main.immediate) {
                reserved = ControlBorder.reserveSecondary(id)
            }
            if (!reserved || !authorized(helper)) unavailable(SecondaryGuard.noDisplay)
            handoff()
            // A rejected stale preflight above must not change the next proposal's display.
            primaryOnResume = true
            handed = true
            // An already running Settings/task on display 0 is reused by am start and
            // never lands on the island. Move that root task first; only cold-start
            // when no task exists. START_IN_USE_ON_MAIN is retried as a move.
            val userId = android.os.Process.myUid() / 100000
            fun existingTask(): IntArray? = runCatching {
                helper.findTaskForPackage(target.pkg, userId, id)
            }.getOrNull()?.takeIf { it.size >= 2 && it[0] > 0 }
            fun moveExisting(found: IntArray): Boolean {
                if (found[1] == id) return true
                return runCatching { helper.moveTask(found[0], id) }.getOrDefault(false) &&
                    runCatching { helper.displayOfTask(found[0]) }.getOrDefault(-1) == id
            }
            val preexisting = existingTask()
            var moved = preexisting != null && moveExisting(preexisting)
            // Keep a live game in place. Ordinary apps still need their launcher entry.
            fun enter() = DisplayRecovery.enterIsland(moved, preserve) {
                helper.startIslandApp(id, target.pkg, target.component.className)
            }
            var result = enter()
            if (result == 1) {
                val retry = existingTask()
                if (retry != null && moveExisting(retry)) {
                    moved = true
                    result = enter()
                }
                if (result == 1 && !moved) {
                    handed = false // helper positively declined before am start; no OS launch occurred
                    unavailable(SecondaryGuard.declined)
                }
            }
            // A successful command is not evidence that the launch reached this display.
            for (attempt in 0 until 72) {
                if (!authorized(helper)) break
                val task = helper.topTaskId(id)
                if (task > 0 && helper.packageOfTask(task) == target.pkg) {
                    val r = Route(helper, id, sink, target, task)
                    if ((observedTask != null && task != observedTask) || !sameTask(r)) break
                    observedTask = task
                    val windows = svc.windowsOn(id)
                    if (hasProtectedWindow(r, windows)) {
                        sink.stop()
                        protectedHandoff = true
                        throw PlanHalt("PROTECTED_SCREEN", LOGIN_PREVIEW_HOLD, "HELD")
                    }
                    val resized = relandscapeIfLetterboxed(r, windows)
                    windows.forEach { runCatching { it.recycle() } }
                    if (resized) {
                        delay(500)
                        continue
                    }
                    val sizedWindows = svc.windowsOn(id)
                    val admittedNow = primaryFocus() &&
                        (candidateWindow(r, sizedWindows) != null || helperVisionSurface(r, sizedWindows))
                    sizedWindows.forEach { runCatching { it.recycle() } }
                    if (admittedNow) {
                        if (!owner.compareAndSet(null, this)) break
                        synchronized(route) {
                            route.set(r)
                            admitted = true
                            ControlBorder.registerDisplayGlow(r.displayId, true)
                            visible.value = true
                            activeDisplayFlow.value = r.displayId
                        }
                        if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay", "route=SIDE dual_focus=true")
                        try {
                            helper.asBinder().linkToDeath(death, 0)
                            disconnect = app.appScope.launch(Dispatchers.IO) {
                                app.phone.hub.shell.first { it !== helper }
                                if (route.get()?.helper === r.helper) handBack()
                            }
                            if (!authorized(helper)) handBack()
                        } catch (_: Exception) { handBack() }
                        return true
                    }
                }
                delay(140)
            }
            // No independent focus proof: neither claim success nor move an
            // unconfirmed launch over the owner's foreground app.
            throw SecondaryGuard.uncertainLaunch()
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: PlanHalt) {
            throw e
        } catch (_: Exception) {
            if (handed) throw SecondaryGuard.uncertainLaunch()
            unavailable(SecondaryGuard.noDisplay)
        } finally {
            if (!admitted) {
                try {
                    if (id > 0) destroy(helper, id, sink, target, protectedHandoff, observedTask)
                    else sink.close()
                } finally {
                    if (reserved) ControlBorder.releaseSecondary(id)
                }
            }
        }
    }

    /** Geometry is not the security boundary: a password/payment dialog may be smaller
     * than the display and may sit above its parent. Inspect only this task's package,
     * never use a dialog (or another app's window) as a preview or action target. */
    private fun hasProtectedWindow(r: Route, windows: List<AccessibilityWindowInfo>): Boolean =
        windows.any { win ->
            if (win.displayId != r.displayId || win.type != AccessibilityWindowInfo.TYPE_APPLICATION)
                return@any false
            val root = win.root ?: return@any false
            root.windowId == win.id && root.packageName?.toString() == r.target.pkg &&
                SecondaryTree.inspect(root, win.id, r.target.pkg) == SecondaryTree.Verdict.PROTECTED
        }

    private fun candidateWindow(r: Route, windows: List<AccessibilityWindowInfo> =
        service?.windowsOn(r.displayId).orEmpty()): AccessibilityWindowInfo? {
        // Extra system/IME windows on the island must not hide the sole app window.
        val win = windows.singleOrNull {
            it.type == AccessibilityWindowInfo.TYPE_APPLICATION && it.displayId == r.displayId
        } ?: return null
        if (win.isInPictureInPictureMode) return null
        if (!SecondaryPolicy.secondaryWindowAdmissible(win.isFocused, win.isActive,
                windows.any { it.isFocused })) return null
        if (win.childCount > 0 || win.parent != null) return null
        val bounds = android.graphics.Rect().also(win::getBoundsInScreen)
        val region = android.graphics.Region().also(win::getRegionInScreen)
        if (bounds.isEmpty ||
            !SecondaryPolicy.secondaryWindowCoversDisplay(
                bounds.left, bounds.top, bounds.right, bounds.bottom,
                r.output.width, r.output.height)) return null
        val root = win.root
        if (root != null) {
            return win.takeIf { root.windowId == win.id && root.packageName?.toString() == r.target.pkg }
        }
        // Games can expose a fullscreen island window with no readable root.
        return win.takeIf { sameTask(r) }
    }

    /** Helper-bound task on this island, used when accessibility cannot confirm a
     * sparse or rotating game window. Foreign packages on the same display still block. */
    fun helperVisionSurface(rWindows: List<AccessibilityWindowInfo>? = null): Boolean {
        val r = route.get() ?: return false
        val windows = rWindows ?: service?.windowsOn(r.displayId).orEmpty()
        return helperVisionSurface(r, windows)
    }

    private fun helperVisionSurface(r: Route, windows: List<AccessibilityWindowInfo>): Boolean {
        if (!sameTask(r) || !primaryFocus() || hasProtectedWindow(r, windows)) return false
        return windows.none { win ->
            if (win.displayId != r.displayId || win.type != AccessibilityWindowInfo.TYPE_APPLICATION)
                false
            else {
                val pkg = win.root?.packageName?.toString()
                pkg != null && pkg != r.target.pkg
            }
        }
    }

    fun verifyWindow(win: AccessibilityWindowInfo) {
        followSystemLink(win)
        val svc = service ?: return
        val r = route.get() ?: return
        val bound = sameTask(r)
        val windows = if (bound) svc.windowsOn(r.displayId) else emptyList()
        val candidate = if (bound) candidateWindow(r, windows) else null
        if (candidate?.id != win.id && hasProtectedWindow(r, windows)) {
            throw PlanHalt("PROTECTED_SCREEN", LOGIN_PREVIEW_HOLD, "HELD")
        }
        if (!bound || !primaryFocus() || win.displayId != r.displayId) {
            revoke()
            throw PlanHalt("SECONDARY_HANDOFF", "副屏已不可用，已暂停，请在主屏核对。", "HELD")
        }
        if (candidate?.id != win.id && !helperVisionSurface(r, windows)) {
            revoke()
            throw PlanHalt("SECONDARY_HANDOFF", "副屏已不可用，已暂停，请在主屏核对。", "HELD")
        }
        val root = win.root
        if (root == null) {
            if (!helperVisionSurface(r, windows)) {
                revoke()
                throw PlanHalt("SECONDARY_HANDOFF", "无法确认副屏，已暂停。", "HELD")
            }
            return
        }
        if (SecondaryTree.inspect(root, win.id, r.target.pkg) == SecondaryTree.Verdict.PROTECTED) {
            throw PlanHalt("PROTECTED_SCREEN", LOGIN_PREVIEW_HOLD, "HELD")
        }
    }

    fun metrics(): DisplayMetrics {
        val r = route.get() ?: return (service?.resources ?: app.getResources()).displayMetrics
        val display = manager?.getDisplay(r.displayId)?.takeIf { it.isValid }
            ?: throw PlanHalt("SECONDARY_HANDOFF", "副屏已断开，回主屏后继续。", "HELD")
        return app.createDisplayContext(display).resources.displayMetrics
    }

    /** v4.4 C07-1: hard block — a secondary action whose target display differs from
     * the bound display (or falls back to main display 0) is rejected, never injected. */
    private fun assertDisplayIsolation(expectedDisplayId: Int, actionDisplayId: Int) {
        if (!SecondaryGuard.verifyActionDisplay(expectedDisplayId, actionDisplayId)) {
            revoke()
            throw PlanHalt("DISPLAY_ISOLATION_VIOLATION", "副屏动作目标屏幕不一致，已拦截，未注入主屏。", "HELD")
        }
    }

    /** Only query the already-authorized helper. Accessibility window IDs are NOT
     * Android task IDs. Unknown task, lock, display or helper state means no recovery. */
    fun backFocus(target: PlanApp, display: Int): ProtectedBack.Focus? {
        val svc = service ?: return null
        if (Build.VERSION.SDK_INT < 34 || display != displayId || !current() ||
            svc !== ScreenAccessibility.instance.value || app.appAccess.sensitiveUi ||
            app.phone.smsLogin.privateLoginActive || power?.isInteractive != true ||
            app.getSystemService(KeyguardManager::class.java)?.isDeviceLocked != false) return null
        val helper = app.phone.hub.shell.value ?: return null
        val control = app.phone.shellControl
        val generation = ScreenAccessibility.windowGeneration()
        val event = ScreenAccessibility.lastEventUptimeMs(display)
        val touches = ScreenAccessibility.mainInteractionCount()
        if (control.status.value != BuiltinShellStatus.Running || control.paused || control.rootStart ||
            !(control.paired || control.shizukuStart) || helper.identity()?.firstOrNull() != 2000 ||
            PlanApplications.bind(app, target.pkg, target.label) != target) return null
        val task = helper.topTaskId(display)
        val boundHere = display != Display.DEFAULT_DISPLAY && route.get()?.let {
            it.displayId == display && it.task == task && it.target == target
        } == true
        if (task <= 0 || helper.displayOfTask(task) != display ||
            !DisplaySwitchPolicy.taskOwnedByTarget(helper.packageOfTask(task), target.pkg, boundHere)) return null
        val active = route.get()
        if (display != Display.DEFAULT_DISPLAY && (active == null || active.displayId != display ||
                active.task != task || active.target != target || !sameTask(active) || !primaryFocus())) return null
        val all = svc.windowsOnAllDisplays
        // A global BACK has no display selector. Require unambiguous primary focus.
        if (display == Display.DEFAULT_DISPLAY && (active != null || all.size() != 1)) return null
        val windows = all[display] ?: return null
        val win = windows.singleOrNull { it.type == AccessibilityWindowInfo.TYPE_APPLICATION } ?: return null
        val admittedFocus = if (display == Display.DEFAULT_DISPLAY) win.isFocused
            else SecondaryPolicy.secondaryWindowAdmissible(win.isFocused, win.isActive, windows.any { it.isFocused })
        if (!admittedFocus || win.displayId != display || win.isInPictureInPictureMode ||
            (display == Display.DEFAULT_DISPLAY && !win.isActive) || win.parent != null || win.childCount != 0 ||
            windows.any { it.id != win.id && (it.isFocused || it.isActive ||
                it.type == AccessibilityWindowInfo.TYPE_INPUT_METHOD) }) return null
        // No child prefetch, labels, screenshots or OCR for a focus probe.
        val root = win.getRoot(0) ?: return null
        if (root.windowId != win.id || root.packageName?.toString() != target.pkg || root.isPassword ||
            root.isAccessibilityDataSensitive || displayId != display || route.get() !== active ||
            helper !== app.phone.hub.shell.value || helper.topTaskId(display) != task ||
            generation != ScreenAccessibility.windowGeneration() || event != ScreenAccessibility.lastEventUptimeMs(display) ||
            touches != ScreenAccessibility.mainInteractionCount() || !current()) return null
        return ProtectedBack.Focus(display, task, target.pkg, win.id, generation, event, touches, helper)
    }

    private val backInFlight = AtomicBoolean()
    private val restarted = AtomicBoolean()

    // Keep the window observer from cancelling the action between dispatch and readback.
    private fun trackedBack(display: Int, send: () -> Boolean): Boolean {
        val r = route.get() ?: return false
        if (display != r.displayId || !backInFlight.compareAndSet(false, true)) return false
        val h = r.helper
        fun live() = !switching.get() && route.get() === r && authorized(h) &&
            app.cloud.plans.progress.value?.let { it.taskId == taskId && it.running } == true
        try {
            if (!live() || !sameTask(r) || !send()) return false
            Thread.sleep(320)
            if (route.get() === r && sameTask(r)) return true
            val task = DisplayRecovery.settle(
                active = { live() && h.hasDisplay(display) && identityMatches(r.target) },
                locate = { h.findTaskForPackage(r.target.pkg, -1, display) },
                top = { h.topTaskId(display) },
                display = display,
                reopen = {
                    if (!live() || !restarted.compareAndSet(false, true)) false else {
                        r.output.clear()
                        android.util.Log.i("MikaSideDisplay", "task_id=$taskId display=$display recovery=REOPEN_AFTER_BACK")
                        h.startIslandApp(display, r.target.pkg, r.target.component.className) == 0
                    }
                },
                sleep = { Thread.sleep(140) },
            )
            val next = task?.let { r.copy(task = it) }
            if (next != null && live() && sameTask(next) && route.compareAndSet(r, next)) {
                generation.incrementAndGet()
                r.output.clear()
                r.output.action()
                android.util.Log.i("MikaSideDisplay", "task_id=$taskId display=$display recovery=REBOUND")
                return true
            }
            if (live()) revoke()
            throw PlanHalt("APP_UNAVAILABLE", "返回后目标应用已离开副屏，无法核实恢复结果，未重复返回。", "FAILED")
        } catch (e: android.os.RemoteException) {
            throw PlanHalt("PLAN_INTERRUPTED", "控制助手断开，返回结果未核实。", "FAILED")
        } finally {
            backInFlight.set(false)
        }
    }

    fun back(expectedWindow: Int, expectedDisplay: Int, fresh: () -> Boolean = { true }): Boolean {
        fun hold(): Nothing {
            revoke()
            throw PlanHalt("SECONDARY_HANDOFF", "副屏返回无法核验，已暂停，请在主屏核对。", "HELD")
        }
        val r = route.get() ?: hold()
        try {
            @Suppress("DEPRECATION")
            val uid = app.packageManager.getApplicationInfo(r.target.pkg, 0).uid
            if (r.displayId != expectedDisplay) hold()
            val win = candidateWindow(r)?.takeIf { it.id == expectedWindow || expectedWindow <= 0 }
            if (win != null) {
                // v4.4 C07-1: a secondary action must never leak to the main display.
                assertDisplayIsolation(r.displayId, win.displayId)
                verifyWindow(win)
            } else if (!helperVisionSurface()) hold()
            // Return false before dispatch so the engine reports NOT_ISSUED and reads a fresh frame.
            if (app.cloud.plans.deferEntryBack(taskId, r.target.pkg, preserveSession(r.target))) {
                android.util.Log.i("MikaSideDisplay", "task_id=$taskId display=$expectedDisplay recovery=REOBSERVE_ENTRY")
                return false
            }
            // Called on the IO worker. Keep dispatch and acknowledgement in one operation.
            if (!trackedBack(expectedDisplay) {
                    route.get() === r && fresh() && r.helper.backIslandApp(r.displayId, r.task, r.target.pkg, uid)
                }) hold()
            return true
        } catch (e: PlanHalt) {
            revoke()
            throw e
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            // Old helper, dead Binder, rejected key or unknown delivery: never retry elsewhere.
            hold()
        }
    }

    fun action() { route.get()?.output?.action() }

    /** Handoff and stop revoke the preview before the independent task coroutine unwinds. */
    fun revoke() {
        val active = synchronized(route) {
            val r = route.get() ?: return
            revoked.set(true)
            generation.incrementAndGet()
            ControlBorder.registerDisplayGlow(r.displayId, false)
            r
        }
        active.output.stop()
    }

    private fun handBack(securityHold: Boolean = false) {
        if (!running || revoked.get()) return
        if (securityHold) {
            // Keep the secondary lease so login can finish on the preview.
            // If the preview is black or IME focus is limited, the island still
            // offers a one-tap switch to the main display.
            app.cloud.plans.pause(taskId, securityHold = true)
            return
        }
        primaryOnResume = true
        revoke()
        app.cloud.plans.pause(taskId, securityHold)
    }

    private fun proof(notifyLostTask: Boolean = true): SecondaryPolicy.Proof? {
        val r = route.get() ?: return null
        val before = generation.get()
        if (!sameTask(r)) {
            val settling = pendingLink?.let { it.route === r && SystemClock.elapsedRealtime() < it.until } == true
            if (!switching.get() && !settling && notifyLostTask && route.get() === r && !revoked.get() &&
                !backInFlight.get() && checkingLoss.compareAndSet(false, true)) {
                app.appScope.launch(Dispatchers.IO) {
                    try {
                        delay(550)
                        if (route.get() === r && !switching.get() && !backInFlight.get() && !revoked.get() &&
                            !sameTask(r) && route.get() === r) {
                            val gone = runCatching {
                                authorized(r.helper) && r.helper.hasDisplay(r.displayId) &&
                                    r.helper.topTaskId(r.displayId) < 0 &&
                                    r.helper.findTaskForPackage(r.target.pkg, -1, r.displayId)?.isEmpty() == true
                            }.getOrDefault(false)
                            if (route.get() === r && !switching.get() && !backInFlight.get() && !revoked.get()) {
                                if (gone) app.cloud.plans.targetExited(taskId) else handBack()
                            }
                        }
                    } finally {
                        checkingLoss.set(false)
                    }
                }
            }
            return null
        }
        val svc = service
        if (svc == null) {
            // Zero-Accessibility pure-vision Shell mode: verify via live Shell task binding + S1 guard.
            val s1Blocked = !SafetyPreferences.current().allowS1 &&
                (PlanApplications.sensitivePackage(app, r.target.pkg) || ShellPureVisionScreen.isSensitivePackage(r.target.pkg))
            if (s1Blocked) {
                handBack(securityHold = true)
                return null
            }
            if (route.get() !== r || before != generation.get() || revoked.get()) return null
            return SecondaryPolicy.Proof(
                display = r.displayId, task = r.task, window = r.task, epoch = before,
                focused = true, primaryFocused = true, exclusive = true, bound = true, publicTree = true,
            )
        }
        val windows = svc.windowsOn(r.displayId)
        val win = candidateWindow(r, windows) ?: run {
            // Closed or transitioning previews must not suppress S1/S2 detection.
            if (hasProtectedWindow(r, windows)) {
                handBack(securityHold = true)
                return null
            }
            if (!helperVisionSurface(r, windows) ||
                route.get() !== r || before != generation.get() || revoked.get()) return null
            return SecondaryPolicy.Proof(
                display = r.displayId, task = r.task, window = r.task, epoch = before,
                focused = true, primaryFocused = true, exclusive = true, bound = true, publicTree = true,
            )
        }
        val root = win.root ?: run {
            if (!helperVisionSurface(r, windows) ||
                route.get() !== r || before != generation.get() || revoked.get()) return null
            return SecondaryPolicy.Proof(
                display = r.displayId, task = r.task, window = win.id, epoch = before,
                focused = true, primaryFocused = true, exclusive = true, bound = true, publicTree = true,
            )
        }
        val safe = SecondaryTree.inspect(root, win.id, r.target.pkg)
        if (safe == SecondaryTree.Verdict.PROTECTED) { handBack(securityHold = true); return null }
        if (!app.appAccess.current().canShare(r.target.pkg) ||
            route.get() !== r || before != generation.get() || revoked.get()) return null
        // Proof.focused is the admission bit: STEAL_TOP_FOCUS_DISABLED leaves the
        // secondary window globally unfocused, matching candidateWindow().
        val admittedFocus = SecondaryPolicy.secondaryWindowAdmissible(
            win.isFocused, win.isActive, windows.any { it.isFocused })
        return SecondaryPolicy.Proof(r.displayId, r.task, win.id, before, admittedFocus,
            primaryFocus(), exclusive = true, bound = true, publicTree = safe == SecondaryTree.Verdict.PUBLIC)
    }

    private fun event(id: Int, type: Int, password: Boolean) {
        val r = route.get() ?: return
        if (id != r.displayId && id != Display.INVALID_DISPLAY) return
        if (revoked.get()) return
        if (password || type == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_SCROLLED || type == AccessibilityEvent.TYPE_VIEW_FOCUSED ||
            type == AccessibilityEvent.TYPE_WINDOWS_CHANGED || type == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
            type == AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED) {
            generation.incrementAndGet()
            r.output.clear()
            if (password) { handBack(securityHold = true); return }
            if (inspecting.request()) app.appScope.launch(Dispatchers.IO) {
                do {
                    if (route.get() !== r || revoked.get()) return@launch
                    runCatching { proof() }.onFailure { handBack() }
                    if (!inspecting.next()) return@launch
                    delay(80)
                } while (true)
            }
        }
    }

    private fun destroy(helper: IMikaShell, id: Int, output: SecondaryOutput, target: PlanApp,
                        move: Boolean, task: Int?): SecondaryPolicy.Handoff {
        output.stop()
        var handoffResult = SecondaryPolicy.Handoff.NOT_BOUND
        try {
            if (move) {
                handoffResult = SecondaryPolicy.handoff(id, task, topForTarget = { display ->
                    if (display != Display.DEFAULT_DISPLAY && !helper.hasDisplay(display)) null
                    else helper.topTaskId(display).takeIf { top ->
                        top == task && helper.displayOfTask(top) == display &&
                            DisplaySwitchPolicy.taskOwnedByTarget(
                                helper.packageOfTask(top), target.pkg, boundTask = true) &&
                            PlanApplications.bind(app, target.pkg, target.label) == target
                    }
                }, move = { helper.moveTask(it, Display.DEFAULT_DISPLAY) })
                if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay", "transfer=$handoffResult")
            }
        } finally {
            runCatching { helper.releaseDisplay(id) }
            output.close()
        }
        return handoffResult
    }

    /**
     * Dynamically moves the currently running target app from the physical main screen (Display 0)
     * into a live VirtualDisplay (`displayId > 0`) without pausing or interrupting the task,
     * freeing Display 0 for the user to use their phone normally.
     */
    suspend fun switchToSecondary(target: PlanApp): Boolean = withContext(Dispatchers.IO) {
        if (!switching.compareAndSet(false, true)) {
            switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = true, reason = "正在切换屏幕，请稍候")
            return@withContext false
        }
        switchStateFlow.value = DisplaySwitchState.Switching(toSecondary = true)
        var failReason = "副屏切换未就绪"
        try {
            val existing = route.get()
            if (existing != null && existing.target.pkg == target.pkg && sameTask(existing)) {
                userPrefersMain = false
                primaryOnResume = false
                switchStateFlow.value = DisplaySwitchState.Succeeded(onSecondary = true, displayId = existing.displayId)
                return@withContext true
            }
            if (!SafetyPreferences.current().allowS1 &&
                (PlanApplications.sensitivePackage(app, target.pkg) || ShellPureVisionScreen.isSensitivePackage(target.pkg))) {
                failReason = "敏感应用不允许切入副屏"
                return@withContext false
            }
            if (existing != null) {
                failReason = "副屏中的应用已变化，请重新确认当前页面"
                return@withContext false
            }
            revoked.set(false)
            val sdk = Build.VERSION.SDK_INT
            val control = app.phone.shellControl
            // A reconnect can publish the binder and status in separate callbacks.
            val channel = app.phone.hub.shell
            if (control.status.value == BuiltinShellStatus.Connecting ||
                control.status.value == BuiltinShellStatus.Running && channel.value == null) {
                withTimeoutOrNull(2_500L) {
                    control.status.first { it != BuiltinShellStatus.Connecting }
                    if (control.status.value == BuiltinShellStatus.Running) channel.first { it != null }
                }
            }
            val helper = channel.value
            if (sdk < SecondaryGuard.MIN_SDK || !IslandPreferences.secondary(app) ||
                helper == null || !authorized(helper)) {
                failReason = when {
                    sdk < SecondaryGuard.MIN_SDK -> "当前 Android 版本不支持虚拟副屏"
                    !IslandPreferences.secondary(app) -> "副屏选项已关闭，请在灵动岛设置里开启"
                    !current() -> "当前任务已暂停或会话已变化，未迁移应用"
                    else -> switchChannelMessage(control.status.value, helper != null)
                }
                return@withContext false
            }
            val supportsActivities = runCatching {
                app.packageManager.hasSystemFeature(PackageManager.FEATURE_ACTIVITIES_ON_SECONDARY_DISPLAYS)
            }.getOrDefault(false)
            val support = SecondaryGuard.checkSupport(
                sdk, helperReady = true,
                supportsActivities = supportsActivities,
                islandEnabled = FeatureFlags.get(app).capsuleMode() != CapsuleMode.Off,
            )
            if (support is SecondarySupportResult.Unsupported) {
                failReason = "当前设备不支持副屏活动（${support.code}）"
                DevTraceLog.i("MikaSideDisplay", "switchToSecondary unsupported=${support.code} pkg=${target.pkg}")
                return@withContext false
            }

            val dm = app.getResources().displayMetrics
            val shortEdge = minOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(720)
            val longEdge = maxOf(dm.widthPixels, dm.heightPixels).coerceAtLeast(1280)
            val island = service != null
            val scale = minOf(1f, 720f / shortEdge, (if (island) 1440f else 1600f) / longEdge)
            val rawWidth = ((dm.widthPixels * scale).toInt() and 1.inv()).coerceIn(360, 1080)
            val rawHeight = ((dm.heightPixels * scale).toInt() and 1.inv()).coerceIn(640, 1920)
            val (vdWidth, vdHeight) = SecondaryPolicy.islandOutputSize(rawWidth, rawHeight, landscapeTarget(target))
            val vdDpi = (dm.densityDpi * scale).toInt().coerceIn(160, 480)
            val sink = runCatching {
                SecondaryOutput(vdWidth, vdHeight, vdDpi, { proof() }, captureMode = true) {
                    power?.let { it.isPowerSaveMode || it.currentThermalStatus >= PowerManager.THERMAL_STATUS_MODERATE } != false
                }
            }.getOrNull()
            if (sink == null) {
                failReason = "创建副屏输出缓冲失败"
                return@withContext false
            }

            var id = Display.INVALID_DISPLAY
            var admitted = false
            var reserved = false
            try {
                id = runCatching {
                    if (island) helper.createIslandDisplay(sink.surface, sink.width, sink.height, sink.dpi)
                    else helper.createDisplay(sink.surface, sink.width, sink.height, sink.dpi)
                }.getOrDefault(Display.INVALID_DISPLAY)
                if (id <= Display.DEFAULT_DISPLAY || !authorized(helper) ||
                    manager?.getDisplay(id)?.isValid != true || !helper.hasDisplay(id)) {
                    failReason = "创建虚拟副屏失败"
                    return@withContext false
                }
                withContext(Dispatchers.Main.immediate) {
                    reserved = ControlBorder.reserveSecondary(id)
                }
                if (!reserved || !authorized(helper)) {
                    failReason = "副屏窗口权限未就绪"
                    return@withContext false
                }

                if (preserveSession(target)) matchMainDisplay(helper, id, sink, target)
                val remembered = lastHandoffTask.takeIf {
                    lastHandoffPkg == target.pkg && it > 0 &&
                        DisplaySwitchPolicy.taskOwnedByTarget(
                            runCatching { helper.packageOfTask(it) }.getOrNull(),
                            target.pkg,
                            boundTask = true,
                        ) &&
                        runCatching { helper.displayOfTask(it) }.getOrDefault(-1) >= 0
                } ?: -1
                val topMain = runCatching { helper.topTaskId(Display.DEFAULT_DISPLAY) }.getOrDefault(-1)
                val topPkg = if (topMain > 0) runCatching { helper.packageOfTask(topMain) }.getOrNull() else null
                val userId = android.os.Process.myUid() / 100000
                val found = runCatching { helper.findTaskForPackage(target.pkg, userId, id) }.getOrNull()
                    ?.takeIf { it.size >= 2 && it[0] > 0 }
                val mainTask = DisplaySwitchPolicy.chooseSecondaryTask(
                    rememberedTask = remembered,
                    rememberedPkg = if (remembered > 0) target.pkg else null,
                    topMainTask = topMain,
                    topMainPkg = topPkg,
                    foundTask = found?.get(0) ?: -1,
                    foundDisplay = found?.get(1) ?: -1,
                    expectedPkg = target.pkg,
                    secondaryDisplay = id,
                )
                var moved = mainTask > 0 &&
                    runCatching { helper.moveTask(mainTask, id) }.getOrDefault(false)
                // A leftover same-package task on Display 0 must not stay behind after the
                // original homepage task is handed back to the island.
                repeat(3) {
                    val leftover = runCatching { helper.topTaskId(Display.DEFAULT_DISPLAY) }.getOrDefault(-1)
                    if (leftover <= 0 || leftover == mainTask) return@repeat
                    if (runCatching { helper.packageOfTask(leftover) }.getOrNull() != target.pkg) return@repeat
                    if (runCatching { helper.moveTask(leftover, id) }.getOrDefault(false)) moved = true
                }
                // Keep the display, launch and back operations on the same helper protocol.
                fun launchTarget() = runCatching {
                    if (island) helper.startIslandApp(id, target.pkg, target.component.className)
                    else helper.startApp(id, target.pkg)
                }.getOrDefault(2)
                var relaunched = !moved
                val launched = if (moved) 0 else launchTarget()
                if (!moved && launched != 0) {
                    failReason = "系统拒绝将 ${target.label} 切入副屏（rc=$launched）"
                    DevTraceLog.i("MikaSideDisplay", "switchToSecondary startApp_failed display=$id rc=$launched pkg=${target.pkg}")
                    return@withContext false
                }
                var stableTask = -1
                var consecutive = 0
                for (attempt in 0 until 20) {
                    if (!authorized(helper)) break
                    val claimedTask = when {
                        remembered > 0 -> remembered
                        mainTask > 0 -> mainTask
                        else -> -1
                    }
                    val rememberedOnIsland = remembered <= 0 ||
                        runCatching { helper.displayOfTask(remembered) }.getOrDefault(-1) < 0 || (
                        runCatching { helper.displayOfTask(remembered) }.getOrDefault(-1) == id &&
                            DisplaySwitchPolicy.taskOwnedByTarget(
                                runCatching { helper.packageOfTask(remembered) }.getOrNull(),
                                target.pkg,
                                boundTask = true,
                            )
                        )
                    val task = runCatching { helper.topTaskId(id) }.getOrDefault(-1)
                    val taskOwned = task > 0 && (
                        (claimedTask > 0 && task == claimedTask &&
                            runCatching { helper.displayOfTask(task) }.getOrDefault(-1) == id &&
                            DisplaySwitchPolicy.taskOwnedByTarget(
                                runCatching { helper.packageOfTask(task) }.getOrNull(),
                                target.pkg,
                                boundTask = true,
                            )) ||
                            runCatching { helper.packageOfTask(task) }.getOrNull() == target.pkg
                        )
                    if (!relaunched && attempt >= 4 && task <= 0 && claimedTask > 0 &&
                        runCatching { helper.displayOfTask(claimedTask) }.getOrNull() == -1) {
                        relaunched = true
                        launchTarget()
                    }
                    consecutive = if (!rememberedOnIsland || !taskOwned) 0 else if (stableTask == task) consecutive + 1 else 1
                    stableTask = task
                    if (consecutive >= 5) {
                        val r = Route(helper, id, sink, target, task)
                        if (!sameTask(r)) break
                        val claimed = owner.compareAndSet(null, this@SecondarySession) || owner.get() === this@SecondarySession
                        if (!claimed) break
                        synchronized(route) {
                            route.set(r)
                            admitted = true
                            ControlBorder.registerDisplayGlow(r.displayId, true)
                            visible.value = true
                            activeDisplayFlow.value = r.displayId
                        }
                        userPrefersMain = false
                        primaryOnResume = false
                        switchStateFlow.value = DisplaySwitchState.Succeeded(onSecondary = true, displayId = id)
                        DevTraceLog.i(
                            "MikaSideDisplay",
                            "switchToSecondary route=SIDE moved=$moved origTask=$mainTask display=$id task=$task pkg=${target.pkg}",
                        )
                        try {
                            helper.asBinder().linkToDeath(death, 0)
                            disconnect = app.appScope.launch(Dispatchers.IO) {
                                app.phone.hub.shell.first { it !== helper }
                                if (route.get()?.helper === r.helper) handBack()
                            }
                            if (!authorized(helper)) handBack()
                        } catch (_: Exception) { handBack() }
                        return@withContext true
                    }
                    delay(180L)
                }
                failReason = "等待目标应用落入副屏超时"
                DevTraceLog.i("MikaSideDisplay", "switchToSecondary land_timeout display=$id pkg=${target.pkg}")
                false
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (t: Throwable) {
                failReason = "副屏切换异常（${t.javaClass.simpleName}）"
                DevTraceLog.i("MikaSideDisplay", "switchToSecondary error=${t.javaClass.simpleName}:${t.message}")
                false
            } finally {
                if (!admitted) {
                    switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = true, reason = failReason)
                    try {
                        if (id > 0) destroy(helper, id, sink, target, move = false, task = null)
                        else sink.close()
                    } finally {
                        if (reserved) ControlBorder.releaseSecondary(id)
                    }
                }
            }
        } finally {
            if (switchStateFlow.value is DisplaySwitchState.Switching) {
                switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = true, reason = failReason)
            }
            if (com.wangzan101.mika.BuildConfig.DEBUG)
                android.util.Log.i("MikaSideDisplay", "task_id=$taskId result=${switchStateFlow.value} display=$displayId")
            switching.set(false)
        }
    }

    /**
     * Dynamically moves the running target app from the VirtualDisplay back onto the physical
     * main screen (`Display.DEFAULT_DISPLAY` — never Mika's MainActivity) and continues running
     * seamlessly without pausing the task. Confirms handoff before returning `true`.
     */
    suspend fun switchToMainDisplay(): Boolean = switchToMainDisplay(automatic = false)

    suspend fun switchToMainDisplay(automatic: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!switching.compareAndSet(false, true)) {
            switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = false, reason = "正在切换屏幕，请稍候")
            return@withContext false
        }
        switchStateFlow.value = DisplaySwitchState.Switching(toSecondary = false)
        try {
            val r = route.get()
            if (r == null) {
                switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = false, reason = "当前未运行在副屏")
                return@withContext false
            }
            if (automatic && (!current() || app.phone.hub.shell.value !== r.helper ||
                    app.cloud.plans.progress.value?.let { it.taskId == taskId && it.running } != true)) {
                switchStateFlow.value = DisplaySwitchState.Failed(false, "任务已变化，未自动切换")
                return@withContext false
            }
            fun residesOnMain() = DisplaySwitchPolicy.taskResidesOnMain(
                task = r.task,
                displayOfTask = runCatching { r.helper.displayOfTask(r.task) }.getOrDefault(-1),
                packageOfTask = runCatching { r.helper.packageOfTask(r.task) }.getOrNull(),
                expectedPkg = r.target.pkg,
                boundTask = true,
            )
            var handoffResult = SecondaryPolicy.Handoff.NOT_BOUND
            try {
                // Confirm against the original task landing on Display 0. The user is
                // usually still inside Mika, so requiring that task to be top-of-stack
                // falsely reports failure and used to tear the VirtualDisplay down.
                handoffResult = SecondaryPolicy.handoff(r.displayId, r.task, topForTarget = { display ->
                    if (display == Display.DEFAULT_DISPLAY) {
                        r.task.takeIf { residesOnMain() }
                    } else if (!r.helper.hasDisplay(display)) {
                        null
                    } else {
                        r.helper.topTaskId(display).takeIf { top ->
                            top == r.task && r.helper.displayOfTask(top) == display &&
                                DisplaySwitchPolicy.taskOwnedByTarget(
                                    r.helper.packageOfTask(top), r.target.pkg, boundTask = true) &&
                                PlanApplications.bind(app, r.target.pkg, r.target.label) == r.target
                        }
                    }
                }, move = { r.helper.moveTask(it, Display.DEFAULT_DISPLAY) })
            } catch (_: Exception) {
                handoffResult = SecondaryPolicy.Handoff.UNCONFIRMED
            }
            var postCheckOnMain = residesOnMain()
            var waits = 0
            while (!postCheckOnMain && waits < 8) {
                delay(120L)
                postCheckOnMain = residesOnMain()
                waits++
            }
            val (confirmed, reason) = DisplaySwitchPolicy.evaluateMainHandoff(handoffResult, postCheckOnMain)
            if (confirmed) {
                lastHandoffTask = r.task
                lastHandoffPkg = r.target.pkg
                userPrefersMain = true
                primaryOnResume = true
                revoked.set(true)
                generation.incrementAndGet()
                ControlBorder.registerDisplayGlow(r.displayId, false)
                disconnect?.cancel()
                disconnect = null
                runCatching { r.helper.asBinder().unlinkToDeath(death, 0) }
                route.compareAndSet(r, null)
                if (owner.compareAndSet(this@SecondarySession, null)) {
                    visible.value = false
                    activeDisplayFlow.value = null
                }
                try {
                    destroy(r.helper, r.displayId, r.output, r.target, move = false, task = r.task)
                } finally {
                    ControlBorder.releaseSecondary(r.displayId, app.cloud.plans.progress.value?.takeIf {
                        it.taskId == taskId && it.running
                    })
                    revoked.set(false)
                }
                // A successful move can be followed by process death during Android's
                // activity relaunch. Verify the foreground after releasing the old display.
                val landed = DisplaySwitchPolicy.awaitMainTarget(
                    active = { current() && app.phone.hub.shell.value === r.helper },
                    top = {
                        val task = runCatching { r.helper.topTaskId(Display.DEFAULT_DISPLAY) }.getOrDefault(-1)
                        task.takeIf { it > 0 && (!automatic || it == r.task) && runCatching { r.helper.packageOfTask(it) }.getOrNull() == r.target.pkg }
                    },
                    launch = {
                        // A transient missing top window during reconfiguration is not a cold start.
                        val tasks = runCatching {
                            r.helper.findTaskForPackage(r.target.pkg, android.os.Process.myUid() / 100000, Display.DEFAULT_DISPLAY)
                        }.getOrNull()
                        if (!automatic && tasks?.isEmpty() == true && current() && app.phone.hub.shell.value === r.helper)
                            runCatching { r.helper.startAppOnMain(r.target.pkg, false) }
                    },
                    sleep = { delay(180L) },
                )
                if (landed == null) {
                    lastHandoffTask = -1
                    switchStateFlow.value = DisplaySwitchState.Failed(false, "主屏应用未稳定，已保留进度，请重新打开目标应用后继续。")
                    return@withContext false
                }
                lastHandoffTask = landed
                switchStateFlow.value = DisplaySwitchState.Succeeded(onSecondary = false, displayId = Display.DEFAULT_DISPLAY)
                DevTraceLog.i("MikaSideDisplay", "switchToMainDisplay route=MAIN confirmed=true handoff=$handoffResult postCheck=$postCheckOnMain task=${r.task} pkg=${r.target.pkg}")
                true
            } else {
                switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = false, reason = reason)
                DevTraceLog.i("MikaSideDisplay", "switchToMainDisplay route=MAIN confirmed=false handoff=$handoffResult task=${r.task} pkg=${r.target.pkg}")
                false
            }
        } finally {
            switching.set(false)
        }
    }

    fun finish(handoff: Boolean) {
        revoke()
        val r = route.getAndSet(null) ?: return
        disconnect?.cancel()
        disconnect = null
        runCatching { r.helper.asBinder().unlinkToDeath(death, 0) }
        if (owner.compareAndSet(this, null)) {
            visible.value = false
            activeDisplayFlow.value = null
        }
        try {
            destroy(r.helper, r.displayId, r.output, r.target, handoff, r.task)
        } finally {
            ControlBorder.releaseSecondary(r.displayId, app.cloud.plans.progress.value?.takeIf {
                it.taskId == taskId && it.running
            })
        }
        if (DevPrivacyFence.enabled) android.util.Log.i("MikaSideDisplay", "route_closed handoff_requested=$handoff")
    }

    internal sealed interface DisplaySwitchState {
        data object Idle : DisplaySwitchState
        data class Switching(val toSecondary: Boolean) : DisplaySwitchState
        data class Succeeded(val onSecondary: Boolean, val displayId: Int) : DisplaySwitchState
        data class Failed(val toSecondary: Boolean, val reason: String) : DisplaySwitchState
    }

    companion object {
        private val owner = AtomicReference<SecondarySession?>()
        private val visible = MutableStateFlow(false)
        private val activeDisplayFlow = MutableStateFlow<Int?>(null)
        private val switchStateFlow = MutableStateFlow<DisplaySwitchState>(DisplaySwitchState.Idle)
        val active = visible.asStateFlow()
        val activeDisplayId = activeDisplayFlow.asStateFlow()
        val switchState = switchStateFlow.asStateFlow()
        fun mapPreviewPoint(viewX: Float, viewY: Float, viewW: Int, viewH: Int, displayW: Int, displayH: Int): Pair<Int, Int>? {
            if (viewW <= 0 || viewH <= 0 || displayW <= 0 || displayH <= 0) return null
            val x = ((viewX / viewW) * displayW).toInt().coerceIn(0, displayW - 1)
            val y = ((viewY / viewH) * displayH).toInt().coerceIn(0, displayH - 1)
            return x to y
        }
        fun tapPreview(x: Int, y: Int) = owner.get()?.previewTap(x, y) == true
        fun previewBounds() = owner.get()?.currentBounds()
        internal fun switchChannelMessage(status: BuiltinShellStatus, connected: Boolean): String = when (status) {
            BuiltinShellStatus.NotPaired -> "本安装包的手机助手尚未连接，请在手机操作设置中配对或通过 USB 启动"
            BuiltinShellStatus.WirelessDebuggingOff -> "无线调试已关闭，手机助手未连接"
            BuiltinShellStatus.Connecting -> "手机助手仍在连接，连接完成后可重试"
            BuiltinShellStatus.Paused -> "手机助手已暂停，请先恢复手机助手"
            is BuiltinShellStatus.Failed -> "手机助手连接失败（${status.reason.name}），可在手机操作设置中重连"
            BuiltinShellStatus.Running -> if (!connected) "手机助手连接已断开" else "助手已连接，当前任务或显示环境不支持切屏"
        }

        internal fun reportPendingSwitch(toSecondary: Boolean) {
            switchStateFlow.value = DisplaySwitchState.Switching(toSecondary = toSecondary)
        }
        internal fun reportSwitchFailed(toSecondary: Boolean, reason: String) {
            switchStateFlow.value = DisplaySwitchState.Failed(toSecondary = toSecondary, reason = reason)
        }
        internal fun clearSwitchState() {
            switchStateFlow.value = DisplaySwitchState.Idle
        }
        internal const val LOGIN_PREVIEW_HOLD =
            "登录请先在副屏预览上完成。若画面全黑或无法输入，点「切到主屏」，完成后再交还副屏。"
        internal fun toggleDisplayLabel(onSecondary: Boolean): String = if (onSecondary) "切到主屏" else "切到副屏"
        fun requestPrimary() { owner.get()?.handBack() }
        fun changed(id: Int, type: Int, password: Boolean) { owner.get()?.event(id, type, password) }

        fun bindPreview(surface: Surface) {
            val session = owner.get() ?: return
            val r = session.route.get() ?: return
            r.output.attach(surface) { dest ->
                session.route.get() === r && session.sameTask(r) &&
                    r.helper.resizeDisplay(r.displayId, dest, r.output.width, r.output.height, r.output.dpi)
            }
        }

        fun unbindPreview(surface: Surface) { owner.get()?.route?.get()?.output?.detach(surface) }
    }
}

/** Pure policy helpers for confirmed main/secondary display transitions (unit-testable). */
internal object DisplaySwitchPolicy {
    fun retryFrame(status: Int, code: String, issued: Boolean, hasProof: Boolean, stage: String) =
        status == 400 && code == "APP_FRAME_CHANGED" && !issued && !hasProof && stage == "PLAN"

    // Do not count a transient foreground window or a replaced task as settled.
    suspend fun awaitMainTarget(
        active: () -> Boolean, top: () -> Int?, launch: () -> Unit, sleep: suspend () -> Unit,
    ): Int? {
        var previous: Int? = null
        var stable = 0
        var launched = false
        repeat(24) { attempt ->
            if (!active()) return null
            val task = top()?.takeIf { it > 0 }
            stable = if (task == null) 0 else if (task == previous) stable + 1 else 1
            if (stable >= 5) return task
            if (task == null && !launched && attempt >= 4 && active()) {
                launched = true
                launch()
            }
            previous = task
            sleep()
        }
        return null
    }

    fun evaluateMainHandoff(
        handoff: SecondaryPolicy.Handoff,
        postCheckOnMain: Boolean,
    ): Pair<Boolean, String> = when {
        handoff == SecondaryPolicy.Handoff.CONFIRMED || postCheckOnMain -> true to ""
        handoff == SecondaryPolicy.Handoff.NOT_BOUND -> false to "副屏任务已不在绑定状态，未能迁回主屏"
        else -> false to "系统未确认应用已回到主屏，请手动打开目标应用或重试"
    }

    fun taskOwnedByTarget(
        packageOfTask: String?,
        expectedPkg: String,
        boundTask: Boolean,
    ): Boolean = !packageOfTask.isNullOrBlank() &&
        (packageOfTask == expectedPkg || boundTask)

    fun taskResidesOnMain(
        task: Int,
        displayOfTask: Int,
        packageOfTask: String?,
        expectedPkg: String,
        boundTask: Boolean = false,
    ): Boolean = task > 0 && displayOfTask == Display.DEFAULT_DISPLAY &&
        taskOwnedByTarget(packageOfTask, expectedPkg, boundTask)

    fun evaluateSecondaryPrecheck(
        shellReady: Boolean,
        sensitiveBlocked: Boolean,
        supported: Boolean,
        alreadySwitching: Boolean,
    ): String? = when {
        alreadySwitching -> "正在切换屏幕，请稍候"
        sensitiveBlocked -> "敏感应用不允许切入副屏"
        !shellReady -> "内置 Shell 通道未就绪"
        !supported -> "当前设备不支持副屏活动"
        else -> null
    }

    /** Prefer the task that was just handed to Display 0, not another leftover task of the same package. */
    fun chooseSecondaryTask(
        rememberedTask: Int,
        rememberedPkg: String?,
        topMainTask: Int,
        topMainPkg: String?,
        foundTask: Int,
        foundDisplay: Int,
        expectedPkg: String,
        secondaryDisplay: Int,
    ): Int {
        if (rememberedTask > 0 && rememberedPkg == expectedPkg) return rememberedTask
        if (topMainTask > 0 && topMainPkg == expectedPkg) return topMainTask
        if (foundTask > 0 && (foundDisplay == Display.DEFAULT_DISPLAY || foundDisplay == secondaryDisplay))
            return foundTask
        return -1
    }
}

/** v4.4 C07-1: honest secondary-display support probe + hard cross-screen isolation.
 * Unsupported devices are reported truthfully (never faked) with a main-screen fallback. */
internal sealed interface SecondarySupportResult {
    data object Supported : SecondarySupportResult
    data class Unsupported(val code: String, val fallbackHint: String) : SecondarySupportResult {
        val status get() = "UNSUPPORTED_SECONDARY_DISPLAY"

        // Only the existing resumable receipt goes over the wire. The local
        // cause and hint are not task content, nor a new authorization grant.
        fun hold() = PlanHalt("NATIVE_HOLD", fallbackHint, "HELD")
    }
}

internal object SecondaryGuard {
    const val MIN_SDK = 34
    private fun unsupported(code: String, hint: String) =
        SecondarySupportResult.Unsupported(code, "${hint}点继续可改用主屏。")
    val noDisplay = unsupported("DISPLAY_UNAVAILABLE", "无法建立独立副屏，已暂停。")
    val declined = unsupported("LAUNCH_DECLINED", "当前应用无法在副屏启动。")
    val noFocus = unsupported("FOCUS_UNCONFIRMED", "无法确认主副屏独立聚焦，已暂停。")
    fun uncertainLaunch() = PlanHalt("SECONDARY_HANDOFF", "副屏启动结果无法核实，未重复启动。请在主屏核对。", "HELD")

    /** Never translate SECONDARY_HANDOFF globally: a spent action, an empty or
     * protected page, a lost route or an unverified launch must remain blocked. */
    fun nextAppHold(source: PlanFrame, proposal: PlanProposal, observed: SecondaryPolicy.Proof?): PlanHalt {
        if (proposal.type != "open_app" || proposal.inBurst || proposal.packageName == source.pkg ||
            source.region != null || source.nativeSource != null || source.foreground != null ||
            source.obscured || source.items.isEmpty() || source.items.any { it.editable || it.protectedParent } ||
            !(source.visualEligible || source.visualGate == VisualGate.CHECKABLE) ||
            observed?.admissible() != true || observed.window != source.window ||
            !verifyActionDisplay(observed.display, source.boundDisplay))
            return PlanHalt("SECONDARY_HANDOFF", "无法核实副屏状态，已暂停。请在主屏核对。", "HELD")
        return PlanHalt("NATIVE_HOLD", "尚未打开下一应用。点继续后会重新查看主屏，再决定下一步。", "HELD")
    }

    /** Supported means it is safe to attempt creation, not that the ROM has
     * already provided an independent display, target task or dual focus. */
    fun checkSupport(sdkInt: Int, helperReady: Boolean, supportsActivities: Boolean? = true,
                     islandEnabled: Boolean = true): SecondarySupportResult = when {
        sdkInt < MIN_SDK -> unsupported("SDK_TOO_OLD", "独立副屏需要 Android 14 或更高版本。")
        supportsActivities == null -> unsupported("ROM_UNCONFIRMED", "无法核实系统的副屏支持情况。")
        !supportsActivities -> unsupported("ROM_UNSUPPORTED", "当前系统不支持在副屏启动应用。")
        !islandEnabled -> unsupported("ISLAND_DISABLED", "灵动岛已关闭，无法使用副屏。")
        !helperReady -> unsupported("SHELL_HELPER_UNAVAILABLE", "未检测到可用且已授权的副屏通道。")
        else -> SecondarySupportResult.Supported
    }

    fun verifyActionDisplay(boundDisplayId: Int, actionDisplayId: Int): Boolean =
        boundDisplayId > 0 && boundDisplayId == actionDisplayId
}

internal fun systemLinkAllowed(sourceSystem: Boolean, childSystem: Boolean, sourceSigner: String,
    childSigner: String, until: Long, now: Long): Boolean =
    sourceSystem && childSystem && sourceSigner.isNotBlank() && sourceSigner == childSigner && now < until

// SurfaceFlinger uses unsigned decimal IDs, distinct from Android logical display IDs.
internal fun secondarySurfaceId(listing: String, name: String): String? {
    if (!Regex("""mika-(?:island|agent)-[0-9]+""").matches(name)) return null
    val pattern = Regex("""Display ([0-9]+) \(Virtual display\): displayName="($name)"(?:\s.*)?""")
    return listing.lineSequence().mapNotNull { pattern.matchEntire(it.trim())?.groupValues?.get(1) }
        .singleOrNull()?.takeIf { it.toULongOrNull()?.let { id -> id > 0uL } == true }
}
