package com.jeridj1.remotedroid.controller.adb

import android.content.Context
import java.io.File

/**
 * Where the controller keeps its ADB host key.
 *
 * The key is a file in the app's private directory rather than a Keystore entry because ADB
 * requires RSA-2048 with a SHA-1 token signature, which Android Keystore does not allow for
 * signing on every supported release. Losing this key only costs one "allow USB debugging
 * from this computer" prompt on ellis; it cannot authorize commands.
 */
class AdbKeyStore(context: Context) {

    private val file = File(context.applicationContext.filesDir, FILE_NAME)

    @Synchronized
    fun key(): AdbKey {
        if (file.isFile) {
            val stored = try {
                AdbKey.fromPkcs8(file.readBytes())
            } catch (_: Exception) {
                null
            }
            if (stored != null) return stored
        }
        val generated = AdbKey.generate()
        file.writeBytes(generated.pkcs8())
        file.setReadable(false, false)
        file.setWritable(false, false)
        file.setReadable(true, true)
        file.setWritable(true, true)
        return generated
    }

    private companion object {
        const val FILE_NAME = "adb_host_key.pkcs8"
    }
}
