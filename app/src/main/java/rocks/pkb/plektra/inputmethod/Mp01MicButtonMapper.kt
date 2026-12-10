package rocks.pkb.plektra.inputmethod

import android.view.KeyEvent
import rocks.pkb.plektra.SettingsManager.Mp01MicButtonMode

/** Turns the Minimal Phone microphone key into a held modifier when it is rebound. */
internal class Mp01MicButtonMapper {
    private var heldMode: Mp01MicButtonMode? = null
    private var rawPress = false

    fun map(
        keyCode: Int,
        event: KeyEvent?,
        isMp01: Boolean,
        mode: Mp01MicButtonMode,
        altActive: Boolean = false
    ): DeviceSpecific.RemappedHardwareEvent {
        if (!isMp01) {
            heldMode = null
            rawPress = false
            return DeviceSpecific.RemappedHardwareEvent(keyCode, event)
        }
        if (keyCode != KEYCODE_MIC) {
            val held = heldMode ?: return DeviceSpecific.RemappedHardwareEvent(keyCode, event)
            return DeviceSpecific.RemappedHardwareEvent(
                keyCode,
                event?.withKeyCodeAndMetaState(keyCode, event.metaState or metaMask(held))
            )
        }

        val isUp = event?.action == KeyEvent.ACTION_UP
        if (!isUp && (event?.repeatCount ?: 0) == 0) {
            rawPress = altActive && mode != Mp01MicButtonMode.ALT
        }
        if (rawPress) {
            heldMode = null
            if (isUp) rawPress = false
            return DeviceSpecific.RemappedHardwareEvent(keyCode, event)
        }
        val activeMode = if (isUp) heldMode ?: mode else mode
        if (isUp) {
            heldMode = null
        } else {
            heldMode = activeMode.takeIf { it != Mp01MicButtonMode.SPEECH }
        }
        val targetKeyCode = targetKeyCode(activeMode)
            ?: return DeviceSpecific.RemappedHardwareEvent(keyCode, event)
        val metaState = (event?.metaState ?: 0).let {
            if (isUp) it else it or metaMask(activeMode)
        }
        return DeviceSpecific.RemappedHardwareEvent(
            targetKeyCode,
            event?.withKeyCodeAndMetaState(targetKeyCode, metaState)
        )
    }

    fun reset() {
        heldMode = null
        rawPress = false
    }

    companion object {
        const val KEYCODE_MIC = 667

        fun targetKeyCode(mode: Mp01MicButtonMode): Int? = when (mode) {
            Mp01MicButtonMode.SPEECH -> null
            Mp01MicButtonMode.SHIFT -> KeyEvent.KEYCODE_SHIFT_LEFT
            Mp01MicButtonMode.CTRL -> KeyEvent.KEYCODE_CTRL_LEFT
            Mp01MicButtonMode.ALT -> KeyEvent.KEYCODE_ALT_LEFT
            Mp01MicButtonMode.SYM -> KeyEvent.KEYCODE_SYM
        }

        private fun metaMask(mode: Mp01MicButtonMode): Int = when (mode) {
            Mp01MicButtonMode.SPEECH -> 0
            Mp01MicButtonMode.SHIFT -> KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
            Mp01MicButtonMode.CTRL -> KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
            Mp01MicButtonMode.ALT -> KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            Mp01MicButtonMode.SYM -> KeyEvent.META_SYM_ON
        }
    }
}
