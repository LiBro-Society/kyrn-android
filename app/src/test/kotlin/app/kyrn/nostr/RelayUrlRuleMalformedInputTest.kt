package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

private const val SEED = 0x7E1AL
private const val MIN_CASES = 5000
private const val HOST_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789"
private const val LABEL_CHARS = "abcdefghijklmnopqrstuvwxyz0123456789-"
private const val WHITESPACE_CHARS = " \t\n\r\u000B\u000C"
private const val MUTATION_ALPHABET =
    "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-_:/@?# []%\\\t\n\u0000\u202E\u200B\u00E9"

private val VALID_URLS = listOf(
    "wss://relay.example.com",
    "wss://relay.example.com:7777/inbox",
    "wss://xn--bcher-kva.example",
    "wss://relay.primal.net/a/b"
)

private val BLOCKED_SUFFIXES = listOf(".local", ".localhost", ".onion", ".internal", ".lan", ".home.arpa")

private fun randomString(rnd: Random, alphabet: String, length: Int): String =
    String(CharArray(length) { alphabet[rnd.nextInt(alphabet.length)] })

private fun describe(input: String?): String =
    if (input == null) "null" else "[" + input.take(80).map { c ->
        if (c.code < 0x20 || c.code > 0x7e) "\\u%04x".format(c.code) else c.toString()
    }.joinToString("") + "]"

private fun mutate(rnd: Random, base: String): String {
    var out = base
    repeat(1 + rnd.nextInt(3)) {
        val c = MUTATION_ALPHABET[rnd.nextInt(MUTATION_ALPHABET.length)]
        out = when (rnd.nextInt(3)) {
            0 -> if (out.isEmpty()) c.toString() else {
                val i = rnd.nextInt(out.length)
                out.substring(0, i) + c + out.substring(i + 1)
            }
            1 -> if (out.isEmpty()) out else {
                val i = rnd.nextInt(out.length)
                out.substring(0, i) + out.substring(i + 1)
            }
            else -> {
                val i = rnd.nextInt(out.length + 1)
                out.substring(0, i) + c + out.substring(i)
            }
        }
    }
    return out
}

private fun randomHost(rnd: Random): String {
    val first = randomString(rnd, HOST_CHARS, 1 + rnd.nextInt(12))
    return if (rnd.nextBoolean()) first else first + "." + randomString(rnd, HOST_CHARS, 1 + rnd.nextInt(8))
}

private fun mutationCases(): List<String> {
    val rnd = Random(SEED)
    return List(2500) { mutate(rnd, VALID_URLS[rnd.nextInt(VALID_URLS.size)]) }
}

private fun truncationCases(): List<String> =
    VALID_URLS.flatMap { url -> (0..url.length).map { url.substring(0, it) } }

private fun ipv4Cases(): List<String> {
    val rnd = Random(SEED)
    return List(800) {
        val quad = (1..4).joinToString(".") { rnd.nextInt(256).toString() }
        val port = if (rnd.nextBoolean()) ":" + (1 + rnd.nextInt(65535)) else ""
        val path = if (rnd.nextBoolean()) "/" + randomString(rnd, HOST_CHARS, rnd.nextInt(6)) else ""
        "wss://$quad$port$path"
    }
}

private fun ipv6Cases(): List<String> {
    val rnd = Random(SEED)
    return List(300) {
        val body = randomString(rnd, "0123456789abcdef:.", 1 + rnd.nextInt(39))
        val port = if (rnd.nextBoolean()) ":" + (1 + rnd.nextInt(65535)) else ""
        "wss://[$body]$port"
    }
}

private fun blockedSuffixCases(): List<String> {
    val rnd = Random(SEED)
    return List(900) {
        val suffix = BLOCKED_SUFFIXES[rnd.nextInt(BLOCKED_SUFFIXES.size)]
        val port = if (rnd.nextBoolean()) ":" + (1 + rnd.nextInt(65535)) else ""
        "wss://" + randomHost(rnd) + suffix + port
    }
}

