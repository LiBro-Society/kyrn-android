package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OwnInboxListLogicTest {
    private val idA = "a".repeat(64)
    private val idB = "b".repeat(64)
    private val idC = "c".repeat(64)
    private val r1 = "wss://relay.one.example"
    private val r2 = "wss://relay.two.example"
    private val r3 = "wss://relay.three.example"

    private val builtIn = Nip17InboxRelays.OWN_INBOX_RELAYS

    private fun decide(
        made: OwnMadeList,
        inbox: List<String>,
        lookup: DmInboxLookup,
        knownSets: List<List<String>> = emptyList()
    ) = OwnInboxListLogic.decide(made, inbox, lookup, knownSets)

    @Test
    fun failedFetchPublishesNothing() {
        assertEquals(OwnInboxListLogic.Action.RETRY, decide(OwnMadeList(), listOf(r1), DmInboxLookup.Failed))
        assertEquals(OwnInboxListLogic.Action.RETRY, decide(OwnMadeList(listOf(idA), listOf(r1)), listOf(r2), DmInboxLookup.Failed))
    }

    @Test
    fun noListOnRelaysIsPublished() {
        assertEquals(OwnInboxListLogic.Action.PUBLISH, decide(OwnMadeList(), listOf(r1), DmInboxLookup.None))
        assertEquals(OwnInboxListLogic.Action.PUBLISH, decide(OwnMadeList(listOf(idA), listOf(r1)), listOf(r1), DmInboxLookup.None))
    }

    @Test
    fun appMadeListWithChangedSetIsRepublished() {
        val made = OwnMadeList(listOf(idA), listOf(r1, r2))
        val found = DmInboxLookup.Found(listOf(r1, r2), idA)
        assertEquals(OwnInboxListLogic.Action.PUBLISH, decide(made, listOf(r1, r3), found))
    }

    @Test
    fun appMadeListWithSameSetIsKept() {
        val made = OwnMadeList(listOf(idA), listOf(r1, r2))
        val found = DmInboxLookup.Found(listOf(r2, "$r1/"), idA.uppercase())
        assertEquals(OwnInboxListLogic.Action.KEEP_MADE, decide(made, listOf(r1, r2), found))
    }

    @Test
    fun olderAppMadeListStillOnRelaysIsRecognised() {
        val made = OwnMadeList(listOf(idA, idB), listOf(r3))
        assertEquals(
            OwnInboxListLogic.Action.PUBLISH,
            decide(made, listOf(r3), DmInboxLookup.Found(listOf(r1), idA))
        )
        assertEquals(
            OwnInboxListLogic.Action.KEEP_MADE,
            decide(made, listOf(r1), DmInboxLookup.Found(listOf(r1), idA))
        )
    }

    @Test
    fun foreignListIsNeverReplaced() {
        val made = OwnMadeList(listOf(idA), listOf(r1))
        assertEquals(OwnInboxListLogic.Action.FOREIGN, decide(made, listOf(r2), DmInboxLookup.Found(listOf(r1), idC)))
        assertEquals(OwnInboxListLogic.Action.FOREIGN, decide(made, listOf(r2), DmInboxLookup.Found(listOf(r1))))
        assertEquals(
            OwnInboxListLogic.Action.FOREIGN,
            decide(made, listOf(r2), DmInboxLookup.Found(listOf(r3), idC), knownSets = listOf(builtIn, listOf(r1)))
        )
    }

    private data class Case(
        val name: String,
        val made: OwnMadeList,
        val inbox: List<String>,
        val found: List<String>,
        val known: List<List<String>>,
        val want: OwnInboxListLogic.Action
    )

    @Test
    fun listWithoutStoredIdIsOursOnlyWhenItsRelaysAreAKnownSet() {
        val none = OwnMadeList()
        val other = OwnMadeList(listOf(idA), listOf(r1))
        val known = listOf(builtIn, listOf(r1, r2))
        val cases = listOf(
            Case("reinstall, built-in found, inbox unchanged", none, builtIn, builtIn.reversed(), known, OwnInboxListLogic.Action.KEEP_MADE),
            Case("reinstall, built-in found, inbox changed", none, listOf(r3), builtIn, known, OwnInboxListLogic.Action.PUBLISH),
            Case("reinstall, earlier list's set found", none, listOf(r3), listOf(r2, r1), known, OwnInboxListLogic.Action.PUBLISH),
            Case("second phone, same set as now in use", none, listOf(r3), listOf(r3), emptyList(), OwnInboxListLogic.Action.KEEP_MADE),
            Case("second phone, other stored ids", other, listOf(r3), listOf(r3), known, OwnInboxListLogic.Action.KEEP_MADE),
            Case("hand-made identical set counts as ours", none, listOf(r3), listOf(r1, r2), known, OwnInboxListLogic.Action.PUBLISH),
            Case("normalized match", none, listOf(r3), listOf("$r1/", r2.uppercase()), known, OwnInboxListLogic.Action.PUBLISH),
            Case("superset", none, listOf(r3), listOf(r1, r2, r3), known, OwnInboxListLogic.Action.FOREIGN),
            Case("superset of inbox", none, listOf(r3), listOf(r3, r1), known, OwnInboxListLogic.Action.FOREIGN),
            Case("subset", none, listOf(r3), listOf(r1), known, OwnInboxListLogic.Action.FOREIGN),
            Case("other set", none, listOf(r3), listOf("wss://relay.four.example"), known, OwnInboxListLogic.Action.FOREIGN),
            Case("empty", none, listOf(r3), emptyList(), known + listOf(emptyList()), OwnInboxListLogic.Action.FOREIGN),
            Case("only bad urls", none, listOf(r3), listOf("http://x.example", "ws://y.example"), known, OwnInboxListLogic.Action.FOREIGN)
        )
        cases.forEach { c ->
            assertEquals(c.name, c.want, decide(c.made, c.inbox, DmInboxLookup.Found(c.found, idC), c.known))
        }
    }

    @Test
    fun listWithMoreOrUnusableRelaysIsNotAnExactMatch() {
        val cut = DmInboxLookup.Found(builtIn, idC, complete = false)
        assertEquals(OwnInboxListLogic.Action.FOREIGN, decide(OwnMadeList(), builtIn, cut, listOf(builtIn)))
        assertEquals(OwnInboxListLogic.Action.FOREIGN, decide(OwnMadeList(), listOf(r1), cut, listOf(builtIn)))
        assertEquals(OwnInboxListLogic.Action.PUBLISH, decide(OwnMadeList(listOf(idC), builtIn), listOf(r1), cut))
    }

    @Test
    fun keepsEveryRelayOnlyWhenNothingIsDroppedOrCut() {
        fun tags(vararg urls: String) = listOf(listOf("alt", "x")) + urls.map { listOf("relay", it) }
        assertTrue(Nip17InboxRelays.keepsEveryRelay(tags(r1, r2)))
        assertTrue(Nip17InboxRelays.keepsEveryRelay(tags(r1, "$r1/", r2, r3)))
        assertTrue(Nip17InboxRelays.keepsEveryRelay(listOf(listOf("relay"))))
        assertTrue(Nip17InboxRelays.keepsEveryRelay(null))
        assertFalse(Nip17InboxRelays.keepsEveryRelay(tags(r1, r2, r3, "wss://relay.four.example")))
        assertFalse(Nip17InboxRelays.keepsEveryRelay(tags(r1, "http://bad.example")))
        assertFalse(Nip17InboxRelays.keepsEveryRelay(tags(r1, "wss://10.0.0.1")))
        assertFalse(Nip17InboxRelays.keepsEveryRelay(List(Nip17InboxRelays.MAX_TAGS_SCANNED + 1) { listOf("relay", r1) }))
    }

    @Test
    fun relayMatchNeedsAnEventId() {
        assertEquals(
            OwnInboxListLogic.Action.FOREIGN,
            decide(OwnMadeList(), builtIn, DmInboxLookup.Found(builtIn), listOf(builtIn))
        )
    }

    @Test
    fun failedAndNoneAreUnchangedByKnownSets() {
        val known = listOf(builtIn, listOf(r1))
        assertEquals(OwnInboxListLogic.Action.RETRY, decide(OwnMadeList(), builtIn, DmInboxLookup.Failed, known))
        assertEquals(OwnInboxListLogic.Action.PUBLISH, decide(OwnMadeList(), builtIn, DmInboxLookup.None, known))
    }

    @Test
    fun recognisedListIsStoredAsMadeAndFollowedAfterwards() {
        val book = DmRecipientBook().withOwnListForeign(listOf(r3)).withOwnListMade(idC, builtIn)
        assertEquals(listOf(idC), book.ownMadeIds)
        assertEquals(emptyList<String>(), book.ownExtraRelays)
        assertTrue(OwnInboxListLogic.needsUpdate(book.ownMade, listOf(r1)))
        assertFalse(OwnInboxListLogic.needsUpdate(book.ownMade, builtIn))
    }

    @Test
    fun needsUpdateOnlyForAppMadeListWithOtherRelays() {
        assertFalse(OwnInboxListLogic.needsUpdate(OwnMadeList(), listOf(r1)))
        assertFalse(OwnInboxListLogic.needsUpdate(OwnMadeList(listOf(idA), listOf(r1, r2)), listOf(r2, r1)))
        assertTrue(OwnInboxListLogic.needsUpdate(OwnMadeList(listOf(idA), listOf(r1, r2)), listOf(r1, r3)))
        assertTrue(OwnInboxListLogic.needsUpdate(OwnMadeList(listOf(idA), listOf(r1)), listOf(r1, r2)))
    }

    @Test
    fun bookKeepsMadeIdsNewestLastAndCapped() {
        var book = DmRecipientBook(ownExtraRelays = listOf(r3))
        book = book.withOwnListMade(idA, listOf(r1))
        assertTrue(book.ownListDone)
        assertEquals(emptyList<String>(), book.ownExtraRelays)
        assertEquals(listOf(idA), book.ownMadeIds)
        assertEquals(listOf(r1), book.ownMadeRelays)

        book = book.withOwnListMade(idB.uppercase(), listOf(r2, "$r2/", "http://bad.example"))
        assertEquals(listOf(idA, idB), book.ownMadeIds)
        assertEquals(listOf(r2), book.ownMadeRelays)

        book = book.withOwnListMade(idA, listOf(r1))
        assertEquals(listOf(idB, idA), book.ownMadeIds)

        (1..9).forEach { n -> book = book.withOwnListMade(n.toString().repeat(64), listOf(r1)) }
        assertEquals(DmRecipientBook.MAX_MADE_IDS, book.ownMadeIds.size)
        assertEquals("9".repeat(64), book.ownMadeIds.last())
    }

    @Test
    fun badIdIsNotStored() {
        val book = DmRecipientBook().withOwnListMade("not-an-id", listOf(r1))
        assertEquals(DmRecipientBook(), book)
    }

    @Test
    fun foreignClearsMade() {
        val book = DmRecipientBook().withOwnListMade(idA, listOf(r1)).withOwnListForeign(listOf(r2))
        assertTrue(book.ownListDone)
        assertEquals(listOf(r2), book.ownExtraRelays)
        assertEquals(OwnMadeList(), book.ownMade)
    }

    @Test
    fun madeListSurvivesJsonRoundTrip() {
        val book = DmRecipientBook().withOwnListMade(idA, listOf(r1)).withOwnListMade(idB, listOf(r1, r2))
        assertEquals(book, DmRecipientBook.fromJson(book.toJson()))
    }

    @Test
    fun badMadeFieldsAreSkippedAndTheRestKept() {
        val json = "{\"own\":true,\"ownExtra\":[\"$r3\"],\"ownMade\":5,\"ownMadeRelays\":[\"$r1\"]}"
        val book = DmRecipientBook.fromJson(json)
        assertTrue(book.ownListDone)
        assertEquals(listOf(r3), book.ownExtraRelays)
        assertEquals(OwnMadeList(), book.ownMade)

        val mixed = "{\"ownMade\":[\"$idA\",7,\"zz\",\"${idB.uppercase()}\"],\"ownMadeRelays\":[\"$r1\",\"ws://x.example\",3]}"
        val read = DmRecipientBook.fromJson(mixed)
        assertEquals(listOf(idA, idB), read.ownMadeIds)
        assertEquals(listOf(r1), read.ownMadeRelays)
    }
}
