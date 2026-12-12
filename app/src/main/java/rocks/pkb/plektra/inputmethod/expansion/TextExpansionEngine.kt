package rocks.pkb.plektra.inputmethod.expansion

import android.icu.lang.UCharacter
import android.icu.lang.UProperty
import java.util.Locale

class TextExpansionEngine {
    companion object {
        const val MAX_CONTEXT_CHARS = 256
        private const val MAX_SHORTCUT_CHARS = 40
        private val SHORTCUT_REGEX = Regex("[a-zA-Z0-9_]+")
        private val TOKEN_BOUNDARIES = setOf('(', '[', '{', '"', '\'')

        fun isValidSnippetShortcut(value: String): Boolean =
            value.length in 1..MAX_SHORTCUT_CHARS && value.matches(SHORTCUT_REGEX)

        fun isValidSnippetPrefix(value: String): Boolean {
            if (value.length != 1) return false
            val character = value[0]
            return !character.isWhitespace() && !character.isLetterOrDigit() && character != ':'
        }
    }

    fun snippetQuery(textBeforeCursor: String, prefix: Char): ExpansionQuery? {
        val prefixIndex = textBeforeCursor.lastIndexOf(prefix)
        if (prefixIndex < 0 || !hasBoundaryBefore(textBeforeCursor, prefixIndex)) return null
        val shortcut = textBeforeCursor.substring(prefixIndex + 1)
        if (shortcut.isNotEmpty() && !isValidSnippetShortcut(shortcut)) return null
        return ExpansionQuery(
            token = textBeforeCursor.substring(prefixIndex),
            prefix = prefix.toString(),
            typedShortcut = shortcut.lowercase(Locale.ROOT),
            tokenStart = prefixIndex,
            closed = false
        )
    }

    fun canStartShortcode(text: String, index: Int = text.length): Boolean =
        hasBoundaryBefore(text, index) || endsWithEmoji(text, index)

    fun shortcodeQuery(textBeforeCursor: String): ExpansionQuery? {
        val colonIndex = textBeforeCursor.lastIndexOf(':')
        if (colonIndex < 0) return null
        val trailingColon = colonIndex == textBeforeCursor.lastIndex && colonIndex > 0
        val openingIndex = if (trailingColon) textBeforeCursor.lastIndexOf(':', colonIndex - 1) else colonIndex
        if (openingIndex < 0) return null
        val end = if (trailingColon) colonIndex else textBeforeCursor.length
        val shortcut = textBeforeCursor.substring(openingIndex + 1, end)
        if (!isValidSnippetShortcut(shortcut)) return null
        if (!canStartShortcode(textBeforeCursor, openingIndex)) return null
        return ExpansionQuery(
            token = textBeforeCursor.substring(openingIndex),
            prefix = ":",
            typedShortcut = shortcut.lowercase(Locale.ROOT),
            tokenStart = openingIndex,
            closed = trailingColon
        )
    }

    fun collect(query: ExpansionQuery, sources: List<ExpansionSource>, limit: Int = 10): List<ExpansionMatch> =
        sources.asSequence()
            .flatMap { it.matches(query, limit).asSequence() }
            .sortedWith(compareBy<ExpansionMatch> { it.shortcut.length }.thenBy { it.shortcut })
            .take(limit)
            .toList()

    fun uniqueExact(query: ExpansionQuery, matches: List<ExpansionMatch>): ExpansionMatch? {
        val exact = matches.filter { it.shortcut.equals(query.typedShortcut, ignoreCase = true) }
        return exact.singleOrNull()
    }

    // A selected emoji is committed without whitespace. Inspect only the end of the
    // preceding cluster so that a following shortcode never consumes the emoji.
    private fun endsWithEmoji(text: String, end: Int): Boolean {
        var index = end
        // Bare ASCII digits, # and * have the Emoji property too.
        if (text[index - 1].code < 0xA9) return false
        if (text[index - 1] == '\u20E3') {
            index--
            if (index > 0 && text[index - 1] == '\uFE0F') index--
            return index > 0 && text[index - 1] in "0123456789#*"
        }
        if (text[index - 1] == '\uFE0F') index--
        if (index == 0) return false
        val last = text.codePointBefore(index)
        if (last == 0xE007F) {
            // Subdivision flags end in a tag sequence followed by CANCEL TAG.
            index -= 2
            val tagEnd = index
            while (index > 0 && text.codePointBefore(index) in 0xE0020..0xE007E) index -= 2
            return index in 1 until tagEnd && text.codePointBefore(index) == 0x1F3F4
        }
        return last >= 0xA9 && UCharacter.hasBinaryProperty(last, UProperty.EMOJI)
    }

    private fun hasBoundaryBefore(text: String, index: Int): Boolean {
        if (index == 0) return true
        val previous = text[index - 1]
        return previous.isWhitespace() || previous in TOKEN_BOUNDARIES
    }
}
