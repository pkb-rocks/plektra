package rocks.pkb.plektra.core

import android.view.inputmethod.InputConnection

/**
 * Centralized punctuation sets. Apostrophes are intentionally excluded from boundary handling.
 */
object Punctuation {
    const val NARROW_NO_BREAK_SPACE: Char = '\u202F'

    // Boundary punctuation (no apostrophes).
    const val BOUNDARY: String = ".,;:!?()[]{}\\/\""

    // Auto-space punctuation (no apostrophes). All candidates are opt-in by
    // default so ASCII smileys and quotes stay easy to type.
    const val AUTO_SPACE_CANDIDATES: String = ".,;:!?\\/\")]}"
    const val DEFAULT_AUTO_SPACE: String = ""
    const val AUTO_SPACE: String = DEFAULT_AUTO_SPACE

    const val FRENCH_SPACED_PUNCTUATION: String = "?!;:"
    const val COMMA_SPACE_PUNCTUATION: Char = ','

    // Opening quotes and brackets that may come before a sentence's first letter, as
    // TextUtils.getCapsMode skips them, plus the Spanish inverted marks.
    fun isOpeningPunctuation(c: Char): Boolean = when (c) {
        '"', '\'', '(', '[', '{', '¿', '¡', '»', '›' -> true
        else -> Character.getType(c).let {
            it == Character.START_PUNCTUATION.toInt() ||
                it == Character.INITIAL_QUOTE_PUNCTUATION.toInt()
        }
    }

    // Normalize curly/variant apostrophes to straight.
    fun normalizeApostrophe(c: Char): Char = when (c) {
        '’', '‘', 'ʼ' -> '\''
        else -> c
    }

    fun isWordBoundary(ch: Char, prev: Char? = null, next: Char? = null): Boolean {
        val normalized = normalizeApostrophe(ch)
        if (normalized.isWhitespace()) return true
        if (normalized in BOUNDARY) return true
        if (normalized == '\'') {
            val prevIsWord = prev?.let { normalizeApostrophe(it) }?.isLetterOrDigit() == true
            return !prevIsWord
        }
        return !normalized.isLetterOrDigit()
    }

    internal fun withBoundary(
        replacement: String,
        boundary: Char?,
        frenchSpacing: Boolean,
        commaSpace: Boolean
    ): String {
        return when {
            boundary == null -> replacement
            boundary == ' ' && (replacement.endsWith("'") || replacement.endsWith(' ')) -> replacement
            frenchSpacing && boundary in FRENCH_SPACED_PUNCTUATION ->
                replacement.trimEnd(' ', '\u00A0', NARROW_NO_BREAK_SPACE) +
                    NARROW_NO_BREAK_SPACE + boundary
            commaSpace && boundary == COMMA_SPACE_PUNCTUATION ->
                replacement.trimEnd(' ').removeSuffix(",").trimEnd(' ') + ", "
            else -> replacement + boundary
        }
    }

    fun commitFrenchSpacedPunctuation(inputConnection: InputConnection, punctuation: Char): Boolean =
        tryFrenchSpacing(inputConnection, punctuation) == true

    /** Null leaves ordinary punctuation to the caller. False means the editor refused the edit. */
    internal fun tryFrenchSpacing(inputConnection: InputConnection, punctuation: Char): Boolean? {
        if (punctuation !in FRENCH_SPACED_PUNCTUATION) return null
        val before = inputConnection.getTextBeforeCursor(16, 0)?.toString().orEmpty()
        val spaces = before.takeLastWhile { it == ' ' || it == '\u00A0' || it == NARROW_NO_BREAK_SPACE }
        val prefix = before.dropLast(spaces.length)
        if (prefix.isEmpty() || prefix.last().isWhitespace()) return null
        val output = "$NARROW_NO_BREAK_SPACE$punctuation"
        val committed = if (spaces.isEmpty()) {
            inputConnection.commitText(output, 1)
        } else {
            replaceSpacing(inputConnection, spaces, output, punctuation.toString())
        }
        if (committed) AutoSpaceTracker.clear()
        return committed
    }

    private fun replaceSpacing(editor: InputConnection, suffix: String, formatted: String, plain: String): Boolean =
        when (tryReplaceBeforeCursor(editor, suffix, formatted)) {
            is CursorEdit.Accepted -> true
            CursorEdit.Rejected -> false
            CursorEdit.Unavailable -> editor.commitText(plain, 1)
        }

    fun commitCommaSpace(inputConnection: InputConnection, punctuation: Char): Boolean {
        if (punctuation != COMMA_SPACE_PUNCTUATION) return false
        val before = inputConnection.getTextBeforeCursor(16, 0)?.toString().orEmpty()
        val existingComma = before.endsWith(punctuation)
        val spaces = before.removeSuffix(",").takeLastWhile { it == ' ' }
        val committed = when {
            before.endsWith(", ") -> true
            spaces.isNotEmpty() -> {
                val suffix = if (existingComma) "$spaces," else spaces
                replaceSpacing(inputConnection, suffix, ", ", if (existingComma) " " else ", ")
            }
            existingComma -> inputConnection.commitText(" ", 1)
            else -> inputConnection.commitText(", ", 1)
        }
        if (committed) AutoSpaceTracker.markAutoSpace()
        return committed
    }
}
