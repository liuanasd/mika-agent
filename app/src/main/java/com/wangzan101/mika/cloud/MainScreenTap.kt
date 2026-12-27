package com.wangzan101.mika.cloud

import android.view.Display
import com.wangzan101.mika.cap.phone.a11y.TouchRoutePolicy
import com.wangzan101.mika.shell.IMikaShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal object MainScreenTap {
    fun applies(displayId: Int, duration: Long) =
        displayId == Display.DEFAULT_DISPLAY && duration == TouchRoutePolicy.MIN_GAME_PRESS_MS

    fun command(x: Int, y: Int, duration: Long) =
        "input touchscreen -d 0 swipe $x $y $x $y $duration"

    suspend fun send(shell: IMikaShell, x: Int, y: Int, duration: Long): Boolean = withContext(Dispatchers.IO) {
        // Use the platform's stationary contact stream. A lost result must not trigger a second tap.
        val result = shell.runCommand(command(x, y, duration))
        check(result.getInt("exitCode", -1) == 0 && result.getString("output").isNullOrBlank()) {
            "Main display touch delivery unconfirmed"
        }
        true
    }
}
