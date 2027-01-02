package rocks.pkb.plektra.inputmethod

import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.runtime.mutableStateOf
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.util.ReflectionHelpers
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.InputContextState

/** Arrows from the P26's touch-sensitive keys, as they arrive at the keyboard service. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShadowConnectedInputDevices::class])
class TouchArrowFilterServiceTest {
    private lateinit var service: PhysicalKeyboardInputMethodService
    private val arrow = KeyEvent.KEYCODE_DPAD_LEFT
    private val arrows = mutableListOf<String>()
    private val debugView = mutableStateOf<KeyboardEventTracker.KeyEventInfo?>(null)
    private val dropped = listOf("KEY_DOWN_SUPPRESSED", "KEY_UP_SUPPRESSED")

    @Before fun setUp() {
        SettingsManager.getPreferences(RuntimeEnvironment.getApplication()).edit().clear().commit()
        DeviceSpecific.clearTestOverrides()
        connectTouchDevice(external = false)
        service = Robolectric.buildService(PhysicalKeyboardInputMethodService::class.java).create().get()
        focus(InputType.TYPE_CLASS_TEXT)
        KeyboardEventTracker.registerState(debugView)
    }

    @After fun tearDown() {
        KeyboardEventTracker.unregisterState()
        service.onDestroy()
        ShadowConnectedInputDevices.reset()
        DeviceSpecific.clearTestOverrides()
    }

    private fun connectTouchDevice(external: Boolean) {
        ShadowConnectedInputDevices.devices = mapOf(3 to "P26-keyboard", 6 to "touch_kbd").mapValues { (id, name) ->
            ShadowConnectedInputDevices.externalKeyboard(id, name).also {
                ReflectionHelpers.setField(it, "mIsExternal", external)
            }
        }
    }

    private fun focus(type: Int) {
        val info = EditorInfo().apply { inputType = type; packageName = "plektra.test" }
        val connection = mock(InputConnection::class.java)
        ReflectionHelpers.setField(service, "mInputConnection", connection)
        ReflectionHelpers.setField(service, "mStartedInputConnection", connection)
        ReflectionHelpers.setField(service, "mInputEditorInfo", info)
        ReflectionHelpers.setField(service, "inputContextState", InputContextState.fromEditorInfo(info))
    }

    private fun send(key: Int, device: Int, action: Int, at: Long): Boolean {
        val event = KeyEvent(at, at, action, key, 0, 0, device, 0)
        debugView.value = null
        val handled =
            if (action == KeyEvent.ACTION_DOWN) service.onKeyDown(key, event) else service.onKeyUp(key, event)
        debugView.value?.takeIf { it.origin == "touch_arrows" }?.let { arrows += it.action }
        return handled
    }

    private fun type(at: Long) {
        send(KeyEvent.KEYCODE_A, 3, KeyEvent.ACTION_DOWN, at)
        send(KeyEvent.KEYCODE_A, 3, KeyEvent.ACTION_UP, at + 50)
    }

    private fun swipe(at: Long) {
        send(arrow, 6, KeyEvent.ACTION_DOWN, at)
        send(arrow, 6, KeyEvent.ACTION_UP, at + 10)
    }

    @Test fun arrowWhileTypingIsConsumedAndReported() {
        type(1_000)
        assertTrue(send(arrow, 6, KeyEvent.ACTION_DOWN, 1_100))
        assertTrue(send(arrow, 6, KeyEvent.ACTION_UP, 1_110))
        assertEquals(dropped, arrows)
    }

    @Test fun swipeAfterAPausePasses() {
        type(1_000)
        swipe(1_700)
        assertEquals(emptyList<String>(), arrows)
    }

    @Test fun externalKeyboardKeepsItsArrows() {
        connectTouchDevice(external = true)
        type(1_000)
        swipe(1_100)
        assertEquals(emptyList<String>(), arrows)
    }

    @Test fun screenWithoutATextFieldKeepsItsArrows() {
        type(1_000)
        focus(InputType.TYPE_NULL)
        swipe(1_100)
        assertEquals(emptyList<String>(), arrows)
    }

    @Test fun releaseIsDroppedAfterTheFieldCloses() {
        type(1_000)
        send(arrow, 6, KeyEvent.ACTION_DOWN, 1_100)
        focus(InputType.TYPE_NULL)
        assertTrue(send(arrow, 6, KeyEvent.ACTION_UP, 1_110))
        assertEquals(dropped, arrows)
    }

    @Test fun restartingTheSameFieldKeepsTheWindowButANewFieldDoesNot() {
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT; packageName = "plektra.test" }
        type(1_000)
        service.onStartInput(info, true)
        swipe(1_100)
        assertEquals(dropped, arrows)
        service.onStartInput(info, false)
        swipe(1_200)
        assertEquals(dropped, arrows)
    }
}
