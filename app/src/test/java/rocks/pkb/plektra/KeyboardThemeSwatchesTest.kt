package rocks.pkb.plektra

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class KeyboardThemeSwatchesTest {
    @Test
    fun inlineKeysAreReservedForKeyboardsThatLeaveTooLittleRoomForTheEditor() {
        assertTrue(needsInlineHexKeys(43f, 1.15f))
        assertTrue(needsInlineHexKeys(160f, 1.2f))
        assertFalse(needsInlineHexKeys(210f, 1.2f))
        assertFalse(needsInlineHexKeys(400f, 2f))
    }

    @Test
    fun inlineKeysRespectCaretSelectionAndMaximumRgbLength() {
        val initial = TextFieldValue("#EFEFEF", TextRange(1, 7))
        val entered = "F76300".fold(initial) { field, digit -> editHexSelection(field, digit) }
        assertEquals("#F76300", entered.text)
        assertEquals(entered, editHexSelection(entered, 'B'))
        val incomplete = editHexSelection(entered, null)
        assertEquals("#F7630", incomplete.text)
        assertEquals("#F7630A", editHexSelection(incomplete, 'A').text)
        assertEquals("#F300", editHexSelection(entered.copy(selection = TextRange(4, 2)), null).text)
        assertEquals("", editHexSelection(TextFieldValue(""), null).text)
    }

    @Test
    fun colorGridReservesBothTouchTargetsAndTheFullHexLabel() {
        // A 300 dp pane with two 16 dp margins used to leave only 6 dp for the label.
        assertEquals(KeyboardColorLayout.ONE_COLUMN, keyboardColorLayout(268f, 60f, hasReset = true))
        assertEquals(KeyboardColorLayout.ONE_COLUMN, keyboardColorLayout(287f, 120f, hasReset = true))
        assertEquals(KeyboardColorLayout.STACKED_VALUE, keyboardColorLayout(220f, 120f, hasReset = true))
        assertEquals(KeyboardColorLayout.TWO_COLUMNS, keyboardColorLayout(376f, 60f, hasReset = true))
        assertEquals(KeyboardColorLayout.TWO_COLUMNS, keyboardColorLayout(268f, 60f, hasReset = false))
    }

    @Test
    fun rgbPickerOffersOnlyColorsThatRoundTripThroughItsHexField() {
        val swatches = keyboardThemeSwatches()
        assertTrue(swatches.size >= 18)
        assertEquals(0xFF000000.toInt(), swatches.first())
        for (color in swatches) {
            assertEquals(0xFF, color ushr 24)
            assertEquals(color, parseKeyboardThemeHexColor(color.toHexColorLabel()))
        }
    }

    @Test
    fun transparentPresetBackgroundsRemainAvailableWithSixDigitRgbLabels() {
        val transparent = keyboardThemePresets().filter { it.background ushr 24 == 0 }
        assertTrue(transparent.any { it.background == 0 })
        assertEquals("#000000", 0.toHexColorLabel())
        assertEquals("#00000A", 10.toHexColorLabel())
    }
}
