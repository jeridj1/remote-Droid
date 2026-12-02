package com.jeridj1.remotedroid.core

/**
 * The on-demand wake trigger.
 *
 * ellis is asleep with no data connection. The owner's controller sends one SMS. The body
 * carries a monotonically increasing counter and an HMAC tag computed from a secret that
 * was established at pairing time over the out-of-band channel. The tag binds the sender
 * number as well as the counter, so:
 *
 *  - a message from any other number is never a wake signal, even with the right tag;
 *  - a forwarded, copied or replayed message is rejected because the counter must advance;
 *  - the phone never needs to be reachable to be woken.
 *
 * The tag is 80 bits of base32: short enough for a text message, far too large to guess at
 * SMS rates, and the counter floor stops brute forcing old messages.
 */
object SmsWake {

    const val PREFIX = "RD-WAKE-1"
    const val TAG_CHARS = 16
    const val MAX_COUNTER_SKIP = 1024L

    private val BODY = Regex("^RD-WAKE-1 ([0-9]{1,12}) ([A-Z2-7]{16})$")
    private val E164 = Regex("^\\+[1-9][0-9]{6,14}$")

    fun tag(wakeSecret: ByteArray, senderE164: String, counter: Long): String {
        val binding = "$PREFIX|$senderE164|$counter".toByteArray(Charsets.UTF_8)
        return Crypto.base32(Crypto.hmacSha256(wakeSecret, binding)).take(TAG_CHARS)
    }

    /** Body the controller sends. Nothing in it reveals the secret. */
    fun compose(wakeSecret: ByteArray, senderE164: String, counter: Long): String {
        require(counter > 0) { "Wake counter must be positive" }
        val normalized = normalizeE164(senderE164)
            ?: throw IllegalArgumentException("Sender must be an E.164 number")
        return "$PREFIX $counter ${tag(wakeSecret, normalized, counter)}"
    }

    /** Strips formatting and returns a canonical +E.164 number, or null if it is not one. */
    fun normalizeE164(raw: String?): String? {
        if (raw == null) return null
        val stripped = raw.trim()
            .replace(" ", "")
            .replace("-", "")
            .replace("(", "")
            .replace(")", "")
            .replace(".", "")
        if (stripped.isEmpty() || stripped.length > 20) return null
        val candidate = if (stripped.startsWith("+")) stripped else "+$stripped"
        return if (E164.matches(candidate)) candidate else null
    }

    fun looksLikeWake(body: String?): Boolean = body?.trim()?.startsWith(PREFIX) == true

    /**
     * Short human-comparable identifier for the wake secret. Both phones show the same eight
     * characters after pairing. If they differ, the two sides hold different secrets and every
     * wake is refused as BAD_PASSCODE, so the mismatch is visible without sending a message.
     */
    fun secretFingerprint(secret: ByteArray): String =
        if (secret.isEmpty()) "" else Crypto.base32(Crypto.sha256(secret)).take(8)

    /** "…4567" — enough to tell two numbers apart in the status screen. */
    fun maskSender(raw: String?): String {
        val normalized = normalizeE164(raw) ?: return "unknown number"
        return "…" + normalized.takeLast(4)
    }

    /**
     * The only entry point the SMS receiver uses. [sender] must be the originating address
     * reported by the telephony stack, never a value taken from the message body.
     */
    fun verify(
        wakeSecret: ByteArray,
        allowedSenders: Set<String>,
        sender: String?,
        body: String?,
        lastAcceptedCounter: Long
    ): WakeDecision {
        val text = body?.trim() ?: return WakeDecision.Ignored(WakeIgnoreReason.NOT_A_WAKE)
        if (!text.startsWith(PREFIX)) return WakeDecision.Ignored(WakeIgnoreReason.NOT_A_WAKE)

        val normalizedSender = normalizeE164(sender)
            ?: return WakeDecision.Ignored(WakeIgnoreReason.UNAUTHORIZED_SENDER)

        val match = BODY.matchEntire(text) ?: return WakeDecision.Ignored(WakeIgnoreReason.MALFORMED)

        val allowed = allowedSenders.mapNotNull(::normalizeE164).toSet()
        if (normalizedSender !in allowed) {
            return WakeDecision.Ignored(WakeIgnoreReason.UNAUTHORIZED_SENDER)
        }

        if (wakeSecret.isEmpty()) return WakeDecision.Ignored(WakeIgnoreReason.NO_SECRET)

        val counter = match.groupValues[1].toLongOrNull()
            ?: return WakeDecision.Ignored(WakeIgnoreReason.MALFORMED)
        if (counter <= lastAcceptedCounter) return WakeDecision.Ignored(WakeIgnoreReason.REPLAYED)
        if (counter - lastAcceptedCounter > MAX_COUNTER_SKIP) {
            return WakeDecision.Ignored(WakeIgnoreReason.REPLAYED)
        }
        val expected = tag(wakeSecret, normalizedSender, counter).toByteArray(Charsets.UTF_8)
        val presented = match.groupValues[2].toByteArray(Charsets.UTF_8)
        if (!Crypto.constantTimeEquals(expected, presented)) {
            return WakeDecision.Ignored(WakeIgnoreReason.BAD_PASSCODE)
        }
        return WakeDecision.Accepted(counter)
    }
}

sealed interface WakeDecision {
    data class Accepted(val counter: Long) : WakeDecision
    data class Ignored(val reason: WakeIgnoreReason) : WakeDecision
}

enum class WakeIgnoreReason {
    NOT_A_WAKE,
    MALFORMED,
    UNAUTHORIZED_SENDER,
    REPLAYED,

    /** No wake secret could be read on this phone: pairing never landed, or root failed. */
    NO_SECRET,

    /** A secret exists but the tag does not match it: the two phones hold different secrets. */
    BAD_PASSCODE
}
