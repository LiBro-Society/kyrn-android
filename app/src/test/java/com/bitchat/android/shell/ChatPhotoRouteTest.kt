package com.bitchat.android.shell

import org.junit.Assert.assertEquals
import org.junit.Test

class ChatPhotoRouteTest {

    @Test
    fun `online sender to nearby offline peer uses offline mesh route`() {
        assertEquals(
            ChatPhotoRoute.OFFLINE_MESH,
            selectChatPhotoRoute(
                online = true,
                ownPubkeyPresent = true,
                chatKeyBlank = false,
                nearbyMeshPeerId = "peer1234",
                nearbyPeerIsOnlineGateway = false
            )
        )
    }

    @Test
    fun `online sender to nearby online peer uses blossom route`() {
        assertEquals(
            ChatPhotoRoute.BLOSSOM,
            selectChatPhotoRoute(
                online = true,
                ownPubkeyPresent = true,
                chatKeyBlank = false,
                nearbyMeshPeerId = "peer1234",
                nearbyPeerIsOnlineGateway = true
            )
        )
    }

    @Test
    fun `online sender to remote peer uses blossom route`() {
        assertEquals(
            ChatPhotoRoute.BLOSSOM,
            selectChatPhotoRoute(
                online = true,
                ownPubkeyPresent = true,
                chatKeyBlank = false,
                nearbyMeshPeerId = null,
                nearbyPeerIsOnlineGateway = false
            )
        )
    }

    @Test
    fun `offline sender uses mesh when nearby and unavailable otherwise`() {
        assertEquals(
            ChatPhotoRoute.OFFLINE_MESH,
            selectChatPhotoRoute(
                online = false,
                ownPubkeyPresent = true,
                chatKeyBlank = false,
                nearbyMeshPeerId = "peer1234",
                nearbyPeerIsOnlineGateway = true
            )
        )
        assertEquals(
            ChatPhotoRoute.UNAVAILABLE,
            selectChatPhotoRoute(
                online = false,
                ownPubkeyPresent = true,
                chatKeyBlank = false,
                nearbyMeshPeerId = null,
                nearbyPeerIsOnlineGateway = false
            )
        )
    }
}
