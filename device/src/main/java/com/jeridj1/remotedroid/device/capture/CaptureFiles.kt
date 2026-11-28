package com.jeridj1.remotedroid.device.capture

import android.content.Context
import java.io.File

/**
 * Writes the newest frame plus a stamp the root-side runner polls for.
 *
 * The stamp is the handshake: the runner deletes it, asks the service for a frame, and waits
 * for it to reappear. That avoids timing on file mtimes, which only have one-second
 * resolution.
 */
object CaptureFiles {

    fun write(context: Context, kind: String, bytes: ByteArray) {
        val dir = CapturePaths.framesDir(context)
        val target = File(dir, CapturePaths.frameName(kind))
        val temp = File(dir, CapturePaths.frameName(kind) + ".tmp")
        temp.writeBytes(bytes)
        if (!temp.renameTo(target)) {
            target.writeBytes(bytes)
            temp.delete()
        }
        File(dir, CapturePaths.errorName(kind)).delete()
        File(dir, CapturePaths.stampName(kind)).writeText(System.currentTimeMillis().toString())
    }

    /** Records why a frame could not be produced, for the runner to return verbatim. */
    fun fail(context: Context, kind: String, message: String) {
        val dir = CapturePaths.framesDir(context)
        File(dir, CapturePaths.errorName(kind)).writeText(message)
        File(dir, CapturePaths.stampName(kind)).delete()
    }
}
