package app.kyrn.base

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigInteger
import java.util.Locale

class BaseSignerTest {
    private companion object {
        val SECP256K1_N = BigInteger(
            "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141",
            16
        )
        const val KEY_A_HEX = "0xd224f35c694af7f12be4ba18ac5a9e1ac774633200ab2302d23839cef0a12f03"
        const val ADDR_A = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val KEY_B_HEX = "0x4c0883a69102937d6231471b5dbb6204fe5129617082792ae468d01a3f362318"
        const val ADDR_B = "0x2c7536E3605D9C16a7a3D7b1898e529396a65c23"
        const val RECIPIENT_V = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val RECIPIENT_DEAD = "0x000000000000000000000000000000000000dEaD"
        const val RECIPIENT_MAX = "0xFFfFfFffFFfffFFfFFfFFFFFffFFFffffFfFFFfF"
    }

    @After
    fun tearDown() {
        BaseSigner.signCompactForTests = null
    }

    private data class Eip1559Vector(
        val name: String,
        val isUsdc: Boolean,
        val privateKeyHex: String,
        val from: String,
        val nonce: String,
        val maxPriorityFeePerGas: String,
        val maxFeePerGas: String,
        val gasLimit: String,
        val recipient: String,
        val txTo: String,
        val amountOrValue: String,
        val dataHex: String,
        val unsignedSerialized: String,
        val signingHash: String,
        val yParity: Int,
        val rHex: String,
        val sHex: String,
        val signedSerialized: String,
        val txHash: String
    )

