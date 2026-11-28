package com.jeridj1.remotedroid.device.cli

import com.jeridj1.remotedroid.core.AllowedOperations
import com.jeridj1.remotedroid.core.ExecutionResult
import com.jeridj1.remotedroid.core.PrivilegedExecutor
import com.jeridj1.remotedroid.device.capture.CapturePaths
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * The privileged half of the device, running as root inside the command process.
 *
 * Every operation maps to a fixed command line built here. Nothing from the request is
 * passed through as shell text: package names and paths are validated by
 * [com.jeridj1.remotedroid.core.OperationArguments] and quoted again before use.
 *
 * Capabilities that are not built yet answer [ExecutionResult.unsupported] instead of
 * pretending to work, so the controller shows the truth.
 */
class RootExecutor(private val directory: File) : PrivilegedExecutor {

    override fun execute(operation: String, arguments: Map<String, String>): ExecutionResult =
        try {
            when (operation) {
                AllowedOperations.DEVICE_STATUS -> deviceStatus()
                AllowedOperations.NETWORK_STATUS -> networkStatus()
                AllowedOperations.NETWORK_CONNECT -> shell("sh ${script("wake.sh")} manual")
                AllowedOperations.NETWORK_DISCONNECT -> shell("tailscale --socket=$DIR/tailscaled.sock down")
                AllowedOperations.APPS_LIST -> appsList()
                AllowedOperations.APPS_STOP -> appsStop(arguments.getValue("package"))
                AllowedOperations.FILES_LIST -> shell("ls -l ${quote(arguments.getValue("path"))}")
                AllowedOperations.FILES_PULL -> filesPull(arguments.getValue("path"))
                AllowedOperations.HARDWARE_USB_LIST -> shell(USB_LIST_SCRIPT)
                AllowedOperations.SESSION_CLOSE -> sessionClose()
                AllowedOperations.FILES_PUSH ->
                    ExecutionResult.unsupported("File push is not implemented yet; pull works.")
                AllowedOperations.ADB_ENABLE, AllowedOperations.ADB_DISABLE ->
                    ExecutionResult.unsupported(
                        "ADB *is* this command channel: toggling it would cut the session. " +
                            "wake.sh and session-stop.sh own that setting."
                    )
                AllowedOperations.SCREEN_START -> startScreenCapture()
                AllowedOperations.SCREEN_FRAME -> requestFrame(CapturePaths.SCREEN, SCREEN_SERVICE)
                AllowedOperations.SCREEN_STOP -> stopCapture(SCREEN_SERVICE, "Screen capture stopped")
                AllowedOperations.CAMERA_START -> startCameraCapture()
                AllowedOperations.CAMERA_FRAME -> requestFrame(CapturePaths.CAMERA, CAMERA_SERVICE)
                AllowedOperations.CAMERA_STOP -> stopCapture(CAMERA_SERVICE, "Camera capture stopped")
                else -> ExecutionResult.unsupported("Operation $operation has no device implementation")
            }
        } catch (error: Exception) {
            ExecutionResult.failed("${error.javaClass.simpleName}: ${error.message}")
        }

    // ------------------------------------------------------------------ reads

    private fun deviceStatus(): ExecutionResult {
        val battery = command("dumpsys battery")
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.startsWith("level:") }
            ?.removePrefix("level:")?.trim() ?: "unknown"

