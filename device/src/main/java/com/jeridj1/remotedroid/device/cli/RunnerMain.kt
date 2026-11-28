package com.jeridj1.remotedroid.device.cli

import com.jeridj1.remotedroid.core.AuthorizedControllerStore
import com.jeridj1.remotedroid.core.CommandAuthenticator
import com.jeridj1.remotedroid.core.CommandEnvelope
import com.jeridj1.remotedroid.core.CommandResponse
import com.jeridj1.remotedroid.core.CommandRunner
import com.jeridj1.remotedroid.core.KeyValueStore
import java.io.File

/**
 * Entry point for one command, started as root by `run-command.sh` through `app_process`.
 *
 * One process per command: it starts, verifies and answers, then exits. There is no loop, no
 * listener and no supervisor, so nothing here can become an always-on service or an
 * auto-restart. The answer is printed as a [CommandResponse] block on stdout, which the
 * controller parses.
 */
private const val ROOT_DIR = "/data/adb/remotedroid"

fun main() {
    val output = try {
        handle(File(ROOT_DIR))
    } catch (error: Throwable) {
        "RD-HOST-ERROR ${error.javaClass.simpleName}: ${error.message}"
    }
    println(output)
    System.out.flush()
}

private fun handle(directory: File): String {
    val raw = try {
        File(directory, CMD_FILE).readText()
    } catch (_: Exception) {
        ""
    }
    val envelope = try {
        CommandEnvelope.decode(raw)
    } catch (_: Exception) {
        null
    }

    val state = File(directory, STATE_FILE).takeIf { it.isFile }?.readText()?.trim() ?: "dormant"
    if (state != "active") {
        return CommandResponse(
            requestId = envelope?.requestId ?: "-",
            operation = envelope?.operation ?: "-",
            status = CommandResponse.Status.DENIED,
            body = "No session is active (state: $state). Send the wake SMS first."
        ).encode()
    }

    val record = File(directory, CONTROLLER_FILE)
    if (!record.isFile) {
        return CommandResponse(
            requestId = envelope?.requestId ?: "-",
            operation = envelope?.operation ?: "-",
            status = CommandResponse.Status.DENIED,
            body = "No controller is paired with this device."
        ).encode()
    }

    val authenticator = CommandAuthenticator(
        AuthorizedControllerStore(SingleRecordStore(record)),
        FileReplayGuard(File(directory, REPLAY_FILE))
    )
    // Frames travel as base64 in the response body, so the default 60 000-character cap is
    // raised here; the frame itself is capped on the device side.
    return CommandRunner(authenticator, RootExecutor(directory), maxBodyLength = 1_000_000)
        .handle(raw)
        .encode()
}

/**
 * The runner only ever needs the active controller record, which pairing mirrors into the
 * root directory so the verifier does not have to read anything inside the app sandbox.
 */
private class SingleRecordStore(private val file: File) : KeyValueStore {
    override fun read(key: String): String? =
        if (key == AuthorizedControllerStore.ACTIVE_RECORD_KEY && file.isFile) {
            file.readText().trim()
        } else {
            null
        }

    override fun write(key: String, value: String?) {
        if (value == null) file.delete() else file.writeText(value)
    }
}

/**
 * Request IDs are persisted because each command is a fresh process; an in-memory guard would
 * forget everything between commands. If the file cannot be written the guard refuses the
 * command rather than accepting it unrecorded.
 */
private class FileReplayGuard(private val file: File, private val capacity: Int = 512) :
    com.jeridj1.remotedroid.core.RequestReplayGuard {

    override fun accept(requestId: String): Boolean {
        val existing = try {
            if (file.isFile) file.readLines().filter { it.isNotBlank() } else emptyList()
        } catch (_: Exception) {
            emptyList()
        }
        if (requestId in existing) return false

        return try {
            file.parentFile?.mkdirs()
            file.writeText((existing + requestId).takeLast(capacity).joinToString("\n"))
            file.setReadable(false, false)
            file.setReadable(true, true)
            true
        } catch (_: Exception) {
            false
        }
    }
}

private const val CMD_FILE = "cmd.in"
private const val STATE_FILE = "session.state"
private const val CONTROLLER_FILE = "controller.active"
private const val REPLAY_FILE = "replay.log"
