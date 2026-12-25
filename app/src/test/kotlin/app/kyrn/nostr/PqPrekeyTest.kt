package app.kyrn.nostr

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

private const val NOW = 1_800_000_000L
private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

class PqPrekeyTest {
    private val identity = NostrIdentity.generate()
    private val goodKey = PqKeys.publicKeyFor(ByteArray(32) { it.toByte() }, ByteArray(32) { (it + 32).toByte() })
    private val goodContent = Base64.getEncoder().encodeToString(goodKey)
    private val defaultTags = listOf(listOf("d", PqPrekey.D_TAG), listOf("v", PqPrekey.VERSION))
    private val plainGson = GsonBuilder().disableHtmlEscaping().create()
    private val idA = "a".repeat(64)
    private val idB = "b".repeat(64)

    private fun signedEvent(
        kind: Int = PqPrekey.KIND,
        tags: List<List<String>> = defaultTags,
        createdAt: Int = NOW.toInt(),
        content: String = goodContent,
        signer: NostrIdentity = identity
    ): NostrEvent = NostrEvent(
        pubkey = signer.publicKeyHex,
        createdAt = createdAt,
        kind = kind,
        tags = tags,
        content = content
    ).sign(signer.privateKeyHex)

    private fun signed(
        kind: Int = PqPrekey.KIND,
        tags: List<List<String>> = defaultTags,
        createdAt: Int = NOW.toInt(),
        content: String = goodContent,
        signer: NostrIdentity = identity
    ): String = PqPrekey.toJson(signedEvent(kind, tags, createdAt, content, signer))

    private fun verify(json: String?): PqPrekey.Result = PqPrekey.verify(json, identity.publicKeyHex, NOW)

    private fun editJson(json: String, edit: (JsonObject) -> Unit): String {
        val obj = Gson().fromJson(json, JsonObject::class.java)
        edit(obj)
        return plainGson.toJson(obj)
    }

    private fun jsonElement(text: String): JsonElement = Gson().fromJson(text, JsonElement::class.java)

    private fun accepted(key: ByteArray, createdAt: Long, id: String) = PqPrekey.Result.Accepted(key, createdAt, id)

    private fun keyWithStandardSymbols(): ByteArray {
        for (i in 0 until 64) {
            val key = PqKeys.publicKeyFor(ByteArray(32) { (it + i).toByte() }, ByteArray(32) { (it + 32).toByte() })
            if (Base64.getEncoder().encodeToString(key).any { it == '+' || it == '/' }) return key
        }
        error("no test key with '+' or '/' in its base64")
    }

    @Test
    fun goodEventIsAccepted() {
        val event = signedEvent()
        val result = verify(PqPrekey.toJson(event))
        assertTrue("got $result", result is PqPrekey.Result.Accepted)
        result as PqPrekey.Result.Accepted
        assertTrue(result.publicKey.contentEquals(goodKey))
        assertEquals(NOW, result.createdAt)
        assertEquals(event.id, result.eventId)
    }

    @Test
    fun builtEventIsAccepted() {
        val event = identity.eventSigner().use { signer -> PqPrekey.build(signer, goodKey, NOW.toInt()) }
        assertEquals(PqPrekey.KIND, event.kind)
        assertEquals(listOf(listOf("d", "pqdm-mlkem768"), listOf("v", "1")), event.tags)
        val result = PqPrekey.verify(event, identity.publicKeyHex, NOW)
        assertTrue("got $result", result is PqPrekey.Result.Accepted)
        assertTrue((result as PqPrekey.Result.Accepted).publicKey.contentEquals(goodKey))
    }

    @Test(expected = IllegalArgumentException::class)
    fun templateRejectsWrongKeySize() {
        PqPrekey.template(identity.publicKeyHex, goodKey.copyOf(1183), NOW.toInt())
    }

    @Test
    fun tooLargeIsRejected() {
        val json = signed(tags = defaultTags + listOf(listOf("x", "a".repeat(17_000))))
        assertEquals(PqPrekey.Result.Rejected(PqPrekey.Reason.TOO_LARGE), verify(json))
    }

