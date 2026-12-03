package com.jeridj1.remotedroid.device.root

import android.content.Context
import com.jeridj1.remotedroid.core.AuthorizedControllerStore
import com.jeridj1.remotedroid.core.ControllerKey
import com.jeridj1.remotedroid.core.Crypto
import com.jeridj1.remotedroid.core.SmsWake

/**
 * Owns the root-side layout. Everything privileged lives under [ROOT_DIR] with 0700/0600
 * permissions so the kid-facing side of the phone cannot read the wake secret or the keys.
 */
object DeviceSetup {

    const val ROOT_DIR = "/data/adb/remotedroid"
    const val SECRET_FILE = "$ROOT_DIR/wake.secret"
    const val LOG_FILE = "$ROOT_DIR/session.log"
    const val INSTALL_LOG_FILE = "$ROOT_DIR/install.log"
    const val TAILSCALED_LOG_FILE = "$ROOT_DIR/tailscaled.log"
    const val STATE_FILE = "$ROOT_DIR/session.state"

    /** Tailscale binaries installed by the app from Tailscale's official static release. */
    const val BIN_DIR = "$ROOT_DIR/bin"

    /** Optional reusable auth key; the app's one-time sign-in makes it unnecessary. */
    const val AUTHKEY_FILE = "$ROOT_DIR/tailscale.authkey"

    /** Node name passed to `tailscale up --hostname`. */
    const val HOSTNAME_FILE = "$ROOT_DIR/hostname"

    /** Tailnet address recorded by the sign-in script and by wake.sh. */
    const val SESSION_IP_FILE = "$ROOT_DIR/session.ip"

    /** Login link handed out by `tailscale up` while a sign-in is pending. */
    const val LOGIN_URL_FILE = "$ROOT_DIR/login.url"

    const val LOGIN_STATE_FILE = "$ROOT_DIR/login.state"

    /**
     * Mirror of the app-side pairing record, readable by the root-side command runner. The
     * runner runs outside the app sandbox, so the active key has to live on the root side.
     */
    const val CONTROLLER_RECORD = "$ROOT_DIR/controller.active"

    private val SCRIPTS =
        listOf("wake.sh", "session-stop.sh", "run-command.sh", "tailscale-signin.sh", "usb-link.sh")

    fun installScripts(context: Context): ShellResult {
        val directoryResult = RootShell.run("mkdir -p $ROOT_DIR && chmod 700 $ROOT_DIR")
        if (!directoryResult.ok) return directoryResult

        for (name in SCRIPTS) {
            val content = context.assets.open(name).bufferedReader().use { it.readText() }
            val result = RootShell.writePrivateFile("$ROOT_DIR/$name", content, mode = "700")
            if (!result.ok) return ShellResult(result.exitCode, "$name: ${result.output}")
        }
        return RootShell.run("ls -l $ROOT_DIR")
    }

    /** Returns the wake secret, creating it on first use. Empty array means "not readable". */
    fun ensureSecret(): ByteArray {
        val existing = readSecret()
        if (existing.isNotEmpty()) return existing

        // A file that exists but could not be read this moment (a slow `su`, a denied prompt)
        // must never be replaced: minting a new secret here would silently unpair the phone.
        if (RootShell.run("test -f $SECRET_FILE", timeoutMs = 6_000).ok) return ByteArray(0)

        val secret = Crypto.randomBytes(32)
        val result = RootShell.writePrivateFile(
            SECRET_FILE,
            Crypto.base64(secret),
            mode = "600"
        )
        if (!result.ok) return ByteArray(0)

        // Read back so the app never claims a secret that did not land on disk.
        val verify = readSecret()
        return if (verify.contentEquals(secret)) verify else ByteArray(0)
    }

    /** Writes the wake secret chosen by the controller during pairing. */
    fun writeSecret(secret: ByteArray): Boolean {
        if (secret.size != 32) return false
        val result = RootShell.writePrivateFile(SECRET_FILE, Crypto.base64(secret), mode = "600")
        return result.ok && readSecret().contentEquals(secret)
    }

    fun readSecret(): ByteArray {
        val raw = RootShell.readPrivateFile(SECRET_FILE).trim()
        if (raw.isEmpty()) return ByteArray(0)
        return try {
            Crypto.unBase64(raw)
        } catch (_: IllegalArgumentException) {
            ByteArray(0)
        }
    }

    /** Eight-character tag both phones show, so a secret mismatch is visible before a wake. */
    fun secretFingerprint(): String = SmsWake.secretFingerprint(readSecret())

    /** Writes the active controller record the command runner authorizes against. */
    fun writeControllerRecord(key: ControllerKey): Boolean {
        val record = AuthorizedControllerStore.encodeRecord(key)
        val result = RootShell.writePrivateFile(CONTROLLER_RECORD, record, mode = "600")
        return result.ok && RootShell.readPrivateFile(CONTROLLER_RECORD).trim() == record
    }

    fun sessionState(): String {
        val state = RootShell.readPrivateFile(STATE_FILE).trim()
        return state.ifEmpty { "dormant" }
    }

    /** Writes the node name the root scripts pass to `tailscale up --hostname`. */
    fun writeHostname(name: String): Boolean {
        val clean = name.trim().lowercase()
        if (!NODE_NAME.matches(clean)) return false
        val result = RootShell.writePrivateFile(HOSTNAME_FILE, clean, mode = "600")
        return result.ok && RootShell.readPrivateFile(HOSTNAME_FILE).trim() == clean
    }

    /** Address the controller should dial: the tailnet IP, or the USB cable's IP. */
    fun sessionIp(): String = RootShell.readPrivateFile(SESSION_IP_FILE).trim()

    fun loginUrl(): String = RootShell.readPrivateFile(LOGIN_URL_FILE).trim()

    fun loginState(): String = RootShell.readPrivateFile(LOGIN_STATE_FILE).trim()

    fun readLog(): String = tail(LOG_FILE, 25)

    fun readInstallLog(): String = tail(INSTALL_LOG_FILE, 20)

    fun readTailscaledLog(): String = tail(TAILSCALED_LOG_FILE, 10)

    /** Records an install/provisioning step the owner may need to send off the phone. */
    fun appendInstallLog(message: String) {
        val flat = message.replace('\n', ' ').trim()
        if (flat.isEmpty()) return
        val stamp = java.text.SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss'Z'", java.util.Locale.US)
            .apply { timeZone = java.util.TimeZone.getTimeZone("UTC") }
            .format(java.util.Date())
        RootShell.appendLine(INSTALL_LOG_FILE, "$stamp $flat")
    }

    /**
     * `ls -l` of a root-only directory, one entry per line, or an empty string when it is not
     * there. The owner cannot browse `/data/adb` with a file manager, so the app prints it.
     */
    fun directoryListing(directory: String): String {
        val result = RootShell.run("ls -l $directory 2>&1", timeoutMs = 8_000)
        if (!result.ok) return ""
        return result.output.lineSequence()
            .drop(1)                       // the "total N" line
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")
    }

    private fun tail(path: String, lines: Int): String {
        val result = RootShell.run("tail -n $lines $path", timeoutMs = 6_000)
        return if (result.ok) result.output else ""
    }

    private val NODE_NAME = Regex("^[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?$")
}
