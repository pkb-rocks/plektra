package rocks.pkb.plektra

import android.content.Intent
import android.net.Uri
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasAnyDescendant
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToKey
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.lifecycle.Lifecycle
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.dictionaries.InstalledDictionariesActivity

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h600dp")
class SettingLinkWarmStartTest {
    @get:Rule val compose = createAndroidComposeRule<SettingsActivity>()

    private fun row(title: Int) = compose.onNodeWithText(compose.activity.getString(title))

    private fun advancedCategory() = compose.onNode(
        hasText(compose.activity.getString(R.string.settings_category_advanced)) and hasClickAction()
    )

    private fun deliver(id: String) {
        compose.activityRule.scenario.onActivity { activity ->
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(SettingLinkRegistry.buildLink(id)))
                .setClass(activity, SettingsActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP)
            InstrumentationRegistry.getInstrumentation().callActivityOnNewIntent(activity, intent)
        }
        compose.waitForIdle()
    }

    @Test
    @Config(qualifiers = "w400dp-h800dp-port")
    fun clicksDisclosureSurvivesRecreationWithoutGrantingConsentOrReopeningAfterDecline() {
        if (!BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) return
        RuntimeEnvironment.setFontScale(1.5f)
        val scenario = compose.activityRule.scenario
        scenario.onActivity { activity ->
            // Start on the parent page so a replayed link cannot reopen Special buttons for us.
            activity.intent.putSettingsPage(
                SettingsPage(SettingsDestination.KeyboardsDevices,
                    keyboardsDevicesDestination = KeyboardsDevicesDestination.PowerKeyboard)
            )
        }
        scenario.recreate()
        row(R.string.clicks_bluetooth_permission_description).assertDoesNotExist()
        row(R.string.clicks_button_bindings_title).performScrollTo().performClick()
        row(R.string.clicks_launcher_interception_title).performScrollTo().performClick()
        row(R.string.clicks_disclosure_title).assertIsDisplayed()

        RuntimeEnvironment.setQualifiers("+w800dp-h400dp-land")
        scenario.recreate()
        val config = compose.activity.resources.configuration
        assertEquals(android.content.res.Configuration.ORIENTATION_LANDSCAPE, config.orientation)
        assertEquals(1.5f, config.fontScale, 0.01f)
        row(R.string.clicks_disclosure_title).assertIsDisplayed()
        row(R.string.clicks_consent).assertIsDisplayed()
        compose.runOnIdle {
            assertFalse(ClicksAccessibilityConsent.granted(compose.activity))
            assertNull(shadowOf(compose.activity).nextStartedActivity)
        }
        row(R.string.clicks_decline).performClick()
        row(R.string.clicks_launcher_interception_title).assertIsDisplayed()

        scenario.recreate()
        row(R.string.clicks_disclosure_title).assertDoesNotExist()
        row(R.string.clicks_launcher_interception_title).assertIsDisplayed()
        compose.runOnIdle {
            assertFalse(ClicksAccessibilityConsent.granted(compose.activity))
            assertNull(shadowOf(compose.activity).nextStartedActivity)
        }
    }

    @Test
    fun broadSearchOnlyComposesNearbyRowsAndKeepsPositionUntilTheQueryChanges() {
        val activity = compose.activity
        val results = SettingLinkRegistry.search(activity, "a")
        val search = compose.onNode(hasSetTextAction())
        search.performClick().performTextInput("a")
        val row = hasClickAction() and hasAnyAncestor(hasScrollToIndexAction())
        val composed = compose.onAllNodes(row).fetchSemanticsNodes().size
        // The 600 dp viewport fits about eight two-line rows. Allow room for prefetch.
        assertTrue("Composed $composed of ${results.size} hits", composed in 1..20)

        fun hit(entry: SettingEntry): SemanticsNodeInteraction {
            val path = SettingLinkRegistry.breadcrumbTitles(entry.route).joinToString(" › ", transform = activity::getString)
            return compose.onNode(row and hasText(activity.getString(entry.titleRes)) and hasText(path))
        }
        val last = results.last()
        hit(last).assertDoesNotExist()
        compose.onNode(hasScrollToIndexAction()).performScrollToKey(last.id)
        hit(last).assertIsDisplayed()
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        hit(last).assertIsDisplayed()

        // Keep the same hits so a reset cannot pass merely because the list got shorter.
        search.performClick().performTextInput(" ")
        hit(results.first()).assertIsDisplayed()
        hit(last).assertDoesNotExist()
    }

    @Test
    fun returningToSearchKeepsTheVisibleHitWhenEarlierRowsDisappear() {
        val activity = compose.activity
        val previous = SettingsManager.getNavModeEnabled(activity)
        try {
            compose.runOnIdle { SettingsManager.setNavModeEnabled(activity, true) }
            val results = SettingLinkRegistry.search(activity, "n")
            val before = results.indexOfFirst { it.id == SettingLinkIds.NAV_MODE_CTRL_HOLD }
            assertTrue(before >= 0)
            val anchor = results.drop(before + 1).first { it.id != SettingLinkIds.NAV_MODE_LAYOUT_AWARE_CTRL_SHORTCUTS }
            compose.onNode(hasSetTextAction()).performClick().performTextInput("n")
            compose.onNode(hasScrollToIndexAction()).performScrollToKey(anchor.id)
            val hit = row(anchor.titleRes).assertIsDisplayed()
            val top = hit.fetchSemanticsNode().boundsInRoot.top

            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            SettingsManager.setNavModeEnabled(activity, false)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            assertEquals(top, hit.assertIsDisplayed().fetchSemanticsNode().boundsInRoot.top, 1f)
        } finally {
            SettingsManager.setNavModeEnabled(activity, previous)
        }
    }

    @Test
    fun returningFromSearchKeepsResultsWithoutRefocusingTheKeyboard() {
        val search = compose.onNode(hasSetTextAction())
        search.performClick().performTextInput("training")
        val training = row(R.string.typing_training_title)
        training.performScrollTo().performClick()
        compose.runOnIdle {
            val started = requireNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals("advanced.typing_training", started.data?.let(SettingLinkRegistry::parseSettingLinkUri))
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        search.assertTextEquals("training").assertIsNotFocused()
        training.assertIsDisplayed()
    }

    @Test
    fun inputLanguagesShowsModelsFirstAndOpensTheDownloadTabDirectly() {
        compose.onNode(hasText(compose.activity.getString(R.string.custom_input_styles_title)) and hasClickAction())
            .performScrollTo().performClick()
        val models = row(R.string.installed_dictionaries_tab_models).assertIsDisplayed()
        val layout = row(R.string.keyboard_layout_mode_title).assertIsDisplayed()
        assertTrue(models.fetchSemanticsNode().boundsInRoot.bottom <= layout.fetchSemanticsNode().boundsInRoot.top)
        models.performClick()
        compose.runOnIdle {
            val started = requireNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(InstalledDictionariesActivity::class.java.name, started.component?.className)
            assertTrue(started.getBooleanExtra(InstalledDictionariesActivity.EXTRA_SHOW_MODELS, false))
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        models.assertIsDisplayed()
        compose.runOnIdle { assertNull(shadowOf(compose.activity).nextStartedActivity) }
    }

    @Test
    fun incomingModelLinkPreservesAnActiveSearchWithoutReopeningTheKeyboard() {
        val search = compose.onNode(hasSetTextAction())
        search.performClick().performTextInput("training")
        deliver("language.models")
        compose.runOnIdle {
            val started = requireNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertTrue(started.getBooleanExtra(InstalledDictionariesActivity.EXTRA_SHOW_MODELS, false))
        }
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        search.assertTextEquals("training").assertIsNotFocused()
        row(R.string.typing_training_title).assertIsDisplayed()
        compose.runOnIdle { assertNull(shadowOf(compose.activity).nextStartedActivity) }
    }

    @Test
    fun returningFromModelsKeepsCategoryAndScrollThenBackRevealsList() {
        advancedCategory().performScrollTo().performClick()
        val training = row(R.string.typing_training_title)
        training.performScrollTo().assertIsDisplayed()
        val before = training.fetchSemanticsNode().boundsInRoot.top
        deliver("language.models")
        compose.runOnIdle {
            val started = requireNotNull(shadowOf(compose.activity).nextStartedActivity)
            assertEquals(InstalledDictionariesActivity::class.java.name, started.component?.className)
            assertTrue(started.getBooleanExtra(InstalledDictionariesActivity.EXTRA_SHOW_MODELS, false))
            assertFalse(compose.activity.isFinishing)
        }

        // Robolectric records the child launch. Model the covered caller stopping and returning.
        compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
        compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
        training.assertIsDisplayed()
        assertEquals(before, training.fetchSemanticsNode().boundsInRoot.top, 1f)
        compose.runOnIdle {
            assertNull(shadowOf(compose.activity).nextStartedActivity)
            compose.activity.onBackPressedDispatcher.onBackPressed()
        }
        training.assertDoesNotExist()
        advancedCategory().assertIsDisplayed()
        compose.runOnIdle { assertNull(shadowOf(compose.activity).nextStartedActivity) }
    }

    @Test
    fun trainingHighlightBringsTheOffscreenRowIntoViewInTheOpenCategory() {
        checkTrainingHighlight()
    }

    @Test
    @Config(qualifiers = "w840dp-h600dp")
    fun trainingHighlightBelongsToTheSelectedDetailPaneOnly() {
        checkTrainingHighlight()
    }

    @Test
    fun incomingTrainingLinkDismissesTheFullscreenSearchBeforeHighlighting() {
        val activity = compose.activity
        val previous = SettingsManager.getAppAppearancePreferences(activity).settingsFullscreen
        try {
            compose.runOnIdle { SettingsManager.setSettingsFullscreenEnabled(activity, true) }
            advancedCategory().performScrollTo().performClick()
            compose.onNodeWithContentDescription(activity.getString(R.string.settings_search_hint)).performClick()
            val search = compose.onNode(hasSetTextAction())
            search.performTextInput("nav_mode")
            search.assertIsFocused()
            deliver("advanced.typing_training")
            search.assertDoesNotExist()
            row(R.string.typing_training_title).assertIsDisplayed()
            compose.runOnIdle { assertNull(shadowOf(activity).nextStartedActivity) }
        } finally {
            compose.runOnIdle { SettingsManager.setSettingsFullscreenEnabled(activity, previous) }
        }
    }

    @Test
    @Config(qualifiers = "w840dp-h600dp")
    fun incomingDetailHighlightReleasesListFocusAndPreservesTheQuery() {
        advancedCategory().performScrollTo().performClick()
        val search = compose.onNode(hasSetTextAction())
        search.performClick().performTextInput("nav_mode")
        search.assertIsFocused()
        deliver("advanced.typing_training")
        search.assertTextEquals("nav_mode").assertIsNotFocused()
        row(R.string.typing_training_title).assertIsDisplayed()
        compose.runOnIdle { assertNull(shadowOf(compose.activity).nextStartedActivity) }
    }

    @Test
    fun returningToTheSameQueryRechecksAvailability() {
        val activity = compose.activity
        val previous = SettingsManager.getNavModeEnabled(activity)
        try {
            compose.runOnIdle { SettingsManager.setNavModeEnabled(activity, true) }
            val search = compose.onNode(hasSetTextAction())
            search.performClick().performTextInput("nav_mode")
            val ctrlHold = row(R.string.nav_mode_ctrl_hold_title)
            ctrlHold.performScrollTo().performClick()
            compose.runOnIdle {
                val started = requireNotNull(shadowOf(activity).nextStartedActivity)
                assertEquals(SettingLinkIds.NAV_MODE_CTRL_HOLD, started.data?.let(SettingLinkRegistry::parseSettingLinkUri))
            }
            compose.activityRule.scenario.moveToState(Lifecycle.State.CREATED)
            SettingsManager.setNavModeEnabled(activity, false)
            compose.activityRule.scenario.moveToState(Lifecycle.State.RESUMED)
            search.assertTextEquals("nav_mode").assertIsNotFocused()
            ctrlHold.assertDoesNotExist()
        } finally {
            SettingsManager.setNavModeEnabled(activity, previous)
        }
    }

    @Test
    fun repeatSuggestionsLinkReturnsToActiveProfileAfterManualTabChange() {
        val activity = compose.activity
        val wasSlim = SettingsManager.getSlimModeActive(activity)
        row(R.string.status_bar_buttons_title).performScrollTo().performClick()
        compose.mainClock.autoAdvance = false
        try {
            compose.runOnIdle { SettingsManager.setSlimModeActive(activity, true) }
            val start = compose.mainClock.currentTime
            deliver(SettingLinkIds.AUTO_CORRECTION_SUGGESTIONS)
            compose.mainClock.advanceTimeBy(600L)
            val slim = row(R.string.keyboard_bar_slim_profile)
            val normal = row(R.string.keyboard_bar_normal_profile)
            slim.assertIsSelected()
            normal.performClick()
            compose.mainClock.advanceTimeBy(250L)
            normal.assertIsSelected()
            assertTrue(compose.mainClock.currentTime - start < 1800L)
            deliver(SettingLinkIds.AUTO_CORRECTION_SUGGESTIONS)
            compose.mainClock.advanceTimeBy(500L)
            slim.assertIsSelected()
            row(R.string.keyboard_bar_suggestions).assertIsDisplayed()
        } finally {
            compose.mainClock.autoAdvance = true
            compose.runOnIdle { SettingsManager.setSlimModeActive(activity, wasSlim) }
        }
    }

    @Test
    fun repeatedLinkScrollsAgainWhileTheFirstHighlightIsStillActive() {
        checkRepeatedTrainingLink()
    }

    @Test
    @Config(qualifiers = "w840dp-h600dp")
    fun repeatedLinkScrollsAgainInTheSelectedDetailPane() {
        checkRepeatedTrainingLink()
    }

    private fun checkRepeatedTrainingLink() {
        advancedCategory().performScrollTo().performClick()
        withTrainingScrolledAway {
            deliver("advanced.typing_training")
            compose.mainClock.advanceTimeBy(700L)
            row(R.string.typing_training_title).assertIsDisplayed()
            compose.runOnIdle { assertNull(shadowOf(compose.activity).nextStartedActivity) }
        }
    }

    @Test
    fun reopeningAdvancedAfterBackDoesNotReplayTheTrainingLink() {
        advancedCategory().performScrollTo().performClick()
        checkManualReopen {
            compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        }
    }

    @Test
    @Config(qualifiers = "w840dp-h600dp")
    fun reselectingAdvancedInTwoPanesDoesNotReplayTheTrainingLink() {
        advancedCategory().performScrollTo().performClick()
        val other = compose.onNode(
            hasText(compose.activity.getString(R.string.settings_category_accessibility)) and hasClickAction()
        )
        other.performScrollTo()
        checkManualReopen { other.performClick() }
    }

    private fun checkManualReopen(leave: () -> Unit) {
        withTrainingScrolledAway {
            leave()
            // Finish the crossfade while the original highlight would still be active.
            compose.mainClock.advanceTimeBy(350L)
            row(R.string.typing_training_title).assertDoesNotExist()
        }
        compose.mainClock.advanceTimeBy(2000L)
        advancedCategory().performScrollTo().performClick()
        row(R.string.trackpad_gestures_title).assertIsDisplayed()
        row(R.string.typing_training_title).assertIsNotDisplayed()
        compose.runOnIdle { assertNull(shadowOf(compose.activity).nextStartedActivity) }
    }

    private fun withTrainingScrolledAway(whileHighlighted: () -> Unit) {
        val training = row(R.string.typing_training_title)
        training.assertIsNotDisplayed()
        compose.mainClock.autoAdvance = false
        try {
            val start = compose.mainClock.currentTime
            deliver("advanced.typing_training")
            compose.mainClock.advanceTimeBy(700L)
            training.assertIsDisplayed()

            // Send one scroll action to the detail list while the clock is paused.
            val list = compose.onNode(
                hasScrollAction() and hasAnyDescendant(hasText(compose.activity.getString(R.string.typing_training_title)))
            )
            val offset = list.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange].value()
            list.performSemanticsAction(SemanticsActions.ScrollBy) { scroll -> scroll(0f, -offset) }
            compose.mainClock.advanceTimeBy(500L)
            training.assertIsNotDisplayed()
            assertTrue(compose.mainClock.currentTime - start < 1800L)
            whileHighlighted()
        } finally {
            compose.mainClock.autoAdvance = true
        }
    }

    private fun checkTrainingHighlight() {
        advancedCategory().performScrollTo().performClick()
        val training = row(R.string.typing_training_title)
        training.assertIsNotDisplayed()
        deliver("advanced.typing_training")
        training.assertIsDisplayed()
        compose.runOnIdle { assertNull(shadowOf(compose.activity).nextStartedActivity) }
    }
}
