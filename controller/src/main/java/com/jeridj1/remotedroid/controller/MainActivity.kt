package com.jeridj1.remotedroid.controller

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputFilter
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
import com.jeridj1.remotedroid.controller.pairing.PairingFinder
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
        when {
            !store.isPaired -> choosePairingMethod()
            !store.tagConfirmed -> confirmWakeTag()
            else -> sendWake()
        }
    }

    private fun choosePairingMethod() {
        AlertDialog.Builder(this)
            .setTitle("Pair with ellis")
            .setMessage(
                "Put both phones on the same Wi-Fi, open Remote Droid on ellis and tap " +
                    "\"Pair over Wi-Fi\". This finds ellis, sends the key and the wake secret, and " +
                    "ellis answers with the wake tag it installed. Nothing is typed, and the tags " +
                    "are compared before pairing is called done."
            )
            .setPositiveButton("Find ellis on Wi-Fi") { _, _ -> pairOverWifi() }
            .setNeutralButton("Paste a code instead") { _, _ -> importPairingOffer() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    /**
     * The one-tap path: find ellis on this Wi-Fi, hand it this phone's key and wake secret, and
     * compare the tag it answers with. The numbers come from the store after the first time.
     */
    private fun pairOverWifi() {
        withNumbers { devicePhone, ownerPhone ->
            log("searching this Wi-Fi for ellis")
            toast("Searching for ellis on Wi-Fi…")
            Thread {
                val finder = PairingFinder(this)
                val found = finder.discover(6) { line -> log(line) }
                val match = found.firstOrNull()
                if (match == null) {
                    runOnUiThread {
                        log("no phone answered; is ellis's Pair over Wi-Fi screen open?")
                        showWifiHelp()
                    }
                    return@Thread
                }

                val secret = store.wakeSecretFor(match.offer.deviceId)
                    ?: ControllerPairingResponse.newWakeSecret()
                val tag = tagOf(secret)
                val response = try {
                    buildResponse(match.offer, ownerPhone, secret)
                } catch (error: Exception) {
                    runOnUiThread { log(error.message ?: "could not build the response") }
                    return@Thread
                }

                log("sending this phone's key and wake secret to ${match.offer.deviceId}")
                when (val result = finder.send(match.address, response.encode())) {
                    is PairingFinder.Result.Paired -> runOnUiThread {
                        finishPairing(match.offer, devicePhone, ownerPhone, secret, tag)
                        if (result.wakeTag.equals(tag, ignoreCase = true)) {
                            store.confirmTag(tag)
                            log("paired — both phones show wake tag $tag")
                            toast("Paired. Wake tag $tag")
                        } else {
                            log("ellis answered tag ${result.wakeTag}, this phone expected $tag")
                            showTagMismatch(result.wakeTag)
                        }
                        renderIdle()
                    }

                    is PairingFinder.Result.Rejected -> runOnUiThread {
                        log("ellis refused: ${result.message}")
                        toast(result.message)
                    }

                    is PairingFinder.Result.Unreachable -> runOnUiThread {
                        log("no answer from ellis: ${result.message}")
                        showWifiHelp()
                    }
                }
            }.start()
        }
    }

    private fun showWifiHelp() {
        AlertDialog.Builder(this)
            .setTitle("ellis did not answer")
            .setMessage(
                "Nothing came back on this Wi-Fi. In order:\n\n" +
                    "1. On ellis, tap \"Pair over Wi-Fi\" (it listens for five minutes).\n" +
                    "2. Both phones on the same Wi-Fi, not a guest network.\n" +
                    "3. A router that isolates clients blocks the search — use the code path.\n" +
                    "4. Nothing is broken by trying again: ellis offers a fresh code each time."
            )
            .setPositiveButton("Try again") { _, _ -> pairOverWifi() }
            .setNeutralButton("Use a code") { _, _ -> importPairingOffer() }
            .setNegativeButton("Close", null)
            .show()
    }

    /** Asks for the two numbers the first time; afterwards they are remembered. */
    private fun withNumbers(use: (String, String) -> Unit) {
        val storedDevice = store.devicePhoneNumber
        val storedOwner = store.ownerPhoneNumber
        if (storedDevice.isNotEmpty() && storedOwner.isNotEmpty()) {
            use(storedDevice, storedOwner)
            return
        }
        val deviceInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            hint = "ellis number, +1555..."
            setText(storedDevice)
        }
        val ownerInput = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_PHONE
            hint = "this phone's number, +1555..."
            setText(storedOwner)
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 16, 48, 0)
            addView(deviceInput)
            addView(ownerInput)
        }
        AlertDialog.Builder(this)
            .setTitle("Two numbers")
            .setMessage(
                "Asked once. The second one becomes the only number allowed to wake ellis. " +
                    "Both must be E.164 with the country code."
            )
            .setView(container)
            .setPositiveButton("Continue") { _, _ ->
                val device = SmsWake.normalizeE164(deviceInput.text.toString())
                val owner = SmsWake.normalizeE164(ownerInput.text.toString())
                if (device == null || owner == null) {
                    toast("Both numbers must be E.164, for example +15551234567")
                    return@setPositiveButton
                }
                store.devicePhoneNumber = device
                store.ownerPhoneNumber = owner
                use(device, owner)
            }
            .setNegativeButton("Cancel", null)
            .show()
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
                    // The secret this phone already holds is reused, so a second attempt
                    // cannot change the wake tag that is already on ellis's screen.
                    val secret = store.wakeSecretFor(offer.deviceId)
                        ?: ControllerPairingResponse.newWakeSecret()
                    val tag = tagOf(secret)
                    finishPairing(offer, devicePhone, ownerPhone, secret, tag)
                    val response = buildResponse(offer, ownerPhone, secret)
                    showResponseCode(response.encode(), tag)
                    log("response ready for ${offer.deviceId} (${offer.tailnetHost}), wake tag $tag")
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
                    "It carries your public key and the wake secret.\n\n" +
                    "Wake tag: $wakeTag\n" +
                    "ellis must show the same tag once it takes the code. Then tap \"Confirm tag\" " +
                    "here and type it, so both phones agree before a wake is sent."
            )
            .setPositiveButton("Done", null)
            .show()
    }

    /**
     * Typing ellis's tag is what ends pairing. Without it this phone only has a proposal: ellis
     * may be holding an older secret, which is exactly the state that used to look like "the
     * two phones hold different secrets" only after a wake had already been refused.
     */
    private fun confirmWakeTag() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            hint = "ABCD2345"
            filters = arrayOf(InputFilter.LengthFilter(12))
        }
        AlertDialog.Builder(this)
            .setTitle("Confirm the pairing")
            .setMessage(
                "ellis shows a wake tag on its setup screen. Type those eight characters here.\n\n" +
                    "This phone: ${store.pairingTag}\n\n" +
                    "If they differ, ellis never took this phone's code, and no wake will be accepted."
            )
            .setView(input)
            .setPositiveButton("Check") { _, _ ->
                val typed = input.text.toString().replace(" ", "").uppercase().trim()
                if (typed.isEmpty()) return@setPositiveButton
                if (store.confirmTag(typed)) {
                    log("pairing confirmed — both phones show $typed")
                    toast("Paired. Wake tag $typed")
                } else {
                    showTagMismatch(typed)
                }
                renderIdle()
            }
            .setNegativeButton("Later", null)
            .show()
    }

    private fun showTagMismatch(typed: String) {
        AlertDialog.Builder(this)
            .setTitle("The tags differ")
            .setMessage(
                "This phone holds ${store.pairingTag}; ellis reported ${typed.ifEmpty { "a different tag" }}.\n\n" +
                    "Both phones are fine — ellis is simply still holding an older code. Fix it in " +
                    "this order:\n\n" +
                    "1. On ellis, tap Pair over Wi-Fi; on this phone tap Pair again below.\n" +
                    "   (No Wi-Fi between them: ellis → New pairing offer, then Use a code here.)\n" +
                    "2. If ellis shows the code instead of taking it: ellis → Import controller " +
                    "pairing code, paste what this phone shows.\n" +
                    "3. Compare the tags again, or just pair again: a match is confirmed for you.\n\n" +
                    "This phone keeps the same wake secret (${store.pairingTag}), so once ellis takes " +
                    "the code the tags match and a wake goes through."
            )
            .setPositiveButton("Pair again") { _, _ -> pairOverWifi() }
            .setNeutralButton("Use a code") { _, _ -> importPairingOffer() }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun buildResponse(
        offer: DevicePairingOffer,
        ownerPhone: String,
        secretBase64: String
    ): ControllerPairingResponse {
        if (!ControllerIdentity.ensureKey()) throw IllegalStateException("Keystore key unavailable")
        val publicKey = ControllerIdentity.publicSpkiBase64()
            ?: throw IllegalStateException("Keystore key unavailable")
        return ControllerPairingResponse(
            nonce = offer.nonce,
            publicSpkiBase64 = publicKey,
            label = "S23 Ultra",
            wakeSecretBase64 = secretBase64,
            ownerE164 = ownerPhone
        )
    }

    private fun tagOf(secretBase64: String): String = runCatching {
        SmsWake.secretFingerprint(Crypto.unBase64(secretBase64))
    }.getOrDefault("")

    private fun finishPairing(
        offer: DevicePairingOffer,
        devicePhone: String,
        ownerPhone: String,
        secret: String,
        tag: String
    ) {
        store.rememberPairing(offer, devicePhone, ownerPhone, secret, tag)
        if (offer.tailnetHost == "ellis" || !offer.tailnetHost.contains('.')) {
            log(
                "note: ellis advertised '${offer.tailnetHost}' — sign in to Tailscale on ellis " +
                    "so pairing carries its 100.x address"
            )
        }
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
        if (!store.isPaired || !store.tagConfirmed) {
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
        deviceLabel.text = when {
            !store.isPaired -> "ellis · not paired"
            store.tagConfirmed -> "${store.deviceId} · ${store.tailnetHost} · ${store.devicePhoneNumber} · tag ${store.pairingTag}"
            else -> "${store.deviceId} · tag ${store.pairingTag} — not confirmed by ellis"
        }
        when {
            !store.isPaired -> {
                primaryTitle.text = "Pair with ellis"
                primarySubtitle.text =
                    "Both phones on the same Wi-Fi, one tap on each: no codes to copy and no numbers " +
                        "to retype. A code path is there for when the search cannot see ellis."
                wakeButton.text = "Pair with ellis"
                wakeButton.setOnClickListener { choosePairingMethod() }
                statusText.text = "Unpaired"
                statusDot.background?.mutate()?.setTint(getColor(R.color.danger))
            }

            !store.tagConfirmed -> {
                primaryTitle.text = "Pairing not confirmed"
                primarySubtitle.text =
                    "This phone holds wake tag ${store.pairingTag}. ellis must show the same tag; " +
                        "until it does, a wake is refused as a tag mismatch."
                wakeButton.text = "Confirm tag"
                wakeButton.setOnClickListener { confirmWakeTag() }
                statusText.text = "Unconfirmed"
                statusDot.background?.mutate()?.setTint(getColor(R.color.warning))
            }

            else -> {
                primaryTitle.text = "Remote session"
                primarySubtitle.text =
                    "ellis sleeps with no data connection. One signed SMS wakes it for this session only."
                wakeButton.text = "Wake ellis"
                wakeButton.setOnClickListener { sendWake() }
            }
        }
    }

    // ---------------------------------------------------------------- actions

    private fun onTile(operation: String, label: String) {
        if (!store.isPaired) {
            log("$label: pair with ellis first")
            return
        }
        if (!store.tagConfirmed) {
            log("$label: confirm the pairing first (ellis must show tag ${store.pairingTag})")
            toast("Confirm the pairing first: ellis must show tag ${store.pairingTag}")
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
        if (!store.tagConfirmed) {
            log("$label: confirm the pairing first (ellis must show tag ${store.pairingTag})")
            toast("Confirm the pairing first: ellis must show tag ${store.pairingTag}")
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
