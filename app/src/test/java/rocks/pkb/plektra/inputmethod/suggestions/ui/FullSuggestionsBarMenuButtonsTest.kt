package rocks.pkb.plektra.inputmethod.suggestions.ui

import android.view.View
import android.view.ViewGroup
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import rocks.pkb.plektra.R
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarButtonRegistry
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarCallbacks

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FullSuggestionsBarMenuButtonsTest {
    private val context get() = RuntimeEnvironment.getApplication()

    @Before fun configureDistinctSlots() {
        SettingsManager.getPreferences(context).edit().clear().commit()
        SettingsManager.setStatusBarSlotsLeft(context, listOf("emoji"))
        SettingsManager.setStatusBarSlotsRight(context, listOf("none"))
        SettingsManager.setSlimStatusBarSlotsLeft(context, listOf("settings"))
        SettingsManager.setSlimStatusBarSlotsRight(context, listOf("none"))
    }

    @Test fun slimButtonsRemainVisibleAndClickableWithoutSuggestions() {
        var clicks = 0
        val bar = FullSuggestionsBar(context, StatusBarButtonRegistry()) {
            StatusBarCallbacks(onOpenSettings = { clicks++ })
        }
        val frame = bar.ensureView()
        bar.setMinimalUiActive(true)
        bar.setContentEnabled(suggestions = false, menuButtons = true)
        update(bar, emptyList())
        assertEquals(View.VISIBLE, frame.visibility)
        val settings = visibleViews(frame).single {
            it.contentDescription == context.getString(R.string.status_bar_button_settings_description)
        }
        assertTrue(settings.performClick())
        assertEquals(1, clicks)
        assertFalse("Disabled suggestions must not render empty key surfaces",
            visibleViews(frame).any { it is android.widget.TextView && it.background != null && it.text.isEmpty() })
        assertFalse(visibleViews(frame).any {
            it.contentDescription == context.getString(R.string.status_bar_button_emoji_description)
        })
    }

    @Test fun suggestionsKeepSlimButtonsWhenContentIsEnabled() {
        val bar = FullSuggestionsBar(context)
        val frame = bar.ensureView()
        bar.setMinimalUiActive(true)
        bar.setContentEnabled(suggestions = true, menuButtons = true)
        update(bar, listOf("Alpha", "Beta", "Gamma"))
        assertEquals(View.VISIBLE, frame.visibility)
        assertTrue(visibleViews(frame).any {
            it.contentDescription == context.getString(R.string.status_bar_button_settings_description)
        })
        assertTrue(visibleViews(frame).any { it is android.widget.TextView && it.text == "Alpha" })
    }

    @Test fun menuButtonsInTheRowNarrowTheSuggestionPadding() {
        fun padding(menuButtons: Boolean): Int {
            val bar = FullSuggestionsBar(context)
            val frame = bar.ensureView()
            bar.setContentEnabled(suggestions = true, menuButtons = menuButtons)
            update(bar, listOf("Alpha", "Beta", "Gamma"))
            val slot = visibleViews(frame).filterIsInstance<android.widget.TextView>().single { it.text == "Alpha" }
            assertEquals(slot.paddingLeft, slot.paddingRight)
            return slot.paddingLeft
        }
        fun px(dp: Float) = android.util.TypedValue.applyDimension(
            android.util.TypedValue.COMPLEX_UNIT_DIP, dp, context.resources.displayMetrics).toInt()
        assertEquals(px(FullSuggestionsBar.SUGGESTION_PADDING_DP), padding(menuButtons = false))
        assertEquals(px(FullSuggestionsBar.SHARED_ROW_SUGGESTION_PADDING_DP), padding(menuButtons = true))
    }

    @Test fun emptySlimSlotsDoNotLeaveAnEmptyRow() {
        SettingsManager.setSlimStatusBarSlotsLeft(context, listOf("none"))
        val bar = FullSuggestionsBar(context)
        val frame = bar.ensureView()
        bar.setMinimalUiActive(true)
        bar.setContentEnabled(suggestions = false, menuButtons = true)
        update(bar, emptyList())
        assertFalse(bar.hasMenuButtons)
        assertEquals(View.GONE, frame.visibility)
    }

    @Test fun clearingSuggestionsRebindsGeometryForTheRemainingButtons() {
        val bar = FullSuggestionsBar(context)
        val frame = bar.ensureView()
        val chrome = rocks.pkb.plektra.inputmethod.ImeChromeLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(frame)
        }
        bar.setMinimalUiActive(true)
        bar.setContentEnabled(suggestions = true, menuButtons = true)
        update(bar, listOf("Alpha", "Beta", "Gamma"))
        layout(chrome)
        bar.setContentEnabled(suggestions = false, menuButtons = true)
        update(bar, emptyList())
        layout(chrome)
        assertEquals(View.VISIBLE, frame.visibility)
        assertNotNull(rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.bottomRow(chrome))
    }

    @Test fun repeatedUpdatesReuseSideMenuButtonViewsAndRebuildOnModifierOrSlotChange() {
        SettingsManager.setSlimStatusBarSlotsLeft(context, listOf("settings"))
        SettingsManager.setSlimStatusBarSlotsRight(context, listOf("emoji"))
        val bar = FullSuggestionsBar(context, StatusBarButtonRegistry()) { StatusBarCallbacks() }
        val frame = bar.ensureView()
        bar.setMinimalUiActive(true)
        bar.setContentEnabled(suggestions = true, menuButtons = true)
        bar.setModifierMenuIndicatorsEnabled(true)
        update(bar, listOf("Alpha", "Beta", "Gamma"))

        val settingsDesc = context.getString(R.string.status_bar_button_settings_description)
        val emojiDesc = context.getString(R.string.status_bar_button_emoji_description)
        val clipboardDesc = context.getString(R.string.status_bar_button_clipboard_description)
        val settingsViewInitial = visibleViews(frame).single { it.contentDescription == settingsDesc }
        val emojiViewInitial = visibleViews(frame).single { it.contentDescription == emojiDesc }
        val leftContainer = settingsViewInitial.parent as ViewGroup
        var removals = 0
        var additions = 0
        leftContainer.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View?, child: View?) { additions++ }
            override fun onChildViewRemoved(parent: View?, child: View?) { removals++ }
        })

        // Repeated updates with unchanged menu config must reuse side button views without re-adding
        bar.setMinimalUiActive(true)
        bar.setContentEnabled(suggestions = true, menuButtons = true)
        update(bar, listOf("Delta", "Epsilon", "Zeta"))
        update(bar, listOf("One", "Two"))
        assertSame(settingsViewInitial, visibleViews(frame).single { it.contentDescription == settingsDesc })
        assertSame(emojiViewInitial, visibleViews(frame).single { it.contentDescription == emojiDesc })
        assertEquals(0, removals)
        assertEquals(0, additions)

        // Modifier change must immediately rebuild left side buttons to include modifier indicator
        val shiftLockedSnapshot = rocks.pkb.plektra.inputmethod.StatusBarController.StatusSnapshot(
            capsLockEnabled = true,
            shiftPhysicallyPressed = false,
            shiftOneShot = false,
            ctrlLatchActive = false,
            ctrlPhysicallyPressed = false,
            ctrlOneShot = false,
            ctrlLatchFromNavMode = false,
            altLatchActive = false,
            altPhysicallyPressed = false,
            altOneShot = false,
            symPage = 0
        )
        bar.updateModifierIndicators(shiftLockedSnapshot)
        assertEquals(2, leftContainer.childCount)
        assertTrue(additions > 0)

        // Slot preference change must immediately rebuild side buttons
        val additionsBeforeSlotChange = additions
        SettingsManager.setSlimStatusBarSlotsLeft(context, listOf("clipboard"))
        update(bar, listOf("One", "Two"))
        assertTrue(additions > additionsBeforeSlotChange)
        assertFalse(visibleViews(frame).any { it.contentDescription == settingsDesc })
        assertTrue(visibleViews(frame).any { it.contentDescription == clipboardDesc })
    }

    @Test fun renderSlotsReusesSlotBackgroundAndLayoutParamsAcrossTextUpdatesAndUpdatesOnThemeChange() {
        val bar = FullSuggestionsBar(context)
        val frame = bar.ensureView()
        bar.setContentEnabled(suggestions = true, menuButtons = false)
        update(bar, listOf("Alpha", "Beta", "Gamma"))

        val tiles = bar.suggestionTilesView()!!
        assertEquals(3, tiles.childCount)
        val initialButtons = (0 until tiles.childCount).map { tiles.getChildAt(it) as android.widget.TextView }
        val initialBackgrounds = initialButtons.map { it.background }
        val initialLayoutParams = initialButtons.map { it.layoutParams }
        initialBackgrounds.forEach { assertNotNull(it) }

        // Updating suggestion texts must reuse TextViews, their backgrounds, and their LayoutParams.
        update(bar, listOf("Delta", "Epsilon", "Zeta"))
        assertEquals(3, tiles.childCount)
        for (index in 0 until 3) {
            val reused = tiles.getChildAt(index) as android.widget.TextView
            assertSame(initialButtons[index], reused)
            assertSame(initialBackgrounds[index], reused.background)
            assertSame(initialLayoutParams[index], reused.layoutParams)
        }
        assertEquals(listOf("Zeta", "Delta", "Epsilon"), initialButtons.map { it.text.toString() })

        // Theme override change must immediately replace the cached surface background.
        bar.themeOverride = rocks.pkb.plektra.inputmethod.ui.KeyboardThemeColors(
            background = android.graphics.Color.BLACK,
            divider = android.graphics.Color.GRAY,
            normalKey = android.graphics.Color.DKGRAY,
            specialKey = android.graphics.Color.DKGRAY,
            textAndIcons = android.graphics.Color.WHITE,
            ledInactive = android.graphics.Color.GRAY,
            ledActive = android.graphics.Color.GREEN,
            ledLocked = android.graphics.Color.YELLOW,
            accent = android.graphics.Color.CYAN,
            cursorSwipe = android.graphics.Color.MAGENTA,
            suggestion = android.graphics.Color.BLUE,
            statusBarButton = android.graphics.Color.DKGRAY
        )
        update(bar, listOf("Delta", "Epsilon", "Zeta"))
        for (index in 0 until 3) {
            val themed = tiles.getChildAt(index) as android.widget.TextView
            assertSame(initialButtons[index], themed)
            assertNotSame(initialBackgrounds[index], themed.background)
        }
    }

    @Test fun multiWordSlot2PhraseRendersInThirdSlotAndReusesViewsWithoutChurn() {
        val bar = FullSuggestionsBar(context)
        bar.ensureView()
        bar.setContentEnabled(suggestions = true, menuButtons = false)
        update(bar, listOf("morgen", "heute", "morgen früh"))

        val tiles = bar.suggestionTilesView()!!
        assertEquals(3, tiles.childCount)
        val initialButtons = (0 until 3).map { tiles.getChildAt(it) as android.widget.TextView }
        // Center = rank 0 ("morgen"), right = rank 1 ("heute"), left = rank 2 ("morgen früh")
        assertEquals(listOf("morgen früh", "morgen", "heute"), initialButtons.map { it.text.toString() })
        assertTrue(initialButtons[0].maxLines == 1)

        // Subsequent epoch commit with updated phrase reuses all 3 TextViews in place (0% view churn)
        update(bar, listOf("gerne", "bitte", "gerne morgen früh"))
        for (index in 0 until 3) {
            assertSame(initialButtons[index], tiles.getChildAt(index))
        }
        assertEquals(listOf("gerne morgen früh", "gerne", "bitte"), initialButtons.map { it.text.toString() })
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun suggestionWordsWithDifferentAscendersAndDescendersKeepSameBaselineAndPadding() {
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val host = android.widget.FrameLayout(activity)
        val bar = FullSuggestionsBar(activity)
        val frame = bar.ensureView()
        bar.setContentEnabled(suggestions = true, menuButtons = false)
        host.addView(frame, ViewGroup.LayoutParams(600, ViewGroup.LayoutParams.WRAP_CONTENT))
        activity.setContentView(host)

        fun settle() {
            layout(host)
            val tiles = bar.suggestionTilesView()!!
            for (i in 0 until tiles.childCount) {
                tiles.getChildAt(i).viewTreeObserver.dispatchOnPreDraw()
            }
            if (host.isLayoutRequested) {
                layout(host)
            }
        }

        update(bar, listOf("Hg", "ja", "aus"))
        settle()

        val tiles = bar.suggestionTilesView()!!
        val slots = (0 until 3).map { tiles.getChildAt(it) as android.widget.TextView }
        val expectedPadding = listOf(slots[0].paddingLeft, slots[0].paddingTop, slots[0].paddingRight, slots[0].paddingBottom)
        val expectedBaseline = slots[0].baseline
        assertEquals(slots[0].paddingLeft, slots[0].paddingRight)
        assertTrue(expectedBaseline > 0)
        for (slot in slots) {
            assertEquals("All slots must share padding", expectedPadding,
                listOf(slot.paddingLeft, slot.paddingTop, slot.paddingRight, slot.paddingBottom))
            assertEquals("All slots must share baseline", expectedBaseline, slot.baseline)
        }

        // Changing words across ascenders/descenders must keep identical padding and baseline.
        update(bar, listOf("Typ", "ja", "Hg"))
        settle()
        for (slot in slots) {
            assertEquals(expectedPadding,
                listOf(slot.paddingLeft, slot.paddingTop, slot.paddingRight, slot.paddingBottom))
            assertEquals(expectedBaseline, slot.baseline)
        }

        // Re-rendering identical preview slots must not mutate padding or trigger relayout.
        bar.showPreview(listOf("Typ", "ja", "Hg"))
        settle()
        val settledPaddings = slots.map { listOf(it.paddingLeft, it.paddingTop, it.paddingRight, it.paddingBottom) }
        bar.showPreview(listOf("Typ", "ja", "Hg"))
        for ((index, slot) in slots.withIndex()) {
            assertEquals(settledPaddings[index],
                listOf(slot.paddingLeft, slot.paddingTop, slot.paddingRight, slot.paddingBottom))
            assertFalse("Unchanged re-render must not request layout on slot $index", slot.isLayoutRequested)
        }
    }

    private fun layout(view: View) {
        view.measure(View.MeasureSpec.makeMeasureSpec(600, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.AT_MOST))
        view.layout(0, 0, 600, view.measuredHeight)
    }

    private fun update(bar: FullSuggestionsBar, suggestions: List<String>) {
        bar.update(suggestions, true, null, null, false, null,
            null, null, null, null, null, null)
    }

    private fun visibleViews(view: View): List<View> {
        if (view.visibility != View.VISIBLE) return emptyList()
        return listOf(view) + if (view is ViewGroup) {
            (0 until view.childCount).flatMap { visibleViews(view.getChildAt(it)) }
        } else emptyList()
    }
}
