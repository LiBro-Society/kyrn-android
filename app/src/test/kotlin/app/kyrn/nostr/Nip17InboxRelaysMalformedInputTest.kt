package app.kyrn.nostr

import com.google.gson.Gson
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

private const val SEED = 0x1A17L
private const val NOW = 1_700_000_000L
private const val HEX = "0123456789abcdef"
private const val JSON_CHARS = "{}[]\":,.-+eE0123456789 \\abcdefghijklmnopqrstuvwxyz"
private const val URL_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789.-_:/@?# "
private const val HOST_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"

private val LONG_URL = "wss://" + "a".repeat(4994)
private val UNICODE_SAMPLES = listOf(
    "wss://ré.example.com",
    "wss://日本.example.com",
    "wss://😀.example.com",
    "wss://\uD800.example.com",
    "\u0000\u0001\u007f",
    "wss://a.example.com\n"
)

private val REAL_VERIFIER: (NostrEvent) -> Boolean = { it.isValidSignature() }

private val ACCEPT_ALL: (NostrEvent) -> Boolean = { true }

private fun between(rnd: Random, lo: Int, hi: Int): Int = lo + rnd.nextInt(hi - lo)

private fun randomChars(rnd: Random, alphabet: String, n: Int): String =
    String(CharArray(n) { alphabet[rnd.nextInt(alphabet.length)] })

private fun randomPrintable(rnd: Random, n: Int): String =
    String(CharArray(n) { (32 + rnd.nextInt(95)).toChar() })

private fun flipChars(rnd: Random, s: String, alphabet: String): String {
    if (s.isEmpty()) return s
    val chars = s.toCharArray()
    repeat(between(rnd, 1, 4)) { chars[rnd.nextInt(chars.size)] = alphabet[rnd.nextInt(alphabet.length)] }
    return String(chars)
}

private fun mutateOnce(rnd: Random, s: String, alphabet: String): String {
    if (s.isEmpty()) return randomChars(rnd, alphabet, 1)
    return when (rnd.nextInt(5)) {
        0 -> flipChars(rnd, s, alphabet)
        1 -> s.substring(0, rnd.nextInt(s.length))
        2 -> s + randomChars(rnd, alphabet, between(rnd, 1, 9))
        3 -> {
            val i = rnd.nextInt(s.length)
            s.substring(0, i) + s.substring(i + 1)
        }
        else -> {
            val i = rnd.nextInt(s.length + 1)
            s.substring(0, i) + randomChars(rnd, alphabet, 1) + s.substring(i)
        }
    }
}

private fun randomElement(rnd: Random): String = when (rnd.nextInt(10)) {
    0 -> ""
    1 -> "relay"
    2 -> "wss://" + randomChars(rnd, URL_CHARS, between(rnd, 0, 30))
    3 -> "wss://" + randomChars(rnd, HOST_CHARS, between(rnd, 1, 12)) + ".example.com"
    4 -> LONG_URL
    5 -> UNICODE_SAMPLES[rnd.nextInt(UNICODE_SAMPLES.size)]
    6 -> randomPrintable(rnd, between(rnd, 1, 40))
    7 -> "wss://localhost"
    else -> randomChars(rnd, JSON_CHARS, between(rnd, 0, 20))
}

private fun randomTag(rnd: Random): List<String> {
    val size = between(rnd, 0, 6)
    return List(size) { i -> if (i == 0 && rnd.nextBoolean()) "relay" else randomElement(rnd) }
}

private fun assertWellFormed(label: String, result: List<String>?) {
    if (result == null) return
    assertTrue("[$label] list size ${result.size}", result.size <= 3)
    result.forEach { url ->
        assertTrue("[$label] prefix: ${url.take(60)}", url.startsWith("wss://"))
        assertTrue(
            "[$label] whitespace or control char: ${url.take(60)}",
            url.all { it.code > 0x20 && it.code != 0x7f && !it.isWhitespace() }
        )
        assertTrue("[$label] user info, query or fragment: ${url.take(60)}", url.none { it == '@' || it == '?' || it == '#' })
        assertEquals("[$label] not normalized", Nip17InboxRelays.normalizeRelayUrl(url), url)
    }
}

