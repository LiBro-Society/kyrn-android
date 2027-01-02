package app.kyrn.play.impostor

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class ImpostorWordDecksTest {
    @Test
    fun shipsAtLeastEightRichCleanCategories() {
        val decks = ImpostorWordDecks.allDecks()
        assertTrue("Expected >= 8 categories", decks.size >= 8)
        val required = setOf("everyday", "food", "places", "animals", "travel", "movies_tv", "sports", "tech")
        val ids = decks.map { it.id }.toSet()
        assertTrue("Missing required decks: ${required - ids}", ids.containsAll(required))

        var totalWords = 0
        for (deck in decks) {
            assertTrue("Deck ${deck.id} must have >= 24 words", deck.words.size >= 24)
            assertEquals("Deck ${deck.id} has duplicate words", deck.words.size, deck.words.distinct().size)
            for (word in deck.words) {
                assertTrue("Blank word in ${deck.id}", word.isNotBlank())
                assertTrue("Word too long in ${deck.id}: $word", word.length <= 32)
                assertFalse(
                    "Control/invisible char in word: $word",
                    ImpostorProtocol.CONTROL_OR_FORMAT.containsMatchIn(word)
                )
            }
            totalWords += deck.words.size
        }
        assertTrue("Expected >= 200 words total, got $totalWords", totalWords >= 200)
    }

    @Test
    fun safeLookupsNeverThrowOnInvalidIdsOrBounds() {
        assertNull(ImpostorWordDecks.deckById(null))
        assertNull(ImpostorWordDecks.deckById(""))
        assertNull(ImpostorWordDecks.deckById("unknown_deck"))
        assertNull(ImpostorWordDecks.deckById(ImpostorWordDecks.RANDOM_DECK_ID))
        assertFalse(ImpostorWordDecks.isConcreteDeckId(ImpostorWordDecks.RANDOM_DECK_ID))
        assertTrue(ImpostorWordDecks.isConcreteDeckId("food"))

        assertNull(ImpostorWordDecks.wordAt(null, 0))
        assertNull(ImpostorWordDecks.wordAt("food", -1))
        assertNull(ImpostorWordDecks.wordAt("food", 999))
        assertNull(ImpostorWordDecks.wordAt(ImpostorWordDecks.RANDOM_DECK_ID, 0))
        assertNotNull(ImpostorWordDecks.wordAt("food", 0))
    }

    @Test
    fun resolveDeckIdAlwaysReturnsConcreteDeck() {
        val rng = SecureRandom()
        assertEquals("animals", ImpostorWordDecks.resolveDeckId("animals", rng))
        assertEquals("movies_tv", ImpostorWordDecks.resolveDeckId("MOVIES_TV", rng))
        val randomPick = ImpostorWordDecks.resolveDeckId(ImpostorWordDecks.RANDOM_DECK_ID, rng)
        assertTrue(ImpostorWordDecks.isConcreteDeckId(randomPick))
        val fallbackPick = ImpostorWordDecks.resolveDeckId("not_a_real_deck", rng)
        assertTrue(ImpostorWordDecks.isConcreteDeckId(fallbackPick))
        val nullPick = ImpostorWordDecks.resolveDeckId(null, rng)
        assertTrue(ImpostorWordDecks.isConcreteDeckId(nullPick))
    }
}
