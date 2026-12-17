package rocks.pkb.plektra.inputmethod

import android.content.Context
import rocks.pkb.plektra.SettingsManager

/**
 * Resolves AUTO software-keyboard behavior.
 * Uses the currently available hardware keyboards rather than a manually selected mapping profile.
 */
object SoftwareKeyboardAutoDetector {

    @Volatile
    private var systemInputViewDecision: Boolean? = null

    @Volatile
    private var suppressVirtualPresentationUntilInputHidden: Boolean = false

    fun updateSystemInputViewDecision(shouldShowInputView: Boolean) {
        systemInputViewDecision = shouldShowInputView
    }

    fun onInputDevicesChanged() {
        systemInputViewDecision = null
    }

    fun beginClosingInputForClicksDisconnect() {
        suppressVirtualPresentationUntilInputHidden = true
    }

    fun onInputWindowHidden() {
        suppressVirtualPresentationUntilInputHidden = false
    }

    fun resolve(context: Context): SettingsManager.SoftwareKeyboardMode {
        if (suppressVirtualPresentationUntilInputHidden) {
            return SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE
        }
        // Android may request an input view for our compact hardware controls as well.
        // That request must not select the full virtual keyboard when hardware is available.
        if (DeviceSpecific.hasConnectedHardwareKeyboard()) {
            return SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE
        }
        return if (systemInputViewDecision != false) {
            SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL
        } else {
            SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE
        }
    }
}
