package com.jeridj1.remotedroid.controller.net

import java.net.InetSocketAddress
import java.net.Socket

/**
 * One-shot reachability check for the live status indicator. It opens a TCP connection to
 * the ADB port on ellis's tailnet name and closes it immediately; it never keeps a
 * connection open on its own.
 */
object TailnetProbe {

    const val ADB_PORT = 5555

    fun isReachable(host: String, port: Int = ADB_PORT, timeoutMs: Int = 1_800): Boolean {
        if (host.isBlank()) return false
        return try {
            Socket().use { socket ->
                socket.connect(InetSocketAddress(host, port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }
}