    @Test
    fun notJsonIsRejected() {
        val reject = PqPrekey.Result.Rejected(PqPrekey.Reason.NOT_JSON)
        assertEquals(reject, verify(""))
        assertEquals(reject, verify("{"))
        assertEquals(reject, verify("[]"))
        assertEquals(reject, verify("null"))
        assertEquals(reject, verify(signed() + " {}"))
        val nothing: String? = null
        assertEquals(reject, verify(nothing))
    }

    @Test
    fun badFieldsAreRejected() {
        val reject = PqPrekey.Result.Rejected(PqPrekey.Reason.BAD_FIELDS)
        val good = signed()
        val sig = signedEvent().sig!!
        assertEquals(reject, verify(editJson(good) { it.remove("id") }))
        assertEquals(reject, verify(editJson(good) { it.addProperty("created_at", "1800000000") }))
        assertEquals(reject, verify(editJson(good) { it.addProperty("created_at", -1) }))
        assertEquals(reject, verify(editJson(good) { it.addProperty("created_at", 1.5) }))
        assertEquals(reject, verify(editJson(good) { it.addProperty("kind", "30078") }))
        assertEquals(reject, verify(editJson(good) { it.addProperty("sig", sig.uppercase()) }))
        assertEquals(
            reject,
            verify(editJson(good) { it.add("tags", jsonElement("[[\"d\",\"pqdm-mlkem768\"],[\"v\",1]]")) })
        )
        assertEquals(reject, verify(editJson(good) { it.addProperty("tags", "x") }))
    }

    @Test
    fun tooManyTagsIsRejected() {
        val tags = defaultTags + List(39) { listOf("x", "y") }
        assertEquals(PqPrekey.Result.Rejected(PqPrekey.Reason.TOO_MANY_TAGS), verify(signed(tags = tags)))
    }

    @Test
    fun wrongKindIsRejected() {
        assertEquals(
            PqPrekey.Result.Rejected(PqPrekey.Reason.WRONG_KIND),
            verify(signed(kind = 30079))
        )
    }

    @Test
    fun wrongAuthorIsRejected() {
        val other = NostrIdentity.generate()
        val json = signed(signer = other)
        assertEquals(
            PqPrekey.Result.Rejected(PqPrekey.Reason.WRONG_AUTHOR),
            PqPrekey.verify(json, identity.publicKeyHex, NOW)
        )
        assertEquals(
            PqPrekey.Result.Rejected(PqPrekey.Reason.WRONG_AUTHOR),
            PqPrekey.verify(signed(), "zz", NOW)
        )
    }

    @Test
    fun badDTagIsRejected() {
        val reject = PqPrekey.Result.Rejected(PqPrekey.Reason.BAD_D_TAG)
        assertEquals(reject, verify(signed(tags = listOf(listOf("v", PqPrekey.VERSION)))))
        assertEquals(
            reject,
            verify(signed(tags = listOf(listOf("d", "pqdm-mlkem768 "), listOf("v", PqPrekey.VERSION))))
        )
        assertEquals(
            reject,
            verify(signed(tags = listOf(listOf("d", "pqdm-mlkem768", "x"), listOf("v", PqPrekey.VERSION))))
        )
        assertEquals(
            reject,
            verify(
                signed(
                    tags = listOf(
                        listOf("d", PqPrekey.D_TAG),
                        listOf("d", PqPrekey.D_TAG),
                        listOf("v", PqPrekey.VERSION)
                    )
                )
            )
        )
    }

    @Test
    fun badVersionIsRejected() {
        val reject = PqPrekey.Result.Rejected(PqPrekey.Reason.BAD_VERSION)
        assertEquals(reject, verify(signed(tags = listOf(listOf("d", PqPrekey.D_TAG)))))
        assertEquals(reject, verify(signed(tags = listOf(listOf("d", PqPrekey.D_TAG), listOf("v", "2")))))
        assertEquals(
            reject,
            verify(
                signed(
                    tags = listOf(
                        listOf("d", PqPrekey.D_TAG),
                        listOf("v", PqPrekey.VERSION),
                        listOf("v", PqPrekey.VERSION)
                    )
                )
            )
        )
        assertEquals(
            reject,
            verify(signed(tags = listOf(listOf("d", PqPrekey.D_TAG), listOf("v", PqPrekey.VERSION, "x"))))
        )
    }

