package com.bitchat.android.ui.kit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AvatarLogicTest {
    private val keyA = "3bf0c63fcb93463407af97a5e5ee64fa883d107ef9e558472c4eb9aaaefa459d"
    private val keyB = "7e7e9c42a91bfef19fa929e5fda1b72e0ebc1a4c1141673e2794234d86addf4e"

    @Test
    fun sameKeyAlwaysGivesSameColour() {
        assertEquals(AvatarLogic.colorFor(keyA), AvatarLogic.colorFor(keyA))
        assertEquals(AvatarLogic.colorFor(keyA), AvatarLogic.colorFor(keyA.uppercase()))
        assertEquals(AvatarLogic.colorFor(keyA), AvatarLogic.colorFor("  $keyA "))
    }

    @Test
    fun colourComesFromThePalette() {
        listOf(keyA, keyB, "", "x", "0".repeat(64)).forEach {
            assertTrue(AvatarLogic.colorFor(it) in AvatarLogic.PALETTE)
        }
    }

    @Test
    fun differentKeysSpreadOverThePalette() {
        val colours = (0 until 200).map { AvatarLogic.colorFor("key$it") }.toSet()
        assertTrue("expected several colours, got ${colours.size}", colours.size >= 6)
    }

    @Test
    fun initialsAreFirstLettersOfFirstTwoWords() {
        assertEquals("MO", AvatarLogic.initials("Maya Okafor", keyA))
        assertEquals("AV", AvatarLogic.initials("ari vale", keyA))
        assertEquals("JR", AvatarLogic.initials("  Jon   Reyes  ", keyA))
        assertEquals("AB", AvatarLogic.initials("Ann Bee Cee", keyA))
        assertEquals("R", AvatarLogic.initials("river_walker", keyA))
    }

    @Test
    fun blankNameFallsBackToKeyThenQuestionMark() {
        assertEquals("3B", AvatarLogic.initials(null, keyA))
        assertEquals("3B", AvatarLogic.initials("   ", keyA))
        assertEquals("?", AvatarLogic.initials("", ""))
    }

    @Test
    fun initialsKeepWholeSymbolsOutsideTheBasicPlane() {
        // U+1D4D0 (mathematical bold script A) is a surrogate pair in UTF-16
        val name = "𝓐lice Bo"
        assertEquals("𝓐B", AvatarLogic.initials(name, keyA))
    }
}
