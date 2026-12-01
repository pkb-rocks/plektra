package rocks.pkb.plektra.inputmethod

import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.data.layout.LayoutMapping
import rocks.pkb.plektra.data.layout.TapMapping
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.SettingLinkRegistry
import rocks.pkb.plektra.SettingsManager
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MultiTapControllerTest {

    private lateinit var controller: MultiTapController
    private lateinit var recorder: RecordingInputConnection
    private lateinit var inputConnection: InputConnection

    private val multiTapMapping = LayoutMapping(
        lowercase = "a",
        uppercase = "A",
        multiTapEnabled = true,
        taps = listOf(
            TapMapping(lowercase = "a", uppercase = "A"),
            TapMapping(lowercase = "ä", uppercase = "Ä")
        )
    )

    @Before
    fun setUp() {
        controller = MultiTapController(
            handler = Handler(Looper.getMainLooper()),
            timeoutMs = 400L
        )
        recorder = RecordingInputConnection()
        inputConnection = recorder.asProxy()
    }

    @Test
    fun `first tap commits first variant and starts cycle`() {
        val result = controller.handleTap(
            keyCode = KeyEvent.KEYCODE_A,
            mapping = multiTapMapping,
            useUppercase = false,
            inputConnection = inputConnection
        )

        assertTrue(result.handled)
        assertEquals("a", result.committedText)
        assertFalse(result.replacedInWindow)
        assertEquals(listOf("a"), recorder.committedTexts)
        assertTrue(controller.state.active)
        assertEquals(KeyEvent.KEYCODE_A, controller.state.lastKeyCode)
        assertEquals(0, controller.state.tapIndex)
    }

    @Test
    fun `second tap within timeout replaces previous character and cycles variant`() {
        controller.handleTap(
            keyCode = KeyEvent.KEYCODE_A,
            mapping = multiTapMapping,
            useUppercase = false,
            inputConnection = inputConnection
        )

        val result = controller.handleTap(
            keyCode = KeyEvent.KEYCODE_A,
            mapping = multiTapMapping,
            useUppercase = false,
            inputConnection = inputConnection
        )

        assertTrue(result.handled)
        assertEquals("ä", result.committedText)
        assertTrue(result.replacedInWindow)
        assertEquals(1, recorder.deleteSurroundingTextCalls)
        assertEquals(listOf(1 to 0), recorder.deleteSurroundingTextArgs)
        assertEquals(listOf("a", "ä"), recorder.committedTexts)
        assertEquals(1, controller.state.tapIndex)
    }

    @Test
    fun `tap after timeout starts new cycle instead of replacing`() {
        controller.handleTap(
            keyCode = KeyEvent.KEYCODE_A,
            mapping = multiTapMapping,
            useUppercase = false,
            inputConnection = inputConnection
        )

        shadowOf(Looper.getMainLooper()).idleFor(450, TimeUnit.MILLISECONDS)

        val result = controller.handleTap(
            keyCode = KeyEvent.KEYCODE_A,
            mapping = multiTapMapping,
            useUppercase = false,
            inputConnection = inputConnection
        )

        assertTrue(result.handled)
        assertEquals("a", result.committedText)
        assertFalse(result.replacedInWindow)
        assertEquals(0, recorder.deleteSurroundingTextCalls)
        assertEquals(listOf("a", "a"), recorder.committedTexts)
        assertEquals(0, controller.state.tapIndex)
    }

    @Test
    fun `non multitap mapping is ignored`() {
        val plainMapping = LayoutMapping(lowercase = "x", uppercase = "X")

        val result = controller.handleTap(
            keyCode = KeyEvent.KEYCODE_X,
            mapping = plainMapping,
            useUppercase = false,
            inputConnection = inputConnection
        )

        assertFalse(result.handled)
        assertEquals(null, result.committedText)
        assertFalse(controller.state.active)
        assertTrue(recorder.committedTexts.isEmpty())
    }

    @Test
    fun `default multitap timeout is 400 ms and custom value persists with clamping`() {
        val context = RuntimeEnvironment.getApplication()
        assertEquals(MultiTapController.TIMEOUT_MS, SettingsManager.getMultiTapTimeoutMs(context))
        assertEquals(400L, SettingsManager.getMultiTapTimeoutMs(context))

        SettingsManager.setMultiTapTimeoutMs(context, 240L)
        assertEquals(240L, SettingsManager.getMultiTapTimeoutMs(context))

        SettingsManager.setMultiTapTimeoutMs(context, 10L)
        assertEquals(SettingsManager.getMinMultiTapTimeoutMs(), SettingsManager.getMultiTapTimeoutMs(context))

        SettingsManager.setMultiTapTimeoutMs(context, 5000L)
        assertEquals(SettingsManager.getMaxMultiTapTimeoutMs(), SettingsManager.getMultiTapTimeoutMs(context))
    }

    @Test
    fun `configured shorter timeout cycles inside window and starts new char outside`() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setMultiTapTimeoutMs(context, 240L)

        var nowMs = 10_000L
        val dynamicController = MultiTapController(
            handler = Handler(Looper.getMainLooper()),
            timeoutMsProvider = { SettingsManager.getMultiTapTimeoutMs(context) },
            clockMs = { nowMs }
        )

        val first = dynamicController.handleTap(KeyEvent.KEYCODE_A, multiTapMapping, false, inputConnection)
        assertEquals("a", first.committedText)
        assertFalse(first.replacedInWindow)

        // 200 ms later (inside 240 ms window): replaces and cycles to "ä"
        nowMs += 200L
        shadowOf(Looper.getMainLooper()).idleFor(200, TimeUnit.MILLISECONDS)
        val second = dynamicController.handleTap(KeyEvent.KEYCODE_A, multiTapMapping, false, inputConnection)
        assertEquals("ä", second.committedText)
        assertTrue(second.replacedInWindow)

        // 260 ms later (outside 240 ms window, though inside legacy 400 ms): starts a new "a"
        nowMs += 260L
        shadowOf(Looper.getMainLooper()).idleFor(260, TimeUnit.MILLISECONDS)
        val third = dynamicController.handleTap(KeyEvent.KEYCODE_A, multiTapMapping, false, inputConnection)
        assertEquals("a", third.committedText)
        assertFalse(third.replacedInWindow)
        assertEquals(1, recorder.deleteSurroundingTextCalls)
        assertEquals(listOf("a", "ä", "a"), recorder.committedTexts)
    }

    @Test
    fun `changing timeout setting live updates subsequent multi-tap windows`() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setMultiTapTimeoutMs(context, 600L)

        var nowMs = 20_000L
        val dynamicController = MultiTapController(
            handler = Handler(Looper.getMainLooper()),
            timeoutMsProvider = { SettingsManager.getMultiTapTimeoutMs(context) },
            clockMs = { nowMs }
        )

        dynamicController.handleTap(KeyEvent.KEYCODE_A, multiTapMapping, false, inputConnection)

        // 500 ms later (outside default 400 ms, inside configured 600 ms): cycles to "ä"
        nowMs += 500L
        shadowOf(Looper.getMainLooper()).idleFor(500, TimeUnit.MILLISECONDS)
        val cycled = dynamicController.handleTap(KeyEvent.KEYCODE_A, multiTapMapping, false, inputConnection)
        assertEquals("ä", cycled.committedText)
        assertTrue(cycled.replacedInWindow)

        // 650 ms later (outside 600 ms): starts a new character
        nowMs += 650L
        shadowOf(Looper.getMainLooper()).idleFor(650, TimeUnit.MILLISECONDS)
        val fresh = dynamicController.handleTap(KeyEvent.KEYCODE_A, multiTapMapping, false, inputConnection)
        assertEquals("a", fresh.committedText)
        assertFalse(fresh.replacedInWindow)
    }

    @Test
    fun `multi-tap timeout setting link is registered`() {
        val entry = SettingLinkRegistry.byId("hardware.multi_tap_timeout")
        assertTrue(entry != null)
    }

    private class RecordingInputConnection {
        val committedTexts = mutableListOf<String>()
        var deleteSurroundingTextCalls = 0
        val deleteSurroundingTextArgs = mutableListOf<Pair<Int, Int>>()

        fun asProxy(): InputConnection {
            return Proxy.newProxyInstance(
                InputConnection::class.java.classLoader,
                arrayOf(InputConnection::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "commitText" -> {
                        val text = args?.getOrNull(0)?.toString()
                        if (text != null) committedTexts += text
                        true
                    }
                    "deleteSurroundingText" -> {
                        deleteSurroundingTextCalls++
                        val before = args?.getOrNull(0) as? Int ?: 0
                        val after = args.getOrNull(1) as? Int ?: 0
                        deleteSurroundingTextArgs += before to after
                        true
                    }
                    "beginBatchEdit", "endBatchEdit", "finishComposingText" -> true
                    else -> defaultValue(method.returnType)
                }
            } as InputConnection
        }

        private fun defaultValue(type: Class<*>): Any? {
            return when {
                type == Boolean::class.javaPrimitiveType -> false
                type == Int::class.javaPrimitiveType -> 0
                type == Long::class.javaPrimitiveType -> 0L
                type == Float::class.javaPrimitiveType -> 0f
                type == Double::class.javaPrimitiveType -> 0.0
                type == Short::class.javaPrimitiveType -> 0.toShort()
                type == Byte::class.javaPrimitiveType -> 0.toByte()
                type == Char::class.javaPrimitiveType -> 0.toChar()
                else -> null
            }
        }
    }
}