    @Test
    fun inFutureIsRejectedBeyondSkew() {
        val skew = PqPrekey.MAX_FUTURE_SKEW_SEC
        assertEquals(
            PqPrekey.Result.Rejected(PqPrekey.Reason.IN_FUTURE),
            verify(signed(createdAt = (NOW + skew + 1).toInt()))
        )
        assertTrue(verify(signed(createdAt = (NOW + skew).toInt())) is PqPrekey.Result.Accepted)
    }

    @Test
    fun badContentIsRejected() {
        val reject = PqPrekey.Result.Rejected(PqPrekey.Reason.BAD_CONTENT)

        assertEquals(reject, verify(signed(content = "")))

        assertEquals(reject, verify(signed(content = Base64.getEncoder().encodeToString(goodKey.copyOf(1183)))))
        assertEquals(
            reject,
            verify(signed(content = Base64.getEncoder().encodeToString(goodKey + byteArrayOf(0))))
        )

        assertEquals(reject, verify(signed(content = goodContent.substring(0, 100) + "\n" + goodContent.substring(100))))

        val symbolKey = keyWithStandardSymbols()
        val standard = Base64.getEncoder().encodeToString(symbolKey)
        val urlSafe = standard.replace('+', '-').replace('/', '_')
        assertEquals(reject, verify(signed(content = urlSafe)))

        assertEquals(PqPrekey.CONTENT_CHARS, goodContent.length)
        assertEquals('=', goodContent.last())
        assertEquals(reject, verify(signed(content = goodContent.trimEnd('='))))

        val chars = goodContent.toCharArray()
        val i = PqPrekey.CONTENT_CHARS - 2
        chars[i] = B64[(B64.indexOf(chars[i]) and 3.inv()) or 1]
        assertEquals(reject, verify(signed(content = String(chars))))
    }

    @Test
    fun badKeyIsRejected() {
        val bad = goodKey.copyOf()
        bad[0] = 0xFF.toByte()
        bad[1] = (bad[1].toInt() or 0x0F).toByte()
        val content = Base64.getEncoder().encodeToString(bad)
        assertEquals(PqPrekey.Result.Rejected(PqPrekey.Reason.BAD_KEY), verify(signed(content = content)))
    }

    @Test
    fun badIdIsRejected() {
        val json = editJson(signed()) { it.addProperty("id", "0".repeat(64)) }
        assertEquals(PqPrekey.Result.Rejected(PqPrekey.Reason.BAD_ID), verify(json))
    }

    @Test
    fun badSignatureIsRejected() {
        val sig = signedEvent().sig!!
        val last = sig.last()
        val flipped = if (last == '0') '1' else '0'
        val json = editJson(signed()) { it.addProperty("sig", sig.dropLast(1) + flipped) }
        assertEquals(PqPrekey.Result.Rejected(PqPrekey.Reason.BAD_SIGNATURE), verify(json))
    }

    @Test
    fun unknownTagsAreIgnored() {
        val tags = defaultTags + listOf(listOf("alt", "x"))
        assertTrue(verify(signed(tags = tags)) is PqPrekey.Result.Accepted)
    }

    @Test
    fun isNewerFollowsCreatedAtThenLowerId() {
        assertTrue(PqPrekey.isNewer(null, accepted(goodKey, NOW, idA)))
        assertTrue(PqPrekey.isNewer(accepted(goodKey, NOW, idA), accepted(goodKey, NOW + 1, idA)))
        assertFalse(PqPrekey.isNewer(accepted(goodKey, NOW, idA), accepted(goodKey, NOW - 1, idA)))
        assertTrue(PqPrekey.isNewer(accepted(goodKey, NOW, idB), accepted(goodKey, NOW, idA)))
        assertFalse(PqPrekey.isNewer(accepted(goodKey, NOW, idA), accepted(goodKey, NOW, idB)))
        assertFalse(PqPrekey.isNewer(accepted(goodKey, NOW, idA), accepted(goodKey, NOW, idA)))
    }

    private fun decide(lookup: PqPrekeyLookup, published: Set<String> = emptySet(), takeOver: Boolean = false) =
        PqPrekeyLogic.decide(goodKey, lookup, NOW, published, takeOver)

