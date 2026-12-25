package app.kyrn.kaspa

import androidx.test.core.app.ApplicationProvider
import app.kyrn.kaspa.core.BalanceResponse
import app.kyrn.kaspa.core.Bip32
import app.kyrn.kaspa.core.FeeBucket
import app.kyrn.kaspa.core.FeeEstimateResponse
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaMass
import app.kyrn.kaspa.core.KaspaScriptBuilder
import app.kyrn.kaspa.core.KaspaTransactionId
import app.kyrn.kaspa.core.KaspaTransactionSigner
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.kaspa.core.Outpoint
import app.kyrn.kaspa.core.PostTransactionResponse
import app.kyrn.kaspa.core.RawInput
import app.kyrn.kaspa.core.RawOutputWithVersion
import app.kyrn.kaspa.core.RawTransaction
import app.kyrn.kaspa.core.ScriptPublicKey
import app.kyrn.kaspa.core.ScriptPublicKeyWithVersion
import app.kyrn.kaspa.core.TransactionAcceptanceResponse
import app.kyrn.kaspa.core.TransactionOutput
import app.kyrn.kaspa.core.TransactionResponse
import app.kyrn.kaspa.core.TransactionsCountResponse
import app.kyrn.kaspa.core.UtxoCovenant
import app.kyrn.kaspa.core.UtxoData
import app.kyrn.kaspa.core.UtxoEntry
import app.kyrn.kaspa.core.UtxoMath
import app.kyrn.kaspa.core.WalletSigner
import app.kyrn.kaspa.core.WalletSigningInvariantException
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class WalletSignerAndKip22Test {
    private val senderWallet = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!
    private val recipientWallet = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!
    private val attackerWallet = KaspaWalletKey.fromWalletSeedHex("33".repeat(32))!!

    private val ownSpk = KaspaAddress.getScriptPublicKey(senderWallet.address)
    private val recipientP2pkSpk = KaspaAddress.getScriptPublicKey(recipientWallet.address)
    private val attackerSpk = KaspaAddress.getScriptPublicKey(attackerWallet.address)
    private val recipientKip22P2sh = KaspaScriptBuilder.kip22P2shAddress(recipientWallet.publicKeyXOnly)
    private val recipientKip22Spk = KaspaAddress.getScriptPublicKey(recipientKip22P2sh)

    private fun ownCoin(txByte: String = "aa", index: Int = 0, amount: Long = 1_000_000_000L): UtxoEntry =
        UtxoEntry(
            address = senderWallet.address,
            outpoint = Outpoint(txByte.repeat(32), index),
            utxoEntry = UtxoData(
                amount = amount,
                scriptPublicKey = ScriptPublicKey(ownSpk, version = 0),
                blockDaaScore = 5_000L,
                isCoinbase = false
            )
        )

    private fun validRequest(
        recipientAddr: String = recipientWallet.address,
        sendAmount: Long = 100_000_000L,
        fee: Long = 204_700L,
        utxos: List<UtxoEntry> = listOf(ownCoin()),
        changeSpk: String = ownSpk,
        includeChange: Boolean = true,
        allowFoldedChange: Boolean = false,
        expectedFeeSompi: Long? = null,
        maxFeeRate: Long = KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM,
        txVersion: Int = 0
    ): WalletSigner.KaspaSignRequest {
        val recSpk = KaspaAddress.getScriptPublicKey(recipientAddr)
        val totalIn = utxos.sumOf { it.utxoEntry.amount }
        val outputs = mutableListOf(
            RawOutputWithVersion(sendAmount, ScriptPublicKeyWithVersion(recSpk, 0))
        )
        if (includeChange) {
            outputs.add(
                RawOutputWithVersion(totalIn - sendAmount - fee, ScriptPublicKeyWithVersion(changeSpk, 0))
            )
        }
        val rawTx = RawTransaction(
            version = txVersion,
            inputs = utxos.map { RawInput(it.outpoint, signatureScript = "") },
            outputs = outputs
        )
        return WalletSigner.KaspaSignRequest(
            rawTx = rawTx,
            inputUtxos = utxos,
            recipientAddress = recipientAddr,
            expectedRecipientAmountSompi = sendAmount,
            expectedFromAddress = senderWallet.address,
            expectedFeeSompi = expectedFeeSompi,
            maxFeeRateSompiPerGram = maxFeeRate,
            allowFoldedChange = allowFoldedChange
        )
    }

    @Test
    fun kip22P2shAddressHidesPubkeyBehindBlake2b256AndRoundTripsScript() {
        assertTrue(recipientKip22P2sh.startsWith("kaspa:p"))
        assertTrue(KaspaAddress.isValid(recipientKip22P2sh))
        assertTrue(KaspaAddress.isP2shAddress(recipientKip22P2sh))
        assertEquals(KaspaScriptBuilder.AddressType.P2SH, KaspaAddress.addressTypeOrNull(recipientKip22P2sh))
        assertFalse(KaspaAddress.isP2shAddress(recipientWallet.address))
        assertEquals(
            recipientKip22P2sh,
            WalletSigner.deriveOwnKip22P2shAddress(recipientWallet.privateKey)
        )

        val redeemScript = KaspaScriptBuilder.kip22P2shRedeemScript(recipientWallet.publicKeyXOnly)
        assertEquals(34, redeemScript.size)
        val expectedHash = KaspaScriptBuilder.blake2b256(redeemScript)
        val (version, decodedPayload) = KaspaAddress.decode(recipientKip22P2sh)
        assertEquals(KaspaAddress.VERSION_SCRIPT_HASH, version)
        assertTrue(expectedHash.contentEquals(decodedPayload))

        assertEquals(70, recipientKip22Spk.length)
        assertTrue(recipientKip22Spk.startsWith("aa20"))
        assertTrue(recipientKip22Spk.endsWith("87"))

        assertEquals(recipientKip22P2sh, KaspaScriptBuilder.addressFromStandardScript(recipientKip22Spk))
        assertNull(KaspaAddress.addressFromScriptPublicKey(recipientKip22Spk))

        val parsed = KaspaScriptBuilder.parseScriptPublicKey(recipientKip22Spk)
        assertNotNull(parsed)
        assertEquals(KaspaScriptBuilder.AddressType.P2SH, parsed!!.type)
        assertTrue(expectedHash.contentEquals(parsed.payload))
    }

    @Test
    fun walletSignerSignsValidP2pkAndKip22P2shPaymentsAndRejectsUnmodeledV1() {
        val signedP2pk = WalletSigner.signKaspaPayment(validRequest(fee = 203_600L), senderWallet.privateKey)
        assertEquals(132, signedP2pk.inputs[0].signatureScript.length)
        assertEquals(recipientP2pkSpk, signedP2pk.outputs[0].scriptPublicKey.scriptPublicKey)

        val signedKip22 = WalletSigner.signKaspaPayment(
            validRequest(recipientAddr = recipientKip22P2sh, fee = 204_700L),
            senderWallet.privateKey
        )
        assertEquals(132, signedKip22.inputs[0].signatureScript.length)
        assertEquals(recipientKip22Spk, signedKip22.outputs[0].scriptPublicKey.scriptPublicKey)

        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(
                validRequest(fee = 203_800L, txVersion = 1),
                senderWallet.privateKey
            )
        }
    }

    @Test
    fun walletSignerRejectsRedirectedChangeOrTamperedRecipient() {
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(
                validRequest(changeSpk = attackerSpk, fee = 203_600L),
                senderWallet.privateKey
            )
        }

        val badRecReq = validRequest(fee = 203_600L)
        val tamperedRecTx = badRecReq.rawTx.copy(
            outputs = listOf(
                badRecReq.rawTx.outputs[0].copy(scriptPublicKey = ScriptPublicKeyWithVersion(attackerSpk, 0)),
                badRecReq.rawTx.outputs[1]
            )
        )
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(badRecReq.copy(rawTx = tamperedRecTx), senderWallet.privateKey)
        }

        val tamperedAmtTx = badRecReq.rawTx.copy(
            outputs = listOf(
                badRecReq.rawTx.outputs[0].copy(amount = 99_000_000L),
                badRecReq.rawTx.outputs[1]
            )
        )
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(badRecReq.copy(rawTx = tamperedAmtTx), senderWallet.privateKey)
        }

        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(badRecReq, attackerWallet.privateKey)
        }
    }

    @Test
    fun walletSignerRejectsCovenantUtxosForeignScriptsAndDuplicateInputs() {
        val covenantUtxo1 = ownCoin().let {
            it.copy(utxoEntry = it.utxoEntry.copy(covenantId = "ab".repeat(32)))
        }
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(validRequest(utxos = listOf(covenantUtxo1)), senderWallet.privateKey)
        }

        val covenantUtxo2 = ownCoin().let {
            it.copy(utxoEntry = it.utxoEntry.copy(covenant = UtxoCovenant(covenantId = "cd".repeat(32))))
        }
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(validRequest(utxos = listOf(covenantUtxo2)), senderWallet.privateKey)
        }

        val nonZeroSpkVersion = ownCoin().let {
            it.copy(utxoEntry = it.utxoEntry.copy(scriptPublicKey = ScriptPublicKey(ownSpk, version = 1)))
        }
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(validRequest(utxos = listOf(nonZeroSpkVersion)), senderWallet.privateKey)
        }

        val foreignUtxo = ownCoin().let {
            it.copy(utxoEntry = it.utxoEntry.copy(scriptPublicKey = ScriptPublicKey(attackerSpk, version = 0)))
        }
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(validRequest(utxos = listOf(foreignUtxo)), senderWallet.privateKey)
        }

        val dupCoin = ownCoin("bb", 0, 500_000_000L)
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(
                validRequest(utxos = listOf(dupCoin, dupCoin), fee = 400_000L),
                senderWallet.privateKey
            )
        }
    }

    @Test
    fun walletSignerEnforcesFeeFloorFeeCeilingReviewedFeeAndStorageMass() {
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(validRequest(fee = 100_000L), senderWallet.privateKey)
        }

        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(validRequest(fee = 50_000_000L), senderWallet.privateKey)
        }

        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(
                validRequest(fee = 210_000L, expectedFeeSompi = 203_600L),
                senderWallet.privateKey
            )
        }

        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(
                validRequest(sendAmount = 5_000_000L, fee = 203_600L),
                senderWallet.privateKey
            )
        }

        val foldedCoin = ownCoin("cc", 0, 100_500_000L)
        val foldedReq = validRequest(
            utxos = listOf(foldedCoin),
            sendAmount = 100_000_000L,
            includeChange = false,
            allowFoldedChange = true
        )
        val signedFolded = WalletSigner.signKaspaPayment(foldedReq, senderWallet.privateKey)
        assertEquals(1, signedFolded.outputs.size)
        assertEquals(132, signedFolded.inputs[0].signatureScript.length)
    }

    @Test
    fun engineSendsEndToEndToKip22P2shRecipientWithExactScriptAndMassPricing() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val coin = ownCoin("dd", 0, 1_000_000_000L)
        val posted = mutableListOf<RawTransaction>()

        val api = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, coin.utxoEntry.amount)
            override suspend fun getUtxos(address: String) = listOf(coin)
            override suspend fun getFeeEstimate() = FeeEstimateResponse(
                FeeBucket(100.0, 1.0),
                listOf(FeeBucket(100.0, 2.0)),
                listOf(FeeBucket(100.0, 5.0))
            )
            override suspend fun getVirtualDaaScore(): Long = 10_000L
            override suspend fun getTransaction(txId: String): TransactionResponse? {
                if (txId.equals(coin.outpoint.transactionId, ignoreCase = true)) {
                    return TransactionResponse(
                        transactionId = txId,
                        inputsOrNull = emptyList(),
                        outputs = listOf(
                            TransactionOutput(
                                amount = coin.utxoEntry.amount,
                                scriptPublicKey = ownSpk,
                                scriptPublicKeyAddress = senderWallet.address,
                                index = 0,
                                scriptPublicKeyType = "pubkey"
                            )
                        ),
                        blockTime = 1_000L,
                        payload = null,
                        isAccepted = true
                    )
                }
                return null
            }
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> = emptyList()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(1)
            override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse {
                posted.add(transaction)
                return PostTransactionResponse(KaspaTransactionId.compute(transaction))
            }
        }

        val engine = KaspaWalletEngine(db, api, { senderWallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        val outcome = engine.sendPayment(recipientKip22P2sh, 100_000_000L, feeRateOverride = 100L)
        assertTrue("Expected Sent outcome for KIP-22 P2SH, got $outcome", outcome is SendOutcome.Sent)
        assertEquals(1, posted.size)

        val tx = posted[0]
        assertEquals(2, tx.outputs.size)
        assertEquals(100_000_000L, tx.outputs[0].amount)
        assertEquals(recipientKip22Spk, tx.outputs[0].scriptPublicKey.scriptPublicKey)
        assertEquals(ownSpk, tx.outputs[1].scriptPublicKey.scriptPublicKey)

        val expectedFee = KaspaMass.calculateFee(
            KaspaMass.calculateMass(1, listOf(35, 34), 0),
            100L
        )
        assertEquals(204_700L, expectedFee)
        assertEquals(coin.utxoEntry.amount - 100_000_000L - expectedFee, tx.outputs[1].amount)
        assertEquals(expectedFee, (outcome as SendOutcome.Sent).record.feeSompi)
    }

    @Test
    fun transactionOutputRejectsNestedCovenantAndNonZeroScriptVersion() {
        val gson = Gson()
        val nestedCov = gson.fromJson(
            """{"amount":500000,"script_public_key":"$ownSpk","script_public_key_type":"pubkey","covenant":{"covenant_id":"${"ab".repeat(32)}","authorizing_input":0}}""",
            TransactionOutput::class.java
        )
        assertTrue(nestedCov.hasCovenant)
        assertFalse(nestedCov.isPlainPubkeyScript(ownSpk))

        val nonZeroVer = gson.fromJson(
            """{"amount":500000,"script_public_key":"$ownSpk","script_public_key_type":"pubkey","script_public_key_version":1}""",
            TransactionOutput::class.java
        )
        assertFalse(nonZeroVer.hasCovenant)
        assertFalse(nonZeroVer.isPlainPubkeyScript(ownSpk))

        val plainV0 = gson.fromJson(
            """{"amount":500000,"script_public_key":"$ownSpk","script_public_key_type":"pubkey","script_public_key_version":0}""",
            TransactionOutput::class.java
        )
        assertTrue(plainV0.isPlainPubkeyScript(ownSpk))
    }

    @Test
    fun walletSignerAllowsTwoOutputPricedFoldedChangeAndHighFeeExactMax() {
        val normalFoldCoin = ownCoin("e1", 0, 112_036_000L)
        val normalFoldReq = validRequest(
            utxos = listOf(normalFoldCoin),
            sendAmount = 100_000_000L,
            includeChange = false,
            allowFoldedChange = true,
            maxFeeRate = KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM
        )
        val signedNormalFold = WalletSigner.signKaspaPayment(normalFoldReq, senderWallet.privateKey)
        assertEquals(1, signedNormalFold.outputs.size)

        val highMaxCoin = ownCoin("e2", 0, 303_600_000L)
        val highMaxReq = validRequest(
            utxos = listOf(highMaxCoin),
            sendAmount = 100_000_000L,
            includeChange = false,
            allowFoldedChange = true,
            maxFeeRate = KaspaMass.MAX_ABSOLUTE_FEE_RATE_SOMPI_PER_GRAM
        )
        val signedHighMax = WalletSigner.signKaspaPayment(highMaxReq, senderWallet.privateKey)
        assertEquals(1, signedHighMax.outputs.size)

        val tooHighCoin = ownCoin("e3", 0, 112_036_001L)
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(
                validRequest(
                    utxos = listOf(tooHighCoin),
                    sendAmount = 100_000_000L,
                    includeChange = false,
                    allowFoldedChange = true,
                    maxFeeRate = KaspaMass.MAX_NORMAL_FEE_RATE_SOMPI_PER_GRAM
                ),
                senderWallet.privateKey
            )
        }
    }

    @Test
    fun walletSignerEnforcesPayloadLockTimeSequenceMaxMassAndMinMaxFeeRate() {
        val base = validRequest(fee = 203_600L)

        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(
                base.copy(rawTx = base.rawTx.copy(payload = "deadbeef")),
                senderWallet.privateKey
            )
        }

        val payloadHex = "deadbeef"
        val payloadReq = validRequest(fee = 204_000L).let { req ->
            req.copy(
                rawTx = req.rawTx.copy(payload = payloadHex),
                expectedPayloadHex = payloadHex
            )
        }
        val signedPayload = WalletSigner.signKaspaPayment(payloadReq, senderWallet.privateKey)
        assertEquals(payloadHex, signedPayload.payload)

        val hugePayload = "aa".repeat(50_001)
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(
                validRequest(fee = 20_000_000L).let { req ->
                    req.copy(
                        rawTx = req.rawTx.copy(payload = hugePayload),
                        expectedPayloadHex = hugePayload
                    )
                },
                senderWallet.privateKey
            )
        }

        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(
                base.copy(rawTx = base.rawTx.copy(lockTime = 1L)),
                senderWallet.privateKey
            )
        }

        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(
                base.copy(rawTx = base.rawTx.copy(inputs = listOf(base.rawTx.inputs[0].copy(sequence = 1L)))),
                senderWallet.privateKey
            )
        }

        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(base.copy(maxFeeRateSompiPerGram = 0L), senderWallet.privateKey)
        }
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(base.copy(maxFeeRateSompiPerGram = 99L), senderWallet.privateKey)
        }

        val spacedOutpoint = Outpoint(" ${"aa".repeat(32)} ", 0)
        val spacedUtxo = ownCoin().copy(outpoint = spacedOutpoint)
        val spacedReq = validRequest(utxos = listOf(spacedUtxo), fee = 203_600L)
        assertThrows(WalletSigningInvariantException::class.java) {
            WalletSigner.signKaspaPayment(spacedReq, senderWallet.privateKey)
        }
    }

    @Test
    fun kaspaMassFailsClosedOnUnmodeledToccataV1AndV0Covenants() {
        assertEquals(1624L, KaspaMass.calculateMass(1, listOf(34), 0, txVersion = 0))
        assertEquals(2036L, KaspaMass.calculateMass(1, listOf(34, 34), 0, txVersion = 0))

        assertThrows(IllegalArgumentException::class.java) {
            KaspaMass.calculateMass(1, listOf(34), 0, txVersion = 1)
        }

        assertThrows(IllegalArgumentException::class.java) {
            KaspaMass.calculateMass(1, listOf(34), 0, txVersion = 0, covenantOutputCount = 1)
        }
    }

    @Test
    fun transactionIdAndSignerRejectMisalignedOrV0CovenantsAndMisalignedUtxos() {
        val reqV0 = validRequest(fee = 203_600L, txVersion = 0)
        val cov = KaspaTransactionSigner.OutputCovenant(0, ByteArray(32) { 0x11 })

        assertThrows(IllegalArgumentException::class.java) {
            KaspaTransactionId.compute(reqV0.rawTx, outputCovenants = listOf(cov, null))
        }
        assertThrows(IllegalArgumentException::class.java) {
            KaspaTransactionSigner.calculateSighash(reqV0.rawTx, 0, 1_000_000_000L, ownSpk, covenants = listOf(cov, null))
        }

        val reqV1 = validRequest(fee = 203_800L, txVersion = 1)
        assertThrows(IllegalArgumentException::class.java) {
            KaspaTransactionId.compute(reqV1.rawTx, outputCovenants = listOf(cov))
        }
        assertThrows(IllegalArgumentException::class.java) {
            KaspaTransactionSigner.calculateSighash(reqV1.rawTx, 0, 1_000_000_000L, ownSpk, covenants = listOf(cov))
        }

        val wrongUtxo = ownCoin(txByte = "ff", index = 0)
        assertThrows(IllegalArgumentException::class.java) {
            KaspaTransactionSigner.signTransaction(reqV0.rawTx, listOf(wrongUtxo), senderWallet.privateKey)
        }
    }

    @Test
    fun bip32DepthRootChecksRestUtxoGuardNullFieldsAndNormalization() {
        val root = Bip32.fromSeed(ByteArray(32) { 0x22 })
        val atMaxDepth = Bip32.ExtendedKey(
            privateKey = root.privateKey!!.copyOf(),
            compressedPublicKey = root.compressedPublicKey.copyOf(),
            chainCode = root.chainCode.copyOf(),
            depth = 255,
            parentFingerprint = 1,
            childNumber = 0
        )
        assertThrows(IllegalArgumentException::class.java) {
            atMaxDepth.deriveChild(0)
        }
        atMaxDepth.zeroize()

        val badRoot = Bip32.ExtendedKey(
            privateKey = root.privateKey!!.copyOf(),
            compressedPublicKey = root.compressedPublicKey.copyOf(),
            chainCode = root.chainCode.copyOf(),
            depth = 0,
            parentFingerprint = 1,
            childNumber = 0
        )
        val badEncoded = badRoot.serialize(Bip32.Prefix.XPRV)
        badRoot.zeroize()
        root.zeroize()
        assertThrows(IllegalArgumentException::class.java) {
            Bip32.fromBase58(badEncoded)
        }

        val reason = KaspaAddress.otherNetworkReason("KASPATEST:qr12345")
        assertTrue(reason != null && reason.contains("kaspatest"))

        assertEquals(
            "${"aa".repeat(32)}:0",
            PendingSpentOutpoints.outpointKey(Outpoint("  ${"AA".repeat(32)}  ", 0))
        )

        val guardedGson = GsonBuilder().registerTypeAdapterFactory(UtxoMath.RestUtxoGuard).create()
        val listType = object : TypeToken<List<UtxoEntry>>() {}.type
        assertThrows(JsonParseException::class.java) {
            guardedGson.fromJson<List<UtxoEntry>>(
                """[{"address":"${senderWallet.address}","utxoEntry":{"amount":1000,"scriptPublicKey":{"scriptPublicKey":"$ownSpk"},"blockDaaScore":1,"isCoinbase":false}}]""",
                listType
            )
        }
        assertThrows(JsonParseException::class.java) {
            guardedGson.fromJson<List<UtxoEntry>>(
                """[{"address":"${senderWallet.address}","outpoint":{"transactionId":"${"aa".repeat(32)}","index":0},"utxoEntry":{"amount":1000,"blockDaaScore":1,"isCoinbase":false}}]""",
                listType
            )
        }
    }
}
