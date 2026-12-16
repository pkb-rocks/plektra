package rocks.pkb.plektra.inputmethod

import android.view.KeyCharacterMap
import android.view.KeyEvent
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import rocks.pkb.plektra.data.layout.StandardKeyboardLayout

/** Resolves standard PC positions before Android's per-device character map can swap them. */
internal class ExternalKeyboardInput {
    private data class Press(val device: Int, val scan: Int, val code: Int)
    private fun identity(event: KeyEvent) = Press(event.deviceId, event.scanCode, event.keyCode)
    private val consumed = mutableSetOf<Press>()
    private val accents = mutableMapOf<Int, Int>()

    fun clearAccents() = accents.clear()

    fun clearAccent(device: Int) {
        accents.remove(device)
    }

    fun reset() {
        consumed.clear()
        clearAccents()
    }

    fun disconnect(device: Int) {
        consumed.removeAll { it.device == device }
        accents.remove(device)
    }

    // Keep editor actions, suggestion rollback and configured Shift+Backspace in the IME.
    fun usesEditorAction(event: KeyEvent): Boolean =
        (event.keyCode == KeyEvent.KEYCODE_ENTER || event.keyCode == KeyEvent.KEYCODE_DEL) &&
            !event.isCtrlPressed && !event.isAltPressed && !event.isMetaPressed

    fun release(event: KeyEvent): Boolean = consumed.remove(identity(event))

    fun consumeKey(event: KeyEvent) {
        accents.remove(event.deviceId)
        consumed.add(identity(event))
    }

    // Resolve the unmodified legend first. Shift stays a modifier (e.g. redo on Shift+Cmd+Z).
    fun shortcutCode(event: KeyEvent, layoutName: String): Int? {
        if (event.scanCode == 0 || event.isAltPressed || event.isSymPressed || event.isFunctionPressed ||
            event.isCtrlPressed == event.isMetaPressed) return null
        val layout = StandardKeyboardLayout.forLayout(layoutName)
        val letter = PhysicalKeyPositionNormalizer.canonicalAlphabeticKeyCode(event.scanCode)
        val symbol = if (letter != null) {
            LayoutMappingRepository.getCharacter(letter, isShift = false)?.lowercaseChar()
        } else layout?.resolve(event.scanCode, false, false, false)?.singleOrNull()
        return when (symbol ?: return null) {
            in 'a'..'z' -> KeyEvent.KEYCODE_A + (symbol - 'a')
            '+' -> KeyEvent.KEYCODE_PLUS
            '-' -> KeyEvent.KEYCODE_MINUS
            '=' -> KeyEvent.KEYCODE_EQUALS
            ',' -> KeyEvent.KEYCODE_COMMA
            '.' -> KeyEvent.KEYCODE_PERIOD
            '/' -> KeyEvent.KEYCODE_SLASH
            ';' -> KeyEvent.KEYCODE_SEMICOLON
            '[' -> KeyEvent.KEYCODE_LEFT_BRACKET
            ']' -> KeyEvent.KEYCODE_RIGHT_BRACKET
            '\\' -> KeyEvent.KEYCODE_BACKSLASH
            else -> null
        }
    }

    fun editorEvent(event: KeyEvent, code: Int): KeyEvent =
        KeyEvent(event.downTime, event.eventTime, event.action, code,
            event.repeatCount, event.metaState, KeyCharacterMap.VIRTUAL_KEYBOARD, 0,
            KeyEvent.FLAG_SOFT_KEYBOARD or (event.flags and KeyEvent.FLAG_CANCELED), event.source)

    // An editor may take focus during a command. Finish both edges on its original connection.
    fun forwardShortcut(event: KeyEvent, code: Int, ownRelease: Boolean = true, send: (KeyEvent) -> Boolean): Boolean {
        val down = editorEvent(event, code)
        if (!send(down)) return false
        send(KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
        if (ownRelease) consumeKey(event) else clearAccent(event.deviceId)
        return true
    }

    fun resolveText(event: KeyEvent, layoutName: String): String? {
        val scan = event.scanCode
        val shift = event.isShiftPressed
        val caps = event.isCapsLockOn
        val layout = StandardKeyboardLayout.forLayout(layoutName)
        val altGr = event.metaState and KeyEvent.META_ALT_RIGHT_ON != 0 ||
            (layout?.usesOption == true && event.isAltPressed)
        if (scan == 57 && !(altGr && layout?.usesOption == true)) return " "
        val letter = PhysicalKeyPositionNormalizer.canonicalAlphabeticKeyCode(scan)
        if (letter != null && !altGr) {
            LayoutMappingRepository.getMapping(letter)?.let {
                return LayoutMappingRepository.resolveText(it, shift xor caps)
            }
        }
        val extra = layout?.resolve(scan, shift, caps, altGr)
        // An unassigned AltGr position must not leak a symbol from another Android layout.
        return if (altGr && layout != null && letter != null) extra.orEmpty() else extra
    }

    fun press(event: KeyEvent, layoutName: String, commit: (String) -> Boolean): Boolean {
        val device = event.deviceId
        val key = identity(event)
        if (event.repeatCount == 0) consumed.remove(key)
        else if (event.keyCode == KeyEvent.KEYCODE_DEL && key in consumed) return true
        if (KeyEvent.isModifierKey(event.keyCode) || event.keyCode == KeyEvent.KEYCODE_CAPS_LOCK ||
            event.keyCode == KeyEvent.KEYCODE_NUM_LOCK || event.keyCode == KeyEvent.KEYCODE_SCROLL_LOCK
        ) return false
        val shortcutAlt = event.metaState and KeyEvent.META_ALT_LEFT_ON != 0 ||
            (event.isAltPressed && event.metaState and KeyEvent.META_ALT_RIGHT_ON == 0)
        if (event.isCtrlPressed || event.isMetaPressed ||
            (shortcutAlt && layoutName != StandardKeyboardLayout.GERMAN_MAC)
        ) {
            accents.remove(device)
            return false
        }

        val mapped = resolveText(event, layoutName)
        val text: String
        val dead: Boolean
        if (mapped != null) {
            if (mapped.isEmpty()) {
                consumed.add(key)
                return true
            }
            text = mapped
            dead = StandardKeyboardLayout.forLayout(layoutName)?.isDead(event.scanCode, text) == true
        } else {
            // Missing scan code (e.g. injected input), numpad or non-printing key.
            val code = event.unicodeChar
            if (code == KeyCharacterMap.HEX_INPUT.code || code == KeyCharacterMap.PICKER_DIALOG_INPUT.code) {
                accents.remove(device)
                return false
            }
            if (Character.isISOControl(code)) {
                if (accents.remove(device) == null || event.keyCode != KeyEvent.KEYCODE_DEL) return false
                consumed.add(key)
                return true
            }
            dead = code and KeyCharacterMap.COMBINING_ACCENT != 0
            text = String(Character.toChars(code and KeyCharacterMap.COMBINING_ACCENT_MASK))
        }

        val accent = accents[device]
        if (dead) {
            if (event.repeatCount == 0) {
                val next = text.codePointAt(0)
                if (accent != null && !commit(String(Character.toChars(accent)))) return false
                if (accent == next) accents.remove(device) else accents[device] = next
            }
        } else {
            val output = if (accent == null) text else {
                val first = text.codePointAt(0)
                val combined = KeyCharacterMap.getDeadChar(accent, first)
                if (combined != 0) String(Character.toChars(combined)) + text.substring(Character.charCount(first))
                else String(Character.toChars(accent)) + text
            }
            accents.remove(device)
            if (!commit(output)) return false
        }
        consumed.add(key)
        return true
    }
}
