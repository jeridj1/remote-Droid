package com.jeridj1.remotedroid.core

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CryptoTest {

    @Test
    fun signatureVerifiesWithTheMatchingPublicKey() {
        val keys = Crypto.generateKeyPair()
        val data = "device.status|ellis".toByteArray()
        val signature = Crypto.sign(keys.privatePkcs8, data)
        assertTrue(Crypto.verify(keys.publicSpki, data, signature))
    }

    @Test
    fun tamperedPayloadDoesNotVerify() {
        val keys = Crypto.generateKeyPair()
        val signature = Crypto.sign(keys.privatePkcs8, "amount=1".toByteArray())
        assertFalse(Crypto.verify(keys.publicSpki, "amount=2".toByteArray(), signature))
    }

    @Test
    fun signatureFromAnotherKeyDoesNotVerify() {
        val signer = Crypto.generateKeyPair()
        val other = Crypto.generateKeyPair()
        val data = "hello".toByteArray()
        val signature = Crypto.sign(signer.privatePkcs8, data)
        assertFalse(Crypto.verify(other.publicSpki, data, signature))
    }

    @Test
    fun malformedKeysAndSignaturesReturnFalseInsteadOfThrowing() {
        val keys = Crypto.generateKeyPair()
        assertFalse(Crypto.verify(ByteArray(10), "x".toByteArray(), ByteArray(10)))
        assertFalse(Crypto.verify(keys.publicSpki, "x".toByteArray(), ByteArray(10)))
        assertFalse(Crypto.isValidPublicKey(ByteArray(64) { 0x33 }))
    }

    @Test
    fun fingerprintIsStableAndReadable() {
        val keys = Crypto.generateKeyPair()
        val fingerprint = Crypto.fingerprint(keys.publicSpki)
        assertEquals(fingerprint, Crypto.fingerprint(keys.publicSpki))
        assertTrue(fingerprint.startsWith("SHA256:"))
        assertEquals("SHA256:".length + 32 + 7, fingerprint.length)
        assertFalse(fingerprint == Crypto.fingerprint(Crypto.generateKeyPair().publicSpki))
    }

    @Test
    fun base32RoundTrips() {
        for (size in listOf(1, 2, 8, 20, 32, 64)) {
            val bytes = Crypto.randomBytes(size)
            val decoded = Crypto.base32Decode(Crypto.base32(bytes))
            assertArrayEquals(bytes, decoded)
        }
    }

    @Test
    fun base32RejectsCharactersOutsideTheAlphabet() {
        assertEquals(null, Crypto.base32Decode("ABC1"))
        assertEquals(0, Crypto.base32Decode("")?.size)
    }

    @Test
    fun hmacIsKeyedAndDeterministic() {
        val key = ByteArray(32) { it.toByte() }
        val data = "RD-WAKE-1|+15551234567|3".toByteArray()
        val first = Crypto.hmacSha256(key, data)
        assertArrayEquals(first, Crypto.hmacSha256(key, data))
        assertFalse(first.contentEquals(Crypto.hmacSha256(ByteArray(32) { (it + 1).toByte() }, data)))
        assertEquals(32, first.size)
    }

    @Test
    fun constantTimeEqualsBehavesLikeEquality() {
        assertTrue(Crypto.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 3)))
        assertFalse(Crypto.constantTimeEquals(byteArrayOf(1, 2, 3), byteArrayOf(1, 2, 4)))
        assertFalse(Crypto.constantTimeEquals(byteArrayOf(1, 2), byteArrayOf(1, 2, 3)))
    }
}
