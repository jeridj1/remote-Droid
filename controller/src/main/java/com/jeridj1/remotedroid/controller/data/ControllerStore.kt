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

    fun rememberPairing(offer: DevicePairingOffer, devicePhone: String, ownerPhone: String, secretBase64: String) {
        deviceId = offer.deviceId
        tailnetHost = offer.tailnetHost
        devicePhoneNumber = devicePhone
        ownerPhoneNumber = ownerPhone
        wakeSecretBase64 = secretBase64
        wakeCounter = 0
        pendingOffer = ""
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
    }
}
