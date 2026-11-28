package com.jeridj1.remotedroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProtocolTest {

    private val now = 1_800_000_000L
    private val session = "0123456789abcdef0123456789abcdef"
    private val controller = Crypto.generateKeyPair()
    private val fingerprint = Crypto.fingerprint(controller.publicSpki)
    private val store = AuthorizedControllerStore(InMemoryKeyValueStore()).apply {
        authorize(Crypto.base64(controller.publicSpki), "S23 Ultra", now)
    }

    private fun envelope(
        operation: String = AllowedOperations.DEVICE_STATUS,
        sessionId: String = session,
        issuedAt: Long = now,
        expiresAt: Long = now + 30,
        signer: String = fingerprint,
        arguments: Map<String, String> = emptyMap()
    ) = CommandEnvelope(
        sessionId = sessionId,
        signerFingerprint = signer,
        issuedAtEpochSeconds = issuedAt,
        expiresAtEpochSeconds = expiresAt,
        operation = operation,
        arguments = arguments
    )

    @Test
    fun signedRequestFromActiveControllerIsAuthorized() {
        val authenticator = CommandAuthenticator(store)
        val request = envelope().signWith(controller.privatePkcs8)
        assertEquals(AuthorizationResult.Authorized, authenticator.authorize(request, now))
    }

    @Test
    fun unsignedRequestIsRejected() {
        val authenticator = CommandAuthenticator(store)
        val result = authenticator.authorize(envelope(), now)
        assertTrue(result is AuthorizationResult.Rejected)
        assertEquals(RejectionCode.BAD_SIGNATURE, (result as AuthorizationResult.Rejected).code)
    }

    @Test
    fun tamperedArgumentBreaksSignature() {
        val authenticator = CommandAuthenticator(store)
        val signed = envelope(arguments = mapOf("package" to "com.example.game")).signWith(controller.privatePkcs8)
        val tampered = signed.copy(arguments = mapOf("package" to "com.example.bank"))
        val result = authenticator.authorize(tampered, now)
        assertEquals(RejectionCode.BAD_SIGNATURE, (result as AuthorizationResult.Rejected).code)
    }

    @Test
    fun commandSignedIntoOneSessionCannotMoveToAnother() {
        val authenticator = CommandAuthenticator(store)
        val signed = envelope().signWith(controller.privatePkcs8)
        val moved = signed.copy(sessionId = "ffffffffffffffffffffffffffffffff")
        assertEquals(
            RejectionCode.BAD_SIGNATURE,
            (authenticator.authorize(moved, now) as AuthorizationResult.Rejected).code
        )
    }

    @Test
    fun expiredRequestIsRejected() {
        val authenticator = CommandAuthenticator(store)
        val request = envelope(issuedAt = now - 60, expiresAt = now - 1).signWith(controller.privatePkcs8)
        val result = authenticator.authorize(request, now)
        assertEquals(RejectionCode.MALFORMED, (result as AuthorizationResult.Rejected).code)
    }

    @Test
    fun requestDatedInTheFutureIsRejected() {
        val authenticator = CommandAuthenticator(store)
        val request = envelope(issuedAt = now + 600, expiresAt = now + 660).signWith(controller.privatePkcs8)
        assertTrue(authenticator.authorize(request, now) is AuthorizationResult.Rejected)
    }

    @Test
    fun arbitraryShellOperationNeverPassesStructuralValidation() {
        assertTrue(envelope(operation = "shell.exec").validate(now) is ValidationResult.Invalid)
    }

    @Test
    fun replayOfAnAuthorizedRequestIsRejected() {
        val authenticator = CommandAuthenticator(store)
        val request = envelope().signWith(controller.privatePkcs8)
        assertEquals(AuthorizationResult.Authorized, authenticator.authorize(request, now))
        val second = authenticator.authorize(request, now)
        assertEquals(RejectionCode.REPLAYED, (second as AuthorizationResult.Rejected).code)
    }

    @Test
    fun keyThatIsNotTheActiveControllerIsRejected() {
        val attacker = Crypto.generateKeyPair()
        val authenticator = CommandAuthenticator(store)
        val request = envelope(signer = Crypto.fingerprint(attacker.publicSpki))
            .signWith(attacker.privatePkcs8)
        val result = authenticator.authorize(request, now)
        assertEquals(RejectionCode.UNAUTHORIZED_SIGNER, (result as AuthorizationResult.Rejected).code)
    }

    @Test
    fun attackerCannotImpersonateActiveFingerprint() {
        val attacker = Crypto.generateKeyPair()
        val authenticator = CommandAuthenticator(store)
        val request = envelope(signer = fingerprint).signWith(attacker.privatePkcs8)
        val result = authenticator.authorize(request, now)
        assertEquals(RejectionCode.BAD_SIGNATURE, (result as AuthorizationResult.Rejected).code)
    }

    @Test
    fun unpairedDeviceRejectsEverything() {
        val empty = CommandAuthenticator(AuthorizedControllerStore(InMemoryKeyValueStore()))
        val request = envelope().signWith(controller.privatePkcs8)
        val result = empty.authorize(request, now)
        assertEquals(RejectionCode.NO_AUTHORIZED_CONTROLLER, (result as AuthorizationResult.Rejected).code)
    }

    @Test
    fun wireFormatRoundTrips() {
        val original = envelope(
            operation = AllowedOperations.NETWORK_CONNECT,
            arguments = mapOf("profile" to "owner-session", "host" to "ellis")
        ).signWith(controller.privatePkcs8)
        val decoded = CommandEnvelope.decode(original.encode())
        assertEquals(original, decoded)
        assertTrue(decoded.verifySignature(controller.publicSpki))
    }

    @Test
    fun malformedWireInputIsRejectedWithoutThrowingUnexpectedly() {
        val bad = listOf("", "RD-CMD-1\nonly-one-line", "junk")
        for (input in bad) {
            val threw = try {
                CommandEnvelope.decode(input)
                false
            } catch (_: IllegalArgumentException) {
                true
            }
            assertTrue("expected rejection for: $input", threw)
        }
    }

    @Test
    fun replayGuardIsBounded() {
        val guard = ReplayGuard(capacity = 2)
        assertTrue(guard.accept("aaaaaaaaaaaaaaaa"))
        assertTrue(guard.accept("bbbbbbbbbbbbbbbb"))
        assertTrue(guard.accept("cccccccccccccccc"))
        assertEquals(2, guard.size())
    }

    @Test
    fun signatureDiffersForDifferentSessions() {
        val first = envelope(sessionId = "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa").signWith(controller.privatePkcs8)
        val second = envelope(sessionId = "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb").signWith(controller.privatePkcs8)
        assertNotEquals(first.signatureBase64, second.signatureBase64)
        assertFalse(first.canonicalBytes().contentEquals(second.canonicalBytes()))
    }
}
