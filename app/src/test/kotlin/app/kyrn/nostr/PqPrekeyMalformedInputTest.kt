package app.kyrn.nostr

import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64
import java.util.Random

private const val NOW = 1_800_000_000L
private const val SEED = 20261210L
private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"

class PqPrekeyMalformedInputTest {
    private val identity = NostrIdentity.generate()
    private val goodKey = PqKeys.publicKeyFor(ByteArray(32) { it.toByte() }, ByteArray(32) { (it + 32).toByte() })
    private val goodContent = Base64.getEncoder().encodeToString(goodKey)
    private val defaultTags = listOf(listOf("d", PqPrekey.D_TAG), listOf("v", PqPrekey.VERSION))
    private val plainGson = GsonBuilder().disableHtmlEscaping().create()
    private val goodJson = signed()
    private val goodResult = PqPrekey.verify(goodJson, identity.publicKeyHex, NOW)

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

    private fun assertRejected(message: String, result: PqPrekey.Result) {
        assertTrue("$message: got $result", result is PqPrekey.Result.Rejected)
    }

    private fun randomPrintable(rnd: Random, n: Int): String =
        String(CharArray(n) { (32 + rnd.nextInt(95)).toChar() })

    private fun randomShort(rnd: Random): String =
        String(CharArray(rnd.nextInt(9)) { (32 + rnd.nextInt(95)).toChar() })

    private fun editJson(json: String, edit: (JsonObject) -> Unit): String {
        val obj = Gson().fromJson(json, JsonObject::class.java)
        edit(obj)
        return plainGson.toJson(obj)
    }

    private fun jsonElement(text: String): JsonElement = Gson().fromJson(text, JsonElement::class.java)

    @Test
    fun singleCharMutationsNeverAcceptAWrongKey() {
        val good = goodJson
        val rnd = Random(SEED)
        var rejected = 0
        repeat(3000) {
            val i = rnd.nextInt(good.length)
            val c = (32 + rnd.nextInt(95)).toChar()
            if (c == good[i]) return@repeat
            val mutated = good.substring(0, i) + c + good.substring(i + 1)
            val result = verify(mutated)
            if (result is PqPrekey.Result.Accepted) {
                val ok = goodResult is PqPrekey.Result.Accepted &&
                    result.publicKey.contentEquals(goodResult.publicKey) &&
                    result.eventId == goodResult.eventId
                assertTrue("mutation at $i was accepted with a different key or id", ok)
            } else {
                rejected++
            }
        }
        assertTrue("rejected=$rejected", rejected > 2800)
    }

    @Test
    fun everyPrefixIsRejected() {
        val good = goodJson
        assertTrue(goodResult is PqPrekey.Result.Accepted)
        var len = 0
        while (len < good.length) {
            assertRejected("prefix length $len", verify(good.substring(0, len)))
            len += 7
        }
    }

    @Test
    fun randomPrintableStringsAreRejected() {
        val rnd = Random(SEED)
        repeat(1000) {
            val input = randomPrintable(rnd, rnd.nextInt(3001))
            assertRejected("input [$input]", verify(input))
        }
    }

    @Test
    fun tagShapeMutationsFollowTheRules() {
        val base = listOf(listOf("d", PqPrekey.D_TAG), listOf("v", PqPrekey.VERSION), listOf("alt", "x"))
        val rnd = Random(SEED)
        repeat(1500) {
            val tags = mutateTags(rnd, base)
            val expectAccepted = tags.size <= 40 &&
                tags.count { it.firstOrNull() == "d" } == 1 &&
                tags.contains(listOf("d", PqPrekey.D_TAG)) &&
                tags.count { it.firstOrNull() == "v" } == 1 &&
                tags.contains(listOf("v", PqPrekey.VERSION))
            val result = verify(signed(tags = tags))
            if (expectAccepted) {
                assertTrue("expected accepted for $tags, got $result", result is PqPrekey.Result.Accepted)
            } else {
                assertRejected("tags $tags", result)
            }
        }
    }

