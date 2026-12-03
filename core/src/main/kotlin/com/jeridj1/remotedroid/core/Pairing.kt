package com.jeridj1.remotedroid.core

/**
 * One pairing data class for the device -> controller direction and one for the return
 * direction. Pairing is out-of-band (QR text, USB transfer, or `adb push`); no network
 * channel and no shared static secret is created, and every value is validated on parse.
 */

/** A controller public key that the device has accepted. */
data class ControllerKey(
    val fingerprint: String,
    val publicSpkiBase64: String,
    val label: String,
    val pairedAtEpochSeconds: Long
)

/**
 * Storage the device owns. The Android app backs this with a file in its private data
 * directory; tests use [InMemoryKeyValueStore].
 */
interface KeyValueStore {
    fun read(key: String): String?
    fun write(key: String, value: String?)
}

class InMemoryKeyValueStore : KeyValueStore {
    private val values = mutableMapOf<String, String>()

    @Synchronized
    override fun read(key: String): String? = values[key]

    @Synchronized
    override fun write(key: String, value: String?) {
        if (value == null) values.remove(key) else values[key] = value
    }
}

/**
 * Exactly one controller may be authorized at a time. Re-pairing a replacement phone
 * replaces the active key and demotes the previous one to the (non-authorized) history,
 * so a lost or broken S23 can be replaced without hand-editing state on ellis.
 */
class AuthorizedControllerStore(private val store: KeyValueStore) {

    fun active(): ControllerKey? = store.read(ACTIVE_RECORD_KEY)?.let(::decodeRecord)

    fun isAuthorized(fingerprint: String): Boolean {
        if (fingerprint.isEmpty()) return false
        return active()?.fingerprint == fingerprint
    }

    /** Previous controllers, newest first. Informational only; none of these are authorized. */
    fun history(): List<String> {
        val encoded = store.read(HISTORY_KEY) ?: return emptyList()
        return encoded.split('\n').filter { it.isNotBlank() }
    }

    /**
     * Records a new active controller. The fingerprint is derived from the key itself and
     * never taken from the caller, so a payload cannot claim someone else's identity.
     */
    fun authorize(publicSpkiBase64: String, label: String, nowEpochSeconds: Long): ControllerKey {
        val publicSpki = try {
            Crypto.unBase64(publicSpkiBase64)
        } catch (_: IllegalArgumentException) {
            throw IllegalArgumentException("Controller key is not valid base64")
        }
        require(Crypto.isValidPublicKey(publicSpki)) { "Controller key is not a P-256 public key" }

        val key = ControllerKey(
            fingerprint = Crypto.fingerprint(publicSpki),
            publicSpkiBase64 = publicSpkiBase64,
            label = sanitize(label).take(64).ifBlank { "controller" },
            pairedAtEpochSeconds = nowEpochSeconds
        )

        val previous = active()
        if (previous != null && previous.fingerprint != key.fingerprint) {
            val updated = (listOf("${previous.fingerprint} ${previous.label}") + history())
                .distinct()
                .take(MAX_HISTORY)
            store.write(HISTORY_KEY, updated.joinToString("\n"))
        }

        store.write(ACTIVE_RECORD_KEY, encodeRecord(key))
        return key
    }

    fun revoke() {
        store.write(ACTIVE_RECORD_KEY, null)
    }

    private fun sanitize(value: String): String =
        value.replace('\n', ' ').replace('\r', ' ').trim()

    companion object {
        const val ACTIVE_RECORD_KEY = "controller.active"
        private const val HISTORY_KEY = "controller.history"
        private const val MAX_HISTORY = 8

        /**
         * The active key as four lines. Single-sourced here because the root-side command
         * runner reads the same record from a root-owned file, outside the app sandbox.
         */
        fun encodeRecord(key: ControllerKey): String = listOf(
            key.fingerprint,
            key.publicSpkiBase64,
            key.label,
            key.pairedAtEpochSeconds.toString()
        ).joinToString("\n")

        fun decodeRecord(encoded: String): ControllerKey? {
            val lines = encoded.split('\n')
            if (lines.size != 4) return null
            return ControllerKey(
                fingerprint = lines[0],
                publicSpkiBase64 = lines[1],
                label = lines[2],
                pairedAtEpochSeconds = lines[3].toLongOrNull() ?: return null
            )
        }
    }
}

