package rocks.pkb.plektra.engine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardEngineTest {

    @Test
    fun `hardware adapter registry resolves profile ids to single owner adapters`() {
        val registry = HardwareAdapterRegistry()
        assertEquals(HardwareDeviceProfile.UNIHERTZ_TITAN2_ELITE, registry.profileForId("titan2elite_qwerty"))
        val t2e = registry.adapterForProfileId("titan2elite_qwerty")
        assertTrue(t2e.capabilities.hasRoundedBottomCorners)
        assertTrue(t2e.capabilities.supportsTwoRowLeds)
        assertEquals(HardwareDeviceProfile.UNIHERTZ_TITAN2, registry.profileForId("titan2"))
        assertEquals(HardwareDeviceProfile.CLICKS_POWER, registry.profileForId("clicks_power"))
        assertEquals(HardwareDeviceProfile.BLACKBERRY_Q25, registry.profileForId("q25"))
        assertEquals(HardwareDeviceProfile.MINIMAL_PHONE, registry.profileForId("mp01"))
        assertEquals(HardwareDeviceProfile.GENERIC, registry.profileForId("unknown_profile"))
        assertEquals(HardwareDeviceProfile.GENERIC, registry.profileForId(null))
    }

    @Test
    fun `generic hardware adapter normalizes modifier and character edges and classifies backspace`() {
        val adapter = GenericHardwareAdapter()

        val shiftDown = adapter.normalize(
            RawKeyEvent(
                source = KeySource.PHYSICAL_IME,
                deviceId = 2,
                scanCode = 42,
                keyCode = GenericHardwareAdapter.KEYCODE_SHIFT_LEFT,
                unicodeChar = null,
                isDown = true,
                timestampMs = 100
            ),
            altLayerActive = false
        ) as SemanticInputEvent.KeyDown
        assertEquals(SemanticKey.SHIFT, shiftDown.key)

        val charUp = adapter.normalize(
            RawKeyEvent(
                source = KeySource.PHYSICAL_IME,
                deviceId = 2,
                scanCode = 30,
                keyCode = 29,
                unicodeChar = 'a',
                isDown = false,
                timestampMs = 150
            ),
            altLayerActive = false
        ) as SemanticInputEvent.KeyUp
        assertEquals(SemanticKey.CHARACTER, charUp.key)

        assertEquals(
            BackspaceClassification.FORWARD_DELETE_PLAIN,
            adapter.classifyBackspace(
                keyCode = GenericHardwareAdapter.KEYCODE_DEL,
                shiftActive = true,
                altLayerActive = false,
                ctrlActive = false,
                shiftForwardDelete = true,
                altForwardDelete = false
            )
        )
        assertEquals(
            BackspaceClassification.BACKWARD_DELETE_PLAIN,
            adapter.classifyBackspace(
                keyCode = GenericHardwareAdapter.KEYCODE_DEL,
                shiftActive = false,
                altLayerActive = true,
                ctrlActive = false,
                shiftForwardDelete = true,
                altForwardDelete = false
            )
        )
        assertEquals(
            BackspaceClassification.PASS_THROUGH,
            adapter.classifyBackspace(
                keyCode = GenericHardwareAdapter.KEYCODE_DEL,
                shiftActive = true,
                altLayerActive = false,
                ctrlActive = true,
                shiftForwardDelete = true,
                altForwardDelete = true
            )
        )
    }

    @Test
    fun `editor session guards stale writes and tracks selection invalidation across generations`() {
        val target = InMemoryEditorTarget("abc")
        val session = EditorSession(target, initialGeneration = 1L)

        // Active-generation commit and replace succeed
        assertEquals(EditExecutionResult.Executed, session.commitText("d"))
        assertEquals("abcd", target.text)
        assertEquals(EditExecutionResult.Executed, session.replaceSurrounding(1, 0, "D"))
        assertEquals("abcD", target.text)

        // Mark commit skip and verify one-shot consumption on forward-by-one collapsed selection
        session.markCommitPendingSelectionUpdate()
        val skipped = session.onSelectionUpdated(oldSelStart = 3, oldSelEnd = 3, newSelStart = 4, newSelEnd = 4)
        assertTrue(skipped.accepted)
        assertTrue(skipped.shouldSkipForCommit)
        assertFalse(skipped.shouldInvalidateWordContext)
        assertEquals(4, session.selectionStart)
        assertEquals(4, session.selectionEnd)
        assertFalse(session.hasActiveSelection)

        // Selection jump invalidates word context and sets active selection flag
        val rangeSelect = session.onSelectionUpdated(oldSelStart = 4, oldSelEnd = 4, newSelStart = 1, newSelEnd = 4)
        assertTrue(rangeSelect.accepted)
        assertFalse(rangeSelect.shouldSkipForCommit)
        assertTrue(rangeSelect.shouldInvalidateWordContext)
        assertTrue(session.hasActiveSelection)

        // Advance session to generation 2 -> resets selection state and rejects stale generation 1 writes
        val nextGen = session.advanceSession(initialSelStart = 0, initialSelEnd = 0)
        assertEquals(2L, nextGen)
        assertFalse(session.hasActiveSelection)
        assertEquals(0, session.selectionStart)

        val staleCommit = session.commitText("stale", generation = 1L)
        assertEquals(EditExecutionResult.SkippedStaleGeneration(1L, 2L), staleCommit)
        val staleDelete = session.deleteSurrounding(1, 0, generation = 1L)
        assertEquals(EditExecutionResult.SkippedStaleGeneration(1L, 2L), staleDelete)
        val staleSelection = session.onSelectionUpdated(0, 0, 2, 2, generation = 1L)
        assertFalse(staleSelection.accepted)
        assertEquals(0, session.selectionStart)
        assertEquals("abcD", target.text)
    }

    @Test
    fun `editor session executes edit plans for undo replacement, key actions, and partial failures`() {
        val target = InMemoryEditorTarget("hel")
        val session = EditorSession(target, initialGeneration = 1L)

        // Suggestion replacement plan with undo record
        val undoRecord = UndoRecord(
            origin = UndoOrigin.SUGGESTION_ACCEPT,
            insertedText = "hello ",
            replacedText = "hel"
        )
        val acceptPlan = EditPlan(
            sessionGeneration = session.activeGeneration,
            operations = listOf(EditOperation.ReplaceRange(beforeLength = 3, afterLength = 0, replacement = "hello ")),
            undoRecord = undoRecord
        )
        assertEquals(EditExecutionResult.Executed, session.execute(acceptPlan))
        assertEquals("hello ", target.text)

        // Undo via ReplaceRange restores original prefix
        val undoPlan = EditPlan(
            sessionGeneration = session.activeGeneration,
            operations = listOf(
                EditOperation.ReplaceRange(
                    beforeLength = undoRecord.insertedText.length,
                    afterLength = 0,
                    replacement = undoRecord.replacedText
                )
            )
        )
        assertEquals(EditExecutionResult.Executed, session.execute(undoPlan))
        assertEquals("hel", target.text)

        // Key actions execute cleanly through EditorSession
        assertEquals(EditExecutionResult.Executed, session.performAction(EditorKeyAction.SELECT_ALL))
        assertEquals(listOf(EditorKeyAction.SELECT_ALL), target.performedActions)

        // PartialFailure reports exact failing operation index
        val failingSession = EditorSession(
            target = object : EditorTarget {
                override fun commitText(text: String) = true
                override fun deleteSurrounding(beforeLength: Int, afterLength: Int) = false
                override fun performAction(action: EditorKeyAction) = true
            },
            initialGeneration = 3L
        )
        val failingPlan = EditPlan(
            sessionGeneration = 3L,
            operations = listOf(
                EditOperation.CommitText("ok"),
                EditOperation.DeleteSurrounding(1, 0)
            )
        )
        assertEquals(EditExecutionResult.PartialFailure(failedAtIndex = 1), failingSession.execute(failingPlan))
    }
}
