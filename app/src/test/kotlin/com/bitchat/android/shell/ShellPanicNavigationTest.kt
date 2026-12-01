package com.bitchat.android.shell

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class ShellPanicNavigationTest {

    @Before
    fun setUp() {
        ShellNavigator.reset()
    }

    @After
    fun tearDown() {
        ShellNavigator.reset()
    }

    @Test
    fun `reset clears any pending panic request`() {
        ShellNavigator.requestPanic()
        assertTrue(ShellNavigator.panicRequested)

        ShellNavigator.reset()
        assertFalse(ShellNavigator.panicRequested)
    }
}
