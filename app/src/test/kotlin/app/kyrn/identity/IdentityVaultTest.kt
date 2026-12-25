package app.kyrn.identity

import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.Base64
import java.util.Random

class IdentityVaultTest {
    private lateinit var tempDir: File
    private lateinit var kekProvider: InMemoryTestKekProvider

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("kyrn-id-test-").toFile()
        KeyStoreVault.clearSharedStatesForTests()
        InMemoryTestKekProvider.clearAllForTests()
        kekProvider = InMemoryTestKekProvider(tempDir.canonicalPath, testOnly = true)
    }

    @After
    fun tearDown() {
        KeyStoreVault.clearSharedStatesForTests()
        InMemoryTestKekProvider.clearAllForTests()
        tempDir.deleteRecursively()
    }

    private fun realTinkVault(name: String = IdentityVault.VAULT_NAME): TinkFileSecretVault =
        TinkFileSecretVault(
            name = KeyStoreVault.backingVaultName(name),
            vaultDir = tempDir,
            kekAlias = KeyStoreVault.backingKekAlias(name),
            kekProvider = kekProvider,
            maxSecretBytes = KeyStoreVault.MAX_VAULT_BYTES,
            maxVaultFileBytes = KeyStoreVault.MAX_VAULT_BYTES + 4096
        )

    private fun openKeyStore(name: String = IdentityVault.VAULT_NAME): KeyStoreVault =
        KeyStoreVault(name, realTinkVault(name))

    private fun openIdentityVault(name: String = IdentityVault.VAULT_NAME): IdentityVault =
        IdentityVault(openKeyStore(name))

    private fun hexId(prefix: Int, index: Int): String =
        "%08x%08x".format(prefix, index) + "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718"

    @Test
    fun `verified accounts add remove normalize case reject invalid hex and cap at 2048`() {
        val iv = openIdentityVault()
        val pubUpper = "ABCDEF0123456789".repeat(4)
        val pubLower = pubUpper.lowercase()
        val pubMixed = "AbCdEf0123456789".repeat(4)

        assertFalse(iv.isAccountVerified(pubLower))
        assertTrue(iv.verifiedAccounts().isEmpty())

        assertTrue(iv.setAccountVerified(pubUpper, true))
        assertTrue(iv.isAccountVerified(pubLower))
        assertTrue(iv.isAccountVerified(pubUpper))
        assertTrue(iv.isAccountVerified(pubMixed))
        assertEquals(setOf(pubLower), iv.verifiedAccounts())

        assertThrows(UnsupportedOperationException::class.java) {
            (iv.verifiedAccounts() as MutableSet<String>).add(hexId(1, 1))
        }

        assertTrue(iv.setAccountVerified(pubMixed, true))
        val reloaded = openIdentityVault()
        assertEquals(setOf(pubLower), reloaded.verifiedAccounts())

        val badHexes = listOf(
            "",
            "a".repeat(63),
            "a".repeat(65),
            "g".repeat(64),
            "0x" + "a".repeat(62),
            " " + "a".repeat(63),
            "a".repeat(63) + "\n",
            "-1" + "a".repeat(62),
            "\u0660".repeat(64)
        )
        for (bad in badHexes) {
            assertFalse(reloaded.setAccountVerified(bad, true))
            assertFalse(reloaded.setAccountVerified(bad, false))
            assertFalse(reloaded.isAccountVerified(bad))
        }

        assertTrue(reloaded.setAccountVerified(pubUpper, false))
        assertFalse(reloaded.isAccountVerified(pubLower))
        assertTrue(reloaded.setAccountVerified(pubLower, false))
        assertTrue(openIdentityVault().verifiedAccounts().isEmpty())

        val memKv = KeyStoreVault("acct_cap", InMemorySecretVault())
        val capIv = IdentityVault(memKv)
        for (i in 0 until IdentityVault.MAX_VERIFIED_ACCOUNTS) {
            assertTrue("Account $i must succeed", capIv.setAccountVerified(hexId(1, i), true))
        }
        assertEquals(IdentityVault.MAX_VERIFIED_ACCOUNTS, capIv.verifiedAccounts().size)
        assertFalse(capIv.setAccountVerified(hexId(1, IdentityVault.MAX_VERIFIED_ACCOUNTS), true))
        assertTrue(capIv.setAccountVerified(hexId(1, 0), true))
        assertTrue(capIv.setAccountVerified(hexId(1, 0), false))
        assertTrue(capIv.setAccountVerified(hexId(1, IdentityVault.MAX_VERIFIED_ACCOUNTS), true))
        assertEquals(IdentityVault.MAX_VERIFIED_ACCOUNTS, capIv.verifiedAccounts().size)
    }

    @Test
    fun `verified peer bindings record lookup reverse lookup remove validate and evict oldest at 1024`() {
        val iv = openIdentityVault()
        val peer1 = hexId(0x10, 1).uppercase()
        val peer2 = hexId(0x10, 2)
        val acctA = hexId(0x20, 1).uppercase()
        val acctB = hexId(0x20, 2)

        assertFalse(iv.recordVerifiedBinding("short", acctA, 100L))
        assertFalse(iv.recordVerifiedBinding(peer1, "not-hex", 100L))
        assertFalse(iv.recordVerifiedBinding(peer1, acctA, -1L))
        assertFalse(iv.recordVerifiedBinding(peer1, acctA, Long.MIN_VALUE))
        assertNull(iv.accountForPeer("short"))
        assertTrue(iv.peersForAccount("short").isEmpty())
        assertFalse(iv.removeBinding("short"))

        assertTrue(iv.recordVerifiedBinding(peer1, acctA, 0L))
        assertTrue(iv.recordVerifiedBinding(peer2, acctA, Long.MAX_VALUE))

        val reloaded = openIdentityVault()
        assertEquals(acctA.lowercase(), reloaded.accountForPeer(peer1.lowercase()))
        assertEquals(acctA.lowercase(), reloaded.accountForPeer(peer2.uppercase()))
        assertEquals(setOf(peer1.lowercase(), peer2.lowercase()), reloaded.peersForAccount(acctA.lowercase()))
        assertTrue(reloaded.peersForAccount(acctB).isEmpty())
        assertEquals(
            mapOf(
                peer1.lowercase() to VerifiedPeerBinding(acctA.lowercase(), 0L),
                peer2.lowercase() to VerifiedPeerBinding(acctA.lowercase(), Long.MAX_VALUE)
            ),
            reloaded.allBindings()
        )
        assertThrows(UnsupportedOperationException::class.java) {
            (reloaded.allBindings() as MutableMap<String, VerifiedPeerBinding>).clear()
        }

        assertTrue(reloaded.removeBinding(peer1))
        assertNull(reloaded.accountForPeer(peer1))
        assertEquals(setOf(peer2.lowercase()), reloaded.peersForAccount(acctA))
        assertTrue(reloaded.removeBinding(peer1))

        val memIv = IdentityVault(KeyStoreVault("bind_cap", InMemorySecretVault()))
        for (i in 0 until IdentityVault.MAX_PEER_BINDINGS) {
            val ts = when (i) {
                200, 500 -> 10L
                else -> 1000L + i
            }
            assertTrue(memIv.recordVerifiedBinding(hexId(0x30, i), acctB, ts))
        }
        assertEquals(IdentityVault.MAX_PEER_BINDINGS, memIv.allBindings().size)

        assertTrue(memIv.recordVerifiedBinding(hexId(0x30, 1), acctA, 99_999L))
        assertEquals(IdentityVault.MAX_PEER_BINDINGS, memIv.allBindings().size)
        assertNotNull(memIv.accountForPeer(hexId(0x30, 200)))
        assertNotNull(memIv.accountForPeer(hexId(0x30, 500)))

        val extra1 = hexId(0x31, 1)
        val extra2 = hexId(0x31, 2)
        assertTrue(memIv.recordVerifiedBinding(extra1, acctA, 50_000L))
        assertEquals(IdentityVault.MAX_PEER_BINDINGS, memIv.allBindings().size)
        assertNull("Oldest lexicographically smallest peer (200) must be evicted", memIv.accountForPeer(hexId(0x30, 200)))
        assertNotNull("Tied peer (500) must survive first eviction", memIv.accountForPeer(hexId(0x30, 500)))
        assertEquals(acctA.lowercase(), memIv.accountForPeer(extra1))

        assertTrue(memIv.recordVerifiedBinding(extra2, acctA, 50_001L))
        assertNull("Second oldest peer (500) must be evicted next", memIv.accountForPeer(hexId(0x30, 500)))
        assertEquals(acctA.lowercase(), memIv.accountForPeer(extra2))
    }

    @Test
    fun `simultaneous full capacity of 2048 accounts 1024 bindings and device seed fits and reloads through Tink`() {
        val mem = InMemorySecretVault()
        val memKv = KeyStoreVault(IdentityVault.VAULT_NAME, mem)
        val memIv = IdentityVault(memKv)
        val acctHex = hexId(0x55, 0)
        for (i in 0 until IdentityVault.MAX_VERIFIED_ACCOUNTS) {
            assertTrue(memIv.setAccountVerified(hexId(0x50, i), true))
        }
        for (i in 0 until IdentityVault.MAX_PEER_BINDINGS) {
            assertTrue(memIv.recordVerifiedBinding(hexId(0x60, i), acctHex, Long.MAX_VALUE))
        }
        val seed = requireNotNull(memIv.getOrCreateDeviceSeed())
        val snapshot = memKv.snapshot()

        val realKv = openKeyStore()
        assertTrue(realKv.putAll(snapshot))

        val reloadedIv = openIdentityVault()
        assertFalse(reloadedIv.isUnreadable)
        assertEquals(IdentityVault.MAX_VERIFIED_ACCOUNTS, reloadedIv.verifiedAccounts().size)
        assertEquals(IdentityVault.MAX_PEER_BINDINGS, reloadedIv.allBindings().size)
        assertTrue(reloadedIv.hasDeviceSeed())
        val reloadedSeed = requireNotNull(reloadedIv.getOrCreateDeviceSeed())
        assertArrayEquals(seed, reloadedSeed)
        seed.fill(0)
        reloadedSeed.fill(0)
    }

    @Test
    fun `device seed lazy creation persistence caller zeroing and wipe regeneration`() {
        val iv = openIdentityVault()
        assertFalse(iv.hasDeviceSeed())

        val seed1 = requireNotNull(iv.getOrCreateDeviceSeed())
        assertEquals(32, seed1.size)
        assertTrue(seed1.any { it != 0.toByte() })
        assertTrue(iv.hasDeviceSeed())

        val storedHex = openKeyStore().get(IdentityVault.KEY_DEVICE_SEED)
        assertNotNull(storedHex)
        assertTrue(storedHex!!.matches(Regex("^[0-9a-f]{64}$")))

        val seed1Copy = seed1.copyOf()
        seed1.fill(0)

        val reloaded = openIdentityVault()
        assertTrue(reloaded.hasDeviceSeed())
        val seed2 = requireNotNull(reloaded.getOrCreateDeviceSeed())
        assertArrayEquals(seed1Copy, seed2)
        seed2.fill(0)

        assertTrue(reloaded.wipe())
        assertFalse(reloaded.hasDeviceSeed())
        assertFalse(realTinkVault().vaultFile.exists())

        val seed3 = requireNotNull(reloaded.getOrCreateDeviceSeed())
        assertEquals(32, seed3.size)
        assertFalse(seed1Copy.contentEquals(seed3))
        seed1Copy.fill(0)
        seed3.fill(0)
    }

    @Test
    fun `fail-closed behavior when backing KeyStoreVault is unreadable`() {
        val tink = realTinkVault()
        val iv = IdentityVault(KeyStoreVault(IdentityVault.VAULT_NAME, tink))
        val pub = hexId(0x70, 1)
        val peer = hexId(0x71, 1)
        assertTrue(iv.setAccountVerified(pub, true))
        assertTrue(iv.recordVerifiedBinding(peer, pub, 1234L))
        val seed = requireNotNull(iv.getOrCreateDeviceSeed())
        seed.fill(0)

        val corrupted = tink.vaultFile.readBytes()
        corrupted[corrupted.lastIndex] = (corrupted[corrupted.lastIndex].toInt() xor 0xFF).toByte()
        tink.vaultFile.writeBytes(corrupted)

        val broken = openIdentityVault()
        assertTrue(broken.isUnreadable)
        assertFalse(broken.isAccountVerified(pub))
        assertTrue(broken.verifiedAccounts().isEmpty())
        assertFalse(broken.setAccountVerified(hexId(0x70, 2), true))
        assertNull(broken.accountForPeer(peer))
        assertTrue(broken.peersForAccount(pub).isEmpty())
        assertTrue(broken.allBindings().isEmpty())
        assertFalse(broken.recordVerifiedBinding(hexId(0x71, 2), pub, 5678L))
        assertFalse(broken.removeBinding(peer))
        assertFalse(broken.hasDeviceSeed())
        assertNull(broken.getOrCreateDeviceSeed())

        assertArrayEquals(corrupted, tink.vaultFile.readBytes())

        assertTrue(broken.wipe())
        assertFalse(broken.isUnreadable)
        assertTrue(broken.setAccountVerified(pub, true))
        assertTrue(broken.isAccountVerified(pub))
    }

    @Test
    fun `fixed-seed malformed-input fuzz suite rejects corrupted domain JSON and device_seed cleanly`() {
        val validB64 = Base64.getEncoder().encodeToString(ByteArray(32) { it.toByte() })
        val b64Alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
        val nonCanonicalChar = b64Alphabet[b64Alphabet.indexOf(validB64[42]) or 0x01]
        val nonCanonicalB64 = validB64.substring(0, 42) + nonCanonicalChar + "="
        val shortB64 = Base64.getEncoder().encodeToString(ByteArray(31) { 1 })

        val badVerifiedNpubs = listOf(
            "",
            "{}",
            "null",
            "123",
            "[123]",
            "[null]",
            "[\"$validB64\",\"$validB64\"]",
            "[\"$nonCanonicalB64\"]",
            "[\"$shortB64\"]",
            "[\"${hexId(1, 1)}\"]",
            "[\"$validB64\"] trailing",
            "[\"$validB64\",]",
            "[".repeat(2000),
            buildString {
                append('[')
                for (i in 0..IdentityVault.MAX_VERIFIED_ACCOUNTS) {
                    if (i > 0) append(',')
                    val b = ByteArray(32).also {
                        it[0] = (i ushr 8).toByte()
                        it[1] = i.toByte()
                    }
                    append('"').append(Base64.getEncoder().encodeToString(b)).append('"')
                }
                append(']')
            }
        )

        for ((idx, bad) in badVerifiedNpubs.withIndex()) {
            val kv = KeyStoreVault("fuzz_npub_$idx", InMemorySecretVault())
            assertTrue(kv.put(IdentityVault.KEY_VERIFIED_NPUBS, bad))
            val iv = IdentityVault(kv)
            assertTrue("Corrupt verified_npubs #$idx must report isUnreadable=true", iv.isUnreadable)
            assertTrue("Corrupt verified_npubs #$idx must return empty", iv.verifiedAccounts().isEmpty())
            assertFalse(iv.isAccountVerified(hexId(1, 1)))
            assertFalse("Write must fail closed on corrupt verified_npubs #$idx", iv.setAccountVerified(hexId(1, 1), true))
            assertEquals("Corrupt value must not be overwritten", bad, kv.get(IdentityVault.KEY_VERIFIED_NPUBS))
        }

        val badPeerBindings = listOf(
            "",
            "[]",
            "null",
            "{\"$validB64\":\"$validB64\"}",
            "{\"$validB64\":[]}",
            "{\"$validB64\":[\"$validB64\"]}",
            "{\"$validB64\":[\"$validB64\",100,200]}",
            "{\"$validB64\":[\"$validB64\",-1]}",
            "{\"$validB64\":[\"$validB64\",-0]}",
            "{\"$validB64\":[\"$validB64\",1.5]}",
            "{\"$validB64\":[\"$validB64\",1e5]}",
            "{\"$validB64\":[\"$validB64\",\"100\"]}",
            "{\"$validB64\":[\"$validB64\",9223372036854775808]}",
            "{\"$validB64\":[\"$validB64\",01]}",
            "{\"$validB64\":[\"$validB64\",1],\"$validB64\":[\"$validB64\",2]}",
            "{\"$nonCanonicalB64\":[\"$validB64\",1]}",
            "{\"$validB64\":[\"$nonCanonicalB64\",1]}",
            "{\"$validB64\":[\"$shortB64\",1]}",
            "{\"$validB64\":[\"$validB64\",1]} trailing",
            "{".repeat(2000),
            buildString {
                append('{')
                for (i in 0..IdentityVault.MAX_PEER_BINDINGS) {
                    if (i > 0) append(',')
                    val b = ByteArray(32).also {
                        it[0] = (i ushr 8).toByte()
                        it[1] = i.toByte()
                    }
                    val peerB64 = Base64.getEncoder().encodeToString(b)
                    append('"').append(peerB64).append("\":[\"").append(validB64).append("\",1]")
                }
                append('}')
            }
        )

        for ((idx, bad) in badPeerBindings.withIndex()) {
            val kv = KeyStoreVault("fuzz_bind_$idx", InMemorySecretVault())
            assertTrue(kv.put(IdentityVault.KEY_VERIFIED_PEER_BINDINGS, bad))
            val iv = IdentityVault(kv)
            assertTrue("Corrupt peer_bindings #$idx must report isUnreadable=true", iv.isUnreadable)
            assertTrue("Corrupt peer_bindings #$idx must return empty", iv.allBindings().isEmpty())
            assertNull(iv.accountForPeer(hexId(1, 1)))
            assertTrue(iv.peersForAccount(hexId(1, 1)).isEmpty())
            assertFalse("Write must fail closed on corrupt peer_bindings #$idx", iv.recordVerifiedBinding(hexId(1, 1), hexId(1, 2), 100L))
            assertFalse(iv.removeBinding(hexId(1, 1)))
            assertEquals("Corrupt value must not be overwritten", bad, kv.get(IdentityVault.KEY_VERIFIED_PEER_BINDINGS))
        }

        val badSeeds = listOf(
            "",
            "a".repeat(63),
            "a".repeat(65),
            "A".repeat(64),
            "g".repeat(64),
            "0x" + "0".repeat(62),
            "{\"seed\":\"${"0".repeat(64)}\"}"
        )
        for ((idx, bad) in badSeeds.withIndex()) {
            val kv = KeyStoreVault("fuzz_seed_$idx", InMemorySecretVault())
            assertTrue(kv.put(IdentityVault.KEY_DEVICE_SEED, bad))
            val iv = IdentityVault(kv)
            assertTrue("Corrupt device_seed #$idx must report isUnreadable=true", iv.isUnreadable)
            assertFalse("Corrupt device_seed #$idx must report hasDeviceSeed=false", iv.hasDeviceSeed())
            assertNull("Corrupt device_seed #$idx must fail closed on getOrCreateDeviceSeed", iv.getOrCreateDeviceSeed())
            assertEquals("Corrupt device_seed must not be overwritten", bad, kv.get(IdentityVault.KEY_DEVICE_SEED))
        }

        val rng = Random(0x4B59524E_B102L)
        val validNpubsJson = "[\"$validB64\"]"
        val validBindingsJson = "{\"$validB64\":[\"$validB64\",1700000000000]}"
        val alphabet = "0123456789abcdefABCDEF{}[]\":,-+./\\ \t\nxyzXYZ=_"

        repeat(200) { i ->
            val kv = KeyStoreVault("fuzz_rand_$i", InMemorySecretVault())
            val randNpubs = if (i % 2 == 0) {
                mutateString(rng, validNpubsJson, alphabet)
            } else {
                randomString(rng, rng.nextInt(128), alphabet)
            }
            val randBindings = if (i % 2 == 0) {
                mutateString(rng, validBindingsJson, alphabet)
            } else {
                randomString(rng, rng.nextInt(128), alphabet)
            }
            val randSeed = randomString(rng, rng.nextInt(96), alphabet)

            assertTrue(kv.put(IdentityVault.KEY_VERIFIED_NPUBS, randNpubs))
            assertTrue(kv.put(IdentityVault.KEY_VERIFIED_PEER_BINDINGS, randBindings))
            assertTrue(kv.put(IdentityVault.KEY_DEVICE_SEED, randSeed))

            val iv = IdentityVault(kv)
            val accounts = iv.verifiedAccounts()
            for (a in accounts) {
                assertTrue(a.matches(Regex("^[0-9a-f]{64}$")))
            }
            val bindings = iv.allBindings()
            for ((p, b) in bindings) {
                assertTrue(p.matches(Regex("^[0-9a-f]{64}$")))
                assertTrue(b.accountPubkeyHex.matches(Regex("^[0-9a-f]{64}$")))
                assertTrue(b.verifiedAtMs >= 0L)
            }
            val seedBytes = iv.getOrCreateDeviceSeed()
            if (seedBytes != null) {
                assertEquals(32, seedBytes.size)
                assertTrue(randSeed.matches(Regex("^[0-9a-f]{64}$")))
                seedBytes.fill(0)
            } else {
                assertFalse(iv.hasDeviceSeed())
                assertEquals(randSeed, kv.get(IdentityVault.KEY_DEVICE_SEED))
            }
        }
    }

    private fun randomString(rng: Random, len: Int, alphabet: String): String {
        val sb = StringBuilder(len)
        repeat(len) { sb.append(alphabet[rng.nextInt(alphabet.length)]) }
        return sb.toString()
    }

    private fun mutateString(rng: Random, src: String, alphabet: String): String {
        if (src.isEmpty()) return randomString(rng, 4, alphabet)
        return when (rng.nextInt(3)) {
            0 -> src.substring(0, rng.nextInt(src.length))
            1 -> {
                val chars = src.toCharArray()
                repeat(1 + rng.nextInt(4)) {
                    chars[rng.nextInt(chars.size)] = alphabet[rng.nextInt(alphabet.length)]
                }
                String(chars)
            }
            else -> src + randomString(rng, 1 + rng.nextInt(8), alphabet)
        }
    }

    private class InMemorySecretVault(
        override val name: String = "kv_mem",
        var failWrite: Boolean = false,
        var failDelete: Boolean = false
    ) : SecretVault {
        private var rawBytes: ByteArray? = null

        override fun existsOnDisk(): Boolean = rawBytes != null

        override fun read(validator: (ByteArray) -> Boolean): VaultReadResult {
            val data = rawBytes ?: return VaultReadResult.Absent
            return if (validator(data)) {
                VaultReadResult.Present(data.copyOf())
            } else {
                VaultReadResult.Unreadable
            }
        }

        override fun write(
            secret: ByteArray,
            overwriteUnreadable: Boolean,
            destroySupersededKekOnCommit: Boolean
        ): Boolean {
            if (failWrite) return false
            rawBytes = secret.copyOf()
            return true
        }

        override fun snapshotRaw(): RawVaultSnapshot? = rawBytes?.let { RawVaultSnapshot.Bytes(it.copyOf()) }

        override fun restoreRaw(snapshot: RawVaultSnapshot): Boolean {
            rawBytes = when (snapshot) {
                is RawVaultSnapshot.Bytes -> snapshot.data.copyOf()
                RawVaultSnapshot.OversizedCorrupt -> ByteArray(0)
            }
            return true
        }

        override fun commitDeferredCleanup() = Unit

        override fun delete(): Boolean {
            if (failDelete) return false
            rawBytes = null
            return true
        }

        override fun cleanupAsideFiles(): Boolean = true
    }

    @Test
    fun `two shared IdentityVault instances stay coherent across wipe and concurrent seed creation`() {
        val ivA = IdentityVault(KeyStoreVault.sharedForDir(tempDir, IdentityVault.VAULT_NAME, kekProvider))
        val ivB = IdentityVault(KeyStoreVault.sharedForDir(tempDir, IdentityVault.VAULT_NAME, kekProvider))
        val pub1 = hexId(0x90, 1)
        val pub2 = hexId(0x90, 2)
        val peer1 = hexId(0x91, 1)

        val barrier = java.util.concurrent.CyclicBarrier(2)
        val results = arrayOfNulls<ByteArray>(2)
        val t1 = Thread {
            barrier.await()
            results[0] = ivA.getOrCreateDeviceSeed()
        }
        val t2 = Thread {
            barrier.await()
            results[1] = ivB.getOrCreateDeviceSeed()
        }
        t1.start()
        t2.start()
        t1.join(5_000)
        t2.join(5_000)
        assertNotNull(results[0])
        assertNotNull(results[1])
        assertArrayEquals(results[0], results[1])
        val preWipeSeed = results[0]!!.copyOf()
        results[0]!!.fill(0)
        results[1]!!.fill(0)

        assertTrue(ivA.setAccountVerified(pub1, true))
        assertTrue(ivB.recordVerifiedBinding(peer1, pub1, 1234L))
        assertTrue(ivB.isAccountVerified(pub1))
        assertEquals(pub1, ivA.accountForPeer(peer1))

        assertTrue(ivB.wipe())
        assertFalse(ivA.isAccountVerified(pub1))
        assertNull(ivA.accountForPeer(peer1))
        assertFalse(ivA.hasDeviceSeed())

        assertTrue(ivA.setAccountVerified(pub2, true))
        val reloaded = openIdentityVault()
        assertEquals(setOf(pub2), reloaded.verifiedAccounts())
        assertTrue(reloaded.allBindings().isEmpty())
        assertFalse(reloaded.hasDeviceSeed())
        val freshSeed = requireNotNull(reloaded.getOrCreateDeviceSeed())
        assertFalse(preWipeSeed.contentEquals(freshSeed))
        preWipeSeed.fill(0)
        freshSeed.fill(0)
    }

    @Test
    fun `isUnreadable reports true when any inner domain is corrupt and write or wipe failures fail closed`() {
        val kv = KeyStoreVault("inner_corrupt", InMemorySecretVault())
        val iv = IdentityVault(kv)
        val seed = requireNotNull(iv.getOrCreateDeviceSeed())
        seed.fill(0)
        assertFalse(iv.isUnreadable)
        assertTrue(kv.put(IdentityVault.KEY_VERIFIED_NPUBS, "not-valid-json"))
        assertTrue(iv.isUnreadable)

        val mem = InMemorySecretVault(failWrite = true, failDelete = true)
        val failIv = IdentityVault(KeyStoreVault("fail_paths", mem))
        assertNull(failIv.getOrCreateDeviceSeed())
        assertFalse(failIv.hasDeviceSeed())
        assertFalse(failIv.wipe())
        assertTrue(failIv.isUnreadable)
    }
}