/**
 * What the device displays (or writes to a file) so the controller can pair: identity plus
 * a single-use nonce that expires, which is what makes the exchange replay-safe without a
 * pre-shared static key.
 */
data class DevicePairingOffer(
    val deviceId: String,
    val deviceName: String,
    val tailnetHost: String,
    val nonce: String,
    val issuedAtEpochSeconds: Long,
    val expiresAtEpochSeconds: Long
) {
    fun encode(): String = listOf(
        OFFER_PREFIX,
        deviceId,
        deviceName,
        tailnetHost,
        nonce,
        issuedAtEpochSeconds.toString(),
        expiresAtEpochSeconds.toString()
    ).joinToString("|") { sanitize(it) }

    companion object {
        const val OFFER_PREFIX = "RD-PAIR-1"
        const val MAX_LIFETIME_SECONDS = 600L

        private val DEVICE_ID = Regex("^[a-z0-9-]{4,40}$")
        private val TAILNET_HOST = Regex("^[a-z0-9]([a-z0-9.-]{0,251}[a-z0-9])?$")
        private val NONCE = Regex("^[A-Z2-7]{26,52}$")

        fun decode(raw: String): DevicePairingOffer {
            val parts = raw.trim().split('|')
            require(parts.size == 7) { "Pairing offer must have 7 fields" }
            require(parts[0] == OFFER_PREFIX) { "Not a Remote Droid pairing offer" }
            require(DEVICE_ID.matches(parts[1])) { "Invalid device ID" }
            require(TAILNET_HOST.matches(parts[3])) { "Invalid tailnet host" }
            require(NONCE.matches(parts[4])) { "Invalid pairing nonce" }
            val issued = parts[5].toLongOrNull() ?: throw IllegalArgumentException("Invalid issued time")
            val expires = parts[6].toLongOrNull() ?: throw IllegalArgumentException("Invalid expiry")
            require(expires > issued) { "Invalid pairing expiry" }
            require(expires - issued <= MAX_LIFETIME_SECONDS) { "Pairing offer lifetime too long" }
            return DevicePairingOffer(
                deviceId = parts[1],
                deviceName = parts[2].take(64).ifBlank { "ellis" },
                tailnetHost = parts[3],
                nonce = parts[4],
                issuedAtEpochSeconds = issued,
                expiresAtEpochSeconds = expires
            )
        }

        private fun sanitize(value: String): String =
            value.replace('|', '-').replace('\n', ' ').replace('\r', ' ').trim()
    }
}

/**
 * The controller's answer: its public key bound to the offer nonce, plus the wake secret the
 * controller generated. The secret travels only over the out-of-band channel (file, USB,
 * QR, or the one-tap link inside the app) and never over a network service or an SMS.
 *
 * Since `RD-AUTH-2` the answer also carries the owner number (the controller's own number).
 * ellis adopts it as the only number allowed to wake it, so the two phones can no longer
 * disagree about who the owner is. A `RD-AUTH-1` code is still accepted.
 */
