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
        if (boundary != null && listener != null) {
            var accepted: Boolean? = null
            val tracked = object : InputConnectionWrapper(editor, false) {
                override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
                    super.commitText(text, newCursorPosition).also { accepted = it }
            }
            if (listener.onBoundaryTextRequested(boundary.toString(), tracked) || accepted != null) {
                if (accepted == true) listener.onVariationSelected(variation)
                return@OnClickListener
            }
        }

        val punctuation = variation.first() in SettingsManager.getAutoSpacePunctuation(context)
        val bracket = variation.first() in "()[]{}"
        val committed = if (contextual && !punctuation && !bracket && boundary == null) {
            if (!editor.getSelectedText(0).isNullOrEmpty()) {
                editor.commitText(variation, 1)
            } else {
                val choices = VariationRepository.loadVariations(context.assets, context)
                replacePrevious(editor, variation) { base -> variation in choices[base].orEmpty() }
            }
        } else {
            DeferredPunctuationSpaceTracker.prepareForTextCommit(context, editor, variation)
            if (bracket && !punctuation) AutoSpaceTracker.clear()
            if (punctuation && AutoSpaceTracker.isPending()) {
                commitPunctuation(editor, variation)
            } else {
                editor.commitText(variation, 1)
            }
        }
        if (committed) listener?.onVariationSelected(variation)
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
        val window = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) editor.getSurroundingText(1, 0, 0) else null
        val from = if (window != null && window.offset >= 0) {
            locate(window.text, window.offset, window.selectionStart, window.selectionEnd)
        } else {
            val snapshot = editor.getExtractedText(ExtractedTextRequest().apply {
                hintMaxChars = 16
                hintMaxLines = 1
            }, 0) ?: return false
            locate(snapshot.text ?: return false, snapshot.startOffset, snapshot.selectionStart, snapshot.selectionEnd)
        } ?: return false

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
