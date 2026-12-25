package app.kyrn.shell

import app.kyrn.feed.FeedKeys
import app.kyrn.feed.ProfileData
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class RecipientPickerLogicTest {
    private val k1 = "a".repeat(64)
    private val k2 = "b".repeat(64)
    private val k3 = "c".repeat(64)
    private val k4 = "d".repeat(64)
    private val k5 = "e".repeat(64)
    private val me = "f".repeat(64)

    private val validHex = "7e7e9c42a91bfef19fa929e5fda1b72e0ebc1a4c1141673e2794234d86addf4e"
    private val validNpub = "npub10elfcs4fr0l0r8af98jlmgdh9c8tcxjvz9qkw038js35mp4dma8qzvjptg"

    private fun profile(displayName: String?, picture: String? = null) = ProfileData(
        name = null,
        displayName = displayName,
        about = null,
        picture = picture,
        kaspaAddress = null,
        raw = JsonObject()
    )

    private fun rows(
        recent: List<String> = emptyList(),
        follows: Set<String> = emptySet(),
        profiles: Map<String, ProfileData> = emptyMap(),
        query: String = "",
        self: String? = null,
        maxRows: Int = 200
    ) = RecipientPickerLogic.rows(recent, follows, profiles, query, self, maxRows)

    @Test
    fun recentComeFirstThenFollowsSortedByName() {
        val profiles = mapOf(
            k3 to profile("Zed"),
            k4 to profile("amy"),
            k5 to profile("Bob")
        )
        val out = rows(
            recent = listOf(k2, k1),
            follows = setOf(k3, k4, k5),
            profiles = profiles
        )
        assertEquals(listOf(k2, k1, k4, k5, k3), out.map { it.pubkey })
        assertTrue(out[0].isRecent)
        assertTrue(out[1].isRecent)
        assertFalse(out[2].isRecent)
    }

    @Test
    fun duplicatesAreDroppedAcrossRecentAndFollows() {
        val out = rows(
            recent = listOf(k1, k1, k2),
            follows = setOf(k1, k3)
        )
        assertEquals(listOf(k1, k2, k3), out.map { it.pubkey })
        assertEquals(1, out.count { it.pubkey == k1 })
        assertTrue(out[0].isRecent)
    }

    @Test
    fun selfIsExcluded() {
        val out = rows(
            recent = listOf(me, k1),
            follows = setOf(me, k2),
            self = me.uppercase()
        )
        assertEquals(listOf(k1, k2), out.map { it.pubkey })
    }

    @Test
    fun invalidKeysAreDropped() {
        val out = rows(
            recent = listOf("abc", "g".repeat(64), "a".repeat(63), "A".repeat(64) + "00", k1),
            follows = setOf("", "z".repeat(64), k2)
        )
        assertEquals(listOf(k1, k2), out.map { it.pubkey })
    }

    @Test
    fun uppercaseKeysAreAcceptedAndLowercased() {
        val out = rows(recent = listOf(k1.uppercase()))
        assertEquals(listOf(k1), out.map { it.pubkey })
    }

    @Test
    fun nameFallsBackToShortNpub() {
        val out = rows(recent = listOf(k1))
        assertEquals(FeedKeys.shortNpub(k1), out[0].name)
        assertEquals(FeedKeys.shortNpub(k1), out[0].subtitle)
        assertEquals(null, out[0].avatarUrl)
    }

    @Test
    fun nameUsesProfileAndPictureOnlyWhenHttps() {
        val profiles = mapOf(
            k1 to profile("Ana Lee", picture = "https://example.com/a.png"),
            k2 to profile("Ben", picture = "http://example.com/b.png")
        )
        val out = rows(recent = listOf(k1, k2), profiles = profiles)
        assertEquals("Ana Lee", out[0].name)
        assertEquals("https://example.com/a.png", out[0].avatarUrl)
        assertEquals("Ben", out[1].name)
        assertEquals(null, out[1].avatarUrl)
        assertEquals(FeedKeys.shortNpub(k1), out[0].subtitle)
    }

    @Test
    fun emptyQueryReturnsEveryRow() {
        val out = rows(recent = listOf(k1), follows = setOf(k2, k3), query = "   ")
        assertEquals(3, out.size)
    }

    @Test
    fun queryMatchesNameIgnoringCase() {
        val profiles = mapOf(k1 to profile("Ana Lee"), k2 to profile("Ben Okoro"))
        val out = rows(recent = listOf(k1, k2), profiles = profiles, query = "  OKORO ")
        assertEquals(listOf(k2), out.map { it.pubkey })
    }

    @Test
    fun queryMatchesHexPrefix() {
        val out = rows(recent = listOf(k1, k2), query = "bb")
        assertEquals(listOf(k2), out.map { it.pubkey })
    }

    @Test
    fun queryMatchesNpubPrefix() {
        val prefix = FeedKeys.npubOf(k3).take(12)
        val out = rows(recent = listOf(k1, k3), query = prefix)
        assertEquals(listOf(k3), out.map { it.pubkey })
    }

    @Test
    fun typedNpubGivesOneRowFirst() {
        val out = rows(recent = listOf(k1), query = validNpub, self = me)
        assertEquals(1, out.size)
        assertEquals(validHex, out[0].pubkey)
        assertTrue(out[0].isTypedKey)
        assertFalse(out[0].isRecent)
    }

    @Test
    fun typedHexKeyGivesOneRowFirst() {
        val out = rows(recent = listOf(k1), query = validHex, self = me)
        assertEquals(listOf(validHex), out.map { it.pubkey })
        assertTrue(out[0].isTypedKey)
    }

    @Test
    fun typedKeyEqualToSelfGivesNoTypedRow() {
        val out = rows(recent = listOf(k1), query = validHex, self = validHex)
        assertTrue(out.none { it.isTypedKey })
        assertTrue(out.none { it.pubkey == validHex })
    }

    @Test
    fun typedKeyAlreadyListedIsNotDuplicated() {
        val out = rows(
            recent = listOf(k1, validHex),
            follows = setOf(validHex, k2),
            query = validNpub
        )
        assertEquals(listOf(validHex), out.map { it.pubkey })
        assertTrue(out[0].isTypedKey)
    }

    @Test
    fun typedKeyIsKeptWhenCapped() {
        val out = rows(
            recent = listOf(k1),
            query = validNpub,
            maxRows = 1
        )
        assertEquals(listOf(validHex), out.map { it.pubkey })
    }

    @Test
    fun capLimitsRows() {
        val follows = (0 until 10).map { (it.toString(16)).repeat(64).take(64) }.toSet()
        val out = rows(follows = follows, maxRows = 3)
        assertEquals(3, out.size)
    }

    @Test
    fun plainTextQueryIsNotATypedKey() {
        val out = rows(recent = listOf(k1), query = "Ana")
        assertTrue(out.none { it.isTypedKey })
    }
}
