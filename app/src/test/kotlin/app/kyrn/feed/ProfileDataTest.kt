package app.kyrn.feed

import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileDataTest {
    private val kaspa = "kaspa:qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf"
    private val typo = "kaspa:qqqsqqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf"

    private val importedProfile = """
        {"name":"old","display_name":"old","about":"hi","picture":"https://x.example/a.png",
         "lud16":"someone@wallet.example","nip05":"someone@example.com","banner":"https://x.example/b.png",
         "website":"https://x.example","bot":false,"birthday":{"year":2000},"custom":[1,2,{"a":"b"}],"n":1.50}
    """.trimIndent()

    @Test fun editKeepsEveryUnknownFieldUnchanged() {
        val base = ProfileMetadata.parse(importedProfile)!!.raw
        val out = JsonParser.parseString(
            ProfileMetadata.buildContent(base, ProfileEdits("new", "about2", ""), null)
        ).asJsonObject
        for (key in listOf("lud16", "nip05", "banner", "website", "bot", "birthday", "custom", "n")) {
            assertEquals("field $key changed", base.get(key), out.get(key))
        }
        assertEquals("new", out.get("name").asString)
        assertEquals("new", out.get("display_name").asString)
        assertEquals("about2", out.get("about").asString)
        assertFalse(out.has("picture"))
    }

    @Test fun displayNameChosenElsewhereIsRespected() {
        val base = JsonParser.parseString("""{"name":"a","display_name":"Fancy A"}""").asJsonObject
        val out = JsonParser.parseString(ProfileMetadata.buildContent(base, ProfileEdits("b", "", ""), null)).asJsonObject
        assertEquals("b", out.get("name").asString)
        assertEquals("Fancy A", out.get("display_name").asString)
    }

    @Test fun newKeyGetsOnlyTheFieldsWeSet() {
        val out = JsonParser.parseString(ProfileMetadata.buildContent(null, ProfileEdits("me", "", ""), null)).asJsonObject
        assertEquals(setOf("name"), out.keySet())
    }

    @Test fun kaspaFieldOnlyWhenValid() {
        val withKaspa = JsonParser.parseString(
            ProfileMetadata.buildContent(null, ProfileEdits("me", "", ""), kaspa)
        ).asJsonObject
        assertEquals(kaspa, withKaspa.get("kaspa_address").asString)
        val bad = JsonParser.parseString(ProfileMetadata.buildContent(null, ProfileEdits("me", "", ""), typo)).asJsonObject
        assertFalse(bad.has("kaspa_address"))
        val before = JsonParser.parseString("""{"name":"me","kaspa_address":"$kaspa"}""").asJsonObject
        val off = JsonParser.parseString(ProfileMetadata.buildContent(before, ProfileEdits("me", "", ""), null)).asJsonObject
        assertFalse(off.has("kaspa_address"))
    }

    @Test fun receivedInvalidKaspaAddressIsIgnored() {
        assertNull(ProfileMetadata.parse("""{"name":"x","kaspa_address":"$typo"}""")!!.kaspaAddress)
        assertNull(ProfileMetadata.parse("""{"name":"x","kaspa_address":5}""")!!.kaspaAddress)
        assertEquals(kaspa, ProfileMetadata.parse("""{"name":"x","kaspa_address":"$kaspa"}""")!!.kaspaAddress)
    }

    @Test fun parseRejectsNonObjects() {
        assertNull(ProfileMetadata.parse("[]"))
        assertNull(ProfileMetadata.parse("not json"))
        assertNull(ProfileMetadata.parse("\"x\""))
    }

    @Test fun parseToleratesWrongFieldTypes() {
        val p = ProfileMetadata.parse("""{"name":7,"about":["x"],"picture":null}""")!!
        assertNull(p.name)
        assertNull(p.about)
        assertNull(p.picture)
        assertNull(p.nip05)
    }

    @Test fun nip05ParsedUpdatedAndCleared() {
        val parsed = ProfileMetadata.parse(importedProfile)!!
        assertEquals("someone@example.com", parsed.nip05)

        val updated = JsonParser.parseString(
            ProfileMetadata.buildContent(parsed.raw, ProfileEdits("old", "hi", "", nip05 = "  alice@kyrn.app  "), null)
        ).asJsonObject
        assertEquals("alice@kyrn.app", updated.get("nip05").asString)

        val cleared = JsonParser.parseString(
            ProfileMetadata.buildContent(parsed.raw, ProfileEdits("old", "hi", "", nip05 = "   "), null)
        ).asJsonObject
        assertFalse(cleared.has("nip05"))

        val wrongType = ProfileMetadata.parse("""{"name":"x","nip05":123}""")!!
        assertNull(wrongType.nip05)
    }

    @Test fun shownHandleFormatsSingleTokenNamesOnly() {
        assertEquals("@maya", ProfileMetadata.parse("""{"name":"maya","display_name":"Maya Okafor"}""")!!.shownHandle)
        assertEquals("@maya", ProfileMetadata.parse("""{"name":"@maya"}""")!!.shownHandle)
        assertEquals("@ap_news", ProfileMetadata.parse("""{"name":"  ap_news "}""")!!.shownHandle)
        assertNull(ProfileMetadata.parse("""{"name":"Maya Okafor"}""")!!.shownHandle)
        assertNull(ProfileMetadata.parse("""{"name":"   "}""")!!.shownHandle)
        assertNull(ProfileMetadata.parse("""{"name":"a\nb"}""")!!.shownHandle)
        assertNull(ProfileMetadata.parse("""{"name":"${"a".repeat(33)}"}""")!!.shownHandle)
    }

    private fun signed(priv: String, pub: String, at: Int, content: String = """{"name":"t"}""", kind: Int = 0) =
        NostrEvent(pubkey = pub, createdAt = at, kind = kind, tags = emptyList(), content = content).sign(priv)

    @Test fun acceptsOnlyCorrectlySignedProfileFromExpectedKey() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val (_, otherPub) = NostrKeyCrypto.generateKeyPair()
        val ev = signed(priv, pub, 1_700_000_000)
        assertTrue(ProfileVerifier.isAcceptable(ev, pub))
        assertFalse("wrong expected key", ProfileVerifier.isAcceptable(ev, otherPub))
        assertFalse("tampered content", ProfileVerifier.isAcceptable(ev.copy(content = """{"name":"evil"}"""), pub))
        assertFalse("tampered id", ProfileVerifier.isAcceptable(ev.copy(id = "0".repeat(64)), pub))
        assertFalse("missing signature", ProfileVerifier.isAcceptable(ev.copy(sig = null), pub))
        assertFalse("garbage signature", ProfileVerifier.isAcceptable(ev.copy(sig = "00".repeat(64)), pub))
        assertFalse("not kind 0", ProfileVerifier.isAcceptable(signed(priv, pub, 1_700_000_000, kind = 1), pub))
    }

    @Test fun signatureFromAnotherKeyIsRejectedEvenWithMatchingPubkeyField() {
        val (_, pub) = NostrKeyCrypto.generateKeyPair()
        val (otherPriv, otherPub) = NostrKeyCrypto.generateKeyPair()
        val claim = NostrEvent(pubkey = pub, createdAt = 1_700_000_000, kind = 0, tags = emptyList(), content = "{}")
        val foreignSig = signed(otherPriv, otherPub, 1_700_000_000).sig
        val forged = claim.copy(id = claim.computeEventIdHex(), sig = foreignSig)
        assertFalse(ProfileVerifier.isAcceptable(forged, pub))
    }

    @Test fun rejectsUpperCaseKeyEncodings() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val ev = signed(priv, pub, 1_700_000_000)
        assertFalse(ProfileVerifier.isAcceptable(ev.copy(pubkey = pub.uppercase()), pub.uppercase()))
    }

    @Test fun newestEventWins() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val old = signed(priv, pub, 1_700_000_000, """{"name":"old"}""")
        val new = signed(priv, pub, 1_700_000_100, """{"name":"new"}""")
        assertEquals(new, ProfileVerifier.newer(old, new))
        assertEquals(new, ProfileVerifier.newer(new, old))
        assertEquals(old, ProfileVerifier.newer(null, old))
    }

    @Test fun tieGoesToLowerId() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val a = signed(priv, pub, 1_700_000_000, """{"name":"a"}""")
        val b = signed(priv, pub, 1_700_000_000, """{"name":"b"}""")
        val lower = if (a.id < b.id) a else b
        assertEquals(lower, ProfileVerifier.newer(a, b))
        assertEquals(lower, ProfileVerifier.newer(b, a))
    }
}
