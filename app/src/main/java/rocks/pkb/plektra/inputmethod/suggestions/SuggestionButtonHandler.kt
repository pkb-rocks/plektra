package rocks.pkb.plektra.inputmethod.suggestions

import android.content.Context
import android.os.Build
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.suggestions.CasingHelper
import rocks.pkb.plektra.inputmethod.AutoCapitalizeHelper
import rocks.pkb.plektra.inputmethod.DebugCaptureStore
import rocks.pkb.plektra.inputmethod.VariationButtonHandler
import rocks.pkb.plektra.core.AutoSpaceTracker
import rocks.pkb.plektra.core.Punctuation
import rocks.pkb.plektra.core.CursorEdit
import rocks.pkb.plektra.core.tryReplaceBeforeCursor

/**
 * Handles clicks on suggestion buttons (full word replacements).
 */
object SuggestionButtonHandler {
    private const val TAG = "SuggestionButtonHandler"

    fun createSuggestionClickListener(
        suggestion: String,
        inputConnection: InputConnection?,
        listener: VariationButtonHandler.OnVariationSelectedListener? = null,
        shouldDisableAutoCapitalize: Boolean,
        onSuggestionCommitted: (() -> Unit)? = null
    ): View.OnClickListener {
        return View.OnClickListener {
            Log.d(TAG, "Click on suggestion button: $suggestion")

            if (inputConnection == null) {
                Log.w(TAG, "No inputConnection available to insert suggestion")
                return@OnClickListener
            }

            listener?.beforeVariationEdit()
            val context = it.context.applicationContext ?: it.context
            val committed = commitSuggestion(
                context = context,
                inputConnection = inputConnection,
                suggestion = suggestion,
                shouldDisableAutoCapitalize = shouldDisableAutoCapitalize
            )
            if (committed) {
                onSuggestionCommitted?.invoke()
                listener?.onVariationSelected(suggestion)
            }
        }
    }

    fun commitSuggestion(
        context: Context,
        inputConnection: InputConnection,
        suggestion: String,
        shouldDisableAutoCapitalize: Boolean,
        autoSpaceAfterSuggestion: Boolean = SettingsManager.getAutoSpaceAfterSuggestion(
            context.applicationContext ?: context
        )
    ): Boolean {
        val appContext = context.applicationContext ?: context
        val forceLeadingCapital = AutoCapitalizeHelper.shouldAutoCapitalizeAtCursor(
            context = appContext,
            inputConnection = inputConnection,
            shouldDisableAutoCapitalize = shouldDisableAutoCapitalize
        ) && SettingsManager.getAutoCapitalizeFirstLetter(appContext)

        return replaceCurrentWord(
            inputConnection = inputConnection,
            suggestion = suggestion,
            forceLeadingCapital = forceLeadingCapital,
            autoSpaceAfterSuggestion = autoSpaceAfterSuggestion
        )
    }

    private enum class TrailingSpaceReadback {
        PRESENT,
        ABSENT,
        UNKNOWN
    }

    private fun readTrailingSpaceState(inputConnection: InputConnection): TrailingSpaceReadback {
        val textBefore = inputConnection.getTextBeforeCursor(2, 0) ?: return TrailingSpaceReadback.UNKNOWN
        return if (textBefore.endsWith(" ")) {
            TrailingSpaceReadback.PRESENT
        } else {
            TrailingSpaceReadback.ABSENT
        }
    }

