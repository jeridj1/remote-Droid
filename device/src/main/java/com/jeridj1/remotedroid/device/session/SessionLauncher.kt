package com.jeridj1.remotedroid.device.session

import android.content.Context
import com.jeridj1.remotedroid.device.root.DeviceSetup
import com.jeridj1.remotedroid.device.root.RootShell
import com.jeridj1.remotedroid.device.root.ShellResult
import com.jeridj1.remotedroid.device.wake.WakeState

/**
 * Starts and stops an owner session by running the root scripts once.
 *
 * There is no service, no watchdog and no restart path here: a session runs only because a
 * wake SMS asked for it, and stopping is always explicit. If the scripts fail they log and
 * exit; the next attempt needs another wake SMS.
 */
object SessionLauncher {

    /**
     * Hands the wake script to its own session rather than waiting for it.
     *
     * This is called from the SMS broadcast, where Android gives the app a few seconds before
     * it shows "isn't responding", and the script takes much longer than that by design. The
     * app therefore records the accepted counter, starts the script detached, and reads the
     * outcome later from `session.log` and `session.state` on the status screen.
     */
    fun wake(context: Context, counter: Long): ShellResult {
        val state = WakeState(context)
        state.recordAccepted(counter)
        return RootShell.launchDetached(
            "sh ${DeviceSetup.ROOT_DIR}/wake.sh $counter",
            logFile = DeviceSetup.LOG_FILE
        )
    }

    fun close(): ShellResult =
        RootShell.run("sh ${DeviceSetup.ROOT_DIR}/session-stop.sh", timeoutMs = 20_000)

    fun state(): String = DeviceSetup.sessionState()
}
