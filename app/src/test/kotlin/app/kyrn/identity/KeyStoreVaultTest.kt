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
import java.util.Random

class KeyStoreVaultTest {
    private lateinit var tempDir: File
    private lateinit var kekProvider: InMemoryTestKekProvider

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("kyrn-kv-test-").toFile()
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

    private fun realTinkVault(name: String): TinkFileSecretVault = TinkFileSecretVault(
        name = KeyStoreVault.backingVaultName(name),
        vaultDir = tempDir,
        kekAlias = KeyStoreVault.backingKekAlias(name),
        kekProvider = kekProvider,
        maxSecretBytes = KeyStoreVault.MAX_VAULT_BYTES,
        maxVaultFileBytes = KeyStoreVault.MAX_VAULT_BYTES + 4096
    )

    private fun openVault(name: String = "test_vault"): KeyStoreVault =
        KeyStoreVault(name, realTinkVault(name))

    private class InMemorySecretVault(
        override val name: String = "kv_mem",
        var rawBytes: ByteArray? = null,
        var forceUnreadable: Boolean = false,
        var failWrite: Boolean = false,
        var failDelete: Boolean = false
    ) : SecretVault {
        var writeCount: Int = 0
        var readCount: Int = 0

        override fun existsOnDisk(): Boolean = rawBytes != null

        override fun read(validator: (ByteArray) -> Boolean): VaultReadResult {
            readCount++
            if (forceUnreadable) return VaultReadResult.Unreadable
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
            writeCount++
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
            forceUnreadable = false
            return true
        }

        override fun cleanupAsideFiles(): Boolean = true
    }

    @Test
    fun `round-trip put putAll get remove keys snapshot and wipe persist across reload`() {
        val tink = realTinkVault("roundtrip")
        val kv = KeyStoreVault("roundtrip", tink)

        assertFalse(kv.isUnreadable)
        assertNull(kv.get("missing"))
        assertTrue(kv.keys().isEmpty())
        assertTrue(kv.snapshot().isEmpty())

        assertTrue(kv.put("alpha", "secret-alpha-value-9911"))
        assertTrue(kv.put("empty_val", ""))
        assertTrue(kv.put("unicode.key:1-2_3", "hello \uD83D\uDD10 \u4E16\u754C \"quoted\" \\slash"))
        assertTrue(kv.putAll(mapOf("beta" to "val-b", "gamma" to "val-g")))

        assertTrue(tink.vaultFile.exists())
        val onDiskText = String(tink.vaultFile.readBytes(), Charsets.ISO_8859_1)
        assertFalse(onDiskText.contains("secret-alpha-value-9911"))

        val reloaded = openVault("roundtrip")
        assertFalse(reloaded.isUnreadable)
        assertEquals("secret-alpha-value-9911", reloaded.get("alpha"))
        assertEquals("", reloaded.get("empty_val"))
        assertEquals("hello \uD83D\uDD10 \u4E16\u754C \"quoted\" \\slash", reloaded.get("unicode.key:1-2_3"))
        assertEquals("val-b", reloaded.get("beta"))
        assertEquals("val-g", reloaded.get("gamma"))
        assertEquals(setOf("alpha", "empty_val", "unicode.key:1-2_3", "beta", "gamma"), reloaded.keys())
        assertEquals(5, reloaded.snapshot().size)

        assertThrows(UnsupportedOperationException::class.java) {
            (reloaded.keys() as MutableSet<String>).add("mutated")
        }
        assertThrows(UnsupportedOperationException::class.java) {
            (reloaded.snapshot() as MutableMap<String, String>)["mutated"] = "x"
        }

        assertTrue(reloaded.remove("beta"))
        assertTrue(reloaded.remove("nonexistent"))
        assertNull(reloaded.get("beta"))
        for (k in reloaded.keys()) {
            assertTrue(reloaded.remove(k))
        }
        val reloadedEmpty = openVault("roundtrip")
        assertFalse(reloadedEmpty.isUnreadable)
        assertTrue(reloadedEmpty.snapshot().isEmpty())

        assertTrue(reloadedEmpty.put("after", "before-wipe"))
        val epochBefore = reloadedEmpty.currentWipeEpoch()
        assertTrue(reloadedEmpty.wipe())
        assertEquals(epochBefore + 1L, reloadedEmpty.currentWipeEpoch())
        assertFalse(tink.vaultFile.exists())
        assertFalse(reloadedEmpty.isUnreadable)
        assertNull(reloadedEmpty.get("after"))
        assertTrue(reloadedEmpty.put("fresh", "post-wipe"))
        assertEquals("post-wipe", openVault("roundtrip").get("fresh"))
    }

