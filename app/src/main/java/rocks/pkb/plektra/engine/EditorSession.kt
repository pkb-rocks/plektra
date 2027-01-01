package rocks.pkb.plektra.engine

import rocks.pkb.plektra.core.performMappedContextAction
import android.view.KeyEvent
import android.view.inputmethod.InputConnection

/**
 * Execution target for [EditPlan]s. Isolates Android's [InputConnection] from
 * core session orchestration so the text pipeline can be tested deterministically on the JVM.
 */
interface EditorTarget {
    fun commitText(text: String): Boolean
    fun deleteSurrounding(beforeLength: Int, afterLength: Int): Boolean
    fun performAction(action: EditorKeyAction): Boolean
}

class InMemoryEditorTarget(initialText: String = "") : EditorTarget {
    private val buffer = StringBuilder(initialText)
    var cursor: Int = initialText.length
    val performedActions = mutableListOf<EditorKeyAction>()

    val text: String get() = buffer.toString()

    override fun commitText(text: String): Boolean {
        buffer.insert(cursor, text)
        cursor += text.length
        return true
    }

    override fun deleteSurrounding(beforeLength: Int, afterLength: Int): Boolean {
        val start = (cursor - beforeLength).coerceAtLeast(0)
        val end = (cursor + afterLength).coerceAtMost(buffer.length)
        buffer.delete(start, end)
        cursor = start
        return true
    }

    override fun performAction(action: EditorKeyAction): Boolean {
        performedActions += action
        if (action == EditorKeyAction.FORWARD_DELETE && cursor < buffer.length) {
            buffer.deleteCharAt(cursor)
        }
        return true
    }
}

class AndroidInputConnectionTarget(
    private val onTextInserted: (Int) -> Unit = {},
    private val inputConnectionProvider: () -> InputConnection?
) : EditorTarget {
    override fun commitText(text: String): Boolean {
        val accepted = inputConnectionProvider()?.commitText(text, 1) == true
        if (accepted) onTextInserted(text.length)
        return accepted
    }

    override fun deleteSurrounding(beforeLength: Int, afterLength: Int): Boolean =
        inputConnectionProvider()?.deleteSurroundingText(beforeLength, afterLength) == true

    override fun performAction(action: EditorKeyAction): Boolean {
        val ic = inputConnectionProvider() ?: return false
        return when (action) {
            EditorKeyAction.FORWARD_DELETE -> ic.deleteSurroundingText(0, 1)
            EditorKeyAction.COPY -> ic.performMappedContextAction(android.R.id.copy)
            EditorKeyAction.PASTE -> ic.performContextMenuAction(android.R.id.paste)
            EditorKeyAction.CUT -> ic.performContextMenuAction(android.R.id.cut)
            EditorKeyAction.SELECT_ALL -> ic.performContextMenuAction(android.R.id.selectAll)
            EditorKeyAction.UNDO -> ic.performContextMenuAction(android.R.id.undo)
            EditorKeyAction.REDO -> ic.performContextMenuAction(android.R.id.redo)
            EditorKeyAction.ARROW_LEFT -> sendDownUp(ic, KeyEvent.KEYCODE_DPAD_LEFT)
            EditorKeyAction.ARROW_RIGHT -> sendDownUp(ic, KeyEvent.KEYCODE_DPAD_RIGHT)
            EditorKeyAction.ARROW_UP -> sendDownUp(ic, KeyEvent.KEYCODE_DPAD_UP)
            EditorKeyAction.ARROW_DOWN -> sendDownUp(ic, KeyEvent.KEYCODE_DPAD_DOWN)
        }
    }

    private fun sendDownUp(ic: InputConnection, keyCode: Int): Boolean {
        val down = ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
        val up = ic.sendKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        return down && up
    }
}

sealed interface EditExecutionResult {
    data object Executed : EditExecutionResult
    data class SkippedStaleGeneration(val planGeneration: Long, val activeGeneration: Long) : EditExecutionResult
    data class PartialFailure(val failedAtIndex: Int) : EditExecutionResult
}

data class EditorSelectionUpdate(
    val accepted: Boolean,
    val cursorPositionChanged: Boolean,
    val collapsedSelection: Boolean,
    val forwardByOne: Boolean,
    val shouldSkipForCommit: Boolean,
    val shouldInvalidateWordContext: Boolean
)

/**
 * Owns the active editor session generation, selection snapshot, and commit-skip state,
 * and executes [EditPlan]s sequentially against an [EditorTarget].
 */
