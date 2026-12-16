package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.view.InputDevice
import android.view.KeyEvent
import rocks.pkb.plektra.SettingsManager

private val KeyEvent.isMetaKey: Boolean
    get() = keyCode == KeyEvent.KEYCODE_META_LEFT || keyCode == KeyEvent.KEYCODE_META_RIGHT

/** Only an uninterrupted press on the same keyboard can become a standalone action. */
internal class MetaTapTracker {
    private val pending = mutableMapOf<Int, Int>()

    fun update(event: KeyEvent, arm: Boolean): Boolean {
        val id = event.deviceId
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount > 0 && pending[id] == event.keyCode) return false
                val otherHeld = pending.remove(id) != null
                if (arm && !otherHeld && event.repeatCount == 0 && event.isMetaKey &&
                    !event.isCtrlPressed && !event.isAltPressed && !event.isShiftPressed &&
                    !event.isSymPressed && !event.isFunctionPressed
                ) pending[id] = event.keyCode
            }
            KeyEvent.ACTION_UP -> if (event.isMetaKey) {
                return pending.remove(id) == event.keyCode && !event.isCanceled
            }
        }
        return false
    }

    fun removeDevice(id: Int) { pending.remove(id) }
    fun reset() = pending.clear()
}

internal fun KeyEvent.physicalKeyboard(): InputDevice? {
    if (deviceId < 0 || !isFromSource(InputDevice.SOURCE_KEYBOARD) ||
        flags and KeyEvent.FLAG_SOFT_KEYBOARD != 0
    ) return null
    return InputDevice.getDevice(deviceId)?.takeIf {
        !it.isVirtual && it.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
    }
}

/** Shared between the IME and the optional Android filter. Only the IME handles Option and SYM. */
internal class HardwareShortcutFilter(private val context: Context) {
    private data class Key(val device: Int, val scan: Int, val key: Int)
    private enum class Owner { LAUNCHER, EDITOR, CANCELLED }

    private val held = mutableMapOf<Key, Owner>()
    private val tap = MetaTapTracker()
    private val launcher by lazy { LauncherShortcutController(context) }

    fun dispatch(
        event: KeyEvent,
        inEditor: Boolean,
        standardKeyboard: Boolean = false,
        optionLayout: Boolean = false,
        allowLauncher: Boolean = true,
        edit: (KeyEvent) -> Boolean
    ): Boolean {
        if (event.action == KeyEvent.ACTION_UP) {
            val owned = held.remove(Key(event.deviceId, event.scanCode, event.keyCode))
            if (owned == Owner.EDITOR && event.isMetaKey && inEditor) edit(event)
            if (tap.update(event, false) && allowLauncher && owned == Owner.LAUNCHER &&
                SettingsManager.getQuickLauncherMetaTap(context)
            ) QuickLauncherOpener.open(context)
            return owned != null
        }
        if (event.action != KeyEvent.ACTION_DOWN) return false
        val candidate = event.isMetaKey || event.isMetaPressed ||
            (standardKeyboard && (event.isAltPressed || event.isSymPressed))
        if (!candidate && held.isEmpty()) return false
        val key = Key(event.deviceId, event.scanCode, event.keyCode)
        if (event.repeatCount > 0) {
            tap.update(event, false)
            return when (held[key]) {
                Owner.EDITOR -> { if (inEditor) edit(event); true }
                Owner.LAUNCHER, Owner.CANCELLED -> true
                null -> false
            }
        }
        held.remove(key)
        val device = if (candidate) event.physicalKeyboard() else null
        // The Clicks launcher button has its own assignment and tap tracker.
        val captureTap = allowLauncher && event.isMetaKey && device != null &&
            !(event.keyCode == KeyEvent.KEYCODE_META_LEFT && DeviceSpecific.isClicksPowerKeyboard(device)) &&
            SettingsManager.getQuickLauncherMetaTap(context)
        tap.update(event, captureTap)
        if (device == null) return false
        held[key] = when {
            captureTap -> Owner.LAUNCHER
            matchesLauncher(event, inEditor, standardKeyboard, optionLayout) -> {
                // Leave assigned chords to the IME when the service only owns editor commands.
                if (!allowLauncher) return false
                val code = event.keyCode
                if (SettingsManager.getLauncherShortcut(context, code) != null) {
                    launcher.handleLauncherShortcut(code)
                } else QuickLauncherOpener.open(context)
                // A failed launch must never paste, cut or type a symbol instead.
                Owner.LAUNCHER
            }
            inEditor && edit(event) -> Owner.EDITOR
            else -> return false
        }
        return true
    }

    private fun matchesLauncher(event: KeyEvent, inEditor: Boolean, standard: Boolean, option: Boolean): Boolean {
        val code = event.keyCode
        if (KeyEvent.isModifierKey(code) || event.isShiftPressed || event.isCtrlPressed ||
            event.isFunctionPressed
        ) return false
        val space = code == KeyEvent.KEYCODE_SPACE
        val enabled = when {
            event.isMetaPressed -> !event.isAltPressed && !event.isSymPressed &&
                SettingsManager.getQuickLauncherMetaShortcuts(context) &&
                (!inEditor || SettingsManager.getQuickLauncherMetaShortcutsInTextFields(context)) &&
                (!space || SettingsManager.getQuickLauncherMetaSpace(context))
            !standard -> false
            event.isAltPressed -> !event.isSymPressed &&
                (option || event.metaState and KeyEvent.META_ALT_RIGHT_ON == 0) &&
                SettingsManager.getQuickLauncherAltShortcutsOutsideTextFields(context) &&
                (!inEditor || (SettingsManager.getQuickLauncherAltShortcutsInTextFields(context) &&
                    (!space || SettingsManager.getQuickLauncherAltSpaceInTextFields(context))))
            event.isSymPressed -> SettingsManager.getPowerShortcutsEnabled(context) &&
                (!inEditor || SettingsManager.getQuickLauncherTextFieldShortcuts(context))
            else -> false
        }
        return enabled && ((space && event.isMetaPressed) || SettingsManager.getLauncherShortcut(context, code) != null)
    }

    fun endEditor() {
        tap.reset()
        held.entries.forEach { it.setValue(Owner.CANCELLED) }
    }

    fun removeDevice(id: Int) {
        tap.removeDevice(id)
        held.keys.removeAll { it.device == id }
    }

    fun reset() {
        tap.reset()
        held.clear()
    }
}