    @Test
    fun `domain separation prevents vault A file from decrypting in vault B and isolates account_vault`() {
        val tinkA = realTinkVault("domain_a")
        val tinkB = realTinkVault("domain_b")
        val kvA = KeyStoreVault("domain_a", tinkA)
        assertTrue(kvA.put("k", "from-a"))

        tinkA.vaultFile.copyTo(tinkB.vaultFile, overwrite = true)

        val kvB = KeyStoreVault("domain_b", tinkB)
        assertTrue(kvB.isUnreadable)
        assertNull(kvB.get("k"))
        assertFalse(kvB.put("k", "overwrite-attempt"))

        assertFalse(KeyStoreVault.backingVaultName("account_vault") == TinkFileSecretVault.ACCOUNT_VAULT_NAME)
        assertFalse(KeyStoreVault.backingVaultName("wallet_vault") == TinkFileSecretVault.WALLET_VAULT_NAME)
        assertFalse(KeyStoreVault.backingKekAlias("account_vault") == TinkFileSecretVault.ACCOUNT_KEK_ALIAS)
        assertFalse(KeyStoreVault.backingKekAlias("wallet_vault") == TinkFileSecretVault.WALLET_KEK_ALIAS)

        for (bad in listOf("", "../escape", "a/b", "a\\b", "a.b", "a:b", "a b", "x".repeat(65))) {
            assertThrows(IllegalArgumentException::class.java) {
                KeyStoreVault(bad, InMemorySecretVault())
            }
        }
    }

    @Test
    fun `fail-closed on unreadable backing vault refuses writes without touching disk and recovers on wipe`() {
        val tink = realTinkVault("tamper")
        val kv = KeyStoreVault("tamper", tink)
        assertTrue(kv.put("k1", "v1"))

        val tampered = tink.vaultFile.readBytes()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        tink.vaultFile.writeBytes(tampered)

        val unreadableKv = openVault("tamper")
        assertTrue(unreadableKv.isUnreadable)
        assertNull(unreadableKv.get("k1"))
        assertTrue(unreadableKv.keys().isEmpty())
        assertTrue(unreadableKv.snapshot().isEmpty())
        assertFalse(unreadableKv.put("k2", "v2"))
        assertFalse(unreadableKv.putAll(mapOf("k2" to "v2")))
        assertFalse(unreadableKv.remove("k1"))
        assertArrayEquals(tampered, tink.vaultFile.readBytes())

        val failingDeleteMem = InMemorySecretVault(forceUnreadable = true, failDelete = true)
        val stuckKv = KeyStoreVault("stuck", failingDeleteMem)
        assertTrue(stuckKv.isUnreadable)
        assertFalse(stuckKv.wipe())
        assertTrue(stuckKv.isUnreadable)
        assertFalse(stuckKv.put("k", "v"))
        assertEquals(0, failingDeleteMem.writeCount)

        assertTrue(unreadableKv.wipe())
        assertFalse(unreadableKv.isUnreadable)
        assertFalse(tink.vaultFile.exists())
        assertTrue(unreadableKv.put("recovered", "ok"))
        assertEquals("ok", openVault("tamper").get("recovered"))
    }

