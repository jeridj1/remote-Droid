package com.jeridj1.remotedroid.controller

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.jeridj1.remotedroid.controller.adb.AdbClient
import com.jeridj1.remotedroid.controller.adb.AdbKeyStore
import com.jeridj1.remotedroid.controller.data.ControllerStore
import com.jeridj1.remotedroid.controller.identity.ControllerIdentity
import com.jeridj1.remotedroid.controller.net.TailnetProbe
import com.jeridj1.remotedroid.controller.session.FrameViewer
import com.jeridj1.remotedroid.controller.session.RemoteSession
import com.jeridj1.remotedroid.controller.wake.SmsWaker
import com.jeridj1.remotedroid.core.AllowedOperations
import com.jeridj1.remotedroid.core.CommandEnvelope
import com.jeridj1.remotedroid.core.CommandResponse
import com.jeridj1.remotedroid.core.ControllerPairingResponse
import com.jeridj1.remotedroid.core.Crypto
import com.jeridj1.remotedroid.core.DevicePairingOffer
import com.jeridj1.remotedroid.core.SmsWake
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : Activity() {

    private lateinit var store: ControllerStore
    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var deviceLabel: TextView
    private lateinit var primaryTitle: TextView
    private lateinit var primarySubtitle: TextView
    private lateinit var wakeButton: Button
    private lateinit var logView: TextView

    private val logLines = ArrayDeque<String>()
    private var lastProbeReachable = false
    private val adbKeyStore by lazy { AdbKeyStore(this) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        store = ControllerStore(this)

        statusText = findViewById(R.id.statusText)
        statusDot = findViewById(R.id.statusDot)
        deviceLabel = findViewById(R.id.deviceLabel)
        primaryTitle = findViewById(R.id.primaryTitle)
        primarySubtitle = findViewById(R.id.primarySubtitle)
        wakeButton = findViewById(R.id.wakeButton)
        logView = findViewById(R.id.logView)

        ControllerIdentity.ensureKey()

        logView.setTextIsSelectable(true)

        wakeButton.setOnClickListener { onPrimaryAction() }
        wakeButton.setOnLongClickListener {
            confirmForget()
            true
        }
        statusText.setOnLongClickListener {
            confirmCloseSession()
            true
        }

        findViewById<View>(R.id.tileCamera).setOnClickListener { openCapture(CAPTURE_CAMERA) }
        findViewById<View>(R.id.tileScreen).setOnClickListener { openCapture(CAPTURE_SCREEN) }
        bindTile(R.id.tileApps, com.jeridj1.remotedroid.core.AllowedOperations.APPS_LIST, "Apps")
        bindTile(R.id.tileAdb, com.jeridj1.remotedroid.core.AllowedOperations.ADB_ENABLE, "ADB")
        bindTile(R.id.tileFiles, com.jeridj1.remotedroid.core.AllowedOperations.FILES_LIST, "Files")
        bindTile(R.id.tileHardware, com.jeridj1.remotedroid.core.AllowedOperations.HARDWARE_USB_LIST, "Hardware")
    }

    override fun onResume() {
        super.onResume()
        renderIdle()
        refreshStatus()
    }

    private fun bindTile(viewId: Int, operation: String, label: String) {
        findViewById<View>(viewId).setOnClickListener { onTile(operation, label) }
    }

    // ---------------------------------------------------------------- pairing

    private fun onPrimaryAction() {
        if (!store.isPaired) importPairingOffer() else sendWake()
    }

    private fun importPairingOffer() {
        val offerInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
            hint = "RD-PAIR-1|..."
            setText(store.pendingOffer)
        }
        val devicePhoneInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            hint = "ellis number, +1555..."
            setText(store.devicePhoneNumber)
        }
        val ownerPhoneInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            hint = "this phone's number, +1555..."
            setText(store.ownerPhoneNumber)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
            addView(offerInput)
            addView(devicePhoneInput)
            addView(ownerPhoneInput)
        }

        AlertDialog.Builder(this)
            .setTitle("Pair with ellis")
            .setMessage(
                "Paste the pairing offer shown by the app on ellis. Both numbers must be E.164. " +
                    "The number of this phone must also be the owner number set on ellis."
            )
            .setView(container)
            .setPositiveButton("Create response") { _, _ ->
                try {
                    val offer = DevicePairingOffer.decode(offerInput.text.toString())
                    val devicePhone = SmsWake.normalizeE164(devicePhoneInput.text.toString())
                        ?: throw IllegalArgumentException("ellis's number is not E.164")
                    val ownerPhone = SmsWake.normalizeE164(ownerPhoneInput.text.toString())
                        ?: throw IllegalArgumentException("This phone's number is not E.164")
                    val nowSeconds = System.currentTimeMillis() / 1000
                    if (nowSeconds > offer.expiresAtEpochSeconds) {
                        throw IllegalArgumentException("That offer expired; create a new one on ellis")
                    }
                    if (!ControllerIdentity.ensureKey()) {
                        throw IllegalStateException("Keystore key unavailable")
                    }
                    val publicKey = ControllerIdentity.publicSpkiBase64()
                        ?: throw IllegalStateException("Keystore key unavailable")
                    val secret = ControllerPairingResponse.newWakeSecret()
                    val response = ControllerPairingResponse(
                        nonce = offer.nonce,
                        publicSpkiBase64 = publicKey,
                        label = "S23 Ultra",
                        wakeSecretBase64 = secret
                    )
                    store.rememberPairing(offer, devicePhone, ownerPhone, secret)
                    val tag = runCatching {
                        SmsWake.secretFingerprint(Crypto.unBase64(secret))
                    }.getOrDefault("")
                    showResponseCode(response.encode(), tag)
                    log("paired with ${offer.deviceId} (${offer.tailnetHost}), wake tag $tag")
                } catch (error: Exception) {
                    toast(error.message ?: "pairing failed")
                }
                renderIdle()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showResponseCode(code: String, wakeTag: String) {
        copyToClipboard(code)
        AlertDialog.Builder(this)
            .setTitle("Authorize on ellis (copied)")
            .setMessage(
                "$code\n\nPaste this as the controller pairing code on ellis. " +
                    "It carries your public key and the wake secret; it is single use.\n\n" +
                    "Wake tag: $wakeTag\n" +
                    "ellis must show the same tag on its setup screen. If it does not, the " +
                    "code never landed there — paste it again before sending a wake."
            )
            .setPositiveButton("Done", null)
            .show()
    }

    private fun confirmForget() {
        AlertDialog.Builder(this)
            .setTitle("Forget pairing?")
            .setMessage("Removes the wake secret and numbers from this phone. ellis keeps its key until you re-pair there.")
            .setPositiveButton("Forget") { _, _ ->
                store.forget()
                log("pairing cleared")
                renderIdle()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---------------------------------------------------------------- waking

    private fun sendWake() {
        if (checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.SEND_SMS), REQUEST_SEND_SMS)
            log("grant SMS permission, then tap again")
            return
        }
        val secret = store.wakeSecret()
        if (secret.isEmpty()) {
            log("wake secret missing; re-pair")
            return
        }
        val counter = store.nextCounter()
        val body = try {
            SmsWake.compose(secret, store.ownerPhoneNumber, counter)
        } catch (error: Exception) {
            log("could not build wake message: ${error.message}")
            return
        }
        store.startSession()

        SmsWaker(this).send(store.devicePhoneNumber, body).fold(
            onSuccess = {
                log("wake #$counter sent to ${store.devicePhoneNumber}")
                statusText.text = "Waking"
                statusDot.background?.mutate()?.setTint(getColor(R.color.warning))
                primarySubtitle.text = "ellis is bringing the tunnel up. This takes a few seconds."
                window.decorView.postDelayed({ refreshStatus() }, 4_000)
            },
            onFailure = { log("wake failed: ${it.message}") }
        )
    }

    private fun refreshStatus() {
        if (!store.isPaired) {
            renderIdle()
            return
        }
        Thread {
            val reachable = TailnetProbe.isReachable(store.tailnetHost)
            lastProbeReachable = reachable
            runOnUiThread {
                if (reachable) {
                    statusText.text = "Connected"
                    statusDot.background?.mutate()?.setTint(getColor(R.color.accent))
                    primaryTitle.text = "Session live"
                    primarySubtitle.text = "ellis is reachable at ${store.tailnetHost}. Commands are signed and ready."
                    wakeButton.text = "Re-check connection"
                    wakeButton.setOnClickListener { refreshStatus() }
                } else if (store.sessionId.isNotEmpty()) {
                    statusText.text = "Asleep"
                    statusDot.background?.mutate()?.setTint(getColor(R.color.warning))
                    primaryTitle.text = "Session ended or not yet awake"
                    primarySubtitle.text = "No tunnel is up. Waking sends one signed SMS; nothing stays connected."
                    wakeButton.text = "Wake ellis"
                    wakeButton.setOnClickListener { sendWake() }
                } else {
                    renderIdle()
                }
            }
        }.start()
    }

    private fun renderIdle() {
        deviceLabel.text = if (store.isPaired) {
            "${store.deviceId} · ${store.tailnetHost} · ${store.devicePhoneNumber}"
        } else {
            "ellis · not paired"
        }
        if (store.isPaired) {
            primaryTitle.text = "Remote session"
            primarySubtitle.text =
                "ellis sleeps with no data connection. One signed SMS wakes it for this session only."
            wakeButton.text = "Wake ellis"
            wakeButton.setOnClickListener { sendWake() }
        } else {
            primaryTitle.text = "Pair with ellis"
            primarySubtitle.text =
                "Remote Droid is not linked to a phone yet. Pair once over USB or a QR transfer, then this button becomes the wake control."
            wakeButton.text = "Pair with ellis"
            wakeButton.setOnClickListener { importPairingOffer() }
            statusText.text = "Unpaired"
            statusDot.background?.mutate()?.setTint(getColor(R.color.danger))
        }
    }

    // ---------------------------------------------------------------- actions

    private fun onTile(operation: String, label: String) {
        if (!store.isPaired) {
            log("$label: pair with ellis first")
            return
        }
        if (!lastProbeReachable) {
            log("$label: ellis is not reachable; wake it or start the USB link first")
            toast("Wake ellis first, or start the USB link on ellis")
            return
        }
        // The USB cable link starts the session on ellis without a wake SMS, so this app may
        // not have reserved a session id yet. The envelope only needs one that stays stable.
        if (store.sessionId.isEmpty()) store.startSession()
        val signed = sign(operation)
        if (signed == null) {
            log("$label: could not sign the request")
            return
        }
        log("$label: sending $operation")
        dispatch(signed) { response, error ->
            if (response == null) {
                log("$label: no answer (${error ?: "channel closed"})")
            } else if (response.status == CommandResponse.Status.OK) {
                log("$label: ok")
                showResult(label, response)
            } else {
                log("$label: ${response.status.name.lowercase()} — ${response.body.lineSequence().firstOrNull().orEmpty()}")
            }
        }
    }

    // ---------------------------------------------------------------- capture

    private fun openCapture(kind: String) {
        if (!requireSession(kind)) return

        val startOperation = if (kind == CAPTURE_SCREEN) {
            AllowedOperations.SCREEN_START
        } else {
            AllowedOperations.CAMERA_START
        }
        val frameOperation = if (kind == CAPTURE_SCREEN) {
            AllowedOperations.SCREEN_FRAME
        } else {
            AllowedOperations.CAMERA_FRAME
        }
        val stopOperation = if (kind == CAPTURE_SCREEN) {
            AllowedOperations.SCREEN_STOP
        } else {
            AllowedOperations.CAMERA_STOP
        }

        val signed = sign(startOperation)
        if (signed == null) {
            log("$kind: could not sign the request")
            return
        }

        log("$kind: starting")
        dispatch(signed) { response, error ->
            when {
                response == null -> log("$kind: no answer (${error ?: "channel closed"})")
                response.status != CommandResponse.Status.OK -> log(
                    "$kind: ${response.status.name.lowercase()} — ${response.body.lineSequence().firstOrNull().orEmpty()}"
                )
                else -> {
                    log("$kind: ${response.body.lineSequence().firstOrNull().orEmpty()}")
                    FrameViewer(
                        activity = this,
                        title = if (kind == CAPTURE_SCREEN) "ellis · screen" else "ellis · camera",
                        frameOperation = frameOperation,
                        send = { operation, callback ->
                            val envelope = sign(operation)
                            if (envelope == null) callback(null, "could not sign the frame request")
                            else dispatch(envelope, callback)
                        },
                        onClosed = { closeCapture(kind, stopOperation) }
                    ).show()
                }
            }
        }
    }

    private fun closeCapture(kind: String, stopOperation: String) {
        val signed = sign(stopOperation) ?: return
        log("$kind: closing")
        dispatch(signed) { response, _ ->
            log("$kind: ${response?.status?.name?.lowercase() ?: "no answer"}")
        }
    }

    private fun requireSession(label: String): Boolean {
        if (!store.isPaired) {
            log("$label: pair with ellis first")
            return false
        }
        if (!lastProbeReachable) {
            log("$label: ellis is not reachable; wake it or start the USB link first")
            toast("Wake ellis first, or start the USB link on ellis")
            return false
        }
        if (store.sessionId.isEmpty()) store.startSession()
        return true
    }

    /** Sends one signed envelope over the ADB channel and reports back on the UI thread. */
    private fun dispatch(envelope: CommandEnvelope, done: (CommandResponse?, String?) -> Unit) {
        val host = store.tailnetHost
        val key = adbKeyStore.key()
        Thread {
            val result = RemoteSession(AdbClient(key)).execute(host, envelope)
            runOnUiThread {
                result.fold(
                    onSuccess = { done(it, null) },
                    onFailure = { done(null, it.message ?: it.toString()) }
                )
            }
        }.start()
    }

    private fun showResult(label: String, response: CommandResponse) {
        AlertDialog.Builder(this)
            .setTitle("$label · ${response.status.name.lowercase()}")
            .setMessage(response.body.take(4_000))
            .setPositiveButton("Done", null)
            .show()
    }

    private fun confirmCloseSession() {
        if (!store.isPaired) return
        if (!lastProbeReachable) {
            toast("ellis is not reachable, so there is no session to close")
            return
        }
        AlertDialog.Builder(this)
            .setTitle("Close the session?")
            .setMessage(
                "Sends one signed request that runs session-stop.sh on ellis: ADB back to USB-only, " +
                    "tunnel down, phone back to sleep. Nothing reboots and nothing restarts."
            )
            .setPositiveButton("Close session") { _, _ ->
                val signed = sign(AllowedOperations.SESSION_CLOSE)
                store.clearSession()
                if (signed == null) {
                    log("close: could not sign the request")
                    return@setPositiveButton
                }
                log("close: sending")
                dispatch(signed) { response, error ->
                    if (response == null) {
                        log("close: no answer (${error ?: "channel closed"})") 
                    } else {
                        log("close: ${response.status.name.lowercase()}")
                    }
                    renderIdle()
                    Thread {
                        Thread.sleep(3_000)
                        runOnUiThread { refreshStatus() }
                    }.start()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun sign(operation: String): CommandEnvelope? {
        val fingerprint = ControllerIdentity.fingerprint() ?: return null
        val nowSeconds = System.currentTimeMillis() / 1000
        val envelope = CommandEnvelope(
            sessionId = store.sessionId,
            signerFingerprint = fingerprint,
            issuedAtEpochSeconds = nowSeconds,
            expiresAtEpochSeconds = nowSeconds + 60,
            operation = operation
        )
        val signature = ControllerIdentity.sign(envelope.canonicalBytes()) ?: return null
        return envelope.copy(signatureBase64 = Crypto.base64(signature))
    }

    // ---------------------------------------------------------------- plumbing

    private fun log(line: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
        logLines.addFirst("$stamp  $line")
        while (logLines.size > 14) logLines.removeLast()
        logView.text = logLines.joinToString("\n")
    }

    private fun toast(message: String) =
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()

    private fun copyToClipboard(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Remote Droid pairing", text))
    }

    private companion object {
        const val REQUEST_SEND_SMS = 10
        const val CAPTURE_SCREEN = "screen"
        const val CAPTURE_CAMERA = "camera"
    }
}
