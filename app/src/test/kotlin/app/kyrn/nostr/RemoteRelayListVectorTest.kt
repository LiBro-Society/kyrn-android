package app.kyrn.nostr

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RemoteRelayListVectorTest {
    private fun resource(name: String): String =
        javaClass.classLoader!!.getResourceAsStream("relaylist/$name")!!.use { it.readBytes() }.toString(Charsets.UTF_8)

    private val json = resource("relaylist-vector.json").trim()
    private val pub = resource("relaylist-vector.pub").trim()
    private val now = 1_796_947_200L

    @Test
    fun toolVectorAccepted() {
        val result = RemoteRelayList.parse(json, listOf(pub), now, RelayListConfig.MIN_CREATED_AT)
        assertTrue(result.toString(), result is RemoteRelayList.Result.Accepted)
        result as RemoteRelayList.Result.Accepted
        assertEquals(
            listOf("wss://relay.kyrn.app", "wss://relay.primal.net", "wss://nos.lol", "wss://relay.damus.io"),
            result.pool
        )
        assertEquals(listOf("wss://relay.primal.net", "wss://nos.lol"), result.inbox)
        assertEquals(now, result.createdAt)
    }

    @Test
    fun everyFlippedByteRejectedOrSame() {
        val good = RemoteRelayList.parse(json, listOf(pub), now, RelayListConfig.MIN_CREATED_AT)
        for (i in json.indices) {
            val c = json[i]
            val flipped = if (c == 'a') 'b' else if (c == '0') '1' else 'a'
            val mutated = json.substring(0, i) + flipped + json.substring(i + 1)
            val result = RemoteRelayList.parse(mutated, listOf(pub), now, RelayListConfig.MIN_CREATED_AT)
            assertTrue(
                "index $i",
                result is RemoteRelayList.Result.Rejected || result == good
            )
        }
    }

    @Test
    fun sigByteFlipRejected() {
        val sigStart = json.indexOf("\"sig\":\"") + 7
        val c = json[sigStart]
        val mutated = json.substring(0, sigStart) + (if (c == 'f') 'e' else 'f') + json.substring(sigStart + 1)
        val result = RemoteRelayList.parse(mutated, listOf(pub), now, RelayListConfig.MIN_CREATED_AT)
        assertEquals(RemoteRelayList.Result.Rejected(RemoteRelayList.Reason.BAD_SIGNATURE), result)
    }

    @Test
    fun otherPinnedKeyRejected() {
        val result = RemoteRelayList.parse(json, listOf("1".repeat(64)), now, RelayListConfig.MIN_CREATED_AT)
        assertEquals(RemoteRelayList.Result.Rejected(RemoteRelayList.Reason.UNPINNED_AUTHOR), result)
    }
}