    @Test
    fun `backing write failure leaves in-memory cache unchanged`() {
        val mem = InMemorySecretVault()
        val kv = KeyStoreVault("write_fail", mem)
        assertTrue(kv.put("k1", "v1"))

        mem.failWrite = true
        assertFalse(kv.put("k1", "v2"))
        assertFalse(kv.put("k2", "v2"))
        assertFalse(kv.putAll(mapOf("k3" to "v3")))
        assertFalse(kv.remove("k1"))

        assertEquals("v1", kv.get("k1"))
        assertNull(kv.get("k2"))
        assertEquals(setOf("k1"), kv.keys())
    }

    @Test
    fun `input boundary enforcement rejects invalid keys oversized values excess entries and excess vault size`() {
        val kv = openVault("bounds")

        val badKeys = listOf(
            "",
            "has space",
            "tab\there",
            "line\nbreak",
            "null\u0000byte",
            "slash/key",
            "dollar\$key",
            "unicode\u00E9",
            "a".repeat(KeyStoreVault.MAX_KEY_CHARS + 1)
        )
        for (bad in badKeys) {
            assertFalse("Expected reject put for bad key", kv.put(bad, "ok"))
            assertFalse("Expected reject putAll for bad key", kv.putAll(mapOf("good" to "1", bad to "2")))
            assertNull("Expected null get for bad key", kv.get(bad))
            assertFalse("Expected false remove for bad key", kv.remove(bad))
        }
        assertTrue("Atomic putAll failure must leave vault empty", kv.snapshot().isEmpty())

        val exactMaxKey = ("Az09_.:-" + "k".repeat(KeyStoreVault.MAX_KEY_CHARS)).substring(0, KeyStoreVault.MAX_KEY_CHARS)
        assertTrue(kv.put(exactMaxKey, "ok"))
        assertEquals("ok", kv.get(exactMaxKey))
        assertTrue(kv.wipe())

        assertFalse(kv.put("too_big", "x".repeat(KeyStoreVault.MAX_VALUE_CHARS + 1)))
        assertFalse(kv.put("lone_high", "\uD800"))
        assertFalse(kv.put("lone_low", "\uDC00"))
        assertFalse(kv.put("bad_pair", "ok\uD800x"))
        assertTrue(kv.put("exact_max", "x".repeat(KeyStoreVault.MAX_VALUE_CHARS)))
        assertEquals(KeyStoreVault.MAX_VALUE_CHARS, kv.get("exact_max")?.length)

        assertFalse(kv.put("second_big", "y".repeat(150_000)))
        assertNull(kv.get("second_big"))
        assertEquals(KeyStoreVault.MAX_VALUE_CHARS, kv.get("exact_max")?.length)
        assertTrue(kv.wipe())

        val fullBatch = (0 until KeyStoreVault.MAX_ENTRIES).associate { "k$it" to "v$it" }
        assertTrue(kv.putAll(fullBatch))
        assertEquals(KeyStoreVault.MAX_ENTRIES, kv.keys().size)
        assertFalse(kv.put("k_overflow", "nope"))
        assertFalse(kv.putAll(mapOf("k0" to "updated", "k_overflow" to "nope")))
        assertEquals("v0", kv.get("k0"))
        assertTrue(kv.put("k0", "updated"))
        assertEquals("updated", kv.get("k0"))
        assertEquals(KeyStoreVault.MAX_ENTRIES, openVault("bounds").keys().size)
    }

