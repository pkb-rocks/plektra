package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputConnectionWrapper
import android.widget.EditText
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.AutoSpaceTracker
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class VariationButtonHandlerTest {

    @Test
    fun contextualAndStaticPunctuationUseBoundaryHandlerBeforeDirectCommit() {
        val context = RuntimeEnvironment.getApplication()

        listOf(false, true).forEach { static ->
            val inputConnection = FakeInputConnection(context, "teh")
            val selected = mutableListOf<String>()
            val requested = mutableListOf<String>()
            val listener = object : VariationButtonHandler.OnVariationSelectedListener {
                override fun onVariationSelected(variation: String) {
                    selected += variation
                }

                override fun onBoundaryTextRequested(
                    variation: String,
                    inputConnection: InputConnection
                ): Boolean {
                    requested += variation
                    inputConnection.deleteSurroundingText(3, 0)
                    inputConnection.commitText("the$variation", 1)
                    return true
                }
            }
            val clickListener = if (static) {
                VariationButtonHandler.createStaticVariationClickListener(
                    "?",
                    inputConnection,
                    context,
                    listener
                )
            } else {
                VariationButtonHandler.createVariationClickListener(
                    "?",
                    inputConnection,
                    context,
                    listener
                )
            }

            clickListener.onClick(View(context))

            assertEquals(listOf("?"), requested)
            assertEquals(listOf("?"), selected)
            assertEquals("the?", inputConnection.text)
        }
    }

    @Test
    fun staleContextualVariationDoesNotReplaceOtherLettersOrSplitAnEmoji() {
        val context = RuntimeEnvironment.getApplication()
        val field = EditText(context)
        val editor = checkNotNull(field.onCreateInputConnection(EditorInfo()))
        val listener = object : VariationButtonHandler.OnVariationSelectedListener {
            override fun onVariationSelected(variation: String) = error("No matching base")
        }
        editor.commitText("Ta", 1)
        val click = VariationButtonHandler.createVariationClickListener("ä", editor, context, listener)
        for (text in listOf("Test", "Ta😀", "")) {
            field.setText(text)
            field.setSelection(text.length)
            click.onClick(field)
            assertEquals(text, field.text.toString())
        }
    }

    @Test
    fun explicitSelectionReplacesOnlyTheSelectionAndReportsSuccessOnce() {
        val context = RuntimeEnvironment.getApplication()
        val field = EditText(context)
        val editor = checkNotNull(field.onCreateInputConnection(EditorInfo()))
        editor.commitText("Tex!", 1)
        field.setSelection(3, 1)
        val selected = mutableListOf<String>()
        val listener = object : VariationButtonHandler.OnVariationSelectedListener {
            override fun onVariationSelected(variation: String) { selected.add(variation) }
        }
        VariationButtonHandler.createVariationClickListener("ä", editor, context, listener).onClick(field)
        assertEquals("Tä!", field.text.toString())
        assertEquals(listOf("ä"), selected)
    }

    @Test
    fun refusedRegionAndRejectedStaticCommitsLeaveTextAndCallbacksUntouched() {
        val context = RuntimeEnvironment.getApplication()
        val field = EditText(context)
        val editor = checkNotNull(field.onCreateInputConnection(EditorInfo()))
        editor.commitText("Ta", 1)
        val rejecting = object : InputConnectionWrapper(editor, false) {
            override fun setComposingRegion(start: Int, end: Int) = false
            override fun commitText(text: CharSequence?, newCursorPosition: Int) = false
            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
                error("Never delete the original")
        }
        val listener = object : VariationButtonHandler.OnVariationSelectedListener {
            override fun onVariationSelected(variation: String) = error("Editor refused the edit")
        }
        VariationButtonHandler.createVariationClickListener("ä", rejecting, context, listener).onClick(field)
        for (text in listOf("ä", "(", "?")) {
            VariationButtonHandler.createStaticVariationClickListener(text, rejecting, context, listener).onClick(field)
        }
        assertEquals("Ta", field.text.toString())
    }

    @Test
    fun autoSpacePunctuationKeepsTheSpaceWhenTheEditorRejectsReplacement() {
        val context = RuntimeEnvironment.getApplication()
        val previous = SettingsManager.getAutoSpacePunctuation(context)
        try {
            SettingsManager.setAutoSpacePunctuation(context, "!")
            for (reject in listOf(true, false)) {
                val field = EditText(context)
                val editor = checkNotNull(field.onCreateInputConnection(EditorInfo()))
                editor.commitText("Test ", 1)
                AutoSpaceTracker.markAutoSpace()
                val connection = object : InputConnectionWrapper(editor, false) {
                    override fun commitText(text: CharSequence?, newCursorPosition: Int) =
                        !reject && super.commitText(text, newCursorPosition)
                    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
                        error("Never delete before committing punctuation")
                }
                val selected = mutableListOf<String>()
                val listener = object : VariationButtonHandler.OnVariationSelectedListener {
                    override fun onVariationSelected(variation: String) { selected.add(variation) }
                }
                VariationButtonHandler.createStaticVariationClickListener(
                    "!", connection, context, listener
                ).onClick(field)
                assertEquals(if (reject) "Test " else "Test! ", field.text.toString())
                assertEquals(if (reject) emptyList() else listOf("!"), selected)
            }
        } finally {
            AutoSpaceTracker.clear()
            SettingsManager.setAutoSpacePunctuation(context, previous)
        }
    }

    @Test
    fun deferredSpaceIsNotASelectedQuoteAndARejectedQuoteIsNeverRetried() {
        val context = RuntimeEnvironment.getApplication()
        val quote = "\""
        for (listenerAttemptsQuote in listOf(false, true)) {
            for (rejectQuote in listOf(false, true)) {
                val field = EditText(context)
                val attempts = mutableListOf<String>()
                val selected = mutableListOf<String>()
                val editor = object : InputConnectionWrapper(checkNotNull(field.onCreateInputConnection(EditorInfo())), false) {
                    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                        attempts.add(text.toString())
                        return !(rejectQuote && text.toString() == quote) && super.commitText(text, newCursorPosition)
                    }
                }
                val listener = object : VariationButtonHandler.OnVariationSelectedListener {
                    override fun onBoundaryTextRequested(variation: String, inputConnection: InputConnection): Boolean {
                        inputConnection.commitText(" ", 1)
                        return listenerAttemptsQuote && inputConnection.commitText(variation, 1)
                    }

                    override fun onVariationSelected(variation: String) {
                        assertEquals(" $quote", field.text.toString())
                        selected.add(variation)
                    }
                }
                VariationButtonHandler.createStaticVariationClickListener(quote, editor, context, listener).onClick(field)
                assertEquals(listOf(" ", quote), attempts)
                assertEquals(if (rejectQuote) " " else " $quote", field.text.toString())
                assertEquals(if (rejectQuote) emptyList() else listOf(quote), selected)
            }
        }
    }

    @Test
    fun activeLayoutKeepsSavedVariantsAndRejectsAnObsoleteLayoutChoice() {
        val context = RuntimeEnvironment.getApplication()
        val previous = SettingsManager.getKeyboardLayout(context)
        try {
            SettingsManager.setKeyboardLayout(context, "qwerty")
            SettingsManager.saveVariations(context, mapOf("S" to listOf("SS"), "s" to listOf("ss")))
            val field = EditText(context)
            val editor = checkNotNull(field.onCreateInputConnection(EditorInfo()))
            var active = "qwertz"
            val selected = mutableListOf<String>()
            val listener = object : VariationButtonHandler.OnVariationSelectedListener {
                override fun activeVariationLayout() = active
                override fun onVariationSelected(variation: String) { selected.add(variation) }
            }
            fun click(text: String) = VariationButtonHandler.createVariationClickListener(text, editor, context, listener)
            editor.commitText("TS", 1)
            val oldChoice = click("ẞ")
            active = "qwerty"
            oldChoice.onClick(field)
            assertEquals("TS", field.text.toString())
            active = "qwertz"
            click("SS").onClick(field)
            assertEquals("TSS", field.text.toString())
            editor.commitText("s", 1)
            click("SS").onClick(field)
            assertEquals("TSSs", field.text.toString())
            click("ss").onClick(field)
            assertEquals("TSSss", field.text.toString())
            assertEquals(listOf("SS", "ss"), selected)
        } finally {
            SettingsManager.resetVariationsToDefault(context)
            SettingsManager.setKeyboardLayout(context, previous)
        }
    }

    private class FakeInputConnection(
        context: Context,
        initialText: String
    ) : BaseInputConnection(View(context), true) {
        private val buffer = StringBuilder(initialText)

        val text: String
            get() = buffer.toString()

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence = buffer.takeLast(n)

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            val deleteStart = (buffer.length - beforeLength).coerceAtLeast(0)
            buffer.delete(deleteStart, buffer.length)
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            buffer.append(text ?: "")
            return true
        }
    }
}
