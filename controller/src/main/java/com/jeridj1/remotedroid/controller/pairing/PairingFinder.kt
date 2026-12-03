package com.jeridj1.remotedroid.controller.pairing

import android.content.Context
import android.net.wifi.WifiManager
import com.jeridj1.remotedroid.core.DevicePairingOffer
import com.jeridj1.remotedroid.core.PairingLink
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.SocketTimeoutException

/**
 * The controller half of the one-tap pairing link.
 *
 * One broadcast on the local network, one answer with ellis's offer, one answer back with this
 * phone's key and wake secret. No address to look up, no code to copy, and the tag ellis reports
 * is compared with this phone's own before the pairing is called done.
 */
class PairingFinder(private val context: Context) {

    data class Found(
        /** ellis's address on the local network the search answer came from. */
        val address: String,
        val offer: DevicePairingOffer
    )

    sealed interface Result {
        data class Paired(val wakeTag: String) : Result
        data class Rejected(val message: String) : Result
        data class Unreachable(val message: String) : Result
    }

    /** Broadcasts for [seconds] and returns every phone that answered with an offer. */
    fun discover(seconds: Int = 6, onEvent: (String) -> Unit = {}): List<Found> {
        val found = LinkedHashMap<String, Found>()
        val lock = multicastLock()
        try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                socket.soTimeout = 400
                val target = InetAddress.getByName("255.255.255.255")
                val search = PairingLink.DISCOVER.toByteArray(Charsets.UTF_8)
                val deadline = System.currentTimeMillis() + seconds * 1_000L
                var nextSearch = 0L
                val buffer = ByteArray(PairingLink.MAX_DATAGRAM)

                while (System.currentTimeMillis() < deadline) {
                    if (System.currentTimeMillis() >= nextSearch) {
                        runCatching {
                            socket.send(DatagramPacket(search, search.size, target, PairingLink.PORT))
                        }
                        nextSearch = System.currentTimeMillis() + 800
                    }
                    val packet = DatagramPacket(buffer, buffer.size)
                    try {
                        socket.receive(packet)
                    } catch (_: SocketTimeoutException) {
                        continue
                    }
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    val offerText = PairingLink.offer(text) ?: continue
                    val offer = try {
                        DevicePairingOffer.decode(offerText)
                    } catch (_: IllegalArgumentException) {
                        continue
                    }
                    if (found.containsKey(offer.deviceId)) continue
                    val address = packet.address.hostAddress ?: continue
                    found[offer.deviceId] = Found(address, offer)
                    onEvent("found ${offer.deviceId} at $address")
                }
            }
        } catch (error: Exception) {
            onEvent("search failed: ${error.message}")
        } finally {
            runCatching { lock?.release() }
        }
        return found.values.toList()
    }

    /** Hands the response to ellis and returns the wake tag it reports back. */
    fun send(address: String, responseText: String): Result {
        val bytes = responseText.toByteArray(Charsets.UTF_8)
        val host = try {
            InetAddress.getByName(address)
        } catch (error: Exception) {
            return Result.Unreachable(error.message ?: "bad address")
        }
        var lastError = "no answer"
        repeat(3) {
            try {
                DatagramSocket().use { socket ->
                    socket.soTimeout = 3_000
                    socket.send(DatagramPacket(bytes, bytes.size, host, PairingLink.PORT))
                    val buffer = ByteArray(PairingLink.MAX_DATAGRAM)
                    val packet = DatagramPacket(buffer, buffer.size)
                    socket.receive(packet)
                    val text = String(packet.data, 0, packet.length, Charsets.UTF_8)
                    PairingLink.tag(text)?.let { return Result.Paired(it) }
                    PairingLink.message(text)?.let { return Result.Rejected(it) }
                    lastError = "unexpected answer from ellis"
                }
            } catch (error: Exception) {
                lastError = error.message ?: error.toString()
            }
        }
        return Result.Unreachable(lastError)
    }

    /**
     * Android only delivers broadcast and multicast traffic to an app that holds one of these.
     * Released as soon as the search is over, so nothing is held while the app is idle.
     */
    private fun multicastLock(): WifiManager.MulticastLock? = try {
        val wifi = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        wifi.createMulticastLock("remote-droid-pairing").apply {
            setReferenceCounted(false)
            acquire()
        }
    } catch (_: Exception) {
        null
    }
}
