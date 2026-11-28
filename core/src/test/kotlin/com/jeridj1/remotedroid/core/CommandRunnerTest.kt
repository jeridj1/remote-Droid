package com.jeridj1.remotedroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CommandRunnerTest {

    private val now = 1_800_000_000L
    private val session = "0123456789abcdef0123456789abcdef"
    private val controller = Crypto.generateKeyPair()
    private val fingerprint = Crypto.fingerprint(controller.publicSpki)
    private val store = AuthorizedControllerStore(InMemoryKeyValueStore()).apply {
        authorize(Crypto.base64(controller.publicSpki), "S23 Ultra", now)
    }

    private class RecordingExecutor(
        private val result: ExecutionResult = ExecutionResult.ok("done")
    ) : PrivilegedExecutor {
        val calls = mutableListOf<Pair<String, Map<String, String>>>()
        override fun execute(operation: String, arguments: Map<String, String>): ExecutionResult {
            calls += operation to arguments
            return result
        }
    }

    private fun runner(executor: PrivilegedExecutor) =
        CommandRunner(CommandAuthenticator(store), executor, clock = { now })

    private fun request(
        operation: String = AllowedOperations.DEVICE_STATUS,
        arguments: Map<String, String> = emptyMap(),
        signer: String = fingerprint,
        key: ByteArray = controller.privatePkcs8
    ) = CommandEnvelope(
        sessionId = session,
        signerFingerprint = signer,
        issuedAtEpochSeconds = now,
        expiresAtEpochSeconds = now + 60,
        operation = operation,
        arguments = arguments
    ).signWith(key)

    @Test
    fun authorizedCommandRunsAndIsEchoedBack() {
        val executor = RecordingExecutor(ExecutionResult.ok("model: ellis"))
        val response = runner(executor).handle(request().encode())

        assertEquals(CommandResponse.Status.OK, response.status)
        assertEquals("model: ellis", response.body)
        assertEquals(1, executor.calls.size)
        assertEquals(AllowedOperations.DEVICE_STATUS, executor.calls.first().first)
    }

    @Test
    fun unsignedCommandIsRefusedAndNothingRuns() {
        val executor = RecordingExecutor()
        val response = runner(executor).handle(request().copy(signatureBase64 = "").encode())

        assertEquals(CommandResponse.Status.DENIED, response.status)
        // No signature block at all: refused at parse time, before authorization.
        assertTrue(response.body.startsWith("Malformed command"))
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun otherControllersAreRefused() {
        val attacker = Crypto.generateKeyPair()
        val executor = RecordingExecutor()
        val response = runner(executor).handle(
            request(signer = Crypto.fingerprint(attacker.publicSpki), key = attacker.privatePkcs8).encode()
        )

        assertEquals(CommandResponse.Status.DENIED, response.status)
        assertTrue(response.body.startsWith("UNAUTHORIZED_SIGNER"))
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun secondCopyOfTheSameRequestIsRefused() {
        val executor = RecordingExecutor()
        val runner = runner(executor)
        val wire = request().encode()

        assertEquals(CommandResponse.Status.OK, runner.handle(wire).status)
        val second = runner.handle(wire)
        assertEquals(CommandResponse.Status.DENIED, second.status)
        assertTrue(second.body.startsWith("REPLAYED"))
        assertEquals(1, executor.calls.size)
    }

    @Test
    fun missingArgumentsAreRefusedBeforeAnythingRuns() {
        val executor = RecordingExecutor()
        val response = runner(executor).handle(
            request(operation = AllowedOperations.APPS_STOP).encode()
        )

        assertEquals(CommandResponse.Status.DENIED, response.status)
        assertEquals("Missing argument 'package'", response.body)
        assertTrue(executor.calls.isEmpty())
    }

    @Test
    fun unparseableInputGetsARefusalRatherThanSilence() {
        val response = runner(RecordingExecutor()).handle("not a command at all")
        assertEquals(CommandResponse.Status.DENIED, response.status)
        assertTrue(response.body.startsWith("Malformed command"))
    }

    @Test
    fun unimplementedCapabilityIsReportedAsUnsupported() {
        val executor = RecordingExecutor(ExecutionResult.unsupported("screen capture is not built yet"))
        val response = runner(executor).handle(request(operation = AllowedOperations.SCREEN_START).encode())

        assertEquals(CommandResponse.Status.UNSUPPORTED, response.status)
        assertEquals("screen capture is not built yet", response.body)
    }

    @Test
    fun executorFailureBecomesAnErrorResponseNotAThrow() {
        val failing = object : PrivilegedExecutor {
            override fun execute(operation: String, arguments: Map<String, String>) =
                throw IllegalStateException("su vanished")
        }
        val response = runner(failing).handle(request().encode())

        assertEquals(CommandResponse.Status.ERROR, response.status)
        assertTrue(response.body.contains("su vanished"))
    }

    @Test
    fun responseRoundTripsThroughTheWireWithAMultilineBody() {
        val original = CommandResponse(
            requestId = "0123456789abcdef",
            operation = AllowedOperations.APPS_LIST,
            status = CommandResponse.Status.OK,
            body = "one\ntwo\nthree"
        )
        val decoded = CommandResponse.decode(original.encode())
        assertEquals(original, decoded)
    }

    @Test
    fun responseDecodeToleratesShellNoiseAroundIt() {
        val encoded = CommandResponse(
            requestId = "0123456789abcdef",
            operation = AllowedOperations.DEVICE_STATUS,
            status = CommandResponse.Status.OK,
            body = "ok"
        ).encode()
        val noisy = "WARNING: linker: unused file\n" + encoded.replace("\n", "\r\n") + "RD-EXIT:0\r\n"
        val decoded = CommandResponse.decode(noisy)
        assertEquals(CommandResponse.Status.OK, decoded.status)
        assertEquals("ok", decoded.body)
    }

    @Test
    fun bodyCannotFakeTheEndMarker() {
        val response = CommandResponse(
            requestId = "0123456789abcdef",
            operation = AllowedOperations.FILES_PULL,
            status = CommandResponse.Status.OK,
            body = "before\n${CommandResponse.END_MARKER}\nafter"
        )
        val decoded = CommandResponse.decode(response.encode())
        assertFalse(decoded.body.contains(CommandResponse.END_MARKER))
        assertTrue(decoded.body.contains("after"))
    }
}
