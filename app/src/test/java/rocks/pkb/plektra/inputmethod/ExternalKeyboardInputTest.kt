package rocks.pkb.plektra.inputmethod

import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import org.robolectric.annotation.Config

internal fun externalKey(
    key: Int, unicode: Int, meta: Int = 0, device: Int = 17, action: Int = KeyEvent.ACTION_DOWN, scan: Int = 0
): KeyEvent = object : KeyEvent(1L, 1L, action, key, 0, meta, device, scan, 0, InputDevice.SOURCE_KEYBOARD) {
    override fun getUnicodeChar() = unicode
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShadowConnectedInputDevices::class])
class ExternalKeyboardInputTest {
    private val input = ExternalKeyboardInput()
    private val output = StringBuilder()
    private fun press(event: KeyEvent) = input.press(event, "qwertz") { output.append(it); true }

    @After fun reset() = ShadowConnectedInputDevices.reset()

    @Test fun onlyAutomaticFullExternalKeyboardsUseTheAdapter() {
        val key = externalKey(KeyEvent.KEYCODE_Y, 'z'.code)
        assertFalse(DeviceSpecific.isStandardExternalKeyboard(key, "auto"))
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        assertTrue(DeviceSpecific.isStandardExternalKeyboard(key, "auto"))
        assertFalse(DeviceSpecific.isStandardExternalKeyboard(key, "q25"))
    }

    @Test fun shortcutsAndModifiersPassThroughButAltGrProducesText() {
        assertFalse(press(externalKey(KeyEvent.KEYCODE_SHIFT_LEFT, 0)))
        assertFalse(press(externalKey(KeyEvent.KEYCODE_C, 'c'.code, KeyEvent.META_CTRL_ON)))
        assertFalse(press(externalKey(KeyEvent.KEYCODE_L, 'l'.code, KeyEvent.META_META_ON)))
        assertFalse(press(externalKey(KeyEvent.KEYCODE_TAB, 9)))
        assertTrue(press(externalKey(KeyEvent.KEYCODE_Q, '@'.code, KeyEvent.META_ALT_RIGHT_ON or KeyEvent.META_ALT_ON)))
        assertTrue(input.release(externalKey(KeyEvent.KEYCODE_Q, 0, action = KeyEvent.ACTION_UP)))
        assertFalse(input.release(externalKey(KeyEvent.KEYCODE_C, 0, action = KeyEvent.ACTION_UP)))
        assertEquals("@", output.toString())
    }

    @Test fun disconnectAndBackspaceCancelPendingAccents() {
        val acute = externalKey(KeyEvent.KEYCODE_EQUALS, KeyCharacterMap.COMBINING_ACCENT or 0xb4)
        val e = externalKey(KeyEvent.KEYCODE_E, 'e'.code)
        assertTrue(press(acute))
        input.disconnect(17)
        assertFalse(input.release(acute))
        assertTrue(press(e))
        assertTrue(press(acute))
        assertTrue(press(externalKey(KeyEvent.KEYCODE_DEL, 0)))
        assertTrue(press(e))
        assertFalse(press(externalKey(KeyEvent.KEYCODE_DEL, 0)))
        assertEquals("ee", output.toString())
    }

    private fun typePositions(layout: String, scans: List<Int>, meta: Int = 0): String {
        LayoutMappingRepository.loadLayout(RuntimeEnvironment.getApplication().assets, layout)
        val result = StringBuilder()
        for (scan in scans) {
            // Deliberately wrong Android legend and key code, including for the ISO key.
            val event = externalKey(KeyEvent.KEYCODE_BACKSLASH, '!'.code, meta, scan = scan)
            assertTrue("scan $scan", input.press(event, layout) { result.append(it); true })
            assertTrue(input.release(event))
        }
        return result.toString()
    }

