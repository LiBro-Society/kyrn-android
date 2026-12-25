package app.kyrn.kaspa

import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaTransactionId
import app.kyrn.kaspa.core.KaspaTransactionSigner
import app.kyrn.kaspa.core.Outpoint
import app.kyrn.kaspa.core.RawInput
import app.kyrn.kaspa.core.RawOutputWithVersion
import app.kyrn.kaspa.core.RawTransaction
import app.kyrn.kaspa.core.Schnorr
import app.kyrn.kaspa.core.ScriptPublicKeyWithVersion
import app.kyrn.kaspa.core.TransactionResponse
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class KaspaTransactionIdTest {
    private val mainnetP2pkFixtureNames = listOf(
        "1feb8b58162de1cac138a2061ce43c11f4d63d7b4195d4362016f3025d13e410.json",
        "366714913c41f726b12b980a7f22b63e9c4cebfc90aefecda443d75f0710652e.json",
        "5edbcad29c52e5670a5989f32dd749d8f1d6b5fbd74bce30c8af4ca58e1c24c0.json",
        "e3faaa000b3a9717247c72a61925bcf87307c63daba216d3e2491c83b5d2df60.json"
    )

    @Test
    fun matchesRustyKaspaV0AndToccataV1GoldenVectors() {
        val zeroHash = "00".repeat(32)
        val sampleHash = "59b3d6dc6cdc660c389c3fdb5704c48c598d279cdf1bab54182db586a4c95dd5"
        val nativeSubnet = "0000000000000000000000000000000000000000"
        val coinbaseSubnet = "0100000000000000000000000000000000000000"
        val registrySubnet = "0200000000000000000000000000000000000000"

        assertEquals(
            "2c18d5e59ca8fc4c23d9560da3bf738a8f40935c11c162017fbf2c907b7e665c",
            KaspaTransactionId.compute(
                RawTransaction(version = 0, inputs = emptyList(), outputs = emptyList(), lockTime = 0, subnetworkId = nativeSubnet, gas = 0, payload = null)
            )
        )

        val zeroInput = listOf(RawInput(Outpoint(zeroHash, 2), signatureScript = "0102", sequence = 7, sigOpCount = 5))
        val sampleInput = listOf(RawInput(Outpoint(sampleHash, 2), signatureScript = "0102", sequence = 7, sigOpCount = 5))
        val sampleOutput = listOf(RawOutputWithVersion(1564L, ScriptPublicKeyWithVersion("0102030405", version = 7)))

        assertEquals(
            "b2d65ae36e123eb73f253176d7234a57656b84d0d60b9fc746ab0d0f085c9cc7",
            KaspaTransactionId.compute(RawTransaction(0, zeroInput, emptyList(), 0, nativeSubnet, 0, null))
        )
        assertEquals(
            "67289b12146d1b5ef384332137399791a5cfe89506ff31688b0d95ae821d0a0c",
            KaspaTransactionId.compute(RawTransaction(0, zeroInput, sampleOutput, 0, nativeSubnet, 0, null))
        )
        assertEquals(
            "7cd34b788d7d230970d4bfd955c34c5abc49e3bcdd5adb03a77bb71d05554401",
            KaspaTransactionId.compute(RawTransaction(0, zeroInput, sampleOutput, 54, nativeSubnet, 3, null))
        )
        assertEquals(
            "c9dd78e818445f617a28348d6db752142e2fab440effa58140ad2773e638b628",
            KaspaTransactionId.compute(RawTransaction(0, sampleInput, sampleOutput, 54, nativeSubnet, 3, null))
        )
        assertEquals(
            "2578783ec93c3a02414a228e10b1b5af298623254775f972f97df08d4ec28c8f",
            KaspaTransactionId.compute(RawTransaction(0, emptyList(), sampleOutput, 54, coinbaseSubnet, 3, null))
        )
        assertEquals(
            "3f6cea6d7ac8f6b2f86209fa748ea0ef5a1d5d380d43b79e77d52e770bb9a7b9",
            KaspaTransactionId.compute(RawTransaction(0, sampleInput, sampleOutput, 54, registrySubnet, 3, null))
        )
        assertEquals(
            "4acda997dfb31c6518224c9ac00d0777fc7cbecdab461be3c0816b1cba19a056",
            KaspaTransactionId.compute(RawTransaction(0, sampleInput, sampleOutput, 54, registrySubnet, 3, "010203"))
        )

        assertEquals(
            "a08a500b21be3e692c080b14e399fcfa2cfa01b25c08f2f8e7414d1c116e8d18",
            KaspaTransactionId.compute(RawTransaction(1, sampleInput, sampleOutput, 54, registrySubnet, 3, "010203"))
        )

        val v1Minimal = RawTransaction(
            version = 1,
            inputs = listOf(RawInput(Outpoint(zeroHash, 0), signatureScript = "", sequence = 0, sigOpCount = 111)),
            outputs = emptyList(),
            lockTime = 0,
            subnetworkId = nativeSubnet,
            gas = 0,
            payload = null
        )
        assertEquals(
            "5978e7aa1a9ba8fdf12dae6aa39aa198a91985e91192b291e207d4d6246349e6",
            KaspaTransactionId.compute(v1Minimal)
        )
        assertEquals(
            "5978e7aa1a9ba8fdf12dae6aa39aa198a91985e91192b291e207d4d6246349e6",
            KaspaTransactionId.compute(
                v1Minimal.copy(inputs = listOf(v1Minimal.inputs[0].copy(sigOpCount = 222)))
            )
        )
    }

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
