package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaTransactionSigner
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.RawInput
import com.bitchat.android.kaspa.core.RawOutputWithVersion
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.ScriptPublicKeyWithVersion
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Ported from KaPay-Android (MIT License).
 * Reproduces rusty-kaspa's "subnetwork-all-0" known-answer sighash test vector
 * (`consensus/core/src/hashing/sighash.rs`).
 */
class KaspaSighashVectorTest {

    @Test
    fun matchesRustyKaspaSubnetworkAll0VectorWithPayload() {
        val prevTxId = "880eb9819a31821d9d2399e2f35e2433b72637e393d71ecc9b8d0250f49153c3"
        val spk1 = "208325613d2eeaf7176ac6c670b13c0043156c427438ed72d74b7800862ad884e8ac"
        val spk2 = "20fcef4c106cf11135bbd70f02a726a92162d2fb8b22f0469126f800862ad884e8ac"

        val tx = RawTransaction(
            version = 0,
            inputs = listOf(
                RawInput(Outpoint(prevTxId, 0), signatureScript = "", sequence = 0, sigOpCount = 0),
                RawInput(Outpoint(prevTxId, 1), signatureScript = "", sequence = 1, sigOpCount = 0),
                RawInput(Outpoint(prevTxId, 2), signatureScript = "", sequence = 2, sigOpCount = 0)
            ),
            outputs = listOf(
                RawOutputWithVersion(300, ScriptPublicKeyWithVersion(spk2, 0)),
                RawOutputWithVersion(300, ScriptPublicKeyWithVersion(spk1, 0))
            ),
            lockTime = 1615462089000L,
            subnetworkId = "0102030405060708090a00000000000000000000",
            gas = 250L,
            payload = "0a0b0c0d0e0f1011121314"
        )

        val sighash = KaspaTransactionSigner.calculateSighash(
            tx = tx,
            inputIndex = 0,
            amount = 100L,
            scriptPublicKey = spk1
        )

        val expected = "b2f421c933eb7e1a91f1d9e1efa3f120fe419326c0dbac487752189522550e0c"
        assertEquals(expected, sighash.joinToString("") { "%02x".format(it) })
    }
}
