package com.jeridj1.remotedroid.controller.session

import com.jeridj1.remotedroid.controller.adb.AdbClient
import com.jeridj1.remotedroid.core.CommandEnvelope
import com.jeridj1.remotedroid.core.CommandResponse

/**
 * Sends one signed envelope to ellis and returns its answer.
 *
 * Runs on a caller-supplied background thread; nothing here retries. A failed send is a
 * failed command, and the tile that asked for it says so.
 */
class RemoteSession(
    private val client: AdbClient,
    private val port: Int = 5555
) {
    fun execute(host: String, envelope: CommandEnvelope): Result<CommandResponse> = try {
        val output = client.shell(host, port, RemoteCommand.build(envelope))
        Result.success(RemoteCommand.parse(output))
    } catch (error: Exception) {
        Result.failure(error)
    }
}
