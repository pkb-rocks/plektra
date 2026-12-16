package rocks.pkb.plektra.inputmethod

import android.view.KeyEvent
import rocks.pkb.plektra.SettingsManager

/** Shared state machine for Clicks button identity, held modifiers, and direct-action debounce. */
internal class ClicksButtonMappingCore {
    enum class SourceButton { RED_CLICKS, LAUNCHER_META, KEYBOARD_SENTINEL, MICROPHONE_SENTINEL }

    data class Modes(
        val redClicks: SettingsManager.ClicksPowerButtonMode,
        val launcher: SettingsManager.ClicksPowerButtonMode,
        val keyboard: SettingsManager.ClicksPowerButtonMode,
        val microphone: SettingsManager.ClicksPowerButtonMode
    )

    data class Evaluation(
        val source: SourceButton?,
        val sourceMode: SettingsManager.ClicksPowerButtonMode?,
        val activeModes: Map<SourceButton, SettingsManager.ClicksPowerButtonMode>,
        val directAction: ClicksButtonDirectAction?
    ) {
        private fun SettingsManager.ClicksPowerButtonMode.replacesMeta() =
            this != SettingsManager.ClicksPowerButtonMode.NATIVE &&
                this != SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER

        fun needsForwarding(): Boolean = activeModes.any { (source, mode) ->
            (source == SourceButton.LAUNCHER_META && mode.replacesMeta()) ||
                mode == SettingsManager.ClicksPowerButtonMode.ALT ||
                mode == SettingsManager.ClicksPowerButtonMode.SYM
        }

        fun remapMetaState(original: Int): Int {
            var result = original
            if (activeModes[SourceButton.LAUNCHER_META]?.replacesMeta() == true) {
                result = result and KeyEvent.META_META_MASK.inv()
            }
            if (activeModes.values.any { it == SettingsManager.ClicksPowerButtonMode.ALT }) {
                result = result or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            }
            if (activeModes.values.any { it == SettingsManager.ClicksPowerButtonMode.SYM }) {
                result = result or KeyEvent.META_SYM_ON
            }
            return KeyEvent.normalizeMetaState(result)
        }
    }

    private val activeModesByDevice =
        mutableMapOf<Int, MutableMap<SourceButton, SettingsManager.ClicksPowerButtonMode>>()
    private val launcherTap = MetaTapTracker()
    private val lastDirectActionTimes = mutableMapOf<Pair<Int, SourceButton>, Long>()

    fun evaluate(event: KeyEvent, modes: Modes): Evaluation {
        val source = sourceButton(event.keyCode)
        val deviceModes = activeModesByDevice[event.deviceId]
            ?: if (source != null) {
                mutableMapOf<SourceButton, SettingsManager.ClicksPowerButtonMode>().also {
                    activeModesByDevice[event.deviceId] = it
                }
            } else {
                mutableMapOf()
            }
        val configuredMode = when (source) {
            SourceButton.RED_CLICKS -> modes.redClicks
            SourceButton.LAUNCHER_META -> modes.launcher
            SourceButton.KEYBOARD_SENTINEL -> modes.keyboard
            SourceButton.MICROPHONE_SENTINEL -> modes.microphone
            null -> null
        }
        val sourceMode = source?.let {
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                    requireNotNull(configuredMode).also { mode -> deviceModes[it] = mode }
                } else deviceModes[it] ?: SettingsManager.ClicksPowerButtonMode.NATIVE
                KeyEvent.ACTION_UP -> deviceModes[it] ?: SettingsManager.ClicksPowerButtonMode.NATIVE
                else -> configuredMode
            }
        }
        val activeModes = deviceModes.toMap()
        val deferred = source == SourceButton.LAUNCHER_META &&
            sourceMode == SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER
        val tapped = launcherTap.update(event, deferred)
        val directAction = sourceMode?.directActionOrNull()
            ?.takeIf { if (deferred) tapped else event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0 }
            ?.takeUnless {
                val actionKey = event.deviceId to requireNotNull(source)
                val previous = lastDirectActionTimes[actionKey]
                val bounced = previous != null && event.eventTime >= previous &&
                    event.eventTime - previous < DIRECT_ACTION_DEBOUNCE_MS
                if (!bounced) lastDirectActionTimes[actionKey] = event.eventTime
                bounced
            }
        if (source != null && event.action == KeyEvent.ACTION_UP) removeActiveMode(event.deviceId, source)
        return Evaluation(source, sourceMode, activeModes, directAction)
    }

    fun isHeld(mode: SettingsManager.ClicksPowerButtonMode): Boolean =
        activeModesByDevice.values.any { mode in it.values }

    fun heldModes(deviceId: Int): Set<SettingsManager.ClicksPowerButtonMode> =
        activeModesByDevice[deviceId]?.values?.toSet().orEmpty()

    fun resetDevice(deviceId: Int) {
        launcherTap.removeDevice(deviceId)
        activeModesByDevice.remove(deviceId)
        lastDirectActionTimes.keys.removeAll { it.first == deviceId }
    }

    fun reset() {
        launcherTap.reset()
        activeModesByDevice.clear()
        lastDirectActionTimes.clear()
    }

    private fun removeActiveMode(deviceId: Int, source: SourceButton) {
        val modes = activeModesByDevice[deviceId] ?: return
        modes.remove(source)
        if (modes.isEmpty()) activeModesByDevice.remove(deviceId)
    }

    private fun sourceButton(keyCode: Int): SourceButton? = when (keyCode) {
        KeyEvent.KEYCODE_TAB -> SourceButton.RED_CLICKS
        KeyEvent.KEYCODE_META_LEFT -> SourceButton.LAUNCHER_META
        KeyEvent.KEYCODE_F12 -> SourceButton.KEYBOARD_SENTINEL
        KeyEvent.KEYCODE_F11 -> SourceButton.MICROPHONE_SENTINEL
        else -> null
    }

    private companion object {
        const val DIRECT_ACTION_DEBOUNCE_MS = 350L
    }
}

internal fun ClicksButtonMappingCore.Modes.targetKeyCode(
    sourceMode: SettingsManager.ClicksPowerButtonMode?,
    originalKeyCode: Int
): Int = when (sourceMode) {
    SettingsManager.ClicksPowerButtonMode.ALT -> KeyEvent.KEYCODE_ALT_LEFT
    SettingsManager.ClicksPowerButtonMode.TAB -> KeyEvent.KEYCODE_TAB
    SettingsManager.ClicksPowerButtonMode.SYM -> KeyEvent.KEYCODE_SYM
    else -> originalKeyCode
}

internal fun KeyEvent.withKeyCodeAndMetaState(keyCode: Int, metaState: Int): KeyEvent {
    val normalizedMetaState = KeyEvent.normalizeMetaState(metaState)
    if (this.keyCode == keyCode && this.metaState == normalizedMetaState) return this
    return KeyEvent(
        downTime,
        eventTime,
        action,
        keyCode,
        repeatCount,
        normalizedMetaState,
        deviceId,
        scanCode,
        flags,
        source
    )
}
