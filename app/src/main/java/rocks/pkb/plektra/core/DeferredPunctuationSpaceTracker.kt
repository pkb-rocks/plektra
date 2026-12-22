package rocks.pkb.plektra.core

import android.content.Context
import android.text.InputType
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.SettingsManager

/**
 * Defers spaces after configured punctuation until more text is actually typed.
 * This avoids trailing whitespace when punctuation ends a message.
 */
object DeferredPunctuationSpaceTracker {
    private const val NO_SPACE_BEFORE: String = ".,;:!?/\\)]}»›"
    private const val NO_CURSOR: Int = -1

    /** Words in a single-line field's hint or name that mark it as an address or a sign-in. */
    private val ADDRESS_WORDS = setOf("email", "username", "login", "url", "website")

    /** The same words when the hint or name splits them, as in "E-mail", "user_name" or "Sign in". */
    private val ADDRESS_WORD_PAIRS = setOf("e" to "mail", "user" to "name", "sign" to "in", "log" to "in")

    /** Words that make a field about an address hold prose instead, as in "Email subject". */
    private val PROSE_WORDS = setOf(
        "subject", "message", "body", "compose", "reply", "note", "notes",
        "comment", "comments", "title", "description", "signature"
    )

    /** Splits at anything but letters and digits, and between a lower-case and an upper-case letter. */
    private val WORD_BOUNDARY = Regex("""[^\p{L}\p{N}]+|(?<=\p{Ll})(?=\p{Lu})""")

    /** Punctuation that also separates digits within one number, time or date. */
    private const val NUMBER_SEPARATORS: String = ".,:'/"

    private val ADDRESS_VARIATIONS = setOf(
        InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
        InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS,
        InputType.TYPE_TEXT_VARIATION_URI,
        InputType.TYPE_TEXT_VARIATION_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD,
        InputType.TYPE_TEXT_VARIATION_FILTER
    )
    // Only the cursor is read, so the editor need not send the document across.
    private const val CURSOR_HINT_MAX_CHARS: Int = 64

    @Volatile
    private var pending: Boolean = false

    /** The punctuation whose space is pending. */
    @Volatile
    private var pendingAfter: Char? = null

    private var previousAfter: Char? = null

    /** Off in fields where a space after "." or "@" would break what is typed: see [appliesTo]. */
    @Volatile
    private var enabled: Boolean = true

    /** Called as each field starts. */
    fun startField(info: EditorInfo?) {
        enabled = appliesTo(info)
        clear()
    }

    /**
     * Spaces after punctuation belong in prose: not in email addresses, web addresses,
     * passwords, sign-in names, numbers, phone numbers or dates.
     */
    fun appliesTo(info: EditorInfo?): Boolean {
        if (info == null) return true
        val type = info.inputType
        if (type and InputType.TYPE_MASK_CLASS != InputType.TYPE_CLASS_TEXT) return type == InputType.TYPE_NULL
        if (type and InputType.TYPE_MASK_VARIATION in ADDRESS_VARIATIONS) return false
        // Sign-in fields often say what they are only in their hint or name. Single-line
        // fields only, so a message body hinted "Compose email" keeps its spaces.
        if (type and InputType.TYPE_TEXT_FLAG_MULTI_LINE != 0) return true
        return !namesAnAddress(info.hintText) && !namesAnAddress(info.fieldName)
    }

    private fun namesAnAddress(label: CharSequence?): Boolean {
        if (label.isNullOrEmpty()) return false
        val words = label.split(WORD_BOUNDARY).filter { it.isNotEmpty() }.map { it.lowercase() }
        if (words.any { it in PROSE_WORDS }) return false
        return words.any { it in ADDRESS_WORDS } ||
            words.zipWithNext().any { it in ADDRESS_WORD_PAIRS }
    }
    // Where the editor's cursor sat once the punctuation that made the space pending was
    // typed; -1 until the editor has reported it.
    @Volatile
    private var settledCursor: Int = NO_CURSOR

