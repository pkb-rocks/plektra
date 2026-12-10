package rocks.pkb.plektra.inputmethod

import android.view.InputDevice
import android.view.KeyEvent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import rocks.pkb.plektra.SettingsManager.Mp01MicButtonMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Mp01MicButtonMapperTest {
    private val mapper = Mp01MicButtonMapper()

    @Test
    fun speechModeLeavesMicKeyUntouched() {
        val input = event(KeyEvent.ACTION_DOWN, MIC)

        val result = mapper.map(MIC, input, isMp01 = true, mode = Mp01MicButtonMode.SPEECH)
        val letter = event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_K)
        val letterResult = mapper.map(KeyEvent.KEYCODE_K, letter, isMp01 = true, mode = Mp01MicButtonMode.SPEECH)

        assertEquals(MIC, result.keyCode)
        assertSame(input, result.event)
        assertSame(letter, letterResult.event)
    }

    @Test
    fun otherDevicesAreNotRemapped() {
        val input = event(KeyEvent.ACTION_DOWN, MIC)

        val result = mapper.map(MIC, input, isMp01 = false, mode = Mp01MicButtonMode.SHIFT)

        assertEquals(MIC, result.keyCode)
        assertSame(input, result.event)
    }

    @Test
    fun eachModifierModeRewritesKeyCodeAndMetaState() {
        val expected = mapOf(
            Mp01MicButtonMode.SHIFT to (KeyEvent.KEYCODE_SHIFT_LEFT to KeyEvent.META_SHIFT_ON),
            Mp01MicButtonMode.CTRL to (KeyEvent.KEYCODE_CTRL_LEFT to KeyEvent.META_CTRL_ON),
            Mp01MicButtonMode.ALT to (KeyEvent.KEYCODE_ALT_LEFT to KeyEvent.META_ALT_ON),
            Mp01MicButtonMode.SYM to (KeyEvent.KEYCODE_SYM to KeyEvent.META_SYM_ON)
        )

        expected.forEach { (mode, target) ->
            val (keyCode, meta) = target
            val down = mapper.map(MIC, event(KeyEvent.ACTION_DOWN, MIC), isMp01 = true, mode = mode)
            val letter = mapper.map(
                KeyEvent.KEYCODE_K,
                event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_K),
                isMp01 = true,
                mode = mode
            )
            val up = mapper.map(MIC, event(KeyEvent.ACTION_UP, MIC), isMp01 = true, mode = mode)
            val after = event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_K)
            val afterResult = mapper.map(KeyEvent.KEYCODE_K, after, isMp01 = true, mode = mode)

            assertEquals(keyCode, down.keyCode)
            assertEquals(keyCode, down.event!!.keyCode)
            assertTrue(down.event!!.metaState and meta != 0)
            assertEquals(KeyEvent.KEYCODE_K, letter.keyCode)
            assertTrue(letter.event!!.metaState and meta != 0)
            assertEquals(keyCode, up.keyCode)
            assertEquals(KeyEvent.ACTION_UP, up.event!!.action)
            assertFalse(up.event!!.metaState and meta != 0)
            assertSame(after, afterResult.event)
        }
    }

    @Test
    fun releaseUsesTheModeThatWasActiveOnPress() {
        mapper.map(MIC, event(KeyEvent.ACTION_DOWN, MIC), isMp01 = true, mode = Mp01MicButtonMode.ALT)

        val up = mapper.map(MIC, event(KeyEvent.ACTION_UP, MIC), isMp01 = true, mode = Mp01MicButtonMode.SPEECH)

        assertEquals(KeyEvent.KEYCODE_ALT_LEFT, up.keyCode)
    }

    @Test
    fun altActiveKeepsMicKeyRawSoItsAltMappingCanRun() {
        listOf(Mp01MicButtonMode.SHIFT, Mp01MicButtonMode.CTRL, Mp01MicButtonMode.SYM).forEach { mode ->
            val down = event(KeyEvent.ACTION_DOWN, MIC)
            val letter = event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_K)
            val up = event(KeyEvent.ACTION_UP, MIC)

            val downResult = mapper.map(MIC, down, isMp01 = true, mode = mode, altActive = true)
            val letterResult = mapper.map(KeyEvent.KEYCODE_K, letter, isMp01 = true, mode = mode, altActive = true)
            val upResult = mapper.map(MIC, up, isMp01 = true, mode = mode, altActive = false)

            assertEquals(MIC, downResult.keyCode)
            assertSame(down, downResult.event)
            assertSame(letter, letterResult.event)
            assertEquals(MIC, upResult.keyCode)
            assertSame(up, upResult.event)
        }
    }

    @Test
    fun micKeyBoundToAltStaysAModifierWhileAltIsActive() {
        val down = mapper.map(
            MIC,
            event(KeyEvent.ACTION_DOWN, MIC),
            isMp01 = true,
            mode = Mp01MicButtonMode.ALT,
            altActive = true
        )

        assertEquals(KeyEvent.KEYCODE_ALT_LEFT, down.keyCode)
    }

    @Test
    fun micKeyActsAsModifierAgainAfterARawPress() {
        mapper.map(MIC, event(KeyEvent.ACTION_DOWN, MIC), isMp01 = true, mode = Mp01MicButtonMode.SHIFT, altActive = true)
        mapper.map(MIC, event(KeyEvent.ACTION_UP, MIC), isMp01 = true, mode = Mp01MicButtonMode.SHIFT, altActive = false)

        val down = mapper.map(MIC, event(KeyEvent.ACTION_DOWN, MIC), isMp01 = true, mode = Mp01MicButtonMode.SHIFT)

        assertEquals(KeyEvent.KEYCODE_SHIFT_LEFT, down.keyCode)
    }

    @Test
    fun resetDropsHeldModifier() {
        mapper.map(MIC, event(KeyEvent.ACTION_DOWN, MIC), isMp01 = true, mode = Mp01MicButtonMode.CTRL)
        mapper.reset()
        val letter = event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_K)

        val result = mapper.map(KeyEvent.KEYCODE_K, letter, isMp01 = true, mode = Mp01MicButtonMode.CTRL)

        assertSame(letter, result.event)
    }

    private fun event(action: Int, keyCode: Int, metaState: Int = 0): KeyEvent =
        KeyEvent(0L, 0L, action, keyCode, 0, metaState, 1, 0, 0, InputDevice.SOURCE_KEYBOARD)

    private companion object {
        const val MIC = Mp01MicButtonMapper.KEYCODE_MIC
    }
}
