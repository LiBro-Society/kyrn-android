package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

/**
 * Ported from KaPay-Android (MIT License).
 *
 * Adapted for this app's mainnet-only design:
 * - Removed `KaspaNetwork` switcher / `onActiveNetwork` re-encoding tests because
 *   this app strictly rejects `kaspatest:`/`kaspadev:` addresses rather than
 *   switching networks or silently re-encoding another network's key to `kaspa:`.
 * - Replaced Android `R.string.address_other_network_testnet` assertion with
 *   `KaspaAddress.Problem.OTHER_NETWORK` + `otherNetworkReason` mainnet message check.
 */
class KaspaAddressTest {

    private fun bytes(n: Int) = ByteArray(n) { (it * 7 + 3).toByte() }

    private fun randomAddress(): String {
        val pubKeyBytes = ByteArray(32).also { SecureRandom().nextBytes(it) }
        return KaspaAddress.encode("kaspa", 0x00, pubKeyBytes)
    }

    @Test
    fun `addressFromScriptPublicKey inverts getScriptPublicKey for a schnorr address`() {
        val address = randomAddress()
        val scriptHex = KaspaAddress.getScriptPublicKey(address)
        assertEquals(address, KaspaAddress.addressFromScriptPublicKey(scriptHex))
    }

    @Test
    fun `addressFromScriptPublicKey rejects a non-schnorr or malformed script`() {
        assertNull(KaspaAddress.addressFromScriptPublicKey("aa14deadbeefdeadbeefdeadbeefdeadbeefdead87"))
        assertNull(KaspaAddress.addressFromScriptPublicKey("not hex"))
        assertNull(KaspaAddress.addressFromScriptPublicKey(""))
    }

    @Test
    fun `an address of the running network is accepted`() {
        val schnorr = KaspaAddress.encode("kaspa", 0x00, bytes(32))
        val ecdsa = KaspaAddress.encode("kaspa", 0x01, bytes(33))
        val p2sh = KaspaAddress.encode("kaspa", 0x08, bytes(32))
        listOf(schnorr, ecdsa, p2sh).forEach {
            assertTrue(it, KaspaAddress.isValid(it))
            assertTrue(it, KaspaAddress.isValidOnActiveNetwork(it))
            assertNull(KaspaAddress.otherNetworkReason(it))
            KaspaAddress.requireActiveNetwork(it)
        }
    }

    @Test
    fun `the other network's address is refused with its reason`() {
        val testnet = KaspaAddress.encode("kaspatest", 0x00, bytes(32))
        assertFalse(KaspaAddress.isValid(testnet))
        assertFalse(KaspaAddress.isValidOnActiveNetwork(testnet))
        assertTrue(KaspaAddress.isValidOnNetwork(testnet, "kaspatest"))
        assertEquals(KaspaAddress.Problem.OTHER_NETWORK, KaspaAddress.problemOf(testnet))
        assertEquals(
            "This is a kaspatest address. This app only uses Kaspa mainnet.",
            KaspaAddress.otherNetworkReason(testnet)
        )
        val e = assertThrows(IllegalArgumentException::class.java) {
            KaspaAddress.requireActiveNetwork(testnet)
        }
        assertTrue(e.message!!.contains("kaspatest"))
    }

    @Test
    fun `a scanned testnet code still reads as the other network`() {
        val testnet = KaspaAddress.encode("kaspatest", 0x00, bytes(32))
        val scanned = KaspaAddress.fromScanned("kaspa:$testnet")
        assertEquals(testnet, scanned)
        assertFalse(KaspaAddress.isValid(scanned))
        assertFalse(KaspaAddress.isValidOnActiveNetwork(scanned))
        assertEquals(KaspaAddress.Problem.OTHER_NETWORK, KaspaAddress.problemOf(scanned))
        assertEquals(
            "This is a kaspatest address. This app only uses Kaspa mainnet.",
            KaspaAddress.otherNetworkReason(scanned)
        )
    }

    @Test
    fun `a payload that does not fit its version is refused`() {
        listOf(
            KaspaAddress.encode("kaspa", 0x00, bytes(33)),
            KaspaAddress.encode("kaspa", 0x00, bytes(31)),
            KaspaAddress.encode("kaspa", 0x00, bytes(20)),
            KaspaAddress.encode("kaspa", 0x01, bytes(32)),
            KaspaAddress.encode("kaspa", 0x08, bytes(33)),
            KaspaAddress.encode("kaspa", 0x08, bytes(20)),
            KaspaAddress.encode("kaspa", 0x02, bytes(32)),
            KaspaAddress.encode("kaspa", 0x07, bytes(32))
        ).forEach {
            assertFalse(it, KaspaAddress.isValid(it))
            assertFalse(it, KaspaAddress.isValidOnActiveNetwork(it))
            assertThrows(IllegalArgumentException::class.java) { KaspaAddress.getScriptPublicKey(it) }
        }
    }

    @Test
    fun `an unknown prefix or a broken checksum is refused`() {
        assertFalse(KaspaAddress.isValid(KaspaAddress.encode("kaspadev", 0x00, bytes(32))))
        assertFalse(KaspaAddress.isValid(KaspaAddress.encode("bitcoin", 0x00, bytes(32))))
        val good = KaspaAddress.encode("kaspa", 0x00, bytes(32))
        val flipped = good.dropLast(1) + (if (good.last() == 'q') 'p' else 'q')
        assertFalse(KaspaAddress.isValid(flipped))
        assertFalse(KaspaAddress.isValid(good.substringAfter(':')))
        assertFalse(KaspaAddress.isValid(""))
    }
}
