package com.jeridj1.remotedroid.device.capture

import android.app.Activity
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Bundle
import android.widget.Toast

/**
 * The one visible step in screen sharing, and the reason it is acceptable: MediaProjection
 * consent can only be granted by a person tapping the system dialog.
 *
 * This activity has a translucent theme and draws nothing of its own. It is launched by the
 * controller's `screen.start` request, which is expected to happen while the owner has ellis
 * in hand; the granted token is then handed to [ScreenCaptureService], which keeps it for the
 * rest of the boot.
 */
class ScreenConsentActivity : Activity() {

    private var asked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null && !asked) {
            asked = true
            requestConsent()
        } else {
            finish()
        }
    }

    private fun requestConsent() {
        val manager = getSystemService(MediaProjectionManager::class.java)
        if (manager == null) {
            toast("This device has no MediaProjection service")
            finish()
            return
        }
        try {
            startActivityForResult(manager.createScreenCaptureIntent(), REQUEST_CONSENT)
        } catch (error: Exception) {
            toast("Could not ask for screen consent: ${error.message}")
            finish()
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_CONSENT) return

        if (resultCode == RESULT_OK && data != null) {
            val intent = Intent(this, ScreenCaptureService::class.java).apply {
                action = CapturePaths.ACTION_START
                putExtra(CapturePaths.EXTRA_RESULT_CODE, resultCode)
                putExtra(CapturePaths.EXTRA_RESULT_DATA, data)
            }
            startForegroundService(intent)
            toast("Screen capture armed for this boot")
        } else {
            toast("Screen consent declined")
        }
        finish()
    }

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private companion object {
        const val REQUEST_CONSENT = 41
    }
}
