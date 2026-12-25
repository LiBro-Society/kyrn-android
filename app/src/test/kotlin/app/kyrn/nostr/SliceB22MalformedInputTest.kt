package app.kyrn.nostr

import com.google.gson.Gson
import com.google.gson.JsonParser
import com.google.gson.reflect.TypeToken
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.MessageDigest
import java.util.Random

class SliceB22MalformedInputTest {
    private val gson = Gson()
    private val hex64 = Regex("^[0-9a-f]{64}$")
    private val hex128 = Regex("^[0-9a-f]{128}$")

    @Test
    fun bech32AndBech32mRoundTripAndCrossReject() {
        val payload = ByteArray(32) { (it * 13 + 7).toByte() }
        val b32 = Bech32Codec.encode("npub", payload)
        val b32m = Bech32Codec.encodeBech32m("npub", payload)

        val (hrp1, dec1) = Bech32Codec.decode(b32)
        assertEquals("npub", hrp1)
        assertArrayEquals(payload, dec1)

        val (hrp2, dec2) = Bech32Codec.decodeBech32m(b32m)
        assertEquals("npub", hrp2)
        assertArrayEquals(payload, dec2)

        assertArrayEquals(payload, Bech32Codec.decode(b32.uppercase()).second)
        assertArrayEquals(payload, Bech32Codec.decodeBech32m(b32m.uppercase()).second)
        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.decodeBech32m(b32) }
        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.decode(b32m) }
    }

    @Test
    fun bech32RejectsBoundsCaseHrpChecksumPaddingAndTlv() {
        val key = ByteArray(32) { (it + 1).toByte() }
        val valid = Bech32Codec.encodeNpub(key)

        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.decode("") }
        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.decode("a1qqqqq") }
        val oversized = "a1" + "q".repeat(Bech32Codec.MAX_INPUT_CHARS)
        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.decode(oversized) }
        assertThrows(IllegalArgumentException::class.java) {
            Bech32Codec.encode("x", ByteArray(3000))
        }

        val mixed = valid.take(6).uppercase() + valid.drop(6).lowercase()
        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.decode(mixed) }

        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.encode("", byteArrayOf(1)) }
        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.encode("a".repeat(84), byteArrayOf(1)) }
        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.encode("a b", byteArrayOf(1)) }
        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.decode("a b1qqqqqq") }

        val badChecksum = valid.dropLast(1) + if (valid.last() == 'q') 'p' else 'q'
        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.decode(badChecksum) }

        assertThrows(IllegalArgumentException::class.java) {
            Bech32Codec.decode("npub1qqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqqplkg8xt")
        }
        assertThrows(IllegalArgumentException::class.java) {
            Bech32Codec.decode("test1q6j8x73")
        }

        val nevent = Bech32Codec.encodeNevent(
            eventIdBytes = key,
            relays = listOf("wss://relay.example"),
            authorBytes = ByteArray(32) { 0x42 },
            kind = NostrKind.TEXT_NOTE
        )
        val decodedNevent = Bech32Codec.decodeNevent(nevent)
        assertArrayEquals(key, decodedNevent.eventId)
        assertEquals(listOf("wss://relay.example"), decodedNevent.relays)
        assertArrayEquals(ByteArray(32) { 0x42 }, decodedNevent.author)
        assertEquals(NostrKind.TEXT_NOTE, decodedNevent.kind)

        val nprofile = Bech32Codec.encodeNprofile(key, listOf("wss://relay.example"))
        val (profKey, profRelays) = Bech32Codec.decodeNprofile(nprofile)
        assertArrayEquals(key, profKey)
        assertEquals(listOf("wss://relay.example"), profRelays)

        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.decodeTlv(byteArrayOf(0)) }
        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.decodeTlv(byteArrayOf(0, 32, 1, 2, 3)) }
        assertThrows(IllegalArgumentException::class.java) {
            Bech32Codec.decodeTlv(ByteArray(Bech32Codec.MAX_TLV_TOTAL_BYTES + 1))
        }
        val tooManyEntries = ByteArray((Bech32Codec.MAX_TLV_ENTRIES + 1) * 2)
        assertThrows(IllegalArgumentException::class.java) { Bech32Codec.decodeTlv(tooManyEntries) }
    }

    @Test
    fun bech32FixedSeedMalformedFuzz() {
        val rnd = Random(SEED)
        val seedKey = ByteArray(32) { rnd.nextInt(256).toByte() }
        val baseStrings = listOf(
            Bech32Codec.encodeNpub(seedKey),
            Bech32Codec.encodeBech32m("kyrn", seedKey),
            Bech32Codec.encodeNevent(seedKey, listOf("wss://r.example"), seedKey, 1),
            Bech32Codec.encodeNprofile(seedKey, listOf("wss://r.example"))
        )
        val alphabet = "qpzry9x8gf2tvdw0s3jn54khce6mua7lQPZRY9X8GF2TVDW0S3JN54KHCE6MUA7L1bioIO!@# \u0000\u007f"

        repeat(1500) { i ->
            val candidate = when (i % 4) {
                0 -> {
                    val base = baseStrings[rnd.nextInt(baseStrings.size)]
                    mutateString(rnd, base, alphabet)
                }
                1 -> {
                    val base = baseStrings[rnd.nextInt(baseStrings.size)]
                    base.substring(0, rnd.nextInt(base.length))
                }
                2 -> {
                    val len = rnd.nextInt(128)
                    String(CharArray(len) { alphabet[rnd.nextInt(alphabet.length)] })
                }
                else -> {
                    val raw = ByteArray(rnd.nextInt(128)) { rnd.nextInt(256).toByte() }
                    runCatching { Bech32Codec.decodeTlv(raw) }
                    baseStrings[0].dropLast(1) + alphabet[rnd.nextInt(alphabet.length)]
                }
            }
            for (useM in listOf(false, true)) {
                try {
                    val (hrp, bytes) = if (useM) Bech32Codec.decodeBech32m(candidate) else Bech32Codec.decode(candidate)
                    assertTrue(hrp.length in Bech32Codec.MIN_HRP_LEN..Bech32Codec.MAX_HRP_LEN)
                    assertTrue(bytes.size <= Bech32Codec.MAX_INPUT_CHARS)
                } catch (_: IllegalArgumentException) {
                }
            }
        }
    }

    @Test
    fun wireModelEnforcesByteCapPerKindTagCapsAndStrictJson() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val signed = NostrEvent.createTextNote("hello strict wire", pub, priv, createdAt = 1_700_000_000)
        val validJson = signed.toJsonString()

        assertNotNull(NostrWireModel.parseEventStrict(validJson))
        assertNotNull(NostrWireModel.parseVerifiedEventStrict(validJson))

        val multiByteOverflow = "€".repeat((NostrWireModel.MAX_EVENT_JSON_BYTES / 3) + 64)
        assertTrue(multiByteOverflow.length < NostrWireModel.MAX_EVENT_JSON_BYTES)
        val overflowJson = """{"id":"${signed.id}","pubkey":"$pub","created_at":1,"kind":1,"tags":[],"content":"$multiByteOverflow","sig":"${signed.sig}"}"""
        assertNull(NostrWireModel.parseEventStrict(overflowJson))

        val tags256 = (0 until NostrWireModel.DEFAULT_MAX_TAGS).joinToString(",") { """["t","v$it"]""" }
        val tags257 = (0..NostrWireModel.DEFAULT_MAX_TAGS).joinToString(",") { """["t","v$it"]""" }
        val kind1AtCap = """{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":1,"kind":1,"tags":[$tags256],"content":"ok"}"""
        val kind1OverCap = """{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":1,"kind":1,"tags":[$tags257],"content":"ok"}"""
        assertNotNull(NostrWireModel.parseEventStrict(kind1AtCap))
        assertNull(NostrWireModel.parseEventStrict(kind1OverCap))

        val tags2000 = (0 until NostrWireModel.EXTENDED_MAX_TAGS).joinToString(",") { """["p","${"b".repeat(64)}"]""" }
        val tags2001 = (0..NostrWireModel.EXTENDED_MAX_TAGS).joinToString(",") { """["p","${"b".repeat(64)}"]""" }
        for (extendedKind in listOf(NostrKind.CONTACTS, NostrKind.FOLLOW_PACK)) {
            val atCap = """{"tags":[$tags2000],"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":1,"kind":$extendedKind,"content":""}"""
            val overCap = """{"tags":[$tags2001],"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":1,"kind":$extendedKind,"content":""}"""
            assertNotNull("kind $extendedKind at 2000 tags", NostrWireModel.parseEventStrict(atCap))
            assertNull("kind $extendedKind at 2001 tags", NostrWireModel.parseEventStrict(overCap))
        }

        val items16 = (0 until NostrWireModel.MAX_TAG_ITEMS).joinToString(",") { "\"x\"" }
        val items17 = (0..NostrWireModel.MAX_TAG_ITEMS).joinToString(",") { "\"x\"" }
        assertNotNull(
            NostrWireModel.parseEventStrict("""{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":1,"kind":1,"tags":[[$items16]],"content":""}""")
        )
        assertNull(
            NostrWireModel.parseEventStrict("""{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":1,"kind":1,"tags":[[$items17]],"content":""}""")
        )

        val dupKey = """{"id":"${signed.id}","pubkey":"$pub","created_at":1,"kind":1,"kind":1,"tags":[],"content":"hi"}"""
        assertNull(NostrWireModel.parseEventStrict(dupKey))

        assertNull(NostrWireModel.parseEventStrict("$validJson {}"))
        assertNull(NostrWireModel.parseEventStrict("$validJson trailing"))
        assertNull(NostrWireModel.parseEventStrict("$validJson,"))

        assertNull(NostrWireModel.parseEventStrict(validJson.replace(signed.id, signed.id.uppercase())))
        assertNull(NostrWireModel.parseEventStrict(validJson.replace(signed.id, "zz".repeat(32))))
        assertNull(NostrWireModel.parseEventStrict(validJson.replace(pub, pub.uppercase())))
        assertNull(NostrWireModel.parseEventStrict(validJson.replace(signed.sig!!, signed.sig!!.uppercase())))
        assertNull(NostrWireModel.parseEventStrict(validJson.replace(signed.sig!!, "ab".repeat(63))))

        val badScalars = listOf(
            """{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":-1,"kind":1,"tags":[],"content":""}""",
            """{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":1.5,"kind":1,"tags":[],"content":""}""",
            """{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":1e5,"kind":1,"tags":[],"content":""}""",
            """{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":99999999999,"kind":1,"tags":[],"content":""}""",
            """{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":"100","kind":1,"tags":[],"content":""}""",
            """{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":1,"kind":-1,"tags":[],"content":""}""",
            """{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":1,"kind":65536,"tags":[],"content":""}""",
            """{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":1,"kind":1.0,"tags":[],"content":""}""",
            """{"id":"${"a".repeat(64)}","pubkey":"$pub","created_at":1,"kind":"1","tags":[],"content":""}"""
        )
        for (bad in badScalars) {
            assertNull("Expected rejection: $bad", NostrWireModel.parseEventStrict(bad))
        }

        val deepNested = """{"id":"${signed.id}","pubkey":"$pub","created_at":1,"kind":1,"tags":[],"content":"","extra":${"[".repeat(10_000)}${"]".repeat(10_000)}}"""
        assertNull(NostrWireModel.parseEventStrict(deepNested))

        val dummySigJson = """{"id":"${signed.id}","pubkey":"$pub","created_at":${signed.createdAt},"kind":1,"tags":[],"content":"${signed.content}","sig":"${"00".repeat(64)}"}"""
        assertNotNull(NostrWireModel.parseEventStrict(dummySigJson, requireSignature = false))
        assertNull(NostrWireModel.parseVerifiedEventStrict(dummySigJson))
        val tamperedContent = validJson.replace("hello strict wire", "hello tampered!!!")
        assertNull(NostrWireModel.parseVerifiedEventStrict(tamperedContent))
        val unsignedJson = """{"id":"${signed.id}","pubkey":"$pub","created_at":${signed.createdAt},"kind":1,"tags":[],"content":"${signed.content}"}"""
        assertNull(NostrWireModel.parseVerifiedEventStrict(unsignedJson))
    }

    @Test
    fun wireModelFixedSeedMalformedFuzz() {
        val rnd = Random(SEED xor 0x1111L)
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val base = NostrEvent.createTextNote("fuzz note body", pub, priv, listOf(listOf("t", "kyrn")), 1_700_000_000)
            .toJsonString()
        val alphabet = "{}[]\":,.-+eE0123456789abcdefABCDEF\\/\n\t nulltruefalse\u0000"

        repeat(2000) { i ->
            val input = when (i % 4) {
                0 -> base.substring(0, rnd.nextInt(base.length))
                1 -> mutateString(rnd, base, alphabet)
                2 -> String(CharArray(rnd.nextInt(300)) { alphabet[rnd.nextInt(alphabet.length)] })
                else -> base + mutateString(rnd, "{}", alphabet)
            }
            val parsed = NostrWireModel.parseEventStrict(input, requireSignature = false)
            if (parsed != null) {
                assertTrue(parsed.id.isEmpty() || hex64.matches(parsed.id))
                assertTrue(hex64.matches(parsed.pubkey))
                assertTrue(parsed.sig == null || hex128.matches(parsed.sig!!))
                assertTrue(parsed.kind in 0..NostrWireModel.MAX_KIND)
                assertTrue(parsed.createdAt >= 0)
                assertTrue(parsed.tags.size <= NostrWireModel.maxTagsForKind(parsed.kind))
                parsed.tags.forEach { tag -> assertTrue(tag.size <= NostrWireModel.MAX_TAG_ITEMS) }
            }
            val verified = NostrWireModel.parseVerifiedEventStrict(input)
            if (verified != null) {
                assertTrue(verified.isValidSignature())
            }
        }
    }

    @Test
    fun computeEventIdHashEmitsLineSeparatorsHtmlAndControlsPerNip01() {
        val pub = "a".repeat(64)
        val createdAt = 1_700_000_000
        val kind = NostrKind.TEXT_NOTE
        val content = "ls:\u2028 ps:\u2029 html:<>&'= q:\" bs:\\ ctl:\u0000\u0007\b\t\n\u000B\u000C\r\u001F"
        val tags = listOf(listOf("t", "tag\u2028\u2029<&>\"\\"))

        val expectedSerialized =
            """[0,"$pub",$createdAt,$kind,[["t","tag""" + "\u2028\u2029" + """<&>\"\\"]],"ls:""" +
                "\u2028" + """ ps:""" + "\u2029" + """ html:<>&'= q:\" bs:\\ ctl:\u0000\u0007\b\t\n\u000b\f\r\u001f"]"""

        val actualSerialized = NostrKeyCrypto.serializeEventForId(pub, createdAt, kind, tags, content)
        assertEquals(expectedSerialized, actualSerialized)

        val expectedHash = MessageDigest.getInstance("SHA-256")
            .digest(expectedSerialized.toByteArray(Charsets.UTF_8))
        val actualHash = NostrKeyCrypto.computeEventIdHash(pub, createdAt, kind, tags, content)
        assertArrayEquals(expectedHash, actualHash)
    }

    @Test
    fun nostrEventIsValidAllowsEmptyContentAndFromJsonMapHandlesGsonDoubles() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val emptyContentSigned = NostrEvent.createRelayList(
            entries = listOf("wss://relay.example" to null),
            publicKeyHex = pub,
            privateKeyHex = priv,
            createdAt = 0
        )
        assertEquals("", emptyContentSigned.content)
        assertTrue("Empty-content signed event must be valid", emptyContentSigned.isValid())

        val badSig = emptyContentSigned.copy(sig = "0".repeat(128))
        assertFalse(badSig.isValid())
        val negCreatedAt = emptyContentSigned.copy(createdAt = -1)
        assertFalse(negCreatedAt.isValid())
        val badKind = emptyContentSigned.copy(kind = NostrWireModel.MAX_KIND + 1)
        assertFalse(badKind.isValid())

        val signedNote = NostrEvent.createTextNote("map test", pub, priv, listOf(listOf("t", "kyrn")), 1_700_000_000)
        val mapType = object : TypeToken<Map<String, Any>>() {}.type
        val gsonMap: Map<String, Any> = gson.fromJson(signedNote.toJsonString(), mapType)
        assertTrue(gsonMap["kind"] is Double)
        assertTrue(gsonMap["created_at"] is Double)

        val parsed = NostrEvent.fromJson(gsonMap)
        assertNotNull(parsed)
        assertEquals(signedNote, parsed)
        assertTrue(parsed!!.isValid())

        assertNull(NostrEvent.fromJson(gsonMap + ("kind" to 1.5)))
        assertNull(NostrEvent.fromJson(gsonMap + ("kind" to Double.NaN)))
        assertNull(NostrEvent.fromJson(gsonMap + ("kind" to Double.POSITIVE_INFINITY)))
        assertNull(NostrEvent.fromJson(gsonMap + ("created_at" to -1.0)))
        assertNull(NostrEvent.fromJson(gsonMap + ("created_at" to 99_999_999_999.0)))
        assertNull(NostrEvent.fromJson(gsonMap + ("pubkey" to pub.uppercase())))
        assertNull(NostrEvent.fromJson(gsonMap + ("id" to "zz".repeat(32))))
        assertNull(NostrEvent.fromJson(gsonMap + ("sig" to "ab".repeat(63))))
        assertNull(NostrEvent.fromJson(gsonMap + ("content" to "€".repeat((NostrWireModel.MAX_EVENT_JSON_BYTES / 3) + 64))))
        assertNull(NostrEvent.fromJson(gsonMap + ("tags" to List(NostrWireModel.DEFAULT_MAX_TAGS + 1) { listOf("t", "x") })))
    }

    @Test
    fun nostrResponseParseStrictEnforcesSinglePassStreamingArityHexAndClosedFrames() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val note = NostrEvent.createTextNote("hello relay", pub, priv, createdAt = 1_700_000_000)
        val noteJson = note.toJsonString()

        val evResp = NostrResponse.parseStrict("""["EVENT","sub-1",$noteJson]""")
        assertTrue(evResp is NostrResponse.Event)
        assertEquals("sub-1", (evResp as NostrResponse.Event).subscriptionId)
        assertEquals(note, evResp.event)

        val eoseResp = NostrResponse.parseStrict("""["EOSE","sub-1"]""")
        assertEquals(NostrResponse.EndOfStoredEvents("sub-1"), eoseResp)

        val ok3 = NostrResponse.parseStrict("""["OK","${note.id}",true]""")
        assertEquals(NostrResponse.Ok(note.id, true, null), ok3)

        val ok4 = NostrResponse.parseStrict("""["OK","${note.id}",false,"duplicate: already have"]""")
        assertEquals(NostrResponse.Ok(note.id, false, "duplicate: already have"), ok4)

        val closedResp = NostrResponse.parseStrict("""["CLOSED","sub-1","rate-limited"]""")
        assertEquals(NostrResponse.Closed("sub-1", "rate-limited"), closedResp)

        val noticeResp = NostrResponse.parseStrict("""["NOTICE","maintenance"]""")
        assertEquals(NostrResponse.Notice("maintenance"), noticeResp)

        val longUnknown = """["AUTH","${"x".repeat(500)}"]"""
        val unknownResp = NostrResponse.parseStrict(longUnknown)
        assertTrue(unknownResp is NostrResponse.Unknown)
        assertEquals(NostrResponse.MAX_UNKNOWN_RAW_CHARS, (unknownResp as NostrResponse.Unknown).raw.length)

        val arrayUnknown = NostrResponse.fromJsonArray(JsonParser.parseString(longUnknown).asJsonArray)
        assertTrue(arrayUnknown is NostrResponse.Unknown)
        assertEquals(NostrResponse.MAX_UNKNOWN_RAW_CHARS, (arrayUnknown as NostrResponse.Unknown).raw.length)

        val dupKeyEventFrame = """["EVENT","sub-1",{"id":"${note.id}","pubkey":"$pub","created_at":1,"kind":1,"kind":1,"tags":[],"content":"x","sig":"${note.sig}"}]"""
        assertNull(NostrResponse.parseStrict(dupKeyEventFrame))

        val invalidFrames = listOf(
            "",
            "{}",
            "[]",
            """["EVENT","sub-1",$noteJson,"extra"]""",
            """["EVENT","",$noteJson]""",
            """["EVENT","${"s".repeat(NostrResponse.MAX_SUB_ID_CHARS + 1)}",$noteJson]""",
            """["EOSE","sub-1","extra"]""",
            """["EOSE",""]""",
            """["OK","not-hex",true,""]""",
            """["OK","${note.id.uppercase()}",true,""]""",
            """["OK","${note.id}","true",""]""",
            """["OK","${note.id}",true,"ok","extra"]""",
            """["OK","${note.id}",true,"${"m".repeat(NostrResponse.MAX_MESSAGE_CHARS + 1)}"]""",
            """["CLOSED","sub-1","r","extra"]""",
            """["CLOSED","","r"]""",
            """["NOTICE","hi","extra"]""",
            """["NOTICE","${"n".repeat(NostrResponse.MAX_MESSAGE_CHARS + 1)}"]""",
            """["EOSE","sub-1"] trailing""",
            "[".repeat(5000) + "]".repeat(5000)
        )
        for (bad in invalidFrames) {
            assertNull("Expected rejection: ${bad.take(120)}", NostrResponse.parseStrict(bad))
        }
    }

    @Test
    fun nostrResponseAndMapFixedSeedMalformedFuzz() {
        val rnd = Random(SEED xor 0x3333L)
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val note = NostrEvent.createTextNote("resp fuzz", pub, priv, createdAt = 1_700_000_000)
        val seeds = listOf(
            """["EVENT","sub-1",${note.toJsonString()}]""",
            """["EOSE","sub-1"]""",
            """["OK","${note.id}",true,"accepted"]""",
            """["CLOSED","sub-1","auth-required"]""",
            """["NOTICE","hello"]"""
        )
        val alphabet = "[]{},:\"0123456789abcdefABCDEF-truefalsenull\\/\n\t \u0000"

        repeat(1000) { i ->
            val input = when (i % 4) {
                0 -> {
                    val base = seeds[rnd.nextInt(seeds.size)]
                    base.substring(0, rnd.nextInt(base.length))
                }
                1 -> mutateString(rnd, seeds[rnd.nextInt(seeds.size)], alphabet)
                2 -> String(CharArray(rnd.nextInt(256)) { alphabet[rnd.nextInt(alphabet.length)] })
                else -> seeds[rnd.nextInt(seeds.size)] + mutateString(rnd, "[]", alphabet)
            }
            val strict = NostrResponse.parseStrict(input)
            if (strict is NostrResponse.Ok) {
                assertTrue(hex64.matches(strict.eventId))
            }
            if (strict is NostrResponse.Unknown) {
                assertTrue(strict.raw.length <= NostrResponse.MAX_UNKNOWN_RAW_CHARS)
            }
            val arr = runCatching { JsonParser.parseString(input) }.getOrNull()
            if (arr != null && arr.isJsonArray) {
                val legacy = NostrResponse.fromJsonArray(arr.asJsonArray)
                if (legacy is NostrResponse.Unknown) {
                    assertTrue(legacy.raw.length <= NostrResponse.MAX_UNKNOWN_RAW_CHARS)
                }
            }
        }

        val keys = listOf("id", "pubkey", "created_at", "kind", "tags", "content", "sig", "extra")
        repeat(400) {
            val map = LinkedHashMap<String, Any>()
            repeat(1 + rnd.nextInt(6)) {
                val k = keys[rnd.nextInt(keys.size)]
                val v: Any = when (rnd.nextInt(8)) {
                    0 -> "a".repeat(rnd.nextInt(130))
                    1 -> rnd.nextDouble() * 1e12 - 5e11
                    2 -> rnd.nextInt()
                    3 -> listOf(listOf("p", pub))
                    4 -> listOf(123, "bad")
                    5 -> true
                    6 -> Double.NaN
                    else -> pub
                }
                map[k] = v
            }
            val parsed = NostrEvent.fromJson(map)
            if (parsed != null) {
                assertTrue(parsed.id.isEmpty() || hex64.matches(parsed.id))
                assertTrue(hex64.matches(parsed.pubkey))
                assertTrue(parsed.sig == null || hex128.matches(parsed.sig!!))
                assertTrue(parsed.kind in 0..NostrWireModel.MAX_KIND)
                assertTrue(parsed.createdAt >= 0)
            }
        }
    }

    @Test
    fun nip17RejectsLegacyV2PqOnSealMissingPqKeyMismatchAndClassicalDowngrade() {
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val impostor = NostrIdentity.generate()
        val sk = PqKeys.privateKeyFromSeed64(ByteArray(64) { (it * 11 + 3).toByte() })
        val wrongSk = PqKeys.privateKeyFromSeed64(ByteArray(64) { (it * 11 + 9).toByte() })
        val ek = PqKeys.parsePublicKey(sk.publicKey)!!

        val rumor = Nip17TestWraps.rumor(sender.publicKeyHex, recipient.publicKeyHex, "secret payload")

        val v2Both = Nip17TestWraps.wrapRumor(
            rumor, sender, recipient.publicKeyHex,
            sealCipher = Nip17TestWraps.Cipher.LEGACY_V2,
            wrapCipher = Nip17TestWraps.Cipher.LEGACY_V2
        )
        val v2WrapOnly = Nip17TestWraps.wrapRumor(
            rumor, sender, recipient.publicKeyHex,
            sealCipher = Nip17TestWraps.Cipher.NIP44_V2,
            wrapCipher = Nip17TestWraps.Cipher.LEGACY_V2
        )
        val v2SealOnly = Nip17TestWraps.wrapRumor(
            rumor, sender, recipient.publicKeyHex,
            sealCipher = Nip17TestWraps.Cipher.LEGACY_V2,
            wrapCipher = Nip17TestWraps.Cipher.NIP44_V2
        )
        recipient.eventSigner().use { recSigner ->
            assertNull(Nip17Cipher.decryptPrivateMessageRumor(v2Both, recSigner, sk))
            assertNull(Nip17Cipher.decryptPrivateMessageRumor(v2WrapOnly, recSigner, sk))
            assertNull(Nip17Cipher.decryptPrivateMessageRumor(v2SealOnly, recSigner, sk))

            val pqSealContent = sender.eventSigner().use { s ->
                PqWrap.encrypt(gson.toJson(rumor), s, recipient.publicKeyHex, ek)
            }
            val pqSeal = Nip17TestWraps.sealWithContent(sender, pqSealContent)
            val classicWrapAroundPqSeal = Nip17TestWraps.wrapSealJson(gson.toJson(pqSeal), recipient.publicKeyHex)
            val (ephemPriv, _) = NostrKeyCrypto.generateKeyPair()
            val pqWrapContentAroundPqSeal = EphemeralEventSigner.fromKeyBytes(ephemPriv.hexToByteArray()).use { e ->
                PqWrap.encrypt(gson.toJson(pqSeal), e, recipient.publicKeyHex, ek)
            }
            val pqWrapAroundPqSeal = Nip17TestWraps.wrapWithContent(recipient.publicKeyHex, ephemPriv, pqWrapContentAroundPqSeal)
            assertNull(Nip17Cipher.decryptPrivateMessageRumor(classicWrapAroundPqSeal, recSigner, sk))
            assertNull(Nip17Cipher.decryptPrivateMessageRumor(pqWrapAroundPqSeal, recSigner, sk))

            val validPqWrap = sender.eventSigner().use { s ->
                Nip17Cipher.createPrivateMessage("pq secret", recipient.publicKeyHex, s, wrapKeys = { WrapKey.Pq(ek) }).single()
            }
            assertEquals("pq secret", Nip17Cipher.decryptPrivateMessageRumor(validPqWrap, recSigner, sk)?.content)
            assertNull(Nip17Cipher.decryptPrivateMessageRumor(validPqWrap, recSigner, null))
            assertNull(Nip17Cipher.decryptPrivateMessageRumor(validPqWrap, recSigner, wrongSk))

            val forgedClassic = Nip17TestWraps.wrapRumor(rumor, impostor, recipient.publicKeyHex)
            assertNull(Nip17Cipher.decryptPrivateMessageRumor(forgedClassic, recSigner, sk))

            assertNull(Nip17Cipher.decryptPrivateMessageRumor(validPqWrap.copy(kind = NostrKind.TEXT_NOTE), recSigner, sk))

            val badOuterSig = validPqWrap.sig!!.dropLast(1) + if (validPqWrap.sig!!.endsWith('0')) '1' else '0'
            assertNull(Nip17Cipher.decryptPrivateMessageRumor(validPqWrap.copy(sig = badOuterSig), recSigner, sk))
            assertNull(Nip17Cipher.decryptPrivateMessage(validPqWrap.copy(sig = badOuterSig), recSigner, sk))
            assertNull(Nip17Cipher.decryptPrivateMessageRumor(validPqWrap.copy(sig = null), recSigner, sk))
            val badOuterId = validPqWrap.id.dropLast(1) + if (validPqWrap.id.endsWith('0')) '1' else '0'
            assertNull(Nip17Cipher.decryptPrivateMessageRumor(validPqWrap.copy(id = badOuterId), recSigner, sk))

            assertEquals("pq secret", Nip17Cipher.decryptPrivateMessage(validPqWrap, recSigner, sk)?.first)
            assertNull(Nip17Cipher.decryptPrivateMessage(validPqWrap, recSigner, null))

            val sealWithTagsContent = Nip17TestWraps.nip44Encrypt(
                gson.toJson(rumor), recipient.publicKeyHex, sender.privateKeyHex.hexToByteArray()
            )
            val sealWithTags = NostrEvent(
                pubkey = sender.publicKeyHex,
                createdAt = NostrKeyCrypto.randomizeTimestampUpToPast(),
                kind = NostrKind.SEAL,
                tags = listOf(listOf("p", recipient.publicKeyHex)),
                content = sealWithTagsContent
            ).sign(sender.privateKeyHex)
            val wrapWithTaggedSeal = Nip17TestWraps.wrapSealJson(gson.toJson(sealWithTags), recipient.publicKeyHex)
            assertNull(Nip17Cipher.decryptPrivateMessageRumor(wrapWithTaggedSeal, recSigner, sk))

            val forgedIdRumor = rumor.copy(id = "f".repeat(64))
            assertNull(
                Nip17Cipher.decryptPrivateMessageRumor(
                    Nip17TestWraps.wrapRumor(forgedIdRumor, sender, recipient.publicKeyHex), recSigner, sk
                )
            )
            val omittedIdRumorJson = """{"pubkey":"${sender.publicKeyHex}","created_at":${rumor.createdAt},"kind":14,"tags":[["p","${recipient.publicKeyHex}"]],"content":"empty id ok"}"""
            val openedEmptyId = Nip17Cipher.decryptPrivateMessageRumor(
                Nip17TestWraps.wrapRumorJson(omittedIdRumorJson, sender, recipient.publicKeyHex), recSigner, sk
            )
            assertNotNull(openedEmptyId)
            assertEquals(openedEmptyId!!.computeEventIdHex(), openedEmptyId.id)
            assertEquals("empty id ok", openedEmptyId.content)

            val signedRumor = NostrEvent(
                pubkey = sender.publicKeyHex,
                createdAt = rumor.createdAt,
                kind = NostrKind.DIRECT_MESSAGE,
                tags = listOf(listOf("p", recipient.publicKeyHex)),
                content = "signed rumor forbidden"
            ).sign(sender.privateKeyHex)
            assertNull(
                Nip17Cipher.decryptPrivateMessageRumor(
                    Nip17TestWraps.wrapRumor(signedRumor, sender, recipient.publicKeyHex), recSigner, sk
                )
            )

            val unaddressedRumor = Nip17TestWraps.rumor(
                sender.publicKeyHex, impostor.publicKeyHex, "wrong recipient",
                tags = listOf(listOf("p", impostor.publicKeyHex))
            )
            assertNull(
                Nip17Cipher.decryptPrivateMessageRumor(
                    Nip17TestWraps.wrapRumor(unaddressedRumor, sender, recipient.publicKeyHex), recSigner, sk
                )
            )
            sender.eventSigner().use { senderSigner ->
                val selfCopyWrap = Nip17TestWraps.wrapRumor(unaddressedRumor, sender, sender.publicKeyHex)
                assertEquals("wrong recipient", Nip17Cipher.decryptPrivateMessageRumor(selfCopyWrap, senderSigner, sk)?.content)
            }
        }

        val corruptPin = PqPin(
            contactPubkey = recipient.publicKeyHex,
            keySha256 = "0".repeat(64),
            publicKey = ek.encoded,
            keyCreatedAt = 1L,
            keyEventId = "1".repeat(64),
            firstSeenMs = 1L,
            lastChangedMs = 1L
        )
        val failClosedSource = WrapKeySource { target ->
            DmWrapKeys.keyFor(
                own = sender.publicKeyHex,
                recipientHex = target,
                lookup = { _, c ->
                    if (c == recipient.publicKeyHex) PqPins.PinLookup.Pinned(corruptPin)
                    else PqPins.PinLookup.NotPinned
                },
                relayHeld = { null }
            )
        }
        var signCount = 0
        val baseSigner = sender.eventSigner()
        val countingSigner = object : NostrEventSigner by baseSigner {
            override fun sign(event: NostrEvent): NostrEvent {
                signCount++
                return baseSigner.sign(event)
            }
        }
        countingSigner.use { s ->
            assertThrows(PqKeyUnusableException::class.java) {
                Nip17Cipher.createPrivateMessage("never downgrade", recipient.publicKeyHex, s, failClosedSource)
            }
            assertEquals(0, signCount)

            val otherMember = NostrIdentity.generate()
            assertThrows(PqKeyUnusableException::class.java) {
                Nip17Cipher.createGroupPrivateMessage(
                    "never downgrade group",
                    listOf(recipient.publicKeyHex, otherMember.publicKeyHex),
                    s,
                    failClosedSource
                )
            }
            assertEquals(0, signCount)
        }
    }

    @Test
    fun nip17FixedSeedMalformedWrapAndSealFuzz() {
        val rnd = Random(SEED xor 0x2222L)
        val sender = NostrIdentity.generate()
        val recipient = NostrIdentity.generate()
        val sk = PqKeys.privateKeyFromSeed64(ByteArray(64) { (it * 3 + 5).toByte() })
        val ek = PqKeys.parsePublicKey(sk.publicKey)!!

        val classicWrap = sender.eventSigner().use { s ->
            Nip17Cipher.createPrivateMessage("fuzz classic", recipient.publicKeyHex, s, wrapKeys = { WrapKey.Classic }).single()
        }
        val pqWrap = sender.eventSigner().use { s ->
            Nip17Cipher.createPrivateMessage("fuzz pq", recipient.publicKeyHex, s, wrapKeys = { WrapKey.Pq(ek) }).single()
        }
        val b64Alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/=:-_ \u0000"

        recipient.eventSigner().use { recSigner ->
            repeat(1200) { i ->
                val baseWrap = if (i % 2 == 0) classicWrap else pqWrap
                val mutatedContent = when (i % 4) {
                    0 -> baseWrap.content.substring(0, rnd.nextInt(baseWrap.content.length))
                    1 -> mutateString(rnd, baseWrap.content, b64Alphabet)
                    2 -> "v2:" + baseWrap.content
                    else -> "pq1:" + mutateString(rnd, baseWrap.content.removePrefix("pq1:"), b64Alphabet)
                }
                if (mutatedContent != baseWrap.content) {
                    assertNull(
                        "Mutated wrap $i was accepted",
                        Nip17Cipher.decryptPrivateMessageRumor(baseWrap.copy(content = mutatedContent), recSigner, sk)
                    )
                }
            }
        }
    }

    private fun mutateString(rnd: Random, s: String, alphabet: String): String {
        if (s.isEmpty()) return alphabet[rnd.nextInt(alphabet.length)].toString()
        return when (rnd.nextInt(4)) {
            0 -> {
                val chars = s.toCharArray()
                repeat(1 + rnd.nextInt(4)) {
                    chars[rnd.nextInt(chars.size)] = alphabet[rnd.nextInt(alphabet.length)]
                }
                String(chars)
            }
            1 -> s.substring(0, rnd.nextInt(s.length))
            2 -> s + String(CharArray(1 + rnd.nextInt(8)) { alphabet[rnd.nextInt(alphabet.length)] })
            else -> {
                val idx = rnd.nextInt(s.length)
                s.substring(0, idx) + s.substring(idx + 1)
            }
        }
    }

    private companion object {
        const val SEED = 0x4B59524E_B202L
    }
}
