package rocks.pkb.plektra.inputmethod

import android.text.Editable
import android.text.Selection
import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.data.mappings.KeyMappingLoader

/** One owner across both IME surfaces. Returning to the host keeps the open panel's draft. */
internal class PanelInput {
    private var opened: PanelEditor? = null
    var active: PanelEditor? = null
        private set
    val isOpen get() = opened != null
    var generation = 0L
        private set
    var navigation: (Int) -> String? = { null }
    var onFocusChanged: ((focused: Boolean, sameDraft: Boolean) -> Unit)? = null

    fun focus(editor: PanelEditor) {
        if (opened !== editor) close()
        if (active === editor) return
        val resuming = opened === editor
        opened = editor
        active = editor
        generation++
        editor.focusChanged(true)
        onFocusChanged?.invoke(true, resuming)
    }

    fun release() {
        val previous = active ?: return
        active = null
        generation++
        previous.focusChanged(false)
        onFocusChanged?.invoke(false, opened === previous)
    }

    fun detach(editor: PanelEditor) {
        if (opened !== editor) return
        opened = null
        release()
    }

    fun close() {
        val editor = opened ?: return
        detach(editor)
        editor.onClose()
    }
}

/** A local editing session. Only the field's context menu decides which clipboard data may enter. */
internal class PanelEditor(
    private val field: PanelEditText,
    private val available: () -> Boolean,
    private val onFocus: (Boolean) -> Unit = {},
    private val onEnter: (Boolean) -> Unit,
    private val onEscape: () -> Unit,
    val onClose: () -> Unit
) {
    var input = PanelInput()
        set(value) {
            if (field === value) return
            field.detach(this)
            field = value
        }
    private var selectedAll = false
    val active get() = input.active === this && available()

    init {
        field.onActivate = ::focus
        field.setOnClickListener { focus() }
    }

    fun focus() {
        selectedAll = false
        if (available()) input.focus(this)
    }

    fun detach() = input.detach(this)

    fun focusChanged(focused: Boolean) {
        selectedAll = false
        TextSelectionHelper.clearSelectionAnchor()
        field.capture(focused)
        onFocus(focused)
    }

    private fun replace(text: String, delete: Int = 0): Boolean {
        if (!active) return false
        val content = field.editableText
        var start = minOf(field.selectionStart, field.selectionEnd).takeIf { it >= 0 } ?: content.length
        var end = maxOf(field.selectionStart, field.selectionEnd).coerceAtLeast(start)
        if (start == end && selectedAll) {
            start = 0
            end = content.length
        }
        selectedAll = false
        if (start == end) {
            if (delete < 0 && start > 0) start = Character.offsetByCodePoints(content, start, -1)
            if (delete > 0 && end < content.length) end = Character.offsetByCodePoints(content, end, 1)
        }
        content.replace(start, end, text)
        val cursor = (start + text.length).coerceAtMost(content.length)
        field.setSelection(cursor)
        field.bringPointIntoView(cursor)
        return true
    }

    fun insert(text: String) = if (text.isEmpty()) active else replace(text)
    fun backspace() = replace("", -1)

    fun menu(id: Int): Boolean {
        if (!active) return false
        if (id == android.R.id.selectAll) {
            Selection.selectAll(field.editableText)
            // A focus pass during a panel move can collapse Android's selection before typing.
            selectedAll = true
            return true
        }
        if ((id == android.R.id.copy || id == android.R.id.cut) && !field.hasSelection()) return true
        selectedAll = false
        return field.onTextContextMenuItem(id)
    }

    private fun move(code: Int, extend: Boolean) {
        selectedAll = false
        val text = field.editableText
        val layout = field.layout
        val at = field.selectionEnd.coerceAtLeast(0)
        val line = layout?.getLineForOffset(at) ?: 0
        val dest = when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT -> when {
                !extend && field.hasSelection() -> minOf(at, field.selectionStart)
                layout != null -> layout.getOffsetToLeftOf(at)
                at > 0 -> Character.offsetByCodePoints(text, at, -1)
                else -> at
            }
            KeyEvent.KEYCODE_DPAD_RIGHT -> when {
                !extend && field.hasSelection() -> maxOf(at, field.selectionStart)
                layout != null -> layout.getOffsetToRightOf(at)
                at < text.length -> Character.offsetByCodePoints(text, at, 1)
                else -> at
            }
            KeyEvent.KEYCODE_DPAD_UP -> if (layout != null && line > 0)
                layout.getOffsetForHorizontal(line - 1, layout.getPrimaryHorizontal(at)) else 0
            KeyEvent.KEYCODE_DPAD_DOWN -> if (layout != null && line + 1 < layout.lineCount)
                layout.getOffsetForHorizontal(line + 1, layout.getPrimaryHorizontal(at)) else text.length
            KeyEvent.KEYCODE_MOVE_HOME -> layout?.getLineStart(line) ?: 0
            KeyEvent.KEYCODE_MOVE_END -> layout?.getLineVisibleEnd(line) ?: text.length
            KeyEvent.KEYCODE_PAGE_UP -> 0
            else -> text.length
        }
        if (extend) Selection.extendSelection(text, dest) else field.setSelection(dest)
        field.bringPointIntoView(dest)
    }

    private fun shortcut(code: Int, shift: Boolean, physical: Boolean) {
        val local = connection() ?: return
        val mapping = if (physical) null else input.navigation(code)
        // Only editing commands can run here. In particular a command for a different surface
        // must never execute against the host just because the field declined a shortcut.
        when (mapping) {
            "expand_selection_left" -> move(KeyEvent.KEYCODE_DPAD_LEFT, true)
            "expand_selection_right" -> move(KeyEvent.KEYCODE_DPAD_RIGHT, true)
            "expand_selection_word_left" -> TextSelectionHelper.expandSelectionWordLeft(local)
            "expand_selection_word_right" -> TextSelectionHelper.expandSelectionWordRight(local)
            "move_word_left" -> word(local, left = true, shift)
            "move_word_right" -> word(local, left = false, shift)
            "page_start" -> move(KeyEvent.KEYCODE_PAGE_UP, shift)
            "page_end" -> move(KeyEvent.KEYCODE_PAGE_DOWN, shift)
            "DPAD_LEFT", "DPAD_RIGHT", "DPAD_UP", "DPAD_DOWN", "PAGE_UP", "PAGE_DOWN",
            "MOVE_HOME", "MOVE_END" -> KeyMappingLoader.ctrlTargetKeycode(mapping)?.let { move(it, shift) }
            "ESCAPE" -> onEscape()
            "FORWARD_DEL" -> replace("", 1)
            else -> when (code) {
                KeyEvent.KEYCODE_A -> menu(android.R.id.selectAll)
                KeyEvent.KEYCODE_C -> menu(android.R.id.copy)
                KeyEvent.KEYCODE_X -> menu(android.R.id.cut)
                KeyEvent.KEYCODE_V -> menu(android.R.id.paste)
                KeyEvent.KEYCODE_Z -> menu(if (shift) android.R.id.redo else android.R.id.undo)
                KeyEvent.KEYCODE_Y -> menu(android.R.id.redo)
                KeyEvent.KEYCODE_DPAD_LEFT -> word(local, left = true, shift)
                KeyEvent.KEYCODE_DPAD_RIGHT -> word(local, left = false, shift)
                KeyEvent.KEYCODE_MOVE_HOME -> move(KeyEvent.KEYCODE_PAGE_UP, shift)
                KeyEvent.KEYCODE_MOVE_END -> move(KeyEvent.KEYCODE_PAGE_DOWN, shift)
                KeyEvent.KEYCODE_DEL -> if (field.hasSelection()) backspace() else TextSelectionHelper.deleteLastWord(local)
            }
        }
    }

    private fun word(local: InputConnection, left: Boolean, extend: Boolean) = when {
        left && extend -> TextSelectionHelper.expandSelectionWordLeft(local)
        left -> TextSelectionHelper.moveCursorWordLeft(local)
        extend -> TextSelectionHelper.expandSelectionWordRight(local)
        else -> TextSelectionHelper.moveCursorWordRight(local)
    }

    fun keyDown(
        event: KeyEvent,
        ctrl: Boolean = event.isCtrlPressed || event.isMetaPressed,
        shift: Boolean = event.isShiftPressed,
        resolve: ((KeyEvent) -> String?)? = null
    ): Boolean {
        if (!active) return false
        val code = event.keyCode
        when {
            code == KeyEvent.KEYCODE_ESCAPE -> onEscape()
            code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER -> onEnter(ctrl)
            ctrl -> shortcut(code, shift, event.isCtrlPressed || event.isMetaPressed)
            code == KeyEvent.KEYCODE_DEL -> backspace()
            code == KeyEvent.KEYCODE_FORWARD_DEL -> replace("", 1)
            code == KeyEvent.KEYCODE_SPACE -> insert(" ")
            code in KeyEvent.KEYCODE_DPAD_UP..KeyEvent.KEYCODE_DPAD_RIGHT ||
                code == KeyEvent.KEYCODE_MOVE_HOME || code == KeyEvent.KEYCODE_MOVE_END ||
                code == KeyEvent.KEYCODE_PAGE_UP || code == KeyEvent.KEYCODE_PAGE_DOWN -> move(code, shift)
            else -> {
                val text = resolve?.invoke(event) ?: event.unicodeChar
                    .takeIf { it > 0 && !Character.isISOControl(it) }?.let { String(Character.toChars(it)) }
                if (!text.isNullOrEmpty()) insert(text)
            }
        }
        return true
    }

    /** Old connections must stay inert even when the same field regains focus. */
    fun connection(): InputConnection? {
        if (!active) return null
        val owner = input
        val token = owner.generation
        return object : BaseInputConnection(field, true) {
            private fun live() = input === owner && owner.generation == token && active
            override fun getEditable(): Editable? = if (live()) field.editableText else null
            override fun getExtractedText(request: ExtractedTextRequest?, flags: Int): ExtractedText? {
                if (!live()) return null
                return ExtractedText().apply {
                    text = field.editableText.toString()
                    selectionStart = field.selectionStart
                    selectionEnd = field.selectionEnd
                }
            }

            override fun setSelection(start: Int, end: Int): Boolean {
                if (!live()) return false
                selectedAll = false
                return super.setSelection(start, end).also {
                    if (it && field.selectionEnd >= 0) field.bringPointIntoView(field.selectionEnd)
                }
            }

            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (!live()) return false
                selectedAll = false
                return super.commitText(text, newCursorPosition)
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean =
                live() && (event.action != KeyEvent.ACTION_DOWN || keyDown(event))
            override fun performContextMenuAction(id: Int) = live() && menu(id)
            override fun performEditorAction(actionCode: Int): Boolean {
                if (!live()) return false
                onEnter(false)
                return true
            }
        }
    }
}
