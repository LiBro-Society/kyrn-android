package app.kyrn.feed

import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrFilter
import app.kyrn.nostr.NostrKind
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FeedNetworkCuratedStreamTest {
    private val gson = GsonBuilder()
        .registerTypeAdapter(NostrFilter::class.java, NostrFilter.FilterSerializer())
        .create()

    private fun noteWithLabels(vararg labels: String): NostrEvent = NostrEvent(
        id = "a".repeat(64),
        pubkey = "b".repeat(64),
        createdAt = 1_700_000_000,
        kind = NostrKind.TEXT_NOTE,
        tags = labels.map { listOf("l", it) },
        content = "Hello world"
    )

    @Test
    fun curatedStreamFilterEmitsPriorityRegionLabelsAndLimit() {
        val filter = FeedNetwork.curatedStreamFilter(
            limit = 42,
            regionLabels = listOf("cc-ph", "sea", "global")
        )
        val json = JsonParser.parseString(gson.toJson(filter)).asJsonObject
        assertEquals(listOf(NostrKind.TEXT_NOTE), json.getAsJsonArray("kinds").map { it.asInt })
        assertEquals(listOf("cc-ph", "sea", "global"), json.getAsJsonArray("#l").map { it.asString })
        assertEquals(42, json.get("limit").asInt)

        assertTrue(filter.matches(noteWithLabels("cc-ph")))
        assertTrue(filter.matches(noteWithLabels("sea")))
        assertTrue(filter.matches(noteWithLabels("global")))
        assertFalse(filter.matches(noteWithLabels("cc-ng")))
        assertFalse(filter.matches(noteWithLabels()))
    }

    @Test
    fun curatedStreamFilterSanitizesInvalidAndEmptyLabelsToGlobal() {
        val emptyFilter = FeedNetwork.curatedStreamFilter(limit = 60, regionLabels = emptyList())
        val emptyJson = JsonParser.parseString(gson.toJson(emptyFilter)).asJsonObject
        assertEquals(listOf("global"), emptyJson.getAsJsonArray("#l").map { it.asString })

        val dirtyFilter = FeedNetwork.curatedStreamFilter(
            limit = 60,
            regionLabels = listOf("", "   ", "CC-JP", "cc-jp", "bad label", "../evil", "x\ny", "ja", "a".repeat(40))
        )
        val dirtyJson = JsonParser.parseString(gson.toJson(dirtyFilter)).asJsonObject
        assertEquals(listOf("cc-jp", "ja"), dirtyJson.getAsJsonArray("#l").map { it.asString })
    }

    @Test
    fun curatedStreamFilterClampsLimit() {
        val low = FeedNetwork.curatedStreamFilter(limit = -5, regionLabels = listOf("global"))
        val lowJson = JsonParser.parseString(gson.toJson(low)).asJsonObject
        assertEquals(1, lowJson.get("limit").asInt)

        val high = FeedNetwork.curatedStreamFilter(limit = 99_999, regionLabels = listOf("global"))
        val highJson = JsonParser.parseString(gson.toJson(high)).asJsonObject
        assertEquals(500, highJson.get("limit").asInt)
    }
}
