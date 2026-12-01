package com.bitchat.android.kaspa

import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.ProfileData
import com.bitchat.android.kaspa.core.KaspaMass
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.SendFeeModel
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class KaspaWalletUiModelTest {

    @Test
    fun backupReminderBannerAppearsOnceFundedUntilBackedUp() {
        val unfunded = WalletUiSnapshot(hasReceivedFunds = false)
        val funded = WalletUiSnapshot(hasReceivedFunds = true, balanceSompi = 100_000_000L)
        val unbackedAccount = FeedAccount.State(loaded = true, publicKeyHex = "a".repeat(64), walletBackedUp = false)
        val backedAccount = unbackedAccount.copy(walletBackedUp = true)

        assertFalse(KaspaWalletUiModel.shouldShowBackupReminder(unbackedAccount, unfunded))
        assertTrue(KaspaWalletUiModel.shouldShowBackupReminder(unbackedAccount, funded))
        assertFalse(KaspaWalletUiModel.shouldShowBackupReminder(backedAccount, funded))
    }

    @Test
    fun useInAppWalletAddressFillsEmptyProfileWithoutOverwritingExisting() {
        val inAppAddr = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val customAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address

        assertTrue(KaspaWalletUiModel.canUseInAppAddressForProfile(null, inAppAddr))
        assertFalse(KaspaWalletUiModel.canUseInAppAddressForProfile(customAddr, inAppAddr))

        assertEquals(inAppAddr, KaspaWalletUiModel.resolveProfileAddressForInAppUse(null, inAppAddr))
        assertEquals(customAddr, KaspaWalletUiModel.resolveProfileAddressForInAppUse(customAddr, inAppAddr))
    }

    @Test
    fun contactsListFiltersValidKaspaAddressesAndSortsByName() {
        val aliceAddr = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val bobAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val emptyRaw = com.google.gson.JsonObject()
        val profiles = mapOf(
            "b".repeat(64) to ProfileData(name = "Bob", displayName = null, about = null, picture = null, kaspaAddress = bobAddr, raw = emptyRaw),
            "c".repeat(64) to ProfileData(name = "NoWallet", displayName = null, about = null, picture = null, kaspaAddress = "not-an-address", raw = emptyRaw),
            "a".repeat(64) to ProfileData(name = "Alice", displayName = null, about = null, picture = null, kaspaAddress = aliceAddr, raw = emptyRaw)
        )

        val contacts = KaspaWalletUiModel.knownContactsWithKaspaAddress(profiles)
        assertEquals(listOf("Alice", "Bob"), contacts.map { it.displayName })
    }

    @Test
    fun maxSendSubtractsSingleOutputFeeAndPreviewsFee() {
        val addr = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val coin = UtxoEntry(
            addr,
            Outpoint("ab".repeat(32), 0),
            UtxoData(100_000_000L, ScriptPublicKey("aa"), 5000, false)
        )
        val max = KaspaWalletUiModel.maxSendSompi(listOf(coin), KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM)
        val singleOutFee = KaspaMass.calculateFee(KaspaMass.calculateMass(1, listOf(34), 0), KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM)
        assertEquals(100_000_000L - singleOutFee, max)
    }

    @Test
    fun buildSendReviewCapturesFullAddressAmountAndFeeAndRejectsInvalidInputs() {
        val addr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val review = KaspaWalletUiModel.buildSendReview(
            toAddress = "  $addr  ",
            amountText = "1.25",
            estimatedFeeSompi = 3_400L,
            recipientName = " Alice "
        )!!
        assertEquals(addr, review.toAddress)
        assertEquals(125_000_000L, review.amountSompi)
        assertEquals(3_400L, review.estimatedFeeSompi)
        assertEquals("Alice", review.recipientName)

        assertNull(KaspaWalletUiModel.buildSendReview("not-a-kaspa-address", "1.0", 2_000L))
        assertNull(KaspaWalletUiModel.buildSendReview(addr, "0", 2_000L))
        assertNull(KaspaWalletUiModel.buildSendReview(addr, "-5", 2_000L))
    }

    @Test
    fun buildMixedHistoryMixesByTimestampAndFormatsTipsAndContacts() {
        val ourAddr = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val senderAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val unknownAddr = KaspaWalletKey.fromWalletSeedHex("33".repeat(32))!!.address
        val emptyRaw = com.google.gson.JsonObject()
        val alicePub = "aa".repeat(32)
        val profiles = mapOf(
            alicePub to ProfileData("alice", "Alice", null, null, senderAddr, emptyRaw)
        )

        val sentOld = PaymentRecord("s1", "10".repeat(32), ourAddr, unknownAddr, 50_000_000L, 2_000L, PaymentStatus.CONFIRMED, createdAtMs = 1_000L)
        val recvTip = ReceivedPaymentRecord("20".repeat(32), ourAddr, 100_000_000L, unknownAddr, blockTimeMs = 3_000L, isAccepted = true)
        val recvDirect = ReceivedPaymentRecord("30".repeat(32), ourAddr, 200_000_000L, senderAddr, blockTimeMs = 2_000L, isAccepted = true)
        val tipMap = mapOf(
            "20".repeat(32) to VerifiedTipReceiptCache("ev1", "20".repeat(32), "p1", "bb".repeat(32), ourAddr, 100_000_000L, true, 3_000L, senderPubkey = alicePub)
        )

        val items = KaspaWalletUiModel.buildMixedHistory(listOf(sentOld), listOf(recvTip, recvDirect), tipMap, profiles)
        assertEquals(3, items.size)
        val first = items[0] as PaymentHistoryItem.Received
        val second = items[1] as PaymentHistoryItem.Received
        val third = items[2] as PaymentHistoryItem.Sent
        assertEquals("Tip from Alice", first.displayTitle)
        assertEquals("Alice", second.displayTitle)
        assertEquals("s1", third.record.id)
    }

    @Test
    fun previewSendFeeUsesSingleInputBaseFeeWhenAmountIsEmpty() {
        val addr = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val utxos = listOf(
            UtxoEntry(addr, Outpoint("11".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey("aa"), 5000, false)),
            UtxoEntry(addr, Outpoint("22".repeat(32), 0), UtxoData(200_000_000L, ScriptPublicKey("aa"), 5001, false))
        )
        val (fee, warn) = KaspaWalletUiModel.previewSendFee(utxos, "", KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM)
        assertEquals(SendFeeModel.baseFee(1, KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM), fee)
        assertNull(warn)
    }

    @Test
    fun previewSendFeeShowsNotEnoughKasWhenTwoCoinsLeaveLessThanTwoInputFee() {
        val addr = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val rate = KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM
        val utxos = listOf(
            UtxoEntry(addr, Outpoint("11".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey("aa"), 5000, false)),
            UtxoEntry(addr, Outpoint("22".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey("aa"), 5001, false))
        )
        val oneInputFee = SendFeeModel.baseFee(1, rate)
        val twoInputFee = SendFeeModel.baseFee(2, rate)
        val total = 200_000_000L
        // Leaves more than 1-input fee (~203,600) so only a 2-input fee check triggers "Not enough KAS".
        val amountSompi = total - (oneInputFee + 1_000L)
        assertTrue(total < amountSompi + twoInputFee)

        val (fee, warn) = KaspaWalletUiModel.previewSendFee(
            utxos,
            com.bitchat.android.kaspa.core.KaspaUnit.plain(amountSompi),
            rate
        )
        assertEquals(twoInputFee, fee)
        assertEquals("Not enough KAS", warn)
    }

    @Test
    fun walletInfoIncludesNearbyGatewayPrivacyLine() {
        assertTrue(
            KaspaWalletUiModel.NEARBY_GATEWAY_PRIVACY_LINE.contains(
                "nearby phones",
                ignoreCase = true
            )
        )
    }

    @Test
    fun previewSendFeeReturnsNotEnoughKasOnZeroBalance() {
        val (_, warn) = KaspaWalletUiModel.previewSendFee(
            emptyList(),
            "1",
            KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM
        )
        assertEquals("Not enough KAS", warn)
    }

    @Test
    fun realRecipientScriptLengthUpdatesMaxPreviewAndTipSheetForP2shAndEcdsa() {
        val ownAddr = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val p2shAddr = com.bitchat.android.kaspa.core.KaspaAddress.encode(
            version = 8,
            payload = ByteArray(32) { 0x22 }
        )
        val ecdsaAddr = com.bitchat.android.kaspa.core.KaspaAddress.encode(
            version = 1,
            payload = ByteArray(33) { 0x02 }
        )
        val coin = UtxoEntry(
            ownAddr,
            Outpoint("11".repeat(32), 0),
            UtxoData(500_000_000L, ScriptPublicKey("aa"), 5000, false)
        )
        val rate = KaspaMass.MINIMUM_FEE_RATE_SOMPI_PER_GRAM

        assertEquals(35, KaspaWalletUiModel.recipientScriptLength(p2shAddr))
        assertEquals(35, KaspaWalletUiModel.recipientScriptLength(ecdsaAddr))

        val maxSchnorr = KaspaWalletUiModel.maxSendSompi(listOf(coin), rate, ownAddr)
        val maxP2sh = KaspaWalletUiModel.maxSendSompi(listOf(coin), rate, p2shAddr)
        // 1 extra script byte = 11 grams = 1,100 sompi at 100 sompi/gram
        assertEquals(1_100L, maxSchnorr - maxP2sh)

        val (feeSchnorr, _) = KaspaWalletUiModel.previewSendFee(listOf(coin), "1", rate, ownAddr)
        val (feeP2sh, _) = KaspaWalletUiModel.previewSendFee(listOf(coin), "1", rate, p2shAddr)
        assertEquals(1_100L, feeP2sh - feeSchnorr)

        val tipSchnorr = KaspaTipSheetModel.evaluate(listOf(coin), 100_000_000L, rate, ownAddr)
        val tipEcdsa = KaspaTipSheetModel.evaluate(listOf(coin), 100_000_000L, rate, ecdsaAddr)
        assertEquals(1_100L, tipEcdsa.estimatedFeeSompi - tipSchnorr.estimatedFeeSompi)
    }

    @Test
    fun foldedChangeNoticeShowsWhenExceedingTenPercentOfAmount() {
        assertNull(KaspaWalletUiModel.foldedChangeNotice(100_000_000L, 10_000_000L))
        assertEquals(
            "0.098 KAS goes to the network as fee",
            KaspaWalletUiModel.foldedChangeNotice(50_000_000L, 9_800_000L)
        )
    }

    @Test
    fun unsignedVerifiedTipReceiptShowsTipWithNoSenderName() {
        val ourAddr = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val senderAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val alicePub = "aa".repeat(32)
        val profiles = mapOf(
            alicePub to ProfileData("alice", "Alice", null, null, senderAddr, com.google.gson.JsonObject())
        )
        val recvTip = ReceivedPaymentRecord("20".repeat(32), ourAddr, 100_000_000L, senderAddr, blockTimeMs = 3_000L, isAccepted = true)
        val unsignedReceipt = VerifiedTipReceiptCache(
            eventId = "ev1",
            txId = "20".repeat(32),
            postId = "p1",
            recipientPubkey = "bb".repeat(32),
            recipientAddress = ourAddr,
            amountSompi = 100_000_000L,
            verified = true,
            checkedAtMs = 3_000L,
            senderPubkey = null
        )
        val items = KaspaWalletUiModel.buildMixedHistory(
            payments = emptyList(),
            receivedPayments = listOf(recvTip),
            verifiedTipReceiptsByTxId = mapOf("20".repeat(32) to unsignedReceipt),
            profiles = profiles
        )
        val item = items.single() as PaymentHistoryItem.Received
        assertEquals("Tip", item.displayTitle)
    }
}
