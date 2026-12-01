package com.bitchat.android.ui.kit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ToastControllerTest {
    @Test
    fun durationsMatchTheDesign() {
        assertEquals(3200L, ToastController.durationMillis(hasAction = true))
        assertEquals(2800L, ToastController.durationMillis(hasAction = false))
    }

    @Test
    fun newToastReplacesTheOldOneAndDismissClears() {
        val c = ToastController()
        c.show("one")
        c.show("two", "Undo") {}
        assertEquals("two", c.current?.message)
        assertEquals("Undo", c.current?.actionLabel)
        c.dismiss()
        assertNull(c.current)
    }
}
