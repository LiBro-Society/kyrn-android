package app.kyrn.nostr

import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.bouncycastle.crypto.params.MLKEMPrivateKeyParameters
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.fail
import org.junit.Test
import java.security.MessageDigest

class PqKeysTest {
    private val acvpFileSha256 = "1708c2d54d17a53577cd56694c002ef7a6687baaf05d567a077fee770a56d713"

    private val walletSeed = ByteArray(32) { it.toByte() }
    private val ownA = ByteArray(32) { (0x20 + it).toByte() }
    private val ownB = ByteArray(32) { (0x40 + it).toByte() }

    private val seed64A =
        "06cde7b7b6d2d56b6fd2e673b9952c238eaa4f6ef85948aa463f88951b9869ab" +
            "2c3ec3fb0e42a32bb036fe46b19aa0ba21702c6f5d06b933979699e0e3c65a8b"
    private val seed64B =
        "c90a34a8c00975347cd240b44ceb9a5e05ca6cb174943fc2f1cf4396916676a8" +
            "1f10387373388cf5f8c8d29f393984b0d67c394a9eb0d8b7f3f8871e268e4379"

    private val publicKeyASha256 = "84171f5c5f8c5839416569068af0ce7818b4072d40c116ba7b51f3138b9078cb"

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()

    private fun expectIllegalArgument(message: String, block: () -> Any?) {
        try {
            block()
        } catch (_: IllegalArgumentException) {
            return
        }
        fail("$message: expected IllegalArgumentException")
    }

    private fun mlkem768Tests(): List<JsonObject> {
        val bytes = javaClass.classLoader!!
            .getResourceAsStream("mlkem/ML-KEM-keyGen-FIPS203-internalProjection.json")!!.use { it.readBytes() }
        assertEquals("ACVP file sha256", acvpFileSha256, sha256Hex(bytes))
        val root = JsonParser.parseString(String(bytes, Charsets.UTF_8)).asJsonObject
        val group = root.getAsJsonArray("testGroups").map { it.asJsonObject }
            .single { it.get("parameterSet").asString == "ML-KEM-768" }
        return group.getAsJsonArray("tests").map { it.asJsonObject }
    }

    @Test
    fun acvpKeyGenMatchesFips203() {
        val tests = mlkem768Tests()
        assertEquals(25, tests.size)
        for (t in tests) {
            val id = t.get("tcId").asInt
            val seed64 = (t.get("d").asString + t.get("z").asString).hexToByteArray()
            val priv = PqKeys.privateKeyFromSeed64(seed64)
            assertEquals("tc $id ek", t.get("ek").asString.lowercase(), priv.publicKey.toHexString())
            val dk = priv.getParametersWithFormat(MLKEMPrivateKeyParameters.EXPANDED_KEY).encoded
            assertEquals("tc $id dk", t.get("dk").asString.lowercase(), dk.toHexString())
            assertNotNull("tc $id ek parses", PqKeys.parsePublicKey(t.get("ek").asString.hexToByteArray()))
        }
    }

    @Test
    fun hkdfMatchesIndependentVector() {
        assertEquals(seed64A, PqKeys.deriveSeed64(walletSeed, ownA).toHexString())
        assertEquals(seed64B, PqKeys.deriveSeed64(walletSeed, ownB).toHexString())
    }

    @Test
    fun pinnedPublicKeyVector() {
        val pk = PqKeys.publicKeyFor(walletSeed, ownA)
        assertEquals(PqKeys.PUBLIC_KEY_BYTES, pk.size)
        assertEquals(publicKeyASha256, sha256Hex(pk))
        assertArrayEquals(pk, PqKeys.privateKeyFromSeed64(seed64A.hexToByteArray()).publicKey)
    }

    @Test
    fun sameInputSameKey() {
        assertArrayEquals(PqKeys.publicKeyFor(walletSeed, ownA), PqKeys.publicKeyFor(walletSeed.copyOf(), ownA.copyOf()))
    }

    @Test
    fun twoAccountsGetUnrelatedKeys() {
        val a = PqKeys.publicKeyFor(walletSeed, ownA)
        val b = PqKeys.publicKeyFor(walletSeed, ownB)
        assertFalse(a.contentEquals(b))
        val otherSeed = walletSeed.copyOf().also { it[0] = 1 }
        assertFalse(a.contentEquals(PqKeys.publicKeyFor(otherSeed, ownA)))
    }

    @Test
    fun inputsAreNotChanged() {
        val seed = walletSeed.copyOf()
        val own = ownA.copyOf()
        PqKeys.publicKeyFor(seed, own)
        assertArrayEquals(walletSeed, seed)
        assertArrayEquals(ownA, own)
    }

    @Test
    fun privateKeyMatchesPublicKey() {
        val pk = PqKeys.publicKeyFor(walletSeed, ownA)
        var captured: MLKEMPrivateKeyParameters? = null
        val fromPrivate = PqKeys.withPrivateKey(walletSeed, ownA) {
            captured = it
            assertFalse(it.isDestroyed)
            it.publicKey
        }
        assertArrayEquals(pk, fromPrivate)
        assertNotNull(captured)
        assertEquals(true, captured!!.isDestroyed)
    }

    @Test
    fun wrongLengthsRejected() {
        for (n in listOf(0, 1, 31, 33, 64)) {
            expectIllegalArgument("wallet seed $n") { PqKeys.deriveSeed64(ByteArray(n), ownA) }
        }
        for (n in listOf(0, 31, 33, 64)) {
            expectIllegalArgument("x-only $n") { PqKeys.deriveSeed64(walletSeed, ByteArray(n)) }
        }
        for (n in listOf(0, 32, 63, 65, 2400)) {
            expectIllegalArgument("seed64 $n") { PqKeys.privateKeyFromSeed64(ByteArray(n)) }
        }
    }

    @Test
    fun publicKeyParseRejectsBadKeys() {
        val pk = PqKeys.publicKeyFor(walletSeed, ownA)
        assertNotNull(PqKeys.parsePublicKey(pk))
        assertNull(PqKeys.parsePublicKey(null))
        for (n in listOf(0, 1, 1183, 1185, 1568, 800, 2400)) {
            assertNull("size $n", PqKeys.parsePublicKey(ByteArray(n)))
        }
        val bad = pk.copyOf()
        bad[0] = 0xFF.toByte()
        bad[1] = (bad[1].toInt() or 0x0F).toByte()
        assertNull(PqKeys.parsePublicKey(bad))
        val atQ = pk.copyOf()
        atQ[0] = (3329 and 0xFF).toByte()
        atQ[1] = ((atQ[1].toInt() and 0xF0) or (3329 shr 8)).toByte()
        assertNull(PqKeys.parsePublicKey(atQ))
        val rho = pk.copyOf()
        rho[rho.size - 1] = (rho[rho.size - 1].toInt() xor 0xFF).toByte()
        assertNotNull(PqKeys.parsePublicKey(rho))
    }
}
