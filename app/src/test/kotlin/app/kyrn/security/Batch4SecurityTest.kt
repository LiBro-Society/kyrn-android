package app.kyrn.security

import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.features.media.ChatPhotoTap
import app.kyrn.features.media.LocalChatMediaPolicy
import app.kyrn.identity.IdentityVault
import app.kyrn.identity.InMemoryTestKekProvider
import app.kyrn.identity.KeyStoreVault
import app.kyrn.identity.RawVaultSnapshot
import app.kyrn.identity.SecretVault
import app.kyrn.identity.TinkFileSecretVault
import app.kyrn.identity.VaultReadResult
import app.kyrn.model.ChatMessage
import app.kyrn.model.DeliveryStatus
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.services.TinkKeyStoreChatCipher
import app.kyrn.services.ContactStore
import app.kyrn.services.ChatStore
import app.kyrn.services.InMemoryChatStoreCipher
import app.kyrn.services.MessageOutboxDatabase
import app.kyrn.services.PersistedConversationSnapshot
import app.kyrn.services.PersistedOutboxEntry
import app.kyrn.services.VerifiedAccountBindings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.mock
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.net.Socket
import java.security.GeneralSecurityException
import java.util.Date
import java.util.Random
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Batch4SecurityTest {
    private lateinit var context: Context
    private val executor = Executors.newSingleThreadExecutor()
    private val dispatcher = executor.asCoroutineDispatcher()
    private val cleanup = mutableListOf<() -> Unit>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        cleanup.reversed().forEach { runCatching { it() } }
        dispatcher.close()
        executor.shutdownNow()
        AccountAliasRegistry.protectedAliasProvider = null
        AccountAliasRegistry.clear()
        VerifiedAccountBindings.wipe(context)
        VerifiedAccountBindings.resetForTest(null)
    }

    private fun randomName(rnd: Random): String {
        val alphabet = "abcXYZ019._-/\\ ~%:\u0000\u202e\n"
        val len = rnd.nextInt(300)
        return buildString { repeat(len) { append(alphabet[rnd.nextInt(alphabet.length)]) } }
    }

    @Test
    fun photoViewerDropsBlankEntriesAndRemapsIndex() {
        val state = ChatPhotoTap.resolveViewerOnTap(
            chatPubkey = "c", accountPubkey = "me", isRequest = false, isLoaded = true,
            pictures = listOf("", "a", " ", "b"), tappedIndex = 3
        )
        assertNotNull(state)
        assertEquals(listOf("a", "b"), state!!.pictures)
        assertEquals(1, state.initialPage)
        assertNull(
            ChatPhotoTap.resolveViewerOnTap("c", "me", false, true, listOf("a", ""), 1)
        )
        assertNull(ChatPhotoTap.reconcileViewerState(state, "c", "me", false, activePictures = setOf("zzz")))
        assertNotNull(ChatPhotoTap.reconcileViewerState(state, "c", "me", false, activePictures = setOf("b")))
        assertNull(ChatPhotoTap.reconcileViewerState(state, "c", "other", false))
    }

    @Test
    fun outboxLoadSkipsCorruptRowAndKeepsTheRest() {
        val name = "outbox-b4-${UUID.randomUUID()}.db"
        val db = MessageOutboxDatabase(context, name, InMemoryChatStoreCipher())
        cleanup += { db.close(); context.deleteDatabase(name) }
        val now = 1_000_000L
        db.enqueue(PersistedOutboxEntry("conv", "good-1", "hello", "nick", now), maxPerPeer = 10)
        db.writableDatabase.execSQL(
            "INSERT INTO queued_outbox_messages(message_id, conversation_id, payload_ciphertext, enqueued_at_ms) VALUES(?,?,?,?)",
            arrayOf<Any>("bad", "conv", ByteArray(40) { 7 }, now)
        )
        db.enqueue(PersistedOutboxEntry("conv", "good-2", "again", "nick", now + 1), maxPerPeer = 10)
        val loaded = db.loadAll(now + 2, ttlMs = 10_000)
        assertEquals(listOf("good-1", "good-2"), loaded.entriesByConversation.getValue("conv").map { it.messageId })
        assertTrue("bad" in loaded.expiredOrCorruptMessageIds)
    }

    @Test
    fun outboxHasGlobalRowCap() {
        val name = "outbox-cap-${UUID.randomUUID()}.db"
        val db = MessageOutboxDatabase(context, name, InMemoryChatStoreCipher())
        cleanup += { db.close(); context.deleteDatabase(name) }
        val cap = MessageOutboxDatabase.MAX_TOTAL_OUTBOX_ROWS
        repeat(cap + 5) { i ->
            db.enqueue(PersistedOutboxEntry("conv-$i", "m-$i", "x", "n", 1_000L + i), maxPerPeer = 10)
        }
        val loaded = db.loadAll(2_000L + cap, ttlMs = 1_000_000)
        assertEquals(cap, loaded.entriesByConversation.values.sumOf { it.size })
    }

    @Test
    fun deliveryStatusIsScopedToItsConversation() {
        val name = "conv-b4-${UUID.randomUUID().toString().take(8)}.db"
        val repo = ChatStore(context, dispatcher, name, InMemoryChatStoreCipher())
        cleanup += { repo.closeForTest(); context.deleteDatabase(name) }
        val msg = ChatMessage(
            id = "m1", sender = "me", content = "hi", timestamp = Date(100L), isPrivate = true,
            deliveryStatus = DeliveryStatus.Sent
        )
        assertTrue(repo.upsertMessage("peer-alice", msg, arrivalSeq = 1L, displayName = "alice"))

        assertFalse(repo.updateDeliveryStatus("peer-bob", "m1", DeliveryStatus.Read("peer-bob", Date())))
        assertEquals(DeliveryStatus.Sent, statusOf(repo, "m1"))

        assertTrue(repo.updateDeliveryStatus("peer-alice", "m1", DeliveryStatus.Delivered("peer-alice", Date(5L))))
        assertTrue(statusOf(repo, "m1") is DeliveryStatus.Delivered)
    }

    private fun statusOf(repo: ChatStore, id: String): DeliveryStatus? {
        return repo.loadSnapshotSync().messagesByConversation.values.flatten().firstOrNull { it.id == id }?.deliveryStatus
    }

    @Test
    fun aliasRegistryRejectsCollisionsAndIsBounded() {
        AccountAliasRegistry.initialize(context)
        AccountAliasRegistry.clear()
        val real = "a".repeat(64)
        val attacker = "b".repeat(64)
        AccountAliasRegistry.put("nostr_aaaaaaaaaaaaaaaa", real)
        AccountAliasRegistry.put("nostr_aaaaaaaaaaaaaaaa", attacker)
        assertEquals(real, AccountAliasRegistry.get("nostr_aaaaaaaaaaaaaaaa"))
        AccountAliasRegistry.put("nostr_short", "not-hex")
        assertFalse(AccountAliasRegistry.contains("nostr_short"))

        val rnd = Random(0xB4A)
        repeat(AccountAliasRegistry.MAX_ENTRIES + 100) {
            val hex = (0 until 64).joinToString("") { "0123456789abcdef"[rnd.nextInt(16)].toString() }
            AccountAliasRegistry.put("nostr_${hex.take(16)}", hex)
        }
        assertTrue(AccountAliasRegistry.snapshot().size <= AccountAliasRegistry.MAX_ENTRIES)
    }

    @Test
    fun verifiedBindingsPersistInIdentityVaultAndWipeCleanly() {
        val vaultDir = TinkFileSecretVault.defaultVaultDir(context)
        vaultDir.deleteRecursively()
        KeyStoreVault.clearSharedStatesForTests()
        InMemoryTestKekProvider.clearAllForTests()
        val kek = InMemoryTestKekProvider("batch4-bindings-${UUID.randomUUID()}", testOnly = true)
        val vault = IdentityVault(KeyStoreVault(context, IdentityVault.VAULT_NAME, kek))
        VerifiedAccountBindings.resetForTest(vault)

        val peerNoise = ByteArray(32) { 0x11 }
        val fp = ContactStore.fingerprintHex(peerNoise)
        val acctHex = "2".repeat(64)
        VerifiedAccountBindings.record(context, peerNoise, acctHex)

        assertEquals(acctHex, VerifiedAccountBindings.accountForFingerprint(context, fp))
        assertTrue(VerifiedAccountBindings.hasVerifiedAccount(context, acctHex))

        KeyStoreVault.clearSharedStatesForTests()
        val reopened = IdentityVault(KeyStoreVault(context, IdentityVault.VAULT_NAME, kek))
        VerifiedAccountBindings.resetForTest(reopened)
        assertEquals(acctHex, VerifiedAccountBindings.accountForFingerprint(context, fp))

        assertTrue(VerifiedAccountBindings.wipe(context))
        assertNull(VerifiedAccountBindings.accountForFingerprint(context, fp))
        assertFalse(VerifiedAccountBindings.hasVerifiedAccount(context, acctHex))
    }

    @Test
    fun unreadableIdentityVaultFailsClosedOnVerifiedBindings() {
        val failingSecretVault = object : SecretVault {
            override val name: String = "kv_${IdentityVault.VAULT_NAME}"
            override fun existsOnDisk(): Boolean = true
            override fun read(validator: (ByteArray) -> Boolean): VaultReadResult = VaultReadResult.Unreadable
            override fun write(secret: ByteArray, overwriteUnreadable: Boolean, destroySupersededKekOnCommit: Boolean): Boolean = false
            override fun snapshotRaw(): RawVaultSnapshot? = null
            override fun restoreRaw(snapshot: RawVaultSnapshot): Boolean = false
            override fun commitDeferredCleanup() = Unit
            override fun delete(): Boolean = false
            override fun cleanupAsideFiles(): Boolean = false
        }
        val unreadableVault = IdentityVault(KeyStoreVault(IdentityVault.VAULT_NAME, failingSecretVault))
        VerifiedAccountBindings.resetForTest(unreadableVault)

        val peerNoise = ByteArray(32) { 0x33 }
        VerifiedAccountBindings.record(context, peerNoise, "4".repeat(64))
        assertNull(VerifiedAccountBindings.accountForNoiseKey(context, peerNoise))
        assertFalse(VerifiedAccountBindings.wipe(context))
    }

    @Test
    fun storageCipherRejectsMalformedEnvelopes() {
        val cipher = InMemoryChatStoreCipher()
        val aad = "conv:m1".toByteArray()
        val valid = cipher.encrypt("secret".toByteArray(), aad)
        val rnd = Random(0xB4CL)

        for (len in listOf(0, 1, 12, 28)) {
            try {
                cipher.decrypt(ByteArray(len) { rnd.nextInt().toByte() }, aad)
                fail("expected failure for length $len")
            } catch (e: Exception) {
                assertTrue(
                    "expected IllegalArgumentException or GeneralSecurityException, got $e",
                    e is IllegalArgumentException || e is GeneralSecurityException
                )
            }
        }
        repeat(100) {
            val mutated = valid.copyOf()
            val idx = rnd.nextInt(mutated.size)
            mutated[idx] = (mutated[idx].toInt() xor (1 shl rnd.nextInt(8))).toByte()
            try {
                cipher.decrypt(mutated, aad)
                fail("mutated ciphertext must fail")
            } catch (e: Exception) {
                assertTrue(
                    "expected IllegalArgumentException or GeneralSecurityException, got $e",
                    e is IllegalArgumentException || e is GeneralSecurityException
                )
            }
        }
        val androidCipher = TinkKeyStoreChatCipher(context, vaultName = "missing_alias_${UUID.randomUUID().toString().take(8)}")
        try {
            androidCipher.decrypt(ByteArray(28), aad)
            fail("expected truncated envelope rejection")
        } catch (e: Exception) {
            assertTrue(
                "expected IllegalArgumentException or GeneralSecurityException, got $e",
                e is IllegalArgumentException || e is GeneralSecurityException
            )
        }
    }

    @Test
    fun corruptDisplayNameAndAliasesSurviveDbOps() {
        val name = "conv-c-${UUID.randomUUID().toString().take(8)}.db"
        val repo = ChatStore(context, dispatcher, name, InMemoryChatStoreCipher())
        cleanup += { repo.closeForTest(); context.deleteDatabase(name) }

        val canonical = "contact_${"a".repeat(64)}"
        val alias = "0123456789abcdef"
        val m1 = ChatMessage(
            id = "m1", sender = "me", content = "hi", timestamp = Date(100L), isPrivate = true,
            deliveryStatus = DeliveryStatus.Sent
        )
        assertTrue(repo.upsertMessage(canonical, m1, arrivalSeq = 1L, displayName = "Alice"))

        assertTrue(repo.updateDeliveryStatus(canonical, "m1", DeliveryStatus.Delivered(canonical, Date(200L))))
        assertTrue(statusOf(repo, "m1") is DeliveryStatus.Delivered)

        val m2 = ChatMessage(
            id = "m2", sender = "me", content = "second", timestamp = Date(300L), isPrivate = true,
            deliveryStatus = DeliveryStatus.Sent
        )
        assertTrue(repo.upsertMessage(canonical, m2, arrivalSeq = 2L))
        assertNotNull(statusOf(repo, "m2"))

        val outboxName = "ob-${UUID.randomUUID().toString().take(8)}.db"
        val outbox = MessageOutboxDatabase(context, outboxName, InMemoryChatStoreCipher())
        cleanup += { outbox.close(); context.deleteDatabase(outboxName) }
        val autoVac = outbox.writableDatabase.rawQuery("PRAGMA auto_vacuum", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else -1
        }
        assertEquals(2, autoVac)
    }

    @Test
    fun aliasRegistryProtectsActiveAndRejectsFuzz() {
        AccountAliasRegistry.clear(context)
        AccountAliasRegistry.initialize(context)
        val friendHex = "f".repeat(64)
        val friendAlias = "nostr_${friendHex.take(16)}"
        AccountAliasRegistry.protectedAliasProvider = { setOf(friendAlias) }
        AccountAliasRegistry.put(friendAlias.uppercase(), friendHex)
        assertEquals(friendHex, AccountAliasRegistry.get(friendAlias))

        AccountAliasRegistry.put("nostr_0000000000000000", friendHex)
        assertFalse(AccountAliasRegistry.contains("nostr_0000000000000000"))

        val rnd = Random(0xB4FL)
        repeat(AccountAliasRegistry.MAX_ENTRIES + 200) {
            val hex = (0 until 64).joinToString("") { "0123456789abcdef"[rnd.nextInt(16)].toString() }
            AccountAliasRegistry.put("nostr_${hex.take(16)}", hex)
        }
        assertEquals(friendHex, AccountAliasRegistry.get(friendAlias))
        assertTrue(AccountAliasRegistry.snapshot().size <= AccountAliasRegistry.MAX_ENTRIES)
    }

    @Test
    fun unreadableBackingStoreClearReturnsFalseAndMalformedJsonStoresSurviveFuzz() {
        val failingSecretVault = object : SecretVault {
            override val name: String = "kv_${IdentityVault.VAULT_NAME}"
            override fun existsOnDisk(): Boolean = true
            override fun read(validator: (ByteArray) -> Boolean): VaultReadResult = VaultReadResult.Unreadable
            override fun write(secret: ByteArray, overwriteUnreadable: Boolean, destroySupersededKekOnCommit: Boolean): Boolean = false
            override fun snapshotRaw(): RawVaultSnapshot? = null
            override fun restoreRaw(snapshot: RawVaultSnapshot): Boolean = false
            override fun commitDeferredCleanup() = Unit
            override fun delete(): Boolean = false
            override fun cleanupAsideFiles(): Boolean = false
        }
        VerifiedAccountBindings.resetForTest(
            IdentityVault(KeyStoreVault(IdentityVault.VAULT_NAME, failingSecretVault))
        )
        assertFalse(VerifiedAccountBindings.wipe(context))

        val rnd = Random(0xB4E2L)
        repeat(100) {
            val raw = when (it % 5) {
                0 -> "{bad json ${rnd.nextInt()}"
                1 -> """{"nostr_0000000000000000": null, "": 123, "k": []}"""
                2 -> """[1, 2, "not-an-object"]"""
                3 -> """{"${randomName(rnd)}": "${randomName(rnd)}"}"""
                else -> ""
            }
            val memKv = KeyStoreVault(
                IdentityVault.VAULT_NAME,
                TinkFileSecretVault(
                    name = "kv_fuzz_$it",
                    vaultDir = File(context.cacheDir, "b4_fuzz_${UUID.randomUUID()}"),
                    kekAlias = "fuzz_kek_$it",
                    kekProvider = InMemoryTestKekProvider("b4-fuzz-$it", testOnly = true),
                    maxSecretBytes = KeyStoreVault.MAX_VAULT_BYTES,
                    maxVaultFileBytes = KeyStoreVault.MAX_VAULT_BYTES + 4096
                )
            )
            memKv.put(IdentityVault.KEY_VERIFIED_PEER_BINDINGS, raw)
            VerifiedAccountBindings.resetForTest(IdentityVault(memKv))
            assertNull(VerifiedAccountBindings.accountForFingerprint(context, "a".repeat(64)))
        }
    }
}