class EditorSession(
    private val target: EditorTarget,
    initialGeneration: Long = 1L
) {
    var activeGeneration: Long = initialGeneration
        private set

    var selectionStart: Int = -1
        private set

    var selectionEnd: Int = -1
        private set

    var hasActiveSelection: Boolean = false
        private set

    private var skipNextSelectionUpdateAfterCommit: Boolean = false

    fun isCurrentGeneration(generation: Long): Boolean = generation == activeGeneration

    fun beginSession(
        newGeneration: Long,
        initialSelStart: Int = -1,
        initialSelEnd: Int = -1
    ) {
        activeGeneration = newGeneration
        selectionStart = initialSelStart
        selectionEnd = initialSelEnd
        hasActiveSelection = false
        skipNextSelectionUpdateAfterCommit = false
    }

    fun advanceSession(
        initialSelStart: Int = -1,
        initialSelEnd: Int = -1
    ): Long {
        val next = activeGeneration + 1L
        beginSession(next, initialSelStart, initialSelEnd)
        return next
    }

    fun markCommitPendingSelectionUpdate() {
        skipNextSelectionUpdateAfterCommit = true
    }

    fun onSelectionUpdated(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        generation: Long = activeGeneration
    ): EditorSelectionUpdate {
        if (generation != activeGeneration) {
            return EditorSelectionUpdate(
                accepted = false,
                cursorPositionChanged = false,
                collapsedSelection = !hasActiveSelection,
                forwardByOne = false,
                shouldSkipForCommit = false,
                shouldInvalidateWordContext = false
            )
        }
        selectionStart = newSelStart
        selectionEnd = newSelEnd
        val cursorPositionChanged = (oldSelStart != newSelStart) || (oldSelEnd != newSelEnd)
        val collapsedSelection = newSelStart == newSelEnd
        hasActiveSelection = !collapsedSelection
        val forwardByOne = oldSelStart == oldSelEnd &&
            newSelEnd == newSelStart &&
            newSelStart == oldSelStart + 1
        val shouldSkipForCommit = skipNextSelectionUpdateAfterCommit && collapsedSelection && forwardByOne
        if (skipNextSelectionUpdateAfterCommit) {
            skipNextSelectionUpdateAfterCommit = false
        }
        val shouldInvalidateWordContext =
            newSelStart != newSelEnd || newSelStart < oldSelStart || newSelStart - oldSelStart > 2
        return EditorSelectionUpdate(
            accepted = true,
            cursorPositionChanged = cursorPositionChanged,
            collapsedSelection = collapsedSelection,
            forwardByOne = forwardByOne,
            shouldSkipForCommit = shouldSkipForCommit,
            shouldInvalidateWordContext = shouldInvalidateWordContext
        )
    }

    fun commitText(text: String, generation: Long = activeGeneration): EditExecutionResult =
        execute(
            EditPlan(
                sessionGeneration = generation,
                operations = listOf(EditOperation.CommitText(text))
            )
        )

    fun deleteSurrounding(
        beforeLength: Int,
        afterLength: Int,
        generation: Long = activeGeneration
    ): EditExecutionResult =
        execute(
            EditPlan(
                sessionGeneration = generation,
                operations = listOf(EditOperation.DeleteSurrounding(beforeLength, afterLength))
            )
        )

    fun replaceSurrounding(
        beforeLength: Int,
        afterLength: Int,
        replacement: String,
        generation: Long = activeGeneration
    ): EditExecutionResult =
        execute(
            EditPlan(
                sessionGeneration = generation,
                operations = listOf(EditOperation.ReplaceRange(beforeLength, afterLength, replacement))
            )
        )

    fun performAction(
        action: EditorKeyAction,
        generation: Long = activeGeneration
    ): EditExecutionResult =
        execute(
            EditPlan(
                sessionGeneration = generation,
                operations = listOf(EditOperation.SendKeyAction(action))
            )
        )

    fun execute(plan: EditPlan): EditExecutionResult {
        if (plan.sessionGeneration != activeGeneration) {
            return EditExecutionResult.SkippedStaleGeneration(plan.sessionGeneration, activeGeneration)
        }
        plan.operations.forEachIndexed { index, op ->
            val ok = when (op) {
                is EditOperation.CommitText -> target.commitText(op.text)
                is EditOperation.DeleteSurrounding -> target.deleteSurrounding(op.beforeLength, op.afterLength)
                is EditOperation.ReplaceRange -> {
                    val deleted = if (op.beforeLength > 0 || op.afterLength > 0) {
                        target.deleteSurrounding(op.beforeLength, op.afterLength)
                    } else true
                    deleted && target.commitText(op.replacement)
                }
                is EditOperation.SendKeyAction -> target.performAction(op.action)
            }
            if (!ok) return EditExecutionResult.PartialFailure(index)
        }
        return EditExecutionResult.Executed
    }
}