private fun checkCase(
    label: String,
    event: NostrEvent,
    expectedAuthor: String,
    verify: (NostrEvent) -> Boolean
): List<String>? {
    val result = try {
        Nip17InboxRelays.parseVerified(event, expectedAuthor, NOW, verify)
    } catch (t: Throwable) {
        throw AssertionError("[$label] threw ${t.javaClass.name}: ${t.message}", t)
    }
    assertWellFormed(label, result)
    return result
}

class Nip17InboxRelaysMalformedInputTest {
    private val author = NostrIdentity.generate()
    private val pk = author.publicKeyHex
    private val gson = Gson()

    private val baseTags = listOf(
        listOf("relay", "wss://relay.primal.net"),
        listOf("relay", "wss://nos.lol"),
        listOf("relay", "wss://extra.example.com")
    )

    private val base: NostrEvent = NostrEvent(
        pubkey = pk,
        createdAt = NOW.toInt(),
        kind = NostrKind.DM_RELAY_LIST,
        tags = baseTags,
        content = ""
    ).sign(author.privateKeyHex)

    @Test
    fun base_event_parses_before_mutation() {
        val result = Nip17InboxRelays.parseVerified(base, pk, NOW)
        assertEquals(baseTags.map { it[1] }, result)
    }

    @Test
    fun random_tag_lists_never_break_the_parser() {
        val rnd = Random(SEED)
        val cases = mutableListOf<List<List<String>>>(
            emptyList(),
            listOf(listOf("relay")),
            listOf(listOf("relay", LONG_URL), listOf("relay", LONG_URL)),
            listOf(listOf("relay", "wss://a.example.com\u0000")),
            List(200) { listOf("relay", "wss://h$it.example.com") }
        )
        while (cases.size < 1500) cases += List(between(rnd, 0, 201)) { randomTag(rnd) }
        cases.forEachIndexed { i, tags ->
            checkCase("tags $i", base.copy(tags = tags), pk, ACCEPT_ALL)
        }
    }

    @Test
    fun mutated_id_and_sig_are_rejected_when_changed() {
        val rnd = Random(SEED)
        val originalSig = base.sig!!
        repeat(300) { i ->
            val idBad = mutateOnce(rnd, base.id, HEX)
            val rId = checkCase("id mutation $i", base.copy(id = idBad), pk, REAL_VERIFIER)
            if (idBad != base.id) assertNull("[id mutation $i] accepted changed id", rId)

            val idTrunc = base.id.substring(0, rnd.nextInt(base.id.length))
            checkCase("id truncated $i", base.copy(id = idTrunc), pk, REAL_VERIFIER)

            val sigBad = mutateOnce(rnd, originalSig, HEX)
            val rSig = checkCase("sig mutation $i", base.copy(sig = sigBad), pk, REAL_VERIFIER)
            if (sigBad != originalSig) assertNull("[sig mutation $i] accepted changed sig", rSig)

            val sigTrunc = originalSig.substring(0, rnd.nextInt(originalSig.length))
            checkCase("sig truncated $i", base.copy(sig = sigTrunc), pk, REAL_VERIFIER)
        }
    }

    @Test
    fun random_kinds_are_rejected() {
        val rnd = Random(SEED)
        val kinds = mutableListOf(
            0, 1, 14, -1, 10049, 10051, 10002, 65535, Int.MAX_VALUE, Int.MIN_VALUE
        )
        while (kinds.size < 300) kinds += rnd.nextInt()
        kinds.filter { it != NostrKind.DM_RELAY_LIST }.forEachIndexed { i, kind ->
            val result = checkCase("kind $i = $kind", base.copy(kind = kind), pk, REAL_VERIFIER)
            assertNull("[kind $i = $kind] accepted", result)
        }
    }

    @Test
    fun random_pubkeys_and_expected_authors_are_rejected() {
        val rnd = Random(SEED)
        val pubkeys = mutableListOf(
            pk.uppercase(), pk + "0", pk.substring(1), pk.substring(0, 63), "", "zz", "00".repeat(32)
        )
        repeat(300) {
            pubkeys += when (rnd.nextInt(3)) {
                0 -> randomChars(rnd, HEX, 64)
                1 -> mutateOnce(rnd, pk, "${HEX}GZ")
                else -> randomChars(rnd, "ABCDEF0123456789xyz", between(rnd, 0, 70))
            }
        }
        pubkeys.forEachIndexed { i, pubkey ->
            val result = checkCase("pubkey $i", base.copy(pubkey = pubkey), pk, REAL_VERIFIER)
            if (pubkey != pk) assertNull("[pubkey $i] accepted", result)
        }

        val authors = mutableListOf("", "xyz", "g".repeat(64), pk.substring(0, 63), pk + "0")
        repeat(200) { authors += mutateOnce(rnd, pk, "${HEX}GZ") }
        authors.forEachIndexed { i, expected ->
            val result = checkCase("author $i", base, expected, REAL_VERIFIER)
            if (expected.trim().lowercase() != pk) assertNull("[author $i] accepted", result)
        }
    }

