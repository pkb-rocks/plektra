package rocks.pkb.plektra.inputmethod

import android.os.SystemClock
import android.view.KeyEvent
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.data.layout.StandardKeyboardLayout

/** Editor shortcuts only. Android still handles unrelated chords and all Ctrl shortcuts. */
internal object MacKeyboardShortcuts {
    private const val CTRL = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
    private const val SHIFT = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON

    // Limit forwarding to editor commands. System navigation and explicit
    // launcher bindings retain their normal routing.
    fun nativeEditorKey(code: Int): Boolean = when (code) {
        KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_C, KeyEvent.KEYCODE_X, KeyEvent.KEYCODE_V,
        KeyEvent.KEYCODE_Z, KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_K, KeyEvent.KEYCODE_COMMA,
        KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_DPAD_LEFT,
        KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_DEL,
        KeyEvent.KEYCODE_SLASH, KeyEvent.KEYCODE_0, KeyEvent.KEYCODE_PLUS, KeyEvent.KEYCODE_MINUS,
        KeyEvent.KEYCODE_EQUALS, KeyEvent.KEYCODE_NUMPAD_0, KeyEvent.KEYCODE_NUMPAD_ADD,
        KeyEvent.KEYCODE_NUMPAD_SUBTRACT -> true
        else -> false
    }

    fun handle(event: KeyEvent, layout: String, editor: InputConnection): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.isCtrlPressed || event.isSymPressed ||
            event.isMetaPressed == event.isAltPressed
        ) return false
        val command = event.isMetaPressed
        val shift = event.isShiftPressed
        val selection = if (shift) SHIFT else 0
        val key = event.keyCode
        when (key) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                if (command) {
                    send(editor, if (key == KeyEvent.KEYCODE_DPAD_LEFT) KeyEvent.KEYCODE_MOVE_HOME
                        else KeyEvent.KEYCODE_MOVE_END, selection)
                } else send(editor, key, CTRL or selection)
            }
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN -> {
                val up = key == KeyEvent.KEYCODE_DPAD_UP
                if (command) {
                    send(editor, if (up) KeyEvent.KEYCODE_MOVE_HOME else KeyEvent.KEYCODE_MOVE_END, CTRL or selection)
                } else moveParagraph(editor, up, shift)
            }
            KeyEvent.KEYCODE_DEL -> {
                if (shift) return false
                if (command) deleteToLineStart(editor) else send(editor, key, CTRL)
            }
            else -> {
                if (!command) return false
                // The Z legend is at the US Y position on German keyboards.
                val undo = when {
                    event.scanCode == 0 -> key == KeyEvent.KEYCODE_Z
                    StandardKeyboardLayout.isQwertz(layout) -> event.scanCode == 21
                    else -> event.scanCode == 44
                }
                val id = when {
                    undo -> if (shift) android.R.id.redo else android.R.id.undo
                    shift -> return false
                    key == KeyEvent.KEYCODE_A -> android.R.id.selectAll
                    key == KeyEvent.KEYCODE_C -> android.R.id.copy
                    key == KeyEvent.KEYCODE_V -> android.R.id.paste
                    key == KeyEvent.KEYCODE_X -> android.R.id.cut
                    else -> return false
                }
                if (event.repeatCount == 0) editor.performContextMenuAction(id)
            }
        }
        return true
    }

    private fun send(editor: InputConnection, key: Int, meta: Int) {
        val time = SystemClock.uptimeMillis()
        editor.sendKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_DOWN, key, 0, meta))
        editor.sendKeyEvent(KeyEvent(time, time, KeyEvent.ACTION_UP, key, 0, meta))
    }

    private fun moveParagraph(editor: InputConnection, up: Boolean, extend: Boolean) {
        val snapshot = editor.getExtractedText(ExtractedTextRequest(), 0) ?: return
        val text = snapshot.text ?: return
        val cursor = snapshot.selectionEnd
        if (cursor !in 0..text.length || snapshot.selectionStart !in 0..text.length) return
        val position = if (up) {
            val before = if (cursor > 0 && text[cursor - 1] == '\n') cursor - 1 else cursor
            text.lastIndexOf('\n', before - 1) + 1
        } else {
            val after = if (cursor < text.length && text[cursor] == '\n') cursor + 1 else cursor
            text.indexOf('\n', after).takeIf { it >= 0 } ?: text.length
        }
        val anchor = if (extend) snapshot.selectionStart else position
        editor.setSelection(snapshot.startOffset + anchor, snapshot.startOffset + position)
    }

    private fun deleteToLineStart(editor: InputConnection) {
        if (!editor.getSelectedText(0).isNullOrEmpty()) {
            editor.commitText("", 1)
            return
        }
        val before = editor.getTextBeforeCursor(8192, 0) ?: return
        val length = before.length - before.lastIndexOf('\n') - 1
        if (length > 0) editor.deleteSurroundingText(length, 0)
    }
}
