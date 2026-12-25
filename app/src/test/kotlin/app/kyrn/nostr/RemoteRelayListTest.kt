package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

private const val NOW = 1_800_000_000L
private const val MIN = 1_796_860_800L

class RemoteRelayListTest {
    private val signer = NostrIdentity.generate()
    private val stranger = NostrIdentity.generate()

    private fun relayTags(): List<List<String>> = listOf(
        listOf("relay", "wss://relay.kyrn.app", "pool"),
        listOf("relay", "wss://relay.primal.net", "pool"),
        listOf("relay", "wss://nos.lol", "pool"),
        listOf("relay", "wss://relay.primal.net", "inbox"),
        listOf("relay", "wss://nos.lol", "inbox")
    )

    private fun goodTags(): List<List<String>> = listOf(
        listOf("d", "relay-pool-v1"),
        listOf("v", "1")
    ) + relayTags()

    private fun tagsFor(pool: List<String>, inbox: List<String>): List<List<String>> =
        listOf(listOf("d", "relay-pool-v1"), listOf("v", "1")) +
            pool.map { listOf("relay", it, "pool") } +
            inbox.map { listOf("relay", it, "inbox") }

    private fun event(
        tags: List<List<String>> = goodTags(),
        kind: Int = 30078,
        createdAt: Int = NOW.toInt(),
        id: NostrIdentity = signer,
        content: String = ""
    ): NostrEvent = NostrEvent(
        pubkey = id.publicKeyHex,
        createdAt = createdAt,
        kind = kind,
        tags = tags,
        content = content
    ).sign(id.privateKeyHex)

    private fun parse(
        ev: NostrEvent,
        pinned: List<String> = listOf(signer.publicKeyHex),
        now: Long = NOW
    ): RemoteRelayList.Result = RemoteRelayList.parse(ev, pinned, now, MIN)

    private fun parseJson(json: String): RemoteRelayList.Result =
        RemoteRelayList.parse(json, listOf(signer.publicKeyHex), NOW, MIN)

    private fun reason(r: RemoteRelayList.Result): RemoteRelayList.Reason {
        assertTrue(r is RemoteRelayList.Result.Rejected)
        return (r as RemoteRelayList.Result.Rejected).reason
    }

    private fun asAccepted(r: RemoteRelayList.Result): RemoteRelayList.Result.Accepted {
        assertTrue(r is RemoteRelayList.Result.Accepted)
        return r as RemoteRelayList.Result.Accepted
    }

    private fun assertBadPoolUrl(url: String) {
        val tags = tagsFor(
            listOf("wss://relay.kyrn.app", "wss://relay.primal.net", url),
            listOf("wss://relay.primal.net", "wss://nos.lol")
        )
        assertEquals(RemoteRelayList.Reason.BAD_URL, reason(parse(event(tags = tags))))
    }

    private fun accepted(createdAt: Long, id: String = "a".repeat(64)) = RemoteRelayList.Result.Accepted(
        pool = listOf("wss://relay.kyrn.app", "wss://relay.primal.net", "wss://nos.lol"),
        inbox = listOf("wss://relay.primal.net", "wss://nos.lol"),
        createdAt = createdAt,
        eventId = id
    )

    @Test
    fun goodEventIsAccepted() {
        val ev = event()
        val ok = asAccepted(parse(ev))
        assertEquals(listOf("wss://relay.kyrn.app", "wss://relay.primal.net", "wss://nos.lol"), ok.pool)
        assertEquals(listOf("wss://relay.primal.net", "wss://nos.lol"), ok.inbox)
        assertEquals(NOW, ok.createdAt)
        assertEquals(ev.id, ok.eventId)
    }

    @Test
    fun goodEventIsAcceptedThroughJson() {
        val ev = event()
        val ok = asAccepted(parseJson(RemoteRelayList.toJson(ev)))
        assertEquals(listOf("wss://relay.kyrn.app", "wss://relay.primal.net", "wss://nos.lol"), ok.pool)
        assertEquals(listOf("wss://relay.primal.net", "wss://nos.lol"), ok.inbox)
        assertEquals(NOW, ok.createdAt)
        assertEquals(ev.id, ok.eventId)
    }

