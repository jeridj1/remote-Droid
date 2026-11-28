package com.jeridj1.remotedroid.controller.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.Signature
import java.util.Base64

class AdbKeyTest {

    private val key = AdbKey.generate()

    @Test
    fun publicKeyPayloadHasTheShapeAdbdExpects() {
        val payload = String(key.publicKeyPayload(), Charsets.UTF_8)
        val parts = payload.split(' ')
        assertEquals(2, parts.size)
        assertEquals(AdbKey.KEY_LABEL, parts[1])

        val struct = Base64.getDecoder().decode(parts[0])
        assertEquals(524, struct.size)

        val buffer = ByteBuffer.wrap(struct).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(520, buffer.int)  // length of everything after the length field
    }

    @Test
    fun modulusIsEncodedAsSixtyFourLittleEndianWords() {
        val struct = ByteBuffer.wrap(Base64.getDecoder().decode(
            String(key.publicKeyPayload(), Charsets.UTF_8).split(' ')[0]
        )).order(ByteOrder.LITTLE_ENDIAN)
        struct.int // skip length
        struct.int // skip n0inv

        val modulusWords = IntArray(64) { struct.int }
        assertEquals(key.publicKey.modulus, AdbRsaPublicKey.fromLimbs(modulusWords))

        val rrWords = IntArray(64) { struct.int }
        val r = BigInteger.ONE.shiftLeft(2048)
        assertEquals(r.multiply(r).mod(key.publicKey.modulus), AdbRsaPublicKey.fromLimbs(rrWords))

        assertEquals(key.publicKey.publicExponent.toInt(), struct.int)
    }

    @Test
    fun n0invIsTheInverseOfTheLowWordModuloTwoToThe32() {
        val struct = ByteBuffer.wrap(Base64.getDecoder().decode(
            String(key.publicKeyPayload(), Charsets.UTF_8).split(' ')[0]
        )).order(ByteOrder.LITTLE_ENDIAN)
        struct.int
        val n0inv = struct.int.toLong() and 0xFFFFFFFFL
        val n0 = key.publicKey.modulus.mod(BigInteger.ONE.shiftLeft(32)).toLong() and 0xFFFFFFFFL

        // n0 * n0inv ≡ -1 (mod 2^32). Both operands are 32-bit, so their product overflows a
        // signed Long for about half of all keys; masking keeps the low 32 bits we care about.
        val product = (n0inv * n0) and 0xFFFFFFFFL
        assertEquals(0xFFFFFFFFL, product)
    }

    @Test
    fun tokenSignatureVerifiesWithThePublicKey() {
        val token = ByteArray(20) { it.toByte() }
        val signature = key.signToken(token)

        val verifier = Signature.getInstance("SHA1withRSA")
        verifier.initVerify(key.publicKey)
        verifier.update(token)
        assertTrue(verifier.verify(signature))

        verifier.initVerify(key.publicKey)
        verifier.update(ByteArray(20) { (it + 1).toByte() })
        assertFalse(verifier.verify(signature))
    }

    @Test
    fun keySurvivesAPkcs8RoundTrip() {
        val restored = AdbKey.fromPkcs8(key.pkcs8())
        assertEquals(key.publicKey.modulus, restored.publicKey.modulus)
        assertEquals(key.privateKey.modulus, restored.privateKey.modulus)
        assertNotNull(restored.publicKeyPayload())
    }

    @Test
    fun limbsAreLittleEndianEvenWhenTheHighWordIsEmpty() {
        val value = BigInteger.valueOf(0x01020304L)
        val words = AdbRsaPublicKey.limbs(value)
        assertEquals(0x01020304, words[0])
        assertEquals(0, words[1])
        assertEquals(value, AdbRsaPublicKey.fromLimbs(words))
    }
}