    @Test
    fun `fixed-seed malformed-input fuzz suite rejects corrupt envelopes cleanly`() {
        val structuredBadPayloads: List<ByteArray> = listOf(
            ByteArray(0),
            "   ".toByteArray(),
            byteArrayOf(0xFF.toByte(), 0xFE.toByte(), 0x80.toByte()),
            "\uFEFF{\"v\":1,\"entries\":{}}".toByteArray(Charsets.UTF_8),
            "[]".toByteArray(),
            "\"hello\"".toByteArray(),
            "123".toByteArray(),
            "true".toByteArray(),
            "null".toByteArray(),
            "{}".toByteArray(),
            "{\"v\":1}".toByteArray(),
            "{\"entries\":{}}".toByteArray(),
            "{\"v\":2,\"entries\":{}}".toByteArray(),
            "{\"v\":0,\"entries\":{}}".toByteArray(),
            "{\"v\":-1,\"entries\":{}}".toByteArray(),
            "{\"v\":1.0,\"entries\":{}}".toByteArray(),
            "{\"v\":1e0,\"entries\":{}}".toByteArray(),
            "{\"v\":\"1\",\"entries\":{}}".toByteArray(),
            "{\"v\":true,\"entries\":{}}".toByteArray(),
            "{\"v\":1,\"v\":1,\"entries\":{}}".toByteArray(),
            "{\"v\":1,\"entries\":{},\"entries\":{}}".toByteArray(),
            "{\"v\":1,\"entries\":{},\"extra\":1}".toByteArray(),
            "{\"v\":1,\"entries\":[]}".toByteArray(),
            "{\"v\":1,\"entries\":\"str\"}".toByteArray(),
            "{\"v\":1,\"entries\":null}".toByteArray(),
            "{\"v\":1,\"entries\":{\"a\":\"1\",\"a\":\"2\"}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"a\":\"1\",\"\\u0061\":\"2\"}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"\":\"1\"}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"bad key\":\"1\"}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"bad\\nkey\":\"1\"}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"${"k".repeat(129)}\":\"1\"}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"a\":123}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"a\":true}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"a\":null}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"a\":[]}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"a\":{}}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"a\":\"\\uD800\"}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"a\":\"${"x".repeat(KeyStoreVault.MAX_VALUE_CHARS + 1)}\"}}".toByteArray(),
            "{\"v\":1,\"entries\":{}} trailing".toByteArray(),
            "{\"v\":1,\"entries\":{}}{}".toByteArray(),
            "/* comment */{\"v\":1,\"entries\":{}}".toByteArray(),
            "{\"v\":1,\"entries\":{\"a\":\"b\",}}".toByteArray(),
            "{v:1,entries:{}}".toByteArray(),
            "{'v':1,'entries':{}}".toByteArray(),
            "[".repeat(5000).toByteArray(),
            "{".repeat(5000).toByteArray(),
            ByteArray(KeyStoreVault.MAX_VAULT_BYTES + 1) { ' '.code.toByte() },
            buildString {
                append("{\"v\":1,\"entries\":{")
                for (i in 0..KeyStoreVault.MAX_ENTRIES) {
                    if (i > 0) append(',')
                    append("\"k$i\":\"v\"")
                }
                append("}}")
            }.toByteArray()
        )

        for ((idx, payload) in structuredBadPayloads.withIndex()) {
            assertNull("Structured bad payload #$idx must fail decodeEnvelope", KeyStoreVault.decodeEnvelope(payload))
            val mem = InMemorySecretVault(rawBytes = payload)
            val kv = KeyStoreVault("fuzz_s_$idx", mem)
            assertTrue("Structured bad payload #$idx must mark vault unreadable", kv.isUnreadable)
            assertTrue(kv.snapshot().isEmpty())
            assertFalse(kv.put("k", "v"))
            assertEquals(0, mem.writeCount)
        }

        val rng = Random(0x4B59524E_B101L)
        val validEnvelope = requireNotNull(
            KeyStoreVault.encodeEnvelope(
                mapOf(
                    "alpha" to "value-one",
                    "beta.2" to "value-two-with-escaped-\"quotes\"",
                    "gamma:3" to ""
                )
            )
        )

        for (len in 0 until validEnvelope.size) {
            val truncated = validEnvelope.copyOf(len)
            assertNull("Truncation at $len must fail", KeyStoreVault.decodeEnvelope(truncated))
        }

        repeat(250) { i ->
            val len = rng.nextInt(2048)
            val bytes = ByteArray(len).also { rng.nextBytes(it) }
            val decoded = KeyStoreVault.decodeEnvelope(bytes)
            assertNull("Random blob #$i should not decode as valid envelope", decoded)
            val mem = InMemorySecretVault(rawBytes = bytes)
            val kv = KeyStoreVault("fuzz_r_$i", mem)
            assertTrue(kv.isUnreadable)
            assertFalse(kv.put("k", "v"))
            assertEquals(0, mem.writeCount)
        }

        repeat(250) { i ->
            val mutated = validEnvelope.copyOf()
            val mutations = 1 + rng.nextInt(6)
            repeat(mutations) {
                val pos = rng.nextInt(mutated.size)
                mutated[pos] = (mutated[pos].toInt() xor (1 + rng.nextInt(255))).toByte()
            }
            val mem = InMemorySecretVault(rawBytes = mutated)
            val kv = KeyStoreVault("fuzz_m_$i", mem)
            val decoded = KeyStoreVault.decodeEnvelope(mutated)
            if (decoded == null) {
                assertTrue(kv.isUnreadable)
                assertTrue(kv.snapshot().isEmpty())
                assertFalse(kv.put("k", "v"))
                assertEquals(0, mem.writeCount)
            } else {
                assertFalse(kv.isUnreadable)
                assertEquals(decoded, kv.snapshot())
                for ((k, v) in decoded) {
                    assertTrue(KeyStoreVault.isValidKey(k))
                    assertTrue(KeyStoreVault.isValidValue(v))
                }
            }
        }
    }

