package com.jeridj1.remotedroid.device.wake

import android.content.Context
import android.provider.Settings
import com.jeridj1.remotedroid.core.SmsWake
import com.jeridj1.remotedroid.core.WakeIgnoreReason

/**
 * Non-secret wake bookkeeping: the monotonic counter, the owner's allowlisted numbers and
 * the last event string shown on the status screen. The wake secret itself never lives here;
 * it stays in the root-only file managed by [com.jeridj1.remotedroid.device.root.DeviceSetup].
 */
class WakeState(context: Context) {

    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences("remote_droid_wake", Context.MODE_PRIVATE)

    var deviceId: String
        get() {
            prefs.getString(KEY_DEVICE_ID, null)?.let { return it }
            val androidId = Settings.Secure.getString(
                appContext.contentResolver,
                Settings.Secure.ANDROID_ID
            ) ?: "000000"
            val generated = "ellis-" + androidId.takeLast(6).lowercase()
            prefs.edit().putString(KEY_DEVICE_ID, generated).apply()
            return generated
        }
        set(value) = prefs.edit().putString(KEY_DEVICE_ID, value).apply()

    /**
     * Address the controller dials, advertised in pairing offers. Normally filled in for the
     * owner: the tailnet address from the one-time Tailscale sign-in, or the USB cable's
     * address when the session was started with the cable link.
     */
    var tailnetHost: String
        get() = prefs.getString(KEY_TAILNET_HOST, "") ?: ""
        set(value) = prefs.edit().putString(KEY_TAILNET_HOST, value.trim()).apply()

    /** Node name this phone registers with on the tailnet, e.g. "ellis". */
    var nodeHostname: String
        get() = prefs.getString(KEY_NODE_NAME, "ellis") ?: "ellis"
        set(value) = prefs.edit().putString(KEY_NODE_NAME, value.trim().lowercase()).apply()

    var allowedSenders: Set<String>
        get() = prefs.getStringSet(KEY_SENDERS, emptySet())?.toSet().orEmpty()
        set(value) = prefs.edit().putStringSet(KEY_SENDERS, value).apply()

    var lastAcceptedCounter: Long
        get() = prefs.getLong(KEY_COUNTER, 0L)
        private set(value) = prefs.edit().putLong(KEY_COUNTER, value).apply()

    var lastEvent: String
        get() = prefs.getString(KEY_LAST_EVENT, "no wake yet") ?: "no wake yet"
        private set(value) = prefs.edit().putString(KEY_LAST_EVENT, value).apply()

    var lastIgnoredReason: String?
        get() = prefs.getString(KEY_LAST_IGNORED, null)
        private set(value) = prefs.edit().putString(KEY_LAST_IGNORED, value).apply()

    /**
     * The last Tailscale install attempt, verbatim, so the reason survives the screen being
     * redrawn: the progress text used to be the only record of a failure and it vanished on
     * the next refresh.
     */
    var lastInstall: String
        get() = prefs.getString(KEY_LAST_INSTALL, "") ?: ""
        private set(value) = prefs.edit().putString(KEY_LAST_INSTALL, value).apply()

    fun recordInstall(ok: Boolean, message: String) {
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.US)
            .format(java.util.Date())
        val flat = message.replace('\n', ' ').trim()
        lastInstall = "$stamp ${if (ok) "ok" else "FAILED"} — $flat"
    }

    fun recordAccepted(counter: Long) {
        lastAcceptedCounter = counter
        lastEvent = "wake #$counter accepted"
    }

    fun recordIgnored(reason: String, sender: String? = null) {
        lastIgnoredReason = reason
        val parsed = try {
            WakeIgnoreReason.valueOf(reason)
        } catch (_: IllegalArgumentException) {
            null
        }
        lastEvent = "wake ignored: " + describe(parsed, reason, sender)
    }

    /**
     * Plain-language version of the rejection, because the reason code alone sent the owner
     * looking for a "passcode" that does not exist. NO_SECRET and BAD_PASSCODE mean different
     * things and have different fixes.
     */
    private fun describe(reason: WakeIgnoreReason?, raw: String, sender: String?): String = when (reason) {
        WakeIgnoreReason.NOT_A_WAKE -> "ordinary SMS"
        WakeIgnoreReason.MALFORMED -> "wake text malformed"
        WakeIgnoreReason.UNAUTHORIZED_SENDER -> "unknown sender ${SmsWake.maskSender(sender)}"
        WakeIgnoreReason.REPLAYED -> "counter already used (replayed)"
        WakeIgnoreReason.NO_SECRET -> "no wake secret on this phone — pair again"
        WakeIgnoreReason.BAD_PASSCODE ->
            "tag mismatch — the two phones hold different secrets; pair again"
        null -> raw
    }

    /** Called during pairing: a replacement controller starts its own counter sequence. */
    fun resetCounterForNewController() {
        lastAcceptedCounter = 0
        lastEvent = "controller re-paired, counter reset"
    }

    /** Clears an old rejection once pairing succeeds, so the screen shows the current state. */
    fun recordPaired() {
        lastIgnoredReason = null
        lastEvent = "paired — waiting for the first wake"
    }

    private companion object {
        const val KEY_DEVICE_ID = "device_id"
        const val KEY_SENDERS = "allowed_senders"
        const val KEY_TAILNET_HOST = "tailnet_host"
        const val KEY_NODE_NAME = "node_name"
        const val KEY_COUNTER = "last_accepted_counter"
        const val KEY_LAST_EVENT = "last_event"
        const val KEY_LAST_IGNORED = "last_ignored"
        const val KEY_LAST_INSTALL = "last_install"
    }
}
