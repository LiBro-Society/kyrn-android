package app.kyrn.ui.screens.chat

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChatScrollLogicTest {
    @Test
    fun emptyListCountsAsNearBottom() {
        assertTrue(ChatScrollLogic.isNearBottom(null, 0))
    }

    @Test
    fun nullIndexWithItemsIsNotNearBottom() {
        assertFalse(ChatScrollLogic.isNearBottom(null, 5))
    }

    @Test
    fun lastItemVisibleIsNearBottom() {
        assertTrue(ChatScrollLogic.isNearBottom(9, 10))
    }

    @Test
    fun secondToLastVisibleIsNearBottom() {
        assertTrue(ChatScrollLogic.isNearBottom(8, 10))
    }

    @Test
    fun thirdToLastVisibleIsNotNearBottom() {
        assertFalse(ChatScrollLogic.isNearBottom(7, 10))
    }

    @Test
    fun farUpIsNotNearBottom() {
        assertFalse(ChatScrollLogic.isNearBottom(0, 50))
    }

    @Test
    fun keyboardOpenWhilePinnedScrolls() {
        assertTrue(ChatScrollLogic.shouldScrollOnIme(imeVisible = true, wasNearBottom = true, itemCount = 3))
    }

    @Test
    fun keyboardHiddenDoesNotScroll() {
        assertFalse(ChatScrollLogic.shouldScrollOnIme(imeVisible = false, wasNearBottom = true, itemCount = 3))
    }

    @Test
    fun keyboardOpenWhileScrolledUpDoesNotScroll() {
        assertFalse(ChatScrollLogic.shouldScrollOnIme(imeVisible = true, wasNearBottom = false, itemCount = 3))
    }

    @Test
    fun keyboardOpenWithNoItemsDoesNotScroll() {
        assertFalse(ChatScrollLogic.shouldScrollOnIme(imeVisible = true, wasNearBottom = true, itemCount = 0))
    }
}
