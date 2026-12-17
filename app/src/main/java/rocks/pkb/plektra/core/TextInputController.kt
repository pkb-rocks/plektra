package rocks.pkb.plektra.core

import android.content.Context
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.AutoCapitalizeHelper

/**
 * Orchestrates text-level helpers such as double-space-to-period and
 * auto-capitalization triggers. Keeps state like double-space timing isolated
 * from the IME service.
 *
 * Important: this controller never decides long-term Shift state on its own.
 * For smart auto-cap (Shift one-shot for the next character), it always
 * delegates to [AutoCapitalizeHelper] and [ModifierStateController] so that
 * there is a single source of truth for modifier state.
 */
class TextInputController(
    private val context: Context,
    private val modifierStateController: ModifierStateController,
    private val doubleTapThreshold: Long
) {

    private var lastSpacePressTime: Long = 0L

    data class SmartQuotePair(
        val opening: String,
        val closing: String
    )

    fun handleDoubleSpaceToPeriod(
        keyCode: Int,
        inputConnection: InputConnection?,
        shouldDisableDoubleSpaceToPeriod: Boolean,
        shouldDisableAutoCapitalize: Boolean,
        onStatusBarUpdate: () -> Unit
    ): Boolean {
        // Detects a "double space" pattern and replaces the trailing space
        // with ". ". The decision to enable Shift one-shot after that is
        // delegated to AutoCapitalizeHelper so it can be tracked as a
        // smart auto-capitalization (and cleared when context changes).
        if (keyCode != KeyEvent.KEYCODE_SPACE || shouldDisableDoubleSpaceToPeriod) {
            if (lastSpacePressTime > 0) {
                val currentTime = System.currentTimeMillis()
                if (currentTime - lastSpacePressTime >= doubleTapThreshold) {
                    lastSpacePressTime = 0
                }
            }
            return false
        }

        if (!SettingsManager.getDoubleSpaceToPeriod(context)) {
            lastSpacePressTime = 0
            return false
        }

        val currentTime = System.currentTimeMillis()
        val isDoubleTap = lastSpacePressTime > 0 &&
            (currentTime - lastSpacePressTime) < doubleTapThreshold

        if (!isDoubleTap || inputConnection == null) {
            lastSpacePressTime = currentTime
            return false
        }

        val textBeforeCursor = inputConnection.getTextBeforeCursor(100, 0) ?: return false
        
        if (textBeforeCursor.isEmpty() || !textBeforeCursor.endsWith(" ")) {
            lastSpacePressTime = currentTime
            return false
        }

        // Only after something typed: not at the start of the field or a line, and not after
        // continuing or opening punctuation ("Hello, " never becomes "Hello,. ")
        val trimmed = textBeforeCursor.trimEnd(' ')
        val beforeSpaces = trimmed.lastOrNull()
        if (beforeSpaces == null || beforeSpaces.isWhitespace() ||
            isOpeningPunctuationForDoubleSpace(trimmed, trimmed.lastIndex) ||
            beforeSpaces in NO_FULL_STOP_AFTER
        ) {
            lastSpacePressTime = currentTime
            return false
        }

        val endsWithSingleSpace = textBeforeCursor.length < 2 ||
            textBeforeCursor[textBeforeCursor.length - 2] != ' '

        val endsWithDoubleSpaceAfterAutoSpace =
            AutoSpaceTracker.isPending() &&
                textBeforeCursor.length >= 2 &&
                textBeforeCursor.endsWith("  ") &&
                (textBeforeCursor.length < 3 || textBeforeCursor[textBeforeCursor.length - 3] != ' ')

        if (!endsWithSingleSpace && !endsWithDoubleSpaceAfterAutoSpace) {
            lastSpacePressTime = currentTime
            return false
        }

        // Reuse AutoCapitalizeHelper logic to check if already has sentence-ending punctuation
        // (don't convert if punctuation already exists, including right before closing quotes)
        // Note: We check without requiring whitespace after, since we're about to add ". "
        val beforeClosingQuotes = stripTrailingClosingQuotes(trimmed)
        if (AutoCapitalizeHelper.hasSentenceEndingPunctuation(
                beforeClosingQuotes,
                requireWhitespaceAfter = false
            ) || beforeClosingQuotes.lastOrNull() == '…'
        ) {
            lastSpacePressTime = currentTime
            return false
        }

        val spacesToReplace = if (endsWithDoubleSpaceAfterAutoSpace) 2 else 1
        inputConnection.deleteSurroundingText(spacesToReplace, 0)
        inputConnection.commitText(". ", 1)
        AutoSpaceTracker.clear()
        AutoCapitalizeHelper.enableAfterPunctuation(
            context = context,
            inputConnection = inputConnection,
            shouldDisableAutoCapitalize = shouldDisableAutoCapitalize,
            onEnableShift = { modifierStateController.requestShiftOneShotFromAutoCap() },
            disableShift = { modifierStateController.clearAutomaticShiftOneShot() },
            onUpdateStatusBar = onStatusBarUpdate
        )
        lastSpacePressTime = 0
        return true
    }

    fun handleAutoCapAfterPeriod(
        keyCode: Int,
        inputConnection: InputConnection?,
        shouldDisableAutoCapitalize: Boolean,
        beforeCursor: String? = null,
        onStatusBarUpdate: () -> Unit
    ) {
        // If user presses Space after punctuation and Shift is not already
        // one-shot (e.g. pressed manually), delegate to AutoCapitalizeHelper.
        // A one-shot that auto-cap armed itself is evaluated again, as the selection
        // update after the Space would: a Space at the start of a line clears it.
        // The helper inspects the surrounding text and user settings to decide
        // whether to enable smart Shift for the next character.
        // This runs on key down, before the Space reaches the app, so the Space counts as
        // typed: waiting for the app's selection update loses the Shift to a fast next key.
        if (keyCode == KeyEvent.KEYCODE_SPACE &&
            (!modifierStateController.shiftOneShot || modifierStateController.shiftOneShotAutomatic)
        ) {
            AutoCapitalizeHelper.enableAfterPunctuation(
                context = context,
                inputConnection = inputConnection,
                shouldDisableAutoCapitalize = shouldDisableAutoCapitalize,
                onEnableShift = { modifierStateController.requestShiftOneShotFromAutoCap() },
                disableShift = { modifierStateController.clearAutomaticShiftOneShot() },
                onUpdateStatusBar = onStatusBarUpdate,
                pendingText = " ",
                beforeCursor = beforeCursor
            )
        }
    }

    fun handleSpacedHyphenToEnDash(
        keyCode: Int,
        inputConnection: InputConnection?,
        shouldDisableSmartPunctuation: Boolean
    ): Boolean {
        if (
            keyCode != KeyEvent.KEYCODE_SPACE ||
            inputConnection == null ||
            shouldDisableSmartPunctuation ||
            !SettingsManager.getSpacedHyphenToEnDash(context)
        ) {
            return false
        }

        val textBeforeCursor = inputConnection.getTextBeforeCursor(100, 0)?.toString() ?: return false
        if (!textBeforeCursor.endsWith(" -")) {
            return false
        }

        val prefix = textBeforeCursor.dropLast(2)
        if (prefix.isBlank()) {
            return false
        }

        val linePrefix = prefix.substringAfterLast('\n')
        if (linePrefix.isBlank()) {
            return false
        }

        val dash = when (SettingsManager.getSpacedHyphenDashStyle(context)) {
            SettingsManager.DASH_STYLE_EM -> "—"
            else -> "–"
        }
        inputConnection.deleteSurroundingText(1, 0)
        inputConnection.commitText("$dash ", 1)
        return true
    }

    fun handlePendingMidWordQuoteToApostrophe(
        typedText: String,
        inputConnection: InputConnection?,
        shouldDisableSmartPunctuation: Boolean
    ): Boolean {
        if (
            typedText.isEmpty() ||
            typedText.any { it.isWhitespace() } ||
            inputConnection == null ||
            shouldDisableSmartPunctuation ||
            !SettingsManager.getMidWordQuoteToApostrophe(context)
        ) {
            return false
        }

        val next = typedText.first()
        if (!next.isLetter()) {
            return false
        }

        val before = inputConnection.getTextBeforeCursor(2, 0)?.toString().orEmpty()
        if (before.lastOrNull() != '"') {
            return false
        }
        val previous = before.dropLast(1).lastOrNull() ?: return false
        if (!previous.isLetter()) {
            return false
        }

        inputConnection.deleteSurroundingText(1, 0)
        inputConnection.commitText("'$typedText", 1)
        return true
    }

    fun handleSmartQuoteReplacement(
        typedText: String,
        inputConnection: InputConnection?,
        shouldDisableSmartPunctuation: Boolean
    ): Boolean {
        if (
            typedText.isEmpty() ||
            inputConnection == null ||
            shouldDisableSmartPunctuation ||
            !SettingsManager.getSmartQuotes(context)
        ) {
            return false
        }
        if (typedText == "\"" || !isSmartQuoteTrailingDelimiter(typedText)) {
            return false
        }

        val pair = smartQuotePair(SettingsManager.getSmartQuotesStyle(context))
        val before = inputConnection.getTextBeforeCursor(240, 0)?.toString().orEmpty()
        if (!before.endsWith("\"")) {
            return false
        }

        val openingIndex = findSmartQuoteOpeningIndex(before)
        if (openingIndex < 0) {
            return false
        }
        val quotedText = before.substring(openingIndex + 1, before.length - 1)
        if (quotedText.isBlank() || quotedText.any { it == '\n' || it == '"' }) {
            return false
        }

        val replacement = pair.opening + quotedText + pair.closing + typedText
        inputConnection.deleteSurroundingText(before.length - openingIndex, 0)
        inputConnection.commitText(replacement, 1)
        return true
    }

    private fun isSmartQuoteTrailingDelimiter(typedText: String): Boolean {
        if (typedText.length != 1) {
            return false
        }
        val char = typedText[0]
        return char.isWhitespace() ||
            char in setOf('-', '–', '—', '.', ',', ';', ':', '!', '?', ')', ']', '}', '»', '›')
    }

    private fun findSmartQuoteOpeningIndex(textBeforeCursor: String): Int {
        val candidateText = textBeforeCursor.dropLast(1)
        var index = candidateText.lastIndexOf('"')
        while (index >= 0) {
            if (hasSmartQuoteOpeningContext(candidateText, index)) {
                return index
            }
            index = candidateText.lastIndexOf('"', startIndex = index - 1)
        }
        return -1
    }

    private fun hasSmartQuoteOpeningContext(text: String, quoteIndex: Int): Boolean {
        if (quoteIndex == 0) {
            return true
        }
        val previous = text[quoteIndex - 1]
        return previous.isWhitespace() ||
            previous in setOf('(', '[', '{', '<', '«', '‹', '„', '“', '”', '»', '›', '-', '–', '—')
    }

    private fun smartQuotePair(style: String): SmartQuotePair {
        return when (style) {
            SettingsManager.SMART_QUOTES_STYLE_FRENCH_GUILLEMETS -> SmartQuotePair("«", "»")
            SettingsManager.SMART_QUOTES_STYLE_FRENCH_GUILLEMETS_NARROW_SPACED -> SmartQuotePair("« ", " »")
            SettingsManager.SMART_QUOTES_STYLE_GERMAN_LOW_HIGH -> SmartQuotePair("„", "“")
            SettingsManager.SMART_QUOTES_STYLE_ENGLISH_CURLY -> SmartQuotePair("“", "”")
            else -> SmartQuotePair("»", "«")
        }
    }

    fun handleAutoCapAfterEnter(
        keyCode: Int,
        inputConnection: InputConnection?,
        shouldDisableAutoCapitalize: Boolean,
        insertsNewline: Boolean = false,
        onStatusBarUpdate: () -> Unit
    ) {
        // After Enter, we reuse the same smart auto-cap logic used for
        // "first letter in empty field" by delegating to AutoCapitalizeHelper.
        // This keeps all "start of sentence" detection in a single place.
        // Like Space after a period, this runs before the newline reaches a multi-line field, so it
        // counts as typed there; a single-line field's Enter runs its action instead.
        if (keyCode == KeyEvent.KEYCODE_ENTER && !shouldDisableAutoCapitalize) {
            AutoCapitalizeHelper.enableAfterEnter(
                context,
                inputConnection,
                shouldDisableAutoCapitalize,
                onEnableShift = { modifierStateController.requestShiftOneShotFromAutoCap() },
                disableShift = { modifierStateController.clearAutomaticShiftOneShot() },
                onUpdateStatusBar = onStatusBarUpdate,
                pendingText = if (insertsNewline) "\n" else ""
            )
        }
    }
}

