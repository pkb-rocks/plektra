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
    private val timeoutMsProvider: () -> Long,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    constructor(
        handler: Handler,
        timeoutMs: Long,
        clockMs: () -> Long = { System.currentTimeMillis() }
    ) : this(handler, { timeoutMs }, clockMs)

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

        val now = clockMs()
        val timeoutMs = timeoutMsProvider().coerceAtLeast(1L)
        val isSameKeyWithinWindow = state.active &&
            state.lastKeyCode == keyCode &&
            now < state.expiry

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
            val deleteLength = if (state.lastCommitLength > 0) state.lastCommitLength else 1
            inputConnection.deleteSurroundingText(deleteLength, 0)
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
