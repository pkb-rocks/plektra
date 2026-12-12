package rocks.pkb.plektra.inputmethod

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
import android.hardware.input.InputManager
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import rocks.pkb.plektra.ClicksAccessibilityConsent
import rocks.pkb.plektra.SettingsManager

/**
 * Filters mapped buttons and their chords on a recognized Clicks Power Keyboard.
 *
 * Android handles Left Meta before an input method receives it. This service is therefore optional
 * and remains inert for other keyboards, unrelated keys, and native button assignments.
 */
class ClicksLauncherButtonAccessibilityService : AccessibilityService() {
    private val mapper = ClicksLauncherAccessibilityKeyMapper()

    private val filter = ClicksKeyFilter(
        mapper,
        forward = { ClicksAccessibilityKeyBridge.dispatch(it) },
        execute = { ClicksButtonDirectActionExecutor.execute(this, it) },
        cancel = { ClicksAccessibilityKeyBridge.cancel(it) }
    )
    private val editorClosed: () -> Unit = { filter.endEditor() }
    private val devices = object : InputManager.InputDeviceListener {
        override fun onInputDeviceRemoved(deviceId: Int) = filter.removeDevice(deviceId)
        override fun onInputDeviceAdded(deviceId: Int) = Unit
        override fun onInputDeviceChanged(deviceId: Int) {
            if (filter.hasHeldKeys(deviceId) &&
                android.view.InputDevice.getDevice(deviceId)?.let(DeviceSpecific::isClicksPowerKeyboard) != true
            ) {
                filter.removeDevice(deviceId)
            }
        }
    }
    private var filtering = false
    private val consentListener: (Boolean) -> Unit = ::updateFilter

    override fun onServiceConnected() {
        ClicksAccessibilityKeyBridge.onEditorClosed = editorClosed
        ClicksAccessibilityConsent.onChange = consentListener
        updateFilter(ClicksAccessibilityConsent.granted(this))
    }

    private fun updateFilter(granted: Boolean) {
        if (filtering && granted) return
        if (filtering) {
            getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(devices)
            filtering = false
            filter.reset()
        }
        val info = serviceInfo ?: return
        info.flags = if (granted) {
            info.flags or FLAG_REQUEST_FILTER_KEY_EVENTS
        } else {
            info.flags and FLAG_REQUEST_FILTER_KEY_EVENTS.inv()
        }
        serviceInfo = info
        filtering = granted
        if (granted) getSystemService(InputManager::class.java)?.registerInputDeviceListener(devices, null)
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        if (!filtering) return false
        if (event.device?.let(DeviceSpecific::isClicksPowerKeyboard) != true) return false
        val result = mapper.map(
            event = event,
            isClicksPowerKeyboard = true,
            redButtonMode = SettingsManager.getClicksButtonMode(this),
            launcherButtonMode = SettingsManager.getClicksMetaButtonMode(this),
            altButtonMode = SettingsManager.getClicksAltButtonMode(this),
            microphoneButtonMode = SettingsManager.getClicksMicrophoneButtonMode(this)
        )
        return filter.dispatch(event, result)
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) = Unit

    override fun onInterrupt() = filter.cancelHeld()

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    private fun disconnect() {
        if (ClicksAccessibilityKeyBridge.onEditorClosed === editorClosed) {
            ClicksAccessibilityKeyBridge.onEditorClosed = null
        }
        if (ClicksAccessibilityConsent.onChange === consentListener) {
            ClicksAccessibilityConsent.onChange = null
        }
        if (filtering) {
            filtering = false
            getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(devices)
            filter.reset()
        }
    }

    override fun onDestroy() {
        disconnect()
        super.onDestroy()
    }
}
