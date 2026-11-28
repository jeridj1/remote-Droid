package com.jeridj1.remotedroid.controller.adb

import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.PublicKey
import java.security.Signature
import java.security.interfaces.RSAPrivateKey
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * The controller's ADB host key.
 *
 * This is a second, separate identity from the P-256 command key: ADB needs RSA-2048 with
 * SHA-1 token signatures, which Android Keystore does not reliably allow. The private half
 * is stored in the app's private directory (0600) and authorizes only the transport. What a
 * command is allowed to *do* is still decided by the P-256 envelope on the device, so
 * stealing this key gains the ability to talk to `adbd` and nothing more.
 */
class AdbKey(val privateKey: RSAPrivateKey, val publicKey: RSAPublicKey) {

    /** ADB's handshake: PKCS#1 v1.5 signature over the SHA-1 digest of the token. */
    fun signToken(token: ByteArray): ByteArray =
        Signature.getInstance("SHA1withRSA").run {
            initSign(privateKey)
            update(token)
            sign()
        }

    /** The `AUTH(RSAPUBLICKEY)` payload: base64 of the ADB key struct plus a user label. */
    fun publicKeyPayload(): ByteArray {
        val encoded = Base64.getEncoder().encodeToString(AdbRsaPublicKey.encode(publicKey))
        return "$encoded $KEY_LABEL".toByteArray(Charsets.UTF_8)
    }

    fun pkcs8(): ByteArray = privateKey.encoded

    companion object {
        const val KEY_SIZE = 2048
        const val KEY_LABEL = "remotedroid@controller"

        fun generate(): AdbKey {
            val generator = KeyPairGenerator.getInstance("RSA")
            generator.initialize(KEY_SIZE)
            val pair = generator.generateKeyPair()
            return AdbKey(pair.private as RSAPrivateKey, pair.public as RSAPublicKey)
        }

        fun fromPkcs8(encoded: ByteArray): AdbKey {
            val factory = KeyFactory.getInstance("RSA")
            val privateKey = factory.generatePrivate(PKCS8EncodedKeySpec(encoded)) as RSAPrivateKey
            val publicKey = toPublic(privateKey) as RSAPublicKey
            return AdbKey(privateKey, publicKey)
        }

        /** Derives the public half from the PKCS#8 private key (RSAPrivateCrtKey carries it). */
        private fun toPublic(key: PrivateKey): PublicKey {
            val crt = key as java.security.interfaces.RSAPrivateCrtKey
            val spec = java.security.spec.RSAPublicKeySpec(crt.modulus, crt.publicExponent)
            return KeyFactory.getInstance("RSA").generatePublic(spec)
        }

        /** Only used by tests: re-imports the public half from X.509 bytes. */
        fun publicFromX509(encoded: ByteArray): RSAPublicKey =
            KeyFactory.getInstance("RSA").generatePublic(X509EncodedKeySpec(encoded)) as RSAPublicKey
    }
}

/**
 * ADB's `RSAPublicKey` struct, which is what `adbd` stores in `adb_keys`:
 *
 * ```
 * uint32 len;        // length of the material that follows the length field
 * uint32 n0inv;      // -1 / n[0] mod 2^32
 * uint32 modulus[64];// little endian 32-bit words
 * uint32 rr[64];     // R^2 mod n, R = 2^2048
 * uint32 exponent;
 * ```
 *
 * 524 bytes in total for a 2048-bit key. Getting `n0inv`, `rr` or the limb order wrong makes
 * the device reject the key, so they are computed here rather than copied from anywhere.
 */
object AdbRsaPublicKey {

    private const val KEY_WORDS = 64
    private const val STRUCT_SIZE = 4 + 4 + KEY_WORDS * 4 + KEY_WORDS * 4 + 4

    fun encode(key: RSAPublicKey): ByteArray {
        val modulus = key.modulus
        require(modulus.signum() > 0) { "Invalid RSA modulus" }
        require(modulus.bitLength() <= AdbKey.KEY_SIZE) { "ADB keys are at most 2048 bits" }
        require(key.publicExponent.signum() > 0) { "Invalid RSA exponent" }

        val r32 = BigInteger.ONE.shiftLeft(32)
        val r = BigInteger.ONE.shiftLeft(2048)
        val rr = r.multiply(r).mod(modulus)
        val n0inv = r32.subtract(modulus.mod(r32)).modInverse(r32)

        val buffer = ByteBuffer.allocate(STRUCT_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putInt(4 + KEY_WORDS * 4 + KEY_WORDS * 4 + 4)
        buffer.putInt(n0inv.toInt())
        for (word in limbs(modulus)) buffer.putInt(word)
        for (word in limbs(rr)) buffer.putInt(word)
        buffer.putInt(key.publicExponent.toInt())
        return buffer.array()
    }

    /** The value as 64 little-endian 32-bit words; the value must fit in 2048 bits. */
    internal fun limbs(value: BigInteger): IntArray {
        val bigEndian = ByteArray(KEY_WORDS * 4)
        require(value.bitLength() <= KEY_WORDS * 32) { "Value does not fit in 2048 bits" }
        // BigInteger.toByteArray() is two's complement, so a 2048-bit value can come back as
        // 257 bytes with a leading zero sign byte. Keep the low 256 bytes.
        val raw = value.toByteArray().takeLast(bigEndian.size).toByteArray()
        System.arraycopy(raw, 0, bigEndian, bigEndian.size - raw.size, raw.size)
        val words = IntArray(KEY_WORDS)
        for (index in 0 until KEY_WORDS) {
            val offset = bigEndian.size - (index + 1) * 4
            words[index] = ((bigEndian[offset].toInt() and 0xFF) shl 24) or
                ((bigEndian[offset + 1].toInt() and 0xFF) shl 16) or
                ((bigEndian[offset + 2].toInt() and 0xFF) shl 8) or
                (bigEndian[offset + 3].toInt() and 0xFF)
        }
        return words
    }

    /** Inverse of [limbs], used by the tests to prove the layout round-trips. */
    internal fun fromLimbs(words: IntArray): BigInteger {
        val bigEndian = ByteArray(words.size * 4)
        for (index in words.indices) {
            val offset = bigEndian.size - (index + 1) * 4
            val word = words[index]
            bigEndian[offset] = ((word ushr 24) and 0xFF).toByte()
            bigEndian[offset + 1] = ((word ushr 16) and 0xFF).toByte()
            bigEndian[offset + 2] = ((word ushr 8) and 0xFF).toByte()
            bigEndian[offset + 3] = (word and 0xFF).toByte()
        }
        return BigInteger(1, bigEndian)
    }
}
