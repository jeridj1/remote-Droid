package com.jeridj1.remotedroid.controller.adb

import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * A minimal ADB client: connect, authenticate with the controller's RSA key, run exactly one
 * shell command, read its output, disconnect.
 *
 * One connexion per command is deliberate. There is no background connection, no retry loop
 * and no keep-alive: if the command needs the channel, the channel is opened for that command
 * and closed afterwards. Old-style `shell:` is used instead of `shell,v2` because the only
 * thing needed is the command's text output, and the raw stream has one less layer to get
 * wrong on a device that cannot be reached from this environment.
 */
class AdbClient(
    private val key: AdbKey,
    private val connectTimeoutMs: Int = 5_000,
    private val readTimeoutMs: Int = 25_000
) {

    fun shell(host: String, port: Int, command: String): String {
        Socket().use { socket ->
            socket.tcpNoDelay = true
            socket.soTimeout = readTimeoutMs
            socket.connect(InetSocketAddress(host, port), connectTimeoutMs)
            handshake(socket)
            return runShell(socket, "shell:$command")
        }
    }

    // ------------------------------------------------------------- handshake

    private fun handshake(socket: Socket) {
        val out = socket.getOutputStream()
        val input = socket.getInputStream()

        out.write(AdbPacket(Adb.A_CNXN, Adb.VERSION, Adb.MAX_PAYLOAD, connectPayload()).encode())
        out.flush()

        var signaturesSent = 0
        var publicKeySent = false
        while (true) {
            val packet = AdbPacket.read(input)
            when (packet.command) {
                Adb.A_CNXN -> return
                Adb.A_AUTH -> {
                    if (packet.arg0 != Adb.AUTH_TOKEN) {
                        throw AdbException("Unexpected AUTH type ${packet.arg0}")
                    }
                    when {
                        signaturesSent < 1 -> {
                            signaturesSent++
                            out.write(AdbPacket(Adb.A_AUTH, Adb.AUTH_SIGNATURE, 0, key.signToken(packet.payload)).encode())
                        }
                        !publicKeySent -> {
                            publicKeySent = true
                            out.write(AdbPacket(Adb.A_AUTH, Adb.AUTH_RSAPUBLICKEY, 0, key.publicKeyPayload()).encode())
                        }
                        else -> throw AdbException(
                            "ellis rejected this controller's ADB key. Its key prompt may be waiting on the phone."
                        )
                    }
                    out.flush()
                }
                Adb.A_STLS -> throw AdbException("ellis requires ADB transport security; not supported")
                else -> throw AdbException("Unexpected ADB packet during handshake: ${packet.command}")
            }
        }
    }

    private fun connectPayload(): ByteArray {
        val banner = BANNER.toByteArray(Charsets.UTF_8)
        val buffer = ByteBuffer.allocate(banner.size + 1 + 8).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(banner).put(0)
        buffer.putInt(Adb.VERSION)
        buffer.putInt(Adb.MAX_PAYLOAD)
        return buffer.array()
    }

    // ------------------------------------------------------------- one command

    private fun runShell(socket: Socket, service: String): String {
        val out = socket.getOutputStream()
        val input = socket.getInputStream()
        val localId = LOCAL_STREAM_ID
        val serviceBytes = service.toByteArray(Charsets.UTF_8) + byteArrayOf(0)

        out.write(AdbPacket(Adb.A_OPEN, localId, 0, serviceBytes).encode())
        out.flush()

        val collected = ByteArrayOutputStream()
        var remoteId = 0
        while (true) {
            val packet = AdbPacket.read(input)
            when (packet.command) {
                Adb.A_OKAY -> if (remoteId == 0) remoteId = packet.arg1
                Adb.A_WRTE -> {
                    collected.write(packet.payload)
                    out.write(AdbPacket(Adb.A_OKAY, localId, packet.arg0).encode())
                    out.flush()
                }
                Adb.A_CLSE -> return normalize(collected.toByteArray().toString(Charsets.UTF_8))
                Adb.A_CNXN -> throw AdbException("ellis closed the connexion before answering")
                else -> throw AdbException("Unexpected ADB packet while streaming: ${packet.command}")
            }
        }
    }

    /** `shell:` allocates a pty, so output arrives with CRLF. Normalise it once, here. */
    private fun normalize(raw: String): String =
        raw.replace("\r\n", "\n").replace("\r", "")

    private companion object {
        const val BANNER = "host::features=shell_v2,cmd,stat_v2"
        const val LOCAL_STREAM_ID = 1
    }
}
