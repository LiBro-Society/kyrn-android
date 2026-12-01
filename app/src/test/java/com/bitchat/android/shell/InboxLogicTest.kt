package com.bitchat.android.shell

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InboxLogicTest {
    private val acct = "a".repeat(64)
    private val other = "b".repeat(64)

    private fun msg(id: String, t: Long, mine: Boolean = false, route: DmRoute = DmRoute.NOSTR, delivered: Boolean = false, relay: Boolean = false) =
        DmMessage(id, t, mine, "text-$id", route, delivered, relay)

    private fun input(key: String, account: String?, fp: String?, vararg m: DmMessage, nick: String? = null) =
        DmConversationInput(key, account, fp, nick, setOf(key), m.toList())

    // ---- merge

    @Test
    fun aBoundMeshPeerJoinsThatAccountsNostrConversation() {
        val mesh = input("meshpeer1", acct, "fp1", msg("m1", 10, route = DmRoute.MESH), msg("m2", 30, route = DmRoute.MESH), nick = "maya")
        val nostr = input("nostr_aaaa", acct, null, msg("n1", 20), msg("n2", 40))
        val merged = InboxLogic.merge(listOf(mesh, nostr))
        assertEquals(1, merged.size)
        assertEquals("acct:$acct", merged[0].id)
        assertEquals(listOf("m1", "n1", "m2", "n2"), merged[0].messages.map { it.id })
        assertEquals("maya", merged[0].nickname)
        assertTrue(merged[0].aliases.containsAll(listOf("meshpeer1", "nostr_aaaa")))
    }

    @Test
    fun anUnboundStockPeerKeepsItsOwnConversationByFingerprint() {
        val stock = input("meshpeer2", null, "FP2", msg("s1", 5, route = DmRoute.MESH), nick = "alice")
        val bound = input("nostr_bbbb", other, null, msg("n1", 6))
        val merged = InboxLogic.merge(listOf(stock, bound))
        assertEquals(2, merged.size)
        assertEquals(setOf("fp:fp2", "acct:$other"), merged.map { it.id }.toSet())
        assertEquals("alice", merged.first { it.id == "fp:fp2" }.nickname)
    }

    @Test
    fun theSameMessageOnTwoRoutesAppearsOnce() {
        val a = input("meshpeer1", acct, null, msg("same", 10, route = DmRoute.MESH))
        val b = input("nostr_aaaa", acct, null, msg("same", 10), msg("later", 20))
        val merged = InboxLogic.merge(listOf(a, b))
        assertEquals(listOf("same", "later"), merged.single().messages.map { it.id })
    }

    @Test
    fun conversationsAreOrderedNewestFirstAndEmptyOnesDropped() {
        val old = input("k1", acct, null, msg("o", 1))
        val new = input("k2", other, null, msg("n", 99))
        val empty = input("k3", "c".repeat(64), null)
        assertEquals(listOf("acct:$other", "acct:$acct"), InboxLogic.merge(listOf(old, new, empty)).map { it.id })
    }

    // ---- identity: only proof joins a mesh chat to an account

    @Test
    fun aClaimedNpubThroughFavoritesIsNotAnAccount() {
        // favorites is not an input of accountFor at all; a peer with no proof has no account
        assertEquals(null, InboxIdentity.accountFor(null, null, null, null))
    }

    @Test
    fun aPeerClaimingAFollowedNpubStaysItsOwnConversationAndIsARequest() {
        val friend = "f".repeat(64)
        val friendChat = input("nostr_ffff", friend, null, msg("n1", 10), msg("n2", 20, mine = true))
        val liar = input("meshpeerX", InboxIdentity.accountFor(null, null, null, null), "fpX", msg("x1", 30, route = DmRoute.MESH), nick = "totally-the-friend")
        val merged = InboxLogic.merge(listOf(friendChat, liar))
        assertEquals(2, merged.size)
        val liarConv = merged.first { it.id == "fp:fpx" }
        assertEquals(null, liarConv.accountPubkey)
        assertTrue(InboxLogic.isRequest(liarConv, follows = setOf(friend), accepted = emptySet()))
        assertEquals(listOf("n1", "n2"), merged.first { it.id == "acct:$friend" }.messages.map { it.id })
    }

    @Test
    fun aVerifiedBindingMerges() {
        val friend = "f".repeat(64)
        val storedProof = InboxIdentity.accountFor(null, null, null, friend.uppercase())
        assertEquals(friend, storedProof)
        val live = InboxIdentity.accountFor(null, null, friend, null)
        assertEquals(friend, live)
        val mesh = input("meshpeerY", storedProof, "fpY", msg("m1", 5, route = DmRoute.MESH))
        val nostr = input("nostr_ffff", friend, null, msg("n1", 6))
        assertEquals(1, InboxLogic.merge(listOf(mesh, nostr)).size)
    }

    @Test
    fun proofOrderIsAliasThenSignedSenderThenLiveThenStored() {
        val a = "a".repeat(64); val b = "b".repeat(64); val c = "c".repeat(64); val d = "d".repeat(64)
        assertEquals(a, InboxIdentity.accountFor(a, b, c, d))
        assertEquals(b, InboxIdentity.accountFor(null, b, c, d))
        assertEquals(c, InboxIdentity.accountFor(null, null, c, d))
        assertEquals(d, InboxIdentity.accountFor(null, null, null, d))
        assertEquals(null, InboxIdentity.accountFor("not a key", null, null, null))
    }

    // ---- request rule

    private fun conv(account: String?, vararg m: DmMessage) =
        MergedConversation(account?.let { "acct:$it" } ?: "fp:x", account, null, emptySet(), m.toList())

    @Test
    fun aStrangerWhoWroteFirstIsARequest() {
        assertTrue(InboxLogic.isRequest(conv(acct, msg("1", 1)), follows = emptySet(), accepted = emptySet()))
    }

    @Test
    fun followingTheSenderOrWritingToThemMeansInbox() {
        assertFalse(InboxLogic.isRequest(conv(acct, msg("1", 1)), follows = setOf(acct), accepted = emptySet()))
        assertFalse(InboxLogic.isRequest(conv(acct, msg("1", 1), msg("2", 2, mine = true)), emptySet(), emptySet()))
    }

    @Test
    fun acceptingMovesItToTheInbox() {
        val c = conv(acct, msg("1", 1))
        assertFalse(InboxLogic.isRequest(c, emptySet(), accepted = setOf(c.id)))
    }

    @Test
    fun anUnboundPeerWhoWroteFirstIsARequestToo() {
        assertTrue(InboxLogic.isRequest(conv(null, msg("1", 1)), setOf(acct), emptySet()))
    }

    @Test
    fun splitSeparatesInboxAndRequests() {
        val friend = conv(acct, msg("1", 1))
        val stranger = conv(other, msg("2", 2))
        val (inbox, requests) = InboxLogic.split(listOf(friend, stranger), follows = setOf(acct), accepted = emptySet())
        assertEquals(listOf(friend), inbox)
        assertEquals(listOf(stranger), requests)
    }

    // ---- status text

    @Test
    fun statusIsOneOfFiveTexts() {
        val m = msg("1", 1, mine = true)
        assertEquals(OutStatus.DELIVERED, InboxLogic.status(m.copy(delivered = true), personNearby = false, viaNearbyPhone = false, carriedByCourier = false))
        assertEquals(OutStatus.DELIVERED_NEARBY, InboxLogic.status(m.copy(delivered = true), personNearby = true, viaNearbyPhone = false, carriedByCourier = false))
        assertEquals(OutStatus.VIA_NEARBY, InboxLogic.status(m, personNearby = false, viaNearbyPhone = true, carriedByCourier = false))
        assertEquals(OutStatus.ON_ITS_WAY, InboxLogic.status(m, personNearby = false, viaNearbyPhone = false, carriedByCourier = true))
        assertEquals(OutStatus.DELIVERED, InboxLogic.status(m.copy(sentToRelay = true), false, false, false))
        assertEquals(OutStatus.WAITING, InboxLogic.status(m, false, false, false))
    }

    @Test
    fun aDeliveredMessageStaysDeliveredEvenIfAHelperWasUsed() {
        val m = msg("1", 1, mine = true, delivered = true)
        assertEquals(OutStatus.DELIVERED, InboxLogic.status(m, false, viaNearbyPhone = true, carriedByCourier = true))
    }
}
