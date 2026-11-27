package rocks.pkb.plektra.inputmethod

import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.ArgumentMatchers.anyInt
import org.mockito.Mockito.any
import org.mockito.Mockito.mock
import org.mockito.Mockito.never
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TextSelectionHelperWordNavigationTest {

    @Before
    fun clearAnchor() {
        TextSelectionHelper.clearSelectionAnchor()
    }

    @Test
    fun moveCursorWordLeft_movesToPreviousWordStart() {
        val inputConnection = inputConnectionWithText(
            text = "alpha beta gamma",
            selectionStart = 16,
            selectionEnd = 16
        )

        assertTrue(TextSelectionHelper.moveCursorWordLeft(inputConnection))

        verify(inputConnection).setSelection(11, 11)
    }

    @Test
    fun moveCursorWordRight_movesToNextWordStart() {
        val inputConnection = inputConnectionWithText(
            text = "alpha beta gamma",
            selectionStart = 0,
            selectionEnd = 0
        )

        assertTrue(TextSelectionHelper.moveCursorWordRight(inputConnection))

        verify(inputConnection).setSelection(6, 6)
    }

    @Test
    fun expandSelectionWordLeft_extendsSelectionToPreviousWordStart() {
        val inputConnection = inputConnectionWithText(
            text = "alpha beta gamma",
            selectionStart = 11,
            selectionEnd = 16
        )

        assertTrue(TextSelectionHelper.expandSelectionWordLeft(inputConnection))

        verify(inputConnection).setSelection(6, 16)
    }

    @Test
    fun expandSelectionWordRight_extendsSelectionToNextWordStart() {
        val inputConnection = inputConnectionWithText(
            text = "alpha beta gamma",
            selectionStart = 0,
            selectionEnd = 5
        )

        assertTrue(TextSelectionHelper.expandSelectionWordRight(inputConnection))

        verify(inputConnection).setSelection(0, 10)
    }

    @Test
    fun wordSelection_reversingDirectionShrinksSelection() {
        val text = "alpha beta gamma"
        val firstInputConnection = inputConnectionWithText(
            text = text,
            selectionStart = 0,
            selectionEnd = 0
        )
        assertTrue(TextSelectionHelper.expandSelectionWordRight(firstInputConnection))
        verify(firstInputConnection).setSelection(0, 5)

        val secondInputConnection = inputConnectionWithText(
            text = text,
            selectionStart = 0,
            selectionEnd = 5
        )
        assertTrue(TextSelectionHelper.expandSelectionWordLeft(secondInputConnection))
        verify(secondInputConnection).setSelection(0, 0)
    }

    @Test
    fun characterSelection_reversingDirectionShrinksSelection() {
        val text = "alpha"
        val firstInputConnection = inputConnectionWithText(
            text = text,
            selectionStart = 5,
            selectionEnd = 5
        )
        assertTrue(TextSelectionHelper.expandSelectionLeft(firstInputConnection))
        verify(firstInputConnection).setSelection(4, 5)

        val secondInputConnection = inputConnectionWithText(
            text = text,
            selectionStart = 4,
            selectionEnd = 5
        )
        assertTrue(TextSelectionHelper.expandSelectionRight(secondInputConnection))
        verify(secondInputConnection).setSelection(5, 5)
    }

    // An app may hand over only part of a long field: the extract starts at startOffset, its
    // selection is relative to the extract, and setSelection takes whole-field positions

    @Test
    fun moveCursorWordLeft_inAPartialExtract_movesInWholeFieldPositions() {
        val inputConnection = inputConnectionWithText("alpha beta gamma", 16, 16, startOffset = 1000)

        assertTrue(TextSelectionHelper.moveCursorWordLeft(inputConnection))

        verify(inputConnection).setSelection(1011, 1011)
    }

    @Test
    fun moveCursorWordRight_inAPartialExtract_movesInWholeFieldPositions() {
        val inputConnection = inputConnectionWithText("alpha beta gamma", 0, 0, startOffset = 1000)

        assertTrue(TextSelectionHelper.moveCursorWordRight(inputConnection))

        verify(inputConnection).setSelection(1006, 1006)
    }

    @Test
    fun expandSelectionWordRight_inAPartialExtract_extendsInWholeFieldPositions() {
        val inputConnection = inputConnectionWithText("alpha beta gamma", 0, 5, startOffset = 1000)

        assertTrue(TextSelectionHelper.expandSelectionWordRight(inputConnection))

        verify(inputConnection).setSelection(1000, 1010)
    }

    @Test
    fun moveCursorRight_atTheExtractBoundary_crossesIntoTheRemainingField() {
        val inputConnection = inputConnectionWithText("alpha beta", 10, 10, startOffset = 1000)
        `when`(inputConnection.getTextAfterCursor(anyInt(), anyInt())).thenReturn(" gamma")

        assertTrue(TextSelectionHelper.moveCursorRight(inputConnection))

        verify(inputConnection).setSelection(1011, 1011)
    }

    @Test
    fun expandSelectionRight_atTheExtractBoundary_crossesIntoTheRemainingField() {
        val inputConnection = inputConnectionWithText("alpha beta", 10, 10, startOffset = 1000)
        `when`(inputConnection.getTextAfterCursor(anyInt(), anyInt())).thenReturn(" gamma")

        assertTrue(TextSelectionHelper.expandSelectionRight(inputConnection))

        verify(inputConnection).setSelection(1010, 1011)
    }

    @Test
    fun moveCursorWordRight_atTheExtractBoundary_crossesIntoTheRemainingField() {
        val inputConnection = inputConnectionWithText("alpha beta ga", 13, 13, startOffset = 1000)
        `when`(inputConnection.getTextAfterCursor(anyInt(), anyInt())).thenReturn("mma delta")

        assertTrue(TextSelectionHelper.moveCursorWordRight(inputConnection))

        verify(inputConnection).setSelection(1017, 1017)
    }

    @Test
    fun expandSelectionWordRight_inAClippedWord_reachesItsActualEnd() {
        val inputConnection = inputConnectionWithText("alpha beta ga", 11, 11, startOffset = 1000)
        `when`(inputConnection.getTextAfterCursor(anyInt(), anyInt())).thenReturn("gamma delta")

        assertTrue(TextSelectionHelper.expandSelectionWordRight(inputConnection))

        verify(inputConnection).setSelection(1011, 1016)
    }

    @Test
    fun moveCursorLeft_withBackwardsSelectionInPartialExtract_collapsesToLeftEdge() {
        val inputConnection = inputConnectionWithText("alpha beta", 5, 2, startOffset = 100)

        assertTrue(TextSelectionHelper.moveCursorLeft(inputConnection))

        verify(inputConnection).setSelection(102, 102)
    }

    @Test
    fun moveCursorLeft_withSelectionAtStartOfField_collapsesToZero() {
        val inputConnection = inputConnectionWithText("alpha", 0, 3)

        assertTrue(TextSelectionHelper.moveCursorLeft(inputConnection))

        verify(inputConnection).setSelection(0, 0)
    }

    @Test
    fun moveCursorLeft_withoutSelection_movesOneCharacterLeftInPartialExtract() {
        val inputConnection = inputConnectionWithText("alpha beta", 5, 5, startOffset = 100)

        assertTrue(TextSelectionHelper.moveCursorLeft(inputConnection))

        verify(inputConnection).setSelection(104, 104)
    }

    @Test
    fun moveCursorLeft_atStartWithoutSelection_returnsFalse() {
        val inputConnection = inputConnectionWithText("alpha", 0, 0)

        assertFalse(TextSelectionHelper.moveCursorLeft(inputConnection))

        verify(inputConnection, never()).setSelection(anyInt(), anyInt())
    }

    @Test
    fun moveCursorRight_withForwardOrBackwardsSelectionInPartialExtract_collapsesToRightEdge() {
        val backwards = inputConnectionWithText("alpha beta", 5, 2, startOffset = 100)
        assertTrue(TextSelectionHelper.moveCursorRight(backwards))
        verify(backwards).setSelection(105, 105)

        val forwardAtEnd = inputConnectionWithText("alpha", 2, 5)
        assertTrue(TextSelectionHelper.moveCursorRight(forwardAtEnd))
        verify(forwardAtEnd).setSelection(5, 5)
    }

    @Test
    fun moveCursorLeft_whenSetSelectionFails_returnsFalseAndKeepsAnchor() {
        val establish = inputConnectionWithText("alpha", 5, 5)
        assertTrue(TextSelectionHelper.expandSelectionLeft(establish))
        verify(establish).setSelection(4, 5)

        val failing = inputConnectionWithText("alpha", 4, 5, setSelectionResult = false)
        assertFalse(TextSelectionHelper.moveCursorLeft(failing))
        verify(failing).setSelection(4, 4)

        val shrink = inputConnectionWithText("alpha", 4, 5)
        assertTrue(TextSelectionHelper.expandSelectionRight(shrink))
        verify(shrink).setSelection(5, 5)
    }

    @Test
    fun moveCursorRight_whenSetSelectionFails_returnsFalseAndKeepsAnchor() {
        val establish = inputConnectionWithText("alpha", 0, 0)
        assertTrue(TextSelectionHelper.expandSelectionRight(establish))
        verify(establish).setSelection(0, 1)

        val failing = inputConnectionWithText("alpha", 0, 1, setSelectionResult = false)
        assertFalse(TextSelectionHelper.moveCursorRight(failing))
        verify(failing).setSelection(1, 1)

        val shrink = inputConnectionWithText("alpha", 0, 1)
        assertTrue(TextSelectionHelper.expandSelectionLeft(shrink))
        verify(shrink).setSelection(0, 0)
    }

    private fun inputConnectionWithText(
        text: String,
        selectionStart: Int,
        selectionEnd: Int,
        startOffset: Int = 0,
        setSelectionResult: Boolean = true
    ): InputConnection {
        val inputConnection = mock(InputConnection::class.java)
        `when`(inputConnection.getExtractedText(any(ExtractedTextRequest::class.java), anyInt())).thenReturn(
            ExtractedText().apply {
                this.text = text
                this.startOffset = startOffset
                this.selectionStart = selectionStart
                this.selectionEnd = selectionEnd
            }
        )
        `when`(inputConnection.setSelection(anyInt(), anyInt())).thenReturn(setSelectionResult)
        return inputConnection
    }
}
