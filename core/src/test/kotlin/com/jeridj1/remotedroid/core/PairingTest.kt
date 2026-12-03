package com.jeridj1.remotedroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingTest {

    private val now = 1_800_000_000L
    private val store = AuthorizedControllerStore(InMemoryKeyValueStore())
    private val coordinator = PairingCoordinator(store)

    private fun offer(at: Long = now) = coordinator.createOffer(
        deviceId = "ellis-01",
        deviceName = "Moto G Pure",
        tailnetHost = "ellis.tailnet.ts.net",
        nowEpochSeconds = at
    )

    private fun response(
        offer: DevicePairingOffer,
        key: Crypto.EncodedKeyPair,
        label: String = "S23 Ultra",
        secret: String = ControllerPairingResponse.newWakeSecret()
    ) = ControllerPairingResponse(offer.nonce, Crypto.base64(key.publicSpki), label, secret)

    @Test
    fun nothingIsAuthorizedInitially() {
        assertNull(store.active())
        assertFalse(store.isAuthorized("SHA256:AAAA-BBBB-CCCC-DDDD-EEEE-FFFF-GGGG-HHHH"))
    }

    @Test
    fun pairingStoresTheKeyAndDerivesTheFingerprint() {
        val pending = offer()
        val key = Crypto.generateKeyPair()
        val outcome = coordinator.accept(pending, response(pending, key), now)
        assertEquals(Crypto.fingerprint(key.publicSpki), outcome.controller.fingerprint)
        assertEquals(outcome.controller.fingerprint, store.active()?.fingerprint)
        assertTrue(store.isAuthorized(outcome.controller.fingerprint))
    }

    @Test
    fun pairingCarriesTheWakeSecretToTheDevice() {
        val pending = offer()
        val key = Crypto.generateKeyPair()
        val secret = ControllerPairingResponse.newWakeSecret()
        val outcome = coordinator.accept(pending, response(pending, key, secret = secret), now)
        assertEquals(32, outcome.wakeSecret.size)
        assertEquals(secret, Crypto.base64(outcome.wakeSecret))

        val body = SmsWake.compose(outcome.wakeSecret, "+15551234567", 1)
        assertEquals(
            WakeDecision.Accepted(1),
            SmsWake.verify(outcome.wakeSecret, setOf("+15551234567"), "+15551234567", body, 0)
        )
    }

    @Test
    fun rePairingAReplacementPhoneReplacesTheOnlyActiveKey() {
        val firstOffer = offer()
        val first = Crypto.generateKeyPair()
        val firstOutcome = coordinator.accept(firstOffer, response(firstOffer, first), now)

        val secondOffer = offer(now + 60)
        val second = Crypto.generateKeyPair()
        val secondOutcome = coordinator.accept(
            secondOffer,
            response(secondOffer, second, label = "S23 replacement"),
            now + 60
        )

        assertEquals(Crypto.fingerprint(second.publicSpki), store.active()?.fingerprint)
        assertFalse(store.isAuthorized(firstOutcome.controller.fingerprint))
        assertTrue(store.isAuthorized(secondOutcome.controller.fingerprint))
        assertEquals(
            listOf("${firstOutcome.controller.fingerprint} ${firstOutcome.controller.label}"),
            store.history()
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun responseForADifferentOfferIsRejected() {
        val pending = offer()
        val key = Crypto.generateKeyPair()
        val other = offer(now + 5)
        coordinator.accept(pending, response(other, key), now)
    }

    @Test(expected = IllegalArgumentException::class)
    fun expiredOfferIsRejected() {
        val pending = offer()
        val key = Crypto.generateKeyPair()
        coordinator.accept(pending, response(pending, key), pending.expiresAtEpochSeconds + 1)
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonEcKeyMaterialIsRejected() {
        val pending = offer()
        val junk = Crypto.base64(ByteArray(64) { 0x42 })
        coordinator.accept(
            pending,
            ControllerPairingResponse(pending.nonce, junk, "fake", ControllerPairingResponse.newWakeSecret()),
            now
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun shortWakeSecretIsRejectedAtDecode() {
        val pending = offer()
        val key = Crypto.generateKeyPair()
        val text = listOf(
            "RD-AUTH-1",
            pending.nonce,
            Crypto.base64(key.publicSpki),
            "S23",
            Crypto.base64(ByteArray(16))
        ).joinToString("|")
        ControllerPairingResponse.decode(text)
    }

    @Test
    fun offerRoundTripsThroughText() {
        val pending = offer()
        val decoded = DevicePairingOffer.decode(pending.encode())
        assertEquals(pending, decoded)
        assertTrue(decoded.expiresAtEpochSeconds > decoded.issuedAtEpochSeconds)
    }

    @Test
    fun theResponseCarriesTheOwnerNumberSoBothPhonesAgree() {
        val pending = offer()
        val key = Crypto.generateKeyPair()
        val coded = response(pending, key).copy(ownerE164 = "+15551234567")
        val outcome = coordinator.accept(pending, ControllerPairingResponse.decode(coded.encode()), now)
        assertEquals("+15551234567", outcome.ownerE164)
    }

    @Test
    fun aLegacyResponseWithoutANumberStillPairs() {
        val pending = offer()
        val key = Crypto.generateKeyPair()
        val legacy = listOf(
            ControllerPairingResponse.RESPONSE_PREFIX,
            pending.nonce,
            Crypto.base64(key.publicSpki),
            "S23",
            ControllerPairingResponse.newWakeSecret()
        ).joinToString("|")
        val decoded = ControllerPairingResponse.decode(legacy)
        assertEquals("", decoded.ownerE164)
        assertEquals(32, coordinator.accept(pending, decoded, now).wakeSecret.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun aNumberThatIsNotE164IsRejectedAtDecode() {
        val pending = offer()
        val key = Crypto.generateKeyPair()
        val coded = response(pending, key).copy(ownerE164 = "call me")
        ControllerPairingResponse.decode(coded.encode())
    }

    @Test
    fun responseRoundTripsThroughText() {
        val pending = offer()
        val key = Crypto.generateKeyPair()
        val original = response(pending, key)
        assertEquals(original, ControllerPairingResponse.decode(original.encode()))
    }

    @Test
    fun offerTextIsSanitisedSoFieldSeparatorsCannotBeInjected() {
        val pending = coordinator.createOffer("ellis-01", "Moto|G Pure", "ellis.tailnet.ts.net", now)
        val decoded = DevicePairingOffer.decode(pending.encode())
        assertEquals("Moto-G Pure", decoded.deviceName)
        assertEquals(pending.nonce, decoded.nonce)
    }

    @Test(expected = IllegalArgumentException::class)
    fun offerWithLongLifetimeIsRejected() {
        DevicePairingOffer.decode(
            DevicePairingOffer(
                deviceId = "ellis-01",
                deviceName = "Moto",
                tailnetHost = "ellis.tailnet.ts.net",
                nonce = Crypto.base32(Crypto.randomBytes(20)).take(32),
                issuedAtEpochSeconds = now,
                expiresAtEpochSeconds = now + 86_400
            ).encode()
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonsenseOfferTextIsRejected() {
        DevicePairingOffer.decode("hello|there")
    }

    @Test
    fun factoryOfferUsesAUniqueNoncePerCall() {
        assertNotEquals(offer().nonce, offer().nonce)
    }

    @Test
    fun storedKeySurvivesANewStoreInstanceOverTheSameBackend() {
        val backend = InMemoryKeyValueStore()
        val first = AuthorizedControllerStore(backend)
        val key = Crypto.generateKeyPair()
        val assigned = first.authorize(Crypto.base64(key.publicSpki), "S23 Ultra", now)
        val second = AuthorizedControllerStore(backend)
        assertEquals(assigned.fingerprint, second.active()?.fingerprint)
        second.revoke()
        assertNull(first.active())
    }
}
