package app.kyrn.shell

import app.kyrn.feed.FeedKeys
import app.kyrn.feed.ProfileData
import com.google.gson.JsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipientPickerBridgedTest {
    private val bridgedHex = "7e7e9c42a91bfef19fa929e5fda1b72e0ebc1a4c1141673e2794234d86addf4e"
    private val k1 = "a".repeat(64)
    private val k2 = "b".repeat(64)
    private val k3 = "c".repeat(64)

    private val bridged = ProfileData(
        name = null,
        displayName = "Bridged",
        about = "Bridged from Bluesky",
        picture = null,
        kaspaAddress = null,
        raw = JsonObject(),
        hasProxyTag = true
    )
    private val plain = ProfileData(
        name = null,
        displayName = "Plain",
        about = null,
        picture = null,
        kaspaAddress = null,
        raw = JsonObject()
    )
    private val profiles = mapOf(bridgedHex to bridged, k2 to plain)

    private fun rows(
        recent: List<String> = emptyList(),
        follows: Set<String> = emptySet(),
        query: String = ""
    ) = RecipientPickerLogic.rows(recent, follows, profiles, query, self = null)

    @Test
    fun bridgedFollow_isNotInRows() {
        val keys = rows(follows = setOf(bridgedHex, k1)).map { it.pubkey }
        assertFalse(bridgedHex in keys)
        assertTrue(k1 in keys)
    }

    @Test
    fun bridgedRecent_isNotInRows() {
        val keys = rows(recent = listOf(bridgedHex, k1)).map { it.pubkey }
        assertFalse(bridgedHex in keys)
        assertTrue(k1 in keys)
    }

    @Test
    fun typedBridgedHex_givesNoTypedRow() {
        val result = rows(recent = listOf(k1), query = bridgedHex)
        assertTrue(result.none { it.isTypedKey })
        assertFalse(bridgedHex in result.map { it.pubkey })
    }

    @Test
    fun typedBridgedNpub_givesNoTypedRow() {
        val result = rows(recent = listOf(k1), query = FeedKeys.npubOf(bridgedHex))
        assertTrue(result.none { it.isTypedKey })
        assertFalse(bridgedHex in result.map { it.pubkey })
    }

    @Test
    fun nonBridgedFollowAndRecent_stillAppear() {
        val result = rows(recent = listOf(k1), follows = setOf(k2))
        val recentRow = result.first { it.pubkey == k1 }
        val followRow = result.first { it.pubkey == k2 }
        assertTrue(recentRow.isRecent)
        assertFalse(followRow.isRecent)
    }

    @Test
    fun keyWithNoLoadedProfile_stillAppears() {
        val keys = rows(recent = listOf(k3)).map { it.pubkey }
        assertTrue(k3 in keys)
    }
}
