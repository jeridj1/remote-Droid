package com.jeridj1.remotedroid.controller.adb

import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * The wire vocabulary of the ADB protocol.
 *
 * Remote Droid does not open a new listener on ellis. The session already has exactly one
 * authenticated channel — the ADB port that `wake.sh` exposes on the tailnet — so commands
 * ride that channel. Nothing here is Remote Droid specific: this is the packet layer of
 * ADB as documented in `protocol.txt` in the platform's `packages/modules/adb`.
 */
object Adb {
    const val A_SYNC = 0x434e5953
    const val A_CNXN = 0x4e584e43
    const val A_OPEN = 0x4e45504f
    const val A_OKAY = 0x59414b4f
    const val A_CLSE = 0x45534c43
    const val A_WRTE = 0x45545257
    const val A_AUTH = 0x48545541
    const val A_STLS = 0x534c5453

    const val AUTH_TOKEN = 1
    const val AUTH_SIGNATURE = 2
    const val AUTH_RSAPUBLICKEY = 3

    const val VERSION = 0x01000000
    const val MAX_PAYLOAD = 4096
    const val HEADER_SIZE = 24
}

class AdbException(message: String) : IOException(message)

/** One ADB message: a 24 byte header followed by `data_length` payload bytes. */
class AdbPacket(
    val command: Int,
    val arg0: Int,
    val arg1: Int,
    val payload: ByteArray = ByteArray(0)
) {

    fun encode(): ByteArray {
        val buffer = ByteBuffer.allocate(Adb.HEADER_SIZE + payload.size).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(command)
        buffer.putInt(arg0)
        buffer.putInt(arg1)
        buffer.putInt(payload.size)
        buffer.putInt(checksum(payload))
        buffer.putInt(command.inv())
        buffer.put(payload)
        return buffer.array()
    }

    companion object {
        /** Unsigned 32-bit sum of the payload bytes, as ADB defines it. */
        fun checksum(payload: ByteArray): Int {
            var sum = 0L
            for (byte in payload) sum += (byte.toLong() and 0xFF)
            return (sum and 0xFFFFFFFFL).toInt()
        }

        fun read(input: InputStream): AdbPacket {
            val header = readFully(input, Adb.HEADER_SIZE)
            val buffer = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
            val command = buffer.int
            val arg0 = buffer.int
            val arg1 = buffer.int
            val length = buffer.int
            val expectedChecksum = buffer.int
            val magic = buffer.int

            if (magic != command.inv()) {
                throw AdbException("Bad ADB packet magic")
            }
            if (length < 0 || length > 1024 * 1024) {
                throw AdbException("Bad ADB payload length $length")
            }
            val payload = readFully(input, length)
            if (checksum(payload) != expectedChecksum) {
                throw AdbException("ADB payload checksum mismatch")
            }
            return AdbPacket(command, arg0, arg1, payload)
        }

        fun serviceName(payload: ByteArray): String =
            String(payload, Charsets.UTF_8).trimEnd('\u0000')

        private fun readFully(input: InputStream, count: Int): ByteArray {
            val out = ByteArray(count)
            var offset = 0
            while (offset < count) {
                val read = input.read(out, offset, count - offset)
                if (read < 0) throw EOFException("ADB connection closed after $offset of $count bytes")
                offset += read
            }
            return out
        }
    }
}
