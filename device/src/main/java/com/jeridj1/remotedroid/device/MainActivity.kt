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
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.jeridj1.remotedroid.core.SmsWake
import com.jeridj1.remotedroid.device.pairing.PairingHub
import com.jeridj1.remotedroid.device.pairing.PairingLinkServer
import com.jeridj1.remotedroid.device.root.DeviceSetup
import com.jeridj1.remotedroid.device.root.RootShell
import com.jeridj1.remotedroid.device.session.SessionLauncher
import com.jeridj1.remotedroid.device.tailscale.TailscaleInstaller
import com.jeridj1.remotedroid.device.tailscale.TailscaleSetup
import com.jeridj1.remotedroid.device.wake.WakeState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Setup and status screen on ellis. This activity never runs during a session: the session
 * itself is a root script with no UI, no notification and no service.
 *
 * Everything the owner used to do with `adb push` happens from here: root scripts, the wake
 * secret, the Tailscale binaries, the one-time Tailscale sign-in, and the USB cable link.
 */
class MainActivity : Activity() {

    private lateinit var state: WakeState
    private lateinit var statusView: TextView
    private lateinit var logView: TextView
    private var busy = false
    private var loginDialogShown = false
    private var pendingSave: String? = null
    private var linkServer: PairingLinkServer? = null
    private var linkDialog: AlertDialog? = null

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
            setTextIsSelectable(true)
        }
        content.addView(statusView)

        content.addView(action("One-tap setup") { oneTapSetup() })

        content.addView(caption("Network — do one of these"))
        content.addView(action("Install / repair Tailscale") { installTailscale() })
        content.addView(action("Sign in to Tailscale (once)") { signInToTailscale() })
        content.addView(action("USB cable link (start session)") { startUsbLink() })

        content.addView(caption("Permissions and root"))
        content.addView(action("Request SMS permission") { requestSmsPermission() })
        content.addView(action("Grant camera permission") { requestCameraPermission() })
        content.addView(action("Install root scripts") { installScripts() })

        content.addView(caption("Identity and pairing"))
        content.addView(action("Set owner number") { editAllowedSender() })
        content.addView(action("Set device name") { editNodeName() })
        content.addView(action("Set controller address") { editTailnetHost() })
        content.addView(action("Pair over Wi-Fi (one tap)") { pairOverWifi() })
        content.addView(action("New pairing offer") { createOffer() })
        content.addView(action("Import controller pairing code") { importResponse() })

        content.addView(caption("Capture and session"))
        content.addView(action("Close remote session") {
            runRoot { SessionLauncher.close() to "session stopped" }
        })
        content.addView(action("Arm screen capture (consent)") { armScreenCapture() })
        content.addView(action("Stop capture") {
            stopService(Intent(this, com.jeridj1.remotedroid.device.capture.ScreenCaptureService::class.java))
            stopService(Intent(this, com.jeridj1.remotedroid.device.capture.CameraCaptureService::class.java))
            toast("capture services stopped")
        })
        content.addView(action("Refresh") { refresh() })

        content.addView(caption("Folders and logs"))
        logView = TextView(this).apply {
            setTextColor(Color.parseColor("#7F94A6"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(0, 16, 0, 0)
            setTextIsSelectable(true)
        }
        content.addView(logView)

        content.addView(caption("Take it off the phone"))
        content.addView(action("Copy status and log") {
            copyToClipboard(diagnosticsText())
            toast("copied — paste it anywhere")
        })
        content.addView(action("Save status and log…") { saveText("diagnostics", diagnosticsText()) })
        content.addView(action("Share status and log…") {
            shareText("Remote Droid — ellis diagnostics", diagnosticsText())
        })

        setContentView(ScrollView(this).apply { addView(content) })
        refresh()
    }

    override fun onResume() {
        super.onResume()
        if (!busy) refresh()
    }

    // ------------------------------------------------------------------- status

    private fun refresh() {
        if (busy) return
        statusView.text = "reading device state..."
        logView.text = ""
        Thread {
            val root = RootShell.isRootAvailable()
            val secretBytes = DeviceSetup.readSecret()
            val secret = secretBytes.isNotEmpty()
            val controller = PairingHub.active(this)
            val session = DeviceSetup.sessionState()
            val rootListing = DeviceSetup.directoryListing(DeviceSetup.ROOT_DIR)
            val binListing = DeviceSetup.directoryListing(DeviceSetup.BIN_DIR)
            val log = DeviceSetup.readLog()
            val installLog = DeviceSetup.readInstallLog()
            val tailscaledLog = DeviceSetup.readTailscaledLog()
            val tailscale = TailscaleInstaller.installedVersion()
            val address = DeviceSetup.sessionIp()
            val login = DeviceSetup.loginState()
            val smsGranted = checkSelfPermission(Manifest.permission.RECEIVE_SMS) ==
                PackageManager.PERMISSION_GRANTED
            val cameraGranted = checkSelfPermission(Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED

            val summary = buildString {
                appendLine("root .......... ${if (root) "Magisk su available" else "NOT available"}")
                appendLine("wake secret ... ${if (secret) "installed (/data/adb/remotedroid/wake.secret)" else "missing"}")
                appendLine("wake tag ...... ${SmsWake.secretFingerprint(secretBytes).ifEmpty { "(no secret)" }}")
                appendLine("sms permission  ${if (smsGranted) "granted" else "not granted"}")
                appendLine("camera perm ... ${if (cameraGranted) "granted" else "not granted"}")
                appendLine("owner number .. ${state.allowedSenders.joinToString().ifEmpty { "(unset)" }}")
                appendLine("device name ... ${state.nodeHostname}")
                appendLine("tailscale ..... ${tailscale.ifEmpty { "not installed" }}")
                appendLine("last install .. ${state.lastInstall.ifEmpty { "no attempt recorded" }}")
                appendLine("abi ........... ${TailscaleInstaller.abiSummary()}")
                appendLine(
                    "binaries ...... " +
                        when {
                            !TailscaleInstaller.isSupported() -> "no ARM build for this phone (see last install)"
                            TailscaleInstaller.hasBundledArchive(applicationContext) -> "bundled in this APK"
                            else -> "downloaded on demand (this build has none)"
                        }
                )
                appendLine("tailnet ....... ${address.ifEmpty { login.ifEmpty { "not signed in" } }}")
                appendLine("controller addr ${state.tailnetHost.ifEmpty { "(unset — set it or sign in)" }}")
                appendLine("device id ..... ${state.deviceId}")
                appendLine("session ....... $session")
                appendLine("last wake ..... ${state.lastEvent}")
                appendLine("wake counter .. ${state.lastAcceptedCounter}")
                append("controller .... ")
                append(controller?.let { "${it.label}\n                ${it.fingerprint}" } ?: "(none paired)")
            }
            val details = buildString {
                appendLine("--- ${DeviceSetup.ROOT_DIR} ---")
                appendLine(rootListing.ifEmpty { "(missing, or root cannot read it)" })
                appendLine("--- ${DeviceSetup.BIN_DIR} ---")
                appendLine(binListing.ifEmpty { "(missing or empty)" })
                appendLine("--- session log (last 25 lines) ---")
                appendLine(log.ifBlank { "no entries yet" })
                appendLine("--- install log (last 20 lines) ---")
                appendLine(installLog.ifBlank { "no install attempt recorded" })
                if (tailscaledLog.isNotBlank()) {
                    appendLine("--- tailscaled.log (last 10 lines) ---")
                    appendLine(tailscaledLog)
                }
            }
            runOnUiThread {
                statusView.text = summary
                logView.text = details
            }
        }.start()
    }

    // -------------------------------------------------------------------- setup

    /** Everything that can be done without the owner reading a terminal, in one pass. */
    private fun oneTapSetup() {
        if (!begin("one-tap setup")) return
        requestSmsPermission()
        requestCameraPermission()
        Thread {
            val scripts = DeviceSetup.installScripts(this)
            progress(if (scripts.ok) "root scripts installed" else "root scripts FAILED: ${scripts.output.take(300)}")
            val secret = DeviceSetup.ensureSecret()
            progress(if (secret.isNotEmpty()) "wake secret ready" else "wake secret FAILED (is root working?)")
            progress(
                if (DeviceSetup.writeHostname(state.nodeHostname)) {
                    "device name written (${state.nodeHostname})"
                } else {
                    "device name could NOT be written"
                }
            )

            val installed = TailscaleInstaller.installedVersion()
            if (installed == TailscaleInstaller.VERSION) {
                progress("tailscale $installed already installed")
            } else {
                TailscaleInstaller.install(this) { progress(it) }
            }

            val address = DeviceSetup.sessionIp()
            if (address.isNotEmpty()) {
                progress("tailscale already signed in ($address)")
                state.tailnetHost = address
            } else {
                progress("starting the one-time Tailscale sign-in")
                progress(signInFlow())
            }

            val finalAddress = DeviceSetup.sessionIp()
            if (finalAddress.isNotEmpty()) state.tailnetHost = finalAddress
            progress("done — create a pairing offer when the controller is ready")
            end()
        }.start()
    }

    private fun installTailscale() {
        if (!begin("installing tailscale")) return
        Thread {
            TailscaleInstaller.install(this) { progress(it) }
            end()
        }.start()
    }

    private fun signInToTailscale() {
        if (!begin("signing in to tailscale")) return
        Thread {
            progress(signInFlow())
            val address = DeviceSetup.sessionIp()
            if (address.isNotEmpty()) {
                state.tailnetHost = address
                progress("controller address set to $address")
            }
            end()
        }.start()
    }

    /**
     * Runs the bounded sign-in script and, while it waits, surfaces the login link the daemon
     * prints. Returns the script's own last words.
     */
    private fun signInFlow(): String {
        loginDialogShown = false
        var result: String? = null
        val worker = Thread {
            result = TailscaleSetup.signIn().message
        }
        worker.start()
        var shown = ""
        while (worker.isAlive) {
            val url = DeviceSetup.loginUrl()
            if (url.isNotEmpty() && url != shown) {
                shown = url
                runOnUiThread { showLoginUrl(url) }
            }
            try {
                Thread.sleep(1_000)
            } catch (_: InterruptedException) {
                break
            }
        }
        worker.join(5_000)
        return result.orEmpty()
    }

    private fun showLoginUrl(url: String) {
        if (loginDialogShown) return
        loginDialogShown = true
        AlertDialog.Builder(this)
            .setTitle("Approve the Tailscale sign-in")
            .setMessage(
                "Open this link (on either phone) and approve ellis. This is the only time it " +
                    "is needed:\n\n$url"
            )
            .setPositiveButton("Open here") { _, _ ->
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                } catch (_: Exception) {
                    copyToClipboard(url)
                    toast("no browser here; link copied")
                }
            }
            .setNeutralButton("Copy link") { _, _ ->
                copyToClipboard(url)
                toast("link copied")
            }
            .setNegativeButton("Later", null)
            .show()
    }

    /** The cable path: ellis offers a USB network, ADB listens on that interface only. */
    private fun startUsbLink() {
        if (!begin("starting the USB link")) return
        Thread {
            val result = TailscaleSetup.startUsbLink()
            val address = TailscaleSetup.sessionIp()
            if (result.ok && address.isNotEmpty()) {
                state.tailnetHost = address
                progress("controller address set to $address")
            }
            progress(result.message)
            progress("The S23 must be the USB host; plug the cable in if you have not.")
            end()
        }.start()
    }

    // --------------------------------------------------------------- permissions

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
            val host = DeviceSetup.writeHostname(state.nodeHostname)
            result to "scripts exit ${result.exitCode}; wake secret " +
                "${if (secret.isNotEmpty()) "ready" else "FAILED"}; device name " +
                "${if (host) state.nodeHostname else "FAILED"}"
        }
    }

    // ------------------------------------------------------------------ identity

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

    private fun editNodeName() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "ellis"
            setText(state.nodeHostname)
        }
        AlertDialog.Builder(this)
            .setTitle("Device name")
            .setMessage("The name ellis registers with on the tailnet. Lowercase letters, digits and dashes.")
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                val value = input.text.toString().trim().lowercase()
                if (!value.matches(Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$"))) {
                    toast("Not a valid device name")
                } else {
                    state.nodeHostname = value
                    Thread {
                        DeviceSetup.writeHostname(value)
                        runOnUiThread { refresh() }
                    }.start()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun editTailnetHost() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT
            hint = "100.x.y.z"
            setText(state.tailnetHost)
        }
        AlertDialog.Builder(this)
            .setTitle("Controller address")
            .setMessage(
                "The address the controller dials. It is filled in automatically by the Tailscale " +
                    "sign-in or the USB cable link; only set it by hand if you need to override that."
            )
            .setView(input)
            .setPositiveButton("Save") { _, _ ->
                state.tailnetHost = input.text.toString().trim()
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun createOffer() {
        // A manual offer replaces the one the Wi-Fi listener is advertising; stop advertising
        // the old one so the S23 cannot answer a code this phone no longer has pending.
        if (linkServer != null) stopListening()
        try {
            val result = PairingHub.createOffer(this)
            copyToClipboard(result.text)
            AlertDialog.Builder(this)
                .setTitle("Pairing offer (copied)")
                .setMessage(
                    result.text + "\n\nController address: " +
                        state.tailnetHost.ifEmpty { "(unset)" } +
                        "\n\nValid for a few minutes, single use.\nFile: ${result.file.absolutePath}" +
                        "\n\nTransfer it to the S23 (adb pull) and import it there."
                )
                .setPositiveButton("Done", null)
                .setNeutralButton("Share") { _, _ ->
                    shareText("Remote Droid pairing offer", result.text)
                }
                .setNegativeButton("Save to file") { _, _ ->
                    saveText("pairing", result.text + "\n")
                }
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
                    val tag = DeviceSetup.secretFingerprint()
                    toast(
                        "paired: ${key.fingerprint}\nwake tag $tag — the controller must show " +
                            "the same tag"
                    )
                } catch (error: Exception) {
                    toast(error.message ?: "pairing failed")
                }
                refresh()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * The one-tap path on this side: answer the S23's search on the local network with the
     * current offer and install whatever code it sends back. Bounded, and never a service.
     */
    private fun pairOverWifi() {
        if (busy) {
            toast("still working on the previous step")
            return
        }
        if (state.allowedSenders.isEmpty()) {
            toast("Set the owner number first — that is the S23's own number")
            editAllowedSender()
            return
        }
        if (state.tailnetHost.isBlank()) {
            toast("Sign in to Tailscale first (or set the controller address by hand), so the offer carries this phone's address")
            return
        }
        try {
            val result = PairingHub.createOffer(this)
            linkServer?.stop()
            val server = PairingLinkServer(
                context = this,
                offerText = result.text,
                onEvent = { line -> runOnUiThread { progress(line) } },
                onPaired = { tag -> runOnUiThread { onLinkPaired(tag) } }
            )
            linkServer = server
            server.start()
            showListening(result.text)
        } catch (error: Exception) {
            toast(error.message ?: "could not start listening")
        }
        refresh()
    }

    private fun showListening(offerText: String) {
        linkDialog?.dismiss()
        linkDialog = AlertDialog.Builder(this)
            .setTitle("Listening on Wi-Fi")
            .setMessage(
                "On the S23: Remote Droid → Pair with ellis → Find ellis on Wi-Fi.\n\n" +
                    "This phone answers for five minutes and stops the moment it pairs. The offer " +
                    "it hands over:\n\n$offerText"
            )
            .setPositiveButton("Copy code instead") { _, _ ->
                copyToClipboard(offerText)
                toast("copied — for the S23's paste-a-code path")
            }
            .setNegativeButton("Stop") { _, _ -> stopListening() }
            .setOnDismissListener { linkDialog = null }
            .show()
    }

    private fun onLinkPaired(tag: String) {
        linkServer = null
        linkDialog?.dismiss()
        linkDialog = null
        AlertDialog.Builder(this)
            .setTitle("Paired")
            .setMessage(
                "Wake tag: $tag\n\nThe S23 must show the same eight characters. That is the " +
                    "whole check: if they match, a wake text from the owner number is accepted."
            )
            .setPositiveButton("Done", null)
            .setNeutralButton("Copy tag") { _, _ ->
                copyToClipboard(tag)
                toast("tag copied")
            }
            .show()
        refresh()
    }

    private fun stopListening() {
        linkServer?.stop()
        linkServer = null
        toast("stopped listening")
    }

    override fun onDestroy() {
        linkServer?.stop()
        super.onDestroy()
    }

    // ------------------------------------------------------------------- helpers

    private fun begin(label: String): Boolean {
        if (busy) {
            toast("still working on the previous step")
            return false
        }
        busy = true
        statusView.text = label
        return true
    }

    private fun end() {
        busy = false
        runOnUiThread { refresh() }
    }

    private fun progress(message: String) = runOnUiThread {
        if (message.isBlank()) return@runOnUiThread
        val current = statusView.text?.toString().orEmpty()
        statusView.text = if (current.isEmpty()) message else "$current\n$message"
    }

    private fun runRoot(action: () -> Pair<com.jeridj1.remotedroid.device.root.ShellResult, String>) {
        if (!begin("working...")) return
        Thread {
            val message = try {
                val (result, text) = action()
                "$text\n${result.output.take(600)}"
            } catch (error: Exception) {
                error.message ?: error.toString()
            }
            runOnUiThread { statusView.text = message }
            end()
        }.start()
    }

    /** Exactly what the screen shows, so a report needs no interpretation. */
    private fun diagnosticsText(): String = buildString {
        appendLine("Remote Droid — ellis diagnostics")
        appendLine(SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date()))
        appendLine()
        appendLine(statusView.text?.toString().orEmpty())
        appendLine()
        append("--- folders and logs ---\n")
        append(logView.text?.toString().orEmpty())
    }

    /** Writes [text] wherever the owner picks, Documents by default. No permission needed. */
    private fun saveText(prefix: String, text: String) {
        pendingSave = text
        val stamp = SimpleDateFormat("yyyyMMdd-HHmm", Locale.US).format(Date())
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "text/plain"
            putExtra(Intent.EXTRA_TITLE, "remotedroid-$prefix-$stamp.txt")
        }
        try {
            startActivityForResult(intent, REQUEST_SAVE_FILE)
        } catch (_: Exception) {
            pendingSave = null
            copyToClipboard(text)
            toast("no file picker here; copied instead")
        }
    }

    private fun shareText(subject: String, text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        try {
            startActivity(Intent.createChooser(intent, subject))
        } catch (_: Exception) {
            copyToClipboard(text)
            toast("no share target; copied instead")
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQUEST_SAVE_FILE) return
        val text = pendingSave ?: return
        pendingSave = null
        if (resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            toast("saved")
        } catch (error: Exception) {
            copyToClipboard(text)
            toast("could not write the file (${error.message}); copied instead")
        }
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
        setPadding(0, 24, 0, 4)
    }

    private fun action(label: String, onClick: () -> Unit) = Button(this).apply {
        text = label
        setOnClickListener { onClick() }
    }

    private companion object {
        const val REQUEST_SAVE_FILE = 20
    }
}