    @Test
    fun uppercaseTrailingSlashUrlIsNormalizedAndAccepted() {
        val ev = event(
            tags = tagsFor(
                listOf("wss://relay.kyrn.app", "WSS://Relay.Nostr.NET/", "wss://nos.lol"),
                listOf("wss://relay.primal.net", "wss://nos.lol")
            )
        )
        val ok = asAccepted(parse(ev))
        assertEquals(listOf("wss://relay.kyrn.app", "wss://relay.nostr.net", "wss://nos.lol"), ok.pool)
    }

    @Test
    fun unknownTagsAndContentAreIgnored() {
        asAccepted(parse(event(tags = goodTags() + listOf(listOf("x", "y"), listOf("alt", "something")))))
        asAccepted(parse(event(content = "hello")))
    }

    @Test
    fun noPinnedKeyIsRejected() {
        assertEquals(RemoteRelayList.Reason.NO_PINNED_KEY, reason(parse(event(), pinned = emptyList())))
        assertEquals(RemoteRelayList.Reason.NO_PINNED_KEY, reason(parse(event(), pinned = listOf("nothex"))))
    }

    @Test
    fun unpinnedAuthorIsRejected() {
        val ev = event(id = stranger)
        assertEquals(
            RemoteRelayList.Reason.UNPINNED_AUTHOR,
            reason(parse(ev, pinned = listOf(signer.publicKeyHex)))
        )
    }

    @Test
    fun wrongKindIsRejected() {
        assertEquals(RemoteRelayList.Reason.WRONG_KIND, reason(parse(event(kind = 30079))))
        assertEquals(RemoteRelayList.Reason.WRONG_KIND, reason(parse(event(kind = 1))))
    }

    @Test
    fun badDTagIsRejected() {
        val rest = relayTags()
        assertEquals(
            RemoteRelayList.Reason.BAD_D_TAG,
            reason(parse(event(tags = listOf(listOf("v", "1")) + rest)))
        )
        assertEquals(
            RemoteRelayList.Reason.BAD_D_TAG,
            reason(parse(event(tags = listOf(listOf("d", "relay-pool-v2"), listOf("v", "1")) + rest)))
        )
        assertEquals(
            RemoteRelayList.Reason.BAD_D_TAG,
            reason(parse(event(tags = listOf(listOf("d", "relay-pool-v1"), listOf("d", "relay-pool-v1"), listOf("v", "1")) + rest)))
        )
        assertEquals(
            RemoteRelayList.Reason.BAD_D_TAG,
            reason(parse(event(tags = listOf(listOf("d", "relay-pool-v1", "x"), listOf("v", "1")) + rest)))
        )
    }

    @Test
    fun badVersionIsRejected() {
        val rest = relayTags()
        val d = listOf("d", "relay-pool-v1")
        assertEquals(
            RemoteRelayList.Reason.BAD_VERSION,
            reason(parse(event(tags = listOf(listOf("d", "relay-pool-v1")) + rest)))
        )
        assertEquals(
            RemoteRelayList.Reason.BAD_VERSION,
            reason(parse(event(tags = listOf(d, listOf("v", "2")) + rest)))
        )
        assertEquals(
            RemoteRelayList.Reason.BAD_VERSION,
            reason(parse(event(tags = listOf(d, listOf("v", "1"), listOf("v", "1")) + rest)))
        )
        assertEquals(
            RemoteRelayList.Reason.BAD_VERSION,
            reason(parse(event(tags = listOf(d, listOf("v", "")) + rest)))
        )
    }

    @Test
    fun tooOldIsRejectedAndTheCutoffIsAccepted() {
        assertEquals(RemoteRelayList.Reason.TOO_OLD, reason(parse(event(createdAt = (MIN - 1).toInt()))))
        assertEquals(MIN, asAccepted(parse(event(createdAt = MIN.toInt()))).createdAt)
    }

