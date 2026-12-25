package app.kyrn.gateway

import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrIdentity
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.Nip17TestWraps
import com.google.gson.Gson
import com.google.gson.JsonNull
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import java.util.Random

private const val SEED = 1059L
private const val SEVEN_DAYS = 7L * 24L * 3600L
private const val JSON_CHARS = "{}[]\":,.-+eE0123456789 \\abcdefghijklmnopqrstuvwxyz"

private fun between(rnd: Random, lo: Int, hi: Int): Int = lo + rnd.nextInt(hi - lo)

private fun randomChars(rnd: Random, alphabet: String, n: Int): String =
    String(CharArray(n) { alphabet[rnd.nextInt(alphabet.length)] })

private fun mutateJson(rnd: Random, s: String): String {
    if (s.isEmpty()) return randomChars(rnd, JSON_CHARS, 1)
    return when (rnd.nextInt(3)) {
        0 -> {
            val chars = s.toCharArray()
            repeat(between(rnd, 1, 4)) { chars[rnd.nextInt(chars.size)] = JSON_CHARS[rnd.nextInt(JSON_CHARS.length)] }
            String(chars)
        }
        1 -> s.substring(0, rnd.nextInt(s.length))
        else -> {
            val i = rnd.nextInt(s.length)
            s.substring(0, i) + s.substring(i + 1)
        }
    }
}

private fun editJson(json: String, edit: (JsonObject) -> Unit): String {
    val obj = JsonParser.parseString(json).asJsonObject
    edit(obj)
    return obj.toString()
}

class GiftWrapNormalizeTest {
    private val gson = Gson()
    private val sender = NostrIdentity.generate()
    private val recipient = NostrIdentity.generate()
    private val rumor = Nip17TestWraps.rumor(sender.publicKeyHex, recipient.publicKeyHex, "gift wrap normalize base")
    private val validWrap = Nip17TestWraps.wrapRumor(rumor, sender, recipient.publicKeyHex)
    private val validJson = gson.toJson(validWrap)

    private fun nowSec(): Long = System.currentTimeMillis() / 1000L

    private fun wrapWith(content: String): NostrEvent =
        Nip17TestWraps.wrapWithContent(recipient.publicKeyHex, NostrKeyCrypto.generateKeyPair().first, content)

    private fun normalizeOrThrow(ev: NostrEvent, now: Long, label: String): NostrEvent? =
        try {
            GatewayDownlinkController.normalizeGiftWrap(ev, now)
        } catch (t: Throwable) {
            throw AssertionError("[$label] threw ${t.javaClass.name}: ${t.message}", t)
        }

    @Test
    fun acceptsAllThreeFormats() {
        val now = nowSec()
        val v2 = wrapWith("v2:" + "QUJDREVGR0hJSktMTU5PUA")
        val pq1 = wrapWith("pq1:" + "AAECAwQFBgcICQoLDA0ODw==")
        assertNotNull("nip44", normalizeOrThrow(validWrap, now, "nip44"))
        assertNotNull("v2", normalizeOrThrow(v2, now, "v2"))
        assertNotNull("pq1", normalizeOrThrow(pq1, now, "pq1"))
    }

    @Test
    fun uppercaseTrimmed() {
        val now = nowSec()
        val messy = validWrap.copy(
            id = " " + validWrap.id.uppercase(),
            pubkey = validWrap.pubkey.uppercase(),
            sig = validWrap.sig!!.uppercase()
        )
        val out = normalizeOrThrow(messy, now, "uppercase")
        assertNotNull("normalized", out)
        assertEquals(validWrap.id, out!!.id)
        assertEquals(validWrap.pubkey, out.pubkey)
        assertEquals(validWrap.sig, out.sig)
    }

    @Test
    fun rejectsBadFields() {
        val now = nowSec()
        val nullTagJson = editJson(validJson) { it.add("tags", JsonParser.parseString("[null]")) }
        assertNull("fromJsonString rejects tags with a null entry", NostrEvent.fromJsonString(nullTagJson))
        val nullTag = gson.fromJson(nullTagJson, NostrEvent::class.java)
        assertNotNull("raw Gson tags with a null entry must parse for normalizeGiftWrap defense-in-depth", nullTag)
        val cases = listOf(
            "kind 14" to validWrap.copy(kind = NostrKind.DIRECT_MESSAGE),
            "kind 13" to validWrap.copy(kind = NostrKind.SEAL),
            "id 63 hex" to validWrap.copy(id = validWrap.id.substring(0, 63)),
            "id with g" to validWrap.copy(id = validWrap.id.substring(0, 63) + "g"),
            "pubkey 65 hex" to validWrap.copy(pubkey = validWrap.pubkey + "0"),
            "sig null" to validWrap.copy(sig = null),
            "sig 127 hex" to validWrap.copy(sig = validWrap.sig!!.substring(0, 127)),
            "empty content" to validWrap.copy(content = ""),
            "too old" to validWrap.copy(createdAt = (now - SEVEN_DAYS - 1).toInt()),
            "too future" to validWrap.copy(createdAt = (now + 901).toInt()),
            "null tag entry" to nullTag!!
        )
        cases.forEach { (label, ev) ->
            assertNull("rejects $label", normalizeOrThrow(ev, now, label))
        }
    }

    @Test
    fun gsonNulls() {
        val now = nowSec()
        val variants = mutableListOf<Pair<String, String>>()
        listOf("id", "pubkey", "content", "tags", "sig", "kind", "created_at").forEach { field ->
            variants += ("remove $field") to editJson(validJson) { it.remove(field) }
        }
        variants += ("content null") to editJson(validJson) { it.add("content", JsonNull.INSTANCE) }
        variants += ("tags null") to editJson(validJson) { it.add("tags", JsonNull.INSTANCE) }
        variants.forEach { (label, json) ->
            val ev = try {
                NostrEvent.fromJsonString(json)
            } catch (t: Throwable) {
                throw AssertionError("[$label] fromJsonString threw ${t.javaClass.name}", t)
            }
            if (ev != null) {
                assertNull("[$label] accepted", normalizeOrThrow(ev, now, label))
            }
        }
    }

    @Test
    fun fuzz() {
        val now = nowSec()
        val rnd = Random(SEED)
        repeat(3000) { i ->
            val bad = mutateJson(rnd, validJson)
            val ev = NostrEvent.fromJsonString(bad)
            if (ev != null) normalizeOrThrow(ev, now, "fuzz $i")
        }
    }
}
