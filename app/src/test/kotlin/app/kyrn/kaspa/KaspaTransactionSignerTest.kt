package app.kyrn.kaspa

import app.kyrn.kaspa.core.KaspaTransactionSigner
import app.kyrn.kaspa.core.Outpoint
import app.kyrn.kaspa.core.RawInput
import app.kyrn.kaspa.core.RawOutputWithVersion
import app.kyrn.kaspa.core.RawTransaction
import app.kyrn.kaspa.core.Schnorr
import app.kyrn.kaspa.core.ScriptPublicKey
import app.kyrn.kaspa.core.ScriptPublicKeyWithVersion
import app.kyrn.kaspa.core.UtxoData
import app.kyrn.kaspa.core.UtxoEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class KaspaTransactionSignerTest {
    private fun String.hexToBytes(): ByteArray =
        if (isEmpty()) ByteArray(0)
        else ByteArray(length / 2) { i -> substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }

    private fun randomHex(bytes: Int): String =
        ByteArray(bytes).also { SecureRandom().nextBytes(it) }.toHex()

    private fun fixture(amount: Long = 100_000_000L, gas: Long = 0): Triple<RawTransaction, List<UtxoEntry>, ByteArray> {
        val privateKey = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val pubKeyXOnly = Schnorr.publicKeyXOnly(privateKey)
        val scriptPubKeyHex = "20" + pubKeyXOnly.toHex() + "ac"

        val outpoint = Outpoint(transactionId = randomHex(32), index = 0)
        val utxo = UtxoEntry(
            address = "kaspa:test",
            outpoint = outpoint,
            utxoEntry = UtxoData(
                amount = amount,
                scriptPublicKey = ScriptPublicKey(scriptPubKeyHex),
                blockDaaScore = 0L,
                isCoinbase = false
            )
        )

        val rawTx = RawTransaction(
            inputs = listOf(RawInput(previousOutpoint = outpoint, signatureScript = "")),
            outputs = listOf(
                RawOutputWithVersion(
                    amount = amount - 10_000L,
                    scriptPublicKey = ScriptPublicKeyWithVersion(scriptPubKeyHex, 0)
                )
            ),
            gas = gas,
            payload = null
        )

        return Triple(rawTx, listOf(utxo), privateKey)
    }

    @Test
    fun signatureScriptHasRequiredPushOpcodeAndSighashAllFraming() {
        val (rawTx, utxos, privateKey) = fixture()
        val signed = KaspaTransactionSigner.signTransaction(rawTx, utxos, privateKey)
        val sigScriptHex = signed.inputs[0].signatureScript

        assertEquals(132, sigScriptHex.length)
        assertEquals("41", sigScriptHex.substring(0, 2))
        assertEquals("01", sigScriptHex.substring(130, 132))
    }

    @Test
    fun signedTransactionVerifiesAgainstItsOwnSighash() {
        val (rawTx, utxos, privateKey) = fixture()
        val pubKeyXOnly = Schnorr.publicKeyXOnly(privateKey)

        val signed = KaspaTransactionSigner.signTransaction(rawTx, utxos, privateKey)
        val sigScriptHex = signed.inputs[0].signatureScript
        val signatureBytes = sigScriptHex.substring(2, 130).hexToBytes()

        val sighash = KaspaTransactionSigner.calculateSighash(
            rawTx, 0, utxos[0].utxoEntry.amount, utxos[0].utxoEntry.scriptPublicKey.scriptPublicKey
        )
        assertTrue(Schnorr.verify(sighash, signatureBytes, pubKeyXOnly))
    }

    @Test
    fun sighashChangesWhenAmountChanges() {
        val (rawTx, utxos, _) = fixture(amount = 100_000_000L)
        val scriptPubKeyHex = utxos[0].utxoEntry.scriptPublicKey.scriptPublicKey

        val hashA = KaspaTransactionSigner.calculateSighash(rawTx, 0, 100_000_000L, scriptPubKeyHex)
        val hashB = KaspaTransactionSigner.calculateSighash(rawTx, 0, 100_000_001L, scriptPubKeyHex)
        assertFalse(hashA.contentEquals(hashB))
    }

    @Test
    fun sighashChangesWhenGasChanges() {
        val (rawTx, utxos, _) = fixture(gas = 0)
        val scriptPubKeyHex = utxos[0].utxoEntry.scriptPublicKey.scriptPublicKey

        val hashA = KaspaTransactionSigner.calculateSighash(rawTx, 0, utxos[0].utxoEntry.amount, scriptPubKeyHex)
        val hashB = KaspaTransactionSigner.calculateSighash(
            rawTx.copy(gas = 1), 0, utxos[0].utxoEntry.amount, scriptPubKeyHex
        )
        assertFalse(hashA.contentEquals(hashB))
    }

    private data class Bip340Vector(
        val index: Int,
        val secretKeyHex: String?,
        val publicKeyHex: String,
        val messageHex: String,
        val signatureHex: String,
        val expected: Boolean
    )

    private val bip340Vectors = listOf(
        Bip340Vector(
            0,
            "0000000000000000000000000000000000000000000000000000000000000003",
            "F9308A019258C31049344F85F89D5229B531C845836F99B08601F113BCE036F9",
            "0000000000000000000000000000000000000000000000000000000000000000",
            "E907831F80848D1069A5371B402410364BDF1C5F8307B0084C55F1CE2DCA821525F66A4A85EA8B71E482A74F382D2CE5EBEEE8FDB2172F477DF4900D310536C0",
            true
        ),
        Bip340Vector(
            1,
            "B7E151628AED2A6ABF7158809CF4F3C762E7160F38B4DA56A784D9045190CFEF",
            "DFF1D77F2A671C5F36183726DB2341BE58FEAE1DA2DECED843240F7B502BA659",
            "243F6A8885A308D313198A2E03707344A4093822299F31D0082EFA98EC4E6C89",
            "6896BD60EEAE296DB48A229FF71DFE071BDE413E6D43F917DC8DCF8C78DE33418906D11AC976ABCCB20B091292BFF4EA897EFCB639EA871CFA95F6DE339E4B0A",
            true
        ),
        Bip340Vector(
            2,
            "C90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B14E5C9",
            "DD308AFEC5777E13121FA72B9CC1B7CC0139715309B086C960E18FD969774EB8",
            "7E2D58D8B3BCDF1ABADEC7829054F90DDA9805AAB56C77333024B9D0A508B75C",
            "5831AAEED7B44BB74E5EAB94BA9D4294C49BCF2A60728D8B4C200F50DD313C1BAB745879A5AD954A72C45A91C3A51D3C7ADEA98D82F8481E0E1E03674A6F3FB7",
            true
        ),
        Bip340Vector(
            3,
            "0B432B2677937381AEF05BB02A66ECD012773062CF3FA2549E44F58ED2401710",
            "25D1DFF95105F5253C4022F628A996AD3A0D95FBF21D468A1B33F8C160D8F517",
            "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFF",
            "7EB0509757E246F19449885651611CB965ECC1A187DD51B64FDA1EDC9637D5EC97582B9CB13DB3933705B32BA982AF5AF25FD78881EBB32771FC5922EFC66EA3",
            true
        ),
        Bip340Vector(
            4,
            null,
            "D69C3509BB99E412E68B0FE8544E72837DFA30746D8BE2AA65975F29D22DC7B9",
            "4DF3C3F68FCC83B27E9D42C90431A72499F17875C81A599B566C9889B9696703",
            "00000000000000000000003B78CE563F89A0ED9414F5AA28AD0D96D6795F9C6376AFB1548AF603B3EB45C9F8207DEE1060CB71C04E80F593060B07D28308D7F4",
            true
        ),
        Bip340Vector(
            5,
            null,
            "EEFDEA4CDB677750A420FEE807EACF21EB9898AE79B9768766E4FAA04A2D4A34",
            "243F6A8885A308D313198A2E03707344A4093822299F31D0082EFA98EC4E6C89",
            "6CFF5C3BA86C69EA4B7376F31A9BCB4F74C1976089B2D9963DA2E5543E17776969E89B4C5564D00349106B8497785DD7D1D713A8AE82B32FA79D5F7FC407D39B",
            false
        ),
        Bip340Vector(
            6,
            null,
            "DFF1D77F2A671C5F36183726DB2341BE58FEAE1DA2DECED843240F7B502BA659",
            "243F6A8885A308D313198A2E03707344A4093822299F31D0082EFA98EC4E6C89",
            "FFF97BD5755EEEA420453A14355235D382F6472F8568A18B2F057A14602975563CC27944640AC607CD107AE10923D9EF7A73C643E166BE5EBEAFA34B1AC553E2",
            false
        ),
        Bip340Vector(
            7,
            null,
            "DFF1D77F2A671C5F36183726DB2341BE58FEAE1DA2DECED843240F7B502BA659",
            "243F6A8885A308D313198A2E03707344A4093822299F31D0082EFA98EC4E6C89",
            "1FA62E331EDBC21C394792D2AB1100A7B432B013DF3F6FF4F99FCB33E0E1515F28890B3EDB6E7189B630448B515CE4F8622A954CFE545735AAEA5134FCCDB2BD",
            false
        ),
        Bip340Vector(
            8,
            null,
            "DFF1D77F2A671C5F36183726DB2341BE58FEAE1DA2DECED843240F7B502BA659",
            "243F6A8885A308D313198A2E03707344A4093822299F31D0082EFA98EC4E6C89",
            "6CFF5C3BA86C69EA4B7376F31A9BCB4F74C1976089B2D9963DA2E5543E177769961764B3AA9B2FFCB6EF947B6887A226E8D7C93E00C5ED0C1834FF0D0C2E6DA6",
            false
        ),
        Bip340Vector(
            9,
            null,
            "DFF1D77F2A671C5F36183726DB2341BE58FEAE1DA2DECED843240F7B502BA659",
            "243F6A8885A308D313198A2E03707344A4093822299F31D0082EFA98EC4E6C89",
            "0000000000000000000000000000000000000000000000000000000000000000123DDA8328AF9C23A94C1FEECFD123BA4FB73476F0D594DCB65C6425BD186051",
            false
        ),
        Bip340Vector(
            10,
            null,
            "DFF1D77F2A671C5F36183726DB2341BE58FEAE1DA2DECED843240F7B502BA659",
            "243F6A8885A308D313198A2E03707344A4093822299F31D0082EFA98EC4E6C89",
            "00000000000000000000000000000000000000000000000000000000000000017615FBAF5AE28864013C099742DEADB4DBA87F11AC6754F93780D5A1837CF197",
            false
        ),
        Bip340Vector(
            11,
            null,
            "DFF1D77F2A671C5F36183726DB2341BE58FEAE1DA2DECED843240F7B502BA659",
            "243F6A8885A308D313198A2E03707344A4093822299F31D0082EFA98EC4E6C89",
            "4A298DACAE57395A15D0795DDBFD1DCB564DA82B0F269BC70A74F8220429BA1D69E89B4C5564D00349106B8497785DD7D1D713A8AE82B32FA79D5F7FC407D39B",
            false
        ),
        Bip340Vector(
            12,
            null,
            "DFF1D77F2A671C5F36183726DB2341BE58FEAE1DA2DECED843240F7B502BA659",
            "243F6A8885A308D313198A2E03707344A4093822299F31D0082EFA98EC4E6C89",
            "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F69E89B4C5564D00349106B8497785DD7D1D713A8AE82B32FA79D5F7FC407D39B",
            false
        ),
        Bip340Vector(
            13,
            null,
            "DFF1D77F2A671C5F36183726DB2341BE58FEAE1DA2DECED843240F7B502BA659",
            "243F6A8885A308D313198A2E03707344A4093822299F31D0082EFA98EC4E6C89",
            "6CFF5C3BA86C69EA4B7376F31A9BCB4F74C1976089B2D9963DA2E5543E177769FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141",
            false
        ),
        Bip340Vector(
            14,
            null,
            "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC30",
            "243F6A8885A308D313198A2E03707344A4093822299F31D0082EFA98EC4E6C89",
            "6CFF5C3BA86C69EA4B7376F31A9BCB4F74C1976089B2D9963DA2E5543E17776969E89B4C5564D00349106B8497785DD7D1D713A8AE82B32FA79D5F7FC407D39B",
            false
        ),
        Bip340Vector(
            15,
            "0340034003400340034003400340034003400340034003400340034003400340",
            "778CAA53B4393AC467774D09497A87224BF9FAB6F6E68B23086497324D6FD117",
            "",
            "71535DB165ECD9FBBC046E5FFAEA61186BB6AD436732FCCC25291A55895464CF6069CE26BF03466228F19A3A62DB8A649F2D560FAC652827D1AF0574E427AB63",
            true
        ),
        Bip340Vector(
            16,
            "0340034003400340034003400340034003400340034003400340034003400340",
            "778CAA53B4393AC467774D09497A87224BF9FAB6F6E68B23086497324D6FD117",
            "11",
            "08A20A0AFEF64124649232E0693C583AB1B9934AE63B4C3511F3AE1134C6A303EA3173BFEA6683BD101FA5AA5DBC1996FE7CACFC5A577D33EC14564CEC2BACBF",
            true
        ),
        Bip340Vector(
            17,
            "0340034003400340034003400340034003400340034003400340034003400340",
            "778CAA53B4393AC467774D09497A87224BF9FAB6F6E68B23086497324D6FD117",
            "0102030405060708090A0B0C0D0E0F1011",
            "5130F39A4059B43BC7CAC09A19ECE52B5D8699D1A71E3C52DA9AFDB6B50AC370C4A482B77BF960F8681540E25B6771ECE1E5A37FD80E5A51897C5566A97EA5A5",
            true
        ),
        Bip340Vector(
            18,
            "0340034003400340034003400340034003400340034003400340034003400340",
            "778CAA53B4393AC467774D09497A87224BF9FAB6F6E68B23086497324D6FD117",
            "99999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999999",
            "403B12B0D8555A344175EA7EC746566303321E5DBFA8BE6F091635163ECA79A8585ED3E3170807E7C03B720FC54C7B23897FCBA0E9D0B4A06894CFD249F22367",
            true
        )
    )

    @Test
    fun officialBip340TestVectorsMatchVerificationAndPubkeyDerivation() {
        for (v in bip340Vectors) {
            val pub = v.publicKeyHex.hexToBytes()
            val msg = v.messageHex.hexToBytes()
            val sig = v.signatureHex.hexToBytes()

            if (msg.size != 32) {
                assertFalse("Non-32-byte msg must fail closed at row ${v.index}", Schnorr.verify(msg, sig, pub))
                v.secretKeyHex?.let { skHex ->
                    val sk = skHex.hexToBytes()
                    var threw = false
                    try {
                        Schnorr.sign(msg, sk)
                    } catch (_: IllegalArgumentException) {
                        threw = true
                    }
                    assertTrue("Non-32-byte sign must throw at row ${v.index}", threw)
                }
                continue
            }

            assertEquals("BIP-340 verify mismatch at row ${v.index}", v.expected, Schnorr.verify(msg, sig, pub))

            v.secretKeyHex?.let { skHex ->
                val sk = skHex.hexToBytes()
                assertEquals(
                    "BIP-340 x-only pubkey mismatch at row ${v.index}",
                    v.publicKeyHex.lowercase(),
                    Schnorr.publicKeyXOnly(sk).toHex()
                )
                val produced = Schnorr.sign(msg, sk)
                assertTrue("Self-signed msg failed BIP-340 verify at row ${v.index}", Schnorr.verify(msg, produced, pub))
            }
        }
    }

    @Test(expected = IllegalStateException::class)
    fun signTransactionFailsWhenProducedSignatureFailsSchnorrVerify() {
        val (rawTx, utxos, privateKey) = fixture()
        KaspaTransactionSigner.signDigestForTests = { _, _ -> ByteArray(64) { 0x11 } }
        try {
            KaspaTransactionSigner.signTransaction(rawTx, utxos, privateKey)
        } finally {
            KaspaTransactionSigner.signDigestForTests = null
        }
    }
}
