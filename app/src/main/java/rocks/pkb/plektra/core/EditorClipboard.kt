package rocks.pkb.plektra.core

import android.os.Build
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection

/** Some editors replace the clipboard with empty text on a context-menu copy at the cursor. */
internal fun InputConnection.performMappedContextAction(action: Int): Boolean {
    if (action == android.R.id.copy && hasCollapsedCursor()) return true
    return performContextMenuAction(action)
}

private fun InputConnection.hasCollapsedCursor(): Boolean {
    // The default surrounding-text implementation can synthesize an empty selection with
    // unknown offset. In that case ask for a snapshot, or leave the decision to the editor.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        val window = getSurroundingText(0, 0, 0)
        if (window != null && window.offset >= 0 && window.selectionStart in 0..window.text.length) {
            return window.selectionStart == window.selectionEnd
        }
    }
    val snapshot = getExtractedText(ExtractedTextRequest().apply {
        hintMaxChars = 1
        hintMaxLines = 1
    }, 0) ?: return false
    val length = snapshot.text?.length ?: return false
    return snapshot.selectionStart in 0..length && snapshot.selectionStart == snapshot.selectionEnd
}
