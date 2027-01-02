package rocks.pkb.plektra.inputmethod

import android.view.KeyEvent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TouchArrowFilterTest {
    private val filter = TouchArrowFilter(holdMs = 600L)
    private val left = KeyEvent.KEYCODE_DPAD_LEFT

    private fun keyDown(at: Long, key: Int = KeyEvent.KEYCODE_A) =
        filter.shouldConsumeKeyDown(key, at, 0, "P26-keyboard")
    private fun keyUp(at: Long, key: Int = KeyEvent.KEYCODE_A) =
        filter.shouldConsumeKeyUp(key, at, "P26-keyboard")
    private fun touchDown(at: Long, key: Int = left, repeat: Int = 0) =
        filter.shouldConsumeKeyDown(key, at, repeat, "touch_kbd")
    private fun touchUp(at: Long, key: Int = left) =
        filter.shouldConsumeKeyUp(key, at, "touch_kbd")

    @Test fun arrowWithoutTypingPasses() {
        assertFalse(touchDown(1_000))
        assertFalse(touchUp(1_010))
    }

    @Test fun arrowAndItsReleaseAreDroppedWhileTyping() {
        assertFalse(keyDown(1_000))
        assertTrue("letter still held", touchDown(1_050))
        assertTrue(touchUp(1_060))
        assertFalse(keyUp(1_080))
        assertTrue(touchDown(1_200))
        assertTrue(touchUp(1_210))
    }

    @Test fun windowRunsFromTheLastPressOrRelease() {
        keyDown(1_000)
        assertTrue(touchDown(1_599))
        touchUp(1_600)
        keyUp(1_080)
        assertTrue("650 ms after the press, 570 ms after the release", touchDown(1_650))
        touchUp(1_660)
        assertFalse(touchDown(1_680))
        assertFalse(touchUp(1_690))
    }

    @Test fun arrowStampedJustBeforeTheLetterIsDropped() {
        keyDown(1_003)
        assertTrue(touchDown(1_000))
    }

    @Test fun repeatsFollowTheirPress() {
        keyDown(1_000)
        assertTrue(touchDown(1_500))
        assertTrue("past the window", touchDown(2_000, repeat = 1))
        assertTrue(touchUp(2_050))
    }

    @Test fun acceptedArrowKeepsItsRepeatsAndReleaseWhenTypingStarts() {
        assertFalse(touchDown(1_000))
        keyDown(1_100)
        assertFalse(touchDown(1_400, repeat = 1))
        assertFalse(touchUp(1_450))
    }

    @Test fun lostReleaseDoesNotAffectTheNextSwipe() {
        keyDown(1_000)
        assertTrue(touchDown(1_100))
        assertFalse(touchDown(10_000))
        assertFalse(touchUp(10_010))
    }

    @Test fun everyTypingKeyStartsTheWindowButModifiersDoNot() {
        val typing = listOf(KeyEvent.KEYCODE_5, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_DEL,
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_GRAVE)
        for ((key, drops) in typing.map { it to true } +
            listOf(KeyEvent.KEYCODE_SHIFT_LEFT to false, KeyEvent.KEYCODE_VOLUME_UP to false)) {
            filter.forgetTyping()
            keyDown(1_000, key)
            assertTrue("key code $key", touchDown(1_100) == drops)
            touchUp(1_110)
        }
    }

    @Test fun otherKeysAndDevicesPass() {
        keyDown(1_000)
        assertFalse(touchDown(1_100, KeyEvent.KEYCODE_DPAD_CENTER))
        assertFalse(filter.shouldConsumeKeyDown(left, 1_100, 0, "other"))
        assertFalse(filter.shouldConsumeKeyDown(left, 1_100, 0, null))
    }

    @Test fun newFieldForgetsTypingButStillDropsThePendingRelease() {
        keyDown(1_000)
        assertTrue(touchDown(1_100))
        filter.forgetTyping()
        assertTrue(touchUp(1_110))
        assertFalse(touchDown(1_200))
    }
}