data class ControllerPairingResponse(
    val nonce: String,
    val publicSpkiBase64: String,
    val label: String,
    val wakeSecretBase64: String,
    val ownerE164: String = ""
) {
    fun encode(): String = listOf(
        RESPONSE_PREFIX_2,
        nonce,
        publicSpkiBase64,
        label,
        wakeSecretBase64,
        ownerE164
    ).joinToString("|") { sanitize(it) }

    companion object {
        /** Legacy prefix: five fields, no owner number. Accepted, never produced. */
        const val RESPONSE_PREFIX = "RD-AUTH-1"
        const val RESPONSE_PREFIX_2 = "RD-AUTH-2"
        const val WAKE_SECRET_BYTES = 32
        private val NONCE = Regex("^[A-Z2-7]{26,52}$")

        fun newWakeSecret(): String = Crypto.base64(Crypto.randomBytes(WAKE_SECRET_BYTES))

        fun decode(raw: String): ControllerPairingResponse {
            val parts = raw.trim().split('|')
            require(parts.isNotEmpty()) { "Not a Remote Droid pairing response" }
            val legacy = parts[0] == RESPONSE_PREFIX
            require(legacy || parts[0] == RESPONSE_PREFIX_2) {
                "Not a Remote Droid pairing response"
            }
            require(parts.size == if (legacy) 5 else 6) {
                "Pairing response must have ${if (legacy) 5 else 6} fields"
            }
            require(NONCE.matches(parts[1])) { "Invalid pairing nonce" }
            require(parts[2].length in 64..1024) { "Invalid controller key" }
            val secret = try {
                Crypto.unBase64(parts[4])
            } catch (_: IllegalArgumentException) {
                throw IllegalArgumentException("Invalid wake secret")
            }
            require(secret.size == WAKE_SECRET_BYTES) { "Wake secret must be 32 bytes" }

            val owner = if (legacy) "" else parts[5].trim()
            val normalizedOwner = if (owner.isEmpty()) {
                ""
            } else {
                SmsWake.normalizeE164(owner)
                    ?: throw IllegalArgumentException("Invalid owner number")
            }

            return ControllerPairingResponse(
                nonce = parts[1],
                publicSpkiBase64 = parts[2],
                label = parts[3].take(64).ifBlank { "controller" },
                wakeSecretBase64 = parts[4],
                ownerE164 = normalizedOwner
            )
        }

        private fun sanitize(value: String): String =
            value.replace('|', '-').replace('\n', ' ').replace('\r', ' ').trim()
    }
}

data class PairingOutcome(
    val controller: ControllerKey,
    val wakeSecret: ByteArray,
    /** The controller's own number, when the code carried one. */
    val ownerE164: String = ""
)

/** Accepts a controller response exactly once, while its offer is still open. */
class PairingCoordinator(private val controllers: AuthorizedControllerStore) {

    fun accept(
        offer: DevicePairingOffer,
        response: ControllerPairingResponse,
        nowEpochSeconds: Long
    ): PairingOutcome {
        require(response.nonce == offer.nonce) { "Pairing response does not match this offer" }
        require(nowEpochSeconds <= offer.expiresAtEpochSeconds) { "Pairing offer expired" }
        val controller = controllers.authorize(
            publicSpkiBase64 = response.publicSpkiBase64,
            label = "${response.label} (${offer.deviceId})",
            nowEpochSeconds = nowEpochSeconds
        )
        val secret = Crypto.unBase64(response.wakeSecretBase64)
        require(secret.size == ControllerPairingResponse.WAKE_SECRET_BYTES) {
            "Wake secret must be 32 bytes"
        }
        return PairingOutcome(controller, secret, response.ownerE164)
    }

    fun createOffer(
        deviceId: String,
        deviceName: String,
        tailnetHost: String,
        nowEpochSeconds: Long,
        lifetimeSeconds: Long = 300
    ): DevicePairingOffer = DevicePairingOffer(
        deviceId = deviceId,
        deviceName = deviceName,
        tailnetHost = tailnetHost,
        nonce = Crypto.base32(Crypto.randomBytes(20)).take(32),
        issuedAtEpochSeconds = nowEpochSeconds,
        expiresAtEpochSeconds = nowEpochSeconds + lifetimeSeconds.coerceIn(30, DevicePairingOffer.MAX_LIFETIME_SECONDS)
    )
}
