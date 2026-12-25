package app.kyrn.shell

import app.kyrn.feed.ProfileData
import com.google.gson.JsonObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatPeerProfileFetchTest {
    private val account = "a".repeat(64)
    private val validKaspa = "kaspa:qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf"
    private val validBase = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"

    private fun profile(
        kaspaAddress: String? = null,
        baseAddress: String? = null,
        hasProxyTag: Boolean = false
    ) = ProfileData(
        name = "alice",
        displayName = "Alice",
        about = null,
        picture = null,
        kaspaAddress = kaspaAddress,
        raw = JsonObject(),
        baseAddress = baseAddress,
        hasProxyTag = hasProxyTag
    )

    @Test
    fun `fetches when online and peer profile is missing`() {
        assertTrue(
            shouldFetchChatPeerProfile(
                account = account,
                profile = null,
                online = true,
                isProfileFresh = false
            )
        )
    }

    @Test
    fun `fetches when cached profile has no wallet address and is not fresh`() {
        assertTrue(
            shouldFetchChatPeerProfile(
                account = account,
                profile = profile(),
                online = true,
                isProfileFresh = false
            )
        )
    }

    @Test
    fun `skips fetch when offline or account missing`() {
        assertFalse(
            shouldFetchChatPeerProfile(
                account = account,
                profile = null,
                online = false,
                isProfileFresh = false
            )
        )
        assertFalse(
            shouldFetchChatPeerProfile(
                account = null,
                profile = null,
                online = true,
                isProfileFresh = false
            )
        )
        assertFalse(
            shouldFetchChatPeerProfile(
                account = "   ",
                profile = null,
                online = true,
                isProfileFresh = false
            )
        )
    }

    @Test
    fun `skips fetch when profile was already fetched recently`() {
        assertFalse(
            shouldFetchChatPeerProfile(
                account = account,
                profile = null,
                online = true,
                isProfileFresh = true
            )
        )
        assertFalse(
            shouldFetchChatPeerProfile(
                account = account,
                profile = profile(),
                online = true,
                isProfileFresh = true
            )
        )
    }

    @Test
    fun `skips immediate fetch when peer already has a valid kaspa or base address`() {
        assertFalse(
            shouldFetchChatPeerProfile(
                account = account,
                profile = profile(kaspaAddress = validKaspa),
                online = true,
                isProfileFresh = false
            )
        )
        assertFalse(
            shouldFetchChatPeerProfile(
                account = account,
                profile = profile(baseAddress = validBase),
                online = true,
                isProfileFresh = false
            )
        )
    }

    @Test
    fun `fetches when cached kaspa address is invalid and base address is ineligible`() {
        assertTrue(
            shouldFetchChatPeerProfile(
                account = account,
                profile = profile(kaspaAddress = "not-a-kaspa-address", baseAddress = validBase, hasProxyTag = true),
                online = true,
                isProfileFresh = false
            )
        )
    }
}
