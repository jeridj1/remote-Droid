package com.jeridj1.remotedroid.controller.session

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.ViewGroup
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.jeridj1.remotedroid.core.CommandResponse
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Shows one still frame at a time, refreshed on a short interval while the dialog is open.
 *
 * Polling is the honest model for this transport: each frame is one signed command over the
 * single-command ADB channel, not a video stream. Closing the dialog stops the loop and asks
 * ellis to stop capturing, so the camera indicator and the screen-cast indicator disappear
 * with it.
 */
class FrameViewer(
    private val activity: Activity,
    private val title: String,
    private val frameOperation: String,
    private val send: (String, (CommandResponse?, String?) -> Unit) -> Unit,
    private val onClosed: () -> Unit
) {

    private val image = ImageView(activity).apply {
        adjustViewBounds = true
        scaleType = ImageView.ScaleType.FIT_CENTER
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
    }

    private val status = TextView(activity).apply {
        textSize = 12f
        setPadding(0, 16, 0, 0)
        text = "requesting a frame…"
    }

    private val dialog = Dialog(activity)
    private val handler = Handler(Looper.getMainLooper())
    private val clock = SimpleDateFormat("HH:mm:ss", Locale.US)
    private var running = false

    fun show() {
        val content = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 24, 24, 24)
            addView(image)
            addView(status)
            addView(Button(activity).apply {
                text = "Close"
                setOnClickListener { dialog.dismiss() }
            })
        }

        dialog.setTitle(title)
        dialog.setContentView(ScrollView(activity).apply { addView(content) })
        dialog.setOnDismissListener { stop() }
        dialog.show()

        running = true
        tick()
    }

    private fun tick() {
        if (!running) return
        send(frameOperation) { response, error ->
            if (!running) return@send
            when {
                response == null -> status.text = "no answer: ${error ?: "channel closed"}"
                response.status != CommandResponse.Status.OK ->
                    status.text = "${response.status.name.lowercase()}: ${response.body.take(400)}"
                else -> {
                    val bitmap = decode(response.body)
                    if (bitmap == null) {
                        status.text = "could not decode that frame"
                    } else {
                        image.setImageBitmap(bitmap)
                        status.text = "frame at ${clock.format(Date())} · ${response.body.length / 1024} KiB"
                    }
                }
            }
            handler.postDelayed({ tick() }, INTERVAL_MS)
        }
    }

    private fun decode(body: String): Bitmap? = try {
        val bytes = Base64.decode(body, Base64.DEFAULT)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (_: Exception) {
        null
    }

    private fun stop() {
        if (!running) return
        running = false
        handler.removeCallbacksAndMessages(null)
        image.setImageDrawable(null)
        onClosed()
    }

    private companion object {
        const val INTERVAL_MS = 1_500L
    }
}
