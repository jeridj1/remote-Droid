package com.jeridj1.remotedroid.controller.data

import android.content.Context
import com.jeridj1.remotedroid.core.Crypto
import com.jeridj1.remotedroid.core.DevicePairingOffer

/**
 * Controller-side pairing record. The wake secret is only ever created here during pairing
 * and carried to ellis by the out-of-band file exchange; it is never sent over a network.
 */
class ControllerStore(context: Context) {

    private val prefs = context.applicationContext
        .getSharedPreferences("remote_droid_controller", Context.MODE_PRIVATE)

    var deviceId: String
        get() = prefs.getString(KEY_DEVICE_ID, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DEVICE_ID, value).apply()

    var tailnetHost: String
        get() = prefs.getString(KEY_TAILNET_HOST, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TAILNET_HOST, value).apply()

    /** ellis's number: where the wake SMS goes. */
    var devicePhoneNumber: String
        get() = prefs.getString(KEY_DEVICE_PHONE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_DEVICE_PHONE, value).apply()

    /** The S23's own number: bound into every wake tag. */
    var ownerPhoneNumber: String
        get() = prefs.getString(KEY_OWNER_PHONE, "") ?: ""
        set(value) = prefs.edit().putString(KEY_OWNER_PHONE, value).apply()

    private var wakeSecretBase64: String
        get() = prefs.getString(KEY_WAKE_SECRET, "") ?: ""
        set(value) = prefs.edit().putString(KEY_WAKE_SECRET, value).apply()

    /** Eight characters derived from the wake secret; ellis shows the same ones. */
    var pairingTag: String
        get() = prefs.getString(KEY_PAIRING_TAG, "") ?: ""
        private set(value) = prefs.edit().putString(KEY_PAIRING_TAG, value).apply()

    /**
     * True only once ellis has been seen holding this phone's tag. Until then the pairing is a
     * proposal this phone made, not something ellis agreed to, and a wake would be refused.
     */
    var tagConfirmed: Boolean
        get() = prefs.getBoolean(KEY_TAG_CONFIRMED, false)
        private set(value) = prefs.edit().putBoolean(KEY_TAG_CONFIRMED, value).apply()

    var wakeCounter: Long
        get() = prefs.getLong(KEY_COUNTER, 0L)
        private set(value) = prefs.edit().putLong(KEY_COUNTER, value).apply()

    var pendingOffer: String
        get() = prefs.getString(KEY_PENDING_OFFER, "") ?: ""
        set(value) = prefs.edit().putString(KEY_PENDING_OFFER, value).apply()

    /** Proposed session identifier, signed into every command this app issues. */
    var sessionId: String
        get() = prefs.getString(KEY_SESSION_ID, "") ?: ""
        private set(value) = prefs.edit().putString(KEY_SESSION_ID, value).apply()

    val isPaired: Boolean
        get() = wakeSecretBase64.isNotEmpty() &&
            devicePhoneNumber.isNotEmpty() &&
            ownerPhoneNumber.isNotEmpty() &&
            tailnetHost.isNotEmpty()

    fun wakeSecret(): ByteArray = try {
        Crypto.unBase64(wakeSecretBase64)
    } catch (_: IllegalArgumentException) {
        ByteArray(0)
    }

    /**
     * The wake secret this phone already holds for [deviceId], so pairing again re-sends the
     * same secret instead of minting a new one. That is what keeps the wake tag stable across
     * retries: any code this phone produces can be re-imported on ellis and still match.
     */
    fun wakeSecretFor(deviceId: String): String? =
        if (deviceId.isNotEmpty() && deviceId == this.deviceId && wakeSecretBase64.isNotEmpty()) {
            wakeSecretBase64
        } else {
            null
        }

    fun rememberPairing(
        offer: DevicePairingOffer,
        devicePhone: String,
        ownerPhone: String,
        secretBase64: String,
        tag: String
    ) {
        deviceId = offer.deviceId
        tailnetHost = offer.tailnetHost
        devicePhoneNumber = devicePhone
        ownerPhoneNumber = ownerPhone
        wakeSecretBase64 = secretBase64
        wakeCounter = 0
        pendingOffer = ""
        pairingTag = tag
        tagConfirmed = false
    }

    /** Records that ellis showed this phone's tag, which is the end of pairing. */
    fun confirmTag(tag: String): Boolean {
        val typed = tag.trim().uppercase()
        if (pairingTag.isEmpty() || typed != pairingTag) return false
        tagConfirmed = true
        return true
    }

    /** Reserves the next counter value before the SMS is handed to the radio. */
    fun nextCounter(): Long {
        val next = wakeCounter + 1
        wakeCounter = next
        return next
    }

    fun clearSession() {
        sessionId = ""
    }

    fun startSession(): String {
        val id = Crypto.base32(Crypto.randomBytes(20)).take(32).lowercase()
        sessionId = id
        return id
    }

    fun forget() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_TAILNET_HOST = "tailnet_host"
        const val KEY_DEVICE_PHONE = "device_phone"
        const val KEY_OWNER_PHONE = "owner_phone"
        const val KEY_WAKE_SECRET = "wake_secret"
        const val KEY_COUNTER = "wake_counter"
        const val KEY_PENDING_OFFER = "pending_offer"
        const val KEY_SESSION_ID = "session_id"
        const val KEY_PAIRING_TAG = "pairing_tag"
        const val KEY_TAG_CONFIRMED = "tag_confirmed"
    }
}
