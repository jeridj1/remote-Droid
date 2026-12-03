package com.jeridj1.remotedroid.device.root

import android.util.Base64
import java.io.File
import java.util.concurrent.TimeUnit

data class ShellResult(val exitCode: Int, val output: String) {
    val ok: Boolean get() = exitCode == 0
}

/**
 * Thin, non-interactive bridge to Magisk's `su`.
 *
 * Every call is a one-shot command with a timeout: nothing is left running in the
 * background, nothing is retried, and no supervisor process is created. The root scripts
 * this launches are responsible for detaching the session work themselves.
 */
object RootShell {

    private const val SU = "su"

    fun isRootAvailable(): Boolean =
        run("id -u", timeoutMs = 5_000).output.trim() == "0"

    fun run(command: String, timeoutMs: Long = 20_000): ShellResult = try {
        val process = ProcessBuilder(SU, "-c", command)
            .redirectErrorStream(true)
            .start()
        val output = process.inputStream.bufferedReader().use { it.readText() }
        if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS)) {
            process.destroyForcibly()
            ShellResult(-1, output.trim() + "\n(timed out after ${timeoutMs}ms)")
        } else {
            ShellResult(process.exitValue(), output.trim())
        }
    } catch (error: Exception) {
        ShellResult(-1, error.message ?: error.toString())
    }

    /** Writes [content] to [path] with [mode] via base64 so quoting cannot corrupt it. */
    fun writePrivateFile(path: String, content: String, mode: String = "600"): ShellResult {
        val encoded = Base64.encodeToString(content.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val directory = path.substringBeforeLast('/')
        return run("mkdir -p $directory && echo $encoded | base64 -d > $path && chmod $mode $path")
    }

    /** Appends one line to [path] via base64, so quoting in the line cannot break the shell. */
    fun appendLine(path: String, line: String): ShellResult {
        val encoded = Base64.encodeToString((line + "\n").toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val directory = path.substringBeforeLast('/')
        return run("mkdir -p $directory && echo $encoded | base64 -d >> $path")
    }

    fun readPrivateFile(path: String): String {
        val result = run("cat $path", timeoutMs = 6_000)
        return if (result.ok) result.output else ""
    }

    /**
     * Streams a local file into [path] through the root process instead of having root read
     * the app's own storage. Used for the multi-megabyte Tailscale binaries, where the app's
     * staging directory may not be readable from the `su` domain.
     */
    fun writeFileFrom(path: String, source: File, mode: String = "600"): ShellResult {
        val directory = path.substringBeforeLast('/')
        val staging = "$path.installing"
        val command = "mkdir -p $directory && cat > $staging && chmod $mode $staging && mv $staging $path"
        return try {
            val process = ProcessBuilder(SU, "-c", command)
                .redirectErrorStream(true)
                .start()
            process.outputStream.use { output ->
                source.inputStream().use { input -> input.copyTo(output, 256 * 1024) }
            }
            val text = process.inputStream.bufferedReader().use { it.readText() }
            if (!process.waitFor(180, TimeUnit.SECONDS)) {
                process.destroyForcibly()
                ShellResult(-1, text.trim() + "\n(timed out)")
            } else {
                ShellResult(process.exitValue(), text.trim())
            }
        } catch (error: Exception) {
            ShellResult(-1, error.message ?: error.toString())
        }
    }
}
