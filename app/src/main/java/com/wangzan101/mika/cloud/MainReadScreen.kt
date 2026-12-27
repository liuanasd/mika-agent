package com.wangzan101.mika.cloud

/** Intercept only read failures, before a HELD receipt can close the cloud checkpoint. */
internal sealed class MainReadScreen(
    private val driver: PlanScreenDriver,
    private val engine: V2PlanEngine,
) : PlanScreenDriver by driver {
    // Keep the underlying capture mode visible to evidence, OCR and recall.
    class Shell(driver: ShellPureVisionScreen, engine: V2PlanEngine) : MainReadScreen(driver, engine)
    class Native(driver: V2PlanScreen, engine: V2PlanEngine) : MainReadScreen(driver, engine)

    companion object {
        // A settled page can stop producing ImageReader frames indefinitely.
        fun canUseBuffer(frame: SecondaryCaptureResult?): Boolean =
            frame != null && frame.fresh && frame.jpeg.size >= 12_000

        fun readStage(stage: String) = when (stage) {
            "INITIAL_OBSERVATION", "OBSERVE", "POST_EVIDENCE", "REFRESH_UNISSUED" -> true
            else -> false
        }

        fun readFailure(halt: PlanHalt, source: Int, current: Int, switching: Boolean): PlanHalt {
            if (halt.reason != "SECONDARY_HANDOFF" || source <= 0 || (source == current && !switching)) return halt
            return PlanHalt("DISPLAY_SWITCHED", "显示屏已切换，正在重新识别页面。")
        }

        suspend fun retryOnMain(halt: PlanHalt, move: suspend () -> Boolean): Nothing {
            val mismatch = halt.reason == "NO_SAFE_SURFACE" &&
                halt.userMessage == "显示屏与截图尺寸不一致，请接管后继续。"
            if ((!mismatch && halt.reason != "SECONDARY_HANDOFF") || !move()) throw halt
            // Force the engine to discard visual history and all coordinates from the old display.
            throw PlanHalt("DISPLAY_SWITCHED", "已自动切到主屏，正在重新识别页面。")
        }
    }

    private suspend fun recover(halt: PlanHalt, source: Int): Nothing {
        // A route can change while the old display is waiting for a frame.
        val switching = SecondarySession.switchState.value is SecondarySession.DisplaySwitchState.Switching
        val current = engine.secondary.displayId
        val failure = readFailure(halt, source, current, switching)
        if (failure !== halt) {
            android.util.Log.i("MikaSideDisplay", "old_read=$source display=$current switching=$switching reason=DISPLAY_SWITCHED")
            throw failure
        }
        if (source != current) throw halt
        return retryOnMain(halt) {
            // wait/observe can already own displaySwitch. Never re-enter toggleDisplay.
            if (!engine.canMoveForRead() || !engine.secondary.switchToMainDisplay(automatic = true)) false
            else {
                engine.movedForRead()
                true
            }
        }
    }

    override suspend fun stable(
        launched: String?, repeatFrame: Boolean, detour: ProtectedBack.Probe?, ready: (PlanFrame) -> Boolean,
    ): PlanFrame {
        val source = engine.secondary.displayId
        return try {
            driver.stable(launched, repeatFrame, detour, ready)
        } catch (halt: PlanHalt) {
            if (launched != null || detour != null) throw halt
            recover(halt, source)
        }
    }

    override suspend fun observe(
        frame: PlanFrame, force: Boolean, wantImage: Boolean, rebind: Boolean,
        refreshAllowed: (() -> Boolean)?, settleAfterAction: Boolean,
    ): V33Observation = try {
        driver.observe(frame, force, wantImage, rebind, refreshAllowed, settleAfterAction)
    } catch (halt: PlanHalt) {
        if (rebind || settleAfterAction || frame.boundDisplay <= 0) throw halt
        recover(halt, frame.boundDisplay)
    }
}
