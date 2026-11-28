package com.jeridj1.remotedroid.core

import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * Cryptographic primitives shared by both apps.
 *
 * ECDSA over NIST P-256 is used instead of Ed25519 because Android 12 (API 31, the
 * Moto G Pure build this project targets) has no platform Ed25519 provider, while
 * P-256 with SHA-256 is available on every supported Android release and on the JVM.
 */
object Crypto {

    const val SIGNATURE_ALGORITHM = "SHA256withECDSA"
    const val CURVE = "secp256r1"
    private const val KEY_ALGORITHM = "EC"
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"

    private val secureRandom = SecureRandom()

    /** Encoded key material: X.509 SubjectPublicKeyInfo and PKCS#8. */
    class EncodedKeyPair(val publicSpki: ByteArray, val privatePkcs8: ByteArray)

    fun generateKeyPair(): EncodedKeyPair {
        val generator = KeyPairGenerator.getInstance(KEY_ALGORITHM)
        generator.initialize(ECGenParameterSpec(CURVE), secureRandom)
        val pair = generator.generateKeyPair()
        return EncodedKeyPair(pair.public.encoded, pair.private.encoded)
    }

    fun sign(privatePkcs8: ByteArray, data: ByteArray): ByteArray {
        val key = KeyFactory.getInstance(KEY_ALGORITHM)
            .generatePrivate(PKCS8EncodedKeySpec(privatePkcs8))
        return Signature.getInstance(SIGNATURE_ALGORITHM).run {
            initSign(key)
            update(data)
            sign()
        }
    }

    /** Returns false for malformed keys or signatures rather than throwing. */
    fun verify(publicSpki: ByteArray, data: ByteArray, signature: ByteArray): Boolean = try {
        val key = KeyFactory.getInstance(KEY_ALGORITHM).generatePublic(X509EncodedKeySpec(publicSpki))
        Signature.getInstance(SIGNATURE_ALGORITHM).run {
            initVerify(key)
            update(data)
            verify(signature)
        }
    } catch (_: Exception) {
        false
    }

    fun isValidPublicKey(publicSpki: ByteArray): Boolean = try {
        KeyFactory.getInstance(KEY_ALGORITHM).generatePublic(X509EncodedKeySpec(publicSpki))
        true
    } catch (_: Exception) {
        false
    }

    /** Short, human-comparable identifier for a controller key: SHA256:AAAA-BBBB-... */
    fun fingerprint(publicSpki: ByteArray): String {
        val digest = base32(sha256(publicSpki)).take(32)
        val grouped = digest.chunked(4).joinToString("-")
        return "SHA256:$grouped"
    }

    fun sha256(data: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").digest(data)

    fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    fun randomBytes(count: Int): ByteArray = ByteArray(count).also(secureRandom::nextBytes)

    /** Length-independent comparison, used for passcode/HMAC tags. */
    fun constantTimeEquals(a: ByteArray, b: ByteArray): Boolean = MessageDigest.isEqual(a, b)

    fun base32(bytes: ByteArray): String {
        if (bytes.isEmpty()) return ""
        val out = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bitsLeft = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
            bitsLeft += 8
            while (bitsLeft >= 5) {
                out.append(BASE32_ALPHABET[(buffer shr (bitsLeft - 5)) and 0x1F])
                bitsLeft -= 5
            }
            buffer = buffer and ((1 shl bitsLeft) - 1)
        }
        if (bitsLeft > 0) {
            out.append(BASE32_ALPHABET[(buffer shl (5 - bitsLeft)) and 0x1F])
        }
        return out.toString()
    }

    /** Inverse of [base32]; returns null for anything outside the RFC 4648 base32 alphabet. */
    fun base32Decode(text: String): ByteArray? {
        val cleaned = text.trim().trimEnd('=').uppercase()
        if (cleaned.isEmpty()) return ByteArray(0)
        var buffer = 0
        var bitsLeft = 0
        val out = java.io.ByteArrayOutputStream()
        for (char in cleaned) {
            val value = BASE32_ALPHABET.indexOf(char)
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bitsLeft += 5
            if (bitsLeft >= 8) {
                out.write((buffer shr (bitsLeft - 8)) and 0xFF)
                bitsLeft -= 8
            }
            buffer = buffer and ((1 shl bitsLeft) - 1)
        }
        return out.toByteArray()
    }

    fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)

    fun unBase64(text: String): ByteArray = Base64.getDecoder().decode(text)
}
