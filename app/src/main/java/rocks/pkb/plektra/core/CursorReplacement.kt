package rocks.pkb.plektra.core

import android.os.Build
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

internal fun replacementStart(editor: InputConnection, expected: String): Int? {
    fun locate(text: CharSequence, offset: Int, start: Int, end: Int): Int? {
        if (start != end || offset < 0 || end !in expected.length..text.length ||
            offset > Int.MAX_VALUE - end
        ) return null
        val from = end - expected.length
        if (text.subSequence(from, end).toString() != expected) return null
        return offset + from
    }

    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val window = editor.getSurroundingText(expected.length, 0, 0)
        if (window != null && window.selectionStart != window.selectionEnd) return null
        if (window != null && window.offset >= 0) {
            return locate(window.text, window.offset, window.selectionStart, window.selectionEnd)
        }
    }
    val snapshot = editor.getExtractedText(ExtractedTextRequest().apply {
        hintMaxChars = maxOf(128, expected.length)
        hintMaxLines = 1
    }, 0) ?: return null
    if (snapshot.partialStartOffset > 0) return null
    return locate(snapshot.text ?: return null, snapshot.startOffset, snapshot.selectionStart, snapshot.selectionEnd)
}

/** Only editors that have not yet received a commit can take an unformatted fallback. */
internal sealed interface CursorEdit {
    data class Accepted(val start: Int) : CursorEdit
    data object Rejected : CursorEdit
    data object Unavailable : CursorEdit
}

internal fun replaceBeforeCursor(
    editor: InputConnection,
    expected: String,
    output: String,
    requiredStart: Int? = null
): Int? = (tryReplaceBeforeCursor(editor, expected, output, requiredStart) as? CursorEdit.Accepted)?.start

internal fun tryReplaceBeforeCursor(
    editor: InputConnection,
    expected: String,
    output: String,
    requiredStart: Int? = null
): CursorEdit {
    editor.beginBatchEdit()
    try {
        val start = replacementStart(editor, expected) ?: return CursorEdit.Unavailable
        if (requiredStart != null && start != requiredStart) return CursorEdit.Unavailable
        if (!editor.setComposingRegion(start, start + expected.length)) return CursorEdit.Unavailable
        return try {
            if (editor.commitText(output, 1)) CursorEdit.Accepted(start) else CursorEdit.Rejected
        } finally {
            editor.finishComposingText()
        }
    } finally {
        editor.endBatchEdit()
    }
}
