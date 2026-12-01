package com.bitchat.android.shell

import com.bitchat.android.ui.screens.nearby.NearbyPerson
import com.bitchat.android.ui.screens.nearby.NearbyStatus
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyHostTest {
    @After
    fun tearDown() {
        ShellNavigator.reset()
    }

    @Test
    fun statusCardHasThreeStatesPlusHelping() {
        assertEquals(NearbyStatus.ONLINE, NearbyLogic.status(online = true, helpEnabled = true, nearbyPhones = 0, nearbyGateway = false))
        assertEquals(NearbyStatus.ONLINE, NearbyLogic.status(online = true, helpEnabled = false, nearbyPhones = 3, nearbyGateway = false))
        assertEquals(NearbyStatus.ONLINE_HELPING, NearbyLogic.status(online = true, helpEnabled = true, nearbyPhones = 2, nearbyGateway = false))
        assertEquals(NearbyStatus.OFFLINE_WITH_GATEWAY, NearbyLogic.status(online = false, helpEnabled = true, nearbyPhones = 2, nearbyGateway = true))
        assertEquals(NearbyStatus.OFFLINE_ALONE, NearbyLogic.status(online = false, helpEnabled = true, nearbyPhones = 2, nearbyGateway = false))
    }

    @Test
    fun accountKeysOpenProfilesAndMeshPeersOpenChats() {
        assertTrue(NearbyLogic.opensProfile("a".repeat(64)))
        assertTrue(NearbyLogic.opensProfile("A".repeat(64)))
        assertFalse(NearbyLogic.opensProfile("1a2b3c4d5e6f7a8b"))
    }

    @Test
    fun verifiedPeopleComeFirst() {
        val ordered = NearbyLogic.orderPeople(
            listOf(
                NearbyPerson("p1", "Zed", "Zed", verified = false),
                NearbyPerson("p2", "Bob", "Bob", verified = true),
                NearbyPerson("p3", "Ann", "Ann", verified = false),
                NearbyPerson("p4", "Cy", "Cy", verified = true)
            )
        )
        assertEquals(listOf("Bob", "Cy", "Ann", "Zed"), ordered.map { it.name })
    }

    @Test
    fun hubPanicGoesThroughTheSameGuardedRequestAsBefore() {
        ShellNavigator.select(Tab.NEARBY)
        ShellNavigator.drawerOpen = true
        assertFalse(ShellNavigator.panicRequested)

        triggerHubPanic()

        assertTrue(ShellNavigator.panicRequested)
        assertFalse(ShellNavigator.drawerOpen)
        assertEquals(Tab.NEARBY, ShellNavigator.tab)
    }

    @Test
    fun hubHeaderUsesTheBrandButtonTripleTapForPanic() {
        val src = File("src/main/java/com/bitchat/android/shell/NearbyHost.kt").readText()
        assertTrue(src.contains("BitChatBrandButton("))
        assertTrue(src.contains("onTripleClick = { triggerHubPanic() }"))
        // our mark, and a single tap does nothing
        assertTrue(src.contains("markContent = { AppMark("))
        assertTrue(src.contains("onClick = {},"))
        assertFalse(src.contains("onClick = onAbout"))
        // The button itself (one tap and the 300 ms triple-tap rule) is bitchat's, unchanged.
        val button = File("src/main/java/com/bitchat/android/core/ui/component/button/BitChatBrandButton.kt").readText()
        assertTrue(button.contains("if (tapCount == 3)"))
    }

    @Test
    fun theSetupScreenIsTheOnlyPlaceThatStartsThePermissionFlow() {
        val src = File("src/main/java/com/bitchat/android/shell/NearbyHost.kt").readText()
        val forbidden = listOf("RequestPermission", "requestPermissions", "Manifest.permission", "PermissionManager")
        forbidden.forEach { assertFalse("NearbyHost mentions $it", src.contains(it)) }
        assertTrue(src.contains("onTurnOn = { ShellNavigator.onNearbyOpened?.invoke() }"))
    }

    @Test
    fun nearbyScreenKeepsStatusPeopleAndHelpSwitchWithoutBoardUi() {
        val hostSrc = File("src/main/java/com/bitchat/android/shell/NearbyHost.kt").readText()
        val screenSrc = File("src/main/java/com/bitchat/android/ui/screens/nearby/NearbyScreen.kt").readText()
        assertFalse("NearbyHost must not host the board feed", hostSrc.contains("BoardService"))
        assertFalse("NearbyHost must not build AroundYouPost", hostSrc.contains("AroundYouPost"))
        assertFalse("NearbyScreen must not render AroundYouPost", screenSrc.contains("AroundYouPost"))
        assertFalse("NearbyScreen must not render AroundYouHeader", screenSrc.contains("AroundYouHeader"))
    }
}
