package app.kyrn.ui.screens.messages

import android.app.Application
import android.content.pm.ActivityInfo
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import org.junit.Assert.assertEquals
import androidx.test.core.app.ApplicationProvider
import org.junit.Rule
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MessagesPhoneNudgeTest {
    val rule = createComposeRule()

    private val registerHostActivity = object : ExternalResource() {
        override fun before() {
            val app = ApplicationProvider.getApplicationContext<Application>()
            shadowOf(app.packageManager).addOrUpdateActivity(
                ActivityInfo().apply {
                    name = ComponentActivity::class.java.name
                    packageName = app.packageName
                }
            )
        }
    }

    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(registerHostActivity).around(rule)

    private val nudge = "nudge text"
    private val restore = "restore label"
    private val useThisPhone = "use this phone label"
    private var restores = 0
    private var takeOvers = 0

    private fun show(busy: Boolean = false) {
        rule.setContent {
            PhoneNudgeCard(
                text = nudge,
                restoreLabel = restore,
                useThisPhoneLabel = useThisPhone,
                busy = busy,
                onRestoreBackup = { restores++ },
                onUseThisPhone = { takeOvers++ }
            )
        }
    }

    @Test
    fun showsTextAndBothActions() {
        show()
        rule.onNodeWithText(nudge).assertIsDisplayed()
        rule.onNodeWithText(restore).assertIsDisplayed()
        rule.onNodeWithText(useThisPhone).assertIsDisplayed()
    }

    @Test
    fun restoreRoutesToTheRestoreAction() {
        show()
        rule.onNodeWithText(restore).performClick()
        assertEquals(1, restores)
        assertEquals(0, takeOvers)
    }

    @Test
    fun useThisPhoneRoutesToTakeOver() {
        show()
        rule.onNodeWithText(useThisPhone).performClick()
        assertEquals(1, takeOvers)
        assertEquals(0, restores)
    }

    @Test
    fun takeOverIsDisabledWhileRunning() {
        show(busy = true)
        rule.onNodeWithText(useThisPhone).performClick()
        assertEquals(0, takeOvers)
    }
}