    private fun mutateTags(rnd: Random, base: List<List<String>>): List<List<String>> {
        val tags = base.toMutableList()
        when (rnd.nextInt(6)) {
            0 -> tags.removeAt(rnd.nextInt(tags.size))
            1 -> tags.add(tags[rnd.nextInt(tags.size)])
            2 -> tags[rnd.nextInt(tags.size)] = List(rnd.nextInt(5)) { randomShort(rnd) }
            3 -> repeat(40) { tags.add(listOf("junk", randomShort(rnd))) }
            4 -> {
                val i = tags.indexOfFirst { it.firstOrNull() == "d" }
                tags[i] = listOf("d", randomShort(rnd))
            }
            else -> {
                val i = tags.indexOfFirst { it.firstOrNull() == "v" }
                tags[i] = listOf("v", randomShort(rnd))
            }
        }
        return tags
    }

    private fun mutateContent(rnd: Random, base: String): String {
        val sb = StringBuilder(base)
        when (rnd.nextInt(5)) {
            0 -> sb.setCharAt(rnd.nextInt(sb.length), B64[rnd.nextInt(B64.length)])
            1 -> sb.deleteCharAt(rnd.nextInt(sb.length))
            2 -> sb.insert(rnd.nextInt(sb.length + 1), B64[rnd.nextInt(B64.length)])
            3 -> sb.insert(rnd.nextInt(sb.length + 1), if (rnd.nextBoolean()) ' ' else '\n')
            else -> return String(CharArray(rnd.nextInt(2001)) { B64[rnd.nextInt(B64.length)] })
        }
        return sb.toString()
    }

    private fun expectedContentReason(content: String): PqPrekey.Reason? {
        val bytes = try {
            Base64.getDecoder().decode(content)
        } catch (_: IllegalArgumentException) {
            return PqPrekey.Reason.BAD_CONTENT
        }
        if (bytes.size != PqKeys.PUBLIC_KEY_BYTES) return PqPrekey.Reason.BAD_CONTENT
        if (Base64.getEncoder().encodeToString(bytes) != content) return PqPrekey.Reason.BAD_CONTENT
        if (PqKeys.parsePublicKey(bytes) == null) return PqPrekey.Reason.BAD_KEY
        return null
    }

    @Test
    fun contentMutationsFollowTheRules() {
        val rnd = Random(SEED)
        repeat(1500) {
            val content = mutateContent(rnd, goodContent)
            val result = verify(signed(content = content))
            val reason = expectedContentReason(content)
            if (reason == null) {
                val accepted = result as? PqPrekey.Result.Accepted
                assertTrue("expected accepted, got $result", accepted != null)
                assertTrue(accepted!!.publicKey.contentEquals(Base64.getDecoder().decode(content)))
            } else {
                assertEquals(PqPrekey.Result.Rejected(reason), result)
            }
        }
    }

    @Test
    fun wrongKindsAreRejected() {
        val kinds = listOf(0, 1, 3, 10050, 30077, 30079, 31078, 1059)
        for (kind in kinds) {
            assertEquals(
                "kind $kind",
                PqPrekey.Result.Rejected(PqPrekey.Reason.WRONG_KIND),
                verify(signed(kind = kind))
            )
        }
    }

    @Test
    fun oversizedContentIsRejected() {
        assertEquals(
            PqPrekey.Result.Rejected(PqPrekey.Reason.TOO_LARGE),
            verify(signed(content = "A".repeat(20_000)))
        )
    }

    @Test
    fun createdAtExtremesAreRejectedOrAcceptedAsExpected() {
        assertTrue("createdAt 0 is a valid past time", verify(signed(createdAt = 0)) is PqPrekey.Result.Accepted)
        assertRejected("Int.MAX_VALUE", verify(signed(createdAt = Int.MAX_VALUE)))
        assertRejected("string 1e9", verify(editJson(goodJson) { it.addProperty("created_at", "1e9") }))
        assertRejected(
            "14-digit created_at",
            verify(editJson(goodJson) { it.addProperty("created_at", 99_999_999_999_999L) })
        )
    }

    @Test
    fun tagsAsObjectIsRejected() {
        assertRejected("tags as object", verify(editJson(goodJson) { it.add("tags", jsonElement("{}")) }))
    }
}
