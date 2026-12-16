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
            repeat(2) {
                val tiles = bar.suggestionTilesView()!!
                for (i in 0 until tiles.childCount) {
                    tiles.getChildAt(i).requestLayout()
                }
                layout(host)
                for (i in 0 until tiles.childCount) {
                    tiles.getChildAt(i).viewTreeObserver.dispatchOnPreDraw()
                }
            }
            val tiles = bar.suggestionTilesView()!!
            if ((0 until tiles.childCount).any { (tiles.getChildAt(it) as? android.widget.TextView)?.layout == null }) {
                for (i in 0 until tiles.childCount) {
                    tiles.getChildAt(i).requestLayout()
                }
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun addWordSlotKeepsSameBaselineAsNormalSuggestionAndAvoidsDrawableChurn() {
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val host = android.widget.FrameLayout(activity)
        val bar = FullSuggestionsBar(activity)
        val frame = bar.ensureView()
        bar.setContentEnabled(suggestions = true, menuButtons = false)
        host.addView(frame, ViewGroup.LayoutParams(600, ViewGroup.LayoutParams.WRAP_CONTENT))
        activity.setContentView(host)

        fun settle() {
            repeat(2) {
                host.forceLayout()
                layout(host)
                val tiles = bar.suggestionTilesView()!!
                for (i in 0 until tiles.childCount) {
                    tiles.getChildAt(i).viewTreeObserver.dispatchOnPreDraw()
                }
            }
        }

        fun updateWithAdd(suggestions: List<String>, addWord: String?) {
            bar.update(suggestions, true, null, null, false, addWord,
                null, null, null, null, null, null)
        }

        // Center slot is "+ Hg", side slots are normal suggestions.
        updateWithAdd(listOf("Hg", "ja", "aus"), addWord = "Hg")
        settle()

        val tiles = bar.suggestionTilesView()!!
        val slots = (0 until 3).map { tiles.getChildAt(it) as android.widget.TextView }
        val addSlot = slots.single { it.text.toString() == "Hg" }
        val normalSlot = slots.first { it !== addSlot }
        val initialAddDrawable = addSlot.compoundDrawables[2]
        assertNotNull("Add-word slot should show '+' drawable", initialAddDrawable)
        assertEquals(normalSlot.paddingTop, addSlot.paddingTop)
        assertEquals(normalSlot.paddingBottom, addSlot.paddingBottom)
        assertEquals(normalSlot.baseline, addSlot.baseline)

        // Updating another slot while "+ Hg" stays must keep the same drawable instance without relayout.
        updateWithAdd(listOf("Hg", "Typ", "aus"), addWord = "Hg")
        assertSame("Add-word drawable must not be cleared and recreated", initialAddDrawable, addSlot.compoundDrawables[2])
        assertFalse("Unchanged add-word slot must not request layout", addSlot.isLayoutRequested)

        // Switching "+ Hg" to a normal suggestion must keep identical vertical padding and baseline.
        updateWithAdd(listOf("Hg", "Typ", "aus"), addWord = null)
        settle()
        assertNull(addSlot.compoundDrawables[2])
        assertEquals(normalSlot.paddingTop, addSlot.paddingTop)
        assertEquals(normalSlot.paddingBottom, addSlot.paddingBottom)
        assertEquals(normalSlot.baseline, addSlot.baseline)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun reusedSingleSlotSwitchesCleanlyBetweenAddOnlyAutoSizeAndSpeechPreview() {
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        val host = android.widget.FrameLayout(activity)
        val bar = FullSuggestionsBar(activity)
        val frame = bar.ensureView()
        bar.setContentEnabled(suggestions = true, menuButtons = false)
        host.addView(frame, ViewGroup.LayoutParams(600, ViewGroup.LayoutParams.WRAP_CONTENT))
        activity.setContentView(host)

        fun settle() {
            repeat(2) {
                host.forceLayout()
                layout(host)
                val tiles = bar.suggestionTilesView()!!
                for (i in 0 until tiles.childCount) {
                    tiles.getChildAt(i).viewTreeObserver.dispatchOnPreDraw()
                }
            }
        }

        // 1. Start in add-only single-slot auto-size mode (empty suggestions + addWordCandidate).
        bar.update(emptyList(), true, null, null, false, "Wort",
            null, null, null, null, null, null)
        settle()
        val tiles = bar.suggestionTilesView()!!
        assertEquals(1, tiles.childCount)
        val slot = tiles.getChildAt(0) as android.widget.TextView
        assertEquals(
            androidx.core.widget.TextViewCompat.AUTO_SIZE_TEXT_TYPE_UNIFORM,
            androidx.core.widget.TextViewCompat.getAutoSizeTextType(slot)
        )

        // 2. Switch the same reused slot to continuous speech preview (fixed text size).
        bar.update(
            listOf("Hallo Welt"), true, null, null, false, null,
            null, null, null, null, null, null,
            displayOnly = true, continuousPreview = true
        )
        settle()
        assertSame("Single slot should be reused across add-only and speech preview", slot, tiles.getChildAt(0))
        val expectedPreviewPx = rocks.pkb.plektra.KeyboardBarTypography.preferredMaxPx(activity, 7, 14).toFloat()
        assertEquals(
            androidx.core.widget.TextViewCompat.AUTO_SIZE_TEXT_TYPE_NONE,
            androidx.core.widget.TextViewCompat.getAutoSizeTextType(slot)
        )
        assertEquals(expectedPreviewPx, slot.textSize, 0.01f)
        slot.viewTreeObserver.dispatchOnPreDraw()
        assertEquals(expectedPreviewPx, slot.textSize, 0.01f)

        // 3. Switch back to normal auto-size suggestions.
        bar.update(listOf("ja", "Hg", "aus"), true, null, null, false, null,
            null, null, null, null, null, null)
        settle()
        assertEquals(3, tiles.childCount)
        val first = tiles.getChildAt(0) as android.widget.TextView
        assertEquals(
            androidx.core.widget.TextViewCompat.AUTO_SIZE_TEXT_TYPE_UNIFORM,
            androidx.core.widget.TextViewCompat.getAutoSizeTextType(first)
        )
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun curvedSpeechPreviewSlotKeepsScaledSizeAndBaselineAcrossRepeatedRenders() {
        val activity = org.robolectric.Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, true)
        try {
            val chrome = rocks.pkb.plektra.inputmethod.ImeChromeLayout(activity).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                bottomCornerRadiiPx = 100 to 100
            }
            val bar = FullSuggestionsBar(activity)
            val frame = bar.ensureView()
            bar.setContentEnabled(suggestions = true, menuButtons = false)
            chrome.addView(frame, ViewGroup.LayoutParams(320, ViewGroup.LayoutParams.WRAP_CONTENT))
            activity.setContentView(chrome)

            fun settle() {
                repeat(2) {
                    val tiles = bar.suggestionTilesView()!!
                    for (i in 0 until tiles.childCount) tiles.getChildAt(i).forceLayout()
                    tiles.forceLayout()
                    frame.forceLayout()
                    chrome.requestLayout()
                    chrome.measure(
                        View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.AT_MOST)
                    )
                    chrome.layout(0, 0, 320, chrome.measuredHeight)
                    rocks.pkb.plektra.inputmethod.statusbar.KeyboardBarRowGeometry.updateRows(chrome)
                    for (i in 0 until tiles.childCount) tiles.getChildAt(i).viewTreeObserver.dispatchOnPreDraw()
                }
                val tiles = bar.suggestionTilesView()!!
                if ((0 until tiles.childCount).any {
                        val tv = tiles.getChildAt(it) as? android.widget.TextView
                        tv == null || tv.isLayoutRequested || tv.layout == null
                    }) {
                    for (i in 0 until tiles.childCount) tiles.getChildAt(i).forceLayout()
                    tiles.forceLayout()
                    frame.forceLayout()
                    chrome.requestLayout()
                    chrome.measure(
                        View.MeasureSpec.makeMeasureSpec(320, View.MeasureSpec.EXACTLY),
                        View.MeasureSpec.makeMeasureSpec(300, View.MeasureSpec.AT_MOST)
                    )
                    chrome.layout(0, 0, 320, chrome.measuredHeight)
                }
            }

            val basePreviewPx = rocks.pkb.plektra.KeyboardBarTypography.preferredMaxPx(activity, 7, 14).toFloat()
            val longSpeech = "Das ist ein sehr langer diktierter Satz für die Sprachvorschau am abgerundeten Rand"
            bar.update(
                listOf(longSpeech), true, null, null, false, null,
                null, null, null, null, null, null,
                displayOnly = true, continuousPreview = true
            )
            settle()

            val tiles = bar.suggestionTilesView()!!
            val slot = tiles.getChildAt(0) as android.widget.TextView
            assertTrue("Expected curved contour on full-width speech preview slot",
                slot.background is rocks.pkb.plektra.inputmethod.statusbar.CurvedCornerButtonDrawable)
            assertTrue("Expected contour scaling below $basePreviewPx, got ${slot.textSize}",
                slot.textSize < basePreviewPx)

            val scaledSize = slot.textSize
            val scaledPadding = listOf(slot.paddingLeft, slot.paddingTop, slot.paddingRight, slot.paddingBottom)
            val scaledBaseline = slot.baseline
            assertFalse("Slot must be settled before identical re-render", slot.isLayoutRequested)

            // Force a re-render with identical text (simulating theme/lastSlots invalidation):
            // setBaseTextSize must NOT reset the contour-scaled textSize back to basePreviewPx.
            bar.resetActionMode()
            bar.update(
                listOf(longSpeech), true, null, null, false, null,
                null, null, null, null, null, null,
                displayOnly = true, continuousPreview = true
            )
            assertEquals("Identical re-render must keep contour-scaled textSize", scaledSize, slot.textSize, 0.01f)
            assertEquals("Identical re-render must keep padding", scaledPadding,
                listOf(slot.paddingLeft, slot.paddingTop, slot.paddingRight, slot.paddingBottom))
            assertFalse("Identical re-render must not request layout", slot.isLayoutRequested)
            slot.viewTreeObserver.dispatchOnPreDraw()
            assertEquals(scaledSize, slot.textSize, 0.01f)
            assertEquals(scaledBaseline, slot.baseline)

            // Updating to another long partial speech result must also avoid bouncing back to basePreviewPx.
            val longerSpeech = "$longSpeech mit noch mehr Text"
            bar.update(
                listOf(longerSpeech), true, null, null, false, null,
                null, null, null, null, null, null,
                displayOnly = true, continuousPreview = true
            )
            assertTrue("Changed long text must not bounce back to unscaled basePreviewPx ($basePreviewPx), got ${slot.textSize}",
                slot.textSize < basePreviewPx)
            settle()
            assertEquals("Baseline must stay anchored across speech updates", scaledBaseline, slot.baseline)
        } finally {
            SettingsManager.getPreferences(activity).edit().clear().commit()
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
