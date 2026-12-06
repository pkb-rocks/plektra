package rocks.pkb.plektra

import android.content.Context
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
        AutoCorrector.loadCorrections(context.assets, context)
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
    fun unsetListShowsFollowActiveLanguagesInsteadOfSystemLanguageAndTogglingPinsSelection() {
        assertFalse(SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context))

        compose.setContent { AutoCorrectSettingsScreen(onBack = {}) }
        compose.waitForIdle()

        val followRow = compose.onNode(
            switchRowWithText(context.getString(R.string.auto_correct_follow_active_languages_title))
        )
        followRow.performScrollTo().assertIsOn()

        // System language ("English" on en-rUS) must NOT appear as explicitly active when no list is saved.
        val englishSwitch = compose.onNode(languageSwitch("English"))
        englishSwitch.assertIsOff()

        // Toggling a specific language switches to explicit selection mode.
        val germanSwitch = compose.onNode(languageSwitch("Deutsch"))
        germanSwitch.performScrollTo().performClick()
        compose.waitForIdle()

        assertTrue(SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context))
        assertEquals(setOf("de"), SettingsManager.getAutoCorrectEnabledLanguages(context))
        followRow.performScrollTo().assertIsOff()
        germanSwitch.performScrollTo().assertIsOn()
        englishSwitch.performScrollTo().assertIsOff()

        // Turning "Follow input and suggestion languages" back ON clears the explicit list.
        followRow.performScrollTo().performClick()
        compose.waitForIdle()

        assertFalse(SettingsManager.hasExplicitAutoCorrectEnabledLanguages(context))
        followRow.assertIsOn()
        germanSwitch.performScrollTo().assertIsOff()
    }
}
