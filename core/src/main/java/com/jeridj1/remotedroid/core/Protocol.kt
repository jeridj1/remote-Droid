package com.jeridj1.remotedroid.core

import org.json.JSONObject
import java.util.UUID

/**
 * Versioned, bounded message envelope shared by controller and device.
 * This is a serialization model, not a transport or authentication mechanism.
 */
data class CommandEnvelope(
    val protocolVersion: Int = CURRENT_PROTOCOL_VERSION,
    val requestId: String = UUID.randomUUID().toString(),
    val issuedAtEpochSeconds: Long,
    val expiresAtEpochSeconds: Long,
    val operation: String,
    val arguments: Map<String, String> = emptyMap()
) {
    fun validate(nowEpochSeconds: Long): ValidationResult {
        if (protocolVersion != CURRENT_PROTOCOL_VERSION) return ValidationResult.Invalid("Unsupported protocol version")
        if (requestId.length !in 16..64) return ValidationResult.Invalid("Invalid request ID")
        if (operation !in AllowedOperations.all) return ValidationResult.Invalid("Operation is not allowlisted")
        if (issuedAtEpochSeconds > nowEpochSeconds + MAX_CLOCK_SKEW_SECONDS) return ValidationResult.Invalid("Request is from the future")
        if (expiresAtEpochSeconds <= nowEpochSeconds) return ValidationResult.Invalid("Request expired")
        if (expiresAtEpochSeconds <= issuedAtEpochSeconds) return ValidationResult.Invalid("Invalid expiry")
        if (expiresAtEpochSeconds - issuedAtEpochSeconds > MAX_REQUEST_LIFETIME_SECONDS) return ValidationResult.Invalid("Request lifetime too long")
        if (arguments.size > MAX_ARGUMENTS) return ValidationResult.Invalid("Too many arguments")
        if (arguments.any { (key, value) -> key.length > 64 || value.length > MAX_ARGUMENT_LENGTH }) {
            return ValidationResult.Invalid("Argument too large")
        }
        return ValidationResult.Valid
    }

    fun toJson(): String = JSONObject().apply {
        put("version", protocolVersion)
        put("requestId", requestId)
        put("issuedAt", issuedAtEpochSeconds)
        put("expiresAt", expiresAtEpochSeconds)
        put("operation", operation)
        put("arguments", JSONObject(arguments))
    }.toString()

    companion object {
        const val CURRENT_PROTOCOL_VERSION = 1
        const val MAX_CLOCK_SKEW_SECONDS = 60L
        const val MAX_REQUEST_LIFETIME_SECONDS = 120L
        const val MAX_ARGUMENTS = 16
        const val MAX_ARGUMENT_LENGTH = 2048

        fun fromJson(raw: String): CommandEnvelope {
            require(raw.length <= 16_384) { "Message too large" }
            val obj = JSONObject(raw)
            val argsObject = obj.optJSONObject("arguments") ?: JSONObject()
            val args = buildMap {
                val keys = argsObject.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    put(key, argsObject.optString(key))
                }
            }
            return CommandEnvelope(
                protocolVersion = obj.getInt("version"),
                requestId = obj.getString("requestId"),
                issuedAtEpochSeconds = obj.getLong("issuedAt"),
                expiresAtEpochSeconds = obj.getLong("expiresAt"),
                operation = obj.getString("operation"),
                arguments = args
            )
        }
    }
}

sealed interface ValidationResult {
    data object Valid : ValidationResult
    data class Invalid(val reason: String) : ValidationResult
}

/** Named operations only. No arbitrary remote shell command is exposed by this protocol. */
object AllowedOperations {
    val all = setOf(
        "device.status",
        "network.status",
        "network.connect",
        "network.disconnect",
        "apps.list",
        "files.list",
        "session.close"
    )
}

/** In-memory replay guard. Persisted replay protection will be added with the authenticated session store. */
class ReplayGuard(private val capacity: Int = 512) {
    private val seen = LinkedHashSet<String>()

    @Synchronized
    fun accept(requestId: String): Boolean {
        if (requestId in seen) return false
        seen.add(requestId)
        while (seen.size > capacity) seen.remove(seen.first())
        return true
    }
}