private fun wsSchemeCases(): List<String> {
    val rnd = Random(SEED)
    val prefixes = listOf("ws://", "WS://", "Ws://", " ws://", "ws:///", "ws:/")
    return List(500) {
        val prefix = prefixes[rnd.nextInt(prefixes.size)]
        prefix + randomHost(rnd) + ".example.com"
    }
}

private fun whitespaceCases(): List<String> {
    val rnd = Random(SEED)
    return List(200) { randomString(rnd, WHITESPACE_CHARS, rnd.nextInt(21)) }
}

private fun oversizedCases(): List<String> {
    val rnd = Random(SEED)
    val oversized = List(20) { "wss://" + randomString(rnd, LABEL_CHARS + ".", 10_000 - 6) }
    return oversized + listOf("a".repeat(10_000), "wss://" + "a.".repeat(4997))
}

private fun edgeCases(): List<String?> =
    listOf<String?>(null, "", " ", "\t", "\n", "\u0000", "wss://") + whitespaceCases() + oversizedCases()

private fun checkInvariants(input: String?) {
    val result = try {
        RelayUrlRule.normalize(input)
    } catch (t: Throwable) {
        throw AssertionError("normalize threw for ${describe(input)}: $t", t)
    }
    if (result == null) return
    val label = describe(result)
    assertTrue("prefix $label", result.startsWith("wss://"))
    assertTrue("length $label", result.length <= RelayUrlRule.MAX_URL_LENGTH)
    assertTrue(
        "forbidden char $label",
        result.none { it == '@' || it == '?' || it == '#' || it == '[' || it == ']' || it.isWhitespace() || it.code < 0x21 || it.isUpperCase() }
    )
    assertTrue("trailing slash $label", !result.endsWith("/"))
    val host = result.removePrefix("wss://").substringBefore('/').substringBefore(':')
    assertTrue("host has no dot $label", host.contains('.'))
    val last = host.substringAfterLast('.')
    assertTrue("last label not a letter start $label", last.isNotEmpty() && last[0] in 'a'..'z')
    assertTrue("localhost $label", host != "localhost")
    assertTrue("blocked suffix $label", BLOCKED_SUFFIXES.none { host.endsWith(it) })
    assertEquals("not idempotent $label", result, RelayUrlRule.normalize(result))
}

class RelayUrlRuleMalformedInputTest {
    private fun allInputs(): List<String?> {
        val all = mutableListOf<String?>()
        all += mutationCases()
        all += truncationCases()
        all += ipv4Cases()
        all += ipv6Cases()
        all += blockedSuffixCases()
        all += wsSchemeCases()
        all += edgeCases()
        return all
    }

    @Test
    fun all_generated_inputs_keep_invariants() {
        val inputs = allInputs()
        assertTrue("only ${inputs.size} cases", inputs.size >= MIN_CASES)
        inputs.forEach { checkInvariants(it) }
    }

    @Test
    fun mutated_urls_never_throw() {
        mutationCases().forEach { checkInvariants(it) }
    }

    @Test
    fun every_truncation_keeps_invariants() {
        truncationCases().forEach { checkInvariants(it) }
    }

    @Test
    fun ipv4_literals_are_rejected() {
        ipv4Cases().forEach { url -> assertNull(describe(url), RelayUrlRule.normalize(url)) }
    }

    @Test
    fun ipv6_bracket_forms_are_rejected() {
        ipv6Cases().forEach { url -> assertNull(describe(url), RelayUrlRule.normalize(url)) }
    }

    @Test
    fun random_host_with_blocked_suffix_is_rejected() {
        blockedSuffixCases().forEach { url -> assertNull(describe(url), RelayUrlRule.normalize(url)) }
    }

    @Test
    fun ws_scheme_variants_are_rejected() {
        wsSchemeCases().forEach { url -> assertNull(describe(url), RelayUrlRule.normalize(url)) }
    }

    @Test
    fun empty_blank_null_and_oversized_are_rejected() {
        assertNull(RelayUrlRule.normalize(null))
        (edgeCases().filterNotNull()).forEach { input ->
            if (input.trim().isEmpty() || input.length > RelayUrlRule.MAX_URL_LENGTH || input == "wss://") {
                assertNull(describe(input), RelayUrlRule.normalize(input))
            }
        }
    }
}
