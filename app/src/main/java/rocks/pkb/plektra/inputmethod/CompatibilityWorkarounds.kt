package rocks.pkb.plektra.inputmethod

import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection

/**
 * Central registry for narrow app- and device-specific compatibility workarounds.
 *
 * Keep targeted exceptions here so their scope and removal conditions remain discoverable.
 */
internal object CompatibilityWorkarounds {
    const val TELEGRAM_PACKAGE_NAME = "org.telegram.messenger"
    const val CLICKS_POWER_PROFILE_ID = "clicks_power"

    // Perplexity 2.108.0 accepts a keyboard Enter in the question composer, but treats
    // a virtual Enter as a newline. Defer to the normal path if it advertises an action.
    fun isPerplexityComposer(info: EditorInfo?): Boolean {
        if (info?.packageName != "ai.perplexity.app.android" ||
            info.actionId != 0 || info.actionLabel != null ||
            info.imeOptions != (EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_ENTER_ACTION)
        ) return false
        // Guest composer on the Titan 2 Elite (0x2c001) and Pixel 7a (0x22c001).
        val composer = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or
            InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_AUTO_CORRECT
        // onStartInput adds NO_SUGGESTIONS to editable fields.
        val type = info.inputType and InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS.inv()
        return type == composer || type == (composer or 0x200000)
    }

    fun sendPerplexitySoftwareEnter(ic: InputConnection) {
        // Use the default key map (device 0, scan 0). Never re-send or fall back to
        // another submit action after dispatch, even if the editor declines the pair.
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 0,
            0, 0, 0, 0, InputDevice.SOURCE_KEYBOARD)
        ic.sendKeyEvent(down)
        ic.sendKeyEvent(KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
    }

    /**
     * Clicks Power emits some SYM chords as a synthetic Shift+key macro in one input frame.
     * That synthetic Shift must modify the character without acting as a logical Shift tap.
     */
    fun isClicksPowerSyntheticShiftChord(
        profileId: String,
        event: KeyEvent?,
        activeShiftDownTimes: Sequence<Long>
    ): Boolean {
        if (
            profileId != CLICKS_POWER_PROFILE_ID ||
            event == null ||
            event.repeatCount > 0 ||
            !event.isShiftPressed ||
            event.eventTime <= 0L
        ) {
            return false
        }
        return activeShiftDownTimes.any { it == event.eventTime }
    }
}

/** Drops implausibly fast repeated Shift taps reported by the Clicks Power keyboard. */
internal class ClicksPowerShiftTapFilter {
    data class SuppressedEvent(
        val deltaMs: Long,
        val identity: String
    ) {
        fun debugOutput(): String =
            "clicks_shift_bounce:ignored:delta=${deltaMs}ms:threshold=${MINIMUM_TAP_INTERVAL_MS}ms:id=$identity"
    }

    private data class KeyIdentity(
        val deviceId: Int,
        val keyCode: Int
    ) {
        override fun toString(): String = "$deviceId:$keyCode"
    }

    private val lastAcceptedDownTimes = mutableMapOf<KeyIdentity, Long>()
    private val activeAcceptedDowns = mutableSetOf<KeyIdentity>()
    private val suppressedKeyUps = mutableMapOf<KeyIdentity, SuppressedEvent>()

    fun shouldConsumeKeyDown(
        isClicksPowerKeyboard: Boolean,
        keyCode: Int,
        event: KeyEvent?
    ): SuppressedEvent? {
        if (!isClicksPowerKeyboard || event == null || event.repeatCount > 0) return null

        if (!isShiftKey(keyCode)) {
            resetTapHistory(event.deviceId)
            return null
        }

        val identity = KeyIdentity(event.deviceId, keyCode)
        val now = event.eventTime.takeIf { it > 0L } ?: System.currentTimeMillis()
        val previous = lastAcceptedDownTimes[identity]
        if (previous != null) {
            val delta = now - previous
            if (delta in 0 until MINIMUM_TAP_INTERVAL_MS) {
                return SuppressedEvent(delta, identity.toString()).also { suppressed ->
                    if (identity !in activeAcceptedDowns) {
                        suppressedKeyUps[identity] = suppressed
                    }
                }
            }
        }

        // A cancelled, filtered bounce may never produce an up. The new press owns its release.
        suppressedKeyUps.remove(identity)
        lastAcceptedDownTimes[identity] = now
        activeAcceptedDowns += identity
        return null
    }

