package com.jeridj1.remotedroid.device.capture

import android.content.Context
import java.io.File

/**
 * Names and locations shared by the capture services, the device app and the root-side
 * runner.
 *
 * Frames are written to the app's *external* files directory because two different security
 * domains need them: the capture service runs as the app uid, and the command runner runs as
 * root outside the sandbox. `/data/adb/remotedroid` is root-only and `/data/data/...` is not
 * reliably readable even for root on this firmware; this path is readable by both.
 */
object CapturePaths {

    const val ACTION_START = "com.jeridj1.remotedroid.device.action.START"
    const val ACTION_FRAME = "com.jeridj1.remotedroid.device.action.FRAME"
    const val ACTION_STOP = "com.jeridj1.remotedroid.device.action.STOP"

    const val SCREEN = "screen"
    const val CAMERA = "camera"

    const val EXTRA_RESULT_CODE = "result_code"
    const val EXTRA_RESULT_DATA = "result_data"

    /** Absolute path, hardcoded because the runner is not the app and cannot ask. */
    const val FRAMES_DIR =
        "/storage/emulated/0/Android/data/com.jeridj1.remotedroid.device/files/frames"

    private const val PREFIX = "latest-"

    fun frameName(kind: String) = "$PREFIX$kind.jpg"
    fun stampName(kind: String) = "$PREFIX$kind.stamp"
    fun errorName(kind: String) = "$PREFIX$kind.error"

    fun framesDir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "frames").apply { mkdirs() }
}