    @Test fun samePositionsFollowTheSelectedLayoutAcrossAllThreeRows() {
        val scans = (16..26).toList() + (30..40).toList() + (44..53).toList() + 86
        assertEquals("qwertzuiopüasdfghjklöäyxcvbnm,.-<", typePositions("qwertz", scans))
        assertEquals("qwertyuiopåasdfghjkløæzxcvbnm,.-<", typePositions("norwegian_multitap_qwerty", scans))
        assertEquals("qwertyuiop[asdfghjkl;'zxcvbnm,./<", typePositions("qwerty", scans))
        assertEquals("ZÜÖÄY>", typePositions("german_multitap_qwertz", listOf(21,26,39,40,44,86), KeyEvent.META_SHIFT_ON))
    }

    @Test fun shiftAndAltGrUseTheSelectedNumberRowAndIsoKey() {
        val shift = KeyEvent.META_SHIFT_ON
        val altGr = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        assertEquals("!\"§$%&/()=?", typePositions("qwertz", (2..12).toList(), shift))
        assertEquals("!\"#¤%&/()=?", typePositions("norwegian_multitap_qwerty", (2..12).toList(), shift))
        assertEquals("@€{[]}\\|µ", typePositions("qwertz", listOf(16,18,8,9,10,11,12,86,50), altGr))
        assertEquals("@£$€{[]}", typePositions("norwegian_multitap_qwerty", listOf(3,4,5,6,8,9,10,11), altGr))
        assertEquals("ẞ", typePositions("qwertz", listOf(12), altGr or shift))
        assertEquals("", typePositions("norwegian_multitap_qwerty", listOf(16), altGr))
        assertEquals("Ä1", typePositions("qwertz", listOf(40,2), KeyEvent.META_CAPS_LOCK_ON))
        assertEquals("ä!", typePositions("qwertz", listOf(40,2), KeyEvent.META_CAPS_LOCK_ON or shift))
    }

    @Test fun punctuationAndDeadKeysAreResolvedBeforeAndroid() {
        assertEquals("éâ#+ß", typePositions("qwertz", listOf(13,18,41,30,43,27,12)))
        assertEquals("ü'+", typePositions("norwegian_multitap_qwerty", listOf(27,22,43,12)))
    }

    @Test fun overlappingIsoKeysWithTheSameAndroidCodeHaveSeparateReleases() {
        val iso = externalKey(KeyEvent.KEYCODE_BACKSLASH, 0, scan = 86)
        val hash = externalKey(KeyEvent.KEYCODE_BACKSLASH, 0, scan = 43)
        assertTrue(press(iso))
        assertTrue(press(hash))
        assertTrue(input.release(iso))
        assertTrue(input.release(hash))
        assertEquals("<#", output.toString())
    }

    @Test fun altGrSpaceFinishesAccentAndGenericAltNeverTypes() {
        val altGr = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        assertTrue(press(externalKey(KeyEvent.KEYCODE_EQUALS, 0, scan = 13)))
        assertTrue(press(externalKey(KeyEvent.KEYCODE_SPACE, KeyCharacterMap.PICKER_DIALOG_INPUT.code, altGr, scan = 57)))
        assertFalse(press(externalKey(KeyEvent.KEYCODE_Q, 'q'.code, KeyEvent.META_ALT_ON, scan = 16)))
        assertEquals("´", output.toString())
    }

    @Test fun holdingDeleteAfterCancelingAnAccentDoesNotLeakRepeats() {
        val delete = externalKey(KeyEvent.KEYCODE_DEL, 0, scan = 14)
        assertTrue(press(externalKey(KeyEvent.KEYCODE_EQUALS, 0, scan = 13)))
        assertTrue(press(delete))
        assertTrue(press(KeyEvent.changeTimeRepeat(delete, 500L, 1)))
        assertTrue(input.release(delete))
        assertEquals("", output.toString())
    }

    @Test fun deadKeyIsScopedToDeviceAndEditor() {
        val acute = externalKey(KeyEvent.KEYCODE_EQUALS, KeyCharacterMap.COMBINING_ACCENT or 0xb4)
        val e = externalKey(KeyEvent.KEYCODE_E, 'e'.code)
        assertTrue(press(acute))
        assertTrue(press(externalKey(KeyEvent.KEYCODE_A, 'a'.code, device = 18)))
        assertTrue(press(e))
        assertTrue(press(acute))
        input.reset()
        assertTrue(press(e))
        assertEquals("aée", output.toString())
    }
}