    @Test
    fun `shared KeyStoreVault instances stay coherent and prevent post-wipe resurrection`() {
        val kvA = KeyStoreVault.sharedForDir(tempDir, "shared_kv", kekProvider)
        val kvB = KeyStoreVault.sharedForDir(tempDir, "shared_kv", kekProvider)

        assertTrue(kvA.put("secret_pre", "do-not-resurrect"))
        assertEquals("do-not-resurrect", kvB.get("secret_pre"))

        assertTrue(kvB.put("second", "v2"))
        assertEquals("v2", kvA.get("second"))
        assertEquals(setOf("secret_pre", "second"), kvA.keys())

        assertTrue(kvB.wipe())
        assertNull(kvA.get("secret_pre"))
        assertNull(kvA.get("second"))
        assertTrue(kvA.snapshot().isEmpty())

        assertTrue(kvA.put("post_wipe", "fresh"))
        val reloaded = openVault("shared_kv")
        assertNull(reloaded.get("secret_pre"))
        assertNull(reloaded.get("second"))
        assertEquals("fresh", reloaded.get("post_wipe"))
    }

    @Test
    fun `atomic update rejects persistence when wipe occurs during transform`() {
        val kv = openVault("epoch_tx")
        assertTrue(kv.put("pre", "old"))

        val updated = kv.update("pre") { current ->
            assertEquals("old", current)
            assertTrue(kv.wipe())
            KeyStoreVault.UpdateAction.Put("resurrected")
        }
        assertFalse("update must abort if wipeEpoch changed during transform", updated)
        assertNull(kv.get("pre"))
        assertFalse(realTinkVault("epoch_tx").vaultFile.exists())
    }

    @Test
    fun `TinkFileSecretVault write with overwriteUnreadable false rejects corrupt and KEK-missing files`() {
        val tink = realTinkVault("m2_guard")
        val kv = KeyStoreVault("m2_guard", tink)
        assertTrue(kv.put("k1", "v1"))

        val tampered = tink.vaultFile.readBytes()
        tampered[tampered.lastIndex] = (tampered[tampered.lastIndex].toInt() xor 0x01).toByte()
        tink.vaultFile.writeBytes(tampered)

        assertFalse(tink.write("{\"v\":1,\"entries\":{\"k2\":\"v2\"}}".toByteArray(), overwriteUnreadable = false))
        assertArrayEquals(tampered, tink.vaultFile.readBytes())
        assertFalse(kv.put("k2", "v2"))
        assertTrue("KeyStoreVault must transition to unreadable after runtime corruption", kv.isUnreadable)
        assertArrayEquals(tampered, tink.vaultFile.readBytes())

        assertTrue(kv.wipe())
        assertTrue(kv.put("k1", "v1"))
        val intactBlob = tink.vaultFile.readBytes()
        assertTrue(kekProvider.destroyKey(KeyStoreVault.backingKekAlias("m2_guard")))
        assertFalse(tink.write("{\"v\":1,\"entries\":{\"k2\":\"v2\"}}".toByteArray(), overwriteUnreadable = false))
        assertArrayEquals(intactBlob, tink.vaultFile.readBytes())
        assertEquals(VaultReadResult.Unreadable, tink.read { true })
    }

