package rocks.pkb.plektra.inputmethod

import android.view.KeyEvent
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.ExtractedTextRequest
import android.widget.EditText
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Robolectric
import org.robolectric.RuntimeEnvironment
import org.robolectric.util.ReflectionHelpers
import rocks.pkb.plektra.BuildConfig
import org.robolectric.Shadows.shadowOf
import rocks.pkb.plektra.SettingsManager
import org.robolectric.annotation.Config
import rocks.pkb.plektra.detectsMacMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShadowConnectedInputDevices::class])
class MacKeyboardShortcutsTest {
    private val command = KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
    private val option = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
    private val shift = KeyEvent.META_SHIFT_ON

    @After fun reset() = ShadowConnectedInputDevices.reset()

    @Test fun modeTestUsesOnlyModifiersOnExternalKeyboards() {
        val cmd = externalKey(KeyEvent.KEYCODE_META_LEFT, 0, command)
        assertNull(detectsMacMode(cmd))
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17, "MX Keys Mini Keyboard"))
        assertEquals(true, detectsMacMode(cmd))
        assertEquals(false, detectsMacMode(cmd, testingOption = true))
        assertEquals(true, detectsMacMode(externalKey(KeyEvent.KEYCODE_ALT_LEFT, 0, option), testingOption = true))
        assertNull(detectsMacMode(externalKey(KeyEvent.KEYCODE_SHIFT_LEFT, 0,
            shift or KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON)))
        assertEquals(false, detectsMacMode(externalKey(KeyEvent.KEYCODE_ALT_LEFT, 0, option)))
        assertEquals(true, detectsMacMode(externalKey(KeyEvent.KEYCODE_SHIFT_LEFT, 0, shift or command)))
        assertEquals(false, detectsMacMode(externalKey(KeyEvent.KEYCODE_SHIFT_RIGHT, 0, shift or option)))
        assertNull(detectsMacMode(externalKey(KeyEvent.KEYCODE_SHIFT_LEFT, 0, shift)))
        assertNull(detectsMacMode(externalKey(KeyEvent.KEYCODE_L, 0, option)))
        assertNull(detectsMacMode(externalKey(KeyEvent.KEYCODE_SHIFT_LEFT, 0, command or option)))
    }

    @Test fun commandFilterPairsUpsWithoutRepeatingAcrossEditorsOrDevices() {
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        val filter = HardwareShortcutFilter(RuntimeEnvironment.getApplication())
        val key = KeyEvent.KEYCODE_V
        var count = 0
        fun dispatch(event: KeyEvent) = filter.dispatch(event, inEditor = true) { count++; true }
        val down = externalKey(key, 0, command)
        val up = externalKey(key, 0, action = KeyEvent.ACTION_UP)
        assertFalse(dispatch(externalKey(key, 0, option)))
        assertTrue(dispatch(down))
        assertFalse(dispatch(externalKey(key, 0, device = 18, action = KeyEvent.ACTION_UP)))
        filter.endEditor()
        assertTrue(dispatch(KeyEvent.changeTimeRepeat(down, 2, 1)))
        assertEquals(1, count)
        assertTrue(dispatch(up))
        assertFalse(dispatch(up))
        assertTrue(dispatch(down))
        filter.removeDevice(17)
        assertFalse(dispatch(up))
        assertFalse(filter.dispatch(down, inEditor = true) { false })
        assertFalse(dispatch(up))
    }

    @Test fun metaOutsideEditorsHonorsAssignmentsAndIndependentTapPreference() {
        val context = RuntimeEnvironment.getApplication()
        val app = shadowOf(context)
        val filter = HardwareShortcutFilter(context)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        fun dispatch(event: KeyEvent, editor: Boolean = false) =
            filter.dispatch(event, editor) { false }
        val down = externalKey(KeyEvent.KEYCODE_META_LEFT, 0, command)
        val up = externalKey(KeyEvent.KEYCODE_META_LEFT, 0, action = KeyEvent.ACTION_UP)
        val space = externalKey(KeyEvent.KEYCODE_SPACE, 0, command)
        val release = externalKey(KeyEvent.KEYCODE_SPACE, 0, action = KeyEvent.ACTION_UP)
        assertFalse(dispatch(space))
        SettingsManager.setQuickLauncherMetaShortcuts(context, true)
        SettingsManager.setQuickLauncherMetaShortcutsInTextFields(context, false)
        assertFalse(dispatch(space, editor = true))
        assertFalse(dispatch(externalKey(KeyEvent.KEYCODE_SPACE, 0, command or shift)))
        assertFalse(dispatch(externalKey(KeyEvent.KEYCODE_SPACE, 0, command, device = 42)))
        assertFalse(dispatch(externalKey(KeyEvent.KEYCODE_W, 0, command)))
        SettingsManager.setQuickLauncherMetaTap(context, true)
        assertTrue(dispatch(down))
        assertNull(app.nextStartedActivity)
        assertTrue(dispatch(space))
        assertTrue(dispatch(up))
        assertTrue(dispatch(KeyEvent.changeTimeRepeat(space, 2, 1)))
        assertTrue(dispatch(release))
        assertTrue(app.nextStartedActivity.getBooleanExtra(QuickLauncherActivity.EXTRA_TOGGLE_REQUEST, false))
        assertNull(app.nextStartedActivity)
        SettingsManager.setQuickLauncherMetaSpace(context, false)
        assertFalse(dispatch(space))
        SettingsManager.setQuickLauncherMetaShortcuts(context, false)
        assertTrue(dispatch(down))
        assertFalse(dispatch(externalKey(KeyEvent.KEYCODE_W, 0, command)))
        assertTrue(dispatch(up))
        assertTrue(dispatch(down))
        assertTrue(dispatch(KeyEvent.changeFlags(up, KeyEvent.FLAG_CANCELED)))
        assertTrue(dispatch(down))
        assertFalse(dispatch(externalKey(KeyEvent.KEYCODE_W, 0, device = 18)))
        assertNull(app.nextStartedActivity)
        assertTrue(dispatch(up))
        assertTrue(app.nextStartedActivity.getBooleanExtra(QuickLauncherActivity.EXTRA_TOGGLE_REQUEST, false))
        assertFalse(dispatch(up))
    }

    @Test fun assignedPasteChordNeverFallsThroughToEditing() {
        val context = RuntimeEnvironment.getApplication()
        val filter = HardwareShortcutFilter(context)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        SettingsManager.setQuickLauncherMetaShortcuts(context, true)
        SettingsManager.setQuickLauncherMetaShortcutsInTextFields(context, true)
        val key = KeyEvent.KEYCODE_V
        SettingsManager.setQuickLauncherShortcut(context, key)
        val event = externalKey(key, 0, command)
        var edits = 0
        fun dispatch(allow: Boolean) = filter.dispatch(event, inEditor = true, allowLauncher = allow) {
            edits++
            true
        }
        assertFalse(dispatch(false))
        assertNull(shadowOf(context).nextStartedActivity)
        SettingsManager.setLauncherShortcut(context, key, "missing.test.app", "Unavailable")
        assertTrue(dispatch(true))
        assertTrue(filter.dispatch(externalKey(key, 0, action = KeyEvent.ACTION_UP), true) { false })
        assertEquals(0, edits)
        SettingsManager.setQuickLauncherMetaShortcutsInTextFields(context, false)
        assertTrue(dispatch(false))
        assertEquals(1, edits)
    }

    @Test fun globalFilterRoutesBuiltInAndClicksCommandsWithoutAnEditor() {
        if (!BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) return
        val context = RuntimeEnvironment.getApplication()
        val app = shadowOf(context)
        val builtIn = ShadowConnectedInputDevices.externalKeyboard(17).also {
            ReflectionHelpers.setField(it, "mIsExternal", false)
        }
        val clicks = ShadowConnectedInputDevices.externalKeyboard(18, "Power Keyboard-Test").also {
            shadowOf(it).setVendorId(2007)
        }
        ShadowConnectedInputDevices.devices = mapOf(17 to builtIn, 18 to clicks)
        assertTrue(DeviceSpecific.isClicksPowerKeyboard(clicks))
        SettingsManager.setQuickLauncherMetaShortcuts(context, true)
        SettingsManager.setClicksMetaButtonMode(context, SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER)
        val controller = Robolectric.buildService(ClicksLauncherButtonAccessibilityService::class.java).create()
        val service = controller.get()
        fun dispatch(key: Int, device: Int, action: Int = KeyEvent.ACTION_DOWN): Boolean {
            val event = externalKey(key, 0, if (action == KeyEvent.ACTION_DOWN) command else 0, device, action)
            // Robolectric stores InputEvent.device independently from InputDevice.getDevice(id).
            shadowOf(event).setDevice(ShadowConnectedInputDevices.devices.getValue(device))
            return ReflectionHelpers.callInstanceMethod(service, "onKeyEvent",
                ReflectionHelpers.ClassParameter.from(KeyEvent::class.java, event))
        }
        try {
            val space = KeyEvent.KEYCODE_SPACE
            val meta = KeyEvent.KEYCODE_META_LEFT
            assertFalse(dispatch(space, 17))
            // Simulate the bound Android filter after granting just the Clicks permission.
            ReflectionHelpers.setField(service, "filtering", true)
            ReflectionHelpers.setField(service, "clicksAllowed", true)
            assertFalse(dispatch(space, 17))
            ReflectionHelpers.setField(service, "editingAllowed", true)
            assertFalse(dispatch(space, 17))
            assertNull(app.nextStartedActivity)
            ReflectionHelpers.setField(service, "launcherAllowed", true)
            assertTrue(dispatch(space, 17))
            assertTrue(dispatch(space, 17, KeyEvent.ACTION_UP))
            assertTrue(app.nextStartedActivity.getBooleanExtra(QuickLauncherActivity.EXTRA_TOGGLE_REQUEST, false))
            assertEquals(SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER, SettingsManager.getClicksMetaButtonMode(service))
            assertTrue(dispatch(meta, 18))
            assertNull(app.nextStartedActivity)
            assertTrue(dispatch(space, 18))
            assertTrue(dispatch(space, 18, KeyEvent.ACTION_UP))
            assertTrue(dispatch(meta, 18, KeyEvent.ACTION_UP))
            assertTrue(app.nextStartedActivity.getBooleanExtra(QuickLauncherActivity.EXTRA_TOGGLE_REQUEST, false))
            assertNull(app.nextStartedActivity)
        } finally {
            controller.destroy()
        }
    }

    @Test fun paragraphMovementPreservesAnchorAndEditorOffset() {
        val snapshot = ExtractedText().apply {
            text = "one\ntwo\nthree"
            startOffset = 100
            selectionStart = 5
            selectionEnd = 5
        }
        val editor = object : BaseInputConnection(EditText(RuntimeEnvironment.getApplication()), true) {
            override fun getExtractedText(request: ExtractedTextRequest?, flags: Int) = snapshot
            override fun setSelection(start: Int, end: Int): Boolean {
                snapshot.selectionStart = start - snapshot.startOffset
                snapshot.selectionEnd = end - snapshot.startOffset
                return true
            }
        }
        fun move(key: Int, meta: Int, start: Int, end: Int) {
            assertTrue(MacKeyboardShortcuts.handle(externalKey(key, 0, meta), "qwertz", editor))
            assertEquals(start, snapshot.selectionStart)
            assertEquals(end, snapshot.selectionEnd)
        }
        move(KeyEvent.KEYCODE_DPAD_UP, option or shift, 5, 4)
        move(KeyEvent.KEYCODE_DPAD_UP, option or shift, 5, 0)
        move(KeyEvent.KEYCODE_DPAD_DOWN, option, 3, 3)
        move(KeyEvent.KEYCODE_DPAD_DOWN, option, 7, 7)
        move(KeyEvent.KEYCODE_DPAD_DOWN, option, 13, 13)
        move(KeyEvent.KEYCODE_DPAD_DOWN, option, 13, 13)
    }

    @Test fun commandChordsRespectTheLayoutAndLeaveOtherShortcutsAlone() {
        val actions = mutableListOf<Int>()
        val keys = mutableListOf<KeyEvent>()
        val editor = object : BaseInputConnection(EditText(RuntimeEnvironment.getApplication()), true) {
            override fun performContextMenuAction(id: Int) = actions.add(id)
            override fun sendKeyEvent(event: KeyEvent) = keys.add(event)
        }
        fun send(key: Int, meta: Int, scan: Int = 0, layout: String = "qwertz") =
            MacKeyboardShortcuts.handle(externalKey(key, 0, meta, scan = scan), layout, editor)
        assertFalse(send(KeyEvent.KEYCODE_C, command or shift))
        assertFalse(send(KeyEvent.KEYCODE_C, KeyEvent.META_CTRL_ON))
        assertFalse(send(KeyEvent.KEYCODE_X, option or command))
        assertFalse(send(KeyEvent.KEYCODE_Z, command, 44))
        assertFalse(send(KeyEvent.KEYCODE_Y, command, 21, "qwerty"))
        assertTrue(send(KeyEvent.KEYCODE_Z, command, 44, "qwerty"))
        assertTrue(send(KeyEvent.KEYCODE_A, command))
        assertTrue(send(KeyEvent.KEYCODE_C, command))
        assertTrue(send(KeyEvent.KEYCODE_V, command))
        assertTrue(send(KeyEvent.KEYCODE_X, command))
        assertEquals(listOf(android.R.id.undo, android.R.id.selectAll, android.R.id.copy,
            android.R.id.paste, android.R.id.cut), actions)
        assertTrue(send(KeyEvent.KEYCODE_DPAD_RIGHT, command or shift))
        assertTrue(send(KeyEvent.KEYCODE_DPAD_UP, command))
        assertTrue(send(KeyEvent.KEYCODE_DEL, option))
        assertEquals(listOf(KeyEvent.KEYCODE_MOVE_END, KeyEvent.KEYCODE_MOVE_HOME, KeyEvent.KEYCODE_DEL),
            keys.filter { it.action == KeyEvent.ACTION_DOWN }.map { it.keyCode })
        assertEquals(6, keys.size)
        assertTrue(keys.take(2).all { it.isShiftPressed && !it.isCtrlPressed })
        assertTrue(keys.drop(2).all { it.isCtrlPressed && !it.isShiftPressed })
    }
}
