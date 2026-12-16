package rocks.pkb.plektra.inputmethod

import android.view.KeyEvent

/** Only accepted mapped downs own their repeats and releases. No native key history is retained. */
internal class ClicksKeyFilter(
    private val mapper: ClicksLauncherAccessibilityKeyMapper,
    private val forward: (KeyEvent) -> Boolean,
    private val execute: (ClicksButtonDirectAction) -> Boolean,
    private val cancel: (Int?) -> Unit
) {
    // Null means a direct action or a cancelled press whose release must not reach a new editor.
    private val held = mutableMapOf<Pair<Int, Int>, Int?>()

    fun dispatch(event: KeyEvent, result: ClicksLauncherAccessibilityKeyMapper.Result): Boolean {
        val key = event.deviceId to event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            held.remove(key)
            if (!result.consume) return false
            val accepted = result.directAction?.let(execute) ?: result.forwardedEvent?.let(forward) ?: true
            if (!accepted) {
                abort(event.deviceId)
                return false
            }
            held[key] = result.forwardedEvent?.keyCode
            return true
        }
        if (event.action != KeyEvent.ACTION_UP && event.action != KeyEvent.ACTION_DOWN) return false
        if (key !in held) return false
        val code = held[key]
        if (event.action == KeyEvent.ACTION_UP) held.remove(key)
        if (event.action == KeyEvent.ACTION_UP && !event.isCanceled) result.directAction?.let(execute)
        if (code != null) {
            // The mapped modifier may have been released before the other key of its chord.
            val mapped = result.forwardedEvent ?: event.withKeyCodeAndMetaState(code, event.metaState)
            if (event.isCanceled || !forward(mapped)) abort(event.deviceId)
        }
        return true
    }

    private fun abort(deviceId: Int) {
        mapper.resetDevice(deviceId)
        held.entries.filter { it.key.first == deviceId }.forEach { it.setValue(null) }
        cancel(deviceId)
    }

    fun endEditor() {
        mapper.reset()
        held.entries.forEach { it.setValue(null) }
    }

    fun cancelHeld() {
        endEditor()
        cancel(null)
    }

    fun hasHeldKeys(deviceId: Int): Boolean = held.keys.any { it.first == deviceId }

    fun removeDevice(deviceId: Int) {
        mapper.resetDevice(deviceId)
        held.keys.removeAll { it.first == deviceId }
        cancel(deviceId)
    }

    fun reset() {
        held.clear()
        mapper.reset()
        cancel(null)
    }
}
