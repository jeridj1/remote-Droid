package com.jeridj1.remotedroid.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class PairingLinkTest {

    private val offerText = "RD-PAIR-1|ellis-01|Moto G Pure|100.64.0.7|ABCDEFGHIJKLMNOPQRSTUVWXYZ234567|1800000000|1800000300"

    @Test
    fun offerSurvivesTheFoundEnvelope() {
        assertEquals(offerText, PairingLink.offer(PairingLink.found(offerText)))
    }

    @Test
    fun discoverIsRecognisedAndNothingElseIs() {
        assertTrue(PairingLink.isDiscover(PairingLink.DISCOVER))
        assertTrue(PairingLink.isDiscover("  ${PairingLink.DISCOVER}\n"))
        assertTrue(!PairingLink.isDiscover("RD-DISCOVER-2"))
        assertTrue(!PairingLink.isDiscover(offerText))
    }

    @Test
    fun anythingThatIsNotAnOfferIsIgnored() {
        assertNull(PairingLink.offer(null))
        assertNull(PairingLink.offer("hello"))
        assertNull(PairingLink.offer(PairingLink.found("RD-AUTH-1|x")))
        assertNull(PairingLink.offer(PairingLink.ok("ABCD2345")))
    }

    @Test
    fun wakeTagRoundTripsAndIsBounded() {
        assertEquals("ABCD2345", PairingLink.tag(PairingLink.ok("ABCD2345")))
        assertNull(PairingLink.tag(PairingLink.ok("")))
        assertNull(PairingLink.tag(PairingLink.ok("X".repeat(17))))
        assertNull(PairingLink.tag(PairingLink.found(offerText)))
    }

    @Test
    fun refusalKeepsItsWordsButNotTheSeparator() {
        val message = PairingLink.message(PairingLink.fail("that | code\nexpired"))
        assertEquals("that - code expired", message)
    }

    @Test
    fun okAndFailAreNotConfusedForEachOther() {
        assertNull(PairingLink.message(PairingLink.ok("ABCD2345")))
        assertNull(PairingLink.tag(PairingLink.fail("nope")))
    }
}
