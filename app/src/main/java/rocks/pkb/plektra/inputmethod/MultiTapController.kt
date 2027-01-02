package rocks.pkb.plektra.inputmethod

import android.os.Build
import android.os.Handler
import android.view.inputmethod.ExtractedTextRequest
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
    var useUppercase: Boolean = false,
    var replacedInWindow: Boolean = false,
    var lastCommitText: String = ""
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
    private var cycleEditor: InputConnection? = null
    private var cycleStart: Int? = null
    private var cycleDeviceId: Int? = null
    private var composing = false

    // A configured long press can fire after the tap window. Keep only the editor's
    // composition alive until key-up, not the eligibility to cycle the letter.
    private var heldForLongPress = false
    private var expiredWhileHeld = false
    private val timeoutRunnable = Runnable {
        if (heldForLongPress) expiredWhileHeld = true else finalizeCycle()
    }

    internal fun holdComposition(editor: InputConnection, keyCode: Int, text: String): Boolean {
        heldForLongPress = composing && cycleEditor === editor &&
            state.lastKeyCode == keyCode && state.lastCommitText == text
        return heldForLongPress
    }

    internal fun releaseComposition() {
        heldForLongPress = false
        if (expiredWhileHeld) finalizeCycle()
    }

    fun resetForNewKey(keyCode: Int) {
        if (state.active && state.lastKeyCode != keyCode) {
            finalizeCycle()
        }
    }

    /**
     * Follows a long press of [longPressKeyCode] that changed text. It ends that key's own cycle.
     * With overlapping keys, the long press may instead have changed the text of another key's
     * running cycle: in place at its anchor, leaving the cycle's text before the cursor, or at
     * the cursor, where it may have taken that text. The next tap of the cycle then replaces only
     * when the text before the cursor still is the cycle's own; otherwise, and in an editor
     * without readable text, it starts anew instead of deleting text the cycle no longer owns.
     */
    fun endCycleFor(longPressKeyCode: Int) {
        if (!state.active) return
        if (state.lastKeyCode == longPressKeyCode || composing) finalizeCycle()
    }

    /** Adjust only for an edit the IME itself made before our letter. Cursor moves still break a cycle. */
    fun onAnchoredReplacement(editor: InputConnection, range: Pair<Int, Int>, delta: Int) {
        val start = cycleStart ?: return
        if (cycleEditor !== editor) return
        if (range.second <= start) cycleStart = start + delta
        else if (range.first < start + state.lastCommitText.length) finalizeCycle()
    }

    internal fun ownsHeldComposition(editor: InputConnection, keyCode: Int, text: String): Boolean =
        heldForLongPress && cycleEditor === editor && state.lastKeyCode == keyCode && state.lastCommitText == text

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
        inputConnection: InputConnection,
        deviceId: Int? = null
    ): TapResult {
        if (!mapping.isRealMultiTap) {
            finalizeCycle()
            return TapResult(handled = false, committedText = null, replacedInWindow = false)
        }

        val now = clockMs()
        val timeoutMs = timeoutMsProvider().coerceAtLeast(1L)
        val sameKey = state.active && !expiredWhileHeld && cycleEditor === inputConnection &&
            cycleDeviceId == deviceId && state.lastKeyCode == keyCode && now < state.expiry
        if (state.active && !sameKey) finalizeCycle()

        // Bind a variant to the original insertion, not just the key and elapsed time.
        val start = if (composing) null else insertionStart(inputConnection, state.lastCommitText)
        val replacing = sameKey && (composing || (start != null && start == cycleStart))
        val nextTapIndex = if (replacing) (state.tapIndex + 1) % mapping.taps.size else 0
        val activeUppercase = if (replacing) state.useUppercase else useUppercase
        val text = LayoutMappingRepository.resolveText(mapping, activeUppercase, nextTapIndex)
            ?: return TapResult(handled = false, committedText = null, replacedInWindow = false)

        val accepted = when {
            composing -> inputConnection.setComposingText(text, 1)
            replacing -> replaceVariant(inputConnection, checkNotNull(start), text)
            else -> {
                // A stale cycle may have moved to another cursor or lost its expected suffix.
                cycleStart = if (sameKey) insertionStart(inputConnection, "") else start
                // Without absolute offsets only the editor can keep track of the live variant.
                if (cycleStart == null) inputConnection.finishComposingText()
                composing = cycleStart == null && inputConnection.setComposingText(text, 1)
                composing || inputConnection.commitText(text, 1)
            }
        }
        if (!accepted) {
            finalizeCycle()
            return TapResult(handled = true, committedText = null, replacedInWindow = false)
        }
        if (cycleStart == null && !composing) {
            // Plain typing still works if the editor offers neither offsets nor composition.
            finalizeCycle()
            return TapResult(handled = true, committedText = text, replacedInWindow = false)
        }
        cycleEditor = inputConnection
        cycleDeviceId = deviceId
        state.lastKeyCode = keyCode
        state.tapIndex = nextTapIndex
        state.expiry = now + timeoutMs
        state.active = true
        state.suppressLongPress = true
        state.lastCommitText = text
        state.useUppercase = activeUppercase
        state.replacedInWindow = replacing

        handler.removeCallbacks(timeoutRunnable)
        handler.postDelayed(timeoutRunnable, timeoutMs)
        return TapResult(handled = true, committedText = text, replacedInWindow = replacing)
    }

    private fun insertionStart(editor: InputConnection, expected: String): Int? {
        fun locate(text: CharSequence, offset: Int, start: Int, end: Int): Int? {
            if (offset < 0 || start !in 0..text.length || end !in 0..text.length) return null
            // A first commit replaces the selection at its lower bound, even if dragged backwards.
            if (expected.isEmpty()) return offset + minOf(start, end)
            val from = end - expected.length
            if (start != end || from < 0 ||
                text.subSequence(from, end).toString() != expected
            ) return null
            return offset + from
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val window = editor.getSurroundingText(maxOf(1, expected.length), 0, 0)
            if (window != null && window.offset >= 0) {
                return locate(window.text, window.offset, window.selectionStart, window.selectionEnd)
            }
        }
        val snapshot = editor.getExtractedText(ExtractedTextRequest().apply {
            hintMaxChars = maxOf(16, expected.length)
            hintMaxLines = 1
        }, 0) ?: return null
        return locate(snapshot.text ?: return null, snapshot.startOffset, snapshot.selectionStart, snapshot.selectionEnd)
    }

    private fun replaceVariant(editor: InputConnection, start: Int, text: String): Boolean {
        editor.beginBatchEdit()
        try {
            if (!editor.setComposingRegion(start, start + state.lastCommitText.length)) return false
            return try {
                editor.commitText(text, 1)
            } finally {
                editor.finishComposingText()
            }
        } finally {
            editor.endBatchEdit()
        }
    }

    fun cancelDevice(deviceId: Int, keyCode: Int? = null) {
        if (cycleDeviceId == deviceId && (keyCode == null || state.lastKeyCode == keyCode)) finalizeCycle()
    }

    fun finalizeCycle() {
        val editor = cycleEditor
        val finish = composing
        cycleEditor = null
        cycleDeviceId = null
        cycleStart = null
        composing = false
        heldForLongPress = false
        expiredWhileHeld = false
        state.active = false
        state.suppressLongPress = false
        state.useUppercase = false
        state.lastCommitText = ""
        handler.removeCallbacks(timeoutRunnable)
        if (finish) editor?.finishComposingText()
    }

    fun cancelAll() {
        finalizeCycle()
        handler.removeCallbacksAndMessages(null)
    }
}
