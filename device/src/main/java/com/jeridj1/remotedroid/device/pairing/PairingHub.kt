package com.jeridj1.remotedroid.device.pairing

import android.content.Context
import android.content.SharedPreferences
import com.jeridj1.remotedroid.core.AuthorizedControllerStore
import com.jeridj1.remotedroid.core.ControllerKey
import com.jeridj1.remotedroid.core.ControllerPairingResponse
import com.jeridj1.remotedroid.core.Crypto
import com.jeridj1.remotedroid.core.DevicePairingOffer
import com.jeridj1.remotedroid.core.KeyValueStore
import com.jeridj1.remotedroid.core.PairingCoordinator
import com.jeridj1.remotedroid.device.root.DeviceSetup
import com.jeridj1.remotedroid.device.wake.WakeState
import java.io.File

private class PrefsKeyValueStore(private val prefs: SharedPreferences) : KeyValueStore {
    override fun read(key: String): String? = prefs.getString(key, null)
    override fun write(key: String, value: String?) {
        prefs.edit().apply {
            if (value == null) remove(key) else putString(key, value)
        }.apply()
    }
}

data class PairingOfferResult(val offer: DevicePairingOffer, val text: String, val file: File)

/**
 * Out-of-band pairing on the device side.
 *
 * The offer is a short text block (identity, tailnet host, single-use nonce, expiry). It is
 * shown on screen, written to a file the owner can read, and answered over the one-tap link in
 * [PairingLinkServer]; it never goes over a network service. The controller answers with its
 * public key and the wake secret bound to that nonce, and only then does this device authorize
 * anything.
 *
 * Re-sending the same answer is deliberately allowed while its offer is still fresh: pressing
 * "Authorize" twice, or a Wi-Fi answer that arrives after the owner already pasted the code,
 * must not be able to leave the two phones holding different secrets. A *different* answer for
 * an offer that was already used is refused, so a captured code cannot be swapped for another.
 */
object PairingHub {

    private const val PREFS = "remote_droid_pairing"
    private const val PENDING_OFFER = "pending.offer"
    private const val ACCEPTED_NONCE = "accepted.nonce"
    private const val ACCEPTED_SECRET = "accepted.secret"

    fun store(context: Context): AuthorizedControllerStore =
        AuthorizedControllerStore(PrefsKeyValueStore(prefs(context)))

    fun active(context: Context): ControllerKey? = store(context).active()

    fun createOffer(context: Context, nowEpochSeconds: Long = System.currentTimeMillis() / 1000): PairingOfferResult {
        val state = WakeState(context)
        val host = state.tailnetHost.ifBlank { "ellis" }
        val offer = PairingCoordinator(store(context)).createOffer(
            deviceId = state.deviceId,
            deviceName = "Moto G Pure",
            tailnetHost = host,
            nowEpochSeconds = nowEpochSeconds
        )
        val text = offer.encode()
        prefs(context).edit().putString(PENDING_OFFER, text).apply()

        val file = File(context.getExternalFilesDir(null) ?: context.filesDir, "pairing-offer.txt")
        runCatching { file.writeText(text + "\n") }
        return PairingOfferResult(offer, text, file)
    }

    fun pendingOffer(context: Context): DevicePairingOffer? {
        val text = prefs(context).getString(PENDING_OFFER, null) ?: return null
        return try {
            DevicePairingOffer.decode(text)
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Installs the controller key and the wake secret it chose. A replacement controller
     * replaces the only active key and restarts the wake counter sequence.
     */
    fun importResponse(
        context: Context,
        responseText: String,
        nowEpochSeconds: Long = System.currentTimeMillis() / 1000
    ): ControllerKey {
        val response = ControllerPairingResponse.decode(responseText)
        val stored = prefs(context)
        val pending = pendingOffer(context)
        val repeat = stored.getString(ACCEPTED_NONCE, null) == response.nonce &&
            stored.getString(ACCEPTED_SECRET, null) == response.wakeSecretBase64

        val priorFingerprint = active(context)?.fingerprint

        val controller: ControllerKey
        val secret: ByteArray
        if (repeat) {
            // The very same answer ellis already installed; applying it again changes nothing.
            controller = active(context) ?: throw IllegalArgumentException(
                "The saved controller is gone from this phone; create a new pairing offer"
            )
            secret = Crypto.unBase64(response.wakeSecretBase64)
        } else if (pending == null) {
            throw IllegalArgumentException(
                "Create a new pairing offer on this phone first, then paste the code that offer produced"
            )
        } else {
            val outcome = PairingCoordinator(store(context)).accept(pending, response, nowEpochSeconds)
            controller = outcome.controller
            secret = outcome.wakeSecret
        }

        if (!DeviceSetup.writeSecret(secret)) {
            throw IllegalStateException("Could not store the wake secret; is root available?")
        }
        if (!DeviceSetup.writeControllerRecord(controller)) {
            throw IllegalStateException(
                "Controller key saved in the app, but the root-side copy could not be written. " +
                    "Commands would be refused until this succeeds; run this again."
            )
        }

        val wake = WakeState(context)
        if (response.ownerE164.isNotEmpty()) wake.allowedSenders = setOf(response.ownerE164)

        stored.edit()
            .putString(ACCEPTED_NONCE, response.nonce)
            .putString(ACCEPTED_SECRET, response.wakeSecretBase64)
            .remove(PENDING_OFFER)
            .apply()

        if (priorFingerprint != controller.fingerprint) wake.resetCounterForNewController()
        wake.recordPaired()
        return controller
    }

    fun revoke(context: Context) {
        store(context).revoke()
        prefs(context).edit().remove(PENDING_OFFER).apply()
    }

    fun history(context: Context): List<String> = store(context).history()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
