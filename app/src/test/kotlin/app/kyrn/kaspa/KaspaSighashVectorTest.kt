package app.kyrn.kaspa

import app.kyrn.kaspa.core.KaspaTransactionId
import app.kyrn.kaspa.core.KaspaTransactionSigner
import app.kyrn.kaspa.core.Outpoint
import app.kyrn.kaspa.core.RawInput
import app.kyrn.kaspa.core.RawOutputWithVersion
import app.kyrn.kaspa.core.RawTransaction
import app.kyrn.kaspa.core.ScriptPublicKeyWithVersion
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class KaspaSighashVectorTest {
    private val prevTxId = "880eb9819a31821d9d2399e2f35e2433b72637e393d71ecc9b8d0250f49153c3"
    private val spk1 = "208325613d2eeaf7176ac6c670b13c0043156c427438ed72d74b7800862ad884e8ac"
    private val spk2 = "20fcef4c106cf11135bbd70f02a726a92162d2fb8b22f0469126f800862ad884e8ac"

    private fun nativeTx(version: Int, sigOpCount0: Int = 0, sigOpCount1: Int = 0) = RawTransaction(
        version = version,
        inputs = listOf(
            RawInput(Outpoint(prevTxId, 0), signatureScript = "", sequence = 0, sigOpCount = sigOpCount0),
            RawInput(Outpoint(prevTxId, 1), signatureScript = "", sequence = 1, sigOpCount = sigOpCount1),
            RawInput(Outpoint(prevTxId, 2), signatureScript = "", sequence = 2, sigOpCount = 0)
        ),
        outputs = listOf(
            RawOutputWithVersion(300, ScriptPublicKeyWithVersion(spk2, 0)),
            RawOutputWithVersion(300, ScriptPublicKeyWithVersion(spk1, 0))
        ),
        lockTime = 1615462089000L,
        subnetworkId = "0000000000000000000000000000000000000000",
        gas = 0L,
        payload = null
    )

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    @Test
    fun matchesRustyKaspaNativeV0AndModifiedVectors() {
        val tx = nativeTx(version = 0)
        assertEquals(
            "03b7ac6927b2b67100734c3cc313ff8c2e8b3ce3e746d46dd660b706a916b1f5",
            KaspaTransactionSigner.calculateSighash(tx, inputIndex = 0, amount = 100L, scriptPublicKey = spk1).toHex()
        )

        val modifiedOutput1 = tx.copy(
            outputs = listOf(tx.outputs[0], tx.outputs[1].copy(amount = 100L))
        )
        assertEquals(
            "aad2b61bd2405dfcf7294fc2be85f325694f02dda22d0af30381cb50d8295e0a",
            KaspaTransactionSigner.calculateSighash(modifiedOutput1, inputIndex = 0, amount = 100L, scriptPublicKey = spk1).toHex()
        )

        val modifiedPayload = tx.copy(payload = "06060604020001030307")
        assertEquals(
            "72ea6c2871e0f44499f1c2b556f265d9424bfea67cca9cb343b4b040ead65525",
            KaspaTransactionSigner.calculateSighash(modifiedPayload, inputIndex = 0, amount = 100L, scriptPublicKey = spk1).toHex()
        )
    }

    @Test
    fun matchesRustyKaspaToccataV1VectorIgnoringSigOpCounts() {
        val expectedV1 = "5b2657524be672e019897646b56da3d192b453d78ae5e6e5c07f029a69f5f075"
        val txV1a = nativeTx(version = 1, sigOpCount0 = 0, sigOpCount1 = 0)
        val txV1b = nativeTx(version = 1, sigOpCount0 = 123, sigOpCount1 = 45)

        assertEquals(
            expectedV1,
            KaspaTransactionSigner.calculateSighash(txV1a, inputIndex = 0, amount = 100L, scriptPublicKey = spk1).toHex()
        )
        assertEquals(
            expectedV1,
            KaspaTransactionSigner.calculateSighash(txV1b, inputIndex = 0, amount = 100L, scriptPublicKey = spk1).toHex()
        )

        val withCovenant = KaspaTransactionSigner.calculateSighash(
            tx = txV1a,
            inputIndex = 0,
            amount = 100L,
            scriptPublicKey = spk1,
            covenants = listOf(KaspaTransactionSigner.OutputCovenant(0, ByteArray(32) { 0x42 }), null)
        ).toHex()
        assertFalse(expectedV1 == withCovenant)
    }

    @Test
    fun matchesRustyKaspaSubnetworkAll0Vectors() {
        val subnetworkTx = nativeTx(version = 0).copy(
            subnetworkId = "0102030405060708090a00000000000000000000",
            gas = 250L,
            payload = "0a0b0c0d0e0f1011121314"
        )

        assertEquals(
            "b2f421c933eb7e1a91f1d9e1efa3f120fe419326c0dbac487752189522550e0c",
            KaspaTransactionSigner.calculateSighash(subnetworkTx, 0, 100L, spk1).toHex()
        )
        assertEquals(
            "12ab63b9aea3d58db339245a9b6e9cb6075b2253615ce0fb18104d28de4435a1",
            KaspaTransactionSigner.calculateSighash(subnetworkTx.copy(payload = "06060604020001030307"), 0, 100L, spk1).toHex()
        )
        assertEquals(
            "2501edfc0068d591160c4bd98646c6e6892cdc051182a8be3ccd6d67f104fd17",
            KaspaTransactionSigner.calculateSighash(subnetworkTx.copy(gas = 1234L), 0, 100L, spk1).toHex()
        )
        assertEquals(
            "a5d1230ede0dfcfd522e04123a7bcd721462fed1d3a87352031a4f6e3c4389b6",
            KaspaTransactionSigner.calculateSighash(
                subnetworkTx.copy(subnetworkId = "0606060402000103030700000000000000000000"),
                0,
                100L,
                spk1
            ).toHex()
        )
        assertFalse(KaspaTransactionId.compute(nativeTx(0)) == KaspaTransactionId.compute(nativeTx(1)))
    }
}
