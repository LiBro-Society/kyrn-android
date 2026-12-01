package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaPaymentLink
import com.bitchat.android.kaspa.core.KaspaPeerDirectory
import com.bitchat.android.kaspa.core.KaspaPinStore
import com.bitchat.android.model.IdentityAnnouncement
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Uses synthetic addresses built from dummy keys (bytes 1..32), not anyone's real address. */
class KaspaCoreTest {
    private val valid = "kaspa:qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf"
    private val validEcdsa = "kaspa:qyqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqggd8utsnq5"
    private val typo = "kaspa:qqqsqqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf"

    @Test fun acceptsValid() {
        assertTrue(KaspaAddress.isValid(valid))
        assertTrue(KaspaAddress.isValid(validEcdsa))
    }

    @Test fun rejectsTypoAndMalformed() {
        assertFalse(KaspaAddress.isValid(typo))
        assertFalse(KaspaAddress.isValid(""))
        assertFalse(KaspaAddress.isValid(valid.removePrefix("kaspa:")))
        assertFalse(KaspaAddress.isValid(valid.uppercase()))
        assertFalse(KaspaAddress.isValid(" $valid"))
        assertFalse(KaspaAddress.isValid(valid.dropLast(1)))
        assertFalse(KaspaAddress.isValid("$valid?amount=1"))
    }

    @Test fun otherNetworksRejectedWithReason() {
        for (p in listOf("kaspatest", "kaspadev", "kaspasim")) {
            val a = valid.replace("kaspa:", "$p:")
            assertFalse(KaspaAddress.isValid(a))
            assertEquals(KaspaAddress.Problem.OTHER_NETWORK, KaspaAddress.problemOf(a))
        }
        assertEquals(KaspaAddress.Problem.INVALID, KaspaAddress.problemOf(typo))
        assertEquals(KaspaAddress.Problem.EMPTY, KaspaAddress.problemOf("  "))
        assertNull(KaspaAddress.problemOf(valid))
    }

    @Test fun fromScannedStripsQueryAndFixesCase() {
        assertEquals(valid, KaspaAddress.fromScanned(" $valid?amount=3\n"))
        assertEquals(valid, KaspaAddress.fromScanned(valid.uppercase()))
    }

    @Test fun normalizeTrimsOnly() {
        assertEquals(valid, KaspaAddress.normalizeOrNull("  $valid\n"))
        assertNull(KaspaAddress.normalizeOrNull(typo))
    }

    @Test fun amountsAreIntegerSompi() {
        assertEquals(100_000_000L, KaspaPaymentLink.parseAmountSompi("1"))
        assertEquals(25_000_000L, KaspaPaymentLink.parseAmountSompi(" 0,25 "))
        assertEquals(1L, KaspaPaymentLink.parseAmountSompi("0.00000001"))
        assertNull(KaspaPaymentLink.parseAmountSompi(""))
        assertNull(KaspaPaymentLink.parseAmountSompi("1e3"))
        assertNull(KaspaPaymentLink.parseAmountSompi("-1"))
        assertNull(KaspaPaymentLink.parseAmountSompi("0"))
        assertNull(KaspaPaymentLink.parseAmountSompi("1.123456789"))
        assertNull(KaspaPaymentLink.parseAmountSompi("99999999999"))
        assertNull(KaspaPaymentLink.parseAmountSompi("1&to=evil"))
        assertEquals("1.5", KaspaPaymentLink.formatKas(150_000_000L))
        assertEquals("20", KaspaPaymentLink.formatKas(2_000_000_000L))
        assertEquals("0.2", KaspaPaymentLink.formatKas(20_000_000L))
    }

    @Test fun linkWithAndWithoutAmount() {
        assertEquals(valid, KaspaPaymentLink.build(valid))
        assertEquals("$valid?amount=1.5", KaspaPaymentLink.build(valid, 150_000_000L))
        assertEquals("$valid?amount=0.2", KaspaPaymentLink.build(valid, KaspaPaymentLink.MIN_TIP_SOMPI))
        assertNull(KaspaPaymentLink.build(valid, KaspaPaymentLink.MIN_TIP_SOMPI - 1))
        assertNull(KaspaPaymentLink.build(valid, 0L))
        assertNull(KaspaPaymentLink.build(valid, -5L))
        assertNull(KaspaPaymentLink.build(typo, 100_000_000L))
    }

    @Test fun announcementRoundTripsAddressAndIgnoresInvalid() {
        val noise = ByteArray(32) { 1 }
        val sign = ByteArray(32) { 2 }
        val a = IdentityAnnouncement("tester", noise, sign, null, emptyList(), valid)
        val encoded = a.encode()!!
        assertEquals(valid, IdentityAnnouncement.decode(encoded)!!.kaspaAddress)
        // The TLV type used on the wire must not collide with upstream's 0x01..0x06.
        assertTrue(encoded.indexOf(0xE1.toByte()) >= 0)

        val bad = IdentityAnnouncement("tester", noise, sign, null, emptyList(), typo)
        assertNull(IdentityAnnouncement.decode(bad.encode()!!)!!.kaspaAddress)

        val none = IdentityAnnouncement("tester", noise, sign)
        assertNull(IdentityAnnouncement.decode(none.encode()!!)!!.kaspaAddress)
    }

    @Test fun changedAddressIsFlaggedUntilAccepted() {
        val map = HashMap<String, String>()
        KaspaPeerDirectory.pinStore = object : KaspaPinStore {
            override fun get(peerID: String) = map[peerID]
            override fun put(peerID: String, address: String) { map[peerID] = address }
            override fun clear() = map.clear()
        }
        KaspaPeerDirectory.clearMemory()
        KaspaPeerDirectory.record("peer1", valid)
        assertFalse(KaspaPeerDirectory.addressChanged("peer1"))
        KaspaPeerDirectory.record("peer1", validEcdsa)
        assertTrue(KaspaPeerDirectory.addressChanged("peer1"))
        KaspaPeerDirectory.acceptCurrent("peer1")
        assertFalse(KaspaPeerDirectory.addressChanged("peer1"))
        KaspaPeerDirectory.record("peer1", typo) // invalid is dropped
        assertNull(KaspaPeerDirectory.addressFor("peer1"))
        KaspaPeerDirectory.pinStore = null
    }
}
