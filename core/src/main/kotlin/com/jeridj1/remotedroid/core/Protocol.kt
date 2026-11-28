package com.jeridj1.remotedroid.core

import java.util.UUID

/**
 * A single authenticated command from an authorized controller to the device.
 *
 * The envelope is signed by the controller's P-256 key over [canonicalBytes]. Session ID
 * and signer fingerprint are part of the signed bytes, so a command cannot be lifted out
 * of one session and replayed into another, and cannot be re-signed by a different key.
 *
 * The wire format is line based and dependency free (no JSON) so that both apps and the
 * JVM unit tests see byte-identical canonical input.
 */
data class CommandEnvelope(
    val protocolVersion: Int = CURRENT_PROTOCOL_VERSION,
    val requestId: String = UUID.randomUUID().toString(),
    val sessionId: String,
    val signerFingerprint: String,
    val issuedAtEpochSeconds: Long,
    val expiresAtEpochSeconds: Long,
    val operation: String,
    val arguments: Map<String, String> = emptyMap(),
    val signatureBase64: String = ""
) {

    /** Exactly the bytes covered by the signature. */
    fun canonicalBytes(): ByteArray = signedText().toByteArray(Charsets.UTF_8)

    fun signedText(): String = buildString {
        append(WIRE_PREFIX).append('\n')
        append(requestId).append('\n')
        append(sessionId).append('\n')
        append(signerFingerprint).append('\n')
        append(issuedAtEpochSeconds).append('\n')
        append(expiresAtEpochSeconds).append('\n')
        append(operation).append('\n')
        for ((key, value) in arguments.toSortedMap()) {
            append(key).append('=').append(value).append('\n')
        }
    }

    fun encode(): String = signedText() + SIGNATURE_MARKER + "\n" + signatureBase64 + "\n"

    fun signWith(privatePkcs8: ByteArray): CommandEnvelope =
        copy(signatureBase64 = Crypto.base64(Crypto.sign(privatePkcs8, canonicalBytes())))

    fun verifySignature(publicSpki: ByteArray): Boolean {
        if (signatureBase64.isEmpty()) return false
        val signature = try {
            Crypto.unBase64(signatureBase64)
        } catch (_: IllegalArgumentException) {
            return false
        }
        return Crypto.verify(publicSpki, canonicalBytes(), signature)
    }

    /** Structural checks only. Authorization (signature, signer, replay) is separate. */
    fun validate(nowEpochSeconds: Long): ValidationResult {
        if (protocolVersion != CURRENT_PROTOCOL_VERSION) return ValidationResult.Invalid("Unsupported protocol version")
        if (!REQUEST_ID_PATTERN.matches(requestId)) return ValidationResult.Invalid("Invalid request ID")
        if (!SESSION_ID_PATTERN.matches(sessionId)) return ValidationResult.Invalid("Invalid session ID")
        if (!FINGERPRINT_PATTERN.matches(signerFingerprint)) return ValidationResult.Invalid("Invalid signer fingerprint")
        if (operation !in AllowedOperations.all) return ValidationResult.Invalid("Operation is not allowlisted")
        if (issuedAtEpochSeconds > nowEpochSeconds + MAX_CLOCK_SKEW_SECONDS) return ValidationResult.Invalid("Request is from the future")
        if (expiresAtEpochSeconds <= nowEpochSeconds) return ValidationResult.Invalid("Request expired")
        if (expiresAtEpochSeconds <= issuedAtEpochSeconds) return ValidationResult.Invalid("Invalid expiry")
        if (expiresAtEpochSeconds - issuedAtEpochSeconds > MAX_REQUEST_LIFETIME_SECONDS) {
            return ValidationResult.Invalid("Request lifetime too long")
        }
        if (arguments.size > MAX_ARGUMENTS) return ValidationResult.Invalid("Too many arguments")
        for ((key, value) in arguments) {
            if (!ARGUMENT_KEY_PATTERN.matches(key)) return ValidationResult.Invalid("Invalid argument name")
            if (value.length > MAX_ARGUMENT_LENGTH) return ValidationResult.Invalid("Argument too large")
            if (value.contains('\n') || value.contains('\r')) return ValidationResult.Invalid("Argument contains a line break")
        }
        return ValidationResult.Valid
    }

    companion object {
        const val CURRENT_PROTOCOL_VERSION = 1
        const val MAX_CLOCK_SKEW_SECONDS = 60L
        const val MAX_REQUEST_LIFETIME_SECONDS = 120L
        const val MAX_ARGUMENTS = 16
        const val MAX_ARGUMENT_LENGTH = 2048
        const val MAX_WIRE_LENGTH = 16_384

        const val WIRE_PREFIX = "RD-CMD-1"
        private const val SIGNATURE_MARKER = "--SIG--"

        private val REQUEST_ID_PATTERN = Regex("^[A-Za-z0-9-]{16,64}$")
        private val SESSION_ID_PATTERN = Regex("^[A-Za-z0-9_-]{16,64}$")
        private val FINGERPRINT_PATTERN = Regex("^SHA256:[A-Z2-7]{4}(-[A-Z2-7]{4}){7}$")
        private val ARGUMENT_KEY_PATTERN = Regex("^[a-z][a-z0-9._]{0,63}$")

        fun decode(raw: String): CommandEnvelope {
            require(raw.length <= MAX_WIRE_LENGTH) { "Message too large" }
            val normalized = raw.replace("\r\n", "\n").trim()
            val markerIndex = normalized.indexOf("\n$SIGNATURE_MARKER\n")
            require(markerIndex > 0) { "Missing signature block" }
            val lines = normalized.substring(0, markerIndex).split('\n')
            val signature = normalized.substring(markerIndex + SIGNATURE_MARKER.length + 2).trim()
            require(lines.size >= 7) { "Malformed envelope" }
            require(lines[0] == WIRE_PREFIX) { "Unsupported wire prefix" }

            val arguments = buildMap {
                for (line in lines.drop(7)) {
                    if (line.isEmpty()) continue
                    val separator = line.indexOf('=')
                    require(separator > 0) { "Malformed argument" }
                    put(line.substring(0, separator), line.substring(separator + 1))
                }
            }

            return CommandEnvelope(
                protocolVersion = CURRENT_PROTOCOL_VERSION,
                requestId = lines[1],
                sessionId = lines[2],
                signerFingerprint = lines[3],
                issuedAtEpochSeconds = lines[4].toLongOrNull() ?: throw IllegalArgumentException("Bad issuedAt"),
                expiresAtEpochSeconds = lines[5].toLongOrNull() ?: throw IllegalArgumentException("Bad expiresAt"),
                operation = lines[6],
                arguments = arguments,
                signatureBase64 = signature
            )
        }
    }
}