    private fun String.hexToBytes(): ByteArray {
        val clean = removePrefix("0x")
        if (clean.isEmpty()) return ByteArray(0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun ByteArray.toHex0x(): String =
        "0x" + joinToString("") { "%02x".format(Locale.ROOT, it) }

    private fun bigIntToFixed32(value: BigInteger): ByteArray {
        val raw = value.toByteArray()
        val srcOffset = if (raw.size > 1 && raw[0] == 0.toByte()) 1 else 0
        val len = raw.size - srcOffset
        val out = ByteArray(32)
        System.arraycopy(raw, srcOffset, out, 32 - len, len)
        return out
    }

    private fun baseUsdcRequest(
        recipient: String = RECIPIENT_V,
        amountUnits: BigInteger = BigInteger.valueOf(1_000_000L),
        expectedFrom: String = ADDR_A,
        nonce: BigInteger = BigInteger.ZERO,
        maxPriorityFeePerGas: BigInteger = BigInteger.valueOf(1_000_000L),
        maxFeePerGas: BigInteger = BigInteger.valueOf(12_000_000L),
        gasLimit: BigInteger = BigInteger.valueOf(65_000L),
        l1FeeCeilingWei: BigInteger = BigInteger.ZERO
    ): BaseSignRequest.UsdcTransfer = BaseSignRequest.UsdcTransfer(
        recipient = recipient,
        amountUnits = amountUnits,
        expectedFrom = expectedFrom,
        nonce = nonce,
        maxPriorityFeePerGas = maxPriorityFeePerGas,
        maxFeePerGas = maxFeePerGas,
        gasLimit = gasLimit,
        l1FeeCeilingWei = l1FeeCeilingWei
    )

    private fun baseEthRequest(
        recipient: String = RECIPIENT_V,
        valueWei: BigInteger = BigInteger.valueOf(330_000_000_000_000L),
        expectedFrom: String = ADDR_A,
        nonce: BigInteger = BigInteger.ONE,
        maxPriorityFeePerGas: BigInteger = BigInteger.valueOf(1_000_000L),
        maxFeePerGas: BigInteger = BigInteger.valueOf(12_000_000L),
        gasLimit: BigInteger = BigInteger.valueOf(21_000L),
        l1FeeCeilingWei: BigInteger = BigInteger.ZERO,
        isCancel: Boolean = false
    ): BaseSignRequest.EthSend = BaseSignRequest.EthSend(
        recipient = recipient,
        valueWei = valueWei,
        expectedFrom = expectedFrom,
        nonce = nonce,
        maxPriorityFeePerGas = maxPriorityFeePerGas,
        maxFeePerGas = maxFeePerGas,
        gasLimit = gasLimit,
        l1FeeCeilingWei = l1FeeCeilingWei,
        isCancel = isCancel
    )

    @Test
    fun eip1559GoldenVectorsMatchEthersByteForByte() {
        val vectors = listOf(
            Eip1559Vector(
                name = "usdc_transfer_basic",
                isUsdc = true,
                privateKeyHex = KEY_A_HEX,
                from = ADDR_A,
                nonce = "0",
                maxPriorityFeePerGas = "1000000",
                maxFeePerGas = "12000000",
                gasLimit = "65000",
                recipient = RECIPIENT_V,
                txTo = BaseConstants.USDC_CONTRACT,
                amountOrValue = "1000000",
                dataHex = "0xa9059cbb000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa9604500000000000000000000000000000000000000000000000000000000000f4240",
                unsignedSerialized = "0x02f86c82210580830f424083b71b0082fde894833589fcd6edb6e08f4c7c32d4f71b54bda0291380b844a9059cbb000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa9604500000000000000000000000000000000000000000000000000000000000f4240c0",
                signingHash = "0x76c084ef873d7efd043fe02e4aa132d1d9dfc1483e6ecf5b960255612e0560fa",
                yParity = 0,
                rHex = "0x8f542ab8faf8b3a68304dcf4a9212aa2affb6a8f82eb6695a857958a5372953c",
                sHex = "0x7c287adedc579cc14feb34c57e7000b84a11b53b888ccdf2c2e46cdcff220b80",
                signedSerialized = "0x02f8af82210580830f424083b71b0082fde894833589fcd6edb6e08f4c7c32d4f71b54bda0291380b844a9059cbb000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa9604500000000000000000000000000000000000000000000000000000000000f4240c080a08f542ab8faf8b3a68304dcf4a9212aa2affb6a8f82eb6695a857958a5372953ca07c287adedc579cc14feb34c57e7000b84a11b53b888ccdf2c2e46cdcff220b80",
                txHash = "0x51338ae1ed45b4e1b0e73d86ec914084e81764fe3aa3b9ad98bc51db8f0c2df6"
            ),
            Eip1559Vector(
                name = "usdc_transfer_nonce_boundary",
                isUsdc = true,
                privateKeyHex = KEY_A_HEX,
                from = ADDR_A,
                nonce = "127",
                maxPriorityFeePerGas = "1",
                maxFeePerGas = "5000000",
                gasLimit = "70000",
                recipient = RECIPIENT_DEAD,
                txTo = BaseConstants.USDC_CONTRACT,
                amountOrValue = "250000",
                dataHex = "0xa9059cbb000000000000000000000000000000000000000000000000000000000000dead000000000000000000000000000000000000000000000000000000000003d090",
                unsignedSerialized = "0x02f86a8221057f01834c4b408301117094833589fcd6edb6e08f4c7c32d4f71b54bda0291380b844a9059cbb000000000000000000000000000000000000000000000000000000000000dead000000000000000000000000000000000000000000000000000000000003d090c0",
                signingHash = "0x1b601a4654aa9016a9a1d63c4690fffb3317d7a651ca3a5cbe29428fa9054478",
                yParity = 0,
                rHex = "0x704507a90a62d17cc43a0102e79c830a128ebdeb5605062521f8cd3a0a1a6649",
                sHex = "0x6689a306a7891e4708d77f260f5a233cf886d4b4fd1588e43d4ffc71663962d2",
                signedSerialized = "0x02f8ad8221057f01834c4b408301117094833589fcd6edb6e08f4c7c32d4f71b54bda0291380b844a9059cbb000000000000000000000000000000000000000000000000000000000000dead000000000000000000000000000000000000000000000000000000000003d090c080a0704507a90a62d17cc43a0102e79c830a128ebdeb5605062521f8cd3a0a1a6649a06689a306a7891e4708d77f260f5a233cf886d4b4fd1588e43d4ffc71663962d2",
                txHash = "0xbd05935ed7c10484336de624692467a31abb076d6a74226a0de1354d6770ee1c"
            ),
            Eip1559Vector(
                name = "usdc_transfer_nonce_128",
                isUsdc = true,
                privateKeyHex = KEY_A_HEX,
                from = ADDR_A,
                nonce = "128",
                maxPriorityFeePerGas = "0",
                maxFeePerGas = "5000000",
                gasLimit = "70000",
                recipient = RECIPIENT_DEAD,
                txTo = BaseConstants.USDC_CONTRACT,
                amountOrValue = "5000000",
                dataHex = "0xa9059cbb000000000000000000000000000000000000000000000000000000000000dead00000000000000000000000000000000000000000000000000000000004c4b40",
                unsignedSerialized = "0x02f86b822105818080834c4b408301117094833589fcd6edb6e08f4c7c32d4f71b54bda0291380b844a9059cbb000000000000000000000000000000000000000000000000000000000000dead00000000000000000000000000000000000000000000000000000000004c4b40c0",
                signingHash = "0x5e5ca62ec893f53982ae1181b6afeb5d2496932ba16847843027340067b19415",
                yParity = 1,
                rHex = "0x7809b2b7adbcf9f042e6ac241935c876c6b2ee324664de8c163b742730c25a0f",
                sHex = "0x2c5e7cf4cc18dee15784079f7b42886f289b3e7eb0c6c57c4f1a6f7aaae2f3ff",
                signedSerialized = "0x02f8ae822105818080834c4b408301117094833589fcd6edb6e08f4c7c32d4f71b54bda0291380b844a9059cbb000000000000000000000000000000000000000000000000000000000000dead00000000000000000000000000000000000000000000000000000000004c4b40c001a07809b2b7adbcf9f042e6ac241935c876c6b2ee324664de8c163b742730c25a0fa02c5e7cf4cc18dee15784079f7b42886f289b3e7eb0c6c57c4f1a6f7aaae2f3ff",
                txHash = "0x25810d5b62d070452b8b845dcc4f85e3f96fe9ae22c51813b0633aa62066ce83"
            ),
            Eip1559Vector(
                name = "eth_send_basic",
                isUsdc = false,
                privateKeyHex = KEY_A_HEX,
                from = ADDR_A,
                nonce = "1",
                maxPriorityFeePerGas = "1000000",
                maxFeePerGas = "12000000",
                gasLimit = "21000",
                recipient = RECIPIENT_V,
                txTo = RECIPIENT_V,
                amountOrValue = "330000000000000",
                dataHex = "0x",
                unsignedSerialized = "0x02ee82210501830f424083b71b0082520894d8da6bf26964af9d7eed9e03e53415d37aa9604587012c221cc6a00080c0",
                signingHash = "0x80f7e0ec8575ec692d9604e548628089faf8bb9a42d2d23aee59316a8dd4ccbc",
                yParity = 1,
                rHex = "0x12f04138d6b29998278cc7f4283f7c74c3f8d28bd5542d22fdbbc9d155238fc7",
                sHex = "0x4f33a5c300a8cc9b71c6b7868490c2fc732ab171a6cfd5829c2ba0bd736d19a9",
                signedSerialized = "0x02f87182210501830f424083b71b0082520894d8da6bf26964af9d7eed9e03e53415d37aa9604587012c221cc6a00080c001a012f04138d6b29998278cc7f4283f7c74c3f8d28bd5542d22fdbbc9d155238fc7a04f33a5c300a8cc9b71c6b7868490c2fc732ab171a6cfd5829c2ba0bd736d19a9",
                txHash = "0x796e94e9c1d05e926dfb87fd88e13090f8d6fffed73f5b9808e188bd59f01332"
            ),
            Eip1559Vector(
                name = "eth_send_large_nonce",
                isUsdc = false,
                privateKeyHex = KEY_B_HEX,
                from = ADDR_B,
                nonce = "1048576",
                maxPriorityFeePerGas = "1500000",
                maxFeePerGas = "30000000000",
                gasLimit = "21000",
                recipient = RECIPIENT_MAX,
                txTo = RECIPIENT_MAX,
                amountOrValue = "1000000000000000000",
                dataHex = "0x",
                unsignedSerialized = "0x02f4822105831000008316e3608506fc23ac0082520894ffffffffffffffffffffffffffffffffffffffff880de0b6b3a764000080c0",
                signingHash = "0x3bafce2ae712dc6b9af4cb0624414784ae514e3a9eb13712099ccd75b27de014",
                yParity = 1,
                rHex = "0xd71b6a44b053dc3cfe0ca869784ce0880292b3c07f98571ff41e0ebe316a452f",
                sHex = "0x59934e1fba3f2069d2ce3c4238c39ddd44e522d3d0affa5451eb63e216e95b99",
                signedSerialized = "0x02f877822105831000008316e3608506fc23ac0082520894ffffffffffffffffffffffffffffffffffffffff880de0b6b3a764000080c001a0d71b6a44b053dc3cfe0ca869784ce0880292b3c07f98571ff41e0ebe316a452fa059934e1fba3f2069d2ce3c4238c39ddd44e522d3d0affa5451eb63e216e95b99",
                txHash = "0x27dcec55b54012b64e3b472bd1d3e48c70c358cb9632e7ec68b3df56627baa26"
            ),
            Eip1559Vector(
                name = "eth_send_one_wei",
                isUsdc = false,
                privateKeyHex = KEY_B_HEX,
                from = ADDR_B,
                nonce = "255",
                maxPriorityFeePerGas = "1",
                maxFeePerGas = "2",
                gasLimit = "21000",
                recipient = RECIPIENT_DEAD,
                txTo = RECIPIENT_DEAD,
                amountOrValue = "1",
                dataHex = "0x",
                unsignedSerialized = "0x02e282210581ff010282520894000000000000000000000000000000000000dead0180c0",
                signingHash = "0x0265045dff94f03621188264a28d264f15c2243bbf12d8bc134a21ce8503fd59",
                yParity = 1,
                rHex = "0x9f855b5ddcf0a7d070d182c517dc9815a3a06da63b8a93b7fb0a44a5673bffb7",
                sHex = "0x4b2fa74b098177857b61db7c4705dd02910ca09961380cc3a935b9ba935e6ad4",
                signedSerialized = "0x02f86582210581ff010282520894000000000000000000000000000000000000dead0180c001a09f855b5ddcf0a7d070d182c517dc9815a3a06da63b8a93b7fb0a44a5673bffb7a04b2fa74b098177857b61db7c4705dd02910ca09961380cc3a935b9ba935e6ad4",
                txHash = "0xeedc24027fef802bb1225dff2117bee9e1152d86da1d32bab2bae5932e573d6a"
            ),
            Eip1559Vector(
                name = "usdc_transfer_keyB",
                isUsdc = true,
                privateKeyHex = KEY_B_HEX,
                from = ADDR_B,
                nonce = "9",
                maxPriorityFeePerGas = "2000000",
                maxFeePerGas = "100000000",
                gasLimit = "80000",
                recipient = RECIPIENT_MAX,
                txTo = BaseConstants.USDC_CONTRACT,
                amountOrValue = "123456789",
                dataHex = "0xa9059cbb000000000000000000000000ffffffffffffffffffffffffffffffffffffffff00000000000000000000000000000000000000000000000000000000075bcd15",
                unsignedSerialized = "0x02f86e82210509831e84808405f5e1008301388094833589fcd6edb6e08f4c7c32d4f71b54bda0291380b844a9059cbb000000000000000000000000ffffffffffffffffffffffffffffffffffffffff00000000000000000000000000000000000000000000000000000000075bcd15c0",
                signingHash = "0xd3c09c9c0d4c41dfe98530f01e00ea4cff633f30e94fa75fe88c269c676c5167",
                yParity = 1,
                rHex = "0xc0606a482d5027e3a04272e608445f6e17ff9ca5f721f71b3be6039f32b78f12",
                sHex = "0x3b9723cd88f63814640bc00a7a739566cbb662f9124ebb56dbb788e70a32715b",
                signedSerialized = "0x02f8b182210509831e84808405f5e1008301388094833589fcd6edb6e08f4c7c32d4f71b54bda0291380b844a9059cbb000000000000000000000000ffffffffffffffffffffffffffffffffffffffff00000000000000000000000000000000000000000000000000000000075bcd15c001a0c0606a482d5027e3a04272e608445f6e17ff9ca5f721f71b3be6039f32b78f12a03b9723cd88f63814640bc00a7a739566cbb662f9124ebb56dbb788e70a32715b",
                txHash = "0x90f7e26a8e195a35dd8a1384ae4b9a828351c43420e0dac657b2d78b26eadf9e"
            )
        )

        for (v in vectors) {
            val privKey = v.privateKeyHex.hexToBytes()
            val nonce = BigInteger(v.nonce)
            val maxPriority = BigInteger(v.maxPriorityFeePerGas)
            val maxFee = BigInteger(v.maxFeePerGas)
            val gasLimit = BigInteger(v.gasLimit)
            val amountOrValue = BigInteger(v.amountOrValue)

            val request: BaseSignRequest = if (v.isUsdc) {
                assertEquals(
                    "Calldata mismatch for ${v.name}",
                    v.dataHex,
                    Erc20.transferCalldata(Eip55.parse(v.recipient)!!, amountOrValue).toHex0x()
                )
                baseUsdcRequest(
                    recipient = v.recipient,
                    amountUnits = amountOrValue,
                    expectedFrom = v.from,
                    nonce = nonce,
                    maxPriorityFeePerGas = maxPriority,
                    maxFeePerGas = maxFee,
                    gasLimit = gasLimit,
                    l1FeeCeilingWei = BigInteger.ZERO
                )
            } else {
                baseEthRequest(
                    recipient = v.recipient,
                    valueWei = amountOrValue,
                    expectedFrom = v.from,
                    nonce = nonce,
                    maxPriorityFeePerGas = maxPriority,
                    maxFeePerGas = maxFee,
                    gasLimit = gasLimit,
                    l1FeeCeilingWei = BigInteger.ZERO
                )
            }

            val totalFee = gasLimit.multiply(maxFee)
            if (totalFee > BaseConstants.MAX_TOTAL_FEE_WEI) {
                val refused = BaseSigner.sign(request, privKey)
                assertEquals(
                    "Expected FEES_TOO_HIGH for ${v.name}",
                    BaseSignResult.Refused(BaseSignRefusal.FEES_TOO_HIGH),
                    refused
                )
                val unsignedTx = BaseSigner.encodeUnsignedEip1559(
                    chainId = BaseConstants.CHAIN_ID_BIG,
                    nonce = nonce,
                    maxPriorityFeePerGas = maxPriority,
                    maxFeePerGas = maxFee,
                    gasLimit = gasLimit,
                    to20 = Eip55.parse(v.txTo)!!,
                    valueWei = if (v.isUsdc) BigInteger.ZERO else amountOrValue,
                    data = v.dataHex.hexToBytes()
                )
                assertEquals("unsignedSerialized mismatch for ${v.name}", v.unsignedSerialized, unsignedTx.toHex0x())
                val signingHashBytes = Keccak.keccak256(unsignedTx)
                assertEquals("signingHash mismatch for ${v.name}", v.signingHash, signingHashBytes.toHex0x())

                val expectedR = v.rHex.hexToBytes()
                val expectedS = v.sHex.hexToBytes()
                assertEquals(
                    "recovery mismatch for ${v.name}",
                    v.from,
                    BaseSigner.recoverAddressFromDigest(signingHashBytes, expectedR, expectedS, v.yParity)
                )

                val signedTx = BaseSigner.encodeSignedEip1559(
                    chainId = BaseConstants.CHAIN_ID_BIG,
                    nonce = nonce,
                    maxPriorityFeePerGas = maxPriority,
                    maxFeePerGas = maxFee,
                    gasLimit = gasLimit,
                    to20 = Eip55.parse(v.txTo)!!,
                    valueWei = if (v.isUsdc) BigInteger.ZERO else amountOrValue,
                    data = v.dataHex.hexToBytes(),
                    yParity = v.yParity,
                    r32 = expectedR,
                    s32 = expectedS
                )
                assertEquals("signedSerialized mismatch for ${v.name}", v.signedSerialized, signedTx.toHex0x())
                assertEquals("txHash mismatch for ${v.name}", v.txHash, Keccak.keccak256(signedTx).toHex0x())
            } else {
                val result = BaseSigner.sign(request, privKey)
                assertTrue("Expected Signed for ${v.name}, got $result", result is BaseSignResult.Signed)
                val signed = result as BaseSignResult.Signed

                assertEquals("from mismatch for ${v.name}", v.from, signed.from)
                assertEquals("nonce mismatch for ${v.name}", nonce, signed.nonce)
                assertEquals("totalFeeCeilingWei mismatch for ${v.name}", totalFee, signed.totalFeeCeilingWei)
                assertEquals("unsignedSerialized mismatch for ${v.name}", v.unsignedSerialized, signed.unsignedTx.toHex0x())
                assertEquals("signingHash mismatch for ${v.name}", v.signingHash, signed.signingHash)
                assertEquals("yParity mismatch for ${v.name}", v.yParity, signed.yParity)
                assertEquals("r mismatch for ${v.name}", v.rHex, signed.r.toHex0x())
                assertEquals("s mismatch for ${v.name}", v.sHex, signed.s.toHex0x())
                assertEquals("signedSerialized mismatch for ${v.name}", v.signedSerialized, signed.rawTx.toHex0x())
                assertEquals("txHash mismatch for ${v.name}", v.txHash, signed.txHash)

                assertEquals(
                    v.from,
                    BaseSigner.recoverAddressFromDigest(
                        signed.signingHash.hexToBytes(),
                        signed.r,
                        signed.s,
                        signed.yParity
                    )
                )
            }
        }
    }

    @Test
    fun personalSignAndRecoveryMatchEthersVectorsAndFailClosed() {
        val vectors = listOf(
            listOf(
                KEY_A_HEX,
                ADDR_A,
                "kyrn-tip-v1:usdc_base:0xabababababababababababababababababababababababababababababababab:1111111111111111111111111111111111111111111111111111111111111111:2222222222222222222222222222222222222222222222222222222222222222:1000000",
                "0xa3eb4290745f8afca883e6ba7edebce9cb243eccee5ad6bdfcf19817af8d5e52",
                "0xe6c8e426bfc6bb70fe7070fe4abcb1d20aba549f6f287e16cabce3e53c8b96080e1744c2235ef80881e33311f67224ff21d90fa5302f4299420e42039e8ee0e81c",
                "0xe6c8e426bfc6bb70fe7070fe4abcb1d20aba549f6f287e16cabce3e53c8b9608",
                "0x0e1744c2235ef80881e33311f67224ff21d90fa5302f4299420e42039e8ee0e8",
                "28"
            ),
            listOf(
                KEY_A_HEX,
                ADDR_A,
                "kyrn-tip-v1:eth_base:0xcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcdcd:3333333333333333333333333333333333333333333333333333333333333333:4444444444444444444444444444444444444444444444444444444444444444:330000000000000",
                "0xe6d7b6e85b371223028140122ac45da61dac910523a296f79b4a2fb27738fe69",
                "0x2fa21b807e44c1fc8bf3b3363c7a550d14e6a1557d9753b9e725ff44535ac45569c598a50459df801df700900ba43146e0c2d7fca76d33bfbf0d9d8db367855e1c",
                "0x2fa21b807e44c1fc8bf3b3363c7a550d14e6a1557d9753b9e725ff44535ac455",
                "0x69c598a50459df801df700900ba43146e0c2d7fca76d33bfbf0d9d8db367855e",
                "28"
            )
        )

        for (v in vectors) {
            val privKey = v[0].hexToBytes()
            val expectedAddr = v[1]
            val message = v[2]
            val expectedDigest = v[3]
            val expectedSig = v[4]
            val expectedR = v[5]
            val expectedS = v[6]
            val expectedV = v[7].toInt()

            assertEquals(expectedDigest, BaseSigner.eip191Digest(message).toHex0x())

            val sig65 = BaseSigner.personalSign(message, privKey)
            assertEquals(65, sig65.size)
            assertEquals(expectedSig, sig65.toHex0x())
            assertEquals(expectedR, sig65.copyOfRange(0, 32).toHex0x())
            assertEquals(expectedS, sig65.copyOfRange(32, 64).toHex0x())
            assertEquals(expectedV, sig65[64].toInt() and 0xff)

            assertEquals(expectedAddr, BaseSigner.recoverPersonalSigner(message, sig65))
            assertNotEquals(expectedAddr, BaseSigner.recoverPersonalSigner("$message!", sig65))

            for (badV in intArrayOf(0, 1, 26, 29, 30, 255)) {
                val mutated = sig65.copyOf()
                mutated[64] = badV.toByte()
                assertNull("Expected null for v=$badV", BaseSigner.recoverPersonalSigner(message, mutated))
            }

            val lowS = BigInteger(1, sig65.copyOfRange(32, 64))
            val highSBytes = bigIntToFixed32(SECP256K1_N.subtract(lowS))
            val highSSameV = sig65.copyOf().also { highSBytes.copyInto(it, 32) }
            val highSFlippedV = highSSameV.copyOf().also {
                it[64] = (if (expectedV == 27) 28 else 27).toByte()
            }
            assertNull(BaseSigner.recoverPersonalSigner(message, highSSameV))
            assertNull(BaseSigner.recoverPersonalSigner(message, highSFlippedV))
        }

        val sampleMsg = "base-personal-sign-check"
        assertNull(BaseSigner.recoverPersonalSigner(sampleMsg, ByteArray(0)))
        assertNull(BaseSigner.recoverPersonalSigner(sampleMsg, ByteArray(64)))
        assertNull(BaseSigner.recoverPersonalSigner(sampleMsg, ByteArray(66)))

        val zeroR = ByteArray(65).apply {
            this[63] = 1
            this[64] = 27
        }
        assertNull(BaseSigner.recoverPersonalSigner(sampleMsg, zeroR))

        val zeroS = ByteArray(65).apply {
            this[31] = 1
            this[64] = 27
        }
        assertNull(BaseSigner.recoverPersonalSigner(sampleMsg, zeroS))

        val overflowR = ByteArray(65).apply {
            bigIntToFixed32(SECP256K1_N).copyInto(this, 0)
            this[63] = 1
            this[64] = 27
        }
        assertNull(BaseSigner.recoverPersonalSigner(sampleMsg, overflowR))

        val utf8Msg = "Tip 1.50 USDC \u2713"
        val privA = KEY_A_HEX.hexToBytes()
        val utf8Sig = BaseSigner.personalSign(utf8Msg, privA)
        assertEquals(ADDR_A, BaseSigner.recoverPersonalSigner(utf8Msg, utf8Sig))

        assertThrowsIllegalArgument { BaseSigner.personalSign(sampleMsg, ByteArray(31)) }
        assertThrowsIllegalArgument { BaseSigner.personalSign(sampleMsg, ByteArray(32)) }
    }

    @Test
    fun signRefusesEveryFailureReasonFailClosed() {
        val privA = KEY_A_HEX.hexToBytes()
        val privB = KEY_B_HEX.hexToBytes()
        val observedRefusals = LinkedHashSet<BaseSignRefusal>()

        fun assertRefused(expected: BaseSignRefusal, req: BaseSignRequest, key: ByteArray = privA) {
            val res = BaseSigner.sign(req, key)
            assertEquals("Expected $expected, got $res", BaseSignResult.Refused(expected), res)
            observedRefusals.add(expected)
        }

        assertRefused(BaseSignRefusal.INVALID_PRIVATE_KEY, baseUsdcRequest(), ByteArray(31))
        assertRefused(BaseSignRefusal.INVALID_PRIVATE_KEY, baseUsdcRequest(), ByteArray(33))
        assertRefused(BaseSignRefusal.INVALID_PRIVATE_KEY, baseUsdcRequest(), ByteArray(32))
        assertRefused(BaseSignRefusal.INVALID_PRIVATE_KEY, baseUsdcRequest(), bigIntToFixed32(SECP256K1_N))

        assertRefused(BaseSignRefusal.INVALID_EXPECTED_FROM, baseUsdcRequest(expectedFrom = "not-an-address"))
        assertRefused(
            BaseSignRefusal.INVALID_EXPECTED_FROM,
            baseUsdcRequest(expectedFrom = "0x1DD9058722aBEE7Eb7c24B7270c5F88D342E2e90")
        )
        assertRefused(
            BaseSignRefusal.INVALID_EXPECTED_FROM,
            baseUsdcRequest(expectedFrom = BaseConstants.ZERO_ADDRESS)
        )

        assertRefused(BaseSignRefusal.SENDER_MISMATCH, baseUsdcRequest(expectedFrom = ADDR_B), privA)
        assertRefused(BaseSignRefusal.SENDER_MISMATCH, baseEthRequest(expectedFrom = ADDR_A), privB)

        assertRefused(BaseSignRefusal.INVALID_RECIPIENT, baseUsdcRequest(recipient = "bad"))
        assertRefused(
            BaseSignRefusal.INVALID_RECIPIENT,
            baseUsdcRequest(recipient = RECIPIENT_V.removePrefix("0x"))
        )
        assertRefused(
            BaseSignRefusal.INVALID_RECIPIENT,
            baseEthRequest(recipient = "0xD8dA6BF26964aF9D7eEd9e03E53415D37aA96045")
        )

        assertRefused(
            BaseSignRefusal.ZERO_ADDRESS_RECIPIENT,
            baseUsdcRequest(recipient = BaseConstants.ZERO_ADDRESS)
        )
        assertRefused(
            BaseSignRefusal.ZERO_ADDRESS_RECIPIENT,
            baseEthRequest(recipient = BaseConstants.ZERO_ADDRESS)
        )

        assertRefused(
            BaseSignRefusal.USDC_CONTRACT_RECIPIENT,
            baseUsdcRequest(recipient = BaseConstants.USDC_CONTRACT)
        )
        assertRefused(
            BaseSignRefusal.USDC_CONTRACT_RECIPIENT,
            baseUsdcRequest(recipient = BaseConstants.USDC_CONTRACT.lowercase(Locale.ROOT))
        )

        assertRefused(BaseSignRefusal.INVALID_AMOUNT, baseUsdcRequest(amountUnits = BigInteger.ZERO))
        assertRefused(BaseSignRefusal.INVALID_AMOUNT, baseUsdcRequest(amountUnits = BigInteger.valueOf(-1L)))
        assertRefused(
            BaseSignRefusal.INVALID_AMOUNT,
            baseUsdcRequest(amountUnits = BaseConstants.MAX_UINT256.add(BigInteger.ONE))
        )
        assertRefused(BaseSignRefusal.INVALID_AMOUNT, baseEthRequest(valueWei = BigInteger.ZERO))
        assertRefused(BaseSignRefusal.INVALID_AMOUNT, baseEthRequest(valueWei = BigInteger.valueOf(-1L)))
        assertRefused(
            BaseSignRefusal.INVALID_AMOUNT,
            baseEthRequest(valueWei = BaseConstants.MAX_UINT256.add(BigInteger.ONE))
        )

        assertRefused(BaseSignRefusal.INVALID_NONCE, baseUsdcRequest(nonce = BigInteger.valueOf(-1L)))
        val maxUint64 = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE)
        assertRefused(BaseSignRefusal.INVALID_NONCE, baseEthRequest(nonce = maxUint64))

        assertRefused(
            BaseSignRefusal.INVALID_GAS_LIMIT,
            baseEthRequest(gasLimit = BigInteger.valueOf(20_999L))
        )
        assertRefused(
            BaseSignRefusal.INVALID_GAS_LIMIT,
            baseEthRequest(gasLimit = BigInteger.valueOf(100_001L))
        )
        assertRefused(
            BaseSignRefusal.INVALID_GAS_LIMIT,
            baseUsdcRequest(gasLimit = BigInteger.valueOf(29_999L))
        )
        assertRefused(
            BaseSignRefusal.INVALID_GAS_LIMIT,
            baseUsdcRequest(gasLimit = BigInteger.valueOf(200_001L))
        )
        assertTrue(BaseSigner.sign(baseEthRequest(gasLimit = BigInteger.valueOf(21_000L)), privA) is BaseSignResult.Signed)
        assertTrue(BaseSigner.sign(baseEthRequest(gasLimit = BigInteger.valueOf(100_000L)), privA) is BaseSignResult.Signed)
        assertTrue(BaseSigner.sign(baseUsdcRequest(gasLimit = BigInteger.valueOf(30_000L)), privA) is BaseSignResult.Signed)
        assertTrue(BaseSigner.sign(baseUsdcRequest(gasLimit = BigInteger.valueOf(200_000L)), privA) is BaseSignResult.Signed)

        assertRefused(
            BaseSignRefusal.INVALID_FEE_PARAMETERS,
            baseUsdcRequest(maxPriorityFeePerGas = BigInteger.valueOf(-1L))
        )
        assertRefused(
            BaseSignRefusal.INVALID_FEE_PARAMETERS,
            baseUsdcRequest(maxPriorityFeePerGas = BigInteger.ZERO, maxFeePerGas = BigInteger.ZERO)
        )
        assertRefused(
            BaseSignRefusal.INVALID_FEE_PARAMETERS,
            baseUsdcRequest(maxPriorityFeePerGas = BigInteger.ZERO, maxFeePerGas = BigInteger.valueOf(-1L))
        )
        assertRefused(
            BaseSignRefusal.INVALID_FEE_PARAMETERS,
            baseUsdcRequest(
                maxPriorityFeePerGas = BigInteger.valueOf(13_000_000L),
                maxFeePerGas = BigInteger.valueOf(12_000_000L)
            )
        )
        assertRefused(
            BaseSignRefusal.INVALID_FEE_PARAMETERS,
            baseUsdcRequest(l1FeeCeilingWei = BigInteger.valueOf(-1L))
        )

        val exactL2Fee = BigInteger.valueOf(65_000L).multiply(BigInteger.valueOf(12_000_000L))
        val exactL1ToCeiling = BaseConstants.MAX_TOTAL_FEE_WEI.subtract(exactL2Fee)
        val atCeiling = BaseSigner.sign(baseUsdcRequest(l1FeeCeilingWei = exactL1ToCeiling), privA)
        assertTrue("Exact MAX_TOTAL_FEE_WEI must be allowed, got $atCeiling", atCeiling is BaseSignResult.Signed)
        assertEquals(BaseConstants.MAX_TOTAL_FEE_WEI, (atCeiling as BaseSignResult.Signed).totalFeeCeilingWei)

        assertRefused(
            BaseSignRefusal.FEES_TOO_HIGH,
            baseUsdcRequest(l1FeeCeilingWei = exactL1ToCeiling.add(BigInteger.ONE))
        )
        assertRefused(
            BaseSignRefusal.FEES_TOO_HIGH,
            baseEthRequest(
                gasLimit = BigInteger.valueOf(100_000L),
                maxPriorityFeePerGas = BigInteger.ONE,
                maxFeePerGas = BigInteger.valueOf(1_000_000_001L),
                l1FeeCeilingWei = BigInteger.ZERO
            )
        )

        try {
            BaseSigner.signCompactForTests = { _, _ -> ByteArray(64) { 0x11 } }
            assertRefused(BaseSignRefusal.SIGNATURE_VERIFICATION_FAILED, baseUsdcRequest())
            BaseSigner.signCompactForTests = { _, _ -> ByteArray(63) }
            assertRefused(BaseSignRefusal.SIGNATURE_VERIFICATION_FAILED, baseEthRequest())
        } finally {
            BaseSigner.signCompactForTests = null
        }

        assertEquals(BaseSignRefusal.entries.toSet(), observedRefusals)
    }

    @Test
    fun signNormalizesHighSFromSignerHookToCanonicalLowS() {
        val privA = KEY_A_HEX.hexToBytes()
        val expectedR = "0x8f542ab8faf8b3a68304dcf4a9212aa2affb6a8f82eb6695a857958a5372953c".hexToBytes()
        val expectedS = "0x7c287adedc579cc14feb34c57e7000b84a11b53b888ccdf2c2e46cdcff220b80".hexToBytes()
        val highS = bigIntToFixed32(SECP256K1_N.subtract(BigInteger(1, expectedS)))
        val highSSig64 = ByteArray(64).also {
            expectedR.copyInto(it, 0)
            highS.copyInto(it, 32)
        }

        val result = try {
            BaseSigner.signCompactForTests = { _, _ -> highSSig64 }
            BaseSigner.sign(baseUsdcRequest(), privA)
        } finally {
            BaseSigner.signCompactForTests = null
        }

        assertTrue("Expected Signed after high-S canonicalization, got $result", result is BaseSignResult.Signed)
        val signed = result as BaseSignResult.Signed
        assertEquals(0, signed.yParity)
        assertArrayEquals(expectedR, signed.r)
        assertArrayEquals(expectedS, signed.s)
        assertEquals("0x51338ae1ed45b4e1b0e73d86ec914084e81764fe3aa3b9ad98bc51db8f0c2df6", signed.txHash)
    }

    @Test
    fun signAcceptsLowercaseAndUppercaseAddressesAndOutputsChecksummedFrom() {
        val privA = KEY_A_HEX.hexToBytes()
        val req = baseUsdcRequest(
            expectedFrom = ADDR_A.lowercase(Locale.ROOT),
            recipient = "0x" + RECIPIENT_V.removePrefix("0x").uppercase(Locale.ROOT)
        )
        val res = BaseSigner.sign(req, privA)
        assertTrue(res is BaseSignResult.Signed)
        val signed = res as BaseSignResult.Signed
        assertEquals(ADDR_A, signed.from)
        assertEquals("0x51338ae1ed45b4e1b0e73d86ec914084e81764fe3aa3b9ad98bc51db8f0c2df6", signed.txHash)
    }

    @Test
    fun signIntegratesWithUseBaseSigningKeyAndZeroesPrivateKey() {
        val entropy4 = "0x68a79eaca2324873eacc50cb9c6eca8cc68ea5d936f98787c60c7ebc74e6ce7c".hexToBytes()
        var leakedPriv: ByteArray? = null

        val result = BaseKeyDerivation.useBaseSigningKey(entropy4) { priv, addr ->
            leakedPriv = priv
            assertEquals(ADDR_A, addr)
            BaseSigner.sign(baseUsdcRequest(expectedFrom = addr), priv)
        }

        assertTrue(result is BaseSignResult.Signed)
        assertEquals(
            "0x51338ae1ed45b4e1b0e73d86ec914084e81764fe3aa3b9ad98bc51db8f0c2df6",
            (result as BaseSignResult.Signed).txHash
        )
        assertTrue("Private key buffer must be zeroed after signing", leakedPriv!!.all { it == 0.toByte() })
    }

    @Test
    fun cancelSigningEnforcesZeroValueSelfSendAndExact21000Gas() {
        val privA = KEY_A_HEX.hexToBytes()

        assertEquals(
            BaseSignResult.Refused(BaseSignRefusal.INVALID_AMOUNT),
            BaseSigner.sign(
                baseEthRequest(
                    recipient = ADDR_A,
                    valueWei = BigInteger.ZERO,
                    expectedFrom = ADDR_A,
                    gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                    isCancel = false
                ),
                privA
            )
        )

        assertEquals(
            BaseSignResult.Refused(BaseSignRefusal.INVALID_RECIPIENT),
            BaseSigner.sign(
                baseEthRequest(
                    recipient = RECIPIENT_V,
                    valueWei = BigInteger.ZERO,
                    expectedFrom = ADDR_A,
                    gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                    isCancel = true
                ),
                privA
            )
        )
        assertEquals(
            BaseSignResult.Refused(BaseSignRefusal.INVALID_RECIPIENT),
            BaseSigner.sign(
                baseEthRequest(
                    recipient = ADDR_B,
                    valueWei = BigInteger.ZERO,
                    expectedFrom = ADDR_A,
                    gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                    isCancel = true
                ),
                privA
            )
        )

        assertEquals(
            BaseSignResult.Refused(BaseSignRefusal.INVALID_AMOUNT),
            BaseSigner.sign(
                baseEthRequest(
                    recipient = ADDR_A,
                    valueWei = BigInteger.ONE,
                    expectedFrom = ADDR_A,
                    gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                    isCancel = true
                ),
                privA
            )
        )
        assertEquals(
            BaseSignResult.Refused(BaseSignRefusal.INVALID_AMOUNT),
            BaseSigner.sign(
                baseEthRequest(
                    recipient = ADDR_A,
                    valueWei = BigInteger.valueOf(-1L),
                    expectedFrom = ADDR_A,
                    gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                    isCancel = true
                ),
                privA
            )
        )

        for (badGas in listOf(20_999L, 21_001L, 100_000L)) {
            assertEquals(
                "Expected INVALID_GAS_LIMIT for cancel gasLimit=$badGas",
                BaseSignResult.Refused(BaseSignRefusal.INVALID_GAS_LIMIT),
                BaseSigner.sign(
                    baseEthRequest(
                        recipient = ADDR_A,
                        valueWei = BigInteger.ZERO,
                        expectedFrom = ADDR_A,
                        gasLimit = BigInteger.valueOf(badGas),
                        isCancel = true
                    ),
                    privA
                )
            )
        }

        assertEquals(
            BaseSignResult.Refused(BaseSignRefusal.FEES_TOO_HIGH),
            BaseSigner.sign(
                baseEthRequest(
                    recipient = ADDR_A,
                    valueWei = BigInteger.ZERO,
                    expectedFrom = ADDR_A,
                    gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                    maxPriorityFeePerGas = BigInteger.ONE,
                    maxFeePerGas = BigInteger.valueOf(10_000_000_000L),
                    l1FeeCeilingWei = BaseConstants.MAX_TOTAL_FEE_WEI,
                    isCancel = true
                ),
                privA
            )
        )

        val cancelNonce = BigInteger.valueOf(7L)
        val cancelPriority = BigInteger.valueOf(2_000_000L)
        val cancelMaxFee = BigInteger.valueOf(15_000_000L)
        val l1Ceiling = BigInteger.valueOf(500_000_000_000L)
        val expectedUnsigned = BaseSigner.encodeUnsignedEip1559(
            chainId = BaseConstants.CHAIN_ID_BIG,
            nonce = cancelNonce,
            maxPriorityFeePerGas = cancelPriority,
            maxFeePerGas = cancelMaxFee,
            gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
            to20 = Eip55.parse(ADDR_A)!!,
            valueWei = BigInteger.ZERO,
            data = ByteArray(0)
        )

        val variants = listOf(
            ADDR_A,
            ADDR_A.lowercase(Locale.ROOT),
            "0x" + ADDR_A.removePrefix("0x").uppercase(Locale.ROOT)
        )
        var firstTxHash: String? = null
        for (recipientVariant in variants) {
            val res = BaseSigner.sign(
                baseEthRequest(
                    recipient = recipientVariant,
                    valueWei = BigInteger.ZERO,
                    expectedFrom = ADDR_A,
                    nonce = cancelNonce,
                    maxPriorityFeePerGas = cancelPriority,
                    maxFeePerGas = cancelMaxFee,
                    gasLimit = BaseConstants.ETH_SEND_MIN_GAS_LIMIT,
                    l1FeeCeilingWei = l1Ceiling,
                    isCancel = true
                ),
                privA
            )
            assertTrue("Expected Signed cancel for variant $recipientVariant, got $res", res is BaseSignResult.Signed)
            val signed = res as BaseSignResult.Signed
            assertEquals(ADDR_A, signed.from)
            assertEquals(cancelNonce, signed.nonce)
            assertEquals(
                BaseConstants.ETH_SEND_MIN_GAS_LIMIT.multiply(cancelMaxFee).add(l1Ceiling),
                signed.totalFeeCeilingWei
            )
            assertArrayEquals(expectedUnsigned, signed.unsignedTx)
            assertEquals(Keccak.keccak256(expectedUnsigned).toHex0x(), signed.signingHash)
            assertEquals(Keccak.keccak256(signed.rawTx).toHex0x(), signed.txHash)
            assertEquals(
                ADDR_A,
                BaseSigner.recoverAddressFromDigest(
                    signed.signingHash.hexToBytes(),
                    signed.r,
                    signed.s,
                    signed.yParity
                )
            )
            if (firstTxHash == null) {
                firstTxHash = signed.txHash
            } else {
                assertEquals(firstTxHash, signed.txHash)
            }
        }
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException", threw)
    }
}
