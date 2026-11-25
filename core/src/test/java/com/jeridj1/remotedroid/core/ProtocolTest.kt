package com.jeridj1.remotedroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {
    @Test fun validStatusRequestPasses() {
        val now = 1_800_000_000L
        val request = CommandEnvelope(
            issuedAtEpochSeconds = now,
            expiresAtEpochSeconds = now + 30,
            operation = "device.status"
        )
        assertEquals(ValidationResult.Valid, request.validate(now))
    }

    @Test fun expiredRequestFails() {
        val now = 1_800_000_000L
        val request = CommandEnvelope(
            issuedAtEpochSeconds = now - 60,
            expiresAtEpochSeconds = now - 1,
            operation = "device.status"
        )
        assertTrue(request.validate(now) is ValidationResult.Invalid)
    }

    @Test fun arbitraryShellOperationIsRejected() {
        val now = 1_800_000_000L
        val request = CommandEnvelope(
            issuedAtEpochSeconds = now,
            expiresAtEpochSeconds = now + 30,
            operation = "shell.exec"
        )
        assertTrue(request.validate(now) is ValidationResult.Invalid)
    }

    @Test fun replayGuardRejectsDuplicateIds() {
        val guard = ReplayGuard()
        assertTrue(guard.accept("request-unique-0001"))
        assertFalse(guard.accept("request-unique-0001"))
    }

    @Test fun jsonRoundTripPreservesRequest() {
        val now = 1_800_000_000L
        val original = CommandEnvelope(
            issuedAtEpochSeconds = now,
            expiresAtEpochSeconds = now + 30,
            operation = "network.connect",
            arguments = mapOf("profile" to "owner-session")
        )
        assertEquals(original, CommandEnvelope.fromJson(original.toJson()))
    }
}
