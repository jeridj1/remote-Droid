package com.jeridj1.remotedroid.controller.session

import com.jeridj1.remotedroid.core.CommandEnvelope
import com.jeridj1.remotedroid.core.CommandResponse
import com.jeridj1.remotedroid.core.Crypto

/**
 * Builds the one shell line that hands a signed envelope to ellis.
 *
 * The envelope travels base64-encoded as an argument to the root-side runner script. It is
 * never interpreted by the shell: the script stores it, and the runner decodes, verifies and
 * executes it. `su` is the only privileged step, and Magisk's `shell` policy allows it
 * without a prompt after provisioning.
 */
object RemoteCommand {

    const val RUNNER_SCRIPT = "/data/adb/remotedroid/run-command.sh"

    fun build(envelope: CommandEnvelope): String {
        val encoded = Crypto.base64(envelope.encode().toByteArray(Charsets.UTF_8))
        // base64 is [A-Za-z0-9+/=], so single quotes need no escaping.
        return "su -c 'sh $RUNNER_SCRIPT $encoded'"
    }

    fun parse(output: String): CommandResponse =
        try {
            CommandResponse.decode(output)
        } catch (error: IllegalArgumentException) {
            throw IllegalStateException(
                error.message + ": " + output.trim().takeLast(400).ifBlank { "(no output)" }
            )
        }
}
