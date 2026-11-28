package com.jeridj1.remotedroid.controller.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.OutputStream
import java.net.ServerSocket
import java.security.Signature

/**
 * Exercises the client against a stand-in for `adbd`: same handshake, same packet rules, one
 * shell stream. This is the closest this environment can get to the real phone without one.
 */
class AdbClientTest {

    @Test
    fun authenticatesThenRunsOneShellCommand() {
        val key = AdbKey.generate()
        val adbd = FakeAdbd(key)
        adbd.start()
        try {
            val client = AdbClient(key, connectTimeoutMs = 5_000, readTimeoutMs = 5_000)
            val output = client.shell("127.0.0.1", adbd.port, "echo hi")

            assertEquals("hello\nworld\n", output)
            adbd.await()
            assertTrue("token signature did not verify on the device side", adbd.signatureValid)
            assertTrue(adbd.publicKeyAccepted)
            assertEquals("shell:echo hi", adbd.service)
        } finally {
            adbd.close()
        }
    }

    @Test
    fun aRejectedKeyIsReportedClearly() {
        val key = AdbKey.generate()
        val adbd = FakeAdbd(key, acceptKey = false)
        adbd.start()
        try {
            val client = AdbClient(key, connectTimeoutMs = 5_000, readTimeoutMs = 5_000)
            val error = try {
                client.shell("127.0.0.1", adbd.port, "echo hi")
                null
            } catch (exception: Exception) {
                exception
            }
            assertTrue(error != null)
            assertTrue(error!!.message!!.contains("ADB key"))
            adbd.await()
        } finally {
            adbd.close()
        }
    }

    /** A single-use stand-in for adbd: handshake, OPEN/OKAY, two WRTE chunks, CLSE. */
    private class FakeAdbd(
        private val key: AdbKey?,
        private val acceptKey: Boolean = true
    ) {
        private val server = ServerSocket(0)
        private val worker = Thread { serve() }.apply { isDaemon = true }
        private var failure: Throwable? = null

        val port: Int get() = server.localPort
        @Volatile var signatureValid = false
        @Volatile var publicKeyAccepted = false
        @Volatile var service = ""

        fun start(): FakeAdbd {
            worker.start()
            return this
        }

        fun await() {
            worker.join(5_000)
            failure?.let { throw it }
        }

        fun close() = server.close()

        private fun serve() {
            try {
                server.accept().use { socket ->
                    socket.soTimeout = 5_000
                    val input = socket.getInputStream()
                    val output = socket.getOutputStream()

                    val connect = AdbPacket.read(input)
                    check(connect.command == Adb.A_CNXN) { "expected CNXN" }

                    val token = "0123456789abcdefghij".toByteArray()
                    send(output, AdbPacket(Adb.A_AUTH, Adb.AUTH_TOKEN, 0, token))

                    val signature = AdbPacket.read(input)
                    check(signature.command == Adb.A_AUTH) { "expected AUTH" }
                    check(signature.arg0 == Adb.AUTH_SIGNATURE) { "expected a signature" }
                    if (key != null) {
                        val verifier = Signature.getInstance("SHA1withRSA")
                        verifier.initVerify(key.publicKey)
                        verifier.update(token)
                        signatureValid = verifier.verify(signature.payload)
                    }

                    val secondToken = "zzzzzzzzzzzzzzzzzzzz".toByteArray()
                    send(output, AdbPacket(Adb.A_AUTH, Adb.AUTH_TOKEN, 0, secondToken))
                    val publicKey = AdbPacket.read(input)
                    check(publicKey.arg0 == Adb.AUTH_RSAPUBLICKEY) { "expected the public key" }
                    publicKeyAccepted = String(publicKey.payload, Charsets.UTF_8)
                        .endsWith(AdbKey.KEY_LABEL)

                    if (!acceptKey) {
                        // What adbd does when the owner has not approved the key: ask again,
                        // then drop the connexion.
                        send(output, AdbPacket(Adb.A_AUTH, Adb.AUTH_TOKEN, 0, secondToken))
                        socket.close()
                        return
                    }

                    send(output, AdbPacket(Adb.A_CNXN, Adb.VERSION, Adb.MAX_PAYLOAD))

                    val open = AdbPacket.read(input)
                    check(open.command == Adb.A_OPEN) { "expected OPEN" }
                    service = AdbPacket.serviceName(open.payload)

                    send(output, AdbPacket(Adb.A_OKAY, 1, open.arg0))
                    for (chunk in listOf("hello\r\n", "world\r\n")) {
                        send(output, AdbPacket(Adb.A_WRTE, 1, open.arg0, chunk.toByteArray()))
                        val ack = AdbPacket.read(input)
                        check(ack.command == Adb.A_OKAY) { "expected an acknowledgement" }
                        check(ack.arg0 == open.arg0) { "acknowledgement for the wrong stream" }
                    }
                    send(output, AdbPacket(Adb.A_CLSE, 1, open.arg0))
                }
            } catch (error: Throwable) {
                failure = error
            }
        }

        private fun send(output: OutputStream, packet: AdbPacket) {
            output.write(packet.encode())
            output.flush()
        }
    }
}
