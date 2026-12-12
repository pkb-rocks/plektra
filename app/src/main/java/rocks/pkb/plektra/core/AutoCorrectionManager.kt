package rocks.pkb.plektra.core

import android.content.Context
import android.util.Log
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.inputmethod.AutoCorrector
import rocks.pkb.plektra.inputmethod.DebugCaptureStore
import rocks.pkb.plektra.inputmethod.NotificationHelper
import rocks.pkb.plektra.SettingsManager

class AutoCorrectionManager(
    private val context: Context
) {

    companion object {
        private const val TAG = "AutoCorrectionManager"
    }

    fun handleBackspaceUndo(
        keyCode: Int,
        inputConnection: InputConnection?,
        isAutoCorrectEnabled: Boolean,
        onStatusBarUpdate: () -> Unit
    ): Boolean {
        if (!isAutoCorrectEnabled || keyCode != KeyEvent.KEYCODE_DEL || inputConnection == null) {
            return false
        }

        val correction = AutoCorrector.getLastCorrection() ?: return false
        val textBeforeCursor = inputConnection.getTextBeforeCursor(
            correction.correctedWord.length + 2,
            0
        ) ?: return false

        if (textBeforeCursor.length < correction.correctedWord.length) {
            return false
        }

        val lastChars = textBeforeCursor.substring(
            maxOf(0, textBeforeCursor.length - correction.correctedWord.length - 1)
        )

        val matchesCorrection = lastChars.endsWith(correction.correctedWord) ||
            lastChars.trimEnd().endsWith(correction.correctedWord)

        if (!matchesCorrection) {
            return false
        }

        val trailing = lastChars.takeLastWhile { it.isWhitespace() }
        val suffix = correction.correctedWord + trailing
        if (replaceBeforeCursor(inputConnection, suffix, correction.originalWord) == null) return false
        AutoCorrector.undoLastCorrection()
        onStatusBarUpdate()
        Log.d(TAG, "Auto-correction undone: '${correction.correctedWord}' → '${correction.originalWord}'")
        return true
    }

    fun handleBoundaryKey(
        keyCode: Int,
        event: KeyEvent?,
        inputConnection: InputConnection?,
        isAutoCorrectEnabled: Boolean,
        commitBoundary: Boolean,
        onStatusBarUpdate: () -> Unit,
        boundaryCharOverride: Char? = null,
        isKnownWord: ((String) -> Boolean)? = null
    ): Boolean {
        Log.d(
            TAG,
            "handleBoundaryKey: keyCode=$keyCode, boundaryOverride=$boundaryCharOverride, " +
                    "commitBoundary=$commitBoundary, isAutoCorrectEnabled=$isAutoCorrectEnabled, " +
                    "eventKeyCode=${event?.keyCode}"
        )
        if (inputConnection == null) {
            return false
        }

        val isSpaceKey = keyCode == KeyEvent.KEYCODE_SPACE
        val isEnterKey = keyCode == KeyEvent.KEYCODE_ENTER
        val punctuationCharRaw = if (event?.unicodeChar != null && event.unicodeChar != 0) {
            event.unicodeChar.toChar()
        } else null
        val punctuationChar = when (punctuationCharRaw) {
            '’', '‘', 'ʼ' -> '\''
            else -> punctuationCharRaw
        }
        val prevCharRaw = inputConnection?.getTextBeforeCursor(1, 0)?.lastOrNull()
        val prevChar = when (prevCharRaw) {
            '’', '‘', 'ʼ' -> '\''
            else -> prevCharRaw
        }
        val isWordApostrophe = punctuationChar == '\'' && prevChar?.isLetterOrDigit() == true

        val boundaryChar: Char? = boundaryCharOverride ?: when {
            isSpaceKey -> ' '
            isEnterKey -> '\n'
            punctuationChar != null && punctuationChar in rocks.pkb.plektra.core.Punctuation.BOUNDARY -> punctuationChar
            else -> null
        }

        if (boundaryChar == null) {
            return false
        }

        fun commitCommaSpaceIfEnabled(): Boolean {
            return commitBoundary &&
                SettingsManager.getCommaSpace(context) &&
                Punctuation.commitCommaSpace(inputConnection, boundaryChar)
        }

        if (!isAutoCorrectEnabled) {
            return commitCommaSpaceIfEnabled()
        }

        val punctuationChars = rocks.pkb.plektra.core.Punctuation.BOUNDARY
        val isSpaceBoundary = boundaryChar == ' '
        val isEnterBoundary = boundaryChar == '\n'
        val isPunctuationBoundary = boundaryChar in punctuationChars

        if (isPunctuationBoundary && AutoSpaceTracker.isPending()) {
            val bracketSet = "()[]{}"
            if (
                SettingsManager.getCommaSpace(context) &&
                Punctuation.commitCommaSpace(inputConnection, boundaryChar)
            ) {
                return true
            }
            if (boundaryChar in SettingsManager.getAutoSpacePunctuation(context)) {
                val applied = AutoSpaceTracker.replaceAutoSpaceWithPunctuation(
                    inputConnection,
                    boundaryChar.toString()
                )
                if (applied) {
                    return true
                }
            } else if (boundaryChar in bracketSet) {
                AutoSpaceTracker.clear()
                return false
            }
        }

        inputConnection.finishComposingText()

        val textBeforeCursor = inputConnection.getTextBeforeCursor(100, 0)
        val correction = AutoCorrector.processText(
            textBeforeCursor,
            context = context,
            isKnownWord = isKnownWord
        ) ?: return commitCommaSpaceIfEnabled()

        val (wordToReplace, correctedWord) = correction
        if (correctedWord == wordToReplace) {
            return commitCommaSpaceIfEnabled()
        }
        val boundaryAtEnd = commitBoundary && textBeforeCursor?.lastOrNull() == boundaryChar
        val expected = if (boundaryAtEnd) wordToReplace + boundaryChar else wordToReplace
        val output = Punctuation.withBoundary(
            correctedWord,
            boundaryChar.takeIf { commitBoundary },
            SettingsManager.shouldApplyFrenchPunctuationSpacing(context),
            SettingsManager.getCommaSpace(context)
        )
        if (replaceBeforeCursor(inputConnection, expected, output) == null) return false
        if (output.endsWith(' ')) AutoSpaceTracker.markAutoSpace() else AutoSpaceTracker.clear()
        val trigger = when {
            isSpaceBoundary -> DebugCaptureStore.AutoCorrectionTrigger.SPACE
            isEnterBoundary -> DebugCaptureStore.AutoCorrectionTrigger.ENTER
            else -> DebugCaptureStore.AutoCorrectionTrigger.OTHER
        }
        AutoCorrector.recordCorrection(wordToReplace, correctedWord, trigger)
        
        // Trigger haptic feedback when autocorrection occurs
        NotificationHelper.triggerHapticFeedback(context)

        onStatusBarUpdate()
        return true
    }

    fun handleAcceptOrResetOnOtherKeys(
        keyCode: Int,
        event: KeyEvent?,
        isAutoCorrectEnabled: Boolean,
        typedText: String? = null
    ) {
        if (!isAutoCorrectEnabled || keyCode == KeyEvent.KEYCODE_DEL) {
            return
        }

        AutoCorrector.acceptLastCorrection()
        val char = typedText?.firstOrNull()
            ?: event?.unicodeChar?.takeIf { it != 0 }?.toChar()
        if (char?.isLetterOrDigit() == true) {
            AutoCorrector.clearRejectedWords()
        }
    }
}
