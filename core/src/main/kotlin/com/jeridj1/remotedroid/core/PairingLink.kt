package com.jeridj1.remotedroid.core

/**
 * Wire text for the one-tap pairing link.
 *
 * Both phones are on the same Wi-Fi while the owner sets them up, so pairing does not have to
 * be two pasted blocks of text. ellis listens on one UDP port while the owner has its setup
 * screen open; the controller broadcasts one search packet, ellis answers with its ordinary
 * pairing offer, and the controller sends its ordinary response straight back. Both sides end
 * up with the same wake secret and there is nothing to copy, retype or get wrong.
 *
 * The payloads are the same [DevicePairingOffer] and [ControllerPairingResponse] texts the
 * manual path uses, so nothing new is trusted: only the transport is shorter. The listener is
 * bounded by the offer's own lifetime and stops the moment it pairs or the owner leaves the
 * screen; it is not a service, a daemon or an always-on port.
 */
object PairingLink {

    /** One fixed port so the controller can find ellis without being told an address. */
    const val PORT = 47823

    /** Broadcast by the controller: "is a device offering a pairing here?" */
    const val DISCOVER = "RD-DISCOVER-1"

    const val FOUND_PREFIX = "RD-FOUND-1"
    const val OK_PREFIX = "RD-OK-1"
    const val ERROR_PREFIX = "RD-ERR-1"

    /** Both payloads are a few hundred bytes; this bounds what either side will read. */
    const val MAX_DATAGRAM = 1400

    /** ellis offers for this long, and the offer it advertises expires with it. */
    const val OFFER_LIFETIME_SECONDS = 300L

    fun found(offerText: String): String = "$FOUND_PREFIX|$offerText"

    fun ok(wakeTag: String): String = "$OK_PREFIX|$wakeTag"

    fun fail(message: String): String =
        "$ERROR_PREFIX|" + message.replace('|', '-').replace('\n', ' ').replace('\r', ' ').take(180)

    fun isDiscover(text: String): Boolean = text.trim() == DISCOVER

    /** The pairing offer text carried by a `RD-FOUND-1` answer, or null for anything else. */
    fun offer(text: String?): String? {
        val payload = payload(text, FOUND_PREFIX) ?: return null
        return payload.takeIf { it.startsWith(DevicePairingOffer.OFFER_PREFIX + "|") }
    }

    /** The wake tag ellis reports after installing the code, or null. */
    fun tag(text: String?): String? = payload(text, OK_PREFIX)
        ?.trim()
        ?.takeIf { it.isNotEmpty() && it.length <= 16 }

    /** ellis's refusal, in its own words. */
    fun message(text: String?): String? = payload(text, ERROR_PREFIX)?.takeIf { it.isNotBlank() }

    private fun payload(text: String?, prefix: String): String? {
        val raw = text?.trim() ?: return null
        if (!raw.startsWith("$prefix|")) return null
        return raw.substring(prefix.length + 1)
    }
}
