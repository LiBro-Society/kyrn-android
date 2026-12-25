package app.kyrn.features.media

import android.content.Context
import android.os.Build
import app.kyrn.feed.media.RemotePhotoDisplayState
import app.kyrn.feed.media.resolveRemotePhotoState
import app.kyrn.model.ChatMessage
import app.kyrn.model.ChatMessageType
import app.kyrn.shell.DmRoute
import app.kyrn.shell.buildChatBubbleItem
import app.kyrn.shell.toDm
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.Date

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class ChatPhotoTapTest {
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
    }

    @After
    fun tearDown() {
        File(context.filesDir, "images").deleteRecursively()
        File(context.cacheDir, "images").deleteRecursively()
        File(context.filesDir, "outside.jpg").delete()
        File(context.cacheDir, "outside_cache.jpg").delete()
    }

    @Test
    fun `tap on loaded photo in accepted chat opens viewer at tapped index`() {
        val pictures = listOf(
            "https://example.invalid/one.jpg",
            "https://example.invalid/two.jpg"
        )
        val viewer = ChatPhotoTap.resolveViewerOnTap(
            chatPubkey = "a".repeat(64),
            accountPubkey = "b".repeat(64),
            isRequest = false,
            isLoaded = true,
            pictures = pictures,
            tappedIndex = 1
        )
        assertNotNull(viewer)
        assertEquals("a".repeat(64), viewer!!.chatPubkey)
        assertEquals("b".repeat(64), viewer.accountPubkey)
        assertEquals(pictures, viewer.pictures)
        assertEquals(1, viewer.initialPage)
    }

    @Test
    fun `tap in a Request never opens viewer`() {
        val viewer = ChatPhotoTap.resolveViewerOnTap(
            chatPubkey = "a".repeat(64),
            accountPubkey = "b".repeat(64),
            isRequest = true,
            isLoaded = true,
            pictures = listOf("https://example.invalid/one.jpg"),
            tappedIndex = 0
        )
        assertNull(viewer)
    }

    @Test
    fun `tap on unloaded or offline placeholder photo does not open viewer`() {
        val url = "https://example.invalid/offline.jpg"
        val offlineDisplayState = resolveRemotePhotoState(
            url = url,
            isAllowedLocalPath = false,
            autoLoad = true,
            userApproved = true,
            isOnline = false,
            offlinePlaceholderEnabled = true,
            loadFailed = true,
            isRequest = false
        )
        assertEquals(RemotePhotoDisplayState.OFFLINE_PLACEHOLDER, offlineDisplayState)

        val viewer = ChatPhotoTap.resolveViewerOnTap(
            chatPubkey = "a".repeat(64),
            accountPubkey = "b".repeat(64),
            isRequest = false,
            isLoaded = false,
            pictures = listOf(url),
            tappedIndex = 0
        )
        assertNull(viewer)
    }

    @Test
    fun `viewer state resets when chat pubkey changes, account changes, or chat becomes a Request`() {
        val open = ChatPhotoTap.resolveViewerOnTap(
            chatPubkey = "a".repeat(64),
            accountPubkey = "b".repeat(64),
            isRequest = false,
            isLoaded = true,
            pictures = listOf("https://example.invalid/one.jpg"),
            tappedIndex = 0
        )
        assertNotNull(open)

        assertEquals(
            open,
            ChatPhotoTap.reconcileViewerState(
                current = open,
                chatPubkey = "a".repeat(64),
                accountPubkey = "b".repeat(64),
                isRequest = false
            )
        )

        assertNull(
            ChatPhotoTap.reconcileViewerState(
                current = open,
                chatPubkey = "c".repeat(64),
                accountPubkey = "b".repeat(64),
                isRequest = false
            )
        )

        assertNull(
            ChatPhotoTap.reconcileViewerState(
                current = open,
                chatPubkey = "a".repeat(64),
                accountPubkey = "d".repeat(64),
                isRequest = false
            )
        )

        assertNull(
            ChatPhotoTap.reconcileViewerState(
                current = open,
                chatPubkey = "a".repeat(64),
                accountPubkey = "b".repeat(64),
                isRequest = true
            )
        )
    }

    @Test
    fun `local path outside allowed folders fails LocalChatMediaPolicy and opens no viewer`() {
        val outsideFiles = File(context.filesDir, "outside.jpg").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val outsideCache = File(context.cacheDir, "outside_cache.jpg").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val allowedIncoming = File(
            File(context.cacheDir, "images/incoming").apply { mkdirs() },
            "mesh.jpg"
        ).apply { writeBytes(byteArrayOf(7, 8, 9)) }

        assertFalse(LocalChatMediaPolicy.isAllowedLocalImagePath(context, outsideFiles.absolutePath))
        assertNull(LocalChatMediaPolicy.resolveAllowedLocalImageFile(context, outsideFiles.absolutePath))
        assertFalse(LocalChatMediaPolicy.isAllowedLocalImagePath(context, outsideCache.absolutePath))
        assertNull(LocalChatMediaPolicy.resolveAllowedLocalImageFile(context, outsideCache.absolutePath))
        assertTrue(LocalChatMediaPolicy.isAllowedLocalImagePath(context, allowedIncoming.absolutePath))

        val disallowedMsg = ChatMessage(
            id = "img-bad-1",
            sender = "peer",
            content = outsideFiles.absolutePath,
            type = ChatMessageType.Image,
            timestamp = Date(1_000L),
            isPrivate = true,
            senderPeerID = "0011223344556677"
        )
        val disallowedBubble = buildChatBubbleItem(
            m = toDm(disallowedMsg, mine = false, route = DmRoute.MESH),
            isRequest = false,
            photoLabel = "Photo",
            isAllowedLocalImage = { LocalChatMediaPolicy.isAllowedLocalImagePath(context, it) },
            status = null
        )
        assertTrue(disallowedBubble.pictures.isEmpty())

        val displayForDisallowed = resolveRemotePhotoState(
            url = outsideFiles.absolutePath,
            isAllowedLocalPath = LocalChatMediaPolicy.isAllowedLocalImagePath(context, outsideFiles.absolutePath),
            autoLoad = true,
            userApproved = true,
            isOnline = true,
            offlinePlaceholderEnabled = true,
            loadFailed = false,
            isRequest = false
        )
        assertEquals(RemotePhotoDisplayState.EMPTY, displayForDisallowed)

        assertNull(
            ChatPhotoTap.resolveViewerOnTap(
                chatPubkey = "a".repeat(64),
                isRequest = false,
                isLoaded = false,
                pictures = disallowedBubble.pictures,
                tappedIndex = 0
            )
        )

        val allowedMsg = disallowedMsg.copy(id = "img-ok-1", content = allowedIncoming.absolutePath)
        val allowedBubble = buildChatBubbleItem(
            m = toDm(allowedMsg, mine = false, route = DmRoute.MESH),
            isRequest = false,
            photoLabel = "Photo",
            isAllowedLocalImage = { LocalChatMediaPolicy.isAllowedLocalImagePath(context, it) },
            status = null
        )
        assertEquals(listOf(allowedIncoming.absolutePath), allowedBubble.pictures)
        val viewer = ChatPhotoTap.resolveViewerOnTap(
            chatPubkey = "a".repeat(64),
            isRequest = false,
            isLoaded = true,
            pictures = allowedBubble.pictures,
            tappedIndex = 0
        )
        assertNotNull(viewer)
        assertEquals(listOf(allowedIncoming.absolutePath), viewer!!.pictures)
        assertEquals(0, viewer.initialPage)
    }
}
