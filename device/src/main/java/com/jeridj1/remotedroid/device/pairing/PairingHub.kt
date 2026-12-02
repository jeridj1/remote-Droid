package com.jeridj1.remotedroid.device.pairing

import android.content.Context
import android.content.SharedPreferences
import com.jeridj1.remotedroid.core.AuthorizedControllerStore
import com.jeridj1.remotedroid.core.ControllerKey
import com.jeridj1.remotedroid.core.ControllerPairingResponse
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
 * shown on screen and written to a file the owner can `adb pull`; it never goes over a
 * network. The controller answers with its public key and the wake secret bound to that
 * nonce, and only then does this device authorize anything.
 */
object PairingHub {

    private const val PREFS = "remote_droid_pairing"
    private const val PENDING_OFFER = "pending.offer"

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
        file.writeText(text + "\n")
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
        val offer = pendingOffer(context)
            ?: throw IllegalArgumentException("Create a new pairing offer on this phone first")
        val response = ControllerPairingResponse.decode(responseText)
        val outcome = PairingCoordinator(store(context)).accept(offer, response, nowEpochSeconds)

        if (!DeviceSetup.writeSecret(outcome.wakeSecret)) {
            throw IllegalStateException("Could not store the wake secret; is root available?")
        }
        if (!DeviceSetup.writeControllerRecord(outcome.controller)) {
            throw IllegalStateException(
                "Controller key saved in the app, but the root-side copy could not be written. " +
                    "Commands would be refused until this succeeds; run this again."
            )
        }

        prefs(context).edit().remove(PENDING_OFFER).apply()
        WakeState(context).apply {
            resetCounterForNewController()
            recordPaired()
        }
        return outcome.controller
    }

    fun revoke(context: Context) {
        store(context).revoke()
        prefs(context).edit().remove(PENDING_OFFER).apply()
    }

    fun history(context: Context): List<String> = store(context).history()

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
