package app.kyrn.shell

import app.kyrn.feed.ProfileData
import app.kyrn.nostr.DmRecipientKind
import com.google.gson.JsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DmGatingTest {
    private val baseAddress = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"

    private val kaspaAddress = "kaspa:qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf"

    private fun profile(
        about: String? = null,
        baseAddress: String? = null,
        hasProxyTag: Boolean = false,
        raw: JsonObject = JsonObject(),
        kaspaAddress: String? = null
    ) = ProfileData(
        name = null,
        displayName = "Test",
        about = about,
        picture = null,
        kaspaAddress = kaspaAddress,
        raw = raw,
        baseAddress = baseAddress,
        hasProxyTag = hasProxyTag
    )

    private val notBridgedWithBase = profile(baseAddress = baseAddress)
    private val notBridgedNoBase = profile()
    private val bridgedWithBase = profile(baseAddress = baseAddress, hasProxyTag = true)

    private class Row(
        val kind: DmRecipientKind?,
        val profileName: String,
        val profile: ProfileData?,
        val expected: Boolean
    )

    @Test
    fun canMessage_nullProfile_isTrue() {
        assertTrue(DmGating.canMessage(null))
    }

    @Test
    fun canMessage_plainProfile_isTrue() {
        assertTrue(DmGating.canMessage(notBridgedNoBase))
    }

    @Test
    fun canMessage_proxyTag_isFalse() {
        assertFalse(DmGating.canMessage(profile(hasProxyTag = true)))
    }

    @Test
    fun canMessage_rawNonEmptyProxyField_isFalse() {
        val raw = JsonObject().apply { addProperty("proxy", "https://bsky.app/profile/example") }
        assertFalse(DmGating.canMessage(profile(raw = raw)))
    }

    @Test
    fun canMessage_aboutBridgedFromBluesky_isFalse() {
        assertFalse(DmGating.canMessage(profile(about = "Bridged from Bluesky. Posts mirrored from bsky.app")))
    }

    @Test
    fun canMessage_aboutLeadingSpaceBridgedFromMastodon_isFalse() {
        assertFalse(DmGating.canMessage(profile(about = "  bridged from mastodon, follow from the fediverse")))
    }

    @Test
    fun chatPayAllowed_kindByAddressTable() {
        val kaspaOnly = profile(kaspaAddress = kaspaAddress)
        val baseOnly = profile(baseAddress = baseAddress)
        val both = profile(kaspaAddress = kaspaAddress, baseAddress = baseAddress)
        val none = profile()
        val badKaspa = profile(kaspaAddress = "kaspa:notanaddress")
        assertTrue(TipAssetLogic.eligibleKaspaAddress(kaspaOnly) != null)
        val profiles = listOf(
            "Kaspa only" to kaspaOnly,
            "Base only" to baseOnly,
            "both" to both,
            "none" to none,
            "invalid Kaspa" to badKaspa
        )
        val kinds = listOf(
            DmRecipientKind.APP_PQ,
            DmRecipientKind.APP_CLASSIC,
            DmRecipientKind.NIP17,
            DmRecipientKind.UNKNOWN,
            null
        )
        for (kind in kinds) {
            for ((name, p) in profiles) {
                val hasAddress = name == "Kaspa only" || name == "Base only" || name == "both"
                val expected = when (kind) {
                    DmRecipientKind.APP_PQ, DmRecipientKind.APP_CLASSIC -> true
                    DmRecipientKind.UNKNOWN -> hasAddress
                    DmRecipientKind.NIP17, null -> false
                }
                assertEquals("chatPayAllowed($kind, $name)", expected, DmGating.chatPayAllowed(kind, p))
                val bridged = p.copy(hasProxyTag = true)
                assertFalse("chatPayAllowed($kind, $name, bridged)", DmGating.chatPayAllowed(kind, bridged))
            }
        }
    }

    @Test
    fun chatPayAllowed_unknown_kaspaOnly_isTrue() {
        assertTrue(DmGating.chatPayAllowed(DmRecipientKind.UNKNOWN, profile(kaspaAddress = kaspaAddress)))
    }

    @Test
    fun chatPayAllowed_nip17_kaspaOnly_isFalse() {
        assertFalse(DmGating.chatPayAllowed(DmRecipientKind.NIP17, profile(kaspaAddress = kaspaAddress)))
    }

    @Test
    fun chatPayAllowed_fullTable() {
        val rows = listOf(
            Row(DmRecipientKind.APP_PQ, "not bridged, with Base address", notBridgedWithBase, true),
            Row(DmRecipientKind.APP_PQ, "not bridged, no Base address", notBridgedNoBase, true),
            Row(DmRecipientKind.APP_PQ, "bridged, with Base address", bridgedWithBase, false),
            Row(DmRecipientKind.APP_PQ, "null profile", null, true),

            Row(DmRecipientKind.APP_CLASSIC, "not bridged, with Base address", notBridgedWithBase, true),
            Row(DmRecipientKind.APP_CLASSIC, "not bridged, no Base address", notBridgedNoBase, true),
            Row(DmRecipientKind.APP_CLASSIC, "bridged, with Base address", bridgedWithBase, false),
            Row(DmRecipientKind.APP_CLASSIC, "null profile", null, true),

            Row(DmRecipientKind.NIP17, "not bridged, with Base address", notBridgedWithBase, false),
            Row(DmRecipientKind.NIP17, "not bridged, no Base address", notBridgedNoBase, false),
            Row(DmRecipientKind.NIP17, "bridged, with Base address", bridgedWithBase, false),
            Row(DmRecipientKind.NIP17, "null profile", null, false),

            Row(DmRecipientKind.UNKNOWN, "not bridged, with Base address", notBridgedWithBase, true),
            Row(DmRecipientKind.UNKNOWN, "not bridged, no Base address", notBridgedNoBase, false),
            Row(DmRecipientKind.UNKNOWN, "bridged, with Base address", bridgedWithBase, false),
            Row(DmRecipientKind.UNKNOWN, "null profile", null, false),

            Row(null, "not bridged, with Base address", notBridgedWithBase, false),
            Row(null, "not bridged, no Base address", notBridgedNoBase, false),
            Row(null, "bridged, with Base address", bridgedWithBase, false),
            Row(null, "null profile", null, false)
        )
        for (row in rows) {
            assertEquals(
                "chatPayAllowed(${row.kind}, ${row.profileName})",
                row.expected,
                DmGating.chatPayAllowed(row.kind, row.profile)
            )
        }
    }

    @Test
    fun chatPayAllowed_appPq_notBridged_isTrue() {
        assertTrue(DmGating.chatPayAllowed(DmRecipientKind.APP_PQ, notBridgedNoBase))
    }

    @Test
    fun chatPayAllowed_appClassic_nullProfile_isTrue() {
        assertTrue(DmGating.chatPayAllowed(DmRecipientKind.APP_CLASSIC, null))
    }

    @Test
    fun chatPayAllowed_unknown_notBridgedWithBaseAddress_isTrue() {
        assertTrue(DmGating.chatPayAllowed(DmRecipientKind.UNKNOWN, notBridgedWithBase))
    }

    @Test
    fun chatPayAllowed_unknown_notBridgedWithoutBaseAddress_isFalse() {
        assertFalse(DmGating.chatPayAllowed(DmRecipientKind.UNKNOWN, notBridgedNoBase))
    }

    @Test
    fun chatPayAllowed_unknown_nullProfile_isFalse() {
        assertFalse(DmGating.chatPayAllowed(DmRecipientKind.UNKNOWN, null))
    }

    @Test
    fun chatPayAllowed_nip17_isAlwaysFalse() {
        assertFalse(DmGating.chatPayAllowed(DmRecipientKind.NIP17, notBridgedWithBase))
    }

    @Test
    fun chatPayAllowed_nullKind_isAlwaysFalse() {
        assertFalse(DmGating.chatPayAllowed(null, notBridgedWithBase))
    }

    @Test
    fun chatPayAllowed_bridged_isFalseForAppKind() {
        assertFalse(DmGating.chatPayAllowed(DmRecipientKind.APP_PQ, bridgedWithBase))
    }
}
