package rocks.pkb.plektra

import android.content.Context
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.inputmethod.AutoCorrector

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-rUS-w411dp-h2400dp")
class AutoCorrectSettingsScreenUiTest {

    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()

    @Before
    fun setUp() {
        SettingsManager.getPreferences(context).edit().clear().commit()
        SettingsManager.setKeyboardLayoutAutoByLocale(context, false)
        SettingsManager.setKeyboardLayout(context, "qwertz")
        AutoCorrector.loadCorrections(context.assets, context)

        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val germanSubtype = InputMethodSubtype.InputMethodSubtypeBuilder()
            .setSubtypeLocale("de_DE")
            .setSubtypeMode("keyboard")
            .setSubtypeExtraValue("KeyboardLayoutSet=qwertz")
            .build()
        shadowOf(imm).setCurrentInputMethodSubtype(germanSubtype)
    }

    @After
    fun tearDown() {
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    private fun switchRowWithText(text: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
            .and(hasText(text, substring = true))

    private fun languageSwitch(languageLabel: String): SemanticsMatcher =
        SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch)
            .and(hasContentDescription(languageLabel))

    @Test
    fun unsetListShowsEffectiveActiveLanguagesAndTogglingPreservesThem() {
        assertFalse(SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context))

        compose.setContent { AutoCorrectSettingsScreen(onBack = {}) }
        compose.waitForIdle()

        val followRow = compose.onNode(
            switchRowWithText(context.getString(R.string.auto_correct_follow_active_languages_title))
        )
        val englishSwitch = compose.onNode(languageSwitch("English"))
        val germanSwitch = compose.onNode(languageSwitch("Deutsch"))
        val frenchSwitch = compose.onNode(languageSwitch("Français"))
        val plektraSwitch = compose.onNode(
            languageSwitch(context.getString(R.string.auto_correct_ricette_plektra_name))
        )

        // Automatic mode: active German + Ricette Plektra are shown as active, NOT English system locale.
        followRow.performScrollTo().assertIsOn()
        germanSwitch.performScrollTo().assertIsOn()
        plektraSwitch.performScrollTo().assertIsOn()
        englishSwitch.performScrollTo().assertIsOff()
        frenchSwitch.performScrollTo().assertIsOff()

        // Tapping another language starts from the effective languages and adds the tapped entry.
        frenchSwitch.performScrollTo().performClick()
        compose.waitForIdle()

        assertTrue(SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context))
        assertEquals(
            setOf("de", "x-plektra", "fr"),
            SettingsManager.getAutoCorrectEnabledLanguages(context)
        )
        followRow.performScrollTo().assertIsOff()
        germanSwitch.performScrollTo().assertIsOn()
        plektraSwitch.performScrollTo().assertIsOn()
        frenchSwitch.performScrollTo().assertIsOn()
        englishSwitch.performScrollTo().assertIsOff()

        // Turning "Follow" back ON clears the explicit list.
        followRow.performScrollTo().performClick()
        compose.waitForIdle()

        assertFalse(SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context))
        followRow.assertIsOn()
        germanSwitch.performScrollTo().assertIsOn()
        plektraSwitch.performScrollTo().assertIsOn()
        frenchSwitch.performScrollTo().assertIsOff()

        // Turning "Follow" OFF pins the currently effective languages (de + x-plektra), NOT English system locale.
        followRow.performScrollTo().performClick()
        compose.waitForIdle()

        assertTrue(SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context))
        assertEquals(
            setOf("de", "x-plektra"),
            SettingsManager.getAutoCorrectEnabledLanguages(context)
        )
        followRow.assertIsOff()
        germanSwitch.performScrollTo().assertIsOn()
        plektraSwitch.performScrollTo().assertIsOn()
        englishSwitch.performScrollTo().assertIsOff()
    }
}
