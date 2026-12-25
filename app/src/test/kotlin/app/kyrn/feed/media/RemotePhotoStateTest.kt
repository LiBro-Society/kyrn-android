package app.kyrn.feed.media

import app.kyrn.shell.DmMessage
import app.kyrn.shell.DmRoute
import app.kyrn.shell.buildChatBubbleItem
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemotePhotoStateTest {
    private val remoteUrl = "https://example.invalid/photo.jpg"
    private val localMeshPath = "/data/user/0/app.test/cache/images/incoming/mesh_photo.jpg"

    @Test
    fun `remote https photo offline and not cached shows offline placeholder`() {
        val state = resolveRemotePhotoState(
            url = remoteUrl,
            isAllowedLocalPath = false,
            autoLoad = true,
            userApproved = true,
            isOnline = false,
            offlinePlaceholderEnabled = true,
            loadFailed = true
        )
        assertEquals(RemotePhotoDisplayState.OFFLINE_PLACEHOLDER, state)
        assertFalse(shouldAllowNetworkForRemotePhoto(isOnline = false, alreadyLoaded = false))
    }

    @Test
    fun `remote https photo cached shows image offline with no placeholder`() {
        val state = resolveRemotePhotoState(
            url = remoteUrl,
            isAllowedLocalPath = false,
            autoLoad = true,
            userApproved = true,
            isOnline = false,
            offlinePlaceholderEnabled = true,
            loadFailed = false
        )
        assertEquals(RemotePhotoDisplayState.IMAGE, state)
        assertTrue(shouldAllowNetworkForRemotePhoto(isOnline = false, alreadyLoaded = true))
    }

    @Test
    fun `local allowed mesh photo offline shows image state`() {
        val state = resolveRemotePhotoState(
            url = localMeshPath,
            isAllowedLocalPath = true,
            autoLoad = false,
            userApproved = false,
            isOnline = false,
            offlinePlaceholderEnabled = true,
            loadFailed = false
        )
        assertEquals(RemotePhotoDisplayState.IMAGE, state)
    }

    @Test
    fun `placeholder triggers new request on reconnect and does not retry while staying offline`() {
        val stayingOffline = nextRetryKeyOnConnectivityChange(
            currentRetryKey = 0,
            wasOnline = false,
            isOnline = false,
            hasFailedOrPlaceholder = true
        )
        assertEquals(0, stayingOffline)

        val reconnected = nextRetryKeyOnConnectivityChange(
            currentRetryKey = stayingOffline,
            wasOnline = false,
            isOnline = true,
            hasFailedOrPlaceholder = true
        )
        assertNotEquals(stayingOffline, reconnected)
        assertEquals(1, reconnected)

        val alreadyLoadedReconnect = nextRetryKeyOnConnectivityChange(
            currentRetryKey = reconnected,
            wasOnline = false,
            isOnline = true,
            hasFailedOrPlaceholder = false
        )
        assertEquals(reconnected, alreadyLoadedReconnect)
    }

    @Test
    fun `online but tor not ready shows placeholder on failure and retries once when tor becomes ready`() {
        val isOnline = true
        val canFetchBeforeTor = isOnline && false
        val stateBeforeTor = resolveRemotePhotoState(
            url = remoteUrl,
            isAllowedLocalPath = false,
            autoLoad = true,
            userApproved = true,
            isOnline = canFetchBeforeTor,
            offlinePlaceholderEnabled = true,
            loadFailed = true
        )
        assertEquals(RemotePhotoDisplayState.OFFLINE_PLACEHOLDER, stateBeforeTor)
        assertFalse(shouldAllowNetworkForRemotePhoto(isOnline = canFetchBeforeTor, alreadyLoaded = false))

        val canFetchAfterTor = isOnline && true
        val stateAfterTor = resolveRemotePhotoState(
            url = remoteUrl,
            isAllowedLocalPath = false,
            autoLoad = true,
            userApproved = true,
            isOnline = canFetchAfterTor,
            offlinePlaceholderEnabled = true,
            loadFailed = true
        )
        assertEquals(RemotePhotoDisplayState.IMAGE, stateAfterTor)
        assertTrue(shouldAllowNetworkForRemotePhoto(isOnline = canFetchAfterTor, alreadyLoaded = false))

        val retried = nextRetryKeyOnConnectivityChange(
            currentRetryKey = 0,
            wasOnline = canFetchBeforeTor,
            isOnline = canFetchAfterTor,
            hasFailedOrPlaceholder = true
        )
        assertEquals(1, retried)

        val steady = nextRetryKeyOnConnectivityChange(
            currentRetryKey = retried,
            wasOnline = canFetchAfterTor,
            isOnline = canFetchAfterTor,
            hasFailedOrPlaceholder = true
        )
        assertEquals(retried, steady)
    }

    @Test
    fun `autoLoad false and not tapped shows tap to load instead of offline placeholder`() {
        val beforeFailure = resolveRemotePhotoState(
            url = remoteUrl,
            isAllowedLocalPath = false,
            autoLoad = false,
            userApproved = false,
            isOnline = false,
            offlinePlaceholderEnabled = true,
            loadFailed = false
        )
        assertEquals(RemotePhotoDisplayState.TAP_TO_LOAD, beforeFailure)

        val evenIfFlagged = resolveRemotePhotoState(
            url = remoteUrl,
            isAllowedLocalPath = false,
            autoLoad = false,
            userApproved = false,
            isOnline = false,
            offlinePlaceholderEnabled = true,
            loadFailed = true
        )
        assertEquals(RemotePhotoDisplayState.TAP_TO_LOAD, evenIfFlagged)
    }

    @Test
    fun `avatar and banner callers with opt-in off never show offline placeholder`() {
        val state = resolveRemotePhotoState(
            url = remoteUrl,
            isAllowedLocalPath = false,
            autoLoad = true,
            userApproved = false,
            isOnline = false,
            offlinePlaceholderEnabled = false,
            loadFailed = true
        )
        assertEquals(RemotePhotoDisplayState.IMAGE, state)
    }

    @Test
    fun `request chat produces no pictures and no load`() {
        val bubble = buildChatBubbleItem(
            m = DmMessage(
                id = "req-remote-1",
                timeMs = 1_000L,
                fromMe = false,
                text = remoteUrl,
                route = DmRoute.NOSTR
            ),
            isRequest = true,
            photoLabel = "Photo",
            isAllowedLocalImage = { false },
            status = null
        )
        assertTrue(bubble.pictures.isEmpty())

        val state = resolveRemotePhotoState(
            url = remoteUrl,
            isAllowedLocalPath = false,
            autoLoad = true,
            userApproved = true,
            isOnline = false,
            offlinePlaceholderEnabled = true,
            loadFailed = true,
            isRequest = true
        )
        assertEquals(RemotePhotoDisplayState.EMPTY, state)
    }

    private fun stateFor(url: String, allowedLocalUri: Boolean, offlinePlaceholder: Boolean) = resolveRemotePhotoState(
        url = url,
        isAllowedLocalPath = false,
        autoLoad = true,
        userApproved = true,
        isOnline = true,
        offlinePlaceholderEnabled = offlinePlaceholder,
        loadFailed = false,
        isAllowedLocalUri = allowedLocalUri
    )

    @Test
    fun `refused content and file uris render nothing on both picture paths`() {
        val refused = listOf(
            "content://com.evil.provider/secret.jpg",
            " content://com.evil.provider/secret.jpg",
            "file:///data/user/0/app.test/shared_prefs/keys.xml",
            "FILE:/data/user/0/app.test/databases/x.db",
        )
        for (url in refused) for (offline in listOf(false, true)) {
            assertEquals(url, RemotePhotoDisplayState.EMPTY, stateFor(url, allowedLocalUri = false, offlinePlaceholder = offline))
        }
    }

    @Test
    fun `allowed local uris still show for every local caller`() {
        val allowed = listOf(
            "content://media/picker/0/com.android.providers.media.photopicker/media/1000000034",
            "file:///data/user/0/app.test/files/photo_posts/p1/0.bin",
            "file:///data/user/0/app.test/cache/video_thumbs/abc.jpg",
        )
        for (url in allowed) for (offline in listOf(false, true)) {
            assertEquals(url, RemotePhotoDisplayState.IMAGE, stateFor(url, allowedLocalUri = true, offlinePlaceholder = offline))
        }
    }

    @Test
    fun `https and local paths are unchanged by the local uri gate`() {
        assertEquals(RemotePhotoDisplayState.IMAGE, stateFor(remoteUrl, allowedLocalUri = false, offlinePlaceholder = true))
        assertEquals(RemotePhotoDisplayState.EMPTY, stateFor("http://example.invalid/a.jpg", allowedLocalUri = true, offlinePlaceholder = true))
        val meshState = resolveRemotePhotoState(
            url = localMeshPath,
            isAllowedLocalPath = true,
            autoLoad = false,
            userApproved = false,
            isOnline = false,
            offlinePlaceholderEnabled = true,
            loadFailed = false
        )
        assertEquals(RemotePhotoDisplayState.IMAGE, meshState)
    }
}