    @Test
    fun inFutureIsRejectedAndTheSkewLimitIsAccepted() {
        assertEquals(
            RemoteRelayList.Reason.IN_FUTURE,
            reason(parse(event(createdAt = (NOW + 15 * 60 + 1).toInt())))
        )
        assertEquals(NOW + 15 * 60, asAccepted(parse(event(createdAt = (NOW + 15 * 60).toInt()))).createdAt)
    }

    @Test
    fun badRelayTagIsRejected() {
        assertEquals(
            RemoteRelayList.Reason.BAD_RELAY_TAG,
            reason(parse(event(tags = goodTags() + listOf(listOf("relay", "wss://nostr.mom")))))
        )
        assertEquals(
            RemoteRelayList.Reason.BAD_RELAY_TAG,
            reason(parse(event(tags = goodTags() + listOf(listOf("relay", "wss://nostr.mom", "pool", "x")))))
        )
        assertEquals(
            RemoteRelayList.Reason.BAD_RELAY_TAG,
            reason(parse(event(tags = goodTags() + listOf(listOf("relay", "wss://nostr.mom", "read")))))
        )
        assertEquals(
            RemoteRelayList.Reason.BAD_RELAY_TAG,
            reason(parse(event(tags = goodTags() + listOf(listOf("relay", "wss://nostr.mom", "POOL")))))
        )
    }

    @Test
    fun badUrlWsIsRejected() = assertBadPoolUrl("ws://nostr.mom")

    @Test
    fun badUrlHttpsIsRejected() = assertBadPoolUrl("https://nostr.mom")

    @Test
    fun badUrlLocalhostIsRejected() = assertBadPoolUrl("wss://localhost")

    @Test
    fun badUrlLocalSuffixIsRejected() = assertBadPoolUrl("wss://foo.local")

    @Test
    fun badUrlOnionIsRejected() = assertBadPoolUrl("wss://abc.onion")

    @Test
    fun badUrlLocalhostSubdomainIsRejected() = assertBadPoolUrl("wss://x.localhost")

    @Test
    fun badUrlIpv4LoopbackIsRejected() = assertBadPoolUrl("wss://127.0.0.1")

    @Test
    fun badUrlIpv6IsRejected() = assertBadPoolUrl("wss://[::1]")

    @Test
    fun badUrlUserinfoIsRejected() = assertBadPoolUrl("wss://user@nostr.mom")

    @Test
    fun badUrlQueryIsRejected() = assertBadPoolUrl("wss://nostr.mom?x=1")

    @Test
    fun badUrlFragmentIsRejected() = assertBadPoolUrl("wss://nostr.mom#f")

    @Test
    fun badUrlPortZeroIsRejected() = assertBadPoolUrl("wss://nostr.mom:0")

    @Test
    fun badUrlPortTooLargeIsRejected() = assertBadPoolUrl("wss://nostr.mom:70000")

    @Test
    fun badUrlWithoutDotIsRejected() = assertBadPoolUrl("wss://nomdot")

    @Test
    fun badUrlPrivateIpv4IsRejected() = assertBadPoolUrl("wss://10.0.0.1:443")

    @Test
    fun badUrlNumericTldIsRejected() = assertBadPoolUrl("wss://a.123")

    @Test
    fun badUrlTooLongIsRejected() = assertBadPoolUrl("wss://" + "a".repeat(200) + ".com")

    @Test
    fun badUrlEmptyIsRejected() = assertBadPoolUrl("")

    @Test
    fun duplicatePoolUrlIsRejected() {
        assertEquals(
            RemoteRelayList.Reason.DUPLICATE_RELAY,
            reason(parse(event(tags = goodTags() + listOf(listOf("relay", "wss://relay.kyrn.app", "pool")))))
        )
    }

    @Test
    fun duplicatePoolUrlAfterNormalizationIsRejected() {
        assertEquals(
            RemoteRelayList.Reason.DUPLICATE_RELAY,
            reason(parse(event(tags = goodTags() + listOf(listOf("relay", "WSS://NOS.LOL/", "pool")))))
        )
    }

