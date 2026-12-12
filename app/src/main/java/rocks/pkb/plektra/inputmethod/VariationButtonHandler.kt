package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.os.Build
import android.view.View
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.AutoSpaceTracker
import rocks.pkb.plektra.core.DeferredPunctuationSpaceTracker
import rocks.pkb.plektra.core.Punctuation
import rocks.pkb.plektra.data.variation.VariationRepository

/**
 * Handles clicks on variation buttons.
 */
object VariationButtonHandler {
    /**
     * Callback called when a variation is selected.
     */
    interface OnVariationSelectedListener {
        /**
         * Called when a variation is selected.
         * @param variation The selected variation character
         */
        fun onVariationSelected(variation: String)

        fun beforeVariationEdit() {}

        /** The active subtype may override the layout saved in preferences. */
        fun activeVariationLayout(): String? = null

        fun onBoundaryTextRequested(
            variation: String,
            inputConnection: InputConnection
        ): Boolean = false
    }

    fun createVariationClickListener(
        variation: String,
        inputConnection: InputConnection?,
        context: Context,
        listener: OnVariationSelectedListener? = null
    ) = clickListener(variation, inputConnection, context, listener, contextual = true)

    fun createStaticVariationClickListener(
        variation: String,
        inputConnection: InputConnection?,
        context: Context,
        listener: OnVariationSelectedListener? = null
    ) = clickListener(variation, inputConnection, context, listener, contextual = false)

    private fun clickListener(
        variation: String,
        editor: InputConnection?,
        context: Context,
        listener: OnVariationSelectedListener?,
        contextual: Boolean
    ) = View.OnClickListener {
        if (editor == null || variation.isEmpty()) return@OnClickListener
        // End a pending multi-tap composition before inspecting the current selection.
        listener?.beforeVariationEdit()
        val boundary = variation.singleOrNull()?.let(Punctuation::normalizeApostrophe)?.takeIf { it in Punctuation.BOUNDARY }
        val retainedSpace = DeferredPunctuationSpaceTracker.retainedSpaceBefore(variation)
        var spacePrepared = false
        if (boundary != null && listener != null) {
            var boundaryAccepted: Boolean? = null
            val tracked = object : InputConnectionWrapper(editor, false) {
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                    val accepted = super.commitText(text, newCursorPosition)
                    // The listener can insert a deferred space and leave the punctuation to us.
                    if (text?.contains(boundary) == true) boundaryAccepted = accepted
                    else if (text?.toString() == " ") spacePrepared = true
                    return accepted
                }
            }
            if (listener.onBoundaryTextRequested(boundary.toString(), tracked) || boundaryAccepted != null) {
                if (boundaryAccepted == true) listener.onVariationSelected(variation)
                else DeferredPunctuationSpaceTracker.restoreAfterRejection(retainedSpace)
                return@OnClickListener
            }
        }

        val punctuation = variation.first() in SettingsManager.getAutoSpacePunctuation(context)
        val bracket = variation.first() in "()[]{}"
        val committed = if (contextual && !punctuation && !bracket && boundary == null) {
            if (!editor.getSelectedText(0).isNullOrEmpty()) {
                editor.commitText(variation, 1)
            } else {
                val choices = VariationRepository.loadVariations(
                    context.assets, context, listener?.activeVariationLayout()
                )
                replacePrevious(editor, variation) { base -> variation in choices[base].orEmpty() }
            }
        } else {
            if (!spacePrepared) DeferredPunctuationSpaceTracker.prepareForTextCommit(context, editor, variation)
            if (bracket && !punctuation) AutoSpaceTracker.clear()
            if (punctuation && AutoSpaceTracker.isPending()) {
                commitPunctuation(editor, variation)
            } else {
                editor.commitText(variation, 1)
            }
        }
        if (committed) listener?.onVariationSelected(variation)
        else if (boundary != null) DeferredPunctuationSpaceTracker.restoreAfterRejection(retainedSpace)
    }

    /** Keep the tracker's quote and spacing rules, but replace its space in one editor commit. */
    private fun commitPunctuation(editor: InputConnection, variation: String): Boolean {
        var committed = false
        val tracked = object : InputConnectionWrapper(editor, false) {
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
                beforeLength == 1 && afterLength == 0

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                committed = replacePrevious(editor, text.toString()) { it == ' ' }
                return committed
            }
        }
        return if (AutoSpaceTracker.replaceAutoSpaceWithPunctuation(tracked, variation)) committed
        else editor.commitText(variation, 1)
    }

    private fun replacePrevious(editor: InputConnection, replacement: String, matches: (Char) -> Boolean): Boolean {
        fun locate(text: CharSequence, offset: Int, start: Int, end: Int): Int? {
            if (offset < 0 || start != end || end !in 1..text.length || !matches(text[end - 1])) return null
            return offset + end - 1
        }
        fun previousPosition(): Int? {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val window = editor.getSurroundingText(1, 0, 0)
                if (window != null && window.offset >= 0) {
                    return locate(window.text, window.offset, window.selectionStart, window.selectionEnd)
                }
            }
            val snapshot = editor.getExtractedText(ExtractedTextRequest().apply {
                hintMaxChars = 16
                hintMaxLines = 1
            }, 0) ?: return null
            return locate(snapshot.text ?: return null, snapshot.startOffset, snapshot.selectionStart, snapshot.selectionEnd)
        }

        val from = previousPosition() ?: return false
        editor.beginBatchEdit()
        try {
            if (!editor.setComposingRegion(from, from + 1)) return false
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