    /** The same down may arrive natively if the editor declined the forwarded event. */
    fun discardRejectedDown(event: KeyEvent) {
        val key = KeyIdentity(event.deviceId, event.keyCode)
        val recorded = lastAcceptedDownTimes[key] ?: return
        if (event.eventTime > 0 && recorded != event.eventTime) return
        if (activeAcceptedDowns.remove(key)) lastAcceptedDownTimes.remove(key)
    }

    fun shouldConsumeKeyUp(keyCode: Int, event: KeyEvent?): SuppressedEvent? {
        if (event == null || !isShiftKey(keyCode)) return null

        val identity = KeyIdentity(event.deviceId, keyCode)
        suppressedKeyUps.remove(identity)?.let { return it }
        activeAcceptedDowns -= identity
        return null
    }

    fun resetDevice(deviceId: Int) {
        lastAcceptedDownTimes.keys.removeAll { it.deviceId == deviceId }
        activeAcceptedDowns.removeAll { it.deviceId == deviceId }
        suppressedKeyUps.keys.removeAll { it.deviceId == deviceId }
    }

    fun reset() {
        lastAcceptedDownTimes.clear()
        activeAcceptedDowns.clear()
        suppressedKeyUps.clear()
    }

    private fun resetTapHistory(deviceId: Int) {
        lastAcceptedDownTimes.keys.removeAll { it.deviceId == deviceId }
    }

    private fun isShiftKey(keyCode: Int): Boolean =
        keyCode == KeyEvent.KEYCODE_SHIFT_LEFT || keyCode == KeyEvent.KEYCODE_SHIFT_RIGHT

    private companion object {
        const val MINIMUM_TAP_INTERVAL_MS = 80L
    }
}

/**
 * Drops arrow keys that the touch-sensitive keys of the Zinwa P26 report when a finger slides
 * over them while typing. The firmware sends these arrows from the separate [TOUCH_DEVICE].
 * Swipes move the cursor again once typing pauses for [holdMs]. Modifiers don't count as typing,
 * so Shift plus a swipe can still select text.
 */
internal class TouchArrowFilter(private val holdMs: Long = 600L) {
    private var lastTypingAt: Long? = null
    private val suppressed = mutableSetOf<Int>()

    fun shouldConsumeKeyDown(keyCode: Int, eventTime: Long, repeatCount: Int, deviceName: String?): Boolean {
        if (deviceName != TOUCH_DEVICE) {
            noteTyping(keyCode, eventTime)
            return false
        }
        if (!isArrow(keyCode)) return false
        // A repeat follows the decision made for its press.
        if (repeatCount > 0) return keyCode in suppressed
        // The release of an earlier press may never have arrived. The new press owns its release.
        suppressed -= keyCode
        val last = lastTypingAt ?: return false
        if (eventTime - last >= holdMs) return false
        suppressed += keyCode
        return true
    }

    fun shouldConsumeKeyUp(keyCode: Int, eventTime: Long, deviceName: String?): Boolean {
        if (deviceName == TOUCH_DEVICE) return suppressed.remove(keyCode)
        noteTyping(keyCode, eventTime)
        return false
    }

    /** Starts a new field. Dropped presses stay known, so their releases are dropped too. */
    fun forgetTyping() {
        lastTypingAt = null
    }

    private fun noteTyping(keyCode: Int, eventTime: Long) {
        when (BounceKeyFilter.categoryFor(keyCode)) {
            BounceKeyFilter.Category.MODIFIER, BounceKeyFilter.Category.UNSUPPORTED -> Unit
            else -> lastTypingAt = eventTime
        }
    }

    private fun isArrow(keyCode: Int) =
        keyCode in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT

    companion object {
        const val TOUCH_DEVICE = "touch_kbd"
    }
}