    private fun ensureTrailingSpaceAfterSuggestion(inputConnection: InputConnection): Boolean {
        val firstCommitted = inputConnection.commitText(" ", 1)
        when (readTrailingSpaceState(inputConnection)) {
            TrailingSpaceReadback.PRESENT -> return true
            TrailingSpaceReadback.UNKNOWN -> if (firstCommitted) return true
            TrailingSpaceReadback.ABSENT -> Unit
        }

        val secondCommitted = inputConnection.commitText(" ", 1)
        when (readTrailingSpaceState(inputConnection)) {
            TrailingSpaceReadback.PRESENT -> return true
            TrailingSpaceReadback.UNKNOWN -> if (secondCommitted) return true
            TrailingSpaceReadback.ABSENT -> Unit
        }

        inputConnection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE))
        inputConnection.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE))
        return readTrailingSpaceState(inputConnection) == TrailingSpaceReadback.PRESENT
    }

    /**
     * Replace the word around the cursor in one commit, applying basic casing
     * (leading capital only). All-caps input (e.g., CapsLock) will not force the suggestion to uppercase.
     */
    internal fun replaceCurrentWord(
        inputConnection: InputConnection,
        suggestion: String,
        forceLeadingCapital: Boolean,
        autoSpaceAfterSuggestion: Boolean = true
    ): Boolean {
        val before = inputConnection.getTextBeforeCursor(64, 0)?.toString().orEmpty()
        val after = inputConnection.getTextAfterCursor(64, 0)?.toString().orEmpty()
        fun isBoundaryChar(ch: Char, prev: Char?, next: Char?): Boolean {
            return Punctuation.isWordBoundary(ch, prev, next)
        }

        // Find start of word in 'before'
        var start = before.length
        while (start > 0) {
            val ch = before[start - 1]
            val prev = before.getOrNull(start - 2)
            val next = before.getOrNull(start)
            if (!isBoundaryChar(ch, prev, next)) {
                start--
                continue
            }
            break
        }
        // Find end of word in 'after'
        var end = 0
        while (end < after.length) {
            val ch = after[end]
            val prev = if (end == 0) before.lastOrNull() else after[end - 1]
            val next = after.getOrNull(end + 1)
            if (!isBoundaryChar(ch, prev, next)) {
                end++
                continue
            }
            break
        }

        val wordBeforeCursor = before.substring(start)
        val wordAfterCursor = after.substring(0, end)
        val currentWord = wordBeforeCursor + wordAfterCursor

        val replacement = CasingHelper.applyCasing(suggestion, currentWord, forceLeadingCapital)
        val nextChar = after.getOrNull(end)
        val normalizedNextChar = nextChar?.let { Punctuation.normalizeApostrophe(it) }
        val nextIsWhitespace = normalizedNextChar?.isWhitespace() == true
        val shouldAppendSpace = autoSpaceAfterSuggestion &&
            !replacement.endsWith("'") &&
            !nextIsWhitespace

        inputConnection.finishComposingText()
        val committed = when {
            currentWord.isEmpty() -> inputConnection.commitText(replacement, 1)
            wordAfterCursor.isEmpty() && inputConnection.getSelectedText(0).isNullOrEmpty() ->
                when (tryReplaceBeforeCursor(inputConnection, wordBeforeCursor, replacement)) {
                    is CursorEdit.Accepted -> true
                    CursorEdit.Rejected -> false
                    CursorEdit.Unavailable -> appendCompletionWithoutOffsets(inputConnection, wordBeforeCursor, replacement)
                }
            else -> replaceAcrossSelection(inputConnection, wordBeforeCursor, wordAfterCursor, replacement)
        }
        if (!committed) return false

        if (shouldAppendSpace) {
            val spaced = ensureTrailingSpaceAfterSuggestion(inputConnection)
            if (spaced) {
                AutoSpaceTracker.markAutoSpace()
                Log.d(TAG, "Suggestion auto-space marked")
            } else {
                AutoSpaceTracker.clear()
                Log.w(TAG, "Suggestion space could not be enforced")
            }
        } else {
            AutoSpaceTracker.clear()
        }
        DebugCaptureStore.recordAutoCorrectionCommit(
            before = currentWord,
            after = replacement,
            trigger = DebugCaptureStore.AutoCorrectionTrigger.SUGGESTION_TAP,
            source = "UNKNOWN"
        )
        return true
    }

    // A prefix can be completed without replacing any text in editors that omit offsets.
    // Never retry an edit rejected at a known position or guess a replacement range.
    private fun appendCompletionWithoutOffsets(editor: InputConnection, prefix: String, word: String): Boolean {
        if (word.length <= prefix.length || !word.startsWith(prefix)) return false
        val confirmedEmptySelection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val window = editor.getSurroundingText(prefix.length, 1, 0)
            if (window != null && (window.offset >= 0 || window.selectionStart != window.selectionEnd ||
                    window.selectionStart !in 0..window.text.length)) return false
            window != null
        } else false
        if (editor.getExtractedText(ExtractedTextRequest().apply { hintMaxChars = 1 }, 0) != null) return false
        // Null can also mean that an existing selection is hidden from the IME.
        val selected = editor.getSelectedText(0)
        if (selected == null && !confirmedEmptySelection || !selected.isNullOrEmpty()) return false
        val before = editor.getTextBeforeCursor(prefix.length + 1, 0)?.toString() ?: return false
        if (!before.endsWith(prefix) || (before.length > prefix.length &&
                !Punctuation.isWordBoundary(before.first(), null, prefix.first()))) return false
        val after = editor.getTextAfterCursor(2, 0) ?: return false
        if (after.isNotEmpty() && !Punctuation.isWordBoundary(after[0], prefix.last(), after.getOrNull(1))) return false
        return editor.commitText(word.substring(prefix.length), 1)
    }

    // A mid-word cursor or partial selection needs both sides in the same composing region.
    private fun replaceAcrossSelection(
        editor: InputConnection, left: String, right: String, replacement: String
    ): Boolean {
        fun region(text: CharSequence, offset: Int, anchor: Int, focus: Int): Pair<Int, Int>? {
            val start = minOf(anchor, focus)
            val end = maxOf(anchor, focus)
            if (start < left.length || end > text.length - right.length ||
                offset !in 0..(Int.MAX_VALUE - text.length) ||
                text.subSequence(start - left.length, start).toString() != left ||
                text.subSequence(end, end + right.length).toString() != right
            ) return null
            // Never join the words on either side of a selection spanning a boundary.
            for (i in start until end) {
                if (Punctuation.isWordBoundary(text[i], text.getOrNull(i - 1), text.getOrNull(i + 1))) return null
            }
            return (offset + start - left.length) to (offset + end + right.length)
        }

        fun locate(): Pair<Int, Int>? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val window = editor.getSurroundingText(left.length, right.length, 0)
                if (window != null && window.offset >= 0) {
                    return region(window.text, window.offset, window.selectionStart, window.selectionEnd)
                }
            }
            val snapshot = editor.getExtractedText(ExtractedTextRequest().apply {
                hintMaxChars = 128
                hintMaxLines = 1
            }, 0) ?: return null
            if (snapshot.partialStartOffset > 0) return null
            return region(snapshot.text ?: return null, snapshot.startOffset, snapshot.selectionStart, snapshot.selectionEnd)
        }

        editor.beginBatchEdit()
        try {
            val bounds = locate() ?: return false
            if (!editor.setComposingRegion(bounds.first, bounds.second)) return false
            return try {
                editor.commitText(replacement, 1)
            } finally {
                editor.finishComposingText()
            }
        } finally {
            editor.endBatchEdit()
        }
    }
}