    private val otherKey = goodKey.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }

    @Test
    fun decideRetriesWhenRelaysFail() {
        assertEquals(PqPrekeyLogic.Action.Retry, decide(PqPrekeyLookup.Failed))
        assertEquals(PqPrekeyLogic.Action.Retry, decide(PqPrekeyLookup.Failed, takeOver = true))
    }

    @Test
    fun decidePublishesWhenRelaysHoldNone() {
        assertEquals(PqPrekeyLogic.Action.Publish(NOW.toInt()), decide(PqPrekeyLookup.None))
    }

    @Test
    fun decideKeepsSameKey() {
        val found = PqPrekeyLookup.Found(accepted(goodKey.copyOf(), NOW, idA))
        assertEquals(PqPrekeyLogic.Action.Keep, decide(found))
        assertEquals(PqPrekeyLogic.Action.Keep, decide(found, takeOver = true))
    }

    @Test
    fun decideReplacesOnlyKeysThisPhonePublished() {
        val otherHash = PqPrekeyLogic.keySha256(otherKey)
        val old = PqPrekeyLookup.Found(accepted(otherKey, NOW - 100, idA))
        assertEquals(PqPrekeyLogic.Action.Publish(NOW.toInt()), decide(old, setOf(otherHash)))
        val ahead = PqPrekeyLookup.Found(accepted(otherKey, NOW + 60, idA))
        assertEquals(PqPrekeyLogic.Action.Publish((NOW + 61).toInt()), decide(ahead, setOf(otherHash)))
        val atCap = PqPrekeyLookup.Found(accepted(otherKey, NOW + PqPrekeyLogic.MAX_PUBLISH_AHEAD_SEC, idA))
        assertEquals(PqPrekeyLogic.Action.Retry, decide(atCap, setOf(otherHash)))
        assertEquals(PqPrekeyLogic.Action.Retry, decide(atCap, takeOver = true))
        val farAhead = PqPrekeyLookup.Found(accepted(otherKey, NOW + 3600, idA))
        assertEquals(PqPrekeyLogic.Action.Retry, decide(farAhead, setOf(otherHash)))
        assertEquals(PqPrekeyLogic.Action.Retry, decide(farAhead, takeOver = true))
    }

    @Test
    fun decideLeavesForeignKeyAlone() {
        val found = PqPrekeyLookup.Found(accepted(otherKey, NOW - 100, idA))
        assertEquals(PqPrekeyLogic.Action.OwnedElsewhere, decide(found))
        assertEquals(
            PqPrekeyLogic.Action.OwnedElsewhere,
            decide(found, setOf(PqPrekeyLogic.keySha256(goodKey), "f".repeat(64)))
        )
    }

    @Test
    fun decideTakeOverReplacesForeignKey() {
        val found = PqPrekeyLookup.Found(accepted(otherKey, NOW - 100, idA))
        assertEquals(PqPrekeyLogic.Action.Publish(NOW.toInt()), decide(found, takeOver = true))
    }

    @Test
    fun keySha256IsLowercaseHexOfTheKey() {
        val hash = PqPrekeyLogic.keySha256(goodKey)
        assertEquals(64, hash.length)
        assertTrue(hash.all { it in "0123456789abcdef" })
        assertEquals(hash, PqPrekeyLogic.keySha256(goodKey.copyOf()))
        assertFalse(hash == PqPrekeyLogic.keySha256(otherKey))
    }

    @Test
    fun rememberKeepsNewestEightValidHashes() {
        val hashes = (0 until 10).map { i -> i.toString().repeat(64) }
        var list = emptyList<String>()
        hashes.forEach { list = PqPrekeyLogic.remember(list, it) }
        assertEquals(hashes.takeLast(8), list)
        list = PqPrekeyLogic.remember(list, hashes[4])
        assertEquals(hashes.drop(2).filter { it != hashes[4] } + hashes[4], list)
        assertEquals(listOf("a".repeat(64)), PqPrekeyLogic.remember(listOf("XYZ", "A".repeat(64)), "a".repeat(64)))
        assertEquals(emptyList<String>(), PqPrekeyLogic.remember(emptyList(), "not-a-hash"))
    }

    @Test
    fun publishTimeIsNewerButCappedAhead() {
        assertEquals(NOW.toInt(), PqPrekeyLogic.publishTime(NOW, NOW - 100))
        assertEquals((NOW + 61).toInt(), PqPrekeyLogic.publishTime(NOW, NOW + 60))
        assertEquals(
            (NOW + 14 * 60).toInt(),
            PqPrekeyLogic.publishTime(NOW, NOW + 3600)
        )
    }
}
