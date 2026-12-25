package app.kyrn.ui.screens.chat

internal object ChatScrollLogic {
    fun isNearBottom(lastVisibleIndex: Int?, itemCount: Int): Boolean {
        if (itemCount == 0) return true
        return lastVisibleIndex != null && lastVisibleIndex >= itemCount - 2
    }

    fun shouldScrollOnIme(imeVisible: Boolean, wasNearBottom: Boolean, itemCount: Int): Boolean =
        imeVisible && wasNearBottom && itemCount > 0
}
