package com.jeridj1.remotedroid.device.wake

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.jeridj1.remotedroid.core.SmsWake
import com.jeridj1.remotedroid.core.WakeDecision
import com.jeridj1.remotedroid.device.root.DeviceSetup
import com.jeridj1.remotedroid.device.session.SessionLauncher

/**
 * The only entry point into a remote session.
 *
 * Behaviour, in order:
 *  1. Anything that does not start with the wake prefix is left completely alone. The
 *     receiver does not read, log, store or forward ordinary messages.
 *  2. A wake-shaped message is verified against the owner's number, the monotonic counter
 *     and the HMAC tag before anything happens.
 *  3. Only a message that verified is aborted, and only when this app is the default SMS app
 *     (SMS_DELIVER). A non-default app cannot abort SMS_RECEIVED; in that case the message
 *     simply appears in the normal thread, which is the safe failure mode rather than a
 *     reason to take over the family's messaging app silently.
 */
class SmsWakeReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        val deliverAction = Telephony.Sms.Intents.SMS_DELIVER_ACTION
        val receivedAction = Telephony.Sms.Intents.SMS_RECEIVED_ACTION
        if (action != deliverAction && action != receivedAction) return

        val parts = Telephony.Sms.Intents.getMessagesFromIntent(intent) ?: return
        if (parts.isEmpty()) return

        val body = parts.joinToString(separator = "") { it.displayMessageBody ?: "" }
        if (!SmsWake.looksLikeWake(body)) return

        val sender = parts.first().displayOriginatingAddress
        val appContext = context.applicationContext
        val pendingResult = goAsync()

        Thread {
            try {
                val state = WakeState(appContext)
                val secret = DeviceSetup.readSecret()
                when (val decision = SmsWake.verify(
                    wakeSecret = secret,
                    allowedSenders = state.allowedSenders,
                    sender = sender,
                    body = body,
                    lastAcceptedCounter = state.lastAcceptedCounter
                )) {
                    is WakeDecision.Accepted -> {
                        if (action == deliverAction) {
                            // Only reachable while this app holds the SMS role.
                            abortBroadcast()
                        }
                        SessionLauncher.wake(appContext, decision.counter)
                    }

                    is WakeDecision.Ignored -> state.recordIgnored(decision.reason.name, sender)
                }
            } catch (_: Exception) {
                // A failed wake must never crash the receiver or leave state half-updated.
            } finally {
                pendingResult.finish()
            }
        }.start()
    }
}
