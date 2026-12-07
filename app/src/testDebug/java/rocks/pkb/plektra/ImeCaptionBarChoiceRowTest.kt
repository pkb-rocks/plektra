package rocks.pkb.plektra

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rocks.pkb.plektra.SettingsManager.ImeCaptionBarChoice
import rocks.pkb.plektra.inputmethod.DeviceSpecific
import rocks.pkb.plektra.inputmethod.ShadowConnectedInputDevices

/** The caption bar row offers automatic, always hide and always show, and follows the keyboard. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], shadows = [ShadowConnectedInputDevices::class])
class ImeCaptionBarChoiceRowTest {
    @get:Rule val compose = createComposeRule()
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun string(id: Int) = context.getString(id)
    private val automaticShown get() = string(R.string.keyboard_bar_ime_caption_bar_automatic_shown)
    private val automaticHidden get() = string(R.string.keyboard_bar_ime_caption_bar_automatic_hidden)

    @Before
    fun setUp() {
        DeviceSpecific.clearTestOverrides()
        ShadowConnectedInputDevices.reset()
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @After
    fun tearDown() {
        ShadowConnectedInputDevices.reset()
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @Test
    fun theAutomaticValueFollowsConnectingAndDisconnectingWhileShown() {
        compose.setContent { ImeCaptionBarChoiceRow() }
        compose.onNodeWithText(automaticShown).assertIsDisplayed()

        ShadowConnectedInputDevices.connect(ShadowConnectedInputDevices.externalKeyboard(71))
        compose.waitForIdle()
        compose.onNodeWithText(automaticHidden).assertIsDisplayed()

        ShadowConnectedInputDevices.disconnect(71)
        compose.waitForIdle()
        compose.onNodeWithText(automaticShown).assertIsDisplayed()
        assertFalse("following the keyboard stores nothing", prefs().contains(SettingsManager.KEY_HIDE_IME_CAPTION_BAR))
    }

    @Test
    fun aFixedChoiceLeadsBackToAutomatic() {
        compose.setContent { ImeCaptionBarChoiceRow() }
        choose(automaticShown, string(R.string.keyboard_bar_ime_caption_bar_hide))
        assertEquals(ImeCaptionBarChoice.HIDE, SettingsManager.getImeCaptionBarChoice(context))

        choose(string(R.string.keyboard_bar_ime_caption_bar_hide), string(R.string.keyboard_bar_ime_caption_bar_show))
        assertEquals(ImeCaptionBarChoice.SHOW, SettingsManager.getImeCaptionBarChoice(context))

        choose(string(R.string.keyboard_bar_ime_caption_bar_show), automaticShown)
        assertEquals(ImeCaptionBarChoice.AUTOMATIC, SettingsManager.getImeCaptionBarChoice(context))
        assertFalse("automatic removes the stored choice", prefs().contains(SettingsManager.KEY_HIDE_IME_CAPTION_BAR))
        compose.onNodeWithText(automaticShown).assertIsDisplayed()
    }

    @Test
    fun aChoiceStoredElsewhereReachesTheOpenRow() {
        compose.setContent { ImeCaptionBarChoiceRow() }
        SettingsManager.setHideImeCaptionBar(context, true)
        compose.waitForIdle()
        compose.onNodeWithText(string(R.string.keyboard_bar_ime_caption_bar_hide)).assertIsDisplayed()
    }

    private fun choose(current: String, option: String) {
        compose.onNodeWithText(current).performClick()
        compose.waitForIdle()
        // The current value also shows on the row behind the dialog; pick the dialog's option.
        compose.onNode(hasText(option) and hasAnyAncestor(isDialog())).performClick()
        compose.waitForIdle()
    }

    private fun prefs() = SettingsManager.getPreferences(context)
}
