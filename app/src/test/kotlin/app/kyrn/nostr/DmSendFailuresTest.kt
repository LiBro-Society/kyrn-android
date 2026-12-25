package app.kyrn.nostr

import android.os.Build
import app.kyrn.model.ChatMessage
import app.kyrn.model.DeliveryStatus
import app.kyrn.services.ChatStateHub
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
@OptIn(ExperimentalCoroutinesApi::class)
class DmSendFailuresTest {
    private lateinit var scope: CoroutineScope
    private val conversation = "nostr_" + "a".repeat(16)

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        scope = CoroutineScope(SupervisorJob() + UnconfinedTestDispatcher())
        DmSendFailures.clearAll()
        ChatStateHub.clear()
        scope.launch {
            DmSendFailures.failed.collect { id ->
                ChatStateHub.updatePrivateMessageStatus(id, DmSendFailures.status(), conversation)
            }
        }
    }

    @After
    fun tearDown() {
        DmSendFailures.clearAll()
        ChatStateHub.clear()
        scope.cancel()
        Dispatchers.resetMain()
    }

    private fun addSending(id: String) {
        val msg = ChatMessage(
            id = id,
            sender = "me",
            content = "hello",
            timestamp = Date(),
            isPrivate = true,
            senderPeerID = "0011223344556677",
            deliveryStatus = DeliveryStatus.Sending
        )
        ChatStateHub.addPrivateMessage(conversation, msg)
    }

    private fun statusOf(id: String): DeliveryStatus? =
        ChatStateHub.privateMessages.value[conversation]?.firstOrNull { it.id == id }?.deliveryStatus

    private fun screenSent(id: String) = DmSendFailures.applySent(id) {
        ChatStateHub.updatePrivateMessageStatus(id, it, conversation)
    }

    @Test
    fun failureBeforeScreenSentEndsFailed() {
        addSending("m1")
        DmSendFailures.record("m1")
        assertTrue(statusOf("m1") is DeliveryStatus.Failed)
        screenSent("m1")
        assertTrue(statusOf("m1") is DeliveryStatus.Failed)
    }

    @Test
    fun screenSentBeforeFailureEndsFailed() {
        addSending("m2")
        screenSent("m2")
        assertEquals(DeliveryStatus.Sent, statusOf("m2"))
        DmSendFailures.record("m2")
        assertTrue(statusOf("m2") is DeliveryStatus.Failed)
        screenSent("m2")
        assertTrue(statusOf("m2") is DeliveryStatus.Failed)
    }

    @Test
    fun retryClearsTheFailureAndCanFailAgain() {
        addSending("m3")
        DmSendFailures.record("m3")
        assertTrue(DmSendFailures.hasFailed("m3"))
        DmSendFailures.clear("m3")
        ChatStateHub.updatePrivateMessageStatus("m3", DeliveryStatus.Sending, conversation)
        assertEquals(DeliveryStatus.Sending, statusOf("m3"))
        screenSent("m3")
        assertEquals(DeliveryStatus.Sent, statusOf("m3"))
        DmSendFailures.record("m3")
        assertTrue(statusOf("m3") is DeliveryStatus.Failed)
    }

    @Test
    fun unrelatedSendsStaySent() {
        addSending("m4")
        DmSendFailures.record("other")
        screenSent("m4")
        assertEquals(DeliveryStatus.Sent, statusOf("m4"))
    }

    @Test
    fun theReasonIsInternalAndFixed() {
        assertEquals(DeliveryStatus.Failed(DmSendFailures.REASON), DmSendFailures.status())
    }

    @Test
    fun boundedOldestDroppedFirst() {
        DmSendFailures.record("")
        assertEquals(0, DmSendFailures.sizeForTests())
        repeat(300) { DmSendFailures.record("id$it") }
        assertEquals(DmSendFailures.MAX_TRACKED, DmSendFailures.sizeForTests())
        assertFalse(DmSendFailures.hasFailed("id0"))
        assertFalse(DmSendFailures.hasFailed("id43"))
        assertTrue(DmSendFailures.hasFailed("id44"))
        assertTrue(DmSendFailures.hasFailed("id299"))
        DmSendFailures.record("id44")
        DmSendFailures.record("new")
        assertTrue(DmSendFailures.hasFailed("id44"))
        assertFalse(DmSendFailures.hasFailed("id45"))
        DmSendFailures.clearAll()
        assertEquals(0, DmSendFailures.sizeForTests())
    }

    @Test
    fun appStateStoreNeverLetsSentOverwriteRecordedFailure() {
        app.kyrn.services.ChatStateHub.clear()
        val msg = ChatMessage(
            id = "race-1",
            sender = "me",
            content = "hello",
            timestamp = Date(),
            isPrivate = true,
            senderPeerID = "0011223344556677",
            deliveryStatus = DeliveryStatus.Sending
        )
        app.kyrn.services.ChatStateHub.addPrivateMessage(conversation, msg)
        DmSendFailures.record("race-1")
        app.kyrn.services.ChatStateHub.updatePrivateMessageStatus("race-1", DmSendFailures.status(), conversation)
        app.kyrn.services.ChatStateHub.updatePrivateMessageStatus("race-1", DeliveryStatus.Sent, conversation)
        val after = app.kyrn.services.ChatStateHub.privateMessages.value[conversation]?.single()?.deliveryStatus
        assertTrue(after is DeliveryStatus.Failed)
        app.kyrn.services.ChatStateHub.clear()
    }

    @Test
    fun createPrivateMessageWithTagsNormalizesUppercaseRecipientPubkey() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val sk = PqKeys.privateKeyFromSeed64(ByteArray(64) { (it + 3).toByte() })
        val ek = PqKeys.parsePublicKey(sk.publicKey)!!
        val wrap = sender.eventSigner().use { signer ->
            Nip17Cipher.createPrivateMessageWithTags(
                content = "hello",
                recipientPubkey = recipient.publicKeyHex.uppercase(),
                senderSigner = signer,
                extraTags = emptyList(),
                wrapKeys = WrapKeySource { WrapKey.Pq(ek) }
            ).single()
        }
        assertTrue(wrap.content.startsWith(PqWrap.PREFIX))
        assertEquals(listOf(listOf("p", recipient.publicKeyHex.lowercase())), wrap.tags)
    }
}
