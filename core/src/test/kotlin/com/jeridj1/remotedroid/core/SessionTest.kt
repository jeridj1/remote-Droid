package com.jeridj1.remotedroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionTest {

    private val now = 1_800_000_000L

    private fun activeSession(): SessionStateMachine = SessionStateMachine(connectBudgetSeconds = 45).apply {
        beginWake(now, wakeCounter = 1)
        onLinkEstablished(now + 5)
        onPeerAuthorized(now + 8)
    }

    private fun envelopeFor(sessionId: String?) = CommandEnvelope(
        sessionId = sessionId ?: "00000000000000000000000000000000",
        signerFingerprint = "SHA256:AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG-HHHH",
        issuedAtEpochSeconds = now,
        expiresAtEpochSeconds = now + 30,
        operation = AllowedOperations.DEVICE_STATUS
    )

    @Test
    fun startsDormantWithNoCapabilities() {
        val session = SessionStateMachine()
        assertEquals(SessionPhase.DORMANT, session.phase)
        assertFalse(session.acceptsCommands())
        assertNull(session.sessionId)
    }

    @Test
    fun happyPathReachesActive() {
        val session = activeSession()
        assertEquals(SessionPhase.ACTIVE, session.phase)
        assertTrue(session.acceptsCommands())
        assertNotNull(session.sessionId)
    }

    @Test
    fun commandsAreRefusedUntilThePeerIsAuthorized() {
        val session = SessionStateMachine()
        session.beginWake(now, 1)
        assertEquals(SessionPhase.WAKING, session.phase)
        assertFalse(session.acceptsCommands())

        session.onLinkEstablished(now + 2)
        assertEquals(SessionPhase.CONNECTING, session.phase)
        assertFalse(session.acceptsCommands())
    }

    @Test
    fun commandsAreBoundToTheCurrentSessionOnly() {
        val session = activeSession()
        assertTrue(session.accepts(envelopeFor(session.sessionId)))
        assertFalse(session.accepts(envelopeFor("11111111111111111111111111111111")))
        assertFalse(session.accepts(envelopeFor(null)))
    }

    @Test
    fun linkLossFailsClosedAndNeverReconnectsOnItsOwn() {
        val session = activeSession()
        assertTrue(session.onLinkLost("tailscale went away"))
        assertEquals(SessionPhase.FAILED, session.phase)
        assertFalse(session.acceptsCommands())

        // Nothing re-opens the session: no tick, no retry, no timer.
        assertFalse(session.tick(now + 10))
        assertFalse(session.tick(now + 10_000))
        assertEquals(SessionPhase.FAILED, session.phase)
        assertFalse(session.accepts(envelopeFor("0123456789abcdef0123456789abcdef")))
    }

    @Test
    fun aFailedSessionNeedsAFreshWake() {
        val session = activeSession()
        session.onLinkLost()
        assertTrue(session.beginWake(now + 20, 2))
        assertEquals(SessionPhase.WAKING, session.phase)
        assertFalse(session.beginWake(now + 21, 3))
    }

    @Test
    fun connectBudgetExpiryFailsTheSession() {
        val session = SessionStateMachine(connectBudgetSeconds = 45)
        session.beginWake(now, 1)
        assertFalse(session.tick(now + 10))
        assertTrue(session.tick(now + 46))
        assertEquals(SessionPhase.FAILED, session.phase)
        assertEquals("connect timeout", session.lastReason)
    }

    @Test
    fun peerAuthorizationAfterTheBudgetFails() {
        val session = SessionStateMachine(connectBudgetSeconds = 10)
        session.beginWake(now, 1)
        session.onLinkEstablished(now + 2)
        assertFalse(session.onPeerAuthorized(now + 20))
        assertEquals(SessionPhase.FAILED, session.phase)
    }

    @Test
    fun duplicateWakeWhileActiveIsIgnored() {
        val session = activeSession()
        assertFalse(session.beginWake(now + 30, 9))
        assertEquals(SessionPhase.ACTIVE, session.phase)
    }

    @Test
    fun ownerCloseReturnsToDormantAndClearsTheSessionId() {
        val session = activeSession()
        assertTrue(session.onClosed())
        assertEquals(SessionPhase.DORMANT, session.phase)
        assertNull(session.sessionId)
        assertFalse(session.acceptsCommands())
    }

    @Test
    fun outOfOrderEventsAreIgnored() {
        val session = SessionStateMachine()
        assertFalse(session.onLinkEstablished(now))
        assertFalse(session.onPeerAuthorized(now))
        assertFalse(session.onLinkLost())
        assertFalse(session.onClosed())
        assertEquals(SessionPhase.DORMANT, session.phase)
    }
}
