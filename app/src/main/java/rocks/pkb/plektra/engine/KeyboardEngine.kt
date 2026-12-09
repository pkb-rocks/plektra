package rocks.pkb.plektra.engine

enum class ModifierState {
    OFF,
    ONE_SHOT,
    LATCHED,
    HELD;

    val isActive: Boolean get() = this != OFF
    val isLocked: Boolean get() = this == LATCHED
}

enum class ActiveLayer {
    BASE,
    DEVICE_SYM,
    EMOJI_PAGES,
    SYMBOL_PAGES,
    CLIPBOARD
}

enum class EditorKeyAction {
    FORWARD_DELETE,
    COPY,
    PASTE,
    CUT,
    SELECT_ALL,
    UNDO,
    REDO,
    ARROW_LEFT,
    ARROW_RIGHT,
    ARROW_UP,
    ARROW_DOWN
}

sealed interface EditOperation {
    data class CommitText(val text: String) : EditOperation
    data class DeleteSurrounding(val beforeLength: Int, val afterLength: Int) : EditOperation
    data class ReplaceRange(val beforeLength: Int, val afterLength: Int, val replacement: String) : EditOperation
    data class SendKeyAction(val action: EditorKeyAction) : EditOperation
}

enum class UndoOrigin {
    DOUBLE_SPACE_PERIOD,
    SUGGESTION_ACCEPT,
    AUTO_CORRECT,
    TEXT_EXPANSION
}

data class UndoRecord(
    val origin: UndoOrigin,
    val insertedText: String,
    val replacedText: String
)

data class EditPlan(
    val sessionGeneration: Long,
    val operations: List<EditOperation>,
    val undoRecord: UndoRecord? = null
)

/**
 * Snapshot of active keyboard modifier, layer, and held-key state projected into UI and session layers.
 */
data class EngineState(
    val editorGeneration: Long = 1L,
    val fieldCapabilities: FieldCapabilities = FieldCapabilities(),
    val heldKeys: Map<PhysicalKeyId, SemanticKey> = emptyMap(),
    val shift: ModifierState = ModifierState.OFF,
    val shiftIsAuto: Boolean = false,
    val alt: ModifierState = ModifierState.OFF,
    val ctrl: ModifierState = ModifierState.OFF,
    val activeLayer: ActiveLayer = ActiveLayer.BASE,
    val navModeLatched: Boolean = false,
    val lastShiftTapMs: Long = 0L,
    val lastAltTapMs: Long = 0L,
    val lastCtrlTapMs: Long = 0L,
    val lastSpaceTapMs: Long = 0L,
    val lastUndoRecord: UndoRecord? = null,
    val consumedDownKeys: Set<PhysicalKeyId> = emptySet(),
    val chordUsedWhileHeld: Set<PhysicalKeyId> = emptySet()
)
