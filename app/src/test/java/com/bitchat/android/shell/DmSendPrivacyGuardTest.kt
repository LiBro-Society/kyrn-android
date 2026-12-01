package com.bitchat.android.shell

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Regression guard preventing private DMs from falling back to public mesh or board posts.
 * Verifies that:
 * 1. No shell file calls ChatViewModel.sendMessage(...) (which falls back to public mesh).
 * 2. ChatViewModel.sendDirectMessage(...) contains no public mesh, geohash, or command broadcast path.
 */
class DmSendPrivacyGuardTest {
    private fun appMainJavaRoot(): File {
        val candidates = listOf(
            File("src/main/java/com/bitchat/android"),
            File("app/src/main/java/com/bitchat/android")
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate app main java root from ${File("").absolutePath}")
    }

    @Test
    fun shellNeverCallsPublicFallbackSendMessage() {
        val shellDir = File(appMainJavaRoot(), "shell")
        assertTrue("shell directory must exist", shellDir.isDirectory)
        val offenders = mutableListOf<String>()
        shellDir.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            file.readLines().forEachIndexed { idx, line ->
                val trimmed = line.trim()
                if (!trimmed.startsWith("//") && !trimmed.startsWith("*") &&
                    Regex("""\b(vm|chatViewModel|viewModel)\.sendMessage\s*\(""").containsMatchIn(trimmed)
                ) {
                    offenders += "${file.name}:${idx + 1}: $trimmed"
                }
            }
        }
        assertTrue("Found forbidden sendMessage() calls in shell/: $offenders", offenders.isEmpty())
    }

    @Test
    fun sendDirectMessageHasNoPublicFallback() {
        val vmFile = File(appMainJavaRoot(), "ui/ChatViewModel.kt")
        assertTrue("ChatViewModel.kt must exist", vmFile.isFile)
        val src = vmFile.readText()
        val start = src.indexOf("fun sendDirectMessage(")
        assertTrue("sendDirectMessage must exist in ChatViewModel.kt", start >= 0)
        val end = src.indexOf("fun sendMessage(", start)
        assertTrue("sendMessage must follow sendDirectMessage in ChatViewModel.kt", end > start)
        val body = src.substring(start, end)
        assertFalse("sendDirectMessage must not call mesh.sendMessage", body.contains("mesh.sendMessage"))
        assertFalse("sendDirectMessage must not call sendGeohashMessage", body.contains("sendGeohashMessage"))
        assertFalse("sendDirectMessage must not call processCommand", body.contains("processCommand"))
        assertFalse("sendDirectMessage must not touch BoardService", body.contains("BoardService"))
        assertFalse("sendDirectMessage must not touch NearbyFeedService", body.contains("NearbyFeedService"))
        assertTrue("sendDirectMessage must route via sendPrivate", body.contains("router.sendPrivate("))
    }

    @Test
    fun homeHostAndMergeNeverReadPrivateChats() {
        val files = listOf(
            File(appMainJavaRoot(), "shell/HomeHost.kt"),
            File(appMainJavaRoot(), "feed/HomeFeedMerge.kt")
        )
        val forbidden = listOf(
            "PrivateChatManager",
            "privateChats",
            "AppStateStore",
            "ConversationRepository",
            "NostrDirectMessageHandler",
            "unreadPrivateMessageCounts",
            "sendDirectMessage"
        )
        files.forEach { file ->
            assertTrue("${file.name} must exist", file.isFile)
            val src = file.readText()
            forbidden.forEach { token ->
                assertFalse("${file.name} must never reference $token", src.contains(token))
            }
        }
    }

    @Test
    fun messagingHostsNeverWritesToBoard() {
        val file = File(appMainJavaRoot(), "shell/MessagingHosts.kt")
        assertTrue("MessagingHosts.kt must exist", file.isFile)
        val src = file.readText()
        assertFalse("MessagingHosts.kt must never reference BoardService", src.contains("BoardService"))
        assertFalse("MessagingHosts.kt must never reference NearbyFeedService", src.contains("NearbyFeedService"))
    }

    @Test
    fun composeHostBoardMirrorOnlyForGuardedPublicRootPosts() {
        val file = File(appMainJavaRoot(), "shell/ComposeHost.kt")
        assertTrue("ComposeHost.kt must exist", file.isFile)
        val src = file.readText()
        assertTrue("ComposeHost must gate board mirror on ComposeLogic.shouldAlsoPostToBoard", src.contains("ComposeLogic.shouldAlsoPostToBoard("))
        assertTrue("ComposeHost must broadcast signed nearby posts via NearbyFeedService", src.contains("NearbyFeedService.tryGetShared()?.broadcastEvent("))
        assertTrue("ComposeHost must keep secret-key public input guard", src.contains("FeedKeys.guardPublicInput("))
    }

    @Test
    fun nearbyFeedServiceIsIsolatedFromPrivateMessagesAndOnlyAcceptsKind1() {
        val file = File(appMainJavaRoot(), "feed/NearbyFeedService.kt")
        assertTrue("NearbyFeedService.kt must exist", file.isFile)
        val src = file.readText()
        assertTrue("NearbyFeedService must restrict to NostrKind.TEXT_NOTE", src.contains("NostrKind.TEXT_NOTE"))
        val forbidden = listOf(
            "PrivateChatManager",
            "privateChats",
            "ConversationRepository",
            "NostrDirectMessageHandler",
            "sendDirectMessage",
            "GIFT_WRAP",
            "DIRECT_MESSAGE"
        )
        forbidden.forEach { token ->
            assertFalse("NearbyFeedService.kt must never reference $token", src.contains(token))
        }
    }

    @Test
    fun threadHostNeverTouchesBoardServiceOrPrivateChats() {
        val file = File(appMainJavaRoot(), "shell/ThreadHost.kt")
        assertTrue("ThreadHost.kt must exist", file.isFile)
        val src = file.readText()
        val forbidden = listOf(
            "BoardService",
            "PrivateChatManager",
            "privateChats",
            "ConversationRepository",
            "NostrDirectMessageHandler",
            "sendDirectMessage"
        )
        forbidden.forEach { token ->
            assertFalse("ThreadHost.kt must never reference $token", src.contains(token))
        }
    }
}
