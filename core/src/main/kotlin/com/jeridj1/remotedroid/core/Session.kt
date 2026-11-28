package com.jeridj1.remotedroid.core

import java.util.UUID

enum class SessionPhase {
    /** Asleep, no tunnel, no listener, nothing running. */
    DORMANT,

    /** A verified wake SMS arrived; connectivity is being brought up. */
    WAKING,

    /** The tunnel is up and the controller is being authenticated. */
    CONNECTING,

    /** Owner session is live; commands are admitted. */
    ACTIVE,

    /** Session ended abnormally (link loss, timeout). Requires a fresh wake. */
    FAILED
}

data class SessionSnapshot(
    val phase: SessionPhase,
    val sessionId: String?,
    val openedAtEpochSeconds: Long?,
    val lastReason: String?
)

/**
 * Device-side session lifecycle.
 *
 * Invariants the rest of the device code depends on:
 *
 *  - Commands are admitted only in [SessionPhase.ACTIVE] and only for the current session
 *    ID. Nothing is queued, so a dropped link can never release privileged work later.
 *  - Losing the link fails the session closed. There is no reconnect attempt, no retry
 *    timer and no process restart: the owner must send a new wake SMS.
 *  - Every transition is triggered by an explicit event. The class owns no timers, so it
 *    cannot restart anything on its own.
 *  - A failed session can only be left by a new wake, which is an explicit owner action,
 *    never an automatic recovery.
 */
class SessionStateMachine(private val connectBudgetSeconds: Long = 45) {

    var phase: SessionPhase = SessionPhase.DORMANT
        private set

    var sessionId: String? = null
        private set

    var openedAtEpochSeconds: Long? = null
        private set

    var lastReason: String? = null
        private set

    private var connectDeadlineEpochSeconds: Long = 0

    fun beginWake(nowEpochSeconds: Long, wakeCounter: Long): Boolean {
        if (phase != SessionPhase.DORMANT && phase != SessionPhase.FAILED) return false
        sessionId = UUID.randomUUID().toString().replace("-", "")
        openedAtEpochSeconds = nowEpochSeconds
        connectDeadlineEpochSeconds = nowEpochSeconds + connectBudgetSeconds
        lastReason = "wake #$wakeCounter accepted"
        phase = SessionPhase.WAKING
        return true
    }

    fun onLinkEstablished(nowEpochSeconds: Long): Boolean {
        if (phase != SessionPhase.WAKING) return false
        if (nowEpochSeconds > connectDeadlineEpochSeconds) {
            fail("connect timeout")
            return false
        }
        phase = SessionPhase.CONNECTING
        return true
    }

    fun onPeerAuthorized(nowEpochSeconds: Long): Boolean {
        if (phase != SessionPhase.CONNECTING) return false
        if (nowEpochSeconds > connectDeadlineEpochSeconds) {
            fail("connect timeout")
            return false
        }
        phase = SessionPhase.ACTIVE
        lastReason = null
        return true
    }

    fun onLinkLost(reason: String = "network lost"): Boolean {
        if (phase == SessionPhase.DORMANT || phase == SessionPhase.FAILED) return false
        fail(reason)
        return true
    }

    fun onClosed(reason: String = "closed by owner"): Boolean {
        if (phase == SessionPhase.DORMANT) return false
        phase = SessionPhase.DORMANT
        sessionId = null
        openedAtEpochSeconds = null
        lastReason = reason
        return true
    }

    /** Call from whatever owns the clock. Fails closed; never re-opens anything. */
    fun tick(nowEpochSeconds: Long): Boolean {
        if (phase != SessionPhase.WAKING && phase != SessionPhase.CONNECTING) return false
        if (nowEpochSeconds <= connectDeadlineEpochSeconds) return false
        fail("connect timeout")
        return true
    }

    fun acceptsCommands(): Boolean = phase == SessionPhase.ACTIVE

    fun accepts(envelope: CommandEnvelope): Boolean =
        phase == SessionPhase.ACTIVE && sessionId != null && envelope.sessionId == sessionId

    fun snapshot(): SessionSnapshot = SessionSnapshot(phase, sessionId, openedAtEpochSeconds, lastReason)

    private fun fail(reason: String) {
        phase = SessionPhase.FAILED
        sessionId = null
        lastReason = reason
    }
}
