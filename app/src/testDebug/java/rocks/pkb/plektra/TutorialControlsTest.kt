package rocks.pkb.plektra

import android.content.Context
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rocks.pkb.plektra.update.ReleaseNotesSummary

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "en-rUS-w600dp-h300dp-land")
class TutorialControlsTest {
    @get:Rule val compose = createComposeRule()
    private fun text(id: Int) = ApplicationProvider.getApplicationContext<Context>().getString(id)

    @Test
    fun setupOnlyShowsKeyboardControlsThatApplyToThisDevice() {
        assertEquals(TutorialPageType.ImeCaptionBar, keyboardTutorialPage(true, true, true))
        assertEquals(null, keyboardTutorialPage(true, true, false))
        assertEquals(null, keyboardTutorialPage(false, true, true))
        assertEquals(null, keyboardTutorialPage(false, true, false))
        assertEquals(TutorialPageType.SoftwareKeyboard, keyboardTutorialPage(false, false, true))
        assertEquals(TutorialPageType.SoftwareKeyboard, keyboardTutorialPage(false, false, false))
    }

    @Test
    @Config(qualifiers = "en-rUS-w540dp-h600dp")
    fun captionPreviewKeepsBothChoicesVisibleAndStationaryInAShortWindow() {
        compose.setContent {
            MaterialTheme {
                TutorialImeCaptionBarPageContent(
                    androidx.compose.ui.Modifier.height(384.dp)
                )
            }
        }
        val with = compose.onNodeWithText(text(R.string.preview_with_bar)).assertIsDisplayed()
        val without = compose.onNodeWithText(text(R.string.preview_without_bar)).assertIsDisplayed()
        val before = with.fetchSemanticsNode().boundsInRoot
        without.performClick()
        compose.waitForIdle()
        assertEquals(before, with.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        with.performClick()
        compose.waitForIdle()
        assertEquals(before, with.fetchSemanticsNode().boundsInRoot)
    }

    @Test
    fun finishLabelAndIconAreOneClickableControlInShortWindows() {
        var count = 0
        val restoration = StateRestorationTester(compose)
        restoration.setContent {
            MaterialTheme {
                TutorialReadyPageContent(
                    onComplete = { count++ }
                )
            }
        }
        compose.onNodeWithText(text(R.string.about_support_project)).performScrollTo().assertHasClickAction()
        compose.onNodeWithText(text(R.string.tutorial_finish)).performScrollTo().assertHasClickAction().performClick()
        compose.runOnIdle { assertEquals(1, count) }
        restoration.emulateSavedInstanceStateRestore()
        compose.mainClock.advanceTimeBy(900L)
        compose.runOnIdle { assertEquals(1, count) }
    }

    @Test
    fun trackpadTutorialStaysOpenOnTheSameStepAfterRotation() {
        val restoration = StateRestorationTester(compose)
        restoration.setContent { MaterialTheme { TrackpadGestureSettingsScreen(onBack = {}) } }
        compose.onNodeWithText(text(R.string.trackpad_gestures_show_tutorial)).performScrollTo().performClick()
        compose.onNodeWithText(text(R.string.trackpad_tutorial_next)).performClick()
        restoration.emulateSavedInstanceStateRestore()
        compose.onNodeWithText(text(R.string.trackpad_tutorial_how_it_works_title)).assertExists()
    }

    private fun openThirdPage(requiresShizuku: Boolean) {
        compose.setContent { MaterialTheme { TrackpadTutorialDialog(requiresShizuku) {} } }
        repeat(2) { compose.onNodeWithText(text(R.string.trackpad_tutorial_next)).performClick() }
    }

    @Test
    fun nativeTrackpadSkipsShizuku() {
        openThirdPage(false)
        compose.onNodeWithText(text(R.string.trackpad_tutorial_shizuku_required_title)).assertDoesNotExist()
        compose.onNodeWithText(text(R.string.trackpad_tutorial_tips_title)).assertExists()
        compose.onNodeWithText(text(R.string.trackpad_tutorial_complete)).assertHasClickAction()
    }

    @Test
    fun shizukuTrackpadShowsSetup() {
        openThirdPage(true)
        compose.onNodeWithText(text(R.string.trackpad_tutorial_shizuku_required_title)).assertExists()
        compose.onNodeWithText(text(R.string.trackpad_tutorial_next)).performClick()
        compose.onNodeWithText(text(R.string.trackpad_tutorial_tips_title)).assertExists()
    }

    @Test
    fun upgradeHighlightsAvoidNightlyAndDuplicateLanguageModelPrompt() {
        for (language in listOf("de", "en", "it")) {
            val highlights = ReleaseNotesSummary.fallback(ApplicationProvider.getApplicationContext(), "27.01", language).highlights
            assertTrue("Expected fallback highlights for $language", highlights.isNotEmpty())
            for (text in highlights) {
                assertFalse(text, text.contains("Nightly"))
            }
        }
    }
}