    @Test
    fun random_created_at_is_bounded() {
        val rnd = Random(SEED)
        val values = mutableListOf(-1, Int.MIN_VALUE, Int.MAX_VALUE, NOW.toInt(), NOW.toInt() + 900, NOW.toInt() + 901)
        repeat(300) {
            values += if (rnd.nextBoolean()) rnd.nextInt() else NOW.toInt() + rnd.nextInt(2000)
        }
        values.forEachIndexed { i, createdAt ->
            val result = checkCase("created_at $i = $createdAt", base.copy(createdAt = createdAt), pk, ACCEPT_ALL)
            if (createdAt < 0 || createdAt.toLong() > NOW + 900) {
                assertNull("[created_at $i = $createdAt] accepted", result)
            }
        }
    }

    private fun checkParsedJson(label: String, text: String) {
        val parsed: NostrEvent? = try {
            gson.fromJson(text, NostrEvent::class.java)
        } catch (_: JsonParseException) {
            null
        }
        if (parsed != null) {
            checkCase("$label (verifier)", parsed, pk, REAL_VERIFIER)
            checkCase("$label (tags only)", parsed, pk, ACCEPT_ALL)
        }
    }

    @Test
    fun gson_mutated_json_never_breaks_the_parser() {
        val rnd = Random(SEED)
        val json = gson.toJson(base)
        val fields = listOf("tags", "id", "sig", "pubkey")
        val replacements = listOf("null", "[null]", "[[null,null]]", "{}")
        repeat(1000) { i ->
            val text = when (i % 4) {
                0 -> json.substring(0, rnd.nextInt(json.length))
                1 -> mutateOnce(rnd, json, JSON_CHARS)
                2 -> JsonParser.parseString(json).asJsonObject.apply {
                    remove(fields[rnd.nextInt(fields.size)])
                }.toString()
                else -> JsonParser.parseString(json).asJsonObject.apply {
                    add("tags", JsonParser.parseString(replacements[rnd.nextInt(replacements.size)]))
                }.toString()
            }
            checkParsedJson("gson case $i", text)
        }
    }

    @Test
    fun gson_shape_mutations_of_tags_and_fields() {
        val tagShapes = listOf(
            "null", "[null]", "[[null,null]]", "{}", "[[]]", "[[\"relay\"]]",
            "[[\"relay\",null]]", "\"relay\"", "[\"relay\"]", "[[\"relay\",\"wss://a.example.com\"]]"
        )
        tagShapes.forEachIndexed { i, shape ->
            val text = JsonParser.parseString(gson.toJson(base)).asJsonObject.apply {
                add("tags", JsonParser.parseString(shape))
            }.toString()
            checkParsedJson("tag shape $i $shape", text)
        }

        listOf("id", "sig", "pubkey", "kind", "created_at").forEach { field ->
            val text = JsonParser.parseString(gson.toJson(base)).asJsonObject.apply { remove(field) }.toString()
            val parsed: NostrEvent? = try {
                gson.fromJson(text, NostrEvent::class.java)
            } catch (_: JsonParseException) {
                null
            }
            val result = parsed?.let { checkCase("removed $field", it, pk, REAL_VERIFIER) }
            assertNull("[removed $field] accepted", result)
        }
    }

    @Test(timeout = 5000)
    fun oversized_relay_list_returns_three_quickly() {
        val tags = List(10_000) { listOf("relay", "wss://relay$it.example.com") }
        val event = NostrEvent(
            pubkey = pk,
            createdAt = NOW.toInt(),
            kind = NostrKind.DM_RELAY_LIST,
            tags = tags,
            content = ""
        ).sign(author.privateKeyHex)
        val result = checkCase("oversized", event, pk, REAL_VERIFIER)
        assertNotNull("oversized list rejected", result)
        assertEquals(3, result!!.size)
    }
}
