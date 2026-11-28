package com.jeridj1.remotedroid.controller.wake

import android.content.Context
import android.telephony.SmsManager

/** Sends the single wake message. This is the only network-ish thing the app does up front. */
class SmsWaker(private val context: Context) {

    fun send(destinationE164: String, body: String): Result<Unit> = try {
        val manager = context.getSystemService(SmsManager::class.java)
            ?: return Result.failure(IllegalStateException("SMS is not available on this device"))
        manager.sendTextMessage(destinationE164, null, body, null, null)
        Result.success(Unit)
    } catch (error: Exception) {
        Result.failure(error)
    }
}
