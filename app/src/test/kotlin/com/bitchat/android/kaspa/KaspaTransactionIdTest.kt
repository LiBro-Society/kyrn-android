package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaTransactionId
import com.bitchat.android.kaspa.core.KaspaTransactionSigner
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.RawInput
import com.bitchat.android.kaspa.core.RawOutputWithVersion
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.Schnorr
import com.bitchat.android.kaspa.core.ScriptPublicKeyWithVersion
import com.bitchat.android.kaspa.core.TransactionResponse
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Ported from KaPay-Android (MIT License); also verifies txid calculation
 * and Schnorr signature verification against real mainnet P2PK JSON fixtures in
 * `kaspa-transactions/`.
 */
class KaspaTransactionIdTest {

    private val mainnetP2pkFixtureNames = listOf(
        "1feb8b58162de1cac138a2061ce43c11f4d63d7b4195d4362016f3025d13e410.json",
        "366714913c41f726b12b980a7f22b63e9c4cebfc90aefecda443d75f0710652e.json",
        "5edbcad29c52e5670a5989f32dd749d8f1d6b5fbd74bce30c8af4ca58e1c24c0.json",
        "e3faaa000b3a9717247c72a61925bcf87307c63daba216d3e2491c83b5d2df60.json"
    )

    @Test
    fun computesIdOfKnownOnChainSelfSends() {
        val tx1 = RawTransaction(
            version = 0,
            inputs = listOf(
                RawInput(
                    previousOutpoint = Outpoint(
                        "debcc13f410fd3facac1f91978941d223ef05861c5e8470c1144b0598c820d13",
                        0
                    ),
                    signatureScript = "",
                    sequence = 0,
                    sigOpCount = 1
                )
            ),
            outputs = listOf(
                RawOutputWithVersion(
                    amount = 999033585L,
                    scriptPublicKey = ScriptPublicKeyWithVersion(
                        "20f75c1cb050d94291daa70c338be91073b2f1cee3a44ac690050ee8a96812658dac",
                        0
                    )
                )
            ),
            lockTime = 0,
            subnetworkId = "0000000000000000000000000000000000000000",
            gas = 0,
            payload = "6b3a313a71756f74653a3032663735633163623035306439343239316461613730633333386265393130373362326631636565336134346163363930303530656538613936383132363538643a64316233303039616337383039353639663263393531336231306335383366656634343031373233396165346562366534663838323966613361316466393236353063313435393662303836613537653735326162666263313130313136313264636335626435376131363034626163373564366238623366393062633633383a636236306565613633643133616336363837303436373061306538343362303733336265326132313233663462326138363463633836303566653765626462393a346f47675647567a64476c755a773d3d3a303261663130343466386337616335323362373836326163366436643564393139303964323264393330303137373561653635646365376633353431653439353064"
        )
        assertEquals(
            "f28587d7ac7ba1f8545e3b4f18dfc24f03160fa596feccbfb3da964272ca054b",
            KaspaTransactionId.compute(tx1)
        )

        val tx2 = RawTransaction(
            version = 0,
            inputs = listOf(
                RawInput(
                    previousOutpoint = Outpoint(
                        "c33060874fd16bf318971c3e7bf2b9240cd5553b933628b8a5cb13670767a911",
                        0
                    ),
                    signatureScript = "",
                    sequence = 0,
                    sigOpCount = 1
                )
            ),
            outputs = listOf(
                RawOutputWithVersion(
                    amount = 999231388L,
                    scriptPublicKey = ScriptPublicKeyWithVersion(
                        "20f75c1cb050d94291daa70c338be91073b2f1cee3a44ac690050ee8a96812658dac",
                        0
                    )
                )
            ),
            lockTime = 0,
            subnetworkId = "0000000000000000000000000000000000000000",
            gas = 0,
            payload = "6b3a313a766f74653a3032663735633163623035306439343239316461613730633333386265393130373362326631636565336134346163363930303530656538613936383132363538643a65653832343262656135376634646536623336303135336232396338316134383666633737313038336563643465346161396533666230646534663330363938613962373066303633396533616134366663633962343862333034356563343431386434336263363333343164346534653962633763313332663436653934323a613062336638393631373832663439323138613435353035666666363561383663373263316139353535633038663862616437656130323864323339353936653a646f776e766f74653a303266373563316362303530643934323931646161373063333338626539313037336232663163656533613434616336393030353065653861393638313236353864"
        )
        assertEquals(
            "debcc13f410fd3facac1f91978941d223ef05861c5e8470c1144b0598c820d13",
            KaspaTransactionId.compute(tx2)
        )
    }

    @Test
    fun mainnetP2pkFixturesComputeExactFilenameTxidAndVerifySignatures() {
        val gson = Gson()
        for (name in mainnetP2pkFixtureNames) {
            val stream = javaClass.classLoader?.getResourceAsStream("kaspa-transactions/$name")
                ?: File("src/test/resources/kaspa-transactions/$name").takeIf { it.exists() }?.inputStream()
            assertTrue("Missing test fixture: $name", stream != null)
            val json = stream!!.bufferedReader().use { it.readText() }
            val resp = gson.fromJson(json, TransactionResponse::class.java)
            val expectedTxId = name.removeSuffix(".json")
            assertEquals(expectedTxId, resp.transactionId)

            val rawTx = RawTransaction(
                version = resp.version?.toIntOrNull() ?: 0,
                inputs = resp.inputs.map { inp ->
                    RawInput(
                        previousOutpoint = Outpoint(
                            inp.previousOutpointHash,
                            requireNotNull(inp.previousOutpointIndex) { "Missing previous_outpoint_index in $name" }
                        ),
                        signatureScript = inp.signatureScript,
                        sequence = inp.sequence?.toLongOrNull() ?: 0L,
                        sigOpCount = inp.sigOpCount?.toIntOrNull() ?: 1
                    )
                },
                outputs = resp.outputs.map { out ->
                    RawOutputWithVersion(
                        amount = out.amount,
                        scriptPublicKey = ScriptPublicKeyWithVersion(out.scriptPublicKey, version = 0)
                    )
                },
                lockTime = resp.lockTime?.toLongOrNull() ?: 0L,
                subnetworkId = resp.subnetworkId ?: "0000000000000000000000000000000000000000",
                gas = resp.gas?.toLongOrNull() ?: 0L,
                payload = resp.payload
            )

            assertEquals("TxID mismatch for $name", expectedTxId, KaspaTransactionId.compute(rawTx))

            resp.inputs.forEachIndexed { idx, inp ->
                val amount = inp.previousOutpointAmount!!
                val addr = inp.previousOutpointAddress!!
                val spk = KaspaAddress.getScriptPublicKey(addr)
                val sighash = KaspaTransactionSigner.calculateSighash(rawTx, idx, amount, spk)
                val sigScript = inp.signatureScript
                assertEquals("41", sigScript.substring(0, 2))
                assertEquals("01", sigScript.substring(130, 132))
                val sigBytes = ByteArray(64) { i -> sigScript.substring(2 + i * 2, 4 + i * 2).toInt(16).toByte() }
                val (_, pubKey) = KaspaAddress.decode(addr)
                assertTrue("Invalid Schnorr sig for $name input $idx", Schnorr.verify(sighash, sigBytes, pubKey))
            }
        }
    }
}
