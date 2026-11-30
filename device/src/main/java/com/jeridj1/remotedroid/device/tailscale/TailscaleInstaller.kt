package com.jeridj1.remotedroid.device.tailscale

import android.content.Context
import android.os.Build
import com.jeridj1.remotedroid.core.tailscale.TailscaleArchive
import com.jeridj1.remotedroid.device.root.DeviceSetup
import com.jeridj1.remotedroid.device.root.RootShell
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Puts `tailscale` and `tailscaled` on the phone without the owner ever running `adb push`.
 *
 * The binaries are Tailscale's own official static Linux arm64 release. That build is fully
 * static and, from 1.104 on, carries Tailscale's `androidbin` support: it resolves DNS through
 * Android's `dnsproxyd` (there is no `/etc/resolv.conf` on Android) and trusts Android's
 * system CA store. Nothing here patches or bundles Tailscale source; the download is pinned by
 * version *and* SHA-256, so a changed or substituted file is refused before anything is
 * installed.
 */
object TailscaleInstaller {

    /** Pinned release. Bump [SHA256] with it. */
    const val VERSION = "1.104.7"

    private const val ARCH = "arm64"
    private const val ARCHIVE_NAME = "tailscale_${VERSION}_${ARCH}.tgz"
    private const val DOWNLOAD_URL = "https://pkgs.tailscale.com/stable/$ARCHIVE_NAME"
    private const val SHA256 = "d6bed2720310b328b861f943d7b4016c5358a9bad60575eb51e8143b79068484"

    /**
     * The same archive, bundled into the APK's assets by the CI build so that installing on
     * the phone needs no network at all. A local build without the asset falls back to the
     * pinned download below.
     */
    private const val BUNDLED_ASSET = ARCHIVE_NAME

    private const val MAX_ARCHIVE_BYTES = 64L * 1024 * 1024
    private const val MIN_BINARY_BYTES = 8L * 1024 * 1024

    private val RELEASE_TAG = Regex("^v?\\d+\\.\\d+\\.\\d+")

    data class Outcome(val ok: Boolean, val message: String)

    fun isSupported(): Boolean = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

    /** True when this APK carries the archive in its assets (the CI build does). */
    fun hasBundledArchive(context: Context): Boolean = try {
        context.assets.open(BUNDLED_ASSET).close()
        true
    } catch (_: IOException) {
        false
    }

    /**
     * Version reported by the installed daemon, or an empty string when it is not there.
     *
     * `tailscaled --version` answers `1.104.7-tfb3b9b296-g0651cc45e` for an official release
     * build, so the tag is reduced to its `1.104.7` prefix before it is compared.
     */
    fun installedVersion(): String {
        val command = "[ -x ${DeviceSetup.BIN_DIR}/tailscaled ] && [ -x ${DeviceSetup.BIN_DIR}/tailscale ] && " +
            "${DeviceSetup.BIN_DIR}/tailscaled --version 2>/dev/null | head -n 1"
        val result = RootShell.run(command, timeoutMs = 15_000)
        if (!result.ok) return ""
        val first = result.output.lineSequence().firstOrNull()?.trim().orEmpty()
        return RELEASE_TAG.find(first)?.value ?: first
    }

