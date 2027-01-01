package rocks.pkb.plektra.clipboard

import android.icu.text.BreakIterator

/**
 * Immutable clipboard history entry as published to the UI.
 * @param id SQLite row id; assigned before the entry is ever published
 * @param timeStamp When the entry was created/last updated (System.currentTimeMillis())
 * @param isPinned Whether the entry is pinned (won't be auto-deleted)
 * @param text The clipboard text content
 * @param isSensitive Sensitive entries expire separately and cannot be pinned or edited
 */
data class ClipboardHistoryEntry(
    val id: Long,
    val timeStamp: Long,
    val isPinned: Boolean,
    val text: String,
    val isSensitive: Boolean = false
) : Comparable<ClipboardHistoryEntry> {

    // Decimal digits can occupy two UTF-16 units. Count digits, including leading zeroes,
    // without treating whitespace or formatting characters as part of a numeric code.
    private val codeLength: Int
        get() {
            if (!isSensitive || text.length !in 4..16) return 0
            var count = 0
            var offset = 0
            while (offset < text.length) {
                val digit = text.codePointAt(offset)
                if (!Character.isDigit(digit)) return 0
                offset += Character.charCount(digit)
                count++
            }
            return count
        }

    val isPossibleCode: Boolean get() = codeLength in 4..8

    val isOtp: Boolean get() = when (codeLength) {
        6, 8 -> true
        else -> false
    }

    /** Count visible graphemes, never individual UTF-16 units or the length of the secret. */
    fun maskedPreview(fullyMasked: Boolean): String {
        if (!isSensitive) return text
        val mask = "••••••"
        if (fullyMasked || text.length < 5) return mask
        if (isOtp) return text
        val boundaries = BreakIterator.getCharacterInstance().apply { setText(this@ClipboardHistoryEntry.text) }
        fun visible(start: Int, end: Int): Boolean {
            val cp = text.codePointAt(start)
            return end - start <= 32 && !Character.isWhitespace(cp) && !Character.isSpaceChar(cp) &&
                !Character.isISOControl(cp) && Character.getType(cp) != Character.FORMAT.toInt()
        }
        var first = ""
        var start = boundaries.first()
        var count = 0
        while (count < 5) {
            val end = boundaries.next()
            if (end == BreakIterator.DONE) return mask
            if (visible(start, end)) {
                if (count == 0) first = text.substring(start, end)
                count++
            }
            start = end
        }
        var end = boundaries.last()
        while (end > 0) {
            start = boundaries.previous()
            if (visible(start, end)) return first + mask + text.substring(start, end)
            end = start
        }
        return mask
    }

    /**
     * Comparator for sorting clipboard entries:
     * - Pinned items come first (or last depending on settings)
     * - Within same pinned state, sort by timestamp (most recent first)
     */
    override fun compareTo(other: ClipboardHistoryEntry): Int {
        val result = other.isPinned.compareTo(isPinned)
        if (result == 0) return other.timeStamp.compareTo(timeStamp)
        // TODO: Add setting for pinnedFirst vs pinnedLast
        // For now, pinned items always come first
        return result
    }
}
