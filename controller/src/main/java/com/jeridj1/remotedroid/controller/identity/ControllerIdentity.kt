package com.jeridj1.remotedroid.controller.identity

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import com.jeridj1.remotedroid.core.Crypto
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.spec.ECGenParameterSpec
import java.util.Base64

/**
 * The controller's identity: a P-256 key generated inside Android Keystore. The private key
 * is never exported and never leaves the S23; only the public half is shared during pairing.
 */
object ControllerIdentity {

    private const val PROVIDER = "AndroidKeyStore"
    private const val ALIAS = "remote_droid_controller"

    private fun keyStore(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    fun ensureKey(): Boolean = try {
        val store = keyStore()
        if (!store.containsAlias(ALIAS)) {
            val generator = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_EC, PROVIDER)
            generator.initialize(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                )
                    .setAlgorithmParameterSpec(ECGenParameterSpec(Crypto.CURVE))
                    .setDigests(KeyProperties.DIGEST_SHA256)
                    .build()
            )
            generator.generateKeyPair()
        }
        true
    } catch (_: Exception) {
        false
    }

    fun publicSpkiBase64(): String? {
        val certificate = keyStore().getCertificate(ALIAS) ?: return null
        return Base64.getEncoder().encodeToString(certificate.publicKey.encoded)
    }

    fun fingerprint(): String? {
        val certificate = keyStore().getCertificate(ALIAS) ?: return null
        return Crypto.fingerprint(certificate.publicKey.encoded)
    }

    fun sign(data: ByteArray): ByteArray? = try {
        val key = keyStore().getKey(ALIAS, null) as? PrivateKey ?: return null
        Signature.getInstance(Crypto.SIGNATURE_ALGORITHM).run {
            initSign(key)
            update(data)
            sign()
        }
    } catch (_: Exception) {
        null
    }
}