    @Test
    fun duplicateInboxUrlIsRejected() {
        assertEquals(
            RemoteRelayList.Reason.DUPLICATE_RELAY,
            reason(parse(event(tags = goodTags() + listOf(listOf("relay", "wss://relay.primal.net", "inbox")))))
        )
    }

    @Test
    fun poolCountOutOfRangeIsRejectedAndTwelveIsAccepted() {
        val inbox = listOf("wss://relay.primal.net", "wss://nos.lol")
        val two = listOf("wss://relay.kyrn.app", "wss://relay.primal.net")
        val thirteen = (1..13).map { "wss://r${it}.example.com" }
        val twelve = (1..12).map { "wss://r${it}.example.com" }
        assertEquals(RemoteRelayList.Reason.POOL_COUNT, reason(parse(event(tags = tagsFor(two, inbox)))))
        assertEquals(RemoteRelayList.Reason.POOL_COUNT, reason(parse(event(tags = tagsFor(thirteen, inbox)))))
        assertEquals(
            RemoteRelayList.Reason.POOL_COUNT,
            reason(parse(event(tags = tagsFor(emptyList(), inbox))))
        )
        assertEquals(12, asAccepted(parse(event(tags = tagsFor(twelve, inbox)))).pool.size)
    }

    @Test
    fun inboxCountOutOfRangeIsRejectedAndThreeIsAccepted() {
        val pool = listOf("wss://relay.kyrn.app", "wss://relay.primal.net", "wss://nos.lol")
        val four = listOf("wss://relay.primal.net", "wss://nos.lol", "wss://relay.damus.io", "wss://relay.nostr.net")
        val three = listOf("wss://relay.primal.net", "wss://nos.lol", "wss://relay.damus.io")
        assertEquals(RemoteRelayList.Reason.INBOX_COUNT, reason(parse(event(tags = tagsFor(pool, emptyList())))))
        assertEquals(RemoteRelayList.Reason.INBOX_COUNT, reason(parse(event(tags = tagsFor(pool, four)))))
        assertEquals(3, asAccepted(parse(event(tags = tagsFor(pool, three)))).inbox.size)
    }

    @Test
    fun tooManyTagsIsRejectedAndFortyIsAccepted() {
        val extra34 = (1..34).map { listOf("x", "y") }
        val extra33 = (1..33).map { listOf("x", "y") }
        assertEquals(RemoteRelayList.Reason.TOO_MANY_TAGS, reason(parse(event(tags = goodTags() + extra34))))
        asAccepted(parse(event(tags = goodTags() + extra33)))
    }

    @Test
    fun tooLargeContentIsRejected() {
        val ev = event(content = "a".repeat(17 * 1024))
        assertEquals(RemoteRelayList.Reason.TOO_LARGE, reason(parse(ev)))
    }

    @Test
    fun wrongIdIsRejected() {
        val ev = event()
        val json = RemoteRelayList.toJson(ev)
        val mutated = json.replace(ev.id, "0".repeat(64))
        assertTrue(mutated != json)
        assertEquals(RemoteRelayList.Reason.BAD_ID, reason(parseJson(mutated)))
    }

    @Test
    fun changedCreatedAtWithoutResigningIsBadId() {
        val ev = event()
        val json = RemoteRelayList.toJson(ev)
        val mutated = json.replace("\"created_at\":$NOW", "\"created_at\":${NOW + 1}")
        assertTrue(mutated != json)
        assertEquals(RemoteRelayList.Reason.BAD_ID, reason(parseJson(mutated)))
    }

    @Test
    fun badSignatureIsRejected() {
        val ev = event()
        val json = RemoteRelayList.toJson(ev)
        val sig = ev.sig ?: error("event is not signed")
        val first = if (sig[0] == '0') "1" else "0"
        val mutated = json.replace(sig, first + sig.substring(1))
        assertTrue(mutated != json)
        assertEquals(RemoteRelayList.Reason.BAD_SIGNATURE, reason(parseJson(mutated)))
    }

