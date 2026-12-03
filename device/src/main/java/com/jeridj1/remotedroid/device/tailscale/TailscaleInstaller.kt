package com.jeridj1.remotedroid.device.tailscale

import android.content.Context
import android.os.Build
import com.jeridj1.remotedroid.core.tailscale.TailscaleArchive
import com.jeridj1.remotedroid.device.root.DeviceSetup
import com.jeridj1.remotedroid.device.root.RootShell
import com.jeridj1.remotedroid.device.wake.WakeState
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * Puts `tailscale` and `tailscaled` on the phone without the owner ever running `adb push`.
 *
 * The binaries are Tailscale's own official static Linux releases, one archive per ARM
 * flavour: `arm64` for 64-bit phones, and `arm` for phones whose Android userspace is 32-bit
 * (a 64-bit kernel with an `armeabi-v7a` userspace can only run the 32-bit build). Both are
 * fully static and, from 1.104 on, carry Tailscale's `androidbin` support: they resolve DNS
 * through Android's `dnsproxyd` (there is no `/etc/resolv.conf` on Android) and trust
 * Android's system CA store. Nothing here patches or bundles Tailscale source; the download is pinned by
 * version *and* SHA-256, so a changed or substituted file is refused before anything is
 * installed.
 *
 * Every step is written to `/data/adb/remotedroid/install.log` and the outcome is kept for the
 * status screen, because the owner cannot browse `/data/adb` and a failed install used to
 * leave nothing behind but the words "not installed".
 */
object TailscaleInstaller {

    /** Pinned release. Bump both checksums with it. */
    const val VERSION = "1.104.7"

    /** 64-bit ARM, used when the phone's first ABI is `arm64-v8a`. */
    private const val ARCH_ARM64 = "arm64"
    private const val SHA256_ARM64 = "d6bed2720310b328b861f943d7b4016c5358a9bad60575eb51e8143b79068484"

    /** 32-bit ARM, used when the phone's first ABI is `armeabi-v7a` or `armeabi`. */
    private const val ARCH_ARM = "arm"
    private const val SHA256_ARM = "1c753fef45d497491081db37552b7a2a42c7932292743bf6936cb1a42b6bceb0"

    private const val MAX_ARCHIVE_BYTES = 64L * 1024 * 1024
    private const val MIN_BINARY_BYTES = 8L * 1024 * 1024

    private val RELEASE_TAG = Regex("^v?\\d+\\.\\d+\\.\\d+")

    data class Outcome(val ok: Boolean, val message: String)

    /**
     * The archive matching the phone's first supported ABI, or null when it is not ARM.
     *
     * The first ABI is what matters: a 32-bit Android userspace on 64-bit hardware (the Moto
     * G Pure reports `armeabi-v7a, armeabi`) cannot execute the `arm64` build at all.
     */
    private fun archFor(abi: String?): String? = when {
        abi == null -> null
        abi.startsWith("arm64") -> ARCH_ARM64
        abi.startsWith("armeabi") -> ARCH_ARM
        else -> null
    }

    private fun deviceArch(): String? = archFor(Build.SUPPORTED_ABIS.firstOrNull())

    private fun archiveName(arch: String): String = "tailscale_${VERSION}_$arch.tgz"

    private fun downloadUrl(arch: String): String = "https://pkgs.tailscale.com/stable/${archiveName(arch)}"

    private fun checksum(arch: String): String = if (arch == ARCH_ARM64) SHA256_ARM64 else SHA256_ARM

    /** The ABIs this app sees, for the status screen (`armeabi-v7a, armeabi`). */
    fun abiSummary(): String = Build.SUPPORTED_ABIS.joinToString()

    fun isSupported(): Boolean = deviceArch() != null

    /**
     * True when this APK carries the archive this phone needs in its assets (the CI build
     * does). A local build has none and falls back to the pinned download.
     */
    fun hasBundledArchive(context: Context): Boolean {
        val arch = deviceArch() ?: return false
        return try {
            context.assets.open(archiveName(arch)).close()
            true
        } catch (_: IOException) {
            false
        }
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
        val outcome = try {
            installVerified(context, onProgress)
        } catch (error: Exception) {
            Outcome(false, "${error.javaClass.simpleName}: ${error.message}")
        }
        WakeState(context).recordInstall(outcome.ok, outcome.message)
        DeviceSetup.appendInstallLog(
            "result ${if (outcome.ok) "ok" else "FAILED"}: ${outcome.message.replace('\n', ' ')}"
        )
        onProgress(outcome.message)
        return outcome
    }

