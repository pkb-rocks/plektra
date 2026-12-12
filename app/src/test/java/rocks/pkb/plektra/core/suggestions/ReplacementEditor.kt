package rocks.pkb.plektra.core.suggestions

import android.content.Context
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnectionWrapper
import android.widget.EditText

/** Exercise Android's cursor offsets and composing spans instead of an append-only buffer. */
internal open class ReplacementEditor(
    context: Context,
    initialText: String = "",
    val field: EditText = EditText(context).apply {
        setText(initialText)
        setSelection(length())
    }
) : InputConnectionWrapper(checkNotNull(field.onCreateInputConnection(EditorInfo())), false) {
    val text: String get() = this.field.text.toString()

    fun appendFromEditor(text: String) {
        field.append(text)
    }
}
