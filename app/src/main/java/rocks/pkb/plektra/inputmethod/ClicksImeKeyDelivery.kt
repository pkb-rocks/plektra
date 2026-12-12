package rocks.pkb.plektra.inputmethod

import android.view.KeyEvent
import android.view.inputmethod.InputConnection

/** Keep an accepted key pair on the same route. Never send an orphan up to another editor. */
internal class ClicksImeKeyDelivery {
    private class Press(val editor: InputConnection, val sentToEditor: Boolean, val down: KeyEvent)
    private val held = mutableMapOf<Pair<Int, Int>, Press>()

    fun dispatch(
        event: KeyEvent,
        editor: InputConnection,
        normalizedDown: KeyEvent = event,
        handle: (KeyEvent) -> Boolean
    ): Boolean {
        val key = event.deviceId to event.keyCode
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            if (key in held) return false
            val handled = handle(event)
            if (!handled && !editor.sendKeyEvent(event)) return false
            held[key] = Press(editor, !handled, KeyEvent(normalizedDown))
            return true
        }
        val press = held[key] ?: return false
        if (event.action != KeyEvent.ACTION_UP && event.action != KeyEvent.ACTION_DOWN) return false
        if (event.isCanceled || editor !== press.editor) return false
        val handled = handle(event)
        // The IME may update modifier state but return false on release. Only an editor that
        // received the down should receive that up. Never repeat the original down on failure.
        if (press.sentToEditor && !editor.sendKeyEvent(event)) return false
        if (event.action == KeyEvent.ACTION_UP) held.remove(key)
        return press.sentToEditor || handled || event.action == KeyEvent.ACTION_UP
    }

    fun isHeld(code: Int): Boolean = held.keys.any { it.second == code }

    fun cancel(deviceId: Int?, release: (KeyEvent) -> Unit) {
        val cancelled = held.filterKeys { deviceId == null || it.first == deviceId }
        held.keys.removeAll(cancelled.keys)
        for ((key, press) in cancelled) {
            val (device, code) = key
            if (press.sentToEditor) press.editor.sendKeyEvent(
                KeyEvent(press.down.downTime, android.os.SystemClock.uptimeMillis(), KeyEvent.ACTION_UP,
                    code, 0, 0, device, 0, KeyEvent.FLAG_CANCELED, android.view.InputDevice.SOURCE_KEYBOARD)
            )
            release(press.down)
        }
    }
}
