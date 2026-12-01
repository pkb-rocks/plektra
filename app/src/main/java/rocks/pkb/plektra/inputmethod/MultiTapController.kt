package rocks.pkb.plektra.inputmethod

import android.os.Handler
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.data.layout.LayoutMapping
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import rocks.pkb.plektra.data.layout.isRealMultiTap

data class MultiTapState(
    var lastKeyCode: Int = -1,
    var tapIndex: Int = 0,
    var expiry: Long = 0L,
    var active: Boolean = false,
    var suppressLongPress: Boolean = false,
    var lastCommitLength: Int = 0,
    var useUppercase: Boolean = false,
    var replacedInWindow: Boolean = false
)

/**
 * Coordinates multi-tap cycles, including timeout scheduling and long-press suppression.
 */
class MultiTapController(
    private val handler: Handler,
    private val timeoutMs: Long
) {
    companion object {
        const val TIMEOUT_MS = 400L
    }

    val state = MultiTapState()

    private val timeoutRunnable = Runnable {
        finalizeCycle()
    }

    fun resetForNewKey(keyCode: Int) {
        if (state.active && state.lastKeyCode != keyCode) {
            finalizeCycle()
        }
    }

    /**
     * Ends the running cycle once a long press of [longPressKeyCode] changed text, whichever key
     * the cycle belongs to: with overlapping keys the long press may have replaced that cycle's
     * text, and an editor without readable text cannot tell. The next tap then starts anew
     * instead of deleting text the cycle no longer owns. Taps of other keys already end a cycle,
     * so a running cycle keeps a true length, readable editor or not.
     */
    @Suppress("UNUSED_PARAMETER")
    fun endCycleFor(longPressKeyCode: Int) {
        if (state.active) {
            finalizeCycle()
        }
    }

    fun isLongPressSuppressed(keyCode: Int): Boolean {
        return state.active && state.suppressLongPress && state.lastKeyCode == keyCode
    }

    data class TapResult(
        val handled: Boolean,
        val committedText: String?,
        val replacedInWindow: Boolean
    )

    fun handleTap(
        keyCode: Int,
        mapping: LayoutMapping,
        useUppercase: Boolean,
        inputConnection: InputConnection
    ): TapResult {
        if (!mapping.isRealMultiTap) {
            finalizeCycle()
            return TapResult(handled = false, committedText = null, replacedInWindow = false)
        }

        val now = System.currentTimeMillis()
        val isSameKeyWithinWindow = state.active &&
            state.lastKeyCode == keyCode &&
            now < state.expiry &&
            !deletionSplitsSurrogatePair(inputConnection, replacedLength())

        val nextTapIndex = if (isSameKeyWithinWindow) {
            (state.tapIndex + 1) % mapping.taps.size
        } else {
            0
        }

        val activeUppercase = if (isSameKeyWithinWindow && state.active) state.useUppercase else useUppercase
        val text = LayoutMappingRepository.resolveText(mapping, activeUppercase, nextTapIndex)
            ?: return TapResult(handled = false, committedText = null, replacedInWindow = false)

        if (isSameKeyWithinWindow) {
            // Replace previous character atomically to avoid flicker in apps like Messages.
            inputConnection.finishComposingText()
            inputConnection.beginBatchEdit()
            inputConnection.deleteSurroundingText(replacedLength(), 0)
            inputConnection.commitText(text, 1)
            inputConnection.endBatchEdit()
        } else {
            // Ensure previous cycle (if any) is cleaned up before starting anew.
            if (state.active && state.lastKeyCode != keyCode) {
                finalizeCycle()
            }
            inputConnection.commitText(text, 1)
        }

        state.lastKeyCode = keyCode
        state.tapIndex = nextTapIndex
        state.expiry = now + timeoutMs
        state.active = true
        state.suppressLongPress = true
        state.lastCommitLength = text.length
        state.useUppercase = activeUppercase
        state.replacedInWindow = isSameKeyWithinWindow

        handler.removeCallbacks(timeoutRunnable)
        handler.postDelayed(timeoutRunnable, timeoutMs)
        return TapResult(handled = true, committedText = text, replacedInWindow = isSameKeyWithinWindow)
    }

    private fun replacedLength(): Int = if (state.lastCommitLength > 0) state.lastCommitLength else 1

    /**
     * True when deleting [length] characters before the cursor would cut a surrogate pair, as when
     * the text before the cursor is no longer the cycle's own. Unreadable text counts as safe.
     */
    private fun deletionSplitsSurrogatePair(inputConnection: InputConnection, length: Int): Boolean {
        val before = inputConnection.getTextBeforeCursor(length + 1, 0) ?: return false
        if (before.length < length) return false
        val deleted = before.subSequence(before.length - length, before.length)
        val firstDeleted = deleted.firstOrNull() ?: return false
        val lastKept = before.getOrNull(before.length - length - 1)
        return (Character.isLowSurrogate(firstDeleted) && lastKept != null && Character.isHighSurrogate(lastKept))
    }

    fun finalizeCycle() {
        state.active = false
        state.suppressLongPress = false
        state.lastCommitLength = 0
        state.useUppercase = false
        handler.removeCallbacks(timeoutRunnable)
    }

    fun cancelAll() {
        state.active = false
        state.suppressLongPress = false
        state.lastCommitLength = 0
        state.useUppercase = false
        handler.removeCallbacksAndMessages(null)
    }
}
