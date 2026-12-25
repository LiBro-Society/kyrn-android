package app.kyrn.nostr

import com.google.gson.Gson
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

private const val SEED = 0x5EED17L
private const val B64 = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/"
private const val JSON_CHARS = "{}[]\":,.-+eE0123456789 \\abcdefghijklmnopqrstuvwxyz"
private val PUBKEY_HEX = Regex("^[0-9a-f]{64}$")

private fun between(rnd: Random, lo: Int, hi: Int): Int = lo + rnd.nextInt(hi - lo)

private fun randomChars(rnd: Random, alphabet: String, n: Int): String =
    String(CharArray(n) { alphabet[rnd.nextInt(alphabet.length)] })

private fun randomPrintable(rnd: Random, n: Int): String =
    String(CharArray(n) { (32 + rnd.nextInt(95)).toChar() })

private fun flipChars(rnd: Random, s: String, alphabet: String): String {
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

private fun editJson(json: String, edit: (JsonObject) -> Unit): String {
    val obj = JsonParser.parseString(json).asJsonObject
    edit(obj)
    return obj.toString()
}

private fun sameValue(a: String, b: String): Boolean =
    try {
        JsonParser.parseString(a) == JsonParser.parseString(b)
    } catch (_: Exception) {
        false
    }

class Nip17MalformedInputTest {
    private val gson = Gson()
    private val sender = NostrIdentity.generate()
    private val recipient = NostrIdentity.generate()
    private val senderPriv = sender.privateKeyHex.hexToByteArray()
    private val rumor = Nip17TestWraps.rumor(sender.publicKeyHex, recipient.publicKeyHex, "malformed input base text")
    private val rumorJson = gson.toJson(rumor)
    private val sealContentValid = Nip17TestWraps.nip44Encrypt(rumorJson, recipient.publicKeyHex, senderPriv)
    private val validSealJson = gson.toJson(Nip17TestWraps.sealWithContent(sender, sealContentValid))

    private fun cipherFor(text: String): Nip17TestWraps.Cipher =
        if (text.isEmpty()) Nip17TestWraps.Cipher.LEGACY_V2 else Nip17TestWraps.Cipher.NIP44_V2

    private fun openOrThrow(signer: NostrEventSigner, wrap: NostrEvent, label: String): NostrEvent? =
        try {
            Nip17Cipher.decryptPrivateMessageRumor(wrap, signer)
        } catch (t: Throwable) {
            throw AssertionError("[$label] threw ${t.javaClass.name}: ${t.message}", t)
        }

    private fun assertRejected(signer: NostrEventSigner, wrap: NostrEvent, label: String) {
        assertNull("[$label] accepted a malformed input", openOrThrow(signer, wrap, label))
    }

    private fun fixedRumorEdits(): List<String> = listOf(
        editJson(rumorJson) { it.addProperty("created_at", "123") },
        editJson(rumorJson) { it.addProperty("created_at", 1.5) },
        editJson(rumorJson) { it.addProperty("created_at", 99_999_999_999L) },
        editJson(rumorJson) { it.addProperty("kind", 14.5) },
        editJson(rumorJson) { it.addProperty("kind", 70_000) },
        editJson(rumorJson) { it.addProperty("kind", -1) },
        editJson(rumorJson) { it.addProperty("pubkey", sender.publicKeyHex.uppercase()) },
        editJson(rumorJson) { it.addProperty("pubkey", sender.publicKeyHex.substring(0, 63)) },
        editJson(rumorJson) { it.remove("content") },
        editJson(rumorJson) { it.addProperty("content", 5) },
        editJson(rumorJson) { it.add("tags", JsonParser.parseString("[[1,2]]")) },
        editJson(rumorJson) { it.add("tags", JsonParser.parseString("[[\"p\",null]]")) },
        editJson(rumorJson) { it.add("tags", JsonParser.parseString("[\"p\"]")) },
        editJson(rumorJson) { it.add("tags", JsonParser.parseString("{\"a\":1}")) }
    )

    private fun randomJsonLike(rnd: Random): String {
        val tokens = listOf(
            "{", "}", "[", "]", ":", ",", "\"pubkey\"", "\"kind\"", "\"created_at\"", "\"tags\"",
            "\"content\"", "\"sig\"", "\"id\"", "1", "-1", "14", "\"x\"", "null", "true",
            "\"${sender.publicKeyHex}\""
        )
        return buildString { repeat(between(rnd, 1, 30)) { append(tokens[rnd.nextInt(tokens.size)]) } }
    }

    @Test
    fun wrapContentMutations() {
        val original = Nip17TestWraps.wrapRumor(rumor, sender, recipient.publicKeyHex).content
        val freshWrapPriv = NostrKeyCrypto.generateKeyPair().first
        val rnd = Random(SEED)
        val cases = mutableListOf(
            "", "A".repeat(200_000), "v2:$original", "pq1:$original", "#$original", "v3:$original"
        )
        while (cases.size < 1500) {
            val bad = when (rnd.nextInt(3)) {
                0 -> flipChars(rnd, original, B64)
                1 -> original.substring(0, rnd.nextInt(original.length))
                else -> original + randomChars(rnd, B64, between(rnd, 1, 9))
            }
            if (bad != original) cases += bad
        }
        recipient.eventSigner().use { signer ->
            cases.forEachIndexed { i, bad ->
                val wrap = Nip17TestWraps.wrapWithContent(recipient.publicKeyHex, freshWrapPriv, bad)
                assertRejected(signer, wrap, "wrap content $i len ${bad.length}")
            }
        }
    }

    @Test
    fun sealContentMutations() {
        val rnd = Random(SEED)
        val mutated = ArrayList<String>()
        while (mutated.size < 1000) {
            val bad = mutateOnce(rnd, sealContentValid, B64)
            if (bad != sealContentValid) mutated += bad
        }
        val cases = listOf("v2:" + "garbage".repeat(8), "pq1:$sealContentValid") + mutated
        recipient.eventSigner().use { signer ->
            cases.forEachIndexed { i, bad ->
                val seal = Nip17TestWraps.sealWithContent(sender, bad)
                val wrap = Nip17TestWraps.wrapSealJson(gson.toJson(seal), recipient.publicKeyHex)
                assertRejected(signer, wrap, "seal content $i len ${bad.length}")
            }
        }
    }

    @Test
    fun sealJsonMutations() {
        val rnd = Random(SEED)
        val mutated = ArrayList<String>()
        while (mutated.size < 1000) {
            val bad = mutateOnce(rnd, validSealJson, JSON_CHARS)
            if (bad != validSealJson && !sameValue(bad, validSealJson)) mutated += bad
        }
        val fixed = listOf(
            "",
            "null",
            "[]",
            "{}",
            "\"str\"",
            editJson(validSealJson) { it.addProperty("kind", 14) },
            editJson(validSealJson) { it.addProperty("kind", "13") },
            editJson(validSealJson) { it.addProperty("created_at", "1700000000") },
            editJson(validSealJson) { it.addProperty("tags", "x") },
            editJson(validSealJson) { it.remove("sig") },
            "[".repeat(300),
            "[".repeat(5000)
        )
        recipient.eventSigner().use { signer ->
            (fixed + mutated).forEachIndexed { i, bad ->
                val wrap = Nip17TestWraps.wrapSealJson(bad, recipient.publicKeyHex, cipherFor(bad))
                assertRejected(signer, wrap, "seal json $i len ${bad.length}: ${bad.take(2000)}")
            }
        }
    }

    @Test
    fun rumorJsonMutations() {
        val rnd = Random(SEED)
        recipient.eventSigner().use { signer ->
            repeat(1000) { i ->
                val bad = mutateOnce(rnd, rumorJson, JSON_CHARS)
                val wrap = Nip17TestWraps.wrapRumorJson(
                    bad, sender, recipient.publicKeyHex, sealCipher = cipherFor(bad)
                )
                val opened = openOrThrow(signer, wrap, "rumor mutation $i")
                if (opened != null) {
                    assertEquals("[rumor mutation $i] pubkey", sender.publicKeyHex, opened.pubkey)
                    assertTrue(
                        "[rumor mutation $i] kind ${opened.kind}",
                        opened.kind == NostrKind.DIRECT_MESSAGE || opened.kind == NostrKind.FILE_MESSAGE
                    )
                }
            }
            fixedRumorEdits().forEachIndexed { i, bad ->
                val wrap = Nip17TestWraps.wrapRumorJson(bad, sender, recipient.publicKeyHex)
                assertRejected(signer, wrap, "rumor fixed $i")
            }
        }
    }

    @Test
    fun parseInnerEventFuzz() {
        val rnd = Random(SEED)
        repeat(4000) { i ->
            val input = when {
                i < 2500 -> mutateOnce(rnd, rumorJson, JSON_CHARS)
                i < 3500 -> randomPrintable(rnd, between(rnd, 0, 200))
                else -> randomJsonLike(rnd)
            }
            val ev = try {
                Nip17Cipher.parseInnerEvent(input)
            } catch (t: Throwable) {
                throw AssertionError("[case $i] threw ${t.javaClass.name}: ${t.message}", t)
            }
            if (ev != null) {
                assertTrue("[case $i] pubkey ${ev.pubkey}", PUBKEY_HEX.matches(ev.pubkey))
                assertTrue("[case $i] kind ${ev.kind}", ev.kind in 0..65535)
                assertTrue("[case $i] created_at ${ev.createdAt}", ev.createdAt >= 0)
            }
        }
    }

    @Test
    fun parseInnerEventShapes() {
        val nullCases = fixedRumorEdits() + listOf(
            "{",
            "[]",
            "1",
            "{\"pubkey\":null}",
            editJson(rumorJson) { it.addProperty("sig", 5) }
        )
        nullCases.forEachIndexed { i, json ->
            assertNull("[shape $i] accepted", Nip17Cipher.parseInnerEvent(json))
        }
        assertNotNull("valid rumor", Nip17Cipher.parseInnerEvent(rumorJson))
        val noTags = Nip17Cipher.parseInnerEvent(editJson(rumorJson) { it.remove("tags") })
        assertNull("rumor without tags", noTags)
        val nullSig = Nip17Cipher.parseInnerEvent(editJson(rumorJson) { it.add("sig", com.google.gson.JsonNull.INSTANCE) })
        assertNotNull("rumor with sig null", nullSig)
        assertNull("sig null stays null", nullSig!!.sig)
    }
}
