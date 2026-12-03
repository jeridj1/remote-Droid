package com.jeridj1.remotedroid.device.pairing

import android.content.Context
import com.jeridj1.remotedroid.core.ControllerPairingResponse
import com.jeridj1.remotedroid.core.PairingLink
import com.jeridj1.remotedroid.device.root.DeviceSetup
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.SocketTimeoutException

/**
 * The device half of the one-tap pairing link.
 *
 * While the owner has the setup screen open this answers the controller's search on the local
 * network with the current pairing offer, and installs the answer it gets back. It is a plain
 * thread with a timeout, not a service: it starts because a button was tapped, it stops when it
 * pairs, when the offer expires, or when the screen goes away.
 */
class PairingLinkServer(
    private val context: Context,
    private val offerText: String,
    private val onEvent: (String) -> Unit,
    private val onPaired: (String) -> Unit
) {

    private val thread = Thread(::listen, "pairing-link")
    @Volatile private var socket: DatagramSocket? = null
    @Volatile private var stopped = false

    fun start() = thread.start()

    fun stop() {
        stopped = true
        socket?.close()
    }

    private fun listen() {
        val server = try {
            DatagramSocket(PairingLink.PORT)
        } catch (error: Exception) {
            onEvent("could not listen on port ${PairingLink.PORT} (${error.message})")
            return
        }
        socket = server
        server.soTimeout = 1_000
        val deadline = System.currentTimeMillis() + PairingLink.OFFER_LIFETIME_SECONDS * 1_000

        try {
            val buffer = ByteArray(PairingLink.MAX_DATAGRAM)
            while (!stopped && System.currentTimeMillis() < deadline) {
                val packet = DatagramPacket(buffer, buffer.size)
                try {
                    server.receive(packet)
                } catch (_: SocketTimeoutException) {
                    continue
                }
                if (stopped) return
                val request = String(packet.data, 0, packet.length, Charsets.UTF_8)

                var pairedTag: String? = null
                val reply = when {
                    PairingLink.isDiscover(request) -> {
                        onEvent("the S23 found this phone")
                        PairingLink.found(offerText)
                    }
                    isResponse(request) -> {
                        val answer = install(request)
                        if (answer.startsWith(PairingLink.OK_PREFIX)) {
                            pairedTag = PairingLink.tag(answer)
                        }
                        answer
                    }
                    else -> null
                }

                if (reply != null) {
                    val bytes = reply.toByteArray(Charsets.UTF_8)
                    server.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
                }
                pairedTag?.let {
                    onPaired(it)
                    return
                }
            }
            if (!stopped) onEvent("stopped listening; tap the button again to offer again")
        } catch (error: Exception) {
            if (!stopped) onEvent("Wi-Fi pairing stopped: ${error.message}")
        } finally {
            runCatching { server.close() }
        }
    }

    private fun isResponse(text: String): Boolean {
        val trimmed = text.trim()
        return trimmed.startsWith(ControllerPairingResponse.RESPONSE_PREFIX_2 + "|") ||
            trimmed.startsWith(ControllerPairingResponse.RESPONSE_PREFIX + "|")
    }

    private fun install(responseText: String): String = try {
        PairingHub.importResponse(context, responseText)
        val tag = DeviceSetup.secretFingerprint()
        onEvent("paired over Wi-Fi — wake tag $tag")
        PairingLink.ok(tag)
    } catch (error: Exception) {
        val message = error.message ?: "pairing failed"
        onEvent(message)
        PairingLink.fail(message)
    }
}
