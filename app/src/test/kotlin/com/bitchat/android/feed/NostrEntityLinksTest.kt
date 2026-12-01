package com.bitchat.android.feed

import com.bitchat.android.nostr.Bech32
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.hexToByteArray
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.ByteArrayOutputStream

class NostrEntityLinksTest {
    private val eventIdA = "11".repeat(32)
    private val eventIdB = "22".repeat(32)
    private val pubkeyA = "aa".repeat(32)
    private val pubkeyB = "bb".repeat(32)

    private fun tlv(vararg entries: Pair<Int, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        for ((type, value) in entries) {
            out.write(type and 0xFF)
            out.write(value.size and 0xFF)
            out.write(value)
        }
        return out.toByteArray()
    }

    private fun int32Be(value: Int): ByteArray = byteArrayOf(
        ((value ushr 24) and 0xFF).toByte(),
        ((value ushr 16) and 0xFF).toByte(),
        ((value ushr 8) and 0xFF).toByte(),
        (value and 0xFF).toByte()
    )

    private fun encodeNevent(
        idHex: String,
        relays: List<String> = emptyList(),
        authorHex: String? = null,
        kind: Int? = null
    ): String {
        val entries = mutableListOf<Pair<Int, ByteArray>>()
        entries += 0 to idHex.hexToByteArray()
        relays.forEach { entries += 1 to it.toByteArray(Charsets.UTF_8) }
        authorHex?.let { entries += 2 to it.hexToByteArray() }
        kind?.let { entries += 3 to int32Be(it) }
        return Bech32.encode("nevent", tlv(*entries.toTypedArray()))
    }

    private fun encodeNprofile(pubkeyHex: String, relays: List<String> = emptyList()): String {
        val entries = mutableListOf<Pair<Int, ByteArray>>()
        entries += 0 to pubkeyHex.hexToByteArray()
        relays.forEach { entries += 1 to it.toByteArray(Charsets.UTF_8) }
        return Bech32.encode("nprofile", tlv(*entries.toTypedArray()))
    }

    @Test
    fun decodesNoteAndNpub() {
        val note = FeedKeys.noteIdOf(eventIdA)
        val npub = FeedKeys.npubOf(pubkeyA)

        assertEquals(NostrEntity.Note(eventIdA), NostrEntityLinks.decode("nostr:$note"))
        assertEquals(NostrEntity.Note(eventIdA), NostrEntityLinks.decode(note.uppercase()))
        assertEquals(NostrEntity.Pubkey(pubkeyA), NostrEntityLinks.decode("NOSTR:$npub"))
    }

    @Test
    fun decodesNeventAndNprofileTlv() {
        val nevent = encodeNevent(
            idHex = eventIdA,
            relays = listOf("wss://relay.example"),
            authorHex = pubkeyA,
            kind = NostrKind.TEXT_NOTE
        )
        val decodedEvent = NostrEntityLinks.decode("nostr:$nevent")
        assertEquals(
            NostrEntity.Event(
                eventIdHex = eventIdA,
                relays = listOf("wss://relay.example"),
                authorHex = pubkeyA,
                kind = NostrKind.TEXT_NOTE
            ),
            decodedEvent
        )

        val nprofile = encodeNprofile(pubkeyB, listOf("wss://relay.one", "wss://relay.two"))
        val decodedProfile = NostrEntityLinks.decode("nostr:$nprofile")
        assertEquals(
            NostrEntity.Profile(
                pubkeyHex = pubkeyB,
                relays = listOf("wss://relay.one", "wss://relay.two")
            ),
            decodedProfile
        )
    }

    @Test
    fun rejectsMalformedMixedCaseAndTruncatedEntities() {
        val validNote = FeedKeys.noteIdOf(eventIdA)
        val mixedCase = validNote.take(8).uppercase() + validNote.drop(8).lowercase()
        assertNull(NostrEntityLinks.decode("nostr:$mixedCase"))
        assertNull(NostrEntityLinks.decode("nostr:${validNote.dropLast(1)}0"))
        assertNull(NostrEntityLinks.decode("nostr:nsec1notallowed"))

        // Truncated TLV (declares 32 bytes, supplies only 4)
        val badTlv = byteArrayOf(0, 32, 1, 2, 3, 4)
        val badNevent = Bech32.encode("nevent", badTlv)
        assertNull(NostrEntityLinks.decode("nostr:$badNevent"))

        // Missing required type-0 special entry
        val noIdNevent = Bech32.encode("nevent", tlv(1 to "wss://relay.example".toByteArray()))
        assertNull(NostrEntityLinks.decode("nostr:$noIdNevent"))
    }

    @Test
    fun extractsFirstQuotedEventIdFromTextOrQTag() {
        val neventA = encodeNevent(eventIdA, kind = NostrKind.TEXT_NOTE)
        val noteB = FeedKeys.noteIdOf(eventIdB)

        assertEquals(
            eventIdA,
            NostrEntityLinks.extractQuotedEventId("look at this nostr:$neventA and nostr:$noteB")
        )
        // Non-text-note kind in nevent is skipped in favor of valid text note
        val longForm = encodeNevent(eventIdA, kind = 30023)
        assertEquals(
            eventIdB,
            NostrEntityLinks.extractQuotedEventId("article nostr:$longForm and note nostr:$noteB")
        )
        // Falls back to valid q tag when text has no inline quote URI
        assertEquals(
            eventIdB,
            NostrEntityLinks.extractQuotedEventId(
                text = "quoting via tag only",
                tags = listOf(listOf("q", "not-hex"), listOf("q", eventIdB.uppercase()))
            )
        )
    }

    @Test
    fun extractsMentionedPubkeysAndFormatsText() {
        val npubA = FeedKeys.npubOf(pubkeyA)
        val nprofileB = encodeNprofile(pubkeyB, listOf("wss://relay.example"))
        val neventA = encodeNevent(eventIdA)
        val text = "Hey nostr:$npubA and nostr:$nprofileB, check this out:\n\nnostr:$neventA"

        assertEquals(listOf(pubkeyA, pubkeyB), NostrEntityLinks.extractMentionedPubkeys(text))

        val maya = ProfileMetadata.parse("""{"name":"maya","display_name":"Maya Okafor"}""")!!
        val profiles = mapOf(pubkeyA to maya)

        // When quote card is NOT shown, keep the nevent URI intact while still formatting mentions
        val withoutStrip = NostrEntityLinks.formatText(text, profiles, stripQuotedEventId = null)
        assertEquals(
            "Hey @maya and ${FeedKeys.shortNpub(pubkeyB)}, check this out:\n\nnostr:$neventA",
            withoutStrip
        )

        // When quote card IS shown, strip the matching nevent URI cleanly
        val withStrip = NostrEntityLinks.formatText(text, profiles, stripQuotedEventId = eventIdA)
        assertEquals(
            "Hey @maya and ${FeedKeys.shortNpub(pubkeyB)}, check this out:",
            withStrip
        )
    }
}
