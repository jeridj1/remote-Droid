package com.jeridj1.remotedroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SmsWakeTest {

    private val secret = ByteArray(32) { (it * 7).toByte() }
    private val otherSecret = ByteArray(32) { (it * 3 + 1).toByte() }
    private val owner = "+15551234567"
    private val defaultSenders = setOf(owner)

    private fun body(counter: Long, from: String = owner, key: ByteArray = secret) =
        SmsWake.compose(key, from, counter)

    @Test
    fun ownerWakeIsAccepted() {
        val decision = SmsWake.verify(secret, defaultSenders, owner, body(1), lastAcceptedCounter = 0)
        assertEquals(WakeDecision.Accepted(1), decision)
    }

    @Test
    fun replayedWakeIsRejected() {
        val decision = SmsWake.verify(secret, defaultSenders, owner, body(4), lastAcceptedCounter = 4)
        assertEquals(WakeDecision.Ignored(WakeIgnoreReason.REPLAYED), decision)
    }

    @Test
    fun olderCounterCannotBeReplayedAfterANewerOne() {
        val decision = SmsWake.verify(secret, defaultSenders, owner, body(3), lastAcceptedCounter = 9)
        assertEquals(WakeDecision.Ignored(WakeIgnoreReason.REPLAYED), decision)
    }

    @Test
    fun absurdCounterJumpIsRejected() {
        val decision = SmsWake.verify(secret, defaultSenders, owner, body(999_999), lastAcceptedCounter = 1)
        assertEquals(WakeDecision.Ignored(WakeIgnoreReason.REPLAYED), decision)
    }

    @Test
    fun wakeFromAnotherNumberIsIgnoredEvenWithAValidTag() {
        val foreign = "+15550000000"
        val decision = SmsWake.verify(secret, defaultSenders, foreign, body(2, from = foreign), lastAcceptedCounter = 0)
        assertEquals(WakeDecision.Ignored(WakeIgnoreReason.UNAUTHORIZED_SENDER), decision)
    }

    @Test
    fun tagFromTheWrongSecretIsRejected() {
        val decision = SmsWake.verify(secret, defaultSenders, owner, body(2, key = otherSecret), lastAcceptedCounter = 0)
        assertEquals(WakeDecision.Ignored(WakeIgnoreReason.BAD_PASSCODE), decision)
    }

    @Test
    fun ordinaryTextMessagesAreLeftAlone() {
        val decision = SmsWake.verify(secret, defaultSenders, owner, "dinner at 7, bring the kids", lastAcceptedCounter = 0)
        assertEquals(WakeDecision.Ignored(WakeIgnoreReason.NOT_A_WAKE), decision)
    }

    @Test
    fun malformedWakePrefixedMessageIsRejectedNotAborted() {
        val decision = SmsWake.verify(secret, defaultSenders, owner, "RD-WAKE-1 hello", lastAcceptedCounter = 0)
        assertEquals(WakeDecision.Ignored(WakeIgnoreReason.MALFORMED), decision)
    }

    @Test
    fun formattedSenderNumbersMatchTheStoredAllowlist() {
        val decision = SmsWake.verify(
            secret,
            setOf("+1 (555) 123-4567"),
            "15551234567",
            body(5),
            lastAcceptedCounter = 0
        )
        assertEquals(WakeDecision.Accepted(5), decision)
    }

    @Test
    fun emptySecretFailsClosed() {
        val decision = SmsWake.verify(ByteArray(0), defaultSenders, owner, body(1), lastAcceptedCounter = 0)
        assertEquals(WakeDecision.Ignored(WakeIgnoreReason.NO_SECRET), decision)
    }

    @Test
    fun secretFingerprintIsStablePerSecretAndDiffersBetweenSecrets() {
        assertEquals(SmsWake.secretFingerprint(secret), SmsWake.secretFingerprint(secret.copyOf()))
        assertEquals(8, SmsWake.secretFingerprint(secret).length)
        assertFalse(SmsWake.secretFingerprint(secret) == SmsWake.secretFingerprint(otherSecret))
        assertEquals("", SmsWake.secretFingerprint(ByteArray(0)))
    }

    @Test
    fun senderMaskKeepsOnlyTheLastFourDigits() {
        assertEquals("…4567", SmsWake.maskSender("+1 (555) 123-4567"))
        assertEquals("unknown number", SmsWake.maskSender("VERIZON"))
        assertEquals("unknown number", SmsWake.maskSender(null))
    }

    @Test
    fun nonE164SendersAreRejected() {
        val decision = SmsWake.verify(secret, setOf("MUM"), "MUM", "RD-WAKE-1 1 ABCDEFGHIJKLMNOP", 0)
        assertEquals(WakeDecision.Ignored(WakeIgnoreReason.UNAUTHORIZED_SENDER), decision)
    }

    @Test
    fun tagNeverContainsTheSecret() {
        val text = body(7)
        assertFalse(text.contains(Crypto.base64(secret)))
        assertTrue(SmsWake.looksLikeWake(text))
        assertEquals(SmsWake.TAG_CHARS, text.split(" ").last().length)
    }

    @Test
    fun numberNormalisation() {
        assertEquals("+15551234567", SmsWake.normalizeE164("+1 555 123 4567"))
        assertEquals("+15551234567", SmsWake.normalizeE164("1-555-123-4567"))
        assertNull(SmsWake.normalizeE164("12345"))
        assertNull(SmsWake.normalizeE164("VERIZON"))
        assertNull(SmsWake.normalizeE164(null))
    }
}