sealed interface ValidationResult {
    data object Valid : ValidationResult
    data class Invalid(val reason: String) : ValidationResult
}

enum class RejectionCode {
    MALFORMED,
    EXPIRED,
    UNKNOWN_OPERATION,
    NO_AUTHORIZED_CONTROLLER,
    UNAUTHORIZED_SIGNER,
    BAD_SIGNATURE,
    REPLAYED
}

sealed interface AuthorizationResult {
    data object Authorized : AuthorizationResult
    data class Rejected(val code: RejectionCode, val detail: String) : AuthorizationResult
}

/**
 * Named operations only. There is deliberately no generic "run shell" operation: the
 * privileged helper exposes a fixed verb list, and each verb validates its own arguments.
 */
object AllowedOperations {
    const val DEVICE_STATUS = "device.status"
    const val NETWORK_STATUS = "network.status"
    const val NETWORK_CONNECT = "network.connect"
    const val NETWORK_DISCONNECT = "network.disconnect"
    const val APPS_LIST = "apps.list"
    const val APPS_STOP = "apps.stop"
    const val FILES_LIST = "files.list"
    const val FILES_PULL = "files.pull"
    const val FILES_PUSH = "files.push"
    const val ADB_ENABLE = "adb.enable"
    const val ADB_DISABLE = "adb.disable"
    const val SCREEN_START = "screen.start"
    const val SCREEN_FRAME = "screen.frame"
    const val SCREEN_STOP = "screen.stop"
    const val CAMERA_START = "camera.start"
    const val CAMERA_FRAME = "camera.frame"
    const val CAMERA_STOP = "camera.stop"
    const val HARDWARE_USB_LIST = "hardware.usb.list"
    const val SESSION_CLOSE = "session.close"

