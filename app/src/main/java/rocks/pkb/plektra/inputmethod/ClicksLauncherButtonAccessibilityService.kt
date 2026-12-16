package rocks.pkb.plektra.inputmethod

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo.FLAG_REQUEST_FILTER_KEY_EVENTS
import android.content.SharedPreferences
import android.hardware.input.InputManager
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import rocks.pkb.plektra.ClicksAccessibilityConsent
import rocks.pkb.plektra.ConsentPurpose
import rocks.pkb.plektra.MacAccessibilityConsent
import rocks.pkb.plektra.SettingsManager

/** One Android service, with independent opt-ins for Clicks remapping and Mac commands. */
class ClicksLauncherButtonAccessibilityService : AccessibilityService() {
    private val mapper = ClicksLauncherAccessibilityKeyMapper()

    private val filter = ClicksKeyFilter(
        mapper,
        forward = { ClicksAccessibilityKeyBridge.dispatch(it) },
        execute = { ClicksButtonDirectActionExecutor.execute(this, it) },
        cancel = { ClicksAccessibilityKeyBridge.cancel(it) }
    )
    private val commands by lazy { HardwareShortcutFilter(this) }
    private var clicksAllowed = false
    private var editingAllowed = false
    private var launcherAllowed = false
    private val editorClosed: () -> Unit = {
        filter.endEditor()
        commands.endEditor()
    }
    private val devices = object : InputManager.InputDeviceListener {
        override fun onInputDeviceRemoved(deviceId: Int) {
            filter.removeDevice(deviceId)
            commands.removeDevice(deviceId)
        }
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
    private val consentListener: (Boolean) -> Unit = { updateFilter() }

    private val shortcutsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null || key == SettingsManager.KEY_MAC_SHORTCUTS ||
            key.startsWith("quick_launcher_meta_")
        ) updateFilter()
    }

    override fun onServiceConnected() {
        SettingsManager.getPreferences(this).registerOnSharedPreferenceChangeListener(shortcutsListener)
        ClicksAccessibilityKeyBridge.onEditorClosed = editorClosed
        ClicksAccessibilityConsent.onChange = consentListener
        MacAccessibilityConsent.onChange = consentListener
        ConsentPurpose.LAUNCHER.onChange = consentListener
        updateFilter()
    }

    private fun updateFilter() {
        val clicks = ClicksAccessibilityConsent.granted(this)
        val editing = MacAccessibilityConsent.granted(this) && SettingsManager.macShortcutsEnabled(this)
        val launcher = ConsentPurpose.LAUNCHER.granted(this) &&
            (SettingsManager.getQuickLauncherMetaShortcuts(this) || SettingsManager.getQuickLauncherMetaTap(this))
        if (clicksAllowed && !clicks) filter.reset()
        if ((editingAllowed && !editing) || (launcherAllowed && !launcher)) commands.reset()
        clicksAllowed = clicks
        editingAllowed = editing
        launcherAllowed = launcher
        val granted = clicks || editing || launcher
        if (filtering && granted) return
        if (filtering) {
            getSystemService(InputManager::class.java)?.unregisterInputDeviceListener(devices)
            filtering = false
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
        if (event.device?.let(DeviceSpecific::isClicksPowerKeyboard) == true) {
            // Observe every key before accepting a chord so it cancels any pending Clicks tap.
            if (clicksAllowed && dispatchClicks(event)) return true
            if (!clicksAllowed && SettingsManager.getClicksMetaButtonMode(this) !=
                SettingsManager.ClicksPowerButtonMode.NATIVE
            ) return false
        }
        if (!editingAllowed && !launcherAllowed) return false
        return commands.dispatch(event, ClicksAccessibilityKeyBridge.hasActiveEditor(),
            allowLauncher = launcherAllowed) { editingAllowed && ClicksAccessibilityKeyBridge.dispatchMacCommand(it) }
    }

    private fun dispatchClicks(event: KeyEvent): Boolean {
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

    override fun onInterrupt() {
        filter.cancelHeld()
        commands.endEditor()
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        disconnect()
        return super.onUnbind(intent)
    }

    private fun disconnect() {
        SettingsManager.getPreferences(this).unregisterOnSharedPreferenceChangeListener(shortcutsListener)
        if (ClicksAccessibilityKeyBridge.onEditorClosed === editorClosed) {
            ClicksAccessibilityKeyBridge.onEditorClosed = null
        }
        commands.reset()
        if (ConsentPurpose.LAUNCHER.onChange === consentListener) ConsentPurpose.LAUNCHER.onChange = null
        if (MacAccessibilityConsent.onChange === consentListener) MacAccessibilityConsent.onChange = null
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
