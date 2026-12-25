package rocks.pkb.plektra.inputmethod.ui

import android.os.Bundle
import android.view.KeyEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.CompletionInfo
import android.view.inputmethod.CorrectionInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputContentInfo
import android.view.inputmethod.InputConnection
import android.widget.EditText
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.data.emoji.EmojiRepository
import rocks.pkb.plektra.data.emoji.EmojiSearchRepository
import rocks.pkb.plektra.data.emoji.RecentEmojiManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EmojiPickerOnScreenSearchTest {

    @Test
    fun edgeControlsUseTheSharedRowHeightAndKeepTheirOwnCloseAction() {
        var closed = false
        val view = EmojiPickerView(RuntimeEnvironment.getApplication()) { closed = true }
        val (left, right) = view.edgeControls
        val originalHeight = right.layoutParams.height
        val tabs = view.privateField("tabRow").get(view) as android.widget.LinearLayout
        val category = android.widget.ImageView(view.context).apply {
            layoutParams = android.widget.LinearLayout.LayoutParams(0, originalHeight, 1f)
        }
        tabs.addView(category)
        view.configureControls(110)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, category.layoutParams.height)
        assertEquals(android.widget.ImageView.ScaleType.CENTER_INSIDE, category.scaleType)
        tabs.measure(
            View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(110, View.MeasureSpec.EXACTLY)
        )
        assertEquals(110, category.measuredHeight)
        assertEquals(110, left.layoutParams.height)
        assertEquals(110, right.layoutParams.height)
        assertEquals(110, (right.parent as View).layoutParams.height)
        val width = view.resources.displayMetrics.widthPixels
        assertEquals(width / 10, right.layoutParams.width)
        assertEquals(View.VISIBLE, right.visibility)
        right.performClick()
        assertTrue(closed)
        view.configureControls(originalHeight)
        assertEquals(ViewGroup.LayoutParams.MATCH_PARENT, category.layoutParams.height)
        assertEquals(View.VISIBLE, right.visibility)
        assertEquals(originalHeight, right.layoutParams.height)
    }

    @Test
    fun emojiCommitRunsSynchronouslyBeforeAutoClose() {
        // The picker stays open by default; this covers the closing path.
        SettingsManager.setEmojiPickerStaysOpen(RuntimeEnvironment.getApplication(), false)
        val events = mutableListOf<String>()
        var viewRef: EmojiPickerView? = null
        val view = EmojiPickerView(RuntimeEnvironment.getApplication()) {
            events.add("close")
            // Mimics the real SYM auto-close in software keyboard mode, which evicts the
            // picker from its container and cancels the view's coroutine scope.
            (viewRef?.privateField("coroutineScope")?.get(viewRef) as? CoroutineScope)?.cancel()
        }
        viewRef = view
        val ic = RecordingInputConnection { events.add("commit") }
        view.setInputConnection(ic)

        invokeOnEmojiSelected(view, "\uD83D\uDE00", "smileys")

        assertEquals(listOf("commit", "close"), events)
        assertEquals(listOf("\uD83D\uDE00"), ic.committedTexts)
    }

    @Test
    fun recentsPersistEvenWhenScopeIsCancelledAtTapTime() {
        val context = RuntimeEnvironment.getApplication()
        val view = EmojiPickerView(context, onCloseRequested = null)
        val cancelledScope = CoroutineScope(SupervisorJob() + Dispatchers.Main).also { it.cancel() }
        view.setPrivateField("coroutineScope", cancelledScope)
        view.setInputConnection(RecordingInputConnection())

        invokeOnEmojiSelected(view, "\uD83D\uDE80", "smileys")

        awaitUntil { RecentEmojiManager.getRecentEmojis(context).contains("\uD83D\uDE80") }
    }

    @Test
    fun pickerDoesNotRecordRecentsWhenPersonalizationDisabledOrFieldForbidsLearning() {
        val context = RuntimeEnvironment.getApplication()
        RecentEmojiManager.clearRecentEmojis(context)
        SettingsManager.setSuggestionsPersonalizationEnabled(context, true)
        try {
            val view = EmojiPickerView(context, onCloseRequested = null)
            val ic = RecordingInputConnection()
            view.setInputConnection(ic)

            var allowRecents = false
            view.shouldRecordRecents = { allowRecents }

            invokeOnEmojiSelected(view, "\uD83D\uDE3A", "smileys")
            // Flip immediately after selection: synchronous main-thread capture must still prevent recording.
            allowRecents = true
            Thread.sleep(300)
            assertEquals(listOf("\uD83D\uDE3A"), ic.committedTexts)
            assertTrue(RecentEmojiManager.getRecentEmojis(context).isEmpty())

            // Default predicate respects #217 personalization OFF.
            val defaultView = EmojiPickerView(context, onCloseRequested = null)
            defaultView.setInputConnection(ic)
            SettingsManager.setSuggestionsPersonalizationEnabled(context, false)
            invokeOnEmojiSelected(defaultView, "\uD83D\uDE38", "smileys")
            Thread.sleep(300)
            assertEquals(listOf("\uD83D\uDE3A", "\uD83D\uDE38"), ic.committedTexts)
            assertTrue(RecentEmojiManager.getRecentEmojis(context).isEmpty())
        } finally {
            SettingsManager.setSuggestionsPersonalizationEnabled(context, true)
            RecentEmojiManager.clearRecentEmojis(context)
        }
    }

    @Test
    fun onScreenTextInputRoutesIntoSearchFieldWhileCaptureActive() {
        val view = EmojiPickerView(RuntimeEnvironment.getApplication())
        view.setPrivateField("isSearchPanelVisible", true)
        view.setPrivateField("searchInputCaptureEnabled", true)

        val handled = view.handleSearchTextInput("ha")

        assertTrue(handled)
        assertEquals("ha", view.searchText())
    }

    @Test
    fun onScreenTextInputFallsThroughWhenCaptureInactive() {
        val view = EmojiPickerView(RuntimeEnvironment.getApplication())
        view.setPrivateField("isSearchPanelVisible", true)
        view.setPrivateField("searchInputCaptureEnabled", false)

        val handled = view.handleSearchTextInput("ha")

        assertFalse(handled)
        assertEquals("", view.searchText())
    }

    @Test
    fun onScreenBackspaceDeletesLastSearchCharacter() {
        val view = EmojiPickerView(RuntimeEnvironment.getApplication())
        view.setPrivateField("isSearchPanelVisible", true)
        view.setPrivateField("searchInputCaptureEnabled", true)
        view.searchField().setText("ha")
        view.searchField().setSelection(2)

        val handled = view.handleSearchBackspace()

        assertTrue(handled)
        assertEquals("h", view.searchText())
    }

    @Test
    fun onScreenTextInputInsertsAtSearchCursor() {
        val view = EmojiPickerView(RuntimeEnvironment.getApplication())
        view.setPrivateField("isSearchPanelVisible", true)
        view.setPrivateField("searchInputCaptureEnabled", true)
        view.searchField().setText("hat")
        view.searchField().setSelection(2)

        val handled = view.handleSearchTextInput("u")

        assertTrue(handled)
        assertEquals("haut", view.searchText())
        assertEquals(3, view.searchField().selectionStart)
    }

    @Test
    fun onScreenBackspaceDeletesBeforeSearchCursor() {
        val view = EmojiPickerView(RuntimeEnvironment.getApplication())
        view.setPrivateField("isSearchPanelVisible", true)
        view.setPrivateField("searchInputCaptureEnabled", true)
        view.searchField().setText("haut")
        view.searchField().setSelection(3)

        val handled = view.handleSearchBackspace()

        assertTrue(handled)
        assertEquals("hat", view.searchText())
        assertEquals(2, view.searchField().selectionStart)
    }

    @Test
    fun enterKeyCommitsTopSearchResultAndClosesPicker() {
        val events = mutableListOf<String>()
        val view = EmojiPickerView(RuntimeEnvironment.getApplication()) { events.add("close") }
        view.setPrivateField("isSearchPanelVisible", true)
        view.setPrivateField("searchInputCaptureEnabled", true)
        view.setPrivateField(
            "lastSearchResults",
            listOf(
                EmojiSearchRepository.EmojiSearchResult(
                    EmojiRepository.EmojiEntry("\uD83D\uDE80", emptyList()),
                    "travel",
                    1
                )
            )
        )
        val ic = RecordingInputConnection()
        view.setInputConnection(ic)

        val handled = view.handleSearchKeyDown(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))

        assertTrue(handled)
        assertEquals(listOf("\uD83D\uDE80"), ic.committedTexts)
        assertEquals(listOf("close"), events)
    }

    @Test
    fun enterKeyStaysNeutralWithoutSearchResults() {
        val events = mutableListOf<String>()
        val view = EmojiPickerView(RuntimeEnvironment.getApplication()) { events.add("close") }
        view.setPrivateField("isSearchPanelVisible", true)
        view.setPrivateField("searchInputCaptureEnabled", true)
        view.setPrivateField(
            "lastSearchResults",
            emptyList<EmojiSearchRepository.EmojiSearchResult>()
        )
        val ic = RecordingInputConnection()
        view.setInputConnection(ic)

        val handled = view.handleSearchKeyDown(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER))

        assertTrue(handled)
        assertTrue(ic.committedTexts.isEmpty())
        assertTrue(events.isEmpty())
    }

    @Test
    fun emptySearchResultsKeepSearchAndBottomControlsVisible() {
        val view = EmojiPickerView(RuntimeEnvironment.getApplication())
        view.setPrivateField("searchQuery", "definitely-not-an-emoji")
        view.setPrivateField(
            "searchIndex",
            EmojiSearchRepository.EmojiSearchIndex(emptyList())
        )
        invokeSetSearchPanelVisible(view, true)

        invokeApplySearchNow(view)

        val emptyView = view.privateField("emptyView").get(view) as View
        val searchPanel = view.privateField("searchPanel").get(view) as View
        val searchToggleButton = view.privateField("searchToggleButton").get(view) as View
        val closeButton = view.privateField("closeButton").get(view) as View
        val resultArea = emptyView.parent as ViewGroup

        assertEquals(View.VISIBLE, emptyView.visibility)
        assertEquals(View.VISIBLE, searchPanel.visibility)
        assertEquals(View.VISIBLE, searchToggleButton.visibility)
        assertEquals(View.VISIBLE, closeButton.visibility)
        assertEquals(resultArea, searchPanel.parent)
        assertTrue(resultArea.indexOfChild(emptyView) < resultArea.indexOfChild(searchPanel))
        assertTrue(searchToggleButton.parent !== resultArea)
        assertTrue(closeButton.parent !== resultArea)
    }

    @Test
    fun searchPanelToggleNotifiesHost() {
        val toggles = mutableListOf<Boolean>()
        val view = EmojiPickerView(RuntimeEnvironment.getApplication())
        view.onSearchPanelVisibilityChanged = { toggles.add(it) }

        invokeSetSearchPanelVisible(view, true)
        invokeSetSearchPanelVisible(view, false)

        assertEquals(listOf(true, false), toggles)
    }

    @Test
    fun detachResetsSearchStateQuietly() {
        val toggles = mutableListOf<Boolean>()
        val view = EmojiPickerView(RuntimeEnvironment.getApplication())
        view.onSearchPanelVisibilityChanged = { toggles.add(it) }
        view.setPrivateField("isSearchPanelVisible", true)
        view.setPrivateField("searchInputCaptureEnabled", true)
        view.searchField().setText("rocket")

        invokeOnDetachedFromWindow(view)

        assertEquals(false, view.privateField("isSearchPanelVisible").get(view))
        assertEquals(false, view.isSearchInputActive())
        assertEquals("", view.searchText())
        assertTrue(toggles.isEmpty())
    }

    @Test
    fun emojiCommitClearsSearchAndReturnsToBrowseGrid() {
        var closed = false
        val view = EmojiPickerView(RuntimeEnvironment.getApplication()) { closed = true }
        view.setPrivateField("isSearchPanelVisible", true)
        view.setPrivateField("searchInputCaptureEnabled", true)
        view.setPrivateField("isSearchMode", true)
        view.searchField().setText("rocket")
        view.setPrivateField("searchQuery", "rocket")
        view.setPrivateField(
            "lastSearchResults",
            listOf(
                EmojiSearchRepository.EmojiSearchResult(
                    EmojiRepository.EmojiEntry("\uD83D\uDE80", emptyList()),
                    "smileys",
                    1,
                    matched = "\uD83D\uDE80"
                )
            )
        )
        view.setInputConnection(RecordingInputConnection())

        // Closing commits (Enter / auto-close) reset search; in-place picks keep it.
        invokeOnEmojiSelected(view, "\uD83D\uDE80", "smileys", closeAfterCommit = true)

        assertTrue(closed)
        assertEquals("", view.searchText())
        assertEquals(false, view.privateField("isSearchPanelVisible").get(view))
        assertEquals(false, view.privateField("isSearchMode").get(view) as Boolean)
        assertEquals(false, view.isSearchInputActive())
    }

    @Test
    fun unspecifiedMeasureKeepsConfiguredPickerHeightWithEmptySearch() {
        val view = EmojiPickerView(RuntimeEnvironment.getApplication())
        val expected = EmojiPickerView.configuredHeightPx(view.context)
        view.layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, expected)
        view.setPrivateField("searchQuery", "definitely-not-an-emoji")
        view.setPrivateField(
            "searchIndex",
            EmojiSearchRepository.EmojiSearchIndex(emptyList())
        )
        invokeSetSearchPanelVisible(view, true)
        invokeApplySearchNow(view)

        val width = View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY)
        val height = View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
        view.measure(width, height)

        assertEquals(expected, view.measuredHeight)
        assertEquals(View.VISIBLE, (view.privateField("emptyView").get(view) as View).visibility)
        assertEquals(View.VISIBLE, (view.privateField("searchPanel").get(view) as View).visibility)
    }

    @Test
    fun keyboardContainerKeepsConfiguredPickerHeightWithSparseSearch() {
        // On the Titan 2 Elite the hardware SYM page hosts the picker in an ImeContentLayout,
        // which measures it AT_MOST: a single result row must not shrink it.
        val context = RuntimeEnvironment.getApplication()
        val expected = EmojiPickerView.configuredHeightPx(context)
        val view = EmojiPickerView(context)
        view.setPrivateField("searchQuery", "definitely-not-an-emoji")
        view.setPrivateField("searchIndex", EmojiSearchRepository.EmojiSearchIndex(emptyList()))
        invokeSetSearchPanelVisible(view, true)
        invokeApplySearchNow(view)
        val host = rocks.pkb.plektra.inputmethod.ImeContentLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            addView(view, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, expected))
        }
        val width = View.MeasureSpec.makeMeasureSpec(800, View.MeasureSpec.EXACTLY)

        host.measure(width, View.MeasureSpec.makeMeasureSpec(expected + 200, View.MeasureSpec.EXACTLY))
        assertEquals(expected, view.measuredHeight)

        // A shorter host (landscape, outer display) still bounds it.
        host.measure(width, View.MeasureSpec.makeMeasureSpec(expected / 2, View.MeasureSpec.EXACTLY))
        assertEquals(expected / 2, view.measuredHeight)
    }

    @Test
    fun pickWhileThePickerStaysOpenKeepsTheSearch() {
        SettingsManager.setEmojiPickerStaysOpen(RuntimeEnvironment.getApplication(), true)
        var closed = false
        val view = EmojiPickerView(RuntimeEnvironment.getApplication()) { closed = true }
        view.setPrivateField("isSearchPanelVisible", true)
        view.setPrivateField("searchInputCaptureEnabled", true)
        view.setPrivateField("isSearchMode", true)
        view.searchField().setText("rocket")
        view.setPrivateField("searchQuery", "rocket")
        view.setInputConnection(RecordingInputConnection())

        invokeOnEmojiSelected(view, "\uD83D\uDE80", "travel")

        assertFalse(closed)
        assertEquals("rocket", view.searchText())
        assertTrue(view.isSearchInputActive())
    }

    @Test
    fun detachDuringContainerReorderKeepsSearchState() {
        val view = EmojiPickerView(RuntimeEnvironment.getApplication())
        view.setPrivateField("isSearchPanelVisible", true)
        view.setPrivateField("searchInputCaptureEnabled", true)
        view.searchField().setText("rocket")

        view.reorderingWithinContainer {
            invokeOnDetachedFromWindow(view)
        }

        assertEquals(true, view.privateField("isSearchPanelVisible").get(view))
        assertEquals("rocket", view.searchText())
        assertTrue((view.privateField("coroutineScope").get(view) as CoroutineScope).isActive)
    }

    @Test
    fun recyclerViewHasNoItemAnimator() {
        val view = EmojiPickerView(RuntimeEnvironment.getApplication())

        val recyclerView = view.privateField("recyclerView").get(view) as androidx.recyclerview.widget.RecyclerView

        assertNull(recyclerView.itemAnimator)
    }

    private fun invokeOnDetachedFromWindow(view: EmojiPickerView) {
        val method = EmojiPickerView::class.java.getDeclaredMethod("onDetachedFromWindow")
        method.isAccessible = true
        method.invoke(view)
    }

    private fun invokeOnEmojiSelected(
        view: EmojiPickerView,
        emoji: String,
        categoryId: String,
        closeAfterCommit: Boolean? = null
    ) {
        val method = EmojiPickerView::class.java.getDeclaredMethod(
            "onEmojiSelected",
            String::class.java,
            String::class.java,
            Boolean::class.javaObjectType
        )
        method.isAccessible = true
        method.invoke(view, emoji, categoryId, closeAfterCommit)
    }

    private fun invokeSetSearchPanelVisible(view: EmojiPickerView, visible: Boolean) {
        val method = EmojiPickerView::class.java.getDeclaredMethod(
            "setSearchPanelVisible",
            Boolean::class.javaPrimitiveType
        )
        method.isAccessible = true
        method.invoke(view, visible)
    }

    private fun invokeApplySearchNow(view: EmojiPickerView) {
        val method = EmojiPickerView::class.java.getDeclaredMethod("applySearchNow")
        method.isAccessible = true
        method.invoke(view)
    }

    private fun awaitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        throw AssertionError("Condition not met within ${timeoutMs}ms")
    }

    private fun EmojiPickerView.searchText(): String {
        return searchField().text?.toString().orEmpty()
    }

    private fun EmojiPickerView.searchField(): EditText {
        return privateField("searchField").get(this) as EditText
    }

    private fun Any.setPrivateField(name: String, value: Any?) {
        privateField(name).set(this, value)
    }

    private fun Any.privateField(name: String) =
        javaClass.getDeclaredField(name).apply { isAccessible = true }

    private class RecordingInputConnection(
        private val onCommit: () -> Unit = {}
    ) : InputConnection {
        val committedTexts = mutableListOf<String>()

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            committedTexts.add(text?.toString().orEmpty())
            onCommit()
            return true
        }

        override fun getTextBeforeCursor(len: Int, flags: Int): CharSequence? = null
        override fun getTextAfterCursor(len: Int, flags: Int): CharSequence? = null
        override fun getSelectedText(flags: Int): CharSequence? = null
        override fun getCursorCapsMode(reqModes: Int): Int = 0
        override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? = null
        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean = false
        override fun deleteSurroundingTextInCodePoints(beforeLength: Int, afterLength: Int): Boolean = false
        override fun setComposingText(text: CharSequence?, newCursorPosition: Int): Boolean = false
        override fun setComposingRegion(start: Int, end: Int): Boolean = false
        override fun finishComposingText(): Boolean = false
        override fun commitCompletion(text: CompletionInfo?): Boolean = false
        override fun commitCorrection(correctionInfo: CorrectionInfo?): Boolean = false
        override fun setSelection(start: Int, end: Int): Boolean = false
        override fun performEditorAction(actionCode: Int): Boolean = false
        override fun performContextMenuAction(id: Int): Boolean = false
        override fun beginBatchEdit(): Boolean = false
        override fun endBatchEdit(): Boolean = false
        override fun sendKeyEvent(event: KeyEvent?): Boolean = false
        override fun clearMetaKeyStates(states: Int): Boolean = false
        override fun reportFullscreenMode(enabled: Boolean): Boolean = false
        override fun performPrivateCommand(action: String?, data: Bundle?): Boolean = false
        override fun requestCursorUpdates(cursorUpdateMode: Int): Boolean = false
        override fun commitContent(inputContentInfo: InputContentInfo, flags: Int, opts: Bundle?): Boolean = false
        override fun setImeConsumesInput(imeConsumesInput: Boolean): Boolean = false
        override fun getHandler(): android.os.Handler? = null
        override fun closeConnection() = Unit
    }
}