    @Test
    fun `transient Unreadable self-heals after monotonic cooldown while failing closed during cooldown`() {
        val mem = InMemorySecretVault(
            rawBytes = requireNotNull(KeyStoreVault.encodeEnvelope(mapOf("k" to "healthy"))),
            forceUnreadable = true
        )
        var nowMs = 10_000L
        val kv = KeyStoreVault("transient_heal", mem, clockMs = { nowMs })

        assertTrue(kv.isUnreadable)
        assertEquals(1, mem.readCount)
        assertNull(kv.get("k"))
        assertFalse(kv.put("k2", "v2"))
        assertEquals(0, mem.writeCount)
        assertEquals(1, mem.readCount)

        mem.forceUnreadable = false
        nowMs += KeyStoreVault.UNREADABLE_RETRY_COOLDOWN_MS - 1L
        assertTrue(kv.isUnreadable)
        assertEquals(1, mem.readCount)

        nowMs += 1L
        assertFalse(kv.isUnreadable)
        assertEquals(2, mem.readCount)
        assertEquals("healthy", kv.get("k"))
        assertTrue(kv.put("k2", "v2"))
        assertEquals("v2", kv.get("k2"))
    }

    @Test
    fun `TinkFileSecretVault enforces constructor size bounds and default 1024-byte ceiling`() {
        assertThrows(IllegalArgumentException::class.java) {
            TinkFileSecretVault("bad_zero", tempDir, "kek_bad_0", kekProvider, maxSecretBytes = 0)
        }
        assertThrows(IllegalArgumentException::class.java) {
            TinkFileSecretVault(
                "bad_max",
                tempDir,
                "kek_bad_max",
                kekProvider,
                maxSecretBytes = 256 * 1024 + 1,
                maxVaultFileBytes = 256 * 1024 + 4096
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            TinkFileSecretVault(
                "bad_overhead",
                tempDir,
                "kek_bad_ov",
                kekProvider,
                maxSecretBytes = 1024,
                maxVaultFileBytes = 1024 + 127
            )
        }
        assertThrows(IllegalArgumentException::class.java) {
            TinkFileSecretVault(
                "bad_file_cap",
                tempDir,
                "kek_bad_fc",
                kekProvider,
                maxSecretBytes = 1024,
                maxVaultFileBytes = 256 * 1024 + 4097
            )
        }

        val defaultVault = TinkFileSecretVault(
            name = TinkFileSecretVault.ACCOUNT_VAULT_NAME,
            vaultDir = tempDir,
            kekAlias = TinkFileSecretVault.ACCOUNT_KEK_ALIAS,
            kekProvider = kekProvider
        )
        assertFalse(defaultVault.write(ByteArray(0)))
        assertFalse(defaultVault.write(ByteArray(1025) { 0x42 }))
        assertTrue(defaultVault.write(ByteArray(1024) { 0x42 }))

        defaultVault.vaultFile.writeBytes(ByteArray(4097) { 0x7F })
        assertEquals(VaultReadResult.Unreadable, defaultVault.read { true })
        assertEquals(RawVaultSnapshot.OversizedCorrupt, defaultVault.snapshotRaw())
        assertFalse(defaultVault.write(ByteArray(32) { 1 }, overwriteUnreadable = false))
    }
}