    @Test
    fun malformedJsonIsNotJson() {
        assertEquals(RemoteRelayList.Reason.NOT_JSON, reason(parseJson("not json")))
        assertEquals(RemoteRelayList.Reason.NOT_JSON, reason(parseJson("")))
        assertEquals(RemoteRelayList.Reason.NOT_JSON, reason(parseJson(RemoteRelayList.toJson(event()) + "x")))
        assertEquals(RemoteRelayList.Reason.NOT_JSON, reason(parseJson("[1,2]")))
    }

    @Test
    fun badFieldTypesAreBadFields() {
        val ev = event()
        val json = RemoteRelayList.toJson(ev)

        val kindAsString = json.replace("\"kind\":30078", "\"kind\":\"30078\"")
        assertTrue(kindAsString != json)
        assertEquals(RemoteRelayList.Reason.BAD_FIELDS, reason(parseJson(kindAsString)))

        val createdAtFloat = json.replace("\"created_at\":$NOW", "\"created_at\":1.8E9")
        assertTrue(createdAtFloat != json)
        assertEquals(RemoteRelayList.Reason.BAD_FIELDS, reason(parseJson(createdAtFloat)))

        val numberInTag = json.replace("\"v\",\"1\"", "\"v\",1")
        assertTrue(numberInTag != json)
        assertEquals(RemoteRelayList.Reason.BAD_FIELDS, reason(parseJson(numberInTag)))

        val obj = com.google.gson.JsonParser.parseString(json).asJsonObject
        obj.remove("sig")
        val noSig = obj.toString()
        assertTrue(noSig != json)
        assertEquals(RemoteRelayList.Reason.BAD_FIELDS, reason(parseJson(noSig)))

        val upperId = json.replace(ev.id, ev.id.uppercase())
        assertTrue(upperId != json)
        assertEquals(RemoteRelayList.Reason.BAD_FIELDS, reason(parseJson(upperId)))
    }

    @Test
    fun shouldReplaceOnlyForStrictlyNewerList() {
        assertTrue(RemoteRelayList.shouldReplace(null, accepted(NOW)))
        assertTrue(RemoteRelayList.shouldReplace(accepted(NOW), accepted(NOW + 1)))
        assertFalse(RemoteRelayList.shouldReplace(accepted(NOW), accepted(NOW)))
        assertFalse(RemoteRelayList.shouldReplace(accepted(NOW, "a".repeat(64)), accepted(NOW, "b".repeat(64))))
        assertFalse(RemoteRelayList.shouldReplace(accepted(NOW), accepted(NOW - 1)))
    }

    @Test
    fun normalizeListRelayUrlKeepsValidUrls() {
        assertEquals("wss://relay.damus.io", RemoteRelayList.normalizeListRelayUrl("wss://relay.damus.io/"))
        assertEquals("wss://relay.example.com:7777", RemoteRelayList.normalizeListRelayUrl("wss://relay.example.com:7777"))
        assertEquals("wss://relay.example.com/inbox", RemoteRelayList.normalizeListRelayUrl("wss://relay.example.com/inbox"))
    }

    @Test
    fun normalizeListRelayUrlRejectsBlockedHosts() {
        val blocked = listOf(
            "ws://nostr.mom",
            "https://nostr.mom",
            "wss://localhost",
            "wss://foo.local",
            "wss://abc.onion",
            "wss://x.localhost",
            "wss://127.0.0.1",
            "wss://[::1]",
            "wss://user@nostr.mom",
            "wss://nostr.mom?x=1",
            "wss://nostr.mom#f",
            "wss://nostr.mom:0",
            "wss://nostr.mom:70000",
            "wss://nomdot",
            "wss://10.0.0.1:443",
            "wss://a.123",
            "wss://" + "a".repeat(200) + ".com",
            ""
        )
        for (url in blocked) {
            assertNull(url, RemoteRelayList.normalizeListRelayUrl(url))
        }
    }
}
