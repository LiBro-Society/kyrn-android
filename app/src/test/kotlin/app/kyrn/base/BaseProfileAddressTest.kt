package app.kyrn.base

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.ProfileEdits
import app.kyrn.feed.ProfileFetch
import app.kyrn.feed.ProfileMetadata
import app.kyrn.feed.ProfilePublisher
import app.kyrn.kaspa.KaspaDatabase
import app.kyrn.kaspa.KaspaPreferenceManager
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.shell.ProfileWalletStatus
import app.kyrn.shell.WalletHostLogic
import com.google.gson.JsonParser
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BaseProfileAddressTest {
    private companion object {
        const val EIP55_ADDR_A = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val EIP55_ADDR_B = "0xF278cF59F82eDcf871d630F28EcC8056f25C1cdb"
        const val BAD_CHECKSUM_ADDR_A = "0x1DD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val TEST_PREFS_NAME = "test_secure_prefs_base_profile_publish"
    }

    private lateinit var context: Context
    private lateinit var db: FeedDatabase

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        BaseWalletRuntime.resetForTests()
        BaseDatabase.closeAndDeleteDatabase(context)
        KaspaWalletRuntime.resetForTests()
        KaspaDatabase.getInstance(context).wipeAll()
        FeedNetwork.offlineForTests = true
        FeedNetwork.fetchLatestProfileOverrideForTests = null
        FeedAccount.useInMemoryVaultsForTests(context)
        KaspaPreferenceManager.wipe(context)
        FeedAccount.resetForTests()
        db = FeedDatabase.getInstance(context)
        db.wipeAll()
    }

    @After
    fun tearDown(): Unit = runBlocking {
        BaseWalletRuntime.resetForTests()
        BaseDatabase.closeAndDeleteDatabase(context)
        KaspaWalletRuntime.resetForTests()
        KaspaDatabase.getInstance(context).wipeAll()
        FeedNetwork.fetchLatestProfileOverrideForTests = null
        FeedAccount.wipe(context)
        FeedAccount.resetForTests()
        FeedAccount.accountVaultProvider = null
        FeedAccount.walletVaultProvider = null
        FeedNetwork.offlineForTests = false
        db.wipeAll()
    }

    @Test
    fun parseNormalizesValidBaseAddressAndTreatsInvalidAsAbsent() {
        val validChecksum = ProfileMetadata.parse("""{"name":"u","base_address":"$EIP55_ADDR_A"}""")!!
        assertEquals(EIP55_ADDR_A, validChecksum.baseAddress)

        val allLower = ProfileMetadata.parse("""{"name":"u","base_address":"${EIP55_ADDR_A.lowercase()}"}""")!!
        assertEquals(EIP55_ADDR_A, allLower.baseAddress)

        val allUpper = ProfileMetadata.parse("""{"name":"u","base_address":"0x${EIP55_ADDR_A.removePrefix("0x").uppercase()}"}""")!!
        assertEquals(EIP55_ADDR_A, allUpper.baseAddress)

        assertNull(ProfileMetadata.parse("""{"name":"u","base_address":"$BAD_CHECKSUM_ADDR_A"}""")!!.baseAddress)
        assertNull(ProfileMetadata.parse("""{"name":"u","base_address":"${EIP55_ADDR_A.removePrefix("0x")}"}""")!!.baseAddress)
        assertNull(ProfileMetadata.parse("""{"name":"u","base_address":"0x1234"}""")!!.baseAddress)
        assertNull(ProfileMetadata.parse("""{"name":"u","base_address":"${BaseConstants.ZERO_ADDRESS}"}""")!!.baseAddress)
        assertNull(ProfileMetadata.parse("""{"name":"u","base_address":123}""")!!.baseAddress)
        assertNull(ProfileMetadata.parse("""{"name":"u","base_address":""}""")!!.baseAddress)
    }

    @Test
    fun buildContentWritesEip55BaseAddressAlongsideKaspaAndRemovesBothWhenNull() {
        val kaspa = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val importedBase = JsonParser.parseString(
            """{"name":"old","about":"bio","lud16":"u@example.com","custom":[1,2]}"""
        ).asJsonObject

        val withBothJson = ProfileMetadata.buildContent(
            base = importedBase,
            edits = ProfileEdits("new", "bio2", ""),
            kaspaAddress = kaspa,
            baseAddress = EIP55_ADDR_A.lowercase()
        )
        val withBoth = JsonParser.parseString(withBothJson).asJsonObject
        assertEquals(kaspa, withBoth.get(ProfileMetadata.KASPA_FIELD).asString)
        assertEquals(EIP55_ADDR_A, withBoth.get(ProfileMetadata.BASE_FIELD).asString)
        assertEquals("u@example.com", withBoth.get("lud16").asString)
        assertEquals(importedBase.get("custom"), withBoth.get("custom"))

        val badBase = JsonParser.parseString(
            ProfileMetadata.buildContent(null, ProfileEdits("me", "", ""), kaspa, BAD_CHECKSUM_ADDR_A)
        ).asJsonObject
        assertEquals(kaspa, badBase.get(ProfileMetadata.KASPA_FIELD).asString)
        assertFalse(badBase.has(ProfileMetadata.BASE_FIELD))

        val zeroBase = JsonParser.parseString(
            ProfileMetadata.buildContent(null, ProfileEdits("me", "", ""), kaspa, BaseConstants.ZERO_ADDRESS)
        ).asJsonObject
        assertFalse(zeroBase.has(ProfileMetadata.BASE_FIELD))

        val removed = JsonParser.parseString(
            ProfileMetadata.buildContent(withBoth, ProfileEdits("new", "bio2", ""), null, null)
        ).asJsonObject
        assertFalse(removed.has(ProfileMetadata.KASPA_FIELD))
        assertFalse(removed.has(ProfileMetadata.BASE_FIELD))
        assertEquals("u@example.com", removed.get("lud16").asString)
        assertEquals(importedBase.get("custom"), removed.get("custom"))
    }

    @Test
    fun publishFirstProfilePublishesBothKaspaAndEip55BaseAddress(): Unit = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val pub = FeedAccount.state.value.publicKeyHex!!
        val expectedKaspa = FeedAccount.walletAddress(context)!!
        val expectedBase = BaseWalletRuntime.baseAddress(context)!!
        assertEquals(expectedBase, Eip55.normalize(expectedBase))

        val res = ProfilePublisher.publishFirstProfile(context, "Starter")
        assertTrue(res is ProfilePublisher.Result.Sent)
        assertTrue(FeedAccount.kaspaInProfile.value)

        val pending = db.getPendingPublishes(pub).filter { it.event.kind == NostrKind.METADATA }
        assertEquals(1, pending.size)
        val obj = JsonParser.parseString(pending.single().event.content).asJsonObject
        assertEquals(expectedKaspa, obj.get(ProfileMetadata.KASPA_FIELD).asString)
        assertEquals(expectedBase, obj.get(ProfileMetadata.BASE_FIELD).asString)
    }

    @Test
    fun singleSwitchPublishesAndRemovesBothPaymentAddressesWhilePreservingOtherFields(): Unit = runBlocking {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val parsed = FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsed))
        val expectedKaspa = FeedAccount.walletAddress(context)!!
        val expectedBase = BaseWalletRuntime.baseAddress(context)!!
        assertNotNull(expectedBase)

        val existingJson = """
            {"name":"alice","display_name":"Alice","about":"hello","lud16":"a@wallet.example","custom_tag":"keep"}
        """.trimIndent()
        val existingEv = NostrEvent.createMetadata(existingJson, pub, priv, createdAt = 1_700_000_000)
        FeedNetwork.fetchLatestProfileOverrideForTests = {
            ProfileFetch(event = existingEv, versionsSeen = 1, relaysConnected = 2, eoseReceived = 2)
        }

        val onRes = ProfilePublisher.setPaymentAddressesOnProfile(context, showOnProfile = true)
        assertTrue(onRes is ProfilePublisher.PaymentAddressesResult.Updated)
        assertTrue((onRes as ProfilePublisher.PaymentAddressesResult.Updated).published)
        assertTrue(FeedAccount.kaspaInProfile.value)

        val publishedOn = db.getPendingPublishes(pub)
            .filter { it.event.kind == NostrKind.METADATA }
            .maxBy { it.event.createdAt }
        val onObj = JsonParser.parseString(publishedOn.event.content).asJsonObject
        assertEquals(expectedKaspa, onObj.get(ProfileMetadata.KASPA_FIELD).asString)
        assertEquals(expectedBase, onObj.get(ProfileMetadata.BASE_FIELD).asString)
        assertEquals("a@wallet.example", onObj.get("lud16").asString)
        assertEquals("keep", onObj.get("custom_tag").asString)

        FeedNetwork.fetchLatestProfileOverrideForTests = {
            ProfileFetch(event = publishedOn.event, versionsSeen = 1, relaysConnected = 2, eoseReceived = 2)
        }

        val editRes = ProfilePublisher.publish(
            context = context,
            base = onObj,
            baseCreatedAt = publishedOn.event.createdAt,
            edits = ProfileEdits("alice2", "updated bio", "")
        )
        assertTrue(editRes is ProfilePublisher.Result.Sent)
        val publishedEdit = db.getPendingPublishes(pub)
            .filter { it.event.kind == NostrKind.METADATA }
            .maxBy { it.event.createdAt }
        val editObj = JsonParser.parseString(publishedEdit.event.content).asJsonObject
        assertEquals("alice2", editObj.get("name").asString)
        assertEquals(expectedKaspa, editObj.get(ProfileMetadata.KASPA_FIELD).asString)
        assertEquals(expectedBase, editObj.get(ProfileMetadata.BASE_FIELD).asString)
        assertEquals("keep", editObj.get("custom_tag").asString)

        FeedNetwork.fetchLatestProfileOverrideForTests = {
            ProfileFetch(event = publishedEdit.event, versionsSeen = 1, relaysConnected = 2, eoseReceived = 2)
        }
        val offRes = ProfilePublisher.setPaymentAddressesOnProfile(context, showOnProfile = false)
        assertTrue(offRes is ProfilePublisher.PaymentAddressesResult.Updated)
        assertFalse((offRes as ProfilePublisher.PaymentAddressesResult.Updated).published)
        assertFalse(FeedAccount.kaspaInProfile.value)

        val publishedOff = db.getPendingPublishes(pub)
            .filter { it.event.kind == NostrKind.METADATA }
            .maxBy { it.event.createdAt }
        val offObj = JsonParser.parseString(publishedOff.event.content).asJsonObject
        assertFalse(offObj.has(ProfileMetadata.KASPA_FIELD))
        assertFalse(offObj.has(ProfileMetadata.BASE_FIELD))
        assertEquals("alice2", offObj.get("name").asString)
        assertEquals("updated bio", offObj.get("about").asString)
        assertEquals("a@wallet.example", offObj.get("lud16").asString)
        assertEquals("keep", offObj.get("custom_tag").asString)
    }

    private fun latestMetadata(pub: String) = db.getPendingPublishes(pub)
        .filter { it.event.kind == NostrKind.METADATA }
        .maxByOrNull { it.event.createdAt }

    private fun importAccountWithOldProfile(baseAddressInOldProfile: String): Pair<String, String> {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val parsed = FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsed))
        val otherKaspa = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val oldJson = """{"name":"bob","kaspa_address":"$otherKaspa","base_address":"$baseAddressInOldProfile"}"""
        val oldEv = NostrEvent.createMetadata(oldJson, pub, priv, createdAt = 1_700_000_000)
        FeedNetwork.fetchLatestProfileOverrideForTests = {
            ProfileFetch(event = oldEv, versionsSeen = 1, relaysConnected = 2, eoseReceived = 2)
        }
        return priv to pub
    }

    @Test
    fun publishKaspaAddressFailsClosedWhenBaseAddressUnreadable(): Unit = runBlocking {
        val (_, pub) = importAccountWithOldProfile(EIP55_ADDR_B)
        val kaspa = FeedAccount.walletAddress(context)!!
        BaseWalletRuntime.baseAddressOverrideForTests = { null }

        val res = ProfilePublisher.publishKaspaAddress(context, kaspa)

        assertTrue(res is ProfilePublisher.KaspaPublishResult.InvalidAddress)
        assertNull(latestMetadata(pub))
        assertFalse(FeedAccount.kaspaInProfile.value)
    }

    @Test
    fun publishKaspaAddressReplacesAnotherWalletsBaseAddressWithThisPhones(): Unit = runBlocking {
        val (_, pub) = importAccountWithOldProfile(EIP55_ADDR_B)
        val kaspa = FeedAccount.walletAddress(context)!!
        val thisBase = BaseWalletRuntime.baseAddress(context)!!
        assertFalse(thisBase.equals(EIP55_ADDR_B, ignoreCase = true))

        val res = ProfilePublisher.publishKaspaAddress(context, kaspa)

        assertTrue(res is ProfilePublisher.KaspaPublishResult.Added)
        val obj = JsonParser.parseString(latestMetadata(pub)!!.event.content).asJsonObject
        assertEquals(kaspa, obj.get(ProfileMetadata.KASPA_FIELD).asString)
        assertEquals(thisBase, obj.get(ProfileMetadata.BASE_FIELD).asString)
        assertEquals("bob", obj.get("name").asString)
        assertTrue(FeedAccount.kaspaInProfile.value)
    }

    @Test
    fun publishWithNewKaspaAddressNeverKeepsTheOldProfilesBaseAddress(): Unit = runBlocking {
        val (_, pub) = importAccountWithOldProfile(EIP55_ADDR_B)
        val kaspa = FeedAccount.walletAddress(context)!!
        val oldObj = JsonParser.parseString(
            """{"name":"bob","base_address":"$EIP55_ADDR_B","lud16":"b@example.com"}"""
        ).asJsonObject

        val res = ProfilePublisher.publish(
            context = context,
            base = oldObj,
            baseCreatedAt = 1_700_000_000,
            edits = ProfileEdits("bob", "", ""),
            kaspaAddressOverride = kaspa,
            baseAddressOverride = null
        )
        assertTrue(res is ProfilePublisher.Result.Sent)
        val obj = JsonParser.parseString(latestMetadata(pub)!!.event.content).asJsonObject
        assertEquals(kaspa, obj.get(ProfileMetadata.KASPA_FIELD).asString)
        assertFalse(obj.has(ProfileMetadata.BASE_FIELD))
        assertEquals("b@example.com", obj.get("lud16").asString)

        val editRes = ProfilePublisher.publish(
            context = context,
            base = oldObj,
            baseCreatedAt = latestMetadata(pub)!!.event.createdAt,
            edits = ProfileEdits("bob2", "", "")
        )
        assertTrue(editRes is ProfilePublisher.Result.Sent)
        val editObj = JsonParser.parseString(latestMetadata(pub)!!.event.content).asJsonObject
        assertEquals(EIP55_ADDR_B, editObj.get(ProfileMetadata.BASE_FIELD).asString)
    }

    @Test
    fun firstProfileWithUnreadableBaseAddressPublishesNeitherPaymentAddress(): Unit = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val pub = FeedAccount.state.value.publicKeyHex!!
        BaseWalletRuntime.baseAddressOverrideForTests = { null }

        val res = ProfilePublisher.publishFirstProfile(context, "Starter")

        assertTrue(res is ProfilePublisher.Result.Sent)
        val obj = JsonParser.parseString(latestMetadata(pub)!!.event.content).asJsonObject
        assertEquals("Starter", obj.get("name").asString)
        assertFalse(obj.has(ProfileMetadata.KASPA_FIELD))
        assertFalse(obj.has(ProfileMetadata.BASE_FIELD))
        assertFalse(FeedAccount.kaspaInProfile.value)
    }

    @Test
    fun walletHostLogicClassifiesBaseAndCombinedProfilePaymentAddressStatuses() {
        val kaspaA = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val kaspaB = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address

        assertEquals(
            ProfileWalletStatus.LoadingOrUnavailable,
            WalletHostLogic.profileBaseWalletStatus(null, EIP55_ADDR_A, profileLoaded = true)
        )
        assertEquals(
            ProfileWalletStatus.LoadingOrUnavailable,
            WalletHostLogic.profileBaseWalletStatus(EIP55_ADDR_A, null, profileLoaded = false)
        )
        assertEquals(
            ProfileWalletStatus.NotPublished,
            WalletHostLogic.profileBaseWalletStatus(EIP55_ADDR_A, null, profileLoaded = true)
        )
        assertEquals(
            ProfileWalletStatus.NotPublished,
            WalletHostLogic.profileBaseWalletStatus(EIP55_ADDR_A, BAD_CHECKSUM_ADDR_A, profileLoaded = true)
        )
        assertEquals(
            ProfileWalletStatus.Synced(EIP55_ADDR_A),
            WalletHostLogic.profileBaseWalletStatus(EIP55_ADDR_A, EIP55_ADDR_A.lowercase(), profileLoaded = false)
        )
        assertEquals(
            ProfileWalletStatus.DifferentWallet(EIP55_ADDR_B),
            WalletHostLogic.profileBaseWalletStatus(EIP55_ADDR_A, EIP55_ADDR_B, profileLoaded = false)
        )

        assertEquals(
            ProfileWalletStatus.Synced(kaspaA),
            WalletHostLogic.profilePaymentAddressesStatus(
                inAppKaspaAddress = kaspaA,
                profileKaspaAddress = kaspaA,
                inAppBaseAddress = EIP55_ADDR_A,
                profileBaseAddress = EIP55_ADDR_A.lowercase(),
                profileLoaded = true
            )
        )
        assertEquals(
            ProfileWalletStatus.NotPublished,
            WalletHostLogic.profilePaymentAddressesStatus(
                inAppKaspaAddress = kaspaA,
                profileKaspaAddress = kaspaA,
                inAppBaseAddress = EIP55_ADDR_A,
                profileBaseAddress = null,
                profileLoaded = true
            )
        )
        assertEquals(
            ProfileWalletStatus.DifferentWallet(EIP55_ADDR_B),
            WalletHostLogic.profilePaymentAddressesStatus(
                inAppKaspaAddress = kaspaA,
                profileKaspaAddress = kaspaA,
                inAppBaseAddress = EIP55_ADDR_A,
                profileBaseAddress = EIP55_ADDR_B,
                profileLoaded = true
            )
        )
        assertEquals(
            ProfileWalletStatus.DifferentWallet(kaspaB),
            WalletHostLogic.profilePaymentAddressesStatus(
                inAppKaspaAddress = kaspaA,
                profileKaspaAddress = kaspaB,
                inAppBaseAddress = EIP55_ADDR_A,
                profileBaseAddress = EIP55_ADDR_A,
                profileLoaded = true
            )
        )
    }
}
