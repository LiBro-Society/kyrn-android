package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

private const val NOW = 1_800_000_000L
private const val MIN = 1_796_860_800L
private const val SEED = 20261210L
private const val SHORT_CHARS = "abcdefwss:/.0123456789"

class RemoteRelayListMalformedInputTest {
    private val signer = NostrIdentity.generate()

    private val goodTags: List<List<String>> = listOf(
        listOf("d", "relay-pool-v1"),
        listOf("v", "1"),
        listOf("relay", "wss://relay.kyrn.app", "pool"),
        listOf("relay", "wss://relay.damus.io", "pool"),
        listOf("relay", "wss://nostr.wine", "pool"),
        listOf("relay", "wss://relay.damus.io", "inbox")
    )

    private fun signed(
        kind: Int = RemoteRelayList.KIND,
        tags: List<List<String>> = goodTags,
        createdAt: Int = NOW.toInt(),
        content: String = ""
    ): String = RemoteRelayList.toJson(
        NostrEvent(
            pubkey = signer.publicKeyHex,
            createdAt = createdAt,
            kind = kind,
            tags = tags,
            content = content
        ).sign(signer.privateKeyHex)
    )

    private fun parse(json: String): RemoteRelayList.Result =
        RemoteRelayList.parse(json, listOf(signer.publicKeyHex), NOW, MIN)

    private fun goodAccepted(): RemoteRelayList.Result.Accepted {
        val result = parse(signed())
        assertTrue("good list must be accepted", result is RemoteRelayList.Result.Accepted)
        return result as RemoteRelayList.Result.Accepted
    }

    private fun randomPrintable(rnd: Random, n: Int): String =
        String(CharArray(n) { (32 + rnd.nextInt(95)).toChar() })

    private fun shortString(rnd: Random): String =
        String(CharArray(rnd.nextInt(9)) { SHORT_CHARS[rnd.nextInt(SHORT_CHARS.length)] })

    private fun mutateTags(rnd: Random, base: List<List<String>>): List<List<String>> {
        val tags = base.toMutableList()
        val relayIndexes = base.indices.filter { base[it][0] == "relay" }
        when (rnd.nextInt(6)) {
            0 -> tags.removeAt(rnd.nextInt(tags.size))
            1 -> tags.add(tags[rnd.nextInt(tags.size)])
            2 -> tags[rnd.nextInt(tags.size)] = List(rnd.nextInt(5)) { shortString(rnd) }
            3 -> {
                val i = relayIndexes[rnd.nextInt(relayIndexes.size)]
                tags[i] = listOf(base[i][0], base[i][1], shortString(rnd))
            }
            4 -> {
                val i = relayIndexes[rnd.nextInt(relayIndexes.size)]
                tags[i] = listOf(base[i][0], shortString(rnd), base[i][2])
            }
            else -> repeat(40) { tags.add(listOf("junk", shortString(rnd))) }
        }
        return tags
    }

    @Test
    fun singleCharMutationsAreRejectedOrUnchanged() {
        val good = signed()
        val expected = goodAccepted()
        val rnd = Random(SEED)
        var rejected = 0
        repeat(3000) {
            val i = rnd.nextInt(good.length)
            val original = good[i]
            var replacement: Char
            do {
                replacement = (32 + rnd.nextInt(95)).toChar()
            } while (replacement == original)
            val mutated = good.substring(0, i) + replacement + good.substring(i + 1)
            when (val result = parse(mutated)) {
                is RemoteRelayList.Result.Accepted -> {
                    assertEquals(expected.pool, result.pool)
                    assertEquals(expected.inbox, result.inbox)
                    assertEquals(expected.createdAt, result.createdAt)
                    assertEquals(expected.eventId, result.eventId)
                }
                is RemoteRelayList.Result.Rejected -> rejected++
            }
        }
        assertTrue("rejected=$rejected of 3000", rejected >= 2900)
    }

    @Test
    fun everyTruncationIsRejected() {
        val good = signed()
        assertTrue(parse(good) is RemoteRelayList.Result.Accepted)
        for (len in 0 until good.length) {
            val result = parse(good.substring(0, len))
            assertTrue("length $len was not rejected", result is RemoteRelayList.Result.Rejected)
        }
    }

    @Test
    fun randomPrintableStringsAreRejected() {
        val rnd = Random(SEED)
        repeat(500) {
            val input = randomPrintable(rnd, rnd.nextInt(301))
            val result = parse(input)
            assertTrue("input [$input] was not rejected", result is RemoteRelayList.Result.Rejected)
        }
    }

    @Test
    fun oversizedAndDeeplyNestedInputsAreRejected() {
        val padded = signed(content = "a".repeat(20_000))
        assertEquals(
            RemoteRelayList.Result.Rejected(RemoteRelayList.Reason.TOO_LARGE),
            parse(padded)
        )
        assertTrue(parse("[".repeat(1_000_000)) is RemoteRelayList.Result.Rejected)
        assertTrue(parse("[".repeat(16_000)) is RemoteRelayList.Result.Rejected)
    }

    @Test
    fun wrongKindsAreRejected() {
        val kinds = listOf(0, 1, 3, 10050, 30077, 30079, 39089, -1, Int.MAX_VALUE)
        for (kind in kinds) {
            val result = parse(signed(kind = kind))
            assertTrue("kind $kind was not rejected", result is RemoteRelayList.Result.Rejected)
        }
    }

    @Test
    fun tagShapeFuzzKeepsInvariants() {
        val rnd = Random(SEED)
        repeat(1000) {
            val json = signed(tags = mutateTags(rnd, goodTags))
            when (val result = parse(json)) {
                is RemoteRelayList.Result.Rejected -> Unit
                is RemoteRelayList.Result.Accepted -> {
                    assertTrue(result.pool.size in 3..12)
                    assertTrue(result.inbox.size in 1..3)
                    assertTrue(result.pool.all { it.startsWith("wss://") })
                    assertTrue(result.inbox.all { it.startsWith("wss://") })
                    assertEquals(result.pool.size, result.pool.distinct().size)
                    assertEquals(result.inbox.size, result.inbox.distinct().size)
                }
            }
        }
    }

    @Test
    fun nullInputIsRejected() {
        val nothing: String? = null
        val result = RemoteRelayList.parse(nothing, listOf(signer.publicKeyHex), NOW, MIN)
        assertTrue(result is RemoteRelayList.Result.Rejected)
    }
}
