package com.jeridj1.remotedroid.device.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import com.jeridj1.remotedroid.device.R

/**
 * The mandatory ongoing notification for a capture service.
 *
 * This is Android's own requirement for `mediaProjection` and `camera` foreground services.
 * Remote Droid does not hide it, shrink it, replace it with a silent channel or try to work
 * around the privacy indicators — the owner accepted them as the cost of capture.
 */
object CaptureNotification {

    private const val CHANNEL = "remote_droid_capture"

    fun build(context: Context, id: Int, title: String, text: String): Notification {
        val manager = context.getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Remote Droid capture", NotificationManager.IMPORTANCE_LOW)
                    .apply { setShowBadge(false) }
            )
        }
        val notification = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_capture)
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setShowWhen(false)
            .build()
        manager.notify(id, notification)
        return notification
    }
}