/** Characters after which a double space adds no full stop: they continue the sentence. */
private const val NO_FULL_STOP_AFTER = ",;:，、；：-–—/\\"

/** Quotes that open or close depending on language and surrounding text. */
private const val AMBIGUOUS_QUOTES = "\"'“‘«»‹›"

private fun isUnambiguouslyOpeningPunctuation(ch: Char): Boolean =
    ch == '¿' || ch == '¡' || Character.getType(ch) == Character.START_PUNCTUATION.toInt()

/**
 * Unambiguously opening punctuation (START_PUNCTUATION such as `„ ‚ ( [ { 「` plus `¿ ¡`) always
 * suppresses the full stop; ambiguous quotes (`" ' “ ‘ « » ‹ ›`) do so only when preceded by the
 * start of text, whitespace (space, tab, newline, etc.), or another opening character.
 *
 * NBSP (`\u00A0`) and narrow NBSP (`\u202F`) immediately before `»` or `›` are recognized as
 * French closing guillemet spacing (e.g. `«\u202Fbonjour\u202F»`, `«\u00A0Stop.\u00A0»`). With
 * other whitespace before `»` (e.g. `« bonjour »`), the quote stays indistinguishable from an
 * opening `»` after whitespace and therefore keeps the spaces.
 */
private fun isOpeningPunctuationForDoubleSpace(text: CharSequence, index: Int): Boolean {
    var i = index
    while (i >= 0) {
        val ch = text[i]
        if (isUnambiguouslyOpeningPunctuation(ch)) return true
        if (ch !in AMBIGUOUS_QUOTES) return false
        if (i == 0) return true
        val prev = text[i - 1]
        if (prev.isWhitespace()) {
            val isFrenchClosingSpace = (ch == '»' || ch == '›') &&
                (prev == '\u00A0' || prev == Punctuation.NARROW_NO_BREAK_SPACE)
            return !isFrenchClosingSpace
        }
        i--
    }
    return false
}

private fun isClosingQuoteForDoubleSpace(text: CharSequence, index: Int): Boolean {
    val ch = text[index]
    if (ch in AMBIGUOUS_QUOTES) return !isOpeningPunctuationForDoubleSpace(text, index)
    return Character.getType(ch) == Character.FINAL_QUOTE_PUNCTUATION.toInt()
}

private fun stripTrailingClosingQuotes(text: CharSequence): CharSequence {
    var end = text.length
    while (end > 0 && isClosingQuoteForDoubleSpace(text, end - 1)) {
        end--
        while (end > 0 && (text[end - 1] == '\u00A0' || text[end - 1] == Punctuation.NARROW_NO_BREAK_SPACE)) {
            end--
        }
    }
    return text.subSequence(0, end)
}
