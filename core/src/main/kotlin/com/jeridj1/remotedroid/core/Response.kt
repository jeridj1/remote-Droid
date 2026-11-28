package com.jeridj1.remotedroid.core

/**
 * Result of running one allowlisted operation on the device.
 *
 * [unsupported] exists so the device can say "I understood you, but this capability is not
 * built yet" instead of pretending the work happened. The controller shows that answer
 * verbatim rather than inventing a success.
 */
data class ExecutionResult(
    val ok: Boolean,
    val body: String,
    val unsupported: Boolean = false
) {
    companion object {
        fun ok(body: String): ExecutionResult = ExecutionResult(true, body)
        fun failed(body: String): ExecutionResult = ExecutionResult(false, body)
        fun unsupported(reason: String): ExecutionResult =
            ExecutionResult(ok = false, body = reason, unsupported = true)
    }
}

/** The privileged half of the device: everything that touches the phone lives behind this. */
interface PrivilegedExecutor {
    fun execute(operation: String, arguments: Map<String, String>): ExecutionResult
}

/**
 * The device's answer to one command. It travels back over the same authenticated channel as
 * the request and is deliberately plain text: nothing here is trusted by the controller
 * beyond being displayed, and nothing is parsed back into an action.
 */
data class CommandResponse(
    val requestId: String,
    val operation: String,
    val status: Status,
    val body: String
) {
    enum class Status { OK, DENIED, ERROR, UNSUPPORTED }

    fun encode(): String = buildString {
        append(WIRE_PREFIX).append('\n')
        append(requestId.ifBlank { "-" }).append('\n')
        append(operation.ifBlank { "-" }).append('\n')
        append(status.name).append('\n')
        append(body.replace(END_MARKER, "--RD-END-")).append('\n')
        append(END_MARKER).append('\n')
    }

    companion object {
        const val WIRE_PREFIX = "RD-RESP-1"
        const val END_MARKER = "--RD-END--"

        fun decode(raw: String): CommandResponse {
            val text = raw.replace("\r\n", "\n").trim()
            val start = text.indexOf(WIRE_PREFIX)
            require(start >= 0) { "No Remote Droid response in that output" }
            val lines = text.substring(start).split('\n')
            require(lines.size >= 4) { "Truncated response" }
            val bodyLines = lines.drop(4).takeWhile { it.trim() != END_MARKER }
            val status = try {
                Status.valueOf(lines[3].trim().uppercase())
            } catch (_: IllegalArgumentException) {
                Status.ERROR
            }
            return CommandResponse(
                requestId = lines[1].trim(),
                operation = lines[2].trim(),
                status = status,
                body = bodyLines.joinToString("\n").trim()
            )
        }
    }
}

/**
 * Device-side command pipeline: decode, authorize, check arguments, run.
 *
 * Every step fails closed and every rejection is answered rather than dropped, so the
 * controller can tell "refused" apart from "no answer at all".
 */
class CommandRunner(
    private val authenticator: CommandAuthenticator,
    private val executor: PrivilegedExecutor,
    private val clock: () -> Long = { System.currentTimeMillis() / 1000 },
    private val maxBodyLength: Int = 60_000
) {

    fun handle(raw: String): CommandResponse {
        val envelope = try {
            CommandEnvelope.decode(raw)
        } catch (error: Exception) {
            return CommandResponse(
                requestId = "-",
                operation = "-",
                status = CommandResponse.Status.DENIED,
                body = "Malformed command: ${error.message ?: "unreadable"}"
            )
        }

        when (val authorization = authenticator.authorize(envelope, clock())) {
            is AuthorizationResult.Rejected -> return CommandResponse(
                requestId = envelope.requestId,
                operation = envelope.operation,
                status = CommandResponse.Status.DENIED,
                body = "${authorization.code}: ${authorization.detail}"
            )
            AuthorizationResult.Authorized -> Unit
        }

        OperationArguments.validate(envelope.operation, envelope.arguments)?.let { reason ->
            return CommandResponse(
                requestId = envelope.requestId,
                operation = envelope.operation,
                status = CommandResponse.Status.DENIED,
                body = reason
            )
        }

        val result = try {
            executor.execute(envelope.operation, envelope.arguments)
        } catch (error: Exception) {
            return CommandResponse(
                requestId = envelope.requestId,
                operation = envelope.operation,
                status = CommandResponse.Status.ERROR,
                body = "Execution failed: ${error.message ?: error.javaClass.simpleName}"
            )
        }

        val status = when {
            result.unsupported -> CommandResponse.Status.UNSUPPORTED
            result.ok -> CommandResponse.Status.OK
            else -> CommandResponse.Status.ERROR
        }
        return CommandResponse(
            requestId = envelope.requestId,
            operation = envelope.operation,
            status = status,
            body = result.body.take(maxBodyLength)
        )
    }
}
