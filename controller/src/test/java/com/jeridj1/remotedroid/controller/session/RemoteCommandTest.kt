package com.jeridj1.remotedroid.controller.session

import com.jeridj1.remotedroid.core.AllowedOperations
import com.jeridj1.remotedroid.core.CommandEnvelope
import com.jeridj1.remotedroid.core.CommandResponse
import com.jeridj1.remotedroid.core.Crypto
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteCommandTest {

    private val envelope = CommandEnvelope(
        sessionId = "0123456789abcdef0123456789abcdef",
        signerFingerprint = "SHA256:AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG-HHHH",
        issuedAtEpochSeconds = 1_800_000_000L,
        expiresAtEpochSeconds = 1_800_000_060L,
        operation = AllowedOperations.DEVICE_STATUS
    )

    @Test
    fun commandWrapsTheEnvelopeAsOneQuotedArgument() {
        val command = RemoteCommand.build(envelope)
        assertTrue(command.startsWith("su -c 'sh /data/adb/remotedroid/run-command.sh "))
        assertTrue(command.endsWith("'"))
        assertEquals(2, command.count { it == '\'' })
    }

    @Test
    fun envelopeSurvivesTheTripThroughTheShellArgument() {
        val command = RemoteCommand.build(envelope)
        val encoded = command.removePrefix("su -c 'sh /data/adb/remotedroid/run-command.sh ").removeSuffix("'")
        assertTrue(encoded.none { it == '\'' || it == '\n' || it == ' ' })

        val decoded = String(Crypto.unBase64(encoded), Charsets.UTF_8)
        assertEquals(envelope.encode(), decoded)
    }

    @Test
    fun responseIsParsedOutOfShellOutput() {
        val response = CommandResponse(
            requestId = envelope.requestId,
            operation = envelope.operation,
            status = CommandResponse.Status.OK,
            body = "model: moto g pure"
        )
        val parsed = RemoteCommand.parse("some banner\n" + response.encode() + "RD-EXIT:0\n")

        assertEquals(CommandResponse.Status.OK, parsed.status)
        assertEquals("model: moto g pure", parsed.body)
        assertEquals(envelope.requestId, parsed.requestId)
    }

    @Test
    fun missingResponseIsAnErrorWithTheTailOfTheOutput() {
        val error = assertThrows(IllegalStateException::class.java) {
            RemoteCommand.parse("su: permission denied\n")
        }
        assertTrue(error.message!!.contains("su: permission denied"))
    }
}
