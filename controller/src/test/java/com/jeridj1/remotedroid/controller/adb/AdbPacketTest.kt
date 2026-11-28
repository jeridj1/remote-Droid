package com.jeridj1.remotedroid.controller.adb

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AdbPacketTest {

    @Test
    fun packetRoundTripsThroughAByteStream() {
        val original = AdbPacket(Adb.A_WRTE, 1, 2, "hello".toByteArray())
        val decoded = AdbPacket.read(ByteArrayInputStream(original.encode()))

        assertEquals(Adb.A_WRTE, decoded.command)
        assertEquals(1, decoded.arg0)
        assertEquals(2, decoded.arg1)
        assertArrayEquals("hello".toByteArray(), decoded.payload)
    }

    @Test
    fun emptyPayloadIsValid() {
        val decoded = AdbPacket.read(ByteArrayInputStream(AdbPacket(Adb.A_CLSE, 1, 9).encode()))
        assertEquals(0, decoded.payload.size)
        assertEquals(Adb.A_CLSE, decoded.command)
    }

    @Test
    fun headerLayoutMatchesTheDocumentedProtocol() {
        val bytes = AdbPacket(Adb.A_OPEN, 3, 4, byteArrayOf(1, 2, 3)).encode()
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)

        assertEquals(Adb.A_OPEN, buffer.int)
        assertEquals(3, buffer.int)
        assertEquals(4, buffer.int)
        assertEquals(3, buffer.int)
        assertEquals(6, buffer.int)                 // checksum = 1 + 2 + 3
        assertEquals(Adb.A_OPEN.inv(), buffer.int)  // magic
        assertEquals(Adb.HEADER_SIZE + 3, bytes.size)
    }

    @Test
    fun checksumIsTheUnsignedByteSum() {
        assertEquals(0, AdbPacket.checksum(ByteArray(0)))
        assertEquals(0xFF, AdbPacket.checksum(byteArrayOf(0xFF.toByte())))
        assertEquals(510, AdbPacket.checksum(byteArrayOf(0xFF.toByte(), 0xFF.toByte())))
        assertEquals(514, AdbPacket.checksum(byteArrayOf(0xFF.toByte(), 0xFF.toByte(), 0x04)))
    }

    @Test
    fun badMagicIsRefused() {
        val bytes = AdbPacket(Adb.A_OKAY, 1, 1).encode()
        bytes[20] = 0x00
        assertThrows(AdbException::class.java) {
            AdbPacket.read(ByteArrayInputStream(bytes))
        }
    }

    @Test
    fun corruptPayloadIsRefused() {
        val bytes = AdbPacket(Adb.A_WRTE, 1, 1, "abc".toByteArray()).encode()
        bytes[Adb.HEADER_SIZE] = 'z'.code.toByte()
        assertThrows(AdbException::class.java) {
            AdbPacket.read(ByteArrayInputStream(bytes))
        }
    }

    @Test
    fun truncatedHeaderIsRefused() {
        assertThrows(EOFException::class.java) {
            AdbPacket.read(ByteArrayInputStream(ByteArray(10)))
        }
    }

    @Test
    fun serviceNameDropsTheTrailingNul() {
        val payload = "shell:echo hi".toByteArray() + byteArrayOf(0)
        assertEquals("shell:echo hi", AdbPacket.serviceName(payload))
    }
}