    fun prepareForTextCommit(
        context: Context,
        inputConnection: InputConnection,
        text: CharSequence
    ): Boolean {
        val first = text.firstOrNull() ?: return false
        if (!enabled) {
            clear()
            return false
        }
        if (first.isWhitespace()) {
            clear()
            return false
        }

        previousAfter = retainedSpaceBefore(text)
        val hadPending = pending
        val after = pendingAfter
        // Numbers, times and decimals (1,000  12:30  3.14) stay together
        if (hadPending && after != null && after in NUMBER_SEPARATORS && first.isDigit() &&
            followsDigit(inputConnection, after)
        ) {
            clear()
            return false
        }
        var insertedSpace = false
        if (hadPending && first !in NO_SPACE_BEFORE) {
            insertedSpace = inputConnection.commitText(" ", 1)
        }

        val configured = SettingsManager.getSpaceAfterPunctuation(context)
        pending = when {
            first in configured -> true
            hadPending && first in NO_SPACE_BEFORE -> true
            else -> false
        }
        pendingAfter = when {
            first in configured -> first
            pending -> after
            else -> null
        }
        settledCursor = NO_CURSOR
        return insertedSpace
    }

    /** Whether the text before the cursor ends in a digit then [punctuation], as in "12:". */
    private fun followsDigit(inputConnection: InputConnection, punctuation: Char): Boolean {
        val before = inputConnection.getTextBeforeCursor(2, 0) ?: return false
        return before.length == 2 && before[0].isDigit() && before[1] == punctuation
    }

    /** A refused adjacent mark must not cancel the space from an earlier accepted mark. */
    internal fun retainedSpaceBefore(text: CharSequence): Char? =
        pendingAfter.takeIf { text.isNotEmpty() && text[0] in NO_SPACE_BEFORE }

    internal fun restoreAfterRejection(retained: Char? = previousAfter) {
        pendingAfter = retained
        pending = retained != null
        previousAfter = null
    }

    fun clear() {
        restoreAfterRejection(null)
        settledCursor = NO_CURSOR
    }

    /**
     * The editor reported plain forward typing that ended at [cursor]. While a space is
     * pending, the first such report that matches the editor's current cursor is the cursor
     * right after the punctuation; a report that lags behind the editor (an earlier key's)
     * is ignored. Once that cursor is known, a forward step to anywhere else is a real move.
     */
    fun onCursorAdvanced(inputConnection: InputConnection?, cursor: Int) {
        if (!pending) return
        if (settledCursor == NO_CURSOR) {
            val current = inputConnection?.let(::readCollapsedCursor)
            if (current == cursor) settledCursor = cursor
        } else if (cursor != settledCursor) {
            clear()
        }
    }

    /**
     * Text just before the cursor was replaced in place (a long-press cycle step), so the
     * cursor may have moved without a cursor move by the user. Learn it again.
     */
    fun onTextReplaced(inputConnection: InputConnection) {
        if (!pending) return
        settledCursor = readCollapsedCursor(inputConnection) ?: NO_CURSOR
    }

    /**
     * The editor reported a collapsed cursor at [reportedCursor] that is not plain forward
     * typing. A real cursor move drops the pending space. A stale report does not: when the
     * IME replaces text it just typed (delete, then re-commit), the editor may report the
     * delete on its own after the re-commit already happened. The editor's current cursor
     * then differs from the reported one and a later report brings it up to date, so the
     * pending space is kept, but only when the editor sits where the punctuation left it. If
     * the editor cannot be read, the move counts as real.
     */
    fun onCursorMoved(inputConnection: InputConnection?, reportedCursor: Int) {
        if (!pending) return
        val current = inputConnection?.let(::readCollapsedCursor)
        if (current != null && current != reportedCursor &&
            (settledCursor == NO_CURSOR || current == settledCursor)
        ) return
        clear()
    }

    private fun readCollapsedCursor(inputConnection: InputConnection): Int? {
        val extracted = try {
            inputConnection.getExtractedText(
                ExtractedTextRequest().apply { hintMaxChars = CURSOR_HINT_MAX_CHARS },
                0
            )
        } catch (_: RuntimeException) {
            null
        } ?: return null
        if (extracted.selectionStart < 0 || extracted.selectionStart != extracted.selectionEnd) return null
        return extracted.startOffset + extracted.selectionStart
    }

    fun onTextCommitted(context: Context, text: CharSequence) {
        if (!enabled) return
        val first = text.firstOrNull() ?: return
        if (first in SettingsManager.getSpaceAfterPunctuation(context)) {
            pending = true
            pendingAfter = first
            settledCursor = NO_CURSOR
        }
    }

    internal fun isPending(): Boolean = pending

    /** Whether committing [text] next first inserts the pending space, as [prepareForTextCommit] does. */
    fun spaceComesBefore(text: CharSequence): Boolean {
        val first = text.firstOrNull() ?: return false
        return pending && !first.isWhitespace() && first !in NO_SPACE_BEFORE
    }
}