    val all = setOf(
        DEVICE_STATUS,
        NETWORK_STATUS,
        NETWORK_CONNECT,
        NETWORK_DISCONNECT,
        APPS_LIST,
        APPS_STOP,
        FILES_LIST,
        FILES_PULL,
        FILES_PUSH,
        ADB_ENABLE,
        ADB_DISABLE,
        SCREEN_START,
        SCREEN_FRAME,
        SCREEN_STOP,
        CAMERA_START,
        CAMERA_FRAME,
        CAMERA_STOP,
        HARDWARE_USB_LIST,
        SESSION_CLOSE
    )
}

/**
 * Gatekeeper the device runs before any privileged work happens.
 *
 * Order matters: structure, then signer identity, then signature, then replay. Replay is
 * only recorded after the signature verifies so that an unauthenticated attacker cannot
 * burn request IDs and lock the owner out.
 */
class CommandAuthenticator(
    private val controllers: AuthorizedControllerStore,
    private val replayGuard: RequestReplayGuard = ReplayGuard()
) {
    fun authorize(envelope: CommandEnvelope, nowEpochSeconds: Long): AuthorizationResult {
        when (val validation = envelope.validate(nowEpochSeconds)) {
            is ValidationResult.Invalid -> return AuthorizationResult.Rejected(RejectionCode.MALFORMED, validation.reason)
            ValidationResult.Valid -> Unit
        }

        val active = controllers.active()
            ?: return AuthorizationResult.Rejected(RejectionCode.NO_AUTHORIZED_CONTROLLER, "No controller is paired")
        if (active.fingerprint != envelope.signerFingerprint) {
            return AuthorizationResult.Rejected(RejectionCode.UNAUTHORIZED_SIGNER, "Signer is not the active controller")
        }

        val publicSpki = try {
            Crypto.unBase64(active.publicSpkiBase64)
        } catch (_: IllegalArgumentException) {
            return AuthorizationResult.Rejected(RejectionCode.UNAUTHORIZED_SIGNER, "Stored controller key is unreadable")
        }

        if (!envelope.verifySignature(publicSpki)) {
            return AuthorizationResult.Rejected(RejectionCode.BAD_SIGNATURE, "Signature did not verify")
        }
        if (!replayGuard.accept(envelope.requestId)) {
            return AuthorizationResult.Rejected(RejectionCode.REPLAYED, "Request ID was already used")
        }
        return AuthorizationResult.Authorized
    }
}

/** Anything that can remember which request IDs were already used. */
interface RequestReplayGuard {
    fun accept(requestId: String): Boolean
}

/**
 * Bounded, in-memory replay guard for request IDs.
 *
 * The device runner is a short-lived process (one per command), so it uses a file-backed
 * guard instead; this one is for tests and for anything that keeps a single process alive.
 */
class ReplayGuard(private val capacity: Int = 512) : RequestReplayGuard {
    private val seen = LinkedHashSet<String>()

    @Synchronized
    override fun accept(requestId: String): Boolean {
        if (!seen.add(requestId)) return false
        while (seen.size > capacity) {
            val oldest = seen.iterator()
            oldest.next()
            oldest.remove()
        }
        return true
    }

    @Synchronized
    fun size(): Int = seen.size
}