    /**
     * Downloads, verifies and installs both binaries. [onProgress] is called from the calling
     * (background) thread with short human-readable lines.
     */
    fun install(context: Context, onProgress: (String) -> Unit): Outcome {
        if (!isSupported()) {
            return Outcome(
                false,
                "Automatic install covers arm64 phones only; this one reports " +
                    Build.SUPPORTED_ABIS.joinToString() + "."
            )
        }
        if (!RootShell.isRootAvailable()) {
            return Outcome(false, "Magisk su is required to install into ${DeviceSetup.BIN_DIR}.")
        }
        val installed = installedVersion()
        if (installed == VERSION) {
            return Outcome(true, "Tailscale $VERSION is already installed.")
        }

        val staging = File(context.getExternalFilesDir(null) ?: context.filesDir, "tailscale")
        val archive = File(staging, ARCHIVE_NAME)
        return try {
            staging.mkdirs()
            val source = if (hasBundledArchive(context)) {
                onProgress("unpacking the Tailscale binaries that ship inside this app")
                copyBundled(context, archive) { read, total ->
                    reportTransfer("unpacked", read, total, onProgress)
                }
                "the copy bundled in this app"
            } else {
                onProgress("this build has no bundled copy; downloading $ARCHIVE_NAME (about 36 MB)")
                download(archive) { read, total ->
                    reportTransfer("downloaded", read, total, onProgress)
                }
                "pkgs.tailscale.com"
            }

            onProgress("checking the pinned SHA-256")
            val digest = TailscaleArchive.sha256Hex(archive)
            if (digest != SHA256) {
                return Outcome(
                    false,
                    "The archive from $source did not match the pinned checksum, so nothing was " +
                        "installed. Expected $SHA256, got $digest."
                )
            }

            onProgress("unpacking tailscaled and tailscale")
            val files = TailscaleArchive.extract(
                archive,
                setOf("tailscaled", "tailscale"),
                staging,
                TailscaleArchive.MAX_ENTRY_BYTES
            )
            val daemon = files["tailscaled"]
            val cli = files["tailscale"]
            if (daemon == null || cli == null) {
                return Outcome(false, "The archive did not contain both binaries.")
            }
            for (binary in listOf(daemon, cli)) {
                if (binary.length() < MIN_BINARY_BYTES) {
                    return Outcome(false, "${binary.name} unpacked to ${binary.length()} bytes; refusing it.")
                }
            }

            onProgress("installing into ${DeviceSetup.BIN_DIR}")
            val directory = DeviceSetup.BIN_DIR
            val copied = RootShell.run(
                "mkdir -p $directory && chmod 700 $directory && " +
                    "cp '${daemon.absolutePath}' $directory/tailscaled && " +
                    "cp '${cli.absolutePath}' $directory/tailscale && " +
                    "chmod 700 $directory/tailscaled $directory/tailscale && " +
                    "chown 0:0 $directory $directory/tailscaled $directory/tailscale && " +
                    "$directory/tailscaled --version",
                timeoutMs = 120_000
            )
            if (!copied.ok) {
                // Some su domains cannot read the app's storage; stream the bytes in instead.
                onProgress("root cannot read the staging directory; streaming the binaries in")
                RootShell.run("mkdir -p $directory && chmod 700 $directory")
                val daemonWrite = RootShell.writeFileFrom("$directory/tailscaled", daemon, mode = "700")
                val cliWrite = RootShell.writeFileFrom("$directory/tailscale", cli, mode = "700")
                if (!daemonWrite.ok || !cliWrite.ok) {
                    return Outcome(
                        false,
                        "Installing failed:\n${(daemonWrite.output + "\n" + cliWrite.output).take(400)}"
                    )
                }
                RootShell.run("chown 0:0 $directory/tailscaled $directory/tailscale")
                val version = RootShell.run("$directory/tailscaled --version", timeoutMs = 20_000)
                if (!version.ok) {
                    return Outcome(false, "Installed, but the daemon will not run:\n${version.output.take(400)}")
                }
            }

            writeNotices(context)
            val version = installedVersion()
            if (version != VERSION) {
                return Outcome(false, "Installed, but the daemon reports '$version' instead of $VERSION.")
            }
            Outcome(true, "Tailscale $VERSION installed in ${DeviceSetup.BIN_DIR} (from $source).")
        } catch (error: Exception) {
            Outcome(false, "${error.javaClass.simpleName}: ${error.message}")
        } finally {
            archive.delete()
            File(staging, "tailscaled").delete()
            File(staging, "tailscale").delete()
        }
    }

    private fun writeNotices(context: Context) {
        val license = context.assets.open("tailscale-LICENSE.txt").bufferedReader().use { it.readText() }
        RootShell.writePrivateFile("${DeviceSetup.BIN_DIR}/TAILSCALE-LICENSE", license, mode = "600")
        RootShell.writePrivateFile("${DeviceSetup.BIN_DIR}/VERSION", VERSION, mode = "600")
    }

    /** Copies the archive out of the APK. Used instead of [download] whenever it is present. */
    private fun copyBundled(context: Context, target: File, onProgress: (Long, Long) -> Unit) {
        context.assets.open(BUNDLED_ASSET).use { input ->
            FileOutputStream(target).use { output ->
                val buffer = ByteArray(128 * 1024)
                var readTotal = 0L
                var reported = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    output.write(buffer, 0, read)
                    readTotal += read
                    if (readTotal > MAX_ARCHIVE_BYTES) throw IOException("bundled archive over the size cap")
                    if (readTotal - reported >= 4L * 1024 * 1024) {
                        reported = readTotal
                        onProgress(readTotal, 0)
                    }
                }
                onProgress(readTotal, readTotal)
            }
        }
    }

    private fun reportTransfer(verb: String, read: Long, total: Long, onProgress: (String) -> Unit) {
        if (total > 0) {
            onProgress("$verb ${megabytes(read)} of ${megabytes(total)} MB")
        } else {
            onProgress("$verb ${megabytes(read)} MB")
        }
    }

    private fun download(archive: File, onProgress: (Long, Long) -> Unit) {
        val connection = (URL(DOWNLOAD_URL).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 90_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "RemoteDroid/${VERSION}")
        }
        try {
            val code = connection.responseCode
            if (code != HttpURLConnection.HTTP_OK) {
                throw IOException("HTTP $code from pkgs.tailscale.com")
            }
            val total = connection.contentLengthLong
            if (total > MAX_ARCHIVE_BYTES) throw IOException("archive is $total bytes, over the cap")
            connection.inputStream.use { input ->
                FileOutputStream(archive).use { output ->
                    val buffer = ByteArray(128 * 1024)
                    var readTotal = 0L
                    var reported = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        readTotal += read
                        if (readTotal > MAX_ARCHIVE_BYTES) throw IOException("download over the size cap")
                        if (readTotal - reported >= 2L * 1024 * 1024) {
                            reported = readTotal
                            onProgress(readTotal, total)
                        }
                    }
                    onProgress(readTotal, total)
                }
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun megabytes(bytes: Long): String = String.format("%.1f", bytes / (1024.0 * 1024.0))
}
