package com.jeridj1.remotedroid.device.tailscale

import com.jeridj1.remotedroid.device.root.DeviceSetup
import com.jeridj1.remotedroid.device.root.RootShell

/**
 * The two one-shot provisioning actions that need root but no UI of their own: the single
 * interactive Tailscale sign-in and the USB-cable link. Both are plain shell scripts under
 * [DeviceSetup.ROOT_DIR]; nothing here keeps a process alive afterwards.
 */
object TailscaleSetup {

    private const val SIGN_IN_SCRIPT = "${DeviceSetup.ROOT_DIR}/tailscale-signin.sh"
    private const val USB_SCRIPT = "${DeviceSetup.ROOT_DIR}/usb-link.sh"

    /**
     * Runs the bounded sign-in script. It prints the login URL into `login.url` while it waits,
     * so [onWaiting] is polled by the caller; this call blocks for up to [timeoutSeconds] + 30.
     */
    fun signIn(timeoutSeconds: Int = 240): RootShellResult {
        val result = RootShell.run("sh $SIGN_IN_SCRIPT $timeoutSeconds", timeoutMs = (timeoutSeconds + 30) * 1000L)
        return RootShellResult(result.ok, result.output.ifBlank { "exit ${result.exitCode}" }, result.exitCode)
    }

    fun startUsbLink(): RootShellResult {
        val result = RootShell.run("sh $USB_SCRIPT", timeoutMs = 60_000)
        return RootShellResult(result.ok, result.output.ifBlank { "exit ${result.exitCode}" }, result.exitCode)
    }

    fun loginUrl(): String = DeviceSetup.loginUrl()

    fun sessionIp(): String = DeviceSetup.sessionIp()

    data class RootShellResult(val ok: Boolean, val message: String, val exitCode: Int)
}
