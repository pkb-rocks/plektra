package rocks.pkb.plektra.inputmethod

import android.view.InputDevice
import android.view.KeyEvent
import rocks.pkb.plektra.SettingsManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ClicksLauncherAccessibilityKeyMapperTest {
    private val mapper = ClicksLauncherAccessibilityKeyMapper()

    @Test
    fun nativeMetaIsNotConsumed() {
        val result = map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, rawMeta))

        assertFalse(result.consume)
        assertNull(result.forwardedEvent)
    }

    @Test
    fun quickLauncherConsumesMetaAndOpensOnlyOnce() {
        val mode = SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER
        val down = map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, rawMeta), launcher = mode)
        val repeat = map(
            event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, rawMeta, repeatCount = 1),
            launcher = mode
        )
        val up = map(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_META_LEFT, rawMeta), launcher = mode)

        assertTrue(down.consume)
        assertEquals(null, down.directAction)
        assertTrue(repeat.consume)
        assertNull(repeat.directAction)
        assertTrue(up.consume)
        assertEquals(ClicksButtonDirectAction.QUICK_LAUNCHER, up.directAction)
    }

    @Test
    fun launcherTapWaitsForReleaseAndNeverFiresAfterAChordOrCancellation() {
        val actions = mutableListOf<ClicksButtonDirectAction>()
        val filter = ClicksKeyFilter(mapper, { false }, { actions.add(it) }, {})
        fun dispatch(key: KeyEvent) =
            filter.dispatch(key, map(key, launcher = SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER))
        val down = event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, rawMeta)
        val up = event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_META_LEFT)
        assertTrue(dispatch(down))
        assertFalse(dispatch(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, rawMeta)))
        assertTrue(dispatch(up))
        assertTrue(dispatch(down))
        assertTrue(dispatch(KeyEvent.changeFlags(up, KeyEvent.FLAG_CANCELED)))
        assertTrue(dispatch(down))
        filter.endEditor()
        assertTrue(dispatch(up))
        assertTrue(dispatch(down))
        assertTrue(actions.isEmpty())
        assertTrue(dispatch(up))
        assertFalse(dispatch(up))
        assertEquals(listOf(ClicksButtonDirectAction.QUICK_LAUNCHER), actions)
    }

    @Test
    fun tabReplacesMetaWithoutLeakingMetaState() {
        val result = map(
            event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, rawMeta),
            launcher = SettingsManager.ClicksPowerButtonMode.TAB
        )

        assertEquals(KeyEvent.KEYCODE_TAB, result.forwardedEvent!!.keyCode)
        assertEquals(0, result.forwardedEvent!!.metaState and KeyEvent.META_META_MASK)
    }

    @Test
    fun heldMetaCanActAsAltForFollowingKey() {
        val mode = SettingsManager.ClicksPowerButtonMode.ALT
        map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, rawMeta), launcher = mode)
        val letter = map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U, rawMeta), launcher = mode)

        assertTrue(letter.consume)
        assertTrue(letter.forwardedEvent!!.isAltPressed)
        assertEquals(0, letter.forwardedEvent!!.metaState and KeyEvent.META_META_MASK)
    }

    @Test
    fun rejectedForwardingCanResetHeldModifierForFollowingNativeKeys() {
        val mode = SettingsManager.ClicksPowerButtonMode.ALT
        map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, rawMeta), launcher = mode)

        mapper.resetDevice(24)
        val letter = map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U), launcher = mode)

        assertFalse(letter.consume)
        assertNull(letter.forwardedEvent)
    }

    @Test
    fun heldMetaCanActAsRealSymForFollowingKey() {
        val mode = SettingsManager.ClicksPowerButtonMode.SYM
        val down = map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, rawMeta), launcher = mode)
        val letter = map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U, rawMeta), launcher = mode)

        assertEquals(KeyEvent.KEYCODE_SYM, down.forwardedEvent!!.keyCode)
        assertTrue(down.forwardedEvent!!.isSymPressed)
        assertTrue(letter.forwardedEvent!!.isSymPressed)
    }

    @Test
    fun f12SentinelTogglesKeyboardMode() {
        val mode = SettingsManager.ClicksPowerButtonMode.TOGGLE_KEYBOARD_MODE
        val down = map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F12), alt = mode)
        val up = map(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F12), alt = mode)

        assertTrue(down.consume)
        assertEquals(ClicksButtonDirectAction.TOGGLE_KEYBOARD_MODE, down.directAction)
        assertTrue(up.consume)
        assertNull(up.directAction)
    }

    @Test
    fun f11SentinelTogglesEmojiPickerIndependently() {
        val mode = SettingsManager.ClicksPowerButtonMode.TOGGLE_EMOJI_PICKER
        val down = map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F11), microphone = mode)
        val up = map(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F11), microphone = mode)

        assertTrue(down.consume)
        assertEquals(ClicksButtonDirectAction.TOGGLE_EMOJI_PICKER, down.directAction)
        assertTrue(up.consume)
        assertNull(up.directAction)
    }

    @Test
    fun duplicatedF12TapWithinDebounceWindowTriggersToggleOnlyOnce() {
        val mode = SettingsManager.ClicksPowerButtonMode.TOGGLE_KEYBOARD_MODE
        val first = map(
            event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F12, eventTime = 1_000L),
            alt = mode
        )
        map(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F12, eventTime = 1_090L), alt = mode)
        val duplicate = map(
            event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F12, eventTime = 1_212L),
            alt = mode
        )
        map(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_F12, eventTime = 1_272L), alt = mode)
        val laterIntentionalPress = map(
            event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_F12, eventTime = 1_400L),
            alt = mode
        )

        assertEquals(ClicksButtonDirectAction.TOGGLE_KEYBOARD_MODE, first.directAction)
        assertNull(duplicate.directAction)
        assertEquals(
            ClicksButtonDirectAction.TOGGLE_KEYBOARD_MODE,
            laterIntentionalPress.directAction
        )
    }

    @Test
    fun microphoneAltCtrlChordIsUntouchedByKeyboardButtonAction() {
        val mode = SettingsManager.ClicksPowerButtonMode.TOGGLE_KEYBOARD_MODE
        val altDown = map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT), alt = mode)
        val ctrlDown = map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT), alt = mode)
        val ctrlUp = map(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CTRL_LEFT), alt = mode)
        val altUp = map(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT), alt = mode)

        listOf(altDown, ctrlDown, ctrlUp, altUp).forEach { result ->
            assertFalse(result.consume)
            assertNull(result.directAction)
            assertNull(result.forwardedEvent)
        }
    }

    @Test
    fun firmwareAltFromKeyboardButtonPassesThroughForEveryKeyboardButtonMode() {
        SettingsManager.ClicksPowerButtonMode.entries.forEach { mode ->
            mapper.reset()
            clicksAppAltChord(deviceId = 24).forEach { input ->
                val result = map(input, alt = mode)

                assertFalse("$mode ${input.keyCode}", result.consume)
                assertNull(result.directAction)
                assertNull(result.forwardedEvent)
            }
        }
    }

    @Test
    fun firmwareAltFromOtherKeyboardIsUntouchedEvenWithSoftwareAssignments() {
        clicksAppAltChord(deviceId = 31).forEach { input ->
            val result = mapper.map(
                event = input,
                isClicksPowerKeyboard = false,
                redButtonMode = SettingsManager.ClicksPowerButtonMode.ALT,
                launcherButtonMode = SettingsManager.ClicksPowerButtonMode.SYM,
                altButtonMode = SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER,
                microphoneButtonMode = SettingsManager.ClicksPowerButtonMode.TOGGLE_EMOJI_PICKER
            )

            assertFalse(result.consume)
            assertNull(result.forwardedEvent)
        }
    }

    @Test
    fun otherKeyboardsAreUntouched() {
        val result = mapper.map(
            event = event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, rawMeta),
            isClicksPowerKeyboard = false,
            redButtonMode = SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER,
            launcherButtonMode = SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER,
            altButtonMode = SettingsManager.ClicksPowerButtonMode.TOGGLE_KEYBOARD_MODE,
            microphoneButtonMode = SettingsManager.ClicksPowerButtonMode.TOGGLE_EMOJI_PICKER
        )

        assertFalse(result.consume)
    }

    @Test
    fun rejectedEmojiAndTabLeaveBothEdgesAndRepeatsNative() {
        val filter = ClicksKeyFilter(mapper, { false }, { false }, {})
        for (mode in listOf(SettingsManager.ClicksPowerButtonMode.TOGGLE_EMOJI_PICKER,
            SettingsManager.ClicksPowerButtonMode.TAB)) {
            for ((action, repeat) in listOf(KeyEvent.ACTION_DOWN to 0, KeyEvent.ACTION_DOWN to 1,
                KeyEvent.ACTION_UP to 0)) {
                val key = event(action, KeyEvent.KEYCODE_META_LEFT, rawMeta, repeat)
                assertFalse(filter.dispatch(key, map(key, launcher = mode)))
            }
            assertFalse(map(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U), launcher = mode).consume)
        }
    }

    @Test
    fun editorLossAndRemovalCancelOnlyOwnedKeysWithoutReplayingUps() {
        val sent = mutableListOf<Int>()
        val cancelled = mutableListOf<Int?>()
        val filter = ClicksKeyFilter(mapper, { sent.add(it.keyCode) }, { true }, { cancelled.add(it) })
        fun dispatch(action: Int, code: Int): Boolean {
            val key = event(action, code)
            return filter.dispatch(key, map(key, launcher = SettingsManager.ClicksPowerButtonMode.SYM))
        }
        assertTrue(dispatch(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT))
        filter.endEditor()
        assertFalse(dispatch(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U))
        assertTrue(dispatch(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_META_LEFT))
        assertTrue(dispatch(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT))
        filter.removeDevice(24)
        assertFalse(dispatch(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_META_LEFT))
        assertEquals(listOf(24), cancelled)
        assertEquals(listOf(KeyEvent.KEYCODE_SYM, KeyEvent.KEYCODE_SYM), sent)
    }

    @Test
    fun releasingTheModifierFirstStillPairsTheForwardedLetter() {
        val sent = mutableListOf<Pair<Int, Int>>()
        val filter = ClicksKeyFilter(mapper, { sent.add(it.keyCode to it.action) }, { true }, {})
        fun dispatch(action: Int, code: Int) {
            val key = event(action, code)
            assertTrue(filter.dispatch(key, map(key, launcher = SettingsManager.ClicksPowerButtonMode.ALT)))
        }
        dispatch(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT)
        dispatch(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U)
        dispatch(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_META_LEFT)
        dispatch(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_U)
        assertEquals(listOf(KeyEvent.KEYCODE_ALT_LEFT to KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U to KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_ALT_LEFT to KeyEvent.ACTION_UP, KeyEvent.KEYCODE_U to KeyEvent.ACTION_UP), sent)
    }

    @Test
    fun rejectedChordCancelsHeldModifierAndSuppressesItsOrphanRelease() {
        val cancelled = mutableListOf<Int?>()
        val filter = ClicksKeyFilter(mapper, { it.keyCode == KeyEvent.KEYCODE_SYM }, { true }, { cancelled.add(it) })
        fun dispatch(action: Int, code: Int): Boolean {
            val key = event(action, code)
            return filter.dispatch(key, map(key, launcher = SettingsManager.ClicksPowerButtonMode.SYM))
        }
        assertTrue(dispatch(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT))
        assertFalse(dispatch(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U))
        assertFalse(dispatch(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_U))
        assertTrue(dispatch(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_META_LEFT))
        assertEquals(listOf(24), cancelled)
    }

    @Test
    fun revocationClearsHeldModifiersAndOrphanRepeatsCannotRearmThem() {
        val cancelled = mutableListOf<Int?>()
        val sent = mutableListOf<Int>()
        val filter = ClicksKeyFilter(mapper, { sent.add(it.keyCode) }, { true }, { cancelled.add(it) })
        fun dispatch(key: KeyEvent) = filter.dispatch(key, map(key, launcher = SettingsManager.ClicksPowerButtonMode.ALT))
        assertTrue(dispatch(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, rawMeta)))
        assertTrue(filter.hasHeldKeys(24))
        filter.reset()
        assertFalse(filter.hasHeldKeys(24))
        assertFalse(dispatch(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_META_LEFT, rawMeta, repeatCount = 1)))
        assertFalse(dispatch(event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U)))
        assertFalse(dispatch(event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_META_LEFT)))
        assertEquals(listOf<Int?>(null), cancelled)
        assertEquals(listOf(KeyEvent.KEYCODE_ALT_LEFT), sent)
    }

    private fun map(
        event: KeyEvent,
        red: SettingsManager.ClicksPowerButtonMode = SettingsManager.ClicksPowerButtonMode.NATIVE,
        launcher: SettingsManager.ClicksPowerButtonMode = SettingsManager.ClicksPowerButtonMode.NATIVE,
        alt: SettingsManager.ClicksPowerButtonMode = SettingsManager.ClicksPowerButtonMode.NATIVE,
        microphone: SettingsManager.ClicksPowerButtonMode = SettingsManager.ClicksPowerButtonMode.NATIVE
    ) = mapper.map(
        event = event,
        isClicksPowerKeyboard = true,
        redButtonMode = red,
        launcherButtonMode = launcher,
        altButtonMode = alt,
        microphoneButtonMode = microphone
    )

    private fun event(
        action: Int,
        keyCode: Int,
        metaState: Int = 0,
        repeatCount: Int = 0,
        eventTime: Long = 1_100L
    ) = KeyEvent(
        eventTime,
        eventTime,
        action,
        keyCode,
        repeatCount,
        metaState,
        24,
        0,
        0,
        InputDevice.SOURCE_KEYBOARD
    )

    /**
     * Keyboard button assigned to Alt in the Clicks app: the firmware sends HID Left Alt, which
     * Android reports as KEYCODE_ALT_LEFT (scan code 56) around the chorded letter.
     */
    private fun clicksAppAltChord(deviceId: Int): List<KeyEvent> {
        fun key(downTime: Long, eventTime: Long, action: Int, keyCode: Int, metaState: Int, scanCode: Int) =
            KeyEvent(downTime, eventTime, action, keyCode, 0, metaState, deviceId, scanCode, 0, InputDevice.SOURCE_KEYBOARD)
        return listOf(
            key(1_000L, 1_000L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, ALT_META, 56),
            key(1_040L, 1_040L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U, ALT_META, 22),
            key(1_040L, 1_090L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_U, ALT_META, 22),
            key(1_000L, 1_130L, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT, 0, 56)
        )
    }

    private companion object {
        const val rawMeta = KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
        const val ALT_META = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
    }
}
