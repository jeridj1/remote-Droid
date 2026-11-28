package com.jeridj1.remotedroid.device

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.jeridj1.remotedroid.core.SmsWake
import com.jeridj1.remotedroid.device.pairing.PairingHub
import com.jeridj1.remotedroid.device.root.DeviceSetup
import com.jeridj1.remotedroid.device.root.RootShell
import com.jeridj1.remotedroid.device.session.SessionLauncher
import com.jeridj1.remotedroid.device.wake.WakeState

/**
 * Setup and status screen on ellis. This activity never runs during a session: the session
 * itself is a root script with no UI, no notification and no service.
 */
class MainActivity : Activity() {

    private lateinit var state: WakeState
    private lateinit var statusView: TextView
    private lateinit var logView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        state = WakeState(this)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 48, 48, 48)
            setBackgroundColor(Color.parseColor("#0B0F14"))
        }

        content.addView(title("Remote Droid"))
        content.addView(caption("Companion for the Moto G Pure (ellis)"))

        statusView = TextView(this).apply {
            setTextColor(Color.parseColor("#C9DAE8"))
            textSize = 14f
            setPadding(0, 32, 0, 32)
            typeface = Typeface.MONOSPACE
        }
        content.addView(statusView)

        content.addView(action("Request SMS permission") { requestSmsPermission() })
        content.addView(action("Install root scripts") { installScripts() })
        content.addView(action("Set owner number") { editAllowedSender() })
        content.addView(action("Set tailnet host") { editTailnetHost() })
        content.addView(action("New pairing offer") { createOffer() })
        content.addView(action("Import controller pairing code") { importResponse() })
        content.addView(action("Close remote session") {
            runRoot { SessionLauncher.close() to "session stopped" }
        })
        content.addView(action("Grant camera permission") { requestCameraPermission() })
        content.addView(action("Arm screen capture (consent)") { armScreenCapture() })
        content.addView(action("Stop capture") {
            stopService(Intent(this, com.jeridj1.remotedroid.device.capture.ScreenCaptureService::class.java))
            stopService(Intent(this, com.jeridj1.remotedroid.device.capture.CameraCaptureService::class.java))
            toast("capture services stopped")
        })
        content.addView(action("Refresh") { refresh() })

        content.addView(caption("Session log"))
        logView = TextView(this).apply {
            setTextColor(Color.parseColor("#7F94A6"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(0, 16, 0, 0)
        }
        content.addView(logView)

        setContentView(ScrollView(this).apply { addView(content) })
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        statusView.text = "reading device state..."
        logView.text = ""
        Thread {
            val root = RootShell.isRootAvailable()
            val secret = DeviceSetup.readSecret().isNotEmpty()
            val controller = PairingHub.active(this)
            val session = DeviceSetup.sessionState()
            val log = DeviceSetup.readLog()
            val smsGranted = checkSelfPermission(Manifest.permission.RECEIVE_SMS) ==
                PackageManager.PERMISSION_GRANTED
            val cameraGranted = checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED

            val summary = buildString {
                appendLine("root .......... ${if (root) "Magisk su available" else "NOT available"}")
                appendLine("wake secret ... ${if (secret) "installed (/data/adb/remotedroid/wake.secret)" else "missing"}")
                appendLine("sms permission  ${if (smsGranted) "granted" else "not granted"}")
                appendLine("camera perm ... ${if (cameraGranted) "granted" else "not granted"}")
                appendLine("owner number .. ${state.allowedSenders.joinToString().ifEmpty { "(unset)" }}")
                appendLine("tailnet host .. ${state.tailnetHost.ifEmpty { "(unset)" }}")
                appendLine("device id ..... ${state.deviceId}")
                appendLine("session ....... $session")
                appendLine("last wake ..... ${state.lastEvent}")
                appendLine("wake counter .. ${state.lastAcceptedCounter}")
                append("controller .... ")
                append(controller?.let { "${it.label}\n                ${it.fingerprint}" } ?: "(none paired)")
            }
            runOnUiThread {
                statusView.text = summary
                logView.text = log.ifBlank { "no entries yet" }
            }
        }.start()
    }

    private fun requestCameraPermission() {
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 2)
        } else {
            toast("Camera permission already granted")
        }
    }

    private fun armScreenCapture() {
        startActivity(Intent(this, com.jeridj1.remotedroid.device.capture.ScreenConsentActivity::class.java))
    }

    private fun requestSmsPermission() {
        if (checkSelfPermission(Manifest.permission.RECEIVE_SMS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.RECEIVE_SMS), 1)
        } else {
            toast("SMS permission already granted")
        }
    }

    private fun installScripts() {
        runRoot {
            val result = DeviceSetup.installScripts(this)
            val secret = DeviceSetup.ensureSecret()
            result to "scripts exit ${result.exitCode}; wake secret ${if (secret.isNotEmpty()) "ready" else "FAILED"}"
        }
    }

    private fun editAllowedSender() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            hint = "+15551234567"
            setText(state.allowedSenders.firstOrNull() ?: "")
        }
        AlertDialog.Builder(this)
            .setTitle("Owner number")
            .setMessage("Only this number may wake ellis. The number is part of the signed wake tag.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val normalized = SmsWake.normalizeE164(input.text.toString())
                if (normalized == null) {
                    toast("That is not an E.164 number")
                } else {
                    state.allowedSenders = setOf(normalized)
                    refresh()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun editTailnetHost() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "ellis"
            setText(state.tailnetHost)
        }
        AlertDialog.Builder(this)
            .setTitle("Tailnet host")
            .setMessage("Hostname the controller will dial once the tunnel is up.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                state.tailnetHost = input.text.toString()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun createOffer() {
        try {
            val result = PairingHub.createOffer(this)
            copyToClipboard(result.text)
            AlertDialog.Builder(this)
                .setTitle("Pairing offer (copied)")
                .setMessage(
                    result.text + "\n\nValid for a few minutes, single use.\nFile: ${result.file.absolutePath}" +
                        "\n\nTransfer it to the S23 (adb pull) and import it there."
                )
                .setPositiveButton("Done", null)
                .show()
        } catch (error: Exception) {
            toast(error.message ?: "could not create offer")
        }
        refresh()
    }

    private fun importResponse() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "RD-AUTH-1|..."
        }
        AlertDialog.Builder(this)
            .setTitle("Controller pairing code")
            .setMessage("Paste the RD-AUTH-1 code shown by the controller app.")
            .setView(input)
            .setPositiveButton("Authorize") { _, _ ->
                try {
                    val key = PairingHub.importResponse(this, input.text.toString())
                    toast("paired: ${key.fingerprint}")
                } catch (error: Exception) {
                    toast(error.message ?: "pairing failed")
                }
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun runRoot(action: () -> Pair<com.jeridj1.remotedroid.device.root.ShellResult, String>) {
        statusView.text = "working..."
        Thread {
            val message = try {
                val (result, text) = action()
                "${text}\n${result.output.take(600)}"
            } catch (error: Exception) {
                error.message ?: error.toString()
            }
            runOnUiThread {
                statusView.text = message
                refresh()
            }
        }.start()
    }

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Remote Droid pairing", text))
    }

    private fun toast(message: String) {
        runOnUiThread {
            android.widget.Toast.makeText(this, message, android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun title(text: String) = TextView(this).apply {
        this.text = text
        textSize = 26f
        setTextColor(Color.parseColor("#EAF2F8"))
        typeface = Typeface.DEFAULT_BOLD
    }

    private fun caption(text: String) = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(Color.parseColor("#8FA3B5"))
        setPadding(0, 8, 0, 8)
    }

    private fun action(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }
}