        val lines = listOf(
            "state ........ ${sessionState()}",
            "model ........ ${command("getprop ro.product.model")}",
            "android ...... ${command("getprop ro.build.version.release")}",
            "uptime ....... ${command("uptime").substringAfter("up", "").trim()}",
            "battery ...... $battery%",
            "tailnet ...... ${tailnetAddress().ifEmpty { "(no tunnel)" }}",
            "controller ... ${if (File(directory, "controller.active").isFile) "paired" else "none"}"
        )
        return ExecutionResult.ok(lines.joinToString("\n"))
    }

    private fun networkStatus(): ExecutionResult {
        val lines = listOf(
            "state ........ ${sessionState()}",
            "tailnet ...... ${tailnetAddress().ifEmpty { "(no tunnel)" }}",
            "adb .......... ${command("getprop service.adb.tcp.port").ifBlank { "-1" }}",
            "routes ....... " + command("ip -4 addr show tailscale0")
                .lineSequence()
                .map { it.trim() }
                .filter { it.startsWith("inet ") }
                .joinToString(", ") { it.removePrefix("inet ").substringBefore('/') }
        )
        return ExecutionResult.ok(lines.joinToString("\n"))
    }

    private fun appsList(): ExecutionResult {
        val foreground = command("dumpsys activity activities")
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.contains("ResumedActivity", ignoreCase = true) }
            ?: "(no resumed activity reported)"

        val installed = command("pm list packages -3")
            .lineSequence()
            .map { it.trim() }
            .filter { it.startsWith("package:") }
            .take(120)
            .joinToString("\n") { it.removePrefix("package:") }

        return ExecutionResult.ok("foreground: $foreground\n\ninstalled (user apps):\n$installed")
    }

    private fun filesPull(path: String): ExecutionResult {
        // Base64 so a pty cannot mangle binary bytes or line endings. Capped so one command
        // cannot turn into an unbounded transfer; files.push will lift the cap properly.
        val output = command("head -c $MAX_PULL_BYTES ${quote(path)} | base64 | tr -d '\\n'", timeoutMs = 30_000)
        if (output.isBlank()) return ExecutionResult.failed("Nothing was read from $path")
        return ExecutionResult.ok(output)
    }

    // ----------------------------------------------------------------- writes

    private fun appsStop(pkg: String): ExecutionResult {
        val output = command("am force-stop ${quote(pkg)}")
        return ExecutionResult.ok(output.ifBlank { "Stopped $pkg" })
    }

    /**
     * Stopping the session kills adbd, which is the channel this answer travels on. The stop
     * script is therefore detached first so it survives the disconnection, and this process
     * returns immediately.
     */
    private fun sessionClose(): ExecutionResult {
        ProcessBuilder("/system/bin/sh", "-c", "setsid sh ${script("session-stop.sh")} >/dev/null 2>&1 &")
            .start()
        return ExecutionResult.ok("Session is closing; ellis is going back to sleep.")
    }

    // ---------------------------------------------------------------- capture

    /**
     * The one visible step in the whole project: the system MediaProjection dialog needs a
     * person to tap Allow on ellis. The consent activity draws nothing itself.
     */
    private fun startScreenCapture(): ExecutionResult {
        val output = command("am start -n $SCREEN_CONSENT", timeoutMs = 15_000)
        return ExecutionResult.ok(
            "Consent dialog requested on ellis. Approve it once with the phone in hand, then the " +
                "screen can be viewed for the rest of this boot.\n" + output
        )
    }

    private fun startCameraCapture(): ExecutionResult {
        val output = command(
            "am start-foreground-service -n $CAMERA_SERVICE -a ${CapturePaths.ACTION_START}",
            timeoutMs = 15_000
        )
        return ExecutionResult.ok(
            output.ifBlank { "Camera service started on ellis; the camera indicator shows while it runs." }
        )
    }

    private fun stopCapture(component: String, message: String): ExecutionResult =
        ExecutionResult.ok(command("am stop-service -n $component").ifBlank { message })

    /**
     * Asks the capture service for one frame and waits for the stamp it writes.
     *
     * The stamp handshake exists because file mtimes only have one-second resolution: the
     * runner removes the stamp, requests a frame, and polls until it reappears. A bounded
     * poll, never a loop that outlives the request.
     */
    private fun requestFrame(kind: String, component: String): ExecutionResult {
        val frame = "$FRAMES/${CapturePaths.frameName(kind)}"
        val stamp = "$FRAMES/${CapturePaths.stampName(kind)}"
        val error = "$FRAMES/${CapturePaths.errorName(kind)}"

        val script = """
            rm -f $stamp $error
            am start-foreground-service -n $component -a ${CapturePaths.ACTION_FRAME} >/dev/null 2>&1
            i=0
            while [ ${'$'}i -lt $POLL_TICKS ]; do
              [ -f $stamp ] && break
              [ -f $error ] && break
              sleep 0.1
              i=${'$'}((i + 1))
            done
            if [ -f $error ]; then cat $error; exit 0; fi
            if [ ! -f $stamp ]; then echo "NOFRAME: no $kind frame arrived within ${'$'}((POLL_TICKS / 10))s."; exit 0; fi
            head -c $MAX_FRAME_BYTES $frame | base64 | tr -d '\n'
        """.trimIndent()

        val output = command(script, timeoutMs = 25_000)
        if (output.startsWith("NOFRAME:")) {
            return ExecutionResult.failed(output.removePrefix("NOFRAME:").trim())
        }
        if (!looksLikeBase64(output)) {
            return ExecutionResult.failed(output.ifBlank { "The $kind frame came back empty." })
        }
        return ExecutionResult.ok(output)
    }

    private fun looksLikeBase64(text: String): Boolean =
        text.length > 64 && text.all { it.isLetterOrDigit() || it == '+' || it == '/' || it == '=' }

    // ---------------------------------------------------------------- helpers

    private fun sessionState(): String =
        File(directory, "session.state").takeIf { it.isFile }?.readText()?.trim().orEmpty()
            .ifEmpty { "dormant" }

    private fun tailnetAddress(): String {
        val cli = File(directory, "bin/tailscale")
        if (!cli.canExecute()) return ""
        return command("${cli.absolutePath} --socket=$DIR/tailscaled.sock ip -4", timeoutMs = 8_000)
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotEmpty() }
            ?: ""
    }

    private fun script(name: String): String = File(directory, name).absolutePath

    private fun shell(command: String): ExecutionResult {
        val output = command(command)
        return if (output.isBlank()) ExecutionResult.ok("done") else ExecutionResult.ok(output)
    }

    private fun command(line: String, timeoutMs: Long = 15_000): String = try {
        val process = ProcessBuilder("/system/bin/sh", "-c", line)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }.trim()
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            "$output\n(timed out after ${timeoutMs}ms)"
        } else {
            output
        }
    } catch (error: Exception) {
        "${error.javaClass.simpleName}: ${error.message}"
    }

    /** Single-quote for the shell; the value is already validated, this is the belt. */
    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    private companion object {
        const val DIR = "/data/adb/remotedroid"
        const val MAX_PULL_BYTES = 65536
        const val MAX_FRAME_BYTES = 700_000
        const val POLL_TICKS = 40
        const val FRAMES = "/storage/emulated/0/Android/data/com.jeridj1.remotedroid.device/files/frames"
        const val PACKAGE = "com.jeridj1.remotedroid.device"
        const val SCREEN_CONSENT = "$PACKAGE/.capture.ScreenConsentActivity"
        const val SCREEN_SERVICE = "$PACKAGE/.capture.ScreenCaptureService"
        const val CAMERA_SERVICE = "$PACKAGE/.capture.CameraCaptureService"

        val USB_LIST_SCRIPT = """
            for d in /sys/bus/usb/devices/*; do
              if [ -f "${'$'}d/idVendor" ]; then
                printf '%s  %s:%s  %s\n' "${'$'}d" \
                  "${'$'}(cat ${'$'}d/idVendor 2>/dev/null)" \
                  "${'$'}(cat ${'$'}d/idProduct 2>/dev/null)" \
                  "${'$'}(cat ${'$'}d/product 2>/dev/null)"
              fi
            done
        """.trimIndent()
    }
}