    private fun installVerified(context: Context, onProgress: (String) -> Unit): Outcome {
        fun note(line: String) {
            DeviceSetup.appendInstallLog(line)
            onProgress(line)
        }

        val arch = deviceArch()
        if (arch == null) {
            return Outcome(
                false,
                "Automatic install covers ARM phones (arm64-v8a or armeabi-v7a); this one reports " +
                    abiSummary() + "."
            )
        }
        val bundleName = archiveName(arch)
        val sha256 = checksum(arch)
        if (!RootShell.isRootAvailable()) {
            return Outcome(false, "Magisk su is required to install into ${DeviceSetup.BIN_DIR}.")
        }
        val installed = installedVersion()
        if (installed == VERSION) {
            return Outcome(true, "Tailscale $VERSION is already installed.")
        }
        note("starting install; found '$installed' in ${DeviceSetup.BIN_DIR}")
        note("phone reports ${abiSummary()}; using $bundleName")

        // The staging directory is app-private on purpose: root sometimes cannot read the
        // shared external files directory, which made an install fail with no explanation.
        val staging = File(context.filesDir, "tailscale")
        if (!staging.isDirectory && !staging.mkdirs()) {
            return Outcome(false, "Could not create the staging directory ${staging.absolutePath}.")
        }
        val archive = File(staging, bundleName)
        var source = ""

        try {
            if (hasBundledArchive(context)) {
                note("this APK carries $bundleName; copying it out")
                try {
                    copyBundled(context, bundleName, archive) { read, total ->
                        reportTransfer("unpacked", read, total, onProgress)
                    }
                    val digest = TailscaleArchive.sha256Hex(archive)
                    if (digest == sha256) {
                        source = "the copy bundled in this app"
                        note("bundled archive verified (${archive.length()} bytes, sha256 ok)")
                    } else {
                        note("bundled archive does NOT match the checksum (got $digest); trying the download")
                        archive.delete()
                    }
                } catch (error: Exception) {
                    note("copying the bundled archive failed: ${error.javaClass.simpleName}: ${error.message}")
                    archive.delete()
                }
            } else {
                note("this build has no bundled archive")
            }

            if (source.isEmpty()) {
                note("downloading $bundleName (about 36 MB)")
                download(archive, arch) { read, total -> reportTransfer("downloaded", read, total, onProgress) }
                source = "pkgs.tailscale.com"
                val digest = TailscaleArchive.sha256Hex(archive)
                note("downloaded archive sha256 $digest")
                if (digest != sha256) {
                    return Outcome(
                        false,
                        "The archive from $source did not match the pinned checksum, so nothing was " +
                            "installed. Expected $sha256, got $digest."
                    )
                }
            }

            note("unpacking tailscaled and tailscale")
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
            note("unpacked tailscaled ${daemon.length()} bytes, tailscale ${cli.length()} bytes")

            val prepared = RootShell.run("mkdir -p ${DeviceSetup.BIN_DIR} && chmod 700 ${DeviceSetup.BIN_DIR}")
            if (!prepared.ok) {
                return Outcome(
                    false,
                    "Could not create ${DeviceSetup.BIN_DIR}: ${prepared.output.take(300)}"
                )
            }

            // Stream each binary through `su` stdin. This needs nothing from the app sandbox
            // to be readable by root, and both files land with a rename, so a half-written
            // binary is never left behind for the wake script to execute.
            for ((name, file) in listOf("tailscaled" to daemon, "tailscale" to cli)) {
                note("writing $name (${file.length()} bytes) into ${DeviceSetup.BIN_DIR}")
                val write = RootShell.writeFileFrom("${DeviceSetup.BIN_DIR}/$name", file, mode = "700")
                if (!write.ok) {
                    return Outcome(
                        false,
                        "Writing $name into ${DeviceSetup.BIN_DIR} failed (exit ${write.exitCode}):\n" +
                            write.output.take(400)
                    )
                }
                val size = installedSize("${DeviceSetup.BIN_DIR}/$name")
                if (size != file.length()) {
                    return Outcome(
                        false,
                        "$name landed as $size bytes instead of ${file.length()}; " +
                            "the copy through root did not complete."
                    )
                }
            }
            RootShell.run("chown 0:0 ${DeviceSetup.BIN_DIR} ${DeviceSetup.BIN_DIR}/tailscaled ${DeviceSetup.BIN_DIR}/tailscale")

            val run = RootShell.run("${DeviceSetup.BIN_DIR}/tailscaled --version", timeoutMs = 20_000)
            note("tailscaled --version exit ${run.exitCode}: ${run.output.take(200)}")
            if (!run.ok) {
                return Outcome(false, "Installed both files, but tailscaled will not run:\n${run.output.take(400)}")
            }

            writeNotices(context)
            val version = installedVersion()
            if (version != VERSION) {
                return Outcome(false, "Installed, but the daemon reports '$version' instead of $VERSION.")
            }
            return Outcome(true, "Tailscale $VERSION installed in ${DeviceSetup.BIN_DIR} (from $source).")
        } finally {
            archive.delete()
            File(staging, "tailscaled").delete()
            File(staging, "tailscale").delete()
        }
    }

    /** Size of an installed file according to root, or -1 when it cannot be read. */
    private fun installedSize(path: String): Long {
        val result = RootShell.run("stat -c %s $path 2>/dev/null || wc -c < $path", timeoutMs = 10_000)
        return result.output.lineSequence()
            .mapNotNull { it.trim().toLongOrNull() }
            .firstOrNull() ?: -1L
    }

    private fun writeNotices(context: Context) {
        val license = context.assets.open("tailscale-LICENSE.txt").bufferedReader().use { it.readText() }
        RootShell.writePrivateFile("${DeviceSetup.BIN_DIR}/TAILSCALE-LICENSE", license, mode = "600")
        RootShell.writePrivateFile("${DeviceSetup.BIN_DIR}/VERSION", VERSION, mode = "600")
    }

    /** Copies the archive out of the APK. Used instead of [download] whenever it is present. */
    private fun copyBundled(
        context: Context,
        assetName: String,
        target: File,
        onProgress: (Long, Long) -> Unit
    ) {
        context.assets.open(assetName).use { input ->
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

    private fun download(archive: File, arch: String, onProgress: (Long, Long) -> Unit) {
        val connection = (URL(downloadUrl(arch)).openConnection() as HttpURLConnection).apply {
            connectTimeout = 20_000
            readTimeout = 90_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "RemoteDroid/$VERSION")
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
