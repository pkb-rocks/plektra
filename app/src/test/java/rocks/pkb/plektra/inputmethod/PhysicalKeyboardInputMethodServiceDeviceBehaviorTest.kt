package rocks.pkb.plektra.inputmethod

import rocks.pkb.plektra.data.emoji.EmojiAvailability
import rocks.pkb.plektra.inputmethod.expansion.EmojiShortcodeSource
import rocks.pkb.plektra.inputmethod.expansion.ExpansionActivationPolicy
import rocks.pkb.plektra.inputmethod.expansion.ExpansionPresentation
import rocks.pkb.plektra.inputmethod.expansion.TextExpansionController
import android.os.SystemClock
import android.text.InputType
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.AltModifierBinding
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.SymPagesConfig
import rocks.pkb.plektra.clipboard.ClipboardHistoryEntry
import rocks.pkb.plektra.clipboard.ClipboardHistoryManager
import rocks.pkb.plektra.clipboard.ClipboardTestStore
import rocks.pkb.plektra.clipboard.NormalDetailPalette
import rocks.pkb.plektra.clipboard.NormalEntryDetailOverlay
import rocks.pkb.plektra.inputmethod.ui.ClipboardHistoryView
import rocks.pkb.plektra.core.InputContextState
import rocks.pkb.plektra.core.ModifierStateController
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment
import org.robolectric.android.controller.ServiceController
import java.lang.reflect.Field
import java.lang.reflect.Proxy

/** 🚀, two UTF-16 units: the app caret moves by two when the picker types it. */
private const val ROCKET = "\uD83D\uDE80"

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PhysicalKeyboardInputMethodServiceDeviceBehaviorTest {

    private lateinit var service: PhysicalKeyboardInputMethodService
    private lateinit var serviceController: ServiceController<PhysicalKeyboardInputMethodService>
    private lateinit var recorder: RecordingInputConnection
    private lateinit var inputConnection: InputConnection
    private lateinit var editorInfo: EditorInfo

    @Before
    fun setUp() {
        val context = RuntimeEnvironment.getApplication()
        DeviceSpecific.clearTestOverrides()
        SettingsManager.setSymPagesConfig(context, SymPagesConfig())
        SettingsManager.resetSymMappings(context)
        SettingsManager.resetSymMappingsPage2(context)
        SettingsManager.setStaticVariationBarLayerStickyEnabled(context, true)
        SettingsManager.setAutoCapitalizeFirstLetter(context, true)
        SettingsManager.setAutoCapitalizeAfterPeriod(context, true)
        SettingsManager.setAutoCapitalizeRespectManualShiftOff(context, true)
        SettingsManager.setAutoCapitalizeRestrictedFields(context, false)
        SettingsManager.setPhysicalKeyboardProfileOverride(context, "auto")
        SettingsManager.setAltModifierBinding(context, AltModifierBinding.DeviceSym)
        SettingsManager.setAppEnterBehaviorEnabled(context, true)
        SettingsManager.setAppEnterBehaviorPreset(
            context,
            SettingsManager.ENTER_BEHAVIOR_PRESET_ENTER_SEND_SHIFT_NEWLINE
        )
        SettingsManager.setAppEnterBehaviorOverrides(context, emptyList())
        AutoCorrector.acceptLastCorrection()
        AutoCorrector.clearRejectedWords()

        serviceController = Robolectric.buildService(PhysicalKeyboardInputMethodService::class.java).create()
        service = serviceController.get()

        recorder = RecordingInputConnection()
        inputConnection = recorder.asProxy()
        editorInfo = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT
            packageName = "rocks.pkb.plektra.test"
        }

        // Inject active editable-field context so onKeyDown/onKeyUp run the same path as on device.
        setField(service, "mInputConnection", inputConnection)
        setField(service, "mStartedInputConnection", inputConnection)
        setField(service, "mInputEditorInfo", editorInfo)
        setField(service, "isInputViewActive", true)
        setField(service, "inputContextState", InputContextState.fromEditorInfo(editorInfo))
    }

    @Test
    fun fullInputViewDefersTheCandidatesLayoutUntilItIsRequested() {
        val bars = getField<CandidatesBarController>(service, "candidatesBarController")
        val candidates = getField<StatusBarController>(bars, "candidatesStatusBar")
        assertFalse(SettingsManager.getExperimentalCandidatesViewEnabled(service))
        service.onCreateInputView()
        assertTrue(getField<StatusBarController>(bars, "inputStatusBar").getLayout() != null)
        assertEquals(null, candidates.getLayout())

        SettingsManager.setSoftwareKeyboardMode(service, SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE)
        SettingsManager.setExperimentalCandidatesViewEnabled(service, true)
        val view = checkNotNull(service.onCreateCandidatesView())
        assertTrue(candidates.getLayout() === view)
        assertTrue(view.height != 0 || view.layoutParams.height != 0)
        SettingsManager.setExperimentalCandidatesViewEnabled(service, false)
        service.onCreateInputView()
        assertEquals(0, view.layoutParams.height)
    }

    @Test
    fun staticVariationRowDoesNotReadTheCursorAndSwitchingBackUsesFreshText() {
        SettingsManager.setStatusBarVariationsEnabled(service, true)
        SettingsManager.setStaticVariationBarModeEnabled(service, false)
        val render = service.javaClass.getDeclaredMethod("updateStatusBarText").apply { isAccessible = true }
        val state = VariationStateController(mapOf('a' to listOf("ä"), 'o' to listOf("ö")))
        setField(service, "variationStateController", state)
        var cursor = "a"
        var reads = 0
        val editor = object : android.view.inputmethod.InputConnectionWrapper(inputConnection, false) {
            override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
                if (n == 1) reads++
                return cursor
            }
        }
        setField(service, "mInputConnection", editor)
        setField(service, "mStartedInputConnection", editor)
        render.invoke(service)
        assertEquals(listOf("ä"), state.snapshot().variations)
        SettingsManager.setStaticVariationBarModeEnabled(service, true)
        cursor = "o"
        reads = 0
        repeat(3) { render.invoke(service) }
        assertEquals(0, reads)
        SettingsManager.setStaticVariationBarModeEnabled(service, false)
        render.invoke(service)
        assertEquals(listOf("ö"), state.snapshot().variations)
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun delayedExternalCommitRefreshesVariationsUponConfirmation() {
        val main = shadowOf(android.os.Looper.getMainLooper())
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        try {
            useLayout("qwertz")
            SettingsManager.setStatusBarVariationsEnabled(service, true)
            SettingsManager.setStaticVariationBarModeEnabled(service, false)
            main.idleFor(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            val state = VariationStateController(mapOf('a' to listOf("ä"), 'o' to listOf("ö")))
            setField(service, "variationStateController", state)
            var cursor = "a"
            val editor = object : android.view.inputmethod.InputConnectionWrapper(inputConnection, false) {
                override fun getTextBeforeCursor(n: Int, flags: Int) = cursor
            }
            setField(service, "mInputConnection", editor)
            setField(service, "mStartedInputConnection", editor)
            val key = KeyEvent.KEYCODE_O
            assertTrue(service.onKeyDown(key, externalKey(key, 'o'.code, scan = 24)))
            assertTrue(service.onKeyUp(key, externalKey(key, 0, action = KeyEvent.ACTION_UP, scan = 24)))
            main.idleFor(55, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals(listOf("ä"), state.snapshot().variations)
            cursor = "o"
            service.onUpdateSelection(1, 1, 2, 2, -1, -1)
            main.idleFor(55, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals(listOf("ö"), state.snapshot().variations)
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun standardKeyboardResolvesTheDeviceOncePerKeyEdge() {
        val devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        var reads = 0
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = object : Map<Int, android.view.InputDevice> by devices {
            override fun get(key: Int): android.view.InputDevice? {
                if (key == 17) reads++
                return devices[key]
            }
        }
        try {
            useLayout("qwertz")
            val key = KeyEvent.KEYCODE_Y
            val down = externalKey(key, 'y'.code, scan = 21)
            val up = externalKey(key, 0, action = KeyEvent.ACTION_UP, scan = 21)
            reads = 0
            assertTrue(service.onKeyDown(key, down))
            val downReads = reads
            assertTrue(service.onKeyUp(key, up))
            assertEquals(listOf("z"), recorder.committedTexts)
            assertEquals(listOf(1, 1), listOf(downReads, reads - downReads))
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun externalPunctuationUpdatesVariationsImmediatelyAfterCommit() {
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        try {
            SettingsManager.setStatusBarVariationsEnabled(service, true)
            SettingsManager.setStaticVariationBarModeEnabled(service, false)
            useLayout("qwertz")
            val main = shadowOf(android.os.Looper.getMainLooper())
            main.idleFor(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            var cursorReads = 0
            val editor = object : android.view.inputmethod.InputConnectionWrapper(inputConnection, false) {
                override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence? {
                    if (n == 1 && recorder.committedTexts.isNotEmpty()) cursorReads++
                    return super.getTextBeforeCursor(n, flags)
                }
            }
            setField(service, "mInputConnection", editor)
            setField(service, "mStartedInputConnection", editor)
            val key = KeyEvent.KEYCODE_PERIOD
            assertTrue(service.onKeyDown(key, externalKey(key, '.'.code, scan = 52)))
            assertEquals(listOf("."), recorder.committedTexts)
            assertEquals(1, cursorReads)
            assertTrue(service.onKeyUp(key, externalKey(key, 0, action = KeyEvent.ACTION_UP, scan = 52)))
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    fun keyAndSelectionRefreshShareFirstDeadlineWithoutDelayingInput() {
        val main = shadowOf(android.os.Looper.getMainLooper())
        main.idleFor(200, java.util.concurrent.TimeUnit.MILLISECONDS)
        fun pending() = getField<Runnable?>(service, "pendingStatusBarUpdate")
        fun type(key: Int, time: Long) {
            service.onKeyDown(key, keyEvent(KeyEvent.ACTION_DOWN, key, time, time))
            service.onKeyUp(key, keyEvent(KeyEvent.ACTION_UP, key, time, time + 1))
        }

        assertEquals("Unexpected pending work from setup", null, pending())
        type(KeyEvent.KEYCODE_A, 1000)
        val first = checkNotNull(pending())
        android.os.SystemClock.sleep(30)
        assertTrue("Callback expired before the first deadline", first === pending())
        type(KeyEvent.KEYCODE_B, 1030)
        assertTrue("Second key rescheduled the callback", first === pending())
        service.onUpdateSelection(2, 2, 4, 4, -1, -1)
        assertEquals("ab", recorder.committedTexts.joinToString("").lowercase())
        assertTrue(first === pending())
        val handler = getField<android.os.Handler>(service, "uiHandler")
        assertTrue(handler.hasCallbacks(first))
        main.idleFor(21, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertFalse(handler.hasCallbacks(first))
        assertTrue(first !== pending())

        type(KeyEvent.KEYCODE_C, 1070)
        assertTrue(pending() != null)
        service.onFinishInput()
        assertEquals(null, pending())
    }

    @Test
    fun returningFromDictationPermissionCannotStartInAnotherEditor() {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).denyPermissions(android.Manifest.permission.RECORD_AUDIO)
        val start = service.javaClass.getDeclaredMethod("startSpeechRecognition").apply { isAccessible = true }
        val receiver = getField<android.content.BroadcastReceiver>(service, "permissionResultReceiver")
        val granted = android.content.Intent(PermissionRequestActivity.ACTION_PERMISSION_GRANTED)
        for (finishFirst in listOf(false, true)) {
            start.invoke(service)
            assertEquals(PermissionRequestActivity::class.java.name, shadowOf(app).nextStartedActivity.component?.className)
            if (finishFirst) service.onFinishInput()
            service.onStartInput(editorInfo, false)
            receiver.onReceive(service, granted)
            // With the microphone still unavailable a stale retry would reopen the request.
            assertEquals(null, shadowOf(app).nextStartedActivity)
        }
    }

    @After
    fun tearDown() {
        try {
            if (::serviceController.isInitialized) serviceController.destroy()
        } finally {
            DeviceSpecific.clearTestOverrides()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun configuredLauncherChordsOverrideOnlyAssignedOptionKeys() {
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        try {
            useLayout("german_mac_qwertz")
            SettingsManager.setQuickLauncherAltShortcutsOutsideTextFields(service, true)
            SettingsManager.setQuickLauncherAltSpaceInTextFields(service, true)
            SettingsManager.setQuickLauncherShortcut(service, KeyEvent.KEYCODE_SPACE)
            SettingsManager.setMacShortcutsEnabled(service, true)
            assertFalse(SettingsManager.getQuickLauncherMetaShortcuts(service))
            SettingsManager.setQuickLauncherMetaShortcuts(service, true)
            val app = shadowOf(RuntimeEnvironment.getApplication())
            val left = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            val right = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
            val meta = KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
            fun type(key: Int, scan: Int, modifier: Int, launch: Boolean) {
                val down = externalKey(key, 0, modifier, scan = scan)
                assertTrue(service.onKeyDown(key, down))
                if (launch) {
                    assertTrue(service.onKeyDown(key, KeyEvent.changeTimeRepeat(down, 2, 1)))
                    assertTrue(app.nextStartedActivity?.getBooleanExtra(QuickLauncherActivity.EXTRA_TOGGLE_REQUEST, false) == true)
                }
                assertTrue(service.onKeyUp(key, externalKey(key, 0, action = KeyEvent.ACTION_UP, scan = scan)))
                assertEquals(null, app.nextStartedActivity)
            }
            for (modifier in listOf(left, right, meta)) type(KeyEvent.KEYCODE_SPACE, 57, modifier, true)
            type(KeyEvent.KEYCODE_W, 17, left, false)
            type(KeyEvent.KEYCODE_L, 38, right, false)
            SettingsManager.setQuickLauncherShortcut(service, KeyEvent.KEYCODE_W)
            type(KeyEvent.KEYCODE_W, 17, left, true)
            SettingsManager.setQuickLauncherAltShortcutsInTextFields(service, false)
            type(KeyEvent.KEYCODE_W, 17, right, false)
            type(KeyEvent.KEYCODE_SPACE, 57, left, false)
            assertEquals("∑@∑\u00a0", recorder.committedTexts.joinToString(""))
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun nativeMacExemptionKeepsLayoutAndModifierEdges() {
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        try {
            useLayout("german_mac_qwertz")
            setField(service, "mInputStarted", true)
            SettingsManager.setExternalLayoutShortcutsEnabled(service, true)
            SettingsManager.setMacShortcutsEnabled(service, true)
            SettingsManager.setNativeMacApps(service, setOf(editorInfo.packageName))
            val meta = KeyEvent.META_META_ON
            val filter = HardwareShortcutFilter(service)
            fun filtered(code: Int, scan: Int, action: Int) =
                filter.dispatch(externalKey(code, 0, meta, action = action, scan = scan), inEditor = true,
                    allowLauncher = false, edit = service::dispatchMacCommand)
            assertTrue(filtered(KeyEvent.KEYCODE_META_LEFT, 125, KeyEvent.ACTION_DOWN))
            val commands = listOf(KeyEvent.KEYCODE_C to 46, KeyEvent.KEYCODE_F to 33, KeyEvent.KEYCODE_PLUS to 27,
                KeyEvent.KEYCODE_MINUS to 53)
            for ((code, scan) in commands) {
                val physical = when (scan) {
                    27 -> KeyEvent.KEYCODE_RIGHT_BRACKET
                    53 -> KeyEvent.KEYCODE_SLASH
                    else -> code
                }
                assertTrue(filtered(physical, scan, KeyEvent.ACTION_DOWN))
                assertTrue(filtered(physical, scan, KeyEvent.ACTION_UP))
                assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), recorder.sentKeyEvents.takeLast(2).map { it.action })
                assertTrue(recorder.sentKeyEvents.takeLast(2).all { it.keyCode == code && it.metaState == meta })
            }
            assertFalse(filtered(KeyEvent.KEYCODE_TAB, 15, KeyEvent.ACTION_DOWN))
            assertTrue(filtered(KeyEvent.KEYCODE_META_LEFT, 125, KeyEvent.ACTION_UP))
            assertEquals(2 + 2 * commands.size, recorder.sentKeyEvents.size)
            assertEquals(KeyEvent.KEYCODE_META_LEFT, recorder.sentKeyEvents.first().keyCode)
            assertEquals(KeyEvent.ACTION_UP, recorder.sentKeyEvents.last().action)
            assertEquals(KeyEvent.KEYCODE_META_LEFT, recorder.sentKeyEvents.last().keyCode)
            SettingsManager.setExternalLayoutShortcutsEnabled(service, false)
            assertTrue(service.dispatchMacCommand(externalKey(KeyEvent.KEYCODE_SLASH, 0, meta, scan = 53)))
            assertEquals(KeyEvent.KEYCODE_SLASH, recorder.sentKeyEvents.last().keyCode)
            SettingsManager.setExternalLayoutShortcutsEnabled(service, true)
            for (modifier in listOf(meta, KeyEvent.META_CTRL_ON)) {
                for ((code, scan, expected) in listOf(
                    Triple(KeyEvent.KEYCODE_Y, 21, KeyEvent.KEYCODE_Z),
                    Triple(KeyEvent.KEYCODE_Z, 44, KeyEvent.KEYCODE_Y),
                    Triple(KeyEvent.KEYCODE_RIGHT_BRACKET, 27, KeyEvent.KEYCODE_PLUS),
                    Triple(KeyEvent.KEYCODE_SLASH, 53, KeyEvent.KEYCODE_MINUS)
                )) {
                    val flags = modifier or if (scan == 21) KeyEvent.META_SHIFT_ON else 0
                    assertTrue(service.onKeyDown(code, externalKey(code, 0, flags, scan = scan)))
                    assertTrue(service.onKeyUp(code, externalKey(code, 0, action = KeyEvent.ACTION_UP, scan = scan)))
                    val pair = recorder.sentKeyEvents.takeLast(2)
                    assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), pair.map { it.action })
                    assertTrue(pair.all { it.keyCode == expected && it.metaState == flags })
                }
            }
            assertTrue(recorder.contextMenuActions.isEmpty())
            SettingsManager.setNativeMacApps(service, emptySet())
            assertTrue(service.dispatchMacCommand(externalKey(KeyEvent.KEYCODE_C, 0, meta)))
            assertEquals(listOf(android.R.id.copy), recorder.contextMenuActions)
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun germanMacInputAndShortcutsAreIndependentAndScopedToExternalEditors() {
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        try {
            useLayout("german_mac_qwertz")
            val alt = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            val meta = KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
            fun type(key: Int, scan: Int, modifier: Int) {
                assertTrue(service.onKeyDown(key, externalKey(key, 0, modifier, scan = scan)))
                assertTrue(service.onKeyUp(key, externalKey(key, 0, action = KeyEvent.ACTION_UP, scan = scan)))
            }
            SettingsManager.setAltShiftLayoutSwitchEnabled(service, true)
            type(KeyEvent.KEYCODE_W, 17, alt)
            type(KeyEvent.KEYCODE_L, 38, alt)
            type(KeyEvent.KEYCODE_7, 8, alt or KeyEvent.META_SHIFT_ON)
            assertEquals("∑@\\", recorder.committedTexts.joinToString(""))
            assertFalse(SettingsManager.macShortcutsEnabled(service))
            assertFalse(service.dispatchMacCommand(externalKey(KeyEvent.KEYCODE_C, 0, meta)))
            SettingsManager.setMacShortcutsEnabled(service, true)
            type(KeyEvent.KEYCODE_DPAD_LEFT, 105, alt or KeyEvent.META_SHIFT_ON)
            assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), recorder.sentKeyEvents.map { it.action })
            assertTrue(recorder.sentKeyEvents.all { it.isCtrlPressed && it.isShiftPressed && !it.isAltPressed })
            setField(service, "mInputStarted", true)
            assertTrue(ClicksAccessibilityKeyBridge.dispatchMacCommand(externalKey(KeyEvent.KEYCODE_C, 0, meta)))
            assertFalse(ClicksAccessibilityKeyBridge.dispatchMacCommand(externalKey(KeyEvent.KEYCODE_C, 0, meta, device = 19)))
            type(KeyEvent.KEYCODE_Y, 21, meta)
            type(KeyEvent.KEYCODE_Y, 21, meta or KeyEvent.META_SHIFT_ON)
            assertEquals(listOf(android.R.id.copy, android.R.id.undo, android.R.id.redo), recorder.contextMenuActions)
            recorder.textBeforeCursor = "abc\ndef"
            type(KeyEvent.KEYCODE_DEL, 14, meta)
            assertEquals("abc\n", recorder.textBeforeCursor)
            setField(service, "mInputStarted", false)
            assertFalse(service.dispatchMacCommand(externalKey(KeyEvent.KEYCODE_C, 0, meta)))
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun externalTypingRefreshesTheCurrentVariationBeforeTheNextKey() {
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        try {
            useLayout("qwertz")
            val main = shadowOf(android.os.Looper.getMainLooper())
            main.idleFor(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            SettingsManager.setStatusBarVariationsEnabled(service, true)
            SettingsManager.setStaticVariationBarModeEnabled(service, false)
            val state = VariationStateController(mapOf('z' to listOf("ž"), 'a' to listOf("ä")))
            setField(service, "variationStateController", state)
            val editor = object : android.view.inputmethod.InputConnectionWrapper(inputConnection, false) {
                override fun getTextBeforeCursor(n: Int, flags: Int) = recorder.committedTexts.joinToString("").takeLast(n)
            }
            setField(service, "mInputConnection", editor)
            setField(service, "mStartedInputConnection", editor)
            fun press(code: Int, scan: Int) {
                assertTrue(service.onKeyDown(code, externalKey(code, '?'.code, device = 17, scan = scan)))
                assertTrue(service.onKeyUp(code, externalKey(code, 0, device = 17, action = KeyEvent.ACTION_UP, scan = scan)))
            }
            press(KeyEvent.KEYCODE_Y, 21)
            assertEquals(listOf("ž"), state.snapshot().variations)
            assertEquals("z", recorder.committedTexts.joinToString(""))
            press(KeyEvent.KEYCODE_A, 30)
            assertEquals(listOf("ä"), state.snapshot().variations)
            press(KeyEvent.KEYCODE_SPACE, 57)
            assertEquals("za ", recorder.committedTexts.joinToString(""))
            assertTrue(state.snapshot().variations.isEmpty())
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun externalKeyboardsSharePlektraLayoutEvenWhenAndroidDisagrees() {
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17, 18)
        ShadowConnectedInputDevices.devices = listOf(17, 18).associateWith {
            ShadowConnectedInputDevices.externalKeyboard(it)
        }
        try {
            useLayout("qwertz")
            for (id in listOf(17, 18)) {
                for ((key, scan) in listOf(KeyEvent.KEYCODE_Y to 21, KeyEvent.KEYCODE_SEMICOLON to 39)) {
                    assertTrue(service.onKeyDown(key, externalKey(key, '?'.code, device = id, scan = scan)))
                    assertTrue(service.onKeyUp(key, externalKey(key, 0, device = id, action = KeyEvent.ACTION_UP, scan = scan)))
                }
            }
            assertEquals("zözö", recorder.committedTexts.joinToString(""))
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun exactTypingStillUsesTheExternalKeyboardLayout() {
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        try {
            SettingsManager.setRawModeApp(service, "rocks.pkb.plektra.test", true)
            focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT)
            useLayout("qwertz")
            assertTrue(getField<InputContextState>(service, "inputContextState").isAppRawMode)
            val key = KeyEvent.KEYCODE_Y
            assertTrue(service.onKeyDown(key, externalKey(key, 'y'.code, scan = 21)))
            assertTrue(service.onKeyUp(key, externalKey(key, 0, action = KeyEvent.ACTION_UP, scan = 21)))
            assertEquals(listOf("z"), recorder.committedTexts)
        } finally {
            SettingsManager.setRawModeApp(service, "rocks.pkb.plektra.test", false)
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun externalKeyboardKeepsEmojiSearchSeparateFromTheApp() {
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        try {
            val picker = openEmojiPickerSearch()
            assertTrue(service.onKeyDown(KeyEvent.KEYCODE_Y, externalKey(KeyEvent.KEYCODE_Y, 'z'.code)))
            assertTrue(service.onKeyUp(KeyEvent.KEYCODE_Y, externalKey(KeyEvent.KEYCODE_Y, 0, action = KeyEvent.ACTION_UP)))
            assertEquals("z", searchText(picker))
            assertTrue(recorder.committedTexts.isEmpty())
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun externalKeyboardRetainsEditorActions() {
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        try {
            focusNewField(RecordingInputConnection(),
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, "com.beeper.android")
            val enter = KeyEvent.KEYCODE_ENTER
            service.onKeyDown(enter, externalKey(enter, 10))
            assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
            assertFalse(recorder.committedTexts.contains("\n"))
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun externalKeyboardsWithoutScanCodesUseTheirAndroidCharacters() {
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17, 18)
        ShadowConnectedInputDevices.devices = listOf(17, 18).associateWith {
            ShadowConnectedInputDevices.externalKeyboard(it)
        }
        try {
            for ((id, chars) in listOf(17 to "züöä", 18 to "yåøæ")) {
                val keys = listOf(KeyEvent.KEYCODE_Y, KeyEvent.KEYCODE_LEFT_BRACKET,
                    KeyEvent.KEYCODE_SEMICOLON, KeyEvent.KEYCODE_APOSTROPHE)
                for ((key, ch) in keys.zip(chars.toList())) {
                    assertTrue(service.onKeyDown(key, externalKey(key, ch.code, device = id)))
                    assertTrue(service.onKeyUp(key, externalKey(key, 0, device = id, action = KeyEvent.ACTION_UP)))
                }
            }
            assertEquals("züöäyåøæ", recorder.committedTexts.joinToString(""))
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    fun mp01DedicatedEmojiKey_isIgnoredWhenMp01IsNotActive() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "unihertz",
            manufacturer = "unihertz",
            model = "Titan 2",
            device = "titan2",
            product = "titan2"
        )
        setField(service, "physicalKeyboardProfileOverride", "auto")

        val handled = service.onKeyDown(
            666,
            keyEvent(KeyEvent.ACTION_DOWN, 666, 6_000L, 6_000L)
        )

        assertFalse(handled)
    }

    @Test
    fun mp01DedicatedEmojiKey_isHandledWhenManualMp01OverrideIsActive() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "unihertz",
            manufacturer = "unihertz",
            model = "Titan 2",
            device = "titan2",
            product = "titan2"
        )
        setField(service, "physicalKeyboardProfileOverride", "mp01")

        val handled = service.onKeyDown(
            666,
            keyEvent(KeyEvent.ACTION_DOWN, 666, 6_100L, 6_100L)
        )

        assertTrue(handled)
    }

    @Test
    fun ctrlHoldShortcutRelease_doesNotLeaveCtrlActive() {
        val t0 = 1_000L

        service.onKeyDown(
            KeyEvent.KEYCODE_CTRL_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT, t0, t0)
        )
        service.onKeyDown(
            KeyEvent.KEYCODE_A,
            keyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_A,
                downTime = t0,
                eventTime = t0 + 120L,
                metaState = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
            )
        )
        service.onKeyUp(
            KeyEvent.KEYCODE_A,
            keyEvent(
                action = KeyEvent.ACTION_UP,
                keyCode = KeyEvent.KEYCODE_A,
                downTime = t0,
                eventTime = t0 + 150L,
                metaState = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
            )
        )
        service.onKeyUp(
            KeyEvent.KEYCODE_CTRL_LEFT,
            keyEvent(
                action = KeyEvent.ACTION_UP,
                keyCode = KeyEvent.KEYCODE_CTRL_LEFT,
                downTime = t0,
                eventTime = t0 + 420L
            )
        )

        val modifier = modifierController()
        assertFalse(modifier.ctrlPressed)
        assertFalse(modifier.ctrlPhysicallyPressed)
        assertFalse(modifier.ctrlOneShot)
        assertFalse(modifier.ctrlLatchActive)
    }

    private fun openClipboardEditor(
        bars: CandidatesBarController,
        surface: String,
        manager: ClipboardHistoryManager = getField(service, "clipboardHistoryManager"),
        entry: ClipboardHistoryEntry = ClipboardHistoryEntry(123L, 123L, false, "example")
    ): android.widget.EditText {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app.getSystemService(android.os.PowerManager::class.java)).setIsInteractive(true)
        shadowOf(app.getSystemService(android.app.KeyguardManager::class.java)).setIsDeviceLocked(false)
        val history = ClipboardHistoryView(app, manager)
        setField(getField<StatusBarController>(bars, surface), "clipboardHistoryView", history)
        history.editor.input = bars.panelInput
        history.onEditPanelVisibilityChanged = { /* IME hosts the local EditText. */ }
        history.setInputConnection(inputConnection)
        val overlay = getField<NormalEntryDetailOverlay>(history, "entryDetailOverlay")
        overlay.showEdit(entry, NormalDetailPalette.popupDefault(app))
        assertTrue(bars.panelInput.active != null)
        return getField(overlay, "editField")
    }

    private fun assertHostUntouchedDuringClipboardEdit() {
        assertEquals("host", recorder.textBeforeCursor)
        assertTrue(recorder.committedTexts.isEmpty())
        assertTrue(recorder.sentKeyEvents.isEmpty())
        assertTrue(recorder.deleteSurroundingTextCalls.isEmpty())
        assertTrue(recorder.contextMenuActions.isEmpty())
        assertTrue(recorder.editorActions.isEmpty())
    }

    @Test
    fun clipboardEditorOwnsHardwareKeysThroughSaveAndReleasesTypingToTheHost() {
        useLayout("qwerty")
        recorder.textBeforeCursor = "host"
        val sym = getField<rocks.pkb.plektra.core.SymLayoutController>(service, "symLayoutController")
        assertTrue(sym.openClipboardPage())
        val bars = getField<CandidatesBarController>(service, "candidatesBarController")
        val field = openClipboardEditor(bars, "inputStatusBar")
        pressKey(KeyEvent.KEYCODE_A, 1_000L, KeyEvent.META_CTRL_ON)
        pressKey(KeyEvent.KEYCODE_H, 1_100L)
        pressKey(KeyEvent.KEYCODE_I, 1_200L)
        assertEquals("hi", field.text.toString())
        pressKey(KeyEvent.KEYCODE_DEL, 1_300L)
        pressKey(KeyEvent.KEYCODE_ENTER, 1_400L)
        assertTrue(service.onKeyMultiple(KeyEvent.KEYCODE_UNKNOWN, 0, KeyEvent(1_500L, ROCKET, -1, 0)))
        assertEquals("h\n$ROCKET", field.text.toString())
        val enter = KeyEvent.KEYCODE_ENTER
        assertTrue(service.onKeyDown(enter, keyEvent(KeyEvent.ACTION_DOWN, enter, 1_600L, 1_600L, KeyEvent.META_CTRL_ON)))
        assertTrue(bars.panelInput.active == null)
        assertTrue(service.onKeyDown(enter, keyEvent(KeyEvent.ACTION_DOWN, enter, 1_600L, 1_800L, repeatCount = 1)))
        assertTrue(service.onKeyUp(enter, keyEvent(KeyEvent.ACTION_UP, enter, 1_600L, 1_900L)))
        assertHostUntouchedDuringClipboardEdit()
        sym.closeSymPage()
        pressKey(KeyEvent.KEYCODE_B, 2_000L)
        assertEquals("hostb", recorder.textBeforeCursor)
    }

    @Test
    fun clipboardEditorOnCandidatesOverlayCapturesInputWithoutSwitchingSymPages() {
        useLayout("qwerty")
        recorder.textBeforeCursor = "host"
        val bars = getField<CandidatesBarController>(service, "candidatesBarController")
        val field = openClipboardEditor(bars, "candidatesStatusBar")
        assertTrue(bars.onSoftwareKeyboardKeyStroke!!.invoke(KeyEvent.KEYCODE_Z, "Z"))
        assertTrue(bars.onSoftwareKeyboardBoundaryTextInput!!.invoke(".", inputConnection))
        pressKey(KeyEvent.KEYCODE_D, 2_000L)
        assertEquals("exampleZ.d", field.text.toString())
        pressKey(KeyEvent.KEYCODE_B, 2_100L, KeyEvent.META_ALT_ON)
        pressKey(KeyEvent.KEYCODE_ESCAPE, 2_200L)
        assertTrue(bars.panelInput.active == null)
        assertHostUntouchedDuringClipboardEdit()
        pressKey(KeyEvent.KEYCODE_R, 2_300L)
        assertEquals("hostr", recorder.textBeforeCursor)
    }

    @Test
    @Suppress("DEPRECATION")
    fun clipboardDraftSurvivesTypingIntoHostAndResumesAtTheTappedPosition() {
        useLayout("qwerty")
        recorder.textBeforeCursor = "host"
        service.onUpdateSelection(0, 0, 4, 4, -1, -1)
        val sym = getField<rocks.pkb.plektra.core.SymLayoutController>(service, "symLayoutController")
        assertTrue(sym.openClipboardPage())
        val bars = getField<CandidatesBarController>(service, "candidatesBarController")
        val field = openClipboardEditor(bars, "inputStatusBar")
        val editor = requireNotNull(bars.panelInput.active)
        val stale = requireNotNull(editor.connection())
        assertEquals(7, field.selectionStart)
        assertTrue(bars.onSoftwareKeyboardKeyStroke!!.invoke(KeyEvent.KEYCODE_Z, "Z"))
        service.onUpdateSelection(4, 4, 4, 4, -1, -1)
        service.onUpdateCursorAnchorInfo(android.view.inputmethod.CursorAnchorInfo.Builder()
            .setSelectionRange(4, 4).build())
        assertTrue(editor.active)
        service.onViewClicked(false)
        assertFalse(editor.active)
        assertTrue(bars.panelInput.isOpen)
        pressKey(KeyEvent.KEYCODE_R, 2_500L)
        assertEquals("hostr", recorder.textBeforeCursor)
        assertEquals("exampleZ", field.text.toString())
        field.performClick()
        field.setSelection(2)
        assertTrue(editor.active)
        stale.commitText("wrong", 1)
        assertFalse(stale.performContextMenuAction(android.R.id.selectAll))
        pressKey(KeyEvent.KEYCODE_B, 2_600L)
        assertEquals("exbampleZ", field.text.toString())
        assertEquals(3, field.selectionEnd)
        assertEquals("hostr", recorder.textBeforeCursor)
        service.onUpdateSelection(5, 5, 0, 3, -1, -1)
        assertFalse(editor.active)
        assertEquals("exbampleZ", field.text.toString())
        service.onFinishInput()
        assertFalse(bars.panelInput.isOpen)
        assertEquals("", field.text.toString())
    }

    @Test
    @Suppress("DEPRECATION")
    fun heldKeysCannotRepeatIntoTheHostOrAnotherPanel() {
        useLayout("qwerty")
        recorder.textBeforeCursor = "host"
        val bars = getField<CandidatesBarController>(service, "candidatesBarController")
        val field = openClipboardEditor(bars, "candidatesStatusBar")
        val key = KeyEvent.KEYCODE_A
        assertTrue(service.onKeyDown(key, keyEvent(KeyEvent.ACTION_DOWN, key, 1000L, 1000L)))
        assertEquals("examplea", field.text.toString())
        service.onViewClicked(false)
        assertTrue(service.onKeyDown(key, keyEvent(KeyEvent.ACTION_DOWN, key, 1000L, 1350L, repeatCount = 1)))
        val picker = openEmojiPickerSearch()
        assertTrue(service.onKeyDown(key, keyEvent(KeyEvent.ACTION_DOWN, key, 1000L, 1450L, repeatCount = 2)))
        assertTrue(service.onKeyUp(key, keyEvent(KeyEvent.ACTION_UP, key, 1000L, 1500L)))
        assertEquals("", field.text.toString())
        assertEquals("", searchText(picker))
        pressKey(KeyEvent.KEYCODE_B, 1_600L, KeyEvent.META_CTRL_ON)
        assertHostUntouchedDuringClipboardEdit()
        pressKey(key, 1_700L)
        assertEquals("a", searchText(picker))
    }

    @Test
    fun clipboardLocalCursorSelectionAndDeletionStayInTheDraft() {
        recorder.textBeforeCursor = "host"
        val bars = getField<CandidatesBarController>(service, "candidatesBarController")
        val field = openClipboardEditor(bars, "inputStatusBar")
        val local = requireNotNull(bars.panelInput.active?.connection())
        assertTrue(local.commitText(ROCKET, 1))
        pressKey(KeyEvent.KEYCODE_DPAD_LEFT, 2_000L, KeyEvent.META_SHIFT_ON)
        assertEquals(9, field.selectionStart)
        assertEquals(7, field.selectionEnd)
        pressKey(KeyEvent.KEYCODE_DEL, 2_100L)
        assertEquals("example", field.text.toString())
        pressKey(KeyEvent.KEYCODE_DPAD_LEFT, 2_200L)
        pressKey(KeyEvent.KEYCODE_FORWARD_DEL, 2_300L)
        assertEquals("exampl", field.text.toString())
        assertHostUntouchedDuringClipboardEdit()
        service.onUpdateCursorAnchorInfo(android.view.inputmethod.CursorAnchorInfo.Builder()
            .setSelectionRange(1, 3).build())
        assertTrue(bars.panelInput.active == null)
        assertTrue(bars.panelInput.isOpen)
    }

    /** The emoji picker's search open for typing, as the software keyboard's picker page has it. */
    private fun openEmojiPickerSearch(): rocks.pkb.plektra.inputmethod.ui.EmojiPickerView {
        val context = RuntimeEnvironment.getApplication()
        val sym: rocks.pkb.plektra.core.SymLayoutController = getField(service, "symLayoutController")
        if (sym.currentSymPage() != 4) sym.openEmojiPickerPage()
        val bars: CandidatesBarController = getField(service, "candidatesBarController")
        val picker = rocks.pkb.plektra.inputmethod.ui.EmojiPickerView(context)
        setField(getField<StatusBarController>(bars, "inputStatusBar"), "emojiPickerView", picker)
        // As StatusBarController wires the picker it shows
        picker.onCommittingText = { text, commit -> bars.onEmojiPickerCommittingText?.invoke(text, commit) ?: commit() }
        picker.setInputConnection(inputConnection)
        picker.editor.input = bars.panelInput
        picker.showSearch()
        assertTrue(bars.panelInput.active != null)
        val clipboard = context.getSystemService(android.content.ClipboardManager::class.java)
        clipboard.setPrimaryClip(android.content.ClipData.newPlainText("emoji", "🐱"))
        return picker
    }

    private fun searchText(picker: rocks.pkb.plektra.inputmethod.ui.EmojiPickerView): String =
        getField<android.widget.EditText>(picker, "searchField").text.toString()

    /** Taps an emoji in the picker; it stays open by default and types the emoji into the app. */
    private fun pickEmoji(picker: rocks.pkb.plektra.inputmethod.ui.EmojiPickerView, emoji: String = ROCKET) {
        val method = rocks.pkb.plektra.inputmethod.ui.EmojiPickerView::class.java.getDeclaredMethod(
            "onEmojiSelected", String::class.java, String::class.java, Boolean::class.javaObjectType
        )
        method.isAccessible = true
        method.invoke(picker, emoji, "travel", null)
    }

    /** The emoji search open with "r" typed, the app's caret after "Ok". */
    private fun searchingAfterOk(): Pair<rocks.pkb.plektra.inputmethod.ui.EmojiPickerView, CandidatesBarController> {
        recorder.textBeforeCursor = "Ok"
        service.onUpdateSelection(0, 0, 2, 2, -1, -1)
        // The selection update re-evaluates auto-cap; its Shift would capitalize the search text.
        modifierController().consumeShiftOneShot()
        val picker = openEmojiPickerSearch()
        pressKey(KeyEvent.KEYCODE_R, 9_000L)
        assertEquals("r", searchText(picker))
        return picker to getField(service, "candidatesBarController")
    }

    private fun pressKey(keyCode: Int, start: Long, metaState: Int = 0) {
        service.onKeyDown(keyCode, keyEvent(KeyEvent.ACTION_DOWN, keyCode, start, start, metaState))
        service.onKeyUp(keyCode, keyEvent(KeyEvent.ACTION_UP, keyCode, start, start + 30L, metaState))
    }

    @Test
    @Suppress("DEPRECATION")
    fun firstTouchRecapturesEmojiSearchBeforeTheNativeClick() {
        useLayout("qwerty")
        val picker = openEmojiPickerSearch()
        val field = getField<android.widget.EditText>(picker, "searchField")
        val bars = getField<CandidatesBarController>(service, "candidatesBarController")
        pressKey(KeyEvent.KEYCODE_A, 6_000L)
        service.onViewClicked(false)
        assertFalse(picker.isSearchInputActive())
        pressKey(KeyEvent.KEYCODE_B, 6_100L)
        val hostText = recorder.textBeforeCursor
        assertTrue(hostText.endsWith("b"))
        val down = android.view.MotionEvent.obtain(0, 0, android.view.MotionEvent.ACTION_DOWN, 3f, 3f, 0)
        try {
            field.dispatchTouchEvent(down)
            assertTrue(picker.isSearchInputActive())
        } finally {
            down.action = android.view.MotionEvent.ACTION_CANCEL
            field.dispatchTouchEvent(down)
            down.recycle()
        }
        field.setSelection(1)
        assertTrue(bars.onSoftwareKeyboardKeyStroke!!.invoke(KeyEvent.KEYCODE_C, "c"))
        pressKey(KeyEvent.KEYCODE_D, 6_200L)
        assertEquals("acd", searchText(picker))
        assertEquals(hostText, recorder.textBeforeCursor)
    }

    @Test
    fun panelReviewDelayedHostSelectionAfterReturnDoesNotStealTheDraft() {
        checkDelayedHostSelection()
    }

    @Test
    fun panelReviewDelayedHostSelectionWithoutExtractedText() {
        recorder.provideExtractedText = false
        checkDelayedHostSelection()
    }

    @Suppress("DEPRECATION")
    private fun checkDelayedHostSelection() {
        useLayout("qwerty")
        recorder.textBeforeCursor = "host"
        service.onUpdateSelection(0, 0, 4, 4, -1, -1)
        assertTrue(getField<rocks.pkb.plektra.core.SymLayoutController>(service, "symLayoutController").openClipboardPage())
        val bars = getField<CandidatesBarController>(service, "candidatesBarController")
        val field = openClipboardEditor(bars, "inputStatusBar")
        service.onViewClicked(false)
        pressKey(KeyEvent.KEYCODE_R, 2_500L)
        assertEquals("hostr", recorder.textBeforeCursor)
        assertEquals("example", field.text.toString())
        field.performClick()
        assertTrue(bars.panelInput.active != null)
        service.onUpdateCursorAnchorInfo(android.view.inputmethod.CursorAnchorInfo.Builder()
            .setSelectionRange(5, 5).build())
        assertTrue(bars.panelInput.active != null)
        service.onUpdateSelection(4, 4, 5, 5, -1, -1)
        assertTrue(bars.panelInput.active != null)
        pressKey(KeyEvent.KEYCODE_B, 2_600L)
        assertEquals("exampleb", field.text.toString())
        assertEquals("hostr", recorder.textBeforeCursor)
        service.onUpdateSelection(5, 5, 4, 4, -1, -1)
        assertTrue(bars.panelInput.active == null)
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun panelReviewHeldExternalLetterCannotRepeatIntoTheDraft() {
        useLayout("qwerty")
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        try {
            val key = KeyEvent.KEYCODE_A
            val down = externalKey(key, 'a'.code, scan = 30)
            assertTrue(service.onKeyDown(key, down))
            val host = recorder.textBeforeCursor
            val bars = getField<CandidatesBarController>(service, "candidatesBarController")
            val field = openClipboardEditor(bars, "inputStatusBar")
            assertTrue(service.onKeyDown(key, KeyEvent.changeTimeRepeat(down, 450L, 1)))
            service.onKeyUp(key, KeyEvent.changeAction(down, KeyEvent.ACTION_UP))
            assertEquals("example", field.text.toString())
            assertEquals(host, recorder.textBeforeCursor)
            assertTrue(service.onKeyDown(key, externalKey(key, 'a'.code, scan = 30)))
            assertEquals("examplea", field.text.toString())
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    fun panelReviewPhysicalTapsUseTheModifierStateMachine() {
        useLayout("qwerty")
        val picker = openEmojiPickerSearch()
        val modifiers = modifierController()
        modifiers.consumeShiftOneShot()
        tapCtrl(7_000L)
        assertTrue(modifiers.ctrlOneShot)
        pressKey(KeyEvent.KEYCODE_V, 7_100L)
        assertEquals("🐱", searchText(picker))
        assertFalse(modifiers.ctrlOneShot)
        pressKey(KeyEvent.KEYCODE_SHIFT_LEFT, 7_300L)
        pressKey(KeyEvent.KEYCODE_A, 7_400L)
        assertEquals("🐱A", searchText(picker))
        assertFalse(modifiers.shiftOneShot)
        pressKey(KeyEvent.KEYCODE_SHIFT_LEFT, 7_600L)
        pressKey(KeyEvent.KEYCODE_SHIFT_LEFT, 7_700L)
        assertTrue(modifiers.capsLockEnabled)
        assertEquals("", recorder.textBeforeCursor)
    }

    @Test
    fun softwareCtrlNavigationAndSelectionUseTheLocalEditor() {
        useLayout("qwerty")
        recorder.textBeforeCursor = "host"
        // Consuming one-shot Ctrl redraws the bar. Keep the actual clipboard page open on redraw.
        val sym = getField<rocks.pkb.plektra.core.SymLayoutController>(service, "symLayoutController")
        assertTrue(sym.openClipboardPage())
        val bars = getField<CandidatesBarController>(service, "candidatesBarController")
        val store = ClipboardTestStore(service, "ctrl-navigation.db")
        try {
            store.store("example", store.now)
            val manager = ClipboardHistoryManager(service, { true }, store.history) { store.now }
            manager.onHistoryOpened()
            store.settle()
            val field = openClipboardEditor(bars, "inputStatusBar", manager, manager.getHistoryEntries().single())
            assertEquals(7, field.selectionEnd)
            val modifiers = modifierController()
            modifiers.ctrlOneShot = true
            assertTrue(bars.onSoftwareKeyboardKeyStroke!!.invoke(KeyEvent.KEYCODE_S, "s"))
            assertTrue(bars.panelInput.active != null)
            assertEquals("example", field.text.toString())
            assertEquals(6, field.selectionEnd)
            assertFalse(modifiers.ctrlOneShot)
            modifiers.ctrlOneShot = true
            assertTrue(bars.onSoftwareKeyboardKeyStroke!!.invoke(KeyEvent.KEYCODE_W, "w"))
            assertEquals(6, field.selectionStart)
            assertEquals(5, field.selectionEnd)
            assertTrue(bars.onSoftwareKeyboardKeyStroke!!.invoke(KeyEvent.KEYCODE_Q, "q"))
            assertEquals("exampqe", field.text.toString())
            assertHostUntouchedDuringClipboardEdit()
        } finally {
            store.close()
        }
    }

    @Test
    fun hardwareCtrlVIntoTheEmojiSearchPastesAndLeavesCtrlOff() {
        val ctrlMeta = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        for ((round, holdMs) in listOf(150L, 420L).withIndex()) {
            val picker = openEmojiPickerSearch()
            val t0 = 6_000L + round * 1_000L
            service.onKeyDown(KeyEvent.KEYCODE_CTRL_LEFT, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT, t0, t0, ctrlMeta))
            pressKey(KeyEvent.KEYCODE_V, t0 + 60L, ctrlMeta)
            service.onKeyUp(KeyEvent.KEYCODE_CTRL_LEFT, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CTRL_LEFT, t0, t0 + holdMs))

            assertEquals("held ${holdMs}ms", "🐱", searchText(picker))
            val modifier = modifierController()
            assertFalse("held ${holdMs}ms", modifier.ctrlOneShot)
            assertFalse(modifier.ctrlLatchActive)
            assertFalse(modifier.ctrlPressed)
            assertFalse(modifier.ctrlPhysicallyPressed)
            // The next key types its letter into the search, without Ctrl
            pressKey(KeyEvent.KEYCODE_A, t0 + 600L)
            assertEquals("🐱a", searchText(picker))
            assertEquals(emptyList<String>(), recorder.committedTexts)
        }
    }

    @Test
    fun editorRelayoutKeepsTypingInTheEmojiSearchButAMovedCaretHandsItBack() {
        service.onUpdateSelection(0, 0, 2, 2, -1, -1)
        // The selection update re-evaluates auto-cap at the start of the empty test editor; its Shift
        // would capitalize the search text, which this test does not look at.
        modifierController().consumeShiftOneShot()
        val picker = openEmojiPickerSearch()
        val bars: CandidatesBarController = getField(service, "candidatesBarController")
        fun anchor(start: Int, end: Int) = android.view.inputmethod.CursorAnchorInfo.Builder()
            .setSelectionRange(start, end).build()

        // The picker opening over the smaller SYM page lays the editor out again: same selection.
        service.onUpdateCursorAnchorInfo(anchor(2, 2))
        service.onUpdateCursorAnchorInfo(anchor(2, 2))
        assertTrue(bars.panelInput.active != null)
        pressKey(KeyEvent.KEYCODE_A, 8_000L)
        assertEquals("a", searchText(picker))

        service.onUpdateCursorAnchorInfo(anchor(0, 0))
        assertTrue(bars.panelInput.active == null)
    }

    @Test
    fun pickWhileTheEmojiPickerStaysOpenKeepsTypingInTheSearch() {
        val (picker, bars) = searchingAfterOk()

        // The picker types 🚀 (two UTF-16 units) into the app; the caret moves by exactly that much.
        pickEmoji(picker)
        assertEquals("Ok$ROCKET", recorder.textBeforeCursor)
        service.onUpdateCursorAnchorInfo(
            android.view.inputmethod.CursorAnchorInfo.Builder().setSelectionRange(4, 4).build()
        )
        service.onUpdateSelection(2, 2, 4, 4, -1, -1)
        assertTrue(bars.panelInput.active != null)
        pressKey(KeyEvent.KEYCODE_O, 9_100L)
        assertEquals("ro", searchText(picker))

        // Moving the caret afterwards still hands the keys back to the app.
        service.onUpdateSelection(4, 4, 0, 0, -1, -1)
        assertTrue(bars.panelInput.active == null)
    }

    @Test
    fun pickWhoseSelectionReportArrivesDuringTheCommitKeepsTypingInTheSearch() {
        val (picker, bars) = searchingAfterOk()
        recorder.onCommitted = { service.onUpdateSelection(2, 2, 4, 4, -1, -1) }

        pickEmoji(picker)
        assertTrue(bars.panelInput.active != null)
        pressKey(KeyEvent.KEYCODE_O, 9_100L)
        assertEquals("ro", searchText(picker))
    }

    @Test
    fun keyBeforeThePicksSelectionReportStaysInTheSearch() {
        val (picker, bars) = searchingAfterOk()

        pickEmoji(picker)
        // The app has the emoji; its selection report is still queued when the next key arrives.
        pressKey(KeyEvent.KEYCODE_O, 9_100L)
        assertEquals("ro", searchText(picker))
        assertTrue(bars.panelInput.active != null)
        service.onUpdateSelection(2, 2, 4, 4, -1, -1)
        assertTrue(bars.panelInput.active != null)
        pressKey(KeyEvent.KEYCODE_C, 9_200L)
        assertEquals("roc", searchText(picker))
        assertEquals(listOf(ROCKET), recorder.committedTexts)

        service.onUpdateSelection(4, 4, 0, 0, -1, -1)
        assertTrue(bars.panelInput.active == null)
    }

    @Test
    fun picksFasterThanTheAppsCombinedSelectionReportKeepTheSearch() {
        val (picker, bars) = searchingAfterOk()

        pickEmoji(picker)
        pickEmoji(picker)
        service.onUpdateSelection(2, 2, 6, 6, -1, -1)
        assertTrue(bars.panelInput.active != null)
        pressKey(KeyEvent.KEYCODE_O, 9_100L)
        assertEquals("ro", searchText(picker))
    }

    @Test
    fun picksFasterThanTheAppsSeparateSelectionReportsKeepTheSearch() {
        val (picker, bars) = searchingAfterOk()

        pickEmoji(picker)
        pickEmoji(picker)
        pressKey(KeyEvent.KEYCODE_O, 9_100L)
        service.onUpdateSelection(2, 2, 4, 4, -1, -1)
        service.onUpdateSelection(4, 4, 6, 6, -1, -1)
        assertTrue(bars.panelInput.active != null)
        pressKey(KeyEvent.KEYCODE_C, 9_200L)
        assertEquals("roc", searchText(picker))
    }

    @Test
    fun rejectedPickLeavesALaterCaretMoveToTheApp() {
        for (round in 0..2) {
            val (picker, bars) = searchingAfterOk()
            recorder.extractedSelection = 2
            when (round) {
                0 -> recorder.commitResult = false
                1 -> picker.setInputConnection(null)
                // The editor takes the commit but filters the emoji out.
                2 -> recorder.dropCommittedText = true
            }
            pickEmoji(picker)
            assertEquals("round $round", "Ok", recorder.textBeforeCursor)
            if (round == 2) pressKey(KeyEvent.KEYCODE_O, 9_100L)
            assertTrue("round $round", bars.panelInput.active != null)

            // The user moves the app caret from 2 to where the emoji would have left it.
            recorder.extractedSelection = 4
            service.onUpdateSelection(2, 2, 4, 4, -1, -1)
            assertFalse("round $round", bars.panelInput.active != null)
            recorder.commitResult = true
            recorder.dropCommittedText = false
            recorder.extractedSelection = null
        }
    }

    @Test
    fun pickFilteredOutByTheEditorLeavesTheNextCaretMoveToTheApp() {
        for (filtered in listOf(false, true)) {
            val (picker, bars) = searchingAfterOk()
            // Android's own commit into an editor whose length filter has no room for the emoji: the
            // commit succeeds, but the text and caret stay as they were.
            val editable = android.text.SpannableStringBuilder("abcdef")
            android.text.Selection.setSelection(editable, 2)
            if (filtered) editable.filters = arrayOf(android.text.InputFilter.LengthFilter(6))
            val connection = object : android.view.inputmethod.BaseInputConnection(
                android.view.View(RuntimeEnvironment.getApplication()), true
            ) {
                override fun getEditable(): android.text.Editable = editable
                override fun getExtractedText(request: android.view.inputmethod.ExtractedTextRequest?, flags: Int) =
                    ExtractedText().apply {
                        text = editable.toString()
                        selectionStart = android.text.Selection.getSelectionStart(editable)
                        selectionEnd = android.text.Selection.getSelectionEnd(editable)
                    }
            }
            picker.setInputConnection(connection)
            setField(service, "mInputConnection", connection)
            setField(service, "mStartedInputConnection", connection)
            var committed: Boolean? = null
            picker.onCommittingText = { text, commit ->
                bars.onEmojiPickerCommittingText?.invoke(text) { commit().also { committed = it } }
            }

            pickEmoji(picker)
            assertEquals("filtered=$filtered", true, committed)
            assertEquals("filtered=$filtered", if (filtered) "abcdef" else "ab${ROCKET}cdef", editable.toString())
            if (!filtered) {
                service.onUpdateSelection(2, 2, 4, 4, -1, -1)
                assertTrue(bars.panelInput.active != null)
                continue
            }
            // Without another key first, the user moves the caret where the emoji would have left it.
            android.text.Selection.setSelection(editable, 4)
            service.onUpdateSelection(2, 2, 4, 4, -1, -1)
            assertTrue(bars.panelInput.active == null)
        }
    }

    @Test
    fun picksInAnEditorThatExtractsPartOfItsTextKeepTypingInTheSearch() {
        // The editor extracts its text from document position 100 on; the app reports document
        // positions, the extracted selection counts from that offset.
        recorder.extractedOffset = 100
        recorder.textBeforeCursor = "Ok"
        service.onUpdateSelection(0, 0, 102, 102, -1, -1)
        modifierController().consumeShiftOneShot()
        val picker = openEmojiPickerSearch()
        val bars: CandidatesBarController = getField(service, "candidatesBarController")
        pressKey(KeyEvent.KEYCODE_R, 9_000L)

        pickEmoji(picker)
        assertEquals(listOf(104), getField<List<Int>>(service, "pendingEmojiSearchCommitCursors"))
        // The next key before the pick's selection report, then the report.
        pressKey(KeyEvent.KEYCODE_O, 9_100L)
        assertEquals("ro", searchText(picker))
        service.onUpdateSelection(102, 102, 104, 104, -1, -1)
        assertTrue(bars.panelInput.active != null)
        // A second pick reported first, then the next key.
        pickEmoji(picker)
        service.onUpdateSelection(104, 104, 106, 106, -1, -1)
        pressKey(KeyEvent.KEYCODE_C, 9_200L)
        assertEquals("roc", searchText(picker))
        assertTrue(bars.panelInput.active != null)

        // The user moves the caret in the app: the next key types there.
        recorder.extractedSelection = 0
        pressKey(KeyEvent.KEYCODE_K, 9_300L)
        assertEquals("roc", searchText(picker))
        assertTrue(bars.panelInput.active == null)
    }

    @Test
    fun handingTheKeysBackDropsAPicksPendingSelectionReport() {
        val (picker, bars) = searchingAfterOk()
        pickEmoji(picker)

        @Suppress("DEPRECATION")
        service.onViewClicked(false)
        assertTrue(bars.panelInput.active == null)
        // Tapping the search field takes the keys again; the app's later report is the user's click.
        getField<android.widget.EditText>(picker, "searchField").performClick()
        assertTrue(bars.panelInput.active != null)
        service.onUpdateSelection(2, 2, 4, 4, -1, -1)
        assertTrue(bars.panelInput.active == null)
    }

    @Test
    fun ctrlVIntoTheEmojiSearchUsesUpACtrlOneShotButKeepsALatchedCtrl() {
        val picker = openEmojiPickerSearch()
        val modifier = modifierController()
        modifier.ctrlOneShot = true
        pressKey(KeyEvent.KEYCODE_V, 7_000L)
        assertEquals("🐱", searchText(picker))
        assertFalse(modifier.ctrlOneShot)
        pressKey(KeyEvent.KEYCODE_A, 7_100L)
        assertEquals("🐱a", searchText(picker))

        // A latched Ctrl stays latched: the user wants several shortcuts
        modifier.ctrlLatchActive = true
        pressKey(KeyEvent.KEYCODE_V, 7_200L)
        assertEquals("🐱a🐱", searchText(picker))
        assertTrue(modifier.ctrlLatchActive)
    }

    @Test
    fun altDoubleTapLatch_thenSingleTapFullyDeactivates() {
        val t0 = 2_000L

        tapAlt(t0)          // one-shot
        tapAlt(t0 + 120L)   // latch (+ visual altModifierLayerLatched on quick double tap)
        tapAlt(t0 + 240L)   // user expects off; device reports still active

        val modifier = modifierController()
        val altModifierLayerLatched = getField<Boolean>(service, "altModifierLayerLatched")

        assertFalse(modifier.altOneShot)
        assertFalse(modifier.altLatchActive)
        assertFalse(altModifierLayerLatched)
    }

    @Test
    fun shiftDoubleTapLatch_thenSingleTapFullyDeactivates() {
        val t0 = 2_500L

        tapShift(t0)          // one-shot
        tapShift(t0 + 120L)   // latch (+ visual shiftLayerLatched on quick double tap)
        tapShift(t0 + 240L)   // user expects off

        val modifier = modifierController()
        val shiftLayerLatched = getField<Boolean>(service, "shiftLayerLatched")

        assertFalse(modifier.shiftOneShot)
        assertFalse(modifier.capsLockEnabled)
        assertFalse(shiftLayerLatched)
    }

    @Test
    fun clicksPower_bouncedShiftTapDoesNotEnableCapsLock() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setPhysicalKeyboardProfileOverride(context, "clicks_power")
        setField(service, "physicalKeyboardProfileOverride", "clicks_power")
        val t0 = 2_600L

        tapShift(t0)
        tapShift(t0 + 60L)

        val modifier = modifierController()
        assertTrue(modifier.shiftOneShot)
        assertFalse(modifier.capsLockEnabled)
        assertFalse(getField<Boolean>(service, "shiftLayerLatched"))
    }

    @Test
    fun clicksPower_intentionalShiftDoubleTapStillEnablesCapsLock() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setPhysicalKeyboardProfileOverride(context, "clicks_power")
        setField(service, "physicalKeyboardProfileOverride", "clicks_power")
        val t0 = 2_700L

        tapShift(t0)
        tapShift(t0 + 120L)

        val modifier = modifierController()
        assertFalse(modifier.shiftOneShot)
        assertTrue(modifier.capsLockEnabled)
        assertTrue(getField<Boolean>(service, "shiftLayerLatched"))
    }

    @Test
    fun clicksPower_sameFrameShiftMacroDoesNotToggleLogicalShift() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setPhysicalKeyboardProfileOverride(context, "clicks_power")
        setField(service, "physicalKeyboardProfileOverride", "clicks_power")

        repeat(4) { index ->
            typeClicksSyntheticAtMacro(3_000L + index * 400L)
            val modifier = modifierController()
            assertFalse(modifier.shiftOneShot)
            assertFalse(modifier.capsLockEnabled)
            assertFalse(modifier.shiftPressed)
            assertFalse(modifier.shiftPhysicallyPressed)
        }
    }

    @Test
    fun shiftEnter_consumesManualShift_whenAutoCapitalizeAtLineStartIsDisabled() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, false)
        SettingsManager.setAutoCapitalizeAfterPeriod(context, false)
        editorInfo.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        setField(service, "mInputEditorInfo", editorInfo)
        setField(service, "inputContextState", InputContextState.fromEditorInfo(editorInfo))
        val t0 = 2_700L

        service.onKeyDown(
            KeyEvent.KEYCODE_SHIFT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, t0, t0)
        )
        service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_ENTER,
                downTime = t0,
                eventTime = t0 + 80L,
                metaState = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
            )
        )
        service.onKeyUp(
            KeyEvent.KEYCODE_SHIFT_LEFT,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, t0, t0 + 120L)
        )

        val modifier = modifierController()
        assertFalse(modifier.shiftPressed)
        assertFalse(modifier.shiftPhysicallyPressed)
        assertFalse(modifier.shiftOneShot)
        assertFalse(modifier.capsLockEnabled)

        service.onKeyDown(
            KeyEvent.KEYCODE_A,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, t0 + 200L, t0 + 200L)
        )
        assertTrue("commits=${recorder.committedTexts}", recorder.committedTexts.contains("a"))
        assertFalse("commits=${recorder.committedTexts}", recorder.committedTexts.contains("A"))
    }

    @Test
    fun appEnter_knownFacebookMessengerWithoutOverride_usesEditorAction() {
        focusNewField(
            newRecorder = RecordingInputConnection(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            packageName = "com.facebook.orca"
        )
        recorder.performEditorActionResult = true

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_750L, 2_750L)
        )

        assertTrue(handled)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
        assertTrue(recorder.sentKeyEvents.isEmpty())
        assertFalse(recorder.committedTexts.contains("\n"))
    }

    @Test
    fun appEnter_beeperWithoutOverride_usesEditorAction() {
        focusNewField(RecordingInputConnection(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, "com.beeper.android")
        service.onKeyDown(KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_750L, 2_750L))
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
        assertFalse(recorder.committedTexts.contains("\n"))
    }

    @Test
    fun appEnter_beeperShiftEnter_insertsNewlineInsteadOfSending() {
        focusNewField(RecordingInputConnection(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, "com.beeper.android")
        service.onKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 2_740L, 2_740L))
        service.onKeyDown(KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_750L, 2_750L, KeyEvent.META_SHIFT_ON))
        assertTrue(recorder.editorActions.isEmpty())
        assertTrue(recorder.committedTexts.contains("\n"))
    }

    @Test
    fun appEnter_beeperNativeOverride_preservesNativeEnterAfterUpdate() {
        SettingsManager.setAppEnterBehaviorOverride(RuntimeEnvironment.getApplication(),
            "com.beeper.android", SettingsManager.ENTER_BEHAVIOR_APP_DEFAULT)
        focusNewField(RecordingInputConnection(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, "com.beeper.android")
        service.onKeyDown(KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_750L, 2_750L))
        assertTrue(recorder.editorActions.isEmpty())
    }

    @Test
    fun appEnter_beeperExplicitNewline_winsOverSendPreset() {
        SettingsManager.setAppEnterBehaviorOverride(RuntimeEnvironment.getApplication(),
            "com.beeper.android", SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE)
        focusNewField(RecordingInputConnection(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, "com.beeper.android")
        service.onKeyDown(KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_750L, 2_750L))
        assertTrue(recorder.editorActions.isEmpty())
        assertTrue(recorder.committedTexts.contains("\n"))
    }

    @Test
    fun appEnter_beeperDisabled_doesNotSend() {
        SettingsManager.setAppEnterBehaviorEnabled(RuntimeEnvironment.getApplication(), false)
        focusNewField(RecordingInputConnection(),
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE, "com.beeper.android")
        service.onKeyDown(KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_750L, 2_750L))
        assertTrue(recorder.editorActions.isEmpty())
    }

    @Test
    fun appEnter_facebookMessengerManualEditorStrategy_usesEditorAction() {
        configureAppEnterOverride(
            packageName = "com.facebook.orca",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION
        )
        recorder.performEditorActionResult = true

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_755L, 2_755L)
        )

        assertTrue(handled)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
        assertTrue(recorder.sentKeyEvents.isEmpty())
        assertFalse(recorder.committedTexts.contains("\n"))
    }

    @Test
    fun appEnter_manualPlainEnter_sendsExactKeyPair_forUnlistedApp() {
        configureAppEnterOverride(
            packageName = "com.example.unlisted.chat",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_PLAIN_ENTER
        )
        recorder.sendKeyEventResult = false

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_760L, 2_760L)
        )

        assertTrue(handled)
        assertEquals(2, recorder.sentKeyEvents.size)
        assertTrue(recorder.sentKeyEvents.all { it.keyCode == KeyEvent.KEYCODE_ENTER })
        assertFalse(recorder.sentKeyEvents.any { it.isCtrlPressed })
        assertTrue(recorder.editorActions.isEmpty())
        assertFalse(recorder.committedTexts.contains("\n"))
    }

    @Test
    fun appEnter_manualCtrlEnter_sendsExactModifiedKeyPair_forUnlistedApp() {
        configureAppEnterOverride(
            packageName = "com.example.unlisted.chat",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_CTRL_ENTER
        )

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_770L, 2_770L)
        )

        assertTrue(handled)
        assertEquals(2, recorder.sentKeyEvents.size)
        assertTrue(recorder.sentKeyEvents.all { it.keyCode == KeyEvent.KEYCODE_ENTER })
        assertTrue(recorder.sentKeyEvents.all { it.isCtrlPressed })
        assertTrue(recorder.editorActions.isEmpty())
        assertFalse(recorder.committedTexts.contains("\n"))
    }

    @Test
    fun appEnter_manualPlainEnter_populatesEnterScanCodeDeviceSourceAndUptime() {
        configureAppEnterOverride(
            packageName = "com.openbubbles.messaging",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_PLAIN_ENTER
        )
        val beforeUptime = SystemClock.uptimeMillis()
        val remappedEnter = KeyEvent(
            2_775L,
            2_775L,
            KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_ENTER,
            0,
            0,
            7,
            54, // remapped physical key scanCode (e.g. Right Shift -> Enter)
            0,
            InputDevice.SOURCE_KEYBOARD
        )

        val handled = service.onKeyDown(KeyEvent.KEYCODE_ENTER, remappedEnter)
        val afterUptime = SystemClock.uptimeMillis()

        assertTrue(handled)
        assertEquals(2, recorder.sentKeyEvents.size)
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), recorder.sentKeyEvents.map { it.action })
        recorder.sentKeyEvents.forEach { dispatched ->
            assertEquals(KeyEvent.KEYCODE_ENTER, dispatched.keyCode)
            assertEquals(28, dispatched.scanCode)
            assertEquals(7, dispatched.deviceId)
            assertEquals(InputDevice.SOURCE_KEYBOARD, dispatched.source)
            assertTrue("downTime should use SystemClock.uptimeMillis()", dispatched.downTime in beforeUptime..afterUptime)
            assertTrue("eventTime should use SystemClock.uptimeMillis()", dispatched.eventTime in beforeUptime..afterUptime)
        }
    }

    @Test
    fun appEnter_manualCtrlEnter_populatesEnterScanCodeAndFallbackMetadata() {
        configureAppEnterOverride(
            packageName = "com.openbubbles.messaging",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_CTRL_ENTER
        )
        val beforeUptime = SystemClock.uptimeMillis()

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_780L, 2_780L)
        )
        val afterUptime = SystemClock.uptimeMillis()

        assertTrue(handled)
        assertEquals(2, recorder.sentKeyEvents.size)
        recorder.sentKeyEvents.forEach { dispatched ->
            assertEquals(KeyEvent.KEYCODE_ENTER, dispatched.keyCode)
            assertTrue(dispatched.isCtrlPressed)
            assertEquals(28, dispatched.scanCode)
            assertEquals(KeyCharacterMap.VIRTUAL_KEYBOARD, dispatched.deviceId)
            assertEquals(InputDevice.SOURCE_KEYBOARD, dispatched.source)
            assertTrue("downTime should use SystemClock.uptimeMillis()", dispatched.downTime in beforeUptime..afterUptime)
            assertTrue("eventTime should use SystemClock.uptimeMillis()", dispatched.eventTime in beforeUptime..afterUptime)
        }
    }

    @Test
    fun appEnter_manualEditorAction_doesNotFallBackToNewline_whenRejected() {
        configureAppEnterOverride(
            packageName = "com.example.unlisted.chat",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION
        )
        recorder.performEditorActionResult = false

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_780L, 2_780L)
        )

        assertTrue(handled)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
        assertTrue(recorder.sentKeyEvents.isEmpty())
        assertFalse(recorder.committedTexts.contains("\n"))
    }

    @Test
    fun appEnter_manualEditorAction_honorsAdvertisedSearchActionDespiteNoEnterFlag() {
        configureAppEnterOverride(
            packageName = "ai.perplexity.app.android",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION,
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        )
        recorder.performEditorActionResult = true

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_785L, 2_785L)
        )

        assertTrue(handled)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEARCH), recorder.editorActions)
        assertTrue(recorder.sentKeyEvents.isEmpty())
        assertFalse(recorder.committedTexts.contains("\n"))
    }

    private fun focusPerplexity(type: Int = 0x2c001, pkg: String = "ai.perplexity.app.android") {
        focusNewField(RecordingInputConnection().apply { textBeforeCursor = "2+2" },
            inputType = type, packageName = pkg, imeOptions = 0x42000000)
    }

    private fun externalEnter(action: Int, repeat: Int = 0, meta: Int = 0, id: Int = 129) =
        KeyEvent(3000L, 3000L + 100L * repeat, action, KeyEvent.KEYCODE_ENTER, repeat,
            meta, id, 28, KeyEvent.FLAG_FROM_SYSTEM, android.view.InputDevice.SOURCE_KEYBOARD)

    @Test
    fun perplexityAppDefaultForwardsOneOriginalEnterPairAndConsumesRepeats() {
        val enter = KeyEvent.KEYCODE_ENTER
        for (type in listOf(0x2c001, 0x22c001)) {
            focusPerplexity(type)
            assertFalse(service.onKeyDown(enter, externalEnter(KeyEvent.ACTION_DOWN)))
            assertTrue(service.onKeyDown(enter, externalEnter(KeyEvent.ACTION_DOWN, repeat = 1)))
            assertTrue(service.onKeyDown(enter, externalEnter(KeyEvent.ACTION_DOWN, repeat = 2,
                meta = KeyEvent.META_SHIFT_ON)))
            assertFalse(service.onKeyUp(enter, externalEnter(KeyEvent.ACTION_UP)))
            assertEquals("2+2", recorder.textBeforeCursor)
            assertTrue(recorder.editorActions.isEmpty())
            assertTrue(recorder.sentKeyEvents.isEmpty())
            assertEquals(0, recorder.commitAttempts)
        }
    }

    @Test
    fun perplexityShiftAndExplicitRulesTakePriorityOverNativeEnter() {
        focusPerplexity()
        val enter = KeyEvent.KEYCODE_ENTER
        assertTrue(service.onKeyDown(enter, externalEnter(KeyEvent.ACTION_DOWN, meta = KeyEvent.META_SHIFT_ON)))
        assertTrue(service.onKeyDown(enter, externalEnter(KeyEvent.ACTION_DOWN, repeat = 1)))
        assertTrue(service.onKeyUp(enter, externalEnter(KeyEvent.ACTION_UP)))
        assertEquals("2+2\n", recorder.textBeforeCursor)
        assertTrue(recorder.sentKeyEvents.isEmpty())
        assertTrue(recorder.editorActions.isEmpty())

        configureAppEnterOverride("ai.perplexity.app.android", SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION)
        focusPerplexity()
        recorder.performEditorActionResult = true
        assertTrue(service.onKeyDown(enter, externalEnter(KeyEvent.ACTION_DOWN)))
        assertTrue(service.onKeyUp(enter, externalEnter(KeyEvent.ACTION_UP)))
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
        assertTrue(recorder.sentKeyEvents.isEmpty())
    }

    @Test
    fun perplexitySoftEnterSendsExactlyOnePairAndShiftCommitsOnlyANewline() {
        focusPerplexity(0x22c001)
        val bar = getField<CandidatesBarController>(service, "candidatesBarController")
        val snapshot = StatusBarController.StatusSnapshot(
            capsLockEnabled = false, shiftPhysicallyPressed = false, shiftOneShot = false,
            ctrlLatchActive = false, ctrlPhysicallyPressed = false, ctrlOneShot = false,
            ctrlLatchFromNavMode = false, altLatchActive = false, altPhysicallyPressed = false,
            altOneShot = false, symPage = 0, activeKeyboardLayoutName = "qwerty"
        )
        modifierController().clearShiftState(resetPressedState = true)
        bar.onSoftwareKeyboardShiftTapped!!.invoke()
        bar.onSoftwareKeyboardNonShiftInteraction!!.invoke()
        assertTrue(bar.onSoftwareKeyboardTextInput!!.invoke("\n", inputConnection, snapshot.copy(shiftOneShot = true)))
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertTrue(recorder.sentKeyEvents.isEmpty())
        recorder.sendKeyEventResult = false
        assertTrue(bar.onSoftwareKeyboardTextInput!!.invoke("\n", inputConnection, snapshot))
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), recorder.sentKeyEvents.map { it.action })
        assertTrue(recorder.sentKeyEvents.all {
            it.keyCode == KeyEvent.KEYCODE_ENTER && it.deviceId == 0 && it.scanCode == 0 &&
                it.source == android.view.InputDevice.SOURCE_KEYBOARD && it.metaState == 0 && it.repeatCount == 0
        })
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertTrue(recorder.editorActions.isEmpty())

        val old = inputConnection
        focusPerplexity()
        assertTrue(bar.onSoftwareKeyboardTextInput!!.invoke("\n", old, snapshot))
        assertTrue(recorder.sentKeyEvents.isEmpty())
        focusPerplexity(pkg = "other.composer")
        assertFalse(bar.onSoftwareKeyboardTextInput!!.invoke("\n", inputConnection, snapshot))
        assertTrue(recorder.sentKeyEvents.isEmpty())
    }

    @Test
    fun perplexityPassThroughOnlyMatchesTheObservedQuestionEditor() {
        focusPerplexity()
        assertTrue(CompatibilityWorkarounds.isPerplexityComposer(editorInfo))
        editorInfo.actionLabel = "Custom"
        assertFalse(CompatibilityWorkarounds.isPerplexityComposer(editorInfo))
        editorInfo.actionLabel = null
        editorInfo.actionId = 42
        assertFalse(CompatibilityWorkarounds.isPerplexityComposer(editorInfo))
        editorInfo.actionId = 0
        editorInfo.imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        assertFalse(CompatibilityWorkarounds.isPerplexityComposer(editorInfo))
        editorInfo.imeOptions = 0x42000000
        editorInfo.inputType = 0x2c001 or InputType.TYPE_TEXT_VARIATION_PASSWORD
        assertFalse(CompatibilityWorkarounds.isPerplexityComposer(editorInfo))
        editorInfo.inputType = InputType.TYPE_CLASS_TEXT
        assertFalse(CompatibilityWorkarounds.isPerplexityComposer(editorInfo))
        focusPerplexity(pkg = "other.composer")
        assertFalse(CompatibilityWorkarounds.isPerplexityComposer(editorInfo))
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_ENTER, externalEnter(KeyEvent.ACTION_DOWN)))
        assertEquals("2+2\n", recorder.textBeforeCursor)
    }

    @Test
    fun appEnter_perplexityGuestFieldDoesNotAdvertiseAnActionButHonorsManualSend() {
        // Perplexity 2.108.0 guest composer on Android 17, actionId = 0.
        val pkg = "ai.perplexity.app.android"
        val flags = EditorInfo.IME_FLAG_NO_FULLSCREEN or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        assertEquals(0x42000000, flags)
        focusNewField(RecordingInputConnection(), inputType = 0x22c001, packageName = pkg, imeOptions = flags)
        pressKey(KeyEvent.KEYCODE_ENTER, 3000L)
        assertTrue(recorder.editorActions.isEmpty())

        configureAppEnterOverride(pkg, SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION, flags)
        focusNewField(RecordingInputConnection(), inputType = 0x22c001, packageName = pkg, imeOptions = flags)
        recorder.performEditorActionResult = true
        pressKey(KeyEvent.KEYCODE_ENTER, 3500L, KeyEvent.META_SHIFT_ON)
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertTrue(recorder.editorActions.isEmpty())
        pressKey(KeyEvent.KEYCODE_ENTER, 4000L)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
        assertTrue(recorder.sentKeyEvents.isEmpty())
    }

    @Test
    fun appEnter_perplexityMultilineSearch_shiftEnterOnlyAddsALineBreak() {
        configureAppEnterOverride(
            packageName = "ai.perplexity.app.android",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION,
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        )
        service.onKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 2_786L, 2_786L))
        service.onKeyDown(KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_787L, 2_787L, KeyEvent.META_SHIFT_ON))
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("\n"), recorder.committedTexts)
    }

    @Test
    fun appEnter_tappedShiftMeansNewlineAndTheNextFreshPressCanSend() {
        configureSearchComposer()
        val modifiers = modifierController()
        modifiers.clearShiftState(resetPressedState = true)
        pressKey(KeyEvent.KEYCODE_SHIFT_LEFT, 3000L)
        assertTrue(modifiers.shiftOneShot)
        assertFalse(modifiers.shiftOneShotAutomatic)
        pressKey(KeyEvent.KEYCODE_ENTER, 3100L)
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertTrue(recorder.editorActions.isEmpty())
        pressKey(KeyEvent.KEYCODE_ENTER, 3300L)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEARCH), recorder.editorActions)
    }

    @Test
    fun appEnter_holdingEnterDoesNotSendAfterReleasingShiftOrRepeatASearch() {
        configureSearchComposer()
        val enter = KeyEvent.KEYCODE_ENTER
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        service.onKeyDown(shift, keyEvent(KeyEvent.ACTION_DOWN, shift, 3000L, 3000L))
        service.onKeyDown(enter, keyEvent(KeyEvent.ACTION_DOWN, enter, 3100L, 3100L, KeyEvent.META_SHIFT_ON))
        service.onKeyUp(shift, keyEvent(KeyEvent.ACTION_UP, shift, 3000L, 3200L))
        assertTrue(service.onKeyDown(enter, keyEvent(KeyEvent.ACTION_DOWN, enter, 3100L, 3600L, repeatCount = 1)))
        service.onKeyUp(enter, keyEvent(KeyEvent.ACTION_UP, enter, 3100L, 3700L))
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("\n"), recorder.committedTexts)
        service.onKeyDown(enter, keyEvent(KeyEvent.ACTION_DOWN, enter, 3800L, 3800L))
        assertTrue(service.onKeyDown(enter, keyEvent(KeyEvent.ACTION_DOWN, enter, 3800L, 4400L, repeatCount = 1)))
        service.onKeyUp(enter, keyEvent(KeyEvent.ACTION_UP, enter, 3800L, 4500L))
        assertEquals(listOf(EditorInfo.IME_ACTION_SEARCH), recorder.editorActions)
    }

    @Test
    fun bouncedShiftEnterDoesNotSubmitWhenShiftIsReleasedBeforeARepeat() {
        configureSearchComposer()
        SettingsManager.setBounceKeysEnabled(service, true)
        SettingsManager.setBounceKeysEnterEnabled(service, true)
        SettingsManager.setBounceKeysDelayMs(service, 100)
        val enter = KeyEvent.KEYCODE_ENTER
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        service.onKeyDown(shift, keyEvent(KeyEvent.ACTION_DOWN, shift, 3000L, 3000L))
        service.onKeyDown(enter, keyEvent(KeyEvent.ACTION_DOWN, enter, 3100L, 3100L, KeyEvent.META_SHIFT_ON))
        assertTrue(service.onKeyUp(enter, keyEvent(KeyEvent.ACTION_UP, enter, 3100L, 3120L, KeyEvent.META_SHIFT_ON)))
        assertTrue(service.onKeyDown(enter, keyEvent(KeyEvent.ACTION_DOWN, enter, 3150L, 3150L, KeyEvent.META_SHIFT_ON)))
        service.onKeyUp(shift, keyEvent(KeyEvent.ACTION_UP, shift, 3000L, 3190L))
        for (repeat in 1..2) {
            val event = keyEvent(KeyEvent.ACTION_DOWN, enter, 3150L, 3600L + repeat * 50, repeatCount = repeat)
            assertTrue(service.onKeyDown(enter, event))
        }
        assertTrue(service.onKeyUp(enter, keyEvent(KeyEvent.ACTION_UP, enter, 3150L, 3900L)))
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertTrue(recorder.editorActions.isEmpty())

        pressKey(enter, 4100L)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEARCH), recorder.editorActions)
    }

    @Test
    fun bouncedShiftEnterRemainsSuppressedWhenAnotherKeyboardReleasesEnter() {
        configureSearchComposer()
        SettingsManager.setBounceKeysEnabled(service, true)
        SettingsManager.setBounceKeysEnterEnabled(service, true)
        SettingsManager.setBounceKeysDelayMs(service, 100)
        val enter = KeyEvent.KEYCODE_ENTER
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        fun event(device: Int, action: Int, down: Long, time: Long, repeats: Int = 0): KeyEvent =
            KeyEvent(down, time, action, enter, repeats,
                if (time < 3350L) KeyEvent.META_SHIFT_ON else 0, device, 28)
        service.onKeyDown(shift, keyEvent(KeyEvent.ACTION_DOWN, shift, 3000L, 3000L))
        assertTrue(service.onKeyDown(enter, event(41, KeyEvent.ACTION_DOWN, 3100L, 3100L)))
        assertTrue(service.onKeyUp(enter, event(41, KeyEvent.ACTION_UP, 3100L, 3120L)))
        assertTrue(service.onKeyDown(enter, event(41, KeyEvent.ACTION_DOWN, 3150L, 3150L)))
        assertTrue(service.onKeyDown(enter, event(42, KeyEvent.ACTION_DOWN, 3290L, 3290L)))
        assertTrue(service.onKeyUp(enter, event(42, KeyEvent.ACTION_UP, 3290L, 3320L)))
        service.onKeyUp(shift, keyEvent(KeyEvent.ACTION_UP, shift, 3000L, 3350L))
        assertTrue(service.onKeyDown(enter, event(41, KeyEvent.ACTION_DOWN, 3150L, 3650L, 1)))
        assertTrue(service.onKeyUp(enter, event(41, KeyEvent.ACTION_UP, 3150L, 3700L)))
        assertEquals(listOf("\n", "\n"), recorder.committedTexts)
        assertTrue(recorder.editorActions.isEmpty())

        assertTrue(service.onKeyDown(enter, event(41, KeyEvent.ACTION_DOWN, 3900L, 3900L)))
        assertTrue(service.onKeyUp(enter, event(41, KeyEvent.ACTION_UP, 3900L, 3920L)))
        assertEquals(listOf(EditorInfo.IME_ACTION_SEARCH), recorder.editorActions)
    }

    @Test
    fun holdingEnterOnDefaultSearchPressesTheActionOnlyOnce() {
        focusNewField(RecordingInputConnection(), inputType = InputType.TYPE_CLASS_TEXT,
            packageName = "search.test", imeOptions = EditorInfo.IME_ACTION_SEARCH)
        recorder.performEditorActionResult = true
        val enter = KeyEvent.KEYCODE_ENTER
        assertTrue(service.onKeyDown(enter, keyEvent(KeyEvent.ACTION_DOWN, enter, 3000L, 3000L)))
        assertTrue(service.onKeyDown(enter, keyEvent(KeyEvent.ACTION_DOWN, enter, 3000L, 3500L, repeatCount = 1)))
        assertTrue(service.onKeyUp(enter, keyEvent(KeyEvent.ACTION_UP, enter, 3000L, 3600L)))
        assertEquals(listOf(EditorInfo.IME_ACTION_SEARCH), recorder.editorActions)
        pressKey(enter, 3800L)
        assertEquals(2, recorder.editorActions.size)
    }

    @Test
    fun manualShiftInDefaultMultilineSendFieldDoesNotSubmit() {
        focusNewField(RecordingInputConnection(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            packageName = "composer.test", imeOptions = EditorInfo.IME_ACTION_SEND)
        recorder.performEditorActionResult = true
        pressKey(KeyEvent.KEYCODE_ENTER, 3000L, KeyEvent.META_SHIFT_ON)
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("\n"), recorder.committedTexts)
    }

    @Test
    fun softwareEnterUsesTheSameShiftAndSearchRulesWithoutConsumingHardwareKeyUp() {
        configureSearchComposer()
        val bar = getField(service, "candidatesBarController") as CandidatesBarController
        val snapshot = StatusBarController.StatusSnapshot(
            capsLockEnabled = false, shiftPhysicallyPressed = false, shiftOneShot = true,
            ctrlLatchActive = false, ctrlPhysicallyPressed = false, ctrlOneShot = false,
            ctrlLatchFromNavMode = false, altLatchActive = false, altPhysicallyPressed = false,
            altOneShot = false, symPage = 0, activeKeyboardLayoutName = "qwerty"
        )
        modifierController().clearShiftState(resetPressedState = true)
        bar.onSoftwareKeyboardShiftTapped!!.invoke()
        assertTrue(modifierController().shiftOneShot)
        bar.onSoftwareKeyboardNonShiftInteraction!!.invoke()
        assertTrue(bar.onSoftwareKeyboardTextInput!!.invoke("\n", inputConnection, snapshot))
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertTrue(recorder.editorActions.isEmpty())
        bar.onSoftwareKeyboardNonShiftInteraction!!.invoke()
        assertTrue(bar.onSoftwareKeyboardTextInput!!.invoke("\n", inputConnection, snapshot.copy(shiftOneShot = false)))
        assertEquals(listOf(EditorInfo.IME_ACTION_SEARCH), recorder.editorActions)
        assertTrue(getField<Set<*>>(service, "consumedEnterKeys").isEmpty())
    }

    @Test
    fun enterRepeatsAfterPickingEmojiDoNotSubmitToUnderlyingEditor() {
        configureSearchComposer()
        val picker = openEmojiPickerSearch()
        val entry = rocks.pkb.plektra.data.emoji.EmojiRepository.EmojiEntry(ROCKET, emptyList())
        val top = rocks.pkb.plektra.data.emoji.EmojiSearchRepository.EmojiSearchResult(entry, "travel", 1)
        setField(picker, "lastSearchResults", listOf(top))
        val enter = KeyEvent.KEYCODE_ENTER
        assertTrue(service.onKeyDown(enter, keyEvent(KeyEvent.ACTION_DOWN, enter, 3000L, 3000L)))
        assertEquals(listOf(ROCKET), recorder.committedTexts)
        assertFalse(picker.isSearchInputActive())
        assertTrue(service.onKeyDown(enter, keyEvent(KeyEvent.ACTION_DOWN, enter, 3000L, 3500L, repeatCount = 1)))
        assertTrue(service.onKeyUp(enter, keyEvent(KeyEvent.ACTION_UP, enter, 3000L, 3600L)))
        assertTrue(recorder.editorActions.isEmpty())
        pressKey(enter, 3800L)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEARCH), recorder.editorActions)
    }

    @Test
    fun manualSoftwareShiftWithoutAnEditorActionDoesNotFallThroughToPlainEnter() {
        focusNewField(RecordingInputConnection(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            packageName = "composer.test", imeOptions = EditorInfo.IME_FLAG_NO_ENTER_ACTION)
        val bar = getField<CandidatesBarController>(service, "candidatesBarController")
        val snapshot = StatusBarController.StatusSnapshot(
            capsLockEnabled = false, shiftPhysicallyPressed = false, shiftOneShot = true,
            ctrlLatchActive = false, ctrlPhysicallyPressed = false, ctrlOneShot = false,
            ctrlLatchFromNavMode = false, altLatchActive = false, altPhysicallyPressed = false,
            altOneShot = false, symPage = 0, activeKeyboardLayoutName = "qwerty"
        )
        modifierController().clearShiftState(resetPressedState = true)
        bar.onSoftwareKeyboardShiftTapped!!.invoke()
        bar.onSoftwareKeyboardNonShiftInteraction!!.invoke()
        assertTrue(bar.onSoftwareKeyboardTextInput!!.invoke("\n", inputConnection, snapshot))
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertTrue(recorder.editorActions.isEmpty())
        assertTrue(recorder.sentKeyEvents.isEmpty())
        assertTrue(getField<Set<*>>(service, "consumedEnterKeys").isEmpty())
        modifierController().clearShiftState(resetPressedState = true)
        modifierController().altOneShot = true
        setField(service, "clearAltOnSpaceEnabled", true)
        assertFalse(bar.onSoftwareKeyboardTextInput!!.invoke("\n", inputConnection,
            snapshot.copy(shiftOneShot = false, altOneShot = true)))
        assertFalse(modifierController().altOneShot)
    }

    @Test
    fun changingActiveProfileRefreshesNeuralLanguagesInTheSameField() {
        val app = RuntimeEnvironment.getApplication()
        val configuration = rocks.pkb.plektra.KeyboardBarConfiguration
        SettingsManager.setSuggestionsEnabled(app, false)
        configuration.setSlimProfile(app, configuration.read(app).slimProfile.copy(suggestions = true))
        SettingsManager.setExperimentalSuggestionsEnabled(app, true)
        SettingsManager.setNeuralLmRerankEnabled(app, true)
        val router = getField<Any>(service, "neuralReranker")
        fun hasLanguages() = getField<List<java.util.Locale>>(router, "locales").isNotEmpty()
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(hasLanguages())
        SettingsManager.setStatusBarPresentationMode(app, SettingsManager.StatusBarPresentationMode.SLIM)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(SettingsManager.getSlimModeActive(app))
        assertTrue(hasLanguages())
        SettingsManager.setStatusBarPresentationMode(app, SettingsManager.StatusBarPresentationMode.FULL_STATUS_BAR)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(hasLanguages())
    }

    private fun enableEmojiBar() {
        val app = RuntimeEnvironment.getApplication()
        SettingsManager.setEmojiShortcodesEnabled(app, true)
        SettingsManager.setEmojiSymbolsPresentation(app, ExpansionPresentation.SUGGESTION_BAR)
        SettingsManager.setEmojiSymbolsActivationPolicy(app, ExpansionActivationPolicy(false, false, false, true))
        SettingsManager.setEmojiSymbolsExactOnClose(app, false)
        setField(service, "emojiShortcodeSource", EmojiShortcodeSource(app.assets, EmojiAvailability.bundledFont { true }))
    }

    @Test
    fun acceptingCafeEndsGermanMultiTapBeforeTheNextE() {
        configureSearchComposer()
        useLayout("german_multitap_qwertz")
        enableEmojiBar()
        val field = android.widget.EditText(RuntimeEnvironment.getApplication())
        val editor = checkNotNull(field.onCreateInputConnection(EditorInfo()))
        setField(service, "mInputConnection", editor)
        setField(service, "mStartedInputConnection", editor)
        val cycle = getField<MultiTapController>(service, "multiTapController")
        editor.commitText("😄:caf", 1)
        pressKey(KeyEvent.KEYCODE_E, 3000L)
        assertEquals("😄:cafe", field.text.toString())
        assertTrue(cycle.state.active)
        pressKey(KeyEvent.KEYCODE_ENTER, 3100L)
        assertEquals("😄☕", field.text.toString())
        assertFalse(cycle.state.active)
        pressKey(KeyEvent.KEYCODE_E, 3200L)
        assertEquals("😄☕e", field.text.toString())
        pressKey(KeyEvent.KEYCODE_E, 3300L)
        assertEquals("😄☕€", field.text.toString())
    }

    private fun startGermanMultiTapWithoutOffsets(holdA: Boolean = false): android.widget.EditText {
        useLayout("german_multitap_qwertz")
        val field = android.widget.EditText(RuntimeEnvironment.getApplication())
        inputConnection = object : android.view.inputmethod.InputConnectionWrapper(
            checkNotNull(field.onCreateInputConnection(EditorInfo())), false
        ) {
            override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence? =
                if (holdA) null else super.getTextBeforeCursor(n, flags)
            override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int) = null
            override fun getExtractedText(request: android.view.inputmethod.ExtractedTextRequest?, flags: Int) = null
        }
        setField(service, "mInputConnection", inputConnection)
        setField(service, "mStartedInputConnection", inputConnection)
        inputConnection.commitText("Test", 1)
        if (holdA) {
            holdHardwareA()
        } else {
            pressKey(KeyEvent.KEYCODE_A, 3000L)
        }
        assertEquals("Testa", field.text.toString())
        assertEquals(4, android.view.inputmethod.BaseInputConnection.getComposingSpanStart(field.text))
        assertTrue(getField<MultiTapController>(service, "multiTapController").state.active)
        return field
    }

    private fun holdHardwareA() {
        SettingsManager.setLongPressModifier(service, "shift")
        SettingsManager.setLongPressThreshold(service, 50L)
        val a = KeyEvent.KEYCODE_A
        service.onKeyDown(a, keyEvent(KeyEvent.ACTION_DOWN, a, 3000L, 3000L))
        assertTrue(getField<AlternateCharacterManager>(service, "alternateCharacterManager").hasPendingPress(a))
    }

    private fun checkHeldAAfterTimer(field: android.widget.EditText, expected: String) {
        val a = KeyEvent.KEYCODE_A
        shadowOf(android.os.Looper.getMainLooper()).idleFor(60, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertEquals(expected, field.text.toString())
        service.onKeyUp(a, keyEvent(KeyEvent.ACTION_UP, a, 3000L, 3070L))
        assertEquals(expected, field.text.toString())
    }

    @Test
    fun softLetterWhileHardwareAIsHeldPreservesBothLettersWithoutReadableText() {
        val field = startGermanMultiTapWithoutOffsets(holdA = true)
        SoftwareKeyboardHarness().tap("b")
        assertEquals("Testab", field.text.toString())
        checkHeldAAfterTimer(field, "Testab")
    }

    @Test
    fun softLetterWhileHardwareAIsHeldStillAllowsVerifiedShiftAtTheOriginalAnchor() {
        useLayout("german_multitap_qwertz")
        val field = android.widget.EditText(RuntimeEnvironment.getApplication())
        inputConnection = checkNotNull(field.onCreateInputConnection(EditorInfo()))
        setField(service, "mInputConnection", inputConnection)
        setField(service, "mStartedInputConnection", inputConnection)
        inputConnection.commitText("Test", 1)
        holdHardwareA()
        SoftwareKeyboardHarness().tap("b")
        assertEquals("Testab", field.text.toString())
        service.onUpdateSelection(4, 4, 6, 6, -1, -1)
        checkHeldAAfterTimer(field, "TestAb")
    }

    @Test
    fun hardwareBoundariesFinishTheHeldQwertyLetterBeforeCommitting() {
        SettingsManager.setAppEnterBehaviorOverride(service, "chat.test", SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE)
        for ((key, suffix) in listOf(KeyEvent.KEYCODE_SPACE to " ", KeyEvent.KEYCODE_PERIOD to ".",
            KeyEvent.KEYCODE_ENTER to "\n")) {
            focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                "chat.test", EditorInfo.IME_ACTION_SEND)
            useLayout("qwerty")
            val editor = object : RefuseFirstEdit("Test", false) {
                override fun getExtractedText(request: android.view.inputmethod.ExtractedTextRequest?, flags: Int) = null
                override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int) = null
            }
            attachBoundaryEditor(editor)
            holdHardwareA()
            assertEquals("Testa", editor.getTextBeforeCursor(5, 0).toString())
            assertEquals(4, android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editor.field.text))
            pressKey(key, 3005L)
            service.onKeyUp(KeyEvent.KEYCODE_A, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, 3000L, 3040L))
            assertEquals("Testa$suffix", editor.text)
            shadowOf(android.os.Looper.getMainLooper()).idleFor(60, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals("Testa$suffix", editor.text)
            assertEquals(-1, android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editor.field.text))
        }
    }

    @Test
    fun heldGermanMultiTapUsesTheAbsoluteSurroundingTextOffsetWithoutExtractedText() {
        checkSurroundingTextLongPress(loseOffset = false)
    }

    @Test
    fun heldGermanMultiTapDoesNotGuessTheRangeWhenTheEditorLosesItsOffset() {
        checkSurroundingTextLongPress(loseOffset = true)
    }

    private fun checkSurroundingTextLongPress(loseOffset: Boolean) {
        useLayout("german_multitap_qwertz")
        var validOffset = true
        val regions = mutableListOf<Pair<Int, Int>>()
        val editor = object : RefuseFirstEdit("Test", false) {
            override fun getExtractedText(request: android.view.inputmethod.ExtractedTextRequest?, flags: Int) = null
            override fun getSurroundingText(beforeLength: Int, afterLength: Int, flags: Int): android.view.inputmethod.SurroundingText {
                val suffix = text.takeLast(minOf(beforeLength, 2))
                val offset = if (validOffset) text.length - suffix.length else -1
                return android.view.inputmethod.SurroundingText(suffix, suffix.length, suffix.length, offset)
            }
            override fun setComposingRegion(start: Int, end: Int): Boolean {
                regions += start to end
                return super.setComposingRegion(start, end)
            }
        }
        attachBoundaryEditor(editor)
        holdHardwareA()
        assertEquals("Testa", editor.text)
        assertEquals(-1, android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editor.field.text))
        validOffset = !loseOffset
        checkHeldAAfterTimer(editor.field, if (loseOffset) "Testa" else "TestA")
        assertEquals(if (loseOffset) emptyList() else listOf(4 to 5), regions)
        assertEquals(if (loseOffset) listOf("a") else listOf("a", "A"), editor.attempts)
    }

    @Test
    fun heldHardwareAWithoutAnotherEditStillShiftsInAnUnreadableEditor() {
        val field = startGermanMultiTapWithoutOffsets(holdA = true)
        service.onUpdateSelection(4, 4, 5, 5, 4, 5)
        checkHeldAAfterTimer(field, "TestA")
    }

    @Test
    fun movingTheCursorBeforeHeldHardwareAInvalidatesTheUnreadableTarget() {
        val field = startGermanMultiTapWithoutOffsets(holdA = true)
        field.setSelection(2)
        service.onUpdateSelection(5, 5, 2, 2, 4, 5)
        checkHeldAAfterTimer(field, "Testa")
        assertEquals(2, field.selectionStart)
        assertEquals(2, field.selectionEnd)
        assertEquals(-1, android.view.inputmethod.BaseInputConnection.getComposingSpanStart(field.text))
    }

    @Test
    fun symbolFallbackWhileHardwareAIsHeldKeepsTheInsertedSymbol() {
        val field = startGermanMultiTapWithoutOffsets(holdA = true)
        val bar = getField<CandidatesBarController>(service, "candidatesBarController")
        assertFalse(bar.onSoftwareKeyboardBoundaryTextInput!!.invoke("€", inputConnection))
        inputConnection.commitText("€", 1)
        assertEquals("Testa€", field.text.toString())
        checkHeldAAfterTimer(field, "Testa€")
    }

    @Test
    fun directSymbolControlWhileHardwareAIsHeldKeepsThePeriod() {
        val field = startGermanMultiTapWithoutOffsets(holdA = true)
        val bar = getField<CandidatesBarController>(service, "candidatesBarController")
        getField<StatusBarController>(bar, "inputStatusBar").beforeDirectSoftwareEdit!!.invoke()
        inputConnection.commitText(".", 1)
        assertEquals("Testa.", field.text.toString())
        checkHeldAAfterTimer(field, "Testa.")
    }

    @Test
    fun emojiPickerWhileHardwareAIsHeldKeepsTheWholeEmoji() {
        val field = startGermanMultiTapWithoutOffsets(holdA = true)
        val bar = getField<CandidatesBarController>(service, "candidatesBarController")
        bar.onEmojiPickerCommittingText!!.invoke("😄") { inputConnection.commitText("😄", 1) }
        assertEquals("Testa😄", field.text.toString())
        checkHeldAAfterTimer(field, "Testa😄")
    }

    @Test
    fun softLetterAfterHardwareMultiTapAppendsWithoutReplacingTheComposingLetter() {
        val field = startGermanMultiTapWithoutOffsets()
        SoftwareKeyboardHarness().tap("b")
        assertEquals("Testab", field.text.toString())
        assertFalse(getField<MultiTapController>(service, "multiTapController").state.active)
        assertEquals(-1, android.view.inputmethod.BaseInputConnection.getComposingSpanStart(field.text))
    }

    @Test
    fun repeatedHardwareTapWithoutOffsetsStillCyclesTheComposingLetter() {
        val field = startGermanMultiTapWithoutOffsets()
        pressKey(KeyEvent.KEYCODE_A, 3100L)
        assertEquals("Testä", field.text.toString())
    }

    @Test
    fun softBoundariesFinishHardwareMultiTapBeforeEditingWithoutOffsets() {
        SettingsManager.setAppEnterBehaviorOverride(service, "chat.test", SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE)
        val bar = getField<CandidatesBarController>(service, "candidatesBarController")
        val snapshot = StatusBarController.StatusSnapshot(
            capsLockEnabled = false, shiftPhysicallyPressed = false, shiftOneShot = false,
            ctrlLatchActive = false, ctrlPhysicallyPressed = false, ctrlOneShot = false,
            ctrlLatchFromNavMode = false, altLatchActive = false, altPhysicallyPressed = false,
            altOneShot = false, symPage = 0, shouldDisableSuggestions = true,
            shouldDisableAutoCorrect = true, activeKeyboardLayoutName = "german_multitap_qwertz"
        )
        for (text in listOf(".", " ", "\n", "€")) {
            focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                "chat.test", EditorInfo.IME_ACTION_SEND)
            val field = startGermanMultiTapWithoutOffsets()
            if (text == "€") {
                // Touch symbols fall back to a direct commit when they are not punctuation.
                assertFalse(bar.onSoftwareKeyboardBoundaryTextInput!!.invoke(text, inputConnection))
                inputConnection.commitText(text, 1)
            } else {
                assertTrue(bar.onSoftwareKeyboardTextInput!!.invoke(text, inputConnection, snapshot))
            }
            assertEquals("Testa$text", field.text.toString())
            assertFalse(getField<MultiTapController>(service, "multiTapController").state.active)
        }
    }

    @Test
    fun rejectedGermanMultiTapDoesNotArmALongPressOrReplaceExistingText() {
        useLayout("german_multitap_qwertz")
        SettingsManager.setLongPressModifier(service, "shift")
        recorder.textBeforeCursor = "Test"
        recorder.commitResult = false
        val key = KeyEvent.KEYCODE_A
        service.onKeyDown(key, keyEvent(KeyEvent.ACTION_DOWN, key, 3000L, 3000L))
        assertFalse(getField<AlternateCharacterManager>(service, "alternateCharacterManager").hasPendingPress(key))
        service.onKeyUp(key, keyEvent(KeyEvent.ACTION_UP, key, 3000L, 3030L))
        assertFalse(getField<MultiTapController>(service, "multiTapController").state.active)
        assertEquals("Test", recorder.textBeforeCursor)
        recorder.commitResult = true
        pressKey(KeyEvent.KEYCODE_A, 3100L)
        assertEquals("Testa", recorder.textBeforeCursor)
        assertTrue(recorder.deleteSurroundingTextCalls.isEmpty())
    }

    @Test
    fun shiftedShortcodeDelimiterDoesNotTurnTheNextPlainEnterIntoShiftEnter() {
        configureSearchComposer()
        enableEmojiBar()
        val modifiers = modifierController()
        modifiers.clearShiftState(resetPressedState = true)
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        val shiftMeta = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        val router = getField<InputEventRouter>(service, "inputEventRouter")
        fun typeColon(time: Long) {
            service.onKeyDown(shift, keyEvent(KeyEvent.ACTION_DOWN, shift, time, time))
            assertTrue(modifiers.shiftPhysicallyPressed)
            assertTrue(modifiers.shiftOneShot)
            // Supply the resolved character so this exercises the hardware pipeline
            // independently of the test host's virtual key map.
            val semicolon = KeyEvent.KEYCODE_SEMICOLON
            assertTrue(router.handleTextInputPipeline(
                context = service,
                keyCode = semicolon,
                event = keyEvent(KeyEvent.ACTION_DOWN, semicolon, time + 10, time + 10, shiftMeta),
                inputConnection = inputConnection,
                shouldDisableSuggestions = false,
                shouldDisableAutoCorrect = false,
                shouldDisableAutoCapitalize = false,
                shouldDisableDoubleSpaceToPeriod = false,
                isAutoCorrectEnabled = false,
                textInputController = getField(service, "textInputController"),
                autoCorrectionManager = getField(service, "autoCorrectionManager"),
                inputContextState = getField(service, "inputContextState"),
                enableShiftOneShot = null,
                typedText = ":",
                updateStatusBar = {}
            ))
            assertTrue(modifiers.shiftPhysicallyPressed)
            service.onKeyUp(shift, keyEvent(KeyEvent.ACTION_UP, shift, time, time + 40))
            assertFalse(modifiers.shiftOneShot)
        }

        recorder.textBeforeCursor = "😄👋"
        typeColon(3000L)
        recorder.textBeforeCursor += "Smile"
        modifiers.registerNonModifierKey()
        typeColon(4000L)
        assertEquals("😄👋:Smile:", recorder.textBeforeCursor)
        pressKey(KeyEvent.KEYCODE_ENTER, 4200L)
        assertEquals(listOf(":", ":", "😀"), recorder.committedTexts)
        assertTrue(recorder.editorActions.isEmpty())
    }

    @Test
    fun explicitShiftEnterStillInsertsNewlineWithVisibleEmojiMatches() {
        configureSearchComposer()
        enableEmojiBar()
        modifierController().clearShiftState(resetPressedState = true)
        recorder.textBeforeCursor = "😄👋:Smile:"
        getField<TextExpansionController>(service, "textExpansionController").refresh()
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        service.onKeyDown(shift, keyEvent(KeyEvent.ACTION_DOWN, shift, 3000L, 3000L))
        pressKey(KeyEvent.KEYCODE_ENTER, 3100L, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON)
        service.onKeyUp(shift, keyEvent(KeyEvent.ACTION_UP, shift, 3000L, 3200L))
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertTrue(recorder.editorActions.isEmpty())
    }

    @Test
    fun slimShortcodeRefreshReplacesAnAlreadyRenderedEmptyRowAndClearsItAgain() {
        val app = RuntimeEnvironment.getApplication()
        val configuration = rocks.pkb.plektra.KeyboardBarConfiguration
        configuration.setSlimProfile(app, configuration.read(app).slimProfile.copy(suggestions = true))
        SettingsManager.setStatusBarPresentationMode(app, SettingsManager.StatusBarPresentationMode.SLIM)
        SettingsManager.setSoftwareKeyboardMode(app, SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL)
        SettingsManager.setExperimentalSuggestionsEnabled(app, true)
        enableEmojiBar()
        val bars = getField<CandidatesBarController>(service, "candidatesBarController")
        bars.setSlimModeActive(true)
        bars.getInputView()
        val status = getField<StatusBarController>(bars, "inputStatusBar")
        val row = getField<Any>(status, "fullSuggestionsBar")
        fun buttons() = getField<List<android.widget.TextView>>(row, "suggestionButtons")
        val expansion = getField<TextExpansionController>(service, "textExpansionController")
        val render = service.javaClass.getDeclaredMethod("updateStatusBarText").apply { isAccessible = true }

        // The delimiter resets ordinary suggestions synchronously. Run the delayed
        // expansion callback only after the resulting empty strip has been cached.
        recorder.textBeforeCursor = "😄👋:Smile:"
        render.invoke(service)
        val before = getField<StatusBarController.StatusSnapshot>(service, "lastRenderedStatusSnapshot")
        assertEquals(3, buttons().size)
        assertTrue(buttons().all { it.text.isBlank() })
        expansion.refresh()
        assertEquals(before, getField<StatusBarController.StatusSnapshot>(service, "lastRenderedStatusSnapshot"))
        assertEquals(3, buttons().size)
        assertTrue(buttons().all { it.text.endsWith(":smile:") && it.isClickable && it.visibility == android.view.View.VISIBLE })
        // A later ordinary refresh must not overwrite the expansion.
        render.invoke(service)
        assertTrue(buttons().all { it.text.endsWith(":smile:") })
        expansion.clear()
        assertEquals(3, buttons().size)
        assertTrue(buttons().all { it.text.isBlank() })

        // Hardware Enter revalidates the editor even before a new delayed refresh.
        pressKey(KeyEvent.KEYCODE_ENTER, 3000L)
        assertEquals(listOf("😀"), recorder.committedTexts)
        assertTrue(recorder.editorActions.isEmpty())
        assertTrue(recorder.sentKeyEvents.none { it.keyCode == KeyEvent.KEYCODE_ENTER })
    }

    @Test
    fun appEnter_automaticCapitalizationStillAcceptsAnEmojiInsteadOfSubmitting() {
        val app = RuntimeEnvironment.getApplication()
        configureSearchComposer()
        SettingsManager.setEmojiShortcodesEnabled(app, true)
        SettingsManager.setEmojiSymbolsPresentation(app, ExpansionPresentation.SUGGESTION_BAR)
        SettingsManager.setEmojiSymbolsActivationPolicy(app, ExpansionActivationPolicy(false, false, false, true))
        SettingsManager.setEmojiSymbolsExactOnClose(app, false)
        setField(service, "emojiShortcodeSource", EmojiShortcodeSource(app.assets, EmojiAvailability.bundledFont { true }))
        recorder.textBeforeCursor = ":grinning_face"
        getField<TextExpansionController>(service, "textExpansionController").refresh()
        val modifiers = modifierController()
        modifiers.clearShiftState(resetPressedState = true)
        modifiers.requestShiftOneShotFromAutoCap()
        assertTrue(modifiers.shiftOneShotAutomatic)
        pressKey(KeyEvent.KEYCODE_ENTER, 3000L)
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("😀"), recorder.committedTexts)
    }

    @Test
    fun appEnter_automaticCapitalizationDoesNotOverrideSend() {
        configureSearchComposer()
        val modifiers = modifierController()
        modifiers.clearShiftState(resetPressedState = true)
        modifiers.requestShiftOneShotFromAutoCap()
        assertTrue(modifiers.shiftOneShotAutomatic)
        pressKey(KeyEvent.KEYCODE_ENTER, 3000L)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEARCH), recorder.editorActions)
        assertTrue(recorder.committedTexts.isEmpty())
    }

    private fun configureSearchComposer() {
        configureAppEnterOverride(
            packageName = "ai.perplexity.app.android",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION,
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        )
        recorder.performEditorActionResult = true
    }

    @Test
    fun appEnter_manualEditorAction_honorsCustomActionId() {
        configureAppEnterOverride(
            packageName = "com.example.ai.composer",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION,
            imeOptions = EditorInfo.IME_FLAG_NO_ENTER_ACTION,
            actionId = 42
        )
        recorder.performEditorActionResult = true

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_790L, 2_790L)
        )

        assertTrue(handled)
        assertEquals(listOf(42), recorder.editorActions)
        assertTrue(recorder.sentKeyEvents.isEmpty())
        assertFalse(recorder.committedTexts.contains("\n"))
    }

    @Test
    fun appEnter_manualEditorAction_rejectedAdvertisedActionConsumesWithoutNewlineOrFallback() {
        configureAppEnterOverride(
            packageName = "ai.perplexity.app.android",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION,
            imeOptions = EditorInfo.IME_ACTION_SEARCH or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        )
        recorder.performEditorActionResult = false

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_795L, 2_795L)
        )

        assertTrue(handled)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEARCH), recorder.editorActions)
        assertTrue(recorder.sentKeyEvents.isEmpty())
        assertFalse(recorder.committedTexts.contains("\n"))
    }

    @Test
    fun appEnter_manualEditorAction_sendsWhenTheEditorDisablesFrameworkNextOrDone() {
        for (action in listOf(EditorInfo.IME_ACTION_NEXT, EditorInfo.IME_ACTION_DONE, EditorInfo.IME_ACTION_PREVIOUS)) {
            configureAppEnterOverride(
                packageName = "com.Slack",
                strategy = SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION,
                imeOptions = action or EditorInfo.IME_FLAG_NO_ENTER_ACTION
            )
            recorder.performEditorActionResult = true

            val handled = service.onKeyDown(
                KeyEvent.KEYCODE_ENTER,
                keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_798L, 2_798L)
            )

            assertTrue(handled)
            assertEquals("action $action", listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
            assertFalse(recorder.committedTexts.contains("\n"))
        }
    }

    @Test
    fun appEnter_automaticMessengerStrategy_keepsSendWhenEditorDisablesItsAdvertisedAction() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAppEnterBehaviorEnabled(context, true)
        SettingsManager.setAppEnterBehaviorOverrides(context, emptyList())
        focusNewField(
            newRecorder = RecordingInputConnection(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            packageName = "com.whatsapp",
            imeOptions = EditorInfo.IME_ACTION_NEXT or EditorInfo.IME_FLAG_NO_ENTER_ACTION
        )
        recorder.performEditorActionResult = true

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_797L, 2_797L)
        )

        assertTrue(handled)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
        assertFalse(recorder.committedTexts.contains("\n"))
    }

    @Test
    fun appEnter_manualPlainEnter_consumesMatchingKeyUpAfterInputRestart() {
        configureAppEnterOverride(
            packageName = "com.openbubbles.messaging",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_PLAIN_ENTER
        )

        val downHandled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_785L, 2_785L)
        )
        assertTrue(downHandled)
        assertEquals(2, recorder.sentKeyEvents.size)

        // Simulate the Enter action advancing focus to another box before key release.
        service.onFinishInput()
        focusNewField(
            newRecorder = RecordingInputConnection(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS,
            packageName = "com.openbubbles.messaging"
        )

        val upHandled = service.onKeyUp(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 2_785L, 2_830L)
        )

        assertTrue(upHandled)
        assertTrue(recorder.sentKeyEvents.isEmpty())
    }

    @Test
    fun editorActionEnter_consumesMatchingKeyUpWhenFieldCloses() {
        configureAppEnterOverride(
            packageName = "com.example.unlisted.chat",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION
        )
        recorder.performEditorActionResult = false

        val downHandled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_790L, 2_790L)
        )
        assertTrue(downHandled)

        service.onFinishInput()
        val closedInfo = EditorInfo()
        setField(service, "mInputConnection", null)
        setField(service, "mStartedInputConnection", null)
        setField(service, "mInputEditorInfo", closedInfo)
        service.onStartInput(closedInfo, false)

        val upHandled = service.onKeyUp(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 2_790L, 2_835L)
        )

        assertTrue(upHandled)
    }

    @Test
    fun unhandledEnter_passesKeyUpThroughAfterPreviousLostKeyUp() {
        configureAppEnterOverride(
            packageName = "com.example.unlisted.chat",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION
        )
        assertTrue(
            service.onKeyDown(
                KeyEvent.KEYCODE_ENTER,
                keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_795L, 2_795L)
            )
        )

        // Switch to a restricted field with no IME action without delivering the previous key-up.
        SettingsManager.setAppEnterBehaviorOverrides(service, emptyList())
        SettingsManager.setAutoCorrectEnabled(service, false)
        SettingsManager.setAutoReplaceOnSpaceEnter(service, false)
        service.onFinishInput()
        recorder = RecordingInputConnection()
        inputConnection = recorder.asProxy()
        editorInfo = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_NONE
            packageName = "com.example.plain.editor"
        }
        setField(service, "mInputConnection", inputConnection)
        setField(service, "mStartedInputConnection", inputConnection)
        setField(service, "mInputEditorInfo", editorInfo)
        service.onStartInput(editorInfo, false)

        val downHandled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_850L, 2_850L)
        )
        val upHandled = service.onKeyUp(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 2_850L, 2_890L)
        )

        assertFalse(downHandled)
        assertFalse(upHandled)
    }

    @Test
    fun unhandledEnter_withNoEditableField_passesKeyUpThroughAfterPreviousLostKeyUp() {
        configureAppEnterOverride(
            packageName = "com.example.unlisted.chat",
            strategy = SettingsManager.ENTER_SEND_STRATEGY_EDITOR_ACTION
        )
        assertTrue(
            service.onKeyDown(
                KeyEvent.KEYCODE_ENTER,
                keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_795L, 2_795L)
            )
        )

        // Close the editor without delivering the previous key-up, leaving no editable field.
        service.onFinishInput()
        val closedInfo = EditorInfo()
        setField(service, "mInputConnection", null)
        setField(service, "mStartedInputConnection", null)
        setField(service, "mInputEditorInfo", closedInfo)
        service.onStartInput(closedInfo, false)

        val downHandled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_850L, 2_850L)
        )
        val upHandled = service.onKeyUp(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 2_850L, 2_890L)
        )

        assertFalse(downHandled)
        assertFalse(upHandled)
    }

    @Test
    fun consumedEnter_clearsPendingAltLongPressStateOnKeyUp() {
        SettingsManager.setAppEnterBehaviorOverrides(service, emptyList())
        SettingsManager.setLongPressModifier(service, "alt")
        service.addAltKeyMapping(KeyEvent.KEYCODE_ENTER, "⏎")
        service.onFinishInput()
        recorder = RecordingInputConnection()
        inputConnection = recorder.asProxy()
        editorInfo = EditorInfo().apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            imeOptions = EditorInfo.IME_ACTION_NONE
            packageName = "com.example.plain.editor"
        }
        setField(service, "mInputConnection", inputConnection)
        setField(service, "mStartedInputConnection", inputConnection)
        setField(service, "mInputEditorInfo", editorInfo)
        service.onStartInput(editorInfo, false)

        val altManager = getField<AlternateCharacterManager>(service, "alternateCharacterManager")
        val downHandled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, 2_900L, 2_900L)
        )
        assertTrue(downHandled)
        assertTrue(altManager.hasPendingPress(KeyEvent.KEYCODE_ENTER))

        val upHandled = service.onKeyUp(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ENTER, 2_900L, 2_930L)
        )
        assertTrue(upHandled)
        assertFalse(altManager.hasPendingPress(KeyEvent.KEYCODE_ENTER))
    }

    @Test
    fun capWords_allAutoCapDisabled_clicksPowerAltPThenAStaysLowercase() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, false)
        SettingsManager.setAutoCapitalizeAfterPeriod(context, false)
        SettingsManager.setPhysicalKeyboardProfileOverride(context, "clicks_power")
        setField(service, "physicalKeyboardProfileOverride", "clicks_power")
        getField<AlternateCharacterManager>(service, "alternateCharacterManager")
            .reloadModifierAndDeviceSymMappings()
        focusNewField(
            newRecorder = RecordingInputConnection(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS
        )

        assertFalse(modifierController().shiftOneShot)

        val t0 = 2_800L
        tapAlt(t0)
        service.onKeyDown(
            KeyEvent.KEYCODE_P,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_P, t0 + 40L, t0 + 40L)
        )
        service.onKeyUp(
            KeyEvent.KEYCODE_P,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_P, t0 + 40L, t0 + 60L)
        )
        service.onKeyDown(
            KeyEvent.KEYCODE_A,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, t0 + 80L, t0 + 80L)
        )

        assertEquals("@a", recorder.textBeforeCursor)
        assertFalse(
            AutoCapitalizeHelper.shouldCapitalizeAfterBoundary(
                context = context,
                state = InputContextState.fromEditorInfo(editorInfo),
                inputConnection = inputConnection,
                keyCode = KeyEvent.KEYCODE_SPACE
            )
        )
    }

    @Test
    fun autoCap_manualShiftOff_doesNotLeakIntoAnotherEmptyField() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, true)
        SettingsManager.setAutoCapitalizeAfterPeriod(context, true)

        service.onStartInput(editorInfo, false)
        assertTrue(modifierController().shiftOneShot)

        tapShift(2_900L)
        assertFalse(modifierController().shiftOneShot)

        focusNewField(RecordingInputConnection())

        assertTrue(modifierController().shiftOneShot)
    }

    @Test
    fun uyghurLayout_neverAutomaticallySelectsExtraLettersButManualShiftWorks() {
        SettingsManager.setKeyboardLayoutAutoByLocale(service, false)
        SettingsManager.setKeyboardLayout(service, "uyghur")
        LayoutMappingRepository.loadLayout(service.assets, "uyghur", service)
        editorInfo.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_WORDS

        service.onStartInput(editorInfo, false)
        assertFalse(modifierController().shiftOneShot)
        assertFalse(LayoutMappingRepository.supportsAutoCapitalization)
        tapShift(3_000L)
        assertTrue(modifierController().shiftOneShot)

        editorInfo.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        service.onStartInput(editorInfo, false)
        assertFalse(modifierController().capsLockEnabled)

        LayoutMappingRepository.loadLayout(service.assets, "qwerty", service)
        assertTrue(LayoutMappingRepository.supportsAutoCapitalization)
    }

    @Test
    fun switchingToUyghur_clearsPendingCapitalizationFromEnglish() {
        service.onStartInput(editorInfo, false)
        assertTrue(modifierController().shiftOneShot)
        switchSubtype("ug:uyghur")
        assertFalse(modifierController().shiftOneShot)
        assertEquals("د", LayoutMappingRepository.getLowercase(KeyEvent.KEYCODE_D))
    }

    @Test
    fun switchingToUyghur_suspendsFieldCapsLockAndRestoresItOnLatin() {
        SettingsManager.setKeyboardLayoutAutoByLocale(service, false)
        SettingsManager.setKeyboardLayout(service, "qwerty")
        SettingsManager.setAutoCorrectEnabled(service, false)
        LayoutMappingRepository.loadLayout(service.assets, "qwerty", service)
        editorInfo.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        service.onStartInput(editorInfo, false)
        assertTrue(modifierController().capsLockEnabled)

        switchSubtype("ug:uyghur")
        assertFalse(modifierController().capsLockEnabled)
        service.onKeyDown(KeyEvent.KEYCODE_D, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_D, 10_000L, 10_000L))
        service.onKeyUp(KeyEvent.KEYCODE_D, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_D, 10_000L, 10_030L))
        assertEquals("د", recorder.committedTexts.joinToString(""))

        switchSubtype("en_US:qwertz")
        assertTrue(modifierController().capsLockEnabled)
    }

    @Test
    fun switchingToUyghur_keepsCapsLockTheUserTurnedOn() {
        SettingsManager.setKeyboardLayoutAutoByLocale(service, false)
        SettingsManager.setKeyboardLayout(service, "qwerty")
        LayoutMappingRepository.loadLayout(service.assets, "qwerty", service)
        service.onStartInput(editorInfo, false)
        modifierController().capsLockEnabled = true

        switchSubtype("ug:uyghur")
        assertTrue(modifierController().capsLockEnabled)
    }

    @Test
    fun fieldRestartOnUyghur_keepsFieldCapsLockSuspendedForLatin() {
        startCapCharactersFieldOnQwerty()
        switchSubtype("ug:uyghur")
        service.onStartInput(editorInfo, true)
        service.onStartInputView(editorInfo, true)
        assertFalse(modifierController().capsLockEnabled)

        switchSubtype("en_US:qwertz")
        assertTrue(modifierController().capsLockAutomatic)
    }

    @Test
    fun manualCapsLock_staysUserOwnedAcrossFieldRestartAndUyghurSwitch() {
        SettingsManager.setStaticVariationBarLayerStickyEnabled(service, false)
        startCapCharactersFieldOnQwerty()
        assertTrue(modifierController().capsLockAutomatic)
        tapShift(10_000L)
        tapShift(10_050L)
        assertTrue(modifierController().capsLockEnabled)
        assertFalse(modifierController().capsLockAutomatic)

        service.onStartInput(editorInfo, true)
        service.onStartInputView(editorInfo, true)
        assertFalse(modifierController().capsLockAutomatic)

        switchSubtype("ug:uyghur")
        assertTrue(modifierController().capsLockEnabled)
        switchSubtype("en_US:qwertz")
        assertTrue(modifierController().capsLockEnabled)
        assertFalse(modifierController().capsLockAutomatic)
    }

    @Test
    fun shiftHeldAcrossSwitchToUyghur_doesNotRestoreFieldCapsLock() {
        SettingsManager.setAutoCorrectEnabled(service, false)
        startCapCharactersFieldOnQwerty()
        service.onKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 10_000L, 10_000L))
        switchSubtype("ug:uyghur")
        service.onKeyUp(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 10_000L, 10_400L))
        assertFalse(modifierController().capsLockEnabled)

        service.onKeyDown(KeyEvent.KEYCODE_D, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_D, 11_000L, 11_000L))
        service.onKeyUp(KeyEvent.KEYCODE_D, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_D, 11_000L, 11_030L))
        assertEquals("د", recorder.committedTexts.joinToString(""))

        switchSubtype("en_US:qwertz")
        assertTrue(modifierController().capsLockAutomatic)
    }

    @Test
    fun shiftHeldAcrossSwitchToLatin_restoresSuspendedFieldCapsLock() {
        startCapCharactersFieldOnQwerty()
        switchSubtype("ug:uyghur")
        assertFalse(modifierController().capsLockEnabled)

        service.onKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 10_000L, 10_000L))
        switchSubtype("en_US:qwertz")
        service.onKeyUp(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 10_000L, 10_400L))

        assertTrue(modifierController().capsLockAutomatic)
    }

    @Test
    fun fieldRestartDroppingCapsDuringShiftHoldOnUyghur_doesNotBringFieldCapsLockBackOnLatin() {
        startCapCharactersFieldOnQwerty()
        switchSubtype("ug:uyghur")
        service.onKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 10_000L, 10_000L))
        restartFieldWithoutCapCharacters()
        service.onKeyUp(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 10_000L, 10_400L))

        switchSubtype("en_US:qwertz")
        assertFalse(modifierController().capsLockAutomatic)
        assertFalse(modifierController().capsLockEnabled)
    }

    @Test
    fun fieldRestartDroppingCapsDuringShiftHoldOnLatin_doesNotRestoreFieldCapsLock() {
        startCapCharactersFieldOnQwerty()
        service.onKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 10_000L, 10_000L))
        restartFieldWithoutCapCharacters()
        service.onKeyUp(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 10_000L, 10_400L))
        assertFalse(modifierController().capsLockEnabled)

        switchSubtype("ug:uyghur")
        switchSubtype("en_US:qwertz")
        assertFalse(modifierController().capsLockEnabled)
    }

    @Test
    fun fieldRestartDroppingCapsDuringShiftHeldAcrossSwitchToLatin_doesNotRestoreFieldCapsLock() {
        startCapCharactersFieldOnQwerty()
        switchSubtype("ug:uyghur")
        service.onKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 10_000L, 10_000L))
        restartFieldWithoutCapCharacters()
        switchSubtype("en_US:qwertz")
        service.onKeyUp(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 10_000L, 10_400L))
        assertFalse(modifierController().capsLockEnabled)
    }

    @Test
    fun fieldRestartDroppingCapsDuringShiftHeldAcrossSwitchToUyghur_doesNotRestoreFieldCapsLockOnLatin() {
        startCapCharactersFieldOnQwerty()
        service.onKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 10_000L, 10_000L))
        restartFieldWithoutCapCharacters()
        switchSubtype("ug:uyghur")
        service.onKeyUp(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 10_000L, 10_400L))

        switchSubtype("en_US:qwertz")
        assertFalse(modifierController().capsLockEnabled)
    }

    @Test
    fun fieldRestartDroppingCapsOnUyghurWithoutHold_keepsRequestCleared() {
        startCapCharactersFieldOnQwerty()
        switchSubtype("ug:uyghur")
        restartFieldWithoutCapCharacters()
        switchSubtype("en_US:qwertz")
        assertFalse(modifierController().capsLockEnabled)
    }

    @Test
    fun fieldRestartDroppingCapsOnLatinWithoutHold_turnsFieldCapsLockOff() {
        startCapCharactersFieldOnQwerty()
        restartFieldWithoutCapCharacters()
        assertFalse(modifierController().capsLockEnabled)
    }

    private fun restartFieldWithoutCapCharacters() {
        editorInfo.inputType = InputType.TYPE_CLASS_TEXT
        service.onStartInput(editorInfo, true)
        service.onStartInputView(editorInfo, true)
    }

    private fun startCapCharactersFieldOnQwerty() {
        SettingsManager.setKeyboardLayoutAutoByLocale(service, false)
        SettingsManager.setKeyboardLayout(service, "qwerty")
        LayoutMappingRepository.loadLayout(service.assets, "qwerty", service)
        editorInfo.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
        service.onStartInput(editorInfo, false)
        assertTrue(modifierController().capsLockAutomatic)
    }

    @Test
    fun cyrillicLetter_acceptsPreviousAutoCorrectionThroughImePath() {
        SettingsManager.setAutoCorrectEnabled(service, true)
        LayoutMappingRepository.loadLayout(service.assets, "russian_standard", service)
        service.onStartInput(editorInfo, false)
        modifierController().consumeShiftOneShot()
        AutoCorrector.recordCorrection("превет", "привет")
        AutoCorrector.undoLastCorrection()
        AutoCorrector.recordCorrection("првиет", "привет")
        recorder.textBeforeCursor = "привет "

        pressKey(KeyEvent.KEYCODE_A, 20_000L)

        assertEquals(listOf("ф"), recorder.committedTexts)
        assertEquals(null, AutoCorrector.getLastCorrection())
        assertTrue(rejectedAutoCorrections().isEmpty())
        // The user deletes the letter; Backspace must not undo the accepted correction.
        recorder.textBeforeCursor = "привет "
        pressKey(KeyEvent.KEYCODE_DEL, 21_000L)
        assertFalse(recorder.committedTexts.contains("првиет"))
    }

    @Test
    fun capsLockQwertyLetter_acceptsPreviousAutoCorrectionThroughImePath() {
        SettingsManager.setAutoCorrectEnabled(service, true)
        LayoutMappingRepository.loadLayout(service.assets, "qwerty", service)
        service.onStartInput(editorInfo, false)
        modifierController().capsLockEnabled = true
        AutoCorrector.recordCorrection("teh", "the")
        recorder.textBeforeCursor = "the "

        pressKey(KeyEvent.KEYCODE_A, 20_000L)

        assertEquals(listOf("A"), recorder.committedTexts)
        assertEquals(null, AutoCorrector.getLastCorrection())
    }

    @Test
    fun uyghurRemappedSlash_commitsLetterAndPunctuationAndAcceptsAutoCorrection() {
        SettingsManager.setAutoCorrectEnabled(service, true)
        LayoutMappingRepository.loadLayout(service.assets, "uyghur", service)
        service.onStartInput(editorInfo, false)
        AutoCorrector.recordCorrection("teh", "the")
        AutoCorrector.undoLastCorrection()
        AutoCorrector.recordCorrection("teh", "the")
        recorder.textBeforeCursor = "the "
        assertEquals(setOf("teh"), rejectedAutoCorrections())

        // `/` is the letter ئ, not an ASCII boundary.
        pressKey(KeyEvent.KEYCODE_SLASH, 20_000L)
        assertEquals(null, AutoCorrector.getLastCorrection())
        assertTrue(rejectedAutoCorrections().isEmpty())

        // Shift+/ is ؟, although the device keymap reports the boundary `?`.
        AutoCorrector.recordCorrection("teh", "the")
        AutoCorrector.undoLastCorrection()
        AutoCorrector.recordCorrection("teh", "the")
        assertEquals(setOf("teh"), rejectedAutoCorrections())
        pressKey(KeyEvent.KEYCODE_SLASH, 21_000L, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON)
        assertEquals(null, AutoCorrector.getLastCorrection())
        assertEquals(setOf("teh"), rejectedAutoCorrections())
        AutoCorrector.clearRejectedWords()

        assertEquals(listOf("ئ", "؟"), recorder.committedTexts)
        assertEquals("the ئ؟", recorder.textBeforeCursor)
    }

    @Suppress("UNCHECKED_CAST")
    private fun rejectedAutoCorrections(): Set<String> =
        AutoCorrector::class.java.getDeclaredField("rejectedWords")
            .apply { isAccessible = true }
            .get(AutoCorrector) as Set<String>

    @Test
    fun spaceUsesTheWordContextForSentenceCapitalizationInLongFields() {
        useLayout("qwertz")
        editorInfo.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        setField(service, "inputContextState", InputContextState.fromEditorInfo(editorInfo))
        var fullReads = 0
        var wordReads = 0
        val editor = object : android.view.inputmethod.InputConnectionWrapper(inputConnection, false) {
            override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
                if (n == 128) wordReads++
                return recorder.textBeforeCursor.takeLast(n)
            }
            override fun getExtractedText(request: android.view.inputmethod.ExtractedTextRequest?, flags: Int): ExtractedText? {
                fullReads++
                return super.getExtractedText(request, flags)
            }
        }
        setField(service, "mInputConnection", editor)
        setField(service, "mStartedInputConnection", editor)
        val title = "x".repeat(14_000) + " End."
        recorder.textBeforeCursor = title
        service.onUpdateSelection(0, 0, title.length, title.length, -1, -1)
        fullReads = 0
        wordReads = 0
        pressKey(KeyEvent.KEYCODE_SPACE, 10_000L)
        assertEquals("$title ", recorder.textBeforeCursor)
        assertTrue(modifierController().shiftOneShot)
        assertEquals(1, wordReads)
        assertEquals(0, fullReads)
    }

    @Test
    fun mappedLetterChecksThePendingQuoteOncePerPress() {
        useLayout("qwertz")
        var quoteReads = 0
        val editor = object : android.view.inputmethod.InputConnectionWrapper(inputConnection, false) {
            override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence {
                if (n == 2) quoteReads++
                return recorder.textBeforeCursor.takeLast(n)
            }
        }
        setField(service, "mInputConnection", editor)
        setField(service, "mStartedInputConnection", editor)
        recorder.textBeforeCursor = "a"
        pressKey(KeyEvent.KEYCODE_Y, 10_000L)
        assertEquals("az", recorder.textBeforeCursor)
        assertEquals(1, quoteReads)
        recorder.textBeforeCursor += "\""
        pressKey(KeyEvent.KEYCODE_Y, 10_100L)
        assertEquals("az'z", recorder.textBeforeCursor)
        assertEquals(2, quoteReads)
    }

    @Test
    fun midWordQuoteToApostrophe_keepsTheLayoutOutputOfTheNextKey() {
        val shift = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        assertEquals("ب'د", typeAfterMidWordQuote("uyghur", "ب", KeyEvent.KEYCODE_D))
        assertEquals("ب'لا", typeAfterMidWordQuote("uyghur", "ب", KeyEvent.KEYCODE_L, shift))
        assertEquals("ب'ئ", typeAfterMidWordQuote("uyghur", "ب", KeyEvent.KEYCODE_SLASH))
        assertEquals("а'в", typeAfterMidWordQuote("russian_standard", "а", KeyEvent.KEYCODE_D))
        assertEquals("α'δ", typeAfterMidWordQuote("greek", "α", KeyEvent.KEYCODE_D))
        assertEquals("a'd", typeAfterMidWordQuote("qwerty", "a", KeyEvent.KEYCODE_D))
        assertEquals("a'D", typeAfterMidWordQuote("qwerty", "a", KeyEvent.KEYCODE_D, shift))
    }

    @Test
    fun greekPunctuationOnLetterKey_isCommittedOnceAsPunctuation() {
        useLayout("greek")
        recorder.textBeforeCursor = "αβ"
        val time = 10_000L
        service.onKeyDown(KeyEvent.KEYCODE_Q, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Q, time, time))
        service.onKeyUp(KeyEvent.KEYCODE_Q, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_Q, time, time + 30L))
        assertEquals("αβ;", recorder.textBeforeCursor)
    }

    @Test
    fun softShiftOnUyghur_isConsumedOnceByTheMultiCharacterTextOfTheNextSoftKey() {
        useLayout("uyghur")
        val keyboard = SoftwareKeyboardHarness()

        keyboard.tap("⇧")
        assertTrue(modifierController().shiftOneShot)
        keyboard.tap("l")
        assertFalse(modifierController().shiftOneShot)
        keyboard.tap("k")

        assertEquals(listOf("لا", "ك"), recorder.committedTexts)
    }

    @Test
    fun softShiftOnLatin_isConsumedOnceByTheNextSoftKey() {
        useLayout("qwerty")
        val keyboard = SoftwareKeyboardHarness()

        keyboard.tap("⇧")
        keyboard.tap("a")
        keyboard.tap("b")

        assertEquals(listOf("A", "b"), recorder.committedTexts)
    }

    /**
     * The software keyboard view wired to the service's own callbacks: taps go through
     * AospKeyboardView touch handling, and every tap re-renders it from the service's
     * modifier state, as the status bar does on device.
     */
    private inner class SoftwareKeyboardHarness {
        private val context = RuntimeEnvironment.getApplication()
        private val statusBar: StatusBarController =
            getField(getField<Any>(service, "candidatesBarController"), "inputStatusBar")
        private val view = rocks.pkb.plektra.inputmethod.aospkeyboard.AospKeyboardView(context)
        private val parent = android.widget.FrameLayout(context).apply {
            addView(view, android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        private var time = 0L

        init {
            render()
        }

        fun tap(label: String) {
            val key = getField<List<Any>>(view, "keys").first { key ->
                getField<String>(getField<Any>(key, "spec"), "label") == label
            }
            val rect = getField<android.graphics.RectF>(key, "hitRect")
            time += 100L
            view.dispatchTouchEvent(android.view.MotionEvent.obtain(0L, time, android.view.MotionEvent.ACTION_DOWN, rect.centerX(), rect.centerY(), 0))
            view.dispatchTouchEvent(android.view.MotionEvent.obtain(0L, time + 20L, android.view.MotionEvent.ACTION_UP, rect.centerX(), rect.centerY(), 0))
            render()
        }

        private fun render() {
            val modifiers = modifierController().snapshot()
            val snapshot = StatusBarController.StatusSnapshot(
                capsLockEnabled = modifiers.capsLockEnabled,
                shiftPhysicallyPressed = modifiers.shiftPhysicallyPressed,
                shiftOneShot = modifiers.shiftOneShot,
                ctrlLatchActive = modifiers.ctrlLatchActive,
                ctrlPhysicallyPressed = modifiers.ctrlPhysicallyPressed,
                ctrlOneShot = modifiers.ctrlOneShot,
                ctrlLatchFromNavMode = modifiers.ctrlLatchFromNavMode,
                altLatchActive = modifiers.altLatchActive,
                altPhysicallyPressed = modifiers.altPhysicallyPressed,
                altOneShot = modifiers.altOneShot,
                symPage = 0,
                activeKeyboardLayoutName = SettingsManager.getKeyboardLayout(context)
            )
            StatusBarController::class.java.getDeclaredMethod(
                "configureSoftwareKeyboard",
                view.javaClass,
                snapshot.javaClass,
                InputConnection::class.java,
                Map::class.java
            ).apply { isAccessible = true }.invoke(statusBar, view, snapshot, inputConnection, null)
            val width = android.view.View.MeasureSpec.makeMeasureSpec(1000, android.view.View.MeasureSpec.EXACTLY)
            val height = android.view.View.MeasureSpec.makeMeasureSpec(240, android.view.View.MeasureSpec.EXACTLY)
            parent.measure(width, height)
            parent.layout(0, 0, 1000, 240)
        }
    }

    private fun useLayout(layout: String) {
        SettingsManager.setKeyboardLayoutAutoByLocale(service, false)
        SettingsManager.setKeyboardLayout(service, layout)
        SettingsManager.setAutoCorrectEnabled(service, false)
        SettingsManager.setMidWordQuoteToApostrophe(service, true)
        LayoutMappingRepository.loadLayout(service.assets, layout, service)
        service.onStartInput(editorInfo, false)
        // The tests type mid-sentence; drop the auto-cap one-shot of the empty field.
        modifierController().consumeShiftOneShot()
        recorder.committedTexts.clear()
    }

    private fun typeAfterMidWordQuote(layout: String, letter: String, keyCode: Int, meta: Int = 0): String {
        useLayout(layout)
        recorder.textBeforeCursor = "$letter\""
        val time = 10_000L
        service.onKeyDown(keyCode, keyEvent(KeyEvent.ACTION_DOWN, keyCode, time, time, meta))
        service.onKeyUp(keyCode, keyEvent(KeyEvent.ACTION_UP, keyCode, time, time + 30L, meta))
        return recorder.textBeforeCursor
    }

    private fun switchSubtype(prefValue: String) {
        val subtype = rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils.createAdditionalSubtypesArray(
            prefValue, service.assets, service
        ).single()
        PhysicalKeyboardInputMethodService::class.java.getDeclaredMethod(
            "onCurrentInputMethodSubtypeChanged", android.view.inputmethod.InputMethodSubtype::class.java
        ).apply { isAccessible = true }.invoke(service, subtype)
    }

    @Test
    fun uyghurOnQ25_routesAllLettersAndPunctuationThroughRealImePath() {
        DeviceSpecific.setBuildFingerprintForTests("zinwa", "zinwa", "Q25", "Q25", "q25")
        SettingsManager.setPhysicalKeyboardProfileOverride(service, "Q25")
        setField(service, "physicalKeyboardProfileOverride", "Q25")
        SettingsManager.setKeyboardLayoutAutoByLocale(service, false)
        SettingsManager.setKeyboardLayout(service, "uyghur")
        SettingsManager.setAutoCorrectEnabled(service, false)
        SettingsManager.setLongPressModifier(service, "alt")
        LayoutMappingRepository.loadLayout(service.assets, "uyghur", service)
        service.onStartInput(editorInfo, false)

        val shift = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        val alt = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        var time = 10_000L
        fun press(key: Int, meta: Int = 0) {
            service.onKeyDown(key, keyEvent(KeyEvent.ACTION_DOWN, key, time, time, meta))
            service.onKeyUp(key, keyEvent(KeyEvent.ACTION_UP, key, time, time + 30L, meta))
            time += 1_000L
        }
        "QWERTYUIOPASDFGHJKLZXCVBNM".forEach { press(KeyEvent.KEYCODE_A + (it - 'A')) }
        "DFGHJKLMNVX".forEach { press(KeyEvent.KEYCODE_A + (it - 'A'), shift) }
        listOf(KeyEvent.KEYCODE_SLASH, KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_SEMICOLON).forEach { press(it) }
        "NVJRHBIM".forEach { press(KeyEvent.KEYCODE_A + (it - 'A'), alt) }

        assertEquals(
            "چۋېرتيۇڭوپھسداەىقكلزشغۈبنمژفگخجۆلائنۈشئ،؛،؟؛3:!-.",
            recorder.committedTexts.joinToString("")
        )
    }

    @Test
    fun autoCap_manualShiftOff_survivesRestartOfCurrentField() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, true)
        SettingsManager.setAutoCapitalizeAfterPeriod(context, true)

        service.onStartInput(editorInfo, false)
        assertTrue(modifierController().shiftOneShot)

        tapShift(3_000L)
        assertFalse(modifierController().shiftOneShot)

        service.onStartInput(editorInfo, true)

        assertFalse(modifierController().shiftOneShot)
    }

    @Test
    fun autoCap_manualShiftOff_doesNotSurviveRestart_whenRespectIsDisabled() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, true)
        SettingsManager.setAutoCapitalizeAfterPeriod(context, true)
        SettingsManager.setAutoCapitalizeRespectManualShiftOff(context, false)

        service.onStartInput(editorInfo, false)
        assertTrue(modifierController().shiftOneShot)

        tapShift(3_100L)
        assertFalse(modifierController().shiftOneShot)

        service.onStartInput(editorInfo, true)

        assertTrue(modifierController().shiftOneShot)
    }

    @Test
    fun literalEditorOptOutSurvivesRestrictedCapitalizationAndAllowsManualShift() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeRestrictedFields(context, true)
        editorInfo.privateImeOptions = InputContextState.LITERAL_ENTRY_IME_OPTION
        service.onStartInput(editorInfo, false)
        assertFalse("Literal spelling must not inherit automatic Shift", modifierController().shiftOneShot)

        tapShift(20_000L)
        assertTrue("Deliberate capitalization remains available", modifierController().shiftOneShot)
        tapShift(21_000L)
        assertFalse(modifierController().shiftOneShot)

        focusNewField(RecordingInputConnection(), inputType = InputType.TYPE_CLASS_TEXT)
        assertTrue("Ordinary editors retain the user's capitalization preference", modifierController().shiftOneShot)
    }

    @Test
    fun autoCap_restrictedFieldsSetting_startsUriFieldWithShift() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, true)
        SettingsManager.setAutoCapitalizeRestrictedFields(context, true)

        focusNewField(
            newRecorder = RecordingInputConnection(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        )

        assertTrue(modifierController().shiftOneShot)
    }

    @Test
    fun autoCap_restrictedFieldsSetting_neverStartsPasswordWithShift() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, true)
        SettingsManager.setAutoCapitalizeRestrictedFields(context, true)

        focusNewField(
            newRecorder = RecordingInputConnection(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        )

        assertFalse(modifierController().shiftOneShot)
    }

    @Test
    fun autoCap_newFieldAfterNewline_startsWithShift() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, true)
        SettingsManager.setAutoCapitalizeAfterPeriod(context, true)
        val nextField = RecordingInputConnection().apply {
            textBeforeCursor = "Previous line\n"
        }

        focusNewField(nextField)

        assertTrue(modifierController().shiftOneShot)
    }

    @Test
    fun deviceSanity_ctrlLatch_canBeDisabledByAnotherCtrlTap() {
        // Latch timing uses KeyEvent.eventTime (not wall-clock), so these gaps stay inside the
        // 500ms double-tap window regardless of how slowly the test runner schedules the calls.
        val t0 = 3_000L
        tapCtrl(t0)
        tapCtrl(t0 + 120L) // latch
        assertTrue(modifierController().ctrlLatchActive)
        tapCtrl(t0 + 260L) // toggle off

        val modifier = modifierController()
        assertFalse(modifier.ctrlOneShot)
        assertFalse(modifier.ctrlLatchActive)
    }

    @Test
    fun deviceSanity_ctrlStickyThenA_triggersShortcutPath() {
        val t0 = 3_600L
        tapCtrl(t0) // one-shot

        service.onKeyDown(
            KeyEvent.KEYCODE_A,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, t0 + 60L, t0 + 60L)
        )

        assertTrue(
            recorder.contextMenuActions.contains(android.R.id.selectAll) ||
                recorder.sentKeyEvents.isNotEmpty()
        )
    }

    @Test
    fun deviceSanity_altHoldThenA_doesNotStickAlt() {
        val t0 = 3_800L
        service.onKeyDown(
            KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, t0, t0)
        )
        service.onKeyDown(
            KeyEvent.KEYCODE_A,
            keyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_A,
                downTime = t0,
                eventTime = t0 + 80L,
                metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            )
        )
        service.onKeyUp(
            KeyEvent.KEYCODE_A,
            keyEvent(
                action = KeyEvent.ACTION_UP,
                keyCode = KeyEvent.KEYCODE_A,
                downTime = t0,
                eventTime = t0 + 110L,
                metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            )
        )
        service.onKeyUp(
            KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT, t0, t0 + 300L)
        )

        val modifier = modifierController()
        assertFalse(modifier.altPressed)
        assertFalse(modifier.altPhysicallyPressed)
        assertFalse(modifier.altLatchActive)
    }

    @Test
    fun altShiftLayoutSwitch_consumesShortcutAndClearsModifiers_whenEnabled() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAltShiftLayoutSwitchEnabled(context, true)
        val t0 = 3_900L

        service.onKeyDown(
            KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, t0, t0)
        )
        assertTrue(modifierController().altPressed)

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_SHIFT_LEFT,
            keyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_SHIFT_LEFT,
                downTime = t0,
                eventTime = t0 + 80L,
                metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            )
        )

        val modifier = modifierController()
        assertTrue(handled)
        assertFalse(modifier.altPressed)
        assertFalse(modifier.altPhysicallyPressed)
        assertFalse(modifier.altOneShot)
        assertFalse(modifier.altLatchActive)
        assertFalse(modifier.shiftPressed)
        assertFalse(modifier.shiftOneShot)
        assertFalse(modifier.capsLockEnabled)
    }

    @Test
    fun altShiftLayoutSwitch_ignoresAltOneShot_whenShiftPressedLater() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAltShiftLayoutSwitchEnabled(context, true)
        val t0 = 3_950L

        service.onKeyDown(
            KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, t0, t0)
        )
        service.onKeyUp(
            KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT, t0, t0 + 40L)
        )
        assertTrue(modifierController().altOneShot)

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_SHIFT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, t0 + 120L, t0 + 120L)
        )

        val modifier = modifierController()
        assertFalse(handled)
        assertTrue(modifier.altOneShot)
        assertTrue(modifier.shiftOneShot)
        assertFalse(modifier.altPhysicallyPressed)
    }

    @Test
    fun altEnterLayoutSwitch_consumesShortcutAndClearsModifiers_whenEnabled() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAltEnterLayoutSwitchEnabled(context, true)
        val t0 = 3_900L

        service.onKeyDown(
            KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, t0, t0)
        )
        assertTrue(modifierController().altPressed)

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_ENTER,
                downTime = t0,
                eventTime = t0 + 80L,
                metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            )
        )

        val modifier = modifierController()
        assertTrue(handled)
        assertFalse(modifier.altPressed)
        assertFalse(modifier.altPhysicallyPressed)
        assertFalse(modifier.altOneShot)
        assertFalse(modifier.altLatchActive)

        val keyUpHandled = service.onKeyUp(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(
                action = KeyEvent.ACTION_UP,
                keyCode = KeyEvent.KEYCODE_ENTER,
                downTime = t0,
                eventTime = t0 + 100L,
                metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            )
        )
        assertTrue(keyUpHandled)
    }

    @Test
    fun altEnterLayoutSwitch_doesNotConsumeWhenDisabled() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAltEnterLayoutSwitchEnabled(context, false)
        setField(service, "clearAltOnSpaceEnabled", false)
        val t0 = 3_920L

        service.onKeyDown(
            KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, t0, t0)
        )
        service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_ENTER,
                downTime = t0,
                eventTime = t0 + 80L,
                metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            )
        )

        assertTrue(modifierController().altPhysicallyPressed)
    }

    @Test
    fun altEnterLayoutSwitch_consumesKeyRepeatsUntilKeyUp() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAltEnterLayoutSwitchEnabled(context, true)
        val t0 = 3_940L

        service.onKeyDown(
            KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, t0, t0)
        )
        service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_ENTER,
                downTime = t0,
                eventTime = t0 + 80L,
                metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            )
        )

        val repeatedHandled = service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_ENTER,
                downTime = t0,
                eventTime = t0 + 160L,
                metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON,
                repeatCount = 1
            )
        )

        assertTrue(repeatedHandled)
        assertFalse(recorder.committedTexts.contains("\n"))
        assertTrue(recorder.sentKeyEvents.isEmpty())
    }

    @Test
    fun altEnterLayoutSwitch_doesNotTriggerWhenEnterIsPressedFirst() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAltEnterLayoutSwitchEnabled(context, true)
        val t0 = 3_960L

        service.onKeyDown(
            KeyEvent.KEYCODE_ENTER,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ENTER, t0, t0)
        )
        service.onKeyDown(
            KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_ALT_LEFT,
                downTime = t0 + 80L,
                eventTime = t0 + 80L
            )
        )

        assertTrue(modifierController().altPressed)
        assertTrue(modifierController().altPhysicallyPressed)
    }

    @Test
    fun deviceSanity_symACyclesDeviceThenEmojiThenSymbols_exactMappings() {
        val t0 = 4_000L

        tapSym(t0)
        service.onKeyDown(
            KeyEvent.KEYCODE_A,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, t0 + 20L, t0 + 20L)
        )
        assertTrue("commits=${recorder.committedTexts}", recorder.committedTexts.contains("@"))

        tapSym(t0 + 200L) // re-open SYM (Device SYM)
        tapSym(t0 + 260L) // next page -> emoji
        service.onKeyDown(
            KeyEvent.KEYCODE_A,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, t0 + 300L, t0 + 300L)
        )
        assertTrue("commits=${recorder.committedTexts}", recorder.committedTexts.contains("😢"))

        tapSym(t0 + 400L) // re-open SYM (Device SYM)
        tapSym(t0 + 460L) // next page -> emoji
        tapSym(t0 + 520L) // next page -> symbols
        service.onKeyDown(
            KeyEvent.KEYCODE_A,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, t0 + 560L, t0 + 560L)
        )
        assertTrue("commits=${recorder.committedTexts}", recorder.committedTexts.contains("="))
    }

    /** The emoji page's first People & Body page, opened as the service has it (no recents). */
    private fun openPeopleEmojiPage(): rocks.pkb.plektra.core.SymLayoutController {
        val context = RuntimeEnvironment.getApplication()
        context.getSharedPreferences("recent_emojis_prefs", 0).edit().clear().commit()
        rocks.pkb.plektra.data.emoji.TestEmojiFont.install(context)
        val sym: rocks.pkb.plektra.core.SymLayoutController = getField(service, "symLayoutController")
        sym.openEmojiPage()
        sym.turnPage(1, section = true)
        sym.turnPage(1, section = true)
        assertEquals("👋", sym.currentSymMappings()!![KeyEvent.KEYCODE_W])
        return sym
    }

    private fun rollOverWAndE(t0: Long) {
        service.onKeyDown(KeyEvent.KEYCODE_W, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W, t0, t0))
        service.onKeyDown(KeyEvent.KEYCODE_E, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_E, t0 + 30L, t0 + 30L))
        service.onKeyUp(KeyEvent.KEYCODE_W, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_W, t0, t0 + 60L))
        service.onKeyUp(KeyEvent.KEYCODE_E, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_E, t0 + 30L, t0 + 90L))
    }

    @Test
    fun emojiPageRolloverWithAutoCloseTypesTheSecondKeyAsALetterOnce() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, false)
        SettingsManager.setAutoCapitalizeAfterPeriod(context, false)
        SettingsManager.setSymAutoClose(context, true)
        val sym = openPeopleEmojiPage()

        rollOverWAndE(5_000L)

        assertEquals(listOf("👋", "e"), recorder.committedTexts)
        assertFalse(sym.isSymActive())
    }

    @Test
    fun emojiPageRolloverWithoutAutoCloseTypesBothEmojiOnce() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setSymAutoClose(context, false)
        val sym = openPeopleEmojiPage()
        val keys = sym.currentSymMappings()!!

        rollOverWAndE(5_200L)

        assertEquals(listOf(keys[KeyEvent.KEYCODE_W], keys[KeyEvent.KEYCODE_E]), recorder.committedTexts)
        assertTrue(sym.isSymActive())
    }

    @Test
    fun heldSymTypesTheOwnMappingOfQAndPThatThePagesTurnWith() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setSymAutoClose(context, false)
        rocks.pkb.plektra.data.emoji.TestEmojiFont.install(context)
        val sym: rocks.pkb.plektra.core.SymLayoutController = getField(service, "symLayoutController")
        val own: AlternateCharacterManager = getField(service, "alternateCharacterManager")
        val ownQ = own.getSymMappings()[KeyEvent.KEYCODE_Q]
        sym.openEmojiPage()
        assertEquals(rocks.pkb.plektra.core.SymPagedLayer.PREVIOUS_LABEL, sym.currentSymMappings()!![KeyEvent.KEYCODE_Q])
        assertTrue(!ownQ.isNullOrEmpty())

        val t0 = 5_400L
        service.onKeyDown(KeyEvent.KEYCODE_SYM, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SYM, t0, t0))
        service.onKeyDown(KeyEvent.KEYCODE_Q, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Q, t0 + 30L, t0 + 30L))
        service.onKeyUp(KeyEvent.KEYCODE_Q, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_Q, t0 + 30L, t0 + 60L))
        service.onKeyUp(KeyEvent.KEYCODE_SYM, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SYM, t0, t0 + 90L))

        assertEquals(listOf(ownQ), recorder.committedTexts)
        assertTrue("the chord leaves the page open", sym.isSymActive())
    }

    @Test
    fun heldSymBoundaryConsumesTappedShiftBeforeNextLetter() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, false)
        SettingsManager.setAutoCapitalizeAfterPeriod(context, false)
        SettingsManager.setExperimentalSuggestionsEnabled(context, true)
        SettingsManager.setShiftTapLatches(context, false)
        SettingsManager.setSymPagesConfig(context, SymPagesConfig(deviceEnabled = false, emojiEnabled = false))
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT)

        val t0 = 4_800L
        tapShift(t0)
        assertTrue(modifierController().shiftOneShot)
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SYM,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SYM, t0 + 40L, t0 + 40L)))
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_S,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_S, t0 + 60L, t0 + 60L)))
        assertEquals(listOf(";"), recorder.committedTexts)
        assertFalse("Boundary handling must consume the same one-shot as a direct SYM commit",
            modifierController().shiftOneShot)
        service.onKeyUp(KeyEvent.KEYCODE_S,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_S, t0 + 60L, t0 + 70L))
        service.onKeyUp(KeyEvent.KEYCODE_SYM,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SYM, t0 + 40L, t0 + 80L))
        service.onKeyDown(KeyEvent.KEYCODE_A,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, t0 + 100L, t0 + 100L))
        assertEquals(listOf(";", "a"), recorder.committedTexts)
    }

    @Test
    fun symPlusQuickLauncherShortcut_opensQuickLauncherFromEditableField() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setQuickLauncherTextFieldShortcuts(context, true)
        SettingsManager.setQuickLauncherShortcut(context, KeyEvent.KEYCODE_SPACE)
        val t0 = 4_200L

        val symHandled = service.onKeyDown(
            KeyEvent.KEYCODE_SYM,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SYM, t0, t0)
        )
        val spaceHandled = service.onKeyDown(
            KeyEvent.KEYCODE_SPACE,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, t0, t0 + 40L)
        )

        val startedIntent = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertTrue(symHandled)
        assertTrue(spaceHandled)
        assertEquals(QuickLauncherActivity::class.java.name, startedIntent.component?.className)
        assertTrue(startedIntent.getBooleanExtra(QuickLauncherActivity.EXTRA_TOGGLE_REQUEST, false))
        assertFalse("Space should not be committed when opening QuickLauncher", recorder.committedTexts.contains(" "))
    }

    @Test
    fun heldSymPlusQuickLauncherShortcut_reopensFromEditableFieldAfterLauncherCloses() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setQuickLauncherTextFieldShortcuts(context, true)
        SettingsManager.setQuickLauncherShortcut(context, KeyEvent.KEYCODE_SPACE)
        val t0 = 4_600L

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_SPACE,
            keyEvent(
                KeyEvent.ACTION_DOWN,
                KeyEvent.KEYCODE_SPACE,
                t0,
                t0 + 40L,
                KeyEvent.META_SYM_ON
            )
        )

        val startedIntent = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertTrue(handled)
        assertEquals(QuickLauncherActivity::class.java.name, startedIntent.component?.className)
        assertTrue(startedIntent.getBooleanExtra(QuickLauncherActivity.EXTRA_TOGGLE_REQUEST, false))
        assertFalse("Space should not be committed when reopening QuickLauncher", recorder.committedTexts.contains(" "))
    }

    @Test
    fun vietnameseTelexLayout_rewritesThroughImePath() {
        LayoutMappingRepository.loadLayout(service.assets, "vietnamese_telex_qwerty", service)
        setField(service, "activeKeyboardLayoutName", "vietnamese_telex_qwerty")
        recorder.textBeforeCursor = "ca"

        val handled = service.onKeyDown(
            KeyEvent.KEYCODE_A,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 5_000L, 5_000L)
        )

        assertTrue(handled)
        assertTrue(recorder.deleteSurroundingTextCalls.contains(2 to 0))
        assertTrue("commits=${recorder.committedTexts}", recorder.committedTexts.contains("câ"))
    }

    @Test
    fun vietnameseTelexLayout_ctrlA_shortcutWinsOverTelexRewrite_midWord() {
        LayoutMappingRepository.loadLayout(service.assets, "vietnamese_telex_qwerty", service)
        setField(service, "activeKeyboardLayoutName", "vietnamese_telex_qwerty")
        recorder.textBeforeCursor = "ca"

        tapCtrl(5_200L) // ctrl one-shot
        service.onKeyDown(
            KeyEvent.KEYCODE_A,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 5_260L, 5_260L)
        )

        assertTrue(
            "Expected shortcut path, commits=${recorder.committedTexts}, deleteCalls=${recorder.deleteSurroundingTextCalls}",
            recorder.contextMenuActions.contains(android.R.id.selectAll) || recorder.sentKeyEvents.isNotEmpty()
        )
        assertTrue("Telex rewrite should not delete text", recorder.deleteSurroundingTextCalls.isEmpty())
        assertFalse("Telex rewrite should not commit transformed text", recorder.committedTexts.contains("câ"))
    }

    @Test
    fun vietnameseTelexLayout_physicalCtrlHold_shortcutWinsWhenEventCtrlMetaMissing() {
        LayoutMappingRepository.loadLayout(service.assets, "vietnamese_telex_qwerty", service)
        setField(service, "activeKeyboardLayoutName", "vietnamese_telex_qwerty")
        recorder.textBeforeCursor = "ca"

        val t0 = 5_400L
        service.onKeyDown(
            KeyEvent.KEYCODE_CTRL_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT, t0, t0)
        )
        service.onKeyDown(
            KeyEvent.KEYCODE_A,
            keyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_A,
                downTime = t0,
                eventTime = t0 + 80L,
                metaState = 0
            )
        )

        assertTrue(
            "Expected shortcut path with physical Ctrl fallback, commits=${recorder.committedTexts}, deleteCalls=${recorder.deleteSurroundingTextCalls}",
            recorder.contextMenuActions.contains(android.R.id.selectAll) || recorder.sentKeyEvents.isNotEmpty()
        )
        assertTrue("Telex rewrite should not delete text", recorder.deleteSurroundingTextCalls.isEmpty())
        assertFalse("Telex rewrite should not commit transformed text", recorder.committedTexts.contains("câ"))
    }

    private fun tapAlt(start: Long) {
        service.onKeyDown(
            KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, start, start)
        )
        service.onKeyUp(
            KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT, start, start + 30L)
        )
    }

    private fun tapShift(start: Long) {
        service.onKeyDown(
            KeyEvent.KEYCODE_SHIFT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, start, start)
        )
        service.onKeyUp(
            KeyEvent.KEYCODE_SHIFT_LEFT,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, start, start + 30L)
        )
    }

    private fun tapCtrl(start: Long) {
        service.onKeyDown(
            KeyEvent.KEYCODE_CTRL_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_CTRL_LEFT, start, start)
        )
        service.onKeyUp(
            KeyEvent.KEYCODE_CTRL_LEFT,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_CTRL_LEFT, start, start + 30L)
        )
    }

    private fun typeClicksSyntheticAtMacro(start: Long) {
        val shiftMeta = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        service.onKeyDown(
            KeyEvent.KEYCODE_SHIFT_LEFT,
            keyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_SHIFT_LEFT,
                downTime = start,
                eventTime = start,
                metaState = shiftMeta
            )
        )
        service.onKeyDown(
            KeyEvent.KEYCODE_2,
            keyEvent(
                action = KeyEvent.ACTION_DOWN,
                keyCode = KeyEvent.KEYCODE_2,
                downTime = start,
                eventTime = start,
                metaState = shiftMeta
            )
        )
        service.onKeyUp(
            KeyEvent.KEYCODE_2,
            keyEvent(
                action = KeyEvent.ACTION_UP,
                keyCode = KeyEvent.KEYCODE_2,
                downTime = start,
                eventTime = start + 90L,
                metaState = shiftMeta
            )
        )
        service.onKeyUp(
            KeyEvent.KEYCODE_SHIFT_LEFT,
            keyEvent(
                action = KeyEvent.ACTION_UP,
                keyCode = KeyEvent.KEYCODE_SHIFT_LEFT,
                downTime = start,
                eventTime = start + 120L
            )
        )
    }

    private fun tapSym(start: Long) {
        service.onKeyDown(
            63,
            keyEvent(KeyEvent.ACTION_DOWN, 63, start, start)
        )
        service.onKeyUp(
            63,
            keyEvent(KeyEvent.ACTION_UP, 63, start, start + 20L)
        )
    }

    @Test
    fun rawMode_plainFieldDoesNotCapitalize() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setRawModeApp(context, "rocks.pkb.plektra.test", true)
        focusNewField(RecordingInputConnection(), inputType = InputType.TYPE_CLASS_TEXT)
        assertFalse(modifierController().shiftOneShot)
    }

    @Test
    fun rawMode_fieldCapitalizationFlagsDoNotArmShiftOrCapsLock() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setRawModeApp(context, "rocks.pkb.plektra.test", true)
        for (flag in listOf(InputType.TYPE_TEXT_FLAG_CAP_SENTENCES, InputType.TYPE_TEXT_FLAG_CAP_WORDS, InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS)) {
            focusNewField(RecordingInputConnection(), inputType = InputType.TYPE_CLASS_TEXT or flag)
            assertFalse("Shift for flag $flag", modifierController().shiftOneShot)
            assertFalse("Caps Lock for flag $flag", modifierController().capsLockEnabled)
            val state = InputContextState.fromEditorInfo(editorInfo, isRawModeApp = true)
            assertFalse(AutoCapitalizeHelper.shouldCapitalizeAfterBoundary(context, state, inputConnection, KeyEvent.KEYCODE_SPACE))
        }
    }

    @Test
    fun rawMode_fieldRestrictionsDoNotAllowAutoCapitalizeOptIn() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setRawModeApp(context, "rocks.pkb.plektra.test", true)
        SettingsManager.setAutoCapitalizeRestrictedFields(context, true)
        for (variation in listOf(InputType.TYPE_TEXT_VARIATION_URI, InputType.TYPE_TEXT_VARIATION_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_FILTER, InputType.TYPE_TEXT_VARIATION_PASSWORD)) {
            focusNewField(RecordingInputConnection(), inputType = InputType.TYPE_CLASS_TEXT or variation)
            assertFalse("Shift for variation $variation", modifierController().shiftOneShot)
        }
    }

    @Test
    fun hiddenBarApp_refusesShowRequestsButHardwareTypingAndSymLayerStillWork() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, false)
        SettingsManager.setKeyboardBarHiddenInApp(context, "rocks.pkb.plektra.test", true)
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT)

        assertFalse(visibilityController().allowsSurface())
        assertFalse(service.onEvaluateInputViewShown())
        assertFalse(service.onShowInputRequested(0, false))
        assertTrue(visibilityController().shouldRecoverSurfaceOnHardwareKey())

        val t0 = 9_000L
        service.onKeyDown(KeyEvent.KEYCODE_B, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B, t0, t0))
        service.onKeyUp(KeyEvent.KEYCODE_B, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_B, t0, t0 + 20L))
        tapSym(t0 + 100L)
        service.onKeyDown(KeyEvent.KEYCODE_A, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, t0 + 140L, t0 + 140L))
        assertEquals("commits=${recorder.committedTexts}", listOf("b", "@"), recorder.committedTexts)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(visibilityController().allowsSurface())
    }

    @Test
    fun hiddenBarApp_dedicatedEmojiKeyAndPickerRequestsDoNotOpenInvisiblePickers() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, false)
        SettingsManager.setKeyboardBarHiddenInApp(context, "rocks.pkb.plektra.test", true)
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT)
        setField(service, "physicalKeyboardProfileOverride", "mp01")

        assertTrue(service.onKeyDown(666, keyEvent(KeyEvent.ACTION_DOWN, 666, 9_500L, 9_500L)))
        assertEquals(0, symLayout().currentSymPage())
        assertFalse(symLayout().openClipboardPage())
        assertEquals(0, symLayout().currentSymPage())
        recorder.committedTexts.clear()
        service.onKeyDown(KeyEvent.KEYCODE_C, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, 9_600L, 9_600L))
        assertEquals(listOf("c"), recorder.committedTexts)
    }

    @Test
    fun hiddenBarApp_appSwitchAndSettingsChangeReevaluateTheBlock() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setKeyboardBarHiddenInApp(context, "com.example.blocked", true)

        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT, packageName = "com.example.blocked")
        assertFalse(visibilityController().allowsSurface())
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT, packageName = "com.example.allowed")
        assertTrue(visibilityController().allowsSurface())
        assertTrue(symLayout().openEmojiPickerPage())

        // Adding the current app while a picker is open closes the picker and blocks the bar.
        SettingsManager.setKeyboardBarHiddenInApp(context, "com.example.allowed", true)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertFalse(visibilityController().allowsSurface())
        assertEquals(0, symLayout().currentSymPage())
        assertFalse(service.onShowInputRequested(0, false))

        SettingsManager.setKeyboardBarHiddenInApp(context, "com.example.allowed", false)
        shadowOf(android.os.Looper.getMainLooper()).idle()
        assertTrue(visibilityController().allowsSurface())
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT, packageName = "com.example.blocked")
        assertFalse(visibilityController().allowsSurface())
    }

    // --- Global hardware-only mode (#228) ---

    @Test
    fun hardwareOnly_vetoesEverySurfaceInEveryAppAndVirtualModeWhileHardwareInputWorks() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAutoCapitalizeFirstLetter(context, false)
        assertFalse("off by default", SettingsManager.getHardwareOnlyMode(context))
        SettingsManager.setHardwareOnlyMode(context, true)
        try {
            for (pkg in listOf("com.example.one", "rocks.pkb.plektra.test")) {
                for (mode in listOf(SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE,
                        SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL)) {
                    // A software-mode override must not get past the veto.
                    SettingsManager.setSoftwareKeyboardModeRuntimeOverride(context, mode)
                    focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT, packageName = pkg)
                    assertFalse("$pkg $mode", visibilityController().allowsSurface())
                    assertFalse("$pkg $mode", service.onEvaluateInputViewShown())
                    assertFalse("$pkg $mode", service.onShowInputRequested(0, false))
                }
            }
            SettingsManager.setSoftwareKeyboardModeRuntimeOverride(context, SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE)
            focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT)

            // Explicit SYM-page, emoji and clipboard opens leave every picker closed.
            assertFalse(symLayout().openEmojiPickerPage())
            assertFalse(symLayout().openClipboardPage())
            setField(service, "physicalKeyboardProfileOverride", "mp01")
            assertTrue("the dedicated emoji key is consumed",
                service.onKeyDown(666, keyEvent(KeyEvent.ACTION_DOWN, 666, 9_500L, 9_500L)))
            assertEquals(0, symLayout().currentSymPage())
            setField(service, "physicalKeyboardProfileOverride", "auto")

            // Letters, a held Shift, the hardware SYM layer and a Ctrl shortcut keep working.
            val t0 = 10_000L
            service.onKeyDown(KeyEvent.KEYCODE_B, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_B, t0, t0))
            service.onKeyUp(KeyEvent.KEYCODE_B, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_B, t0, t0 + 20L))
            val shiftMeta = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
            service.onKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT,
                keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, t0 + 100L, t0 + 100L, shiftMeta))
            service.onKeyDown(KeyEvent.KEYCODE_C,
                keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_C, t0 + 150L, t0 + 150L, shiftMeta))
            service.onKeyUp(KeyEvent.KEYCODE_C,
                keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_C, t0 + 150L, t0 + 170L, shiftMeta))
            service.onKeyUp(KeyEvent.KEYCODE_SHIFT_LEFT,
                keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, t0 + 100L, t0 + 200L))
            tapSym(t0 + 300L)
            service.onKeyDown(KeyEvent.KEYCODE_A, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, t0 + 340L, t0 + 340L))
            service.onKeyUp(KeyEvent.KEYCODE_A, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_A, t0 + 340L, t0 + 360L))
            assertEquals("commits=${recorder.committedTexts}", listOf("b", "C", "@"), recorder.committedTexts)
            shadowOf(android.os.Looper.getMainLooper()).idle()
            tapCtrl(t0 + 1_000L)
            service.onKeyDown(KeyEvent.KEYCODE_A, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, t0 + 1_060L, t0 + 1_060L))
            assertTrue("Ctrl+A stays a shortcut, commits=${recorder.committedTexts}",
                recorder.contextMenuActions.contains(android.R.id.selectAll) || recorder.sentKeyEvents.isNotEmpty())
            assertFalse(visibilityController().allowsSurface())
        } finally {
            SettingsManager.setHardwareOnlyMode(context, false)
            SettingsManager.setSoftwareKeyboardModeRuntimeOverride(context, null)
        }
    }

    @Test
    fun hardwareOnly_liveToggleClosesOpenPickersAndLeavesThePerAppListInEffect() {
        val context = RuntimeEnvironment.getApplication()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        SettingsManager.setKeyboardBarHiddenInApp(context, "com.example.blocked", true)
        try {
            focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT, packageName = "com.example.allowed")
            assertTrue(symLayout().openEmojiPickerPage())

            // Switched on in the open editor: the picker closes and no show path opens anything.
            SettingsManager.setHardwareOnlyMode(context, true)
            looper.idle()
            assertEquals(0, symLayout().currentSymPage())
            assertFalse(visibilityController().allowsSurface())
            assertFalse(service.onShowInputRequested(0, false))
            assertFalse(symLayout().openClipboardPage())

            // Switched off again: the same editor gets its surface back without a refocus.
            SettingsManager.setHardwareOnlyMode(context, false)
            looper.idle()
            assertTrue(visibilityController().allowsSurface())
            assertTrue(symLayout().openEmojiPickerPage())
            symLayout().closeSymPage()

            // The per-app choice was never touched and still applies with the global mode off.
            assertEquals(setOf("com.example.blocked"), SettingsManager.getKeyboardBarHiddenPackages(context))
            focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT, packageName = "com.example.blocked")
            assertFalse(visibilityController().allowsSurface())
        } finally {
            SettingsManager.setHardwareOnlyMode(context, false)
            SettingsManager.setKeyboardBarHiddenInApp(context, "com.example.blocked", false)
        }
    }

    @Test
    fun surfaceVeto_hidesAVisibleCaretBadgeAndRestoresItWhenLifted() {
        val context = RuntimeEnvironment.getApplication()
        val looper = shadowOf(android.os.Looper.getMainLooper())
        org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(true)
        SettingsManager.setCaretModifierBadgeEnabled(context, true)
        SettingsManager.setAutoCapitalizeFirstLetter(context, false)
        try {
            focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT)
            val badge = getField<Lazy<CaretBadgeController>>(service, "caretBadgeController\$delegate").value
            fun attached() = getField<Boolean>(badge, "attached")
            val caret = android.view.inputmethod.CursorAnchorInfo.Builder().setMatrix(android.graphics.Matrix())
                .setInsertionMarkerLocation(100f, 100f, 115f, 120f,
                    android.view.inputmethod.CursorAnchorInfo.FLAG_HAS_VISIBLE_REGION)
                .build()
            tapShift(11_000L)
            looper.idle()
            service.onUpdateCursorAnchorInfo(caret)
            assertTrue("precondition: the armed Shift shows the badge", attached())

            SettingsManager.setHardwareOnlyMode(context, true)
            looper.idle()
            assertFalse("the overlay window is removed, so it exposes no node", attached())
            if (!modifierController().shiftOneShot) tapShift(12_000L)
            looper.idle()
            assertTrue("hardware Shift still arms", modifierController().shiftOneShot)
            service.onUpdateCursorAnchorInfo(caret)
            assertFalse("an armed modifier shows no badge under the veto", attached())

            SettingsManager.setHardwareOnlyMode(context, false)
            looper.idle()
            service.onUpdateCursorAnchorInfo(caret)
            assertTrue(attached())

            // The per-app veto covers the badge the same way.
            SettingsManager.setKeyboardBarHiddenInApp(context, "rocks.pkb.plektra.test", true)
            looper.idle()
            assertFalse(attached())
        } finally {
            SettingsManager.setHardwareOnlyMode(context, false)
            SettingsManager.setKeyboardBarHiddenInApp(context, "rocks.pkb.plektra.test", false)
            SettingsManager.setCaretModifierBadgeEnabled(context, false)
            org.robolectric.shadows.ShadowSettings.setCanDrawOverlays(false)
        }
    }

    private fun clicksKey(code: Int, action: Int, deviceId: Int = 42): KeyEvent =
        KeyEvent(3000L, if (action == KeyEvent.ACTION_DOWN) 3000L else 3100L,
            action, code, 0, 0, deviceId, 0, 0, android.view.InputDevice.SOURCE_KEYBOARD)

    private fun connectClicks(): android.hardware.input.InputManager.InputDeviceListener {
        val keyboard = ShadowConnectedInputDevices.externalKeyboard(42, "Power Keyboard-TEST")
        shadowOf(keyboard).setVendorId(2007)
        ShadowConnectedInputDevices.devices = mapOf(42 to keyboard)
        assertTrue(DeviceSpecific.isClicksPowerKeyboard(keyboard))
        SettingsManager.setClicksButtonMode(service, SettingsManager.ClicksPowerButtonMode.SYM)
        SettingsManager.setSymEditShortcutsEnabled(service, true)
        SettingsManager.setClicksCloseInputOnDisconnect(service, false)
        val listener = getField<android.hardware.input.InputManager.InputDeviceListener>(service, "inputDeviceListener")
        listener.onInputDeviceAdded(42)
        return listener
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun clicksMetadataRefreshPreservesRedButtonRelease() {
        try {
            val listener = connectClicks()
            val tab = KeyEvent.KEYCODE_TAB
            service.onKeyDown(tab, clicksKey(tab, KeyEvent.ACTION_DOWN))
            assertTrue(getField<Boolean>(service, "symTogglePendingOnKeyUp"))
            listener.onInputDeviceChanged(42)
            assertTrue(getField<Boolean>(service, "symPhysicallyPressed"))
            service.onKeyUp(tab, clicksKey(tab, KeyEvent.ACTION_UP))
            assertFalse(getField<Boolean>(service, "symTogglePendingOnKeyUp"))
            pressKey(KeyEvent.KEYCODE_A, 3500L)
            assertFalse(android.R.id.selectAll in recorder.contextMenuActions)
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun clicksProfileLossAndRemovalCancelNativeSymWithoutPicker() {
        try {
            for (removed in listOf(false, true)) {
                val listener = connectClicks()
                val tab = KeyEvent.KEYCODE_TAB
                service.onKeyDown(tab, clicksKey(tab, KeyEvent.ACTION_DOWN))
                assertTrue(getField<Boolean>(service, "symPhysicallyPressed"))
                listener.onInputDeviceRemoved(43)
                assertTrue(getField<Boolean>(service, "symPhysicallyPressed"))
                ShadowConnectedInputDevices.reset()
                if (removed) listener.onInputDeviceRemoved(42) else listener.onInputDeviceChanged(42)
                assertFalse(getField<Boolean>(service, "symTogglePendingOnKeyUp"))
                assertFalse(getField<Boolean>(service, "symPhysicallyPressed"))
                assertFalse(symLayout().isSymActive())
            }
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun clicksNativeDisconnectDropsCtrlBeforeEnter() {
        SettingsManager.setAppEnterBehaviorOverride(service, "chat.test",
            SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE_CTRL_SEND)
        try {
            for (removed in listOf(false, true)) {
                focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                    "chat.test", EditorInfo.IME_ACTION_SEND)
                recorder.performEditorActionResult = true
                val listener = connectClicks()
                for (key in listOf(KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_CTRL_LEFT)) {
                    service.onKeyDown(key, clicksKey(key, KeyEvent.ACTION_DOWN))
                }
                assertTrue(modifierController().ctrlPhysicallyPressed)
                assertTrue(getField<Boolean>(service, "symPhysicallyPressed"))
                listener.onInputDeviceRemoved(43)
                assertTrue(modifierController().ctrlPhysicallyPressed)
                ShadowConnectedInputDevices.reset()
                if (removed) listener.onInputDeviceRemoved(42) else listener.onInputDeviceChanged(42)
                assertFalse(getField<Boolean>(service, "symPhysicallyPressed"))
                pressKey(KeyEvent.KEYCODE_ENTER, 3500L)
                assertTrue(recorder.editorActions.isEmpty())
                assertEquals(listOf("\n"), recorder.committedTexts)
                assertFalse(modifierController().ctrlPhysicallyPressed)
            }
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    private fun focusShortcutChat() {
        SettingsManager.setAppEnterBehaviorOverrides(service, listOf(SettingsManager.AppEnterBehaviorOverride(
            "chat.test", SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE_CTRL_SEND,
            additionalSendShortcut = SettingsManager.ENTER_ADDITIONAL_SEND_SHORTCUT_SYM_ENTER
        )))
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            "chat.test", EditorInfo.IME_ACTION_SEND)
        recorder.performEditorActionResult = true
    }

    private fun detachKeyboard(device: Int) {
        getField<android.hardware.input.InputManager.InputDeviceListener>(service, "inputDeviceListener")
            .onInputDeviceRemoved(device)
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun rejectedForwardedShiftCanStillBeDeliveredNativelyWithBothFilters() {
        SettingsManager.setAutoCapitalizeFirstLetter(service, false)
        try {
            connectClicks()
            SettingsManager.setBounceKeysEnabled(service, true)
            SettingsManager.setBounceKeysModifierKeysEnabled(service, true)
            focusShortcutChat()
            assertFalse(modifierController().shiftOneShot)
            val shift = KeyEvent.KEYCODE_SHIFT_LEFT
            val down = clicksKey(shift, KeyEvent.ACTION_DOWN)
            recorder.sendKeyEventResult = false
            assertFalse(service.dispatchClicksAccessibilityKeyEvent(down))
            assertFalse(modifierController().shiftPhysicallyPressed)
            recorder.sendKeyEventResult = true
            service.onKeyDown(shift, down)
            assertTrue(modifierController().shiftPhysicallyPressed)
            service.onKeyUp(shift, clicksKey(shift, KeyEvent.ACTION_UP))
            assertTrue(modifierController().shiftOneShot)
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun profileSwitchKeepsIndependentAccessoryHold() {
        try {
            connectClicks()
            focusShortcutChat()
            val tab = KeyEvent.KEYCODE_TAB
            service.onKeyDown(tab, clicksKey(tab, KeyEvent.ACTION_DOWN))
            assertTrue(getField<Boolean>(service, "symPhysicallyPressed"))
            SettingsManager.setPhysicalKeyboardProfileOverride(service, "Q25")
            shadowOf(android.os.Looper.getMainLooper()).idle()
            assertTrue(getField<Boolean>(service, "symPhysicallyPressed"))
            service.onKeyUp(tab, clicksKey(tab, KeyEvent.ACTION_UP))
            assertFalse(getField<Boolean>(service, "symPhysicallyPressed"))
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    fun rejectedForwardedCtrlDoesNotOwnTheNativeRelease() {
        focusShortcutChat()
        val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
        val down = clicksKey(ctrl, KeyEvent.ACTION_DOWN)
        val sym = KeyEvent.KEYCODE_SYM
        assertTrue(service.dispatchClicksAccessibilityKeyEvent(clicksKey(sym, KeyEvent.ACTION_DOWN)))
        recorder.sendKeyEventResult = false
        assertFalse(service.dispatchClicksAccessibilityKeyEvent(down))
        service.cancelClicksKeys(42)
        recorder.sendKeyEventResult = true
        service.onKeyDown(ctrl, down)
        pressKey(KeyEvent.KEYCODE_ENTER, 3050L)
        service.onKeyUp(ctrl, clicksKey(ctrl, KeyEvent.ACTION_UP))
        pressKey(KeyEvent.KEYCODE_ENTER, 3500L)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertFalse(modifierController().ctrlPhysicallyPressed)
    }

    @Test
    fun profileSwitchWhileRemappedCtrlIsHeldDoesNotBlockAnotherCtrlRelease() {
        focusShortcutChat()
        SettingsManager.setPhysicalKeyboardProfileOverride(service, "Q25")
        shadowOf(android.os.Looper.getMainLooper()).idle()
        val shift = KeyEvent.KEYCODE_SHIFT_RIGHT
        service.onKeyDown(shift, clicksKey(shift, KeyEvent.ACTION_DOWN))
        assertTrue(modifierController().ctrlPhysicallyPressed)
        SettingsManager.setPhysicalKeyboardProfileOverride(service, "KEY2")
        shadowOf(android.os.Looper.getMainLooper()).idle()
        service.onKeyUp(shift, clicksKey(shift, KeyEvent.ACTION_UP))
        val ctrl = KeyEvent.KEYCODE_CTRL_RIGHT
        service.onKeyDown(ctrl, clicksKey(ctrl, KeyEvent.ACTION_DOWN))
        pressKey(KeyEvent.KEYCODE_ENTER, 3050L)
        service.onKeyUp(ctrl, clicksKey(ctrl, KeyEvent.ACTION_UP))
        pressKey(KeyEvent.KEYCODE_ENTER, 3500L)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertFalse(modifierController().ctrlPhysicallyPressed)
    }

    @Test
    fun heldShiftCannotRestoreCtrlAfterItsDeviceDisappears() {
        focusShortcutChat()
        val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        service.onKeyDown(ctrl, clicksKey(ctrl, KeyEvent.ACTION_DOWN))
        service.onKeyDown(shift, clicksKey(shift, KeyEvent.ACTION_DOWN, 43))
        assertTrue(modifierController().ctrlOneShot)
        detachKeyboard(42)
        assertTrue(modifierController().shiftPhysicallyPressed)
        service.onKeyUp(shift, KeyEvent.changeTimeRepeat(clicksKey(shift, KeyEvent.ACTION_UP, 43), 3500L, 0))
        pressKey(KeyEvent.KEYCODE_ENTER, 3800L)
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertFalse(modifierController().ctrlOneShot)
    }

    @Test
    fun canceledNativeCtrlIsNotATapBeforePlainEnter() {
        focusShortcutChat()
        val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
        service.onKeyDown(ctrl, clicksKey(ctrl, KeyEvent.ACTION_DOWN))
        assertFalse(service.onKeyUp(ctrl,
            KeyEvent.changeFlags(clicksKey(ctrl, KeyEvent.ACTION_UP), KeyEvent.FLAG_CANCELED)))
        detachKeyboard(42)
        pressKey(KeyEvent.KEYCODE_ENTER, 3500L)
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("\n"), recorder.committedTexts)
        service.onKeyDown(ctrl, clicksKey(ctrl, KeyEvent.ACTION_DOWN, 43))
        service.onKeyUp(ctrl, clicksKey(ctrl, KeyEvent.ACTION_UP, 43))
        assertTrue(modifierController().ctrlOneShot)
        pressKey(KeyEvent.KEYCODE_ENTER, 3900L)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
    }

    @Test
    fun directSymIsReleasedOnlyWhenItsLastKeyboardDetaches() {
        focusShortcutChat()
        val sym = KeyEvent.KEYCODE_SYM
        service.onKeyDown(sym, clicksKey(sym, KeyEvent.ACTION_DOWN))
        service.onKeyDown(sym, clicksKey(sym, KeyEvent.ACTION_DOWN, 43))
        detachKeyboard(42)
        assertTrue(getField<Boolean>(service, "symPhysicallyPressed"))
        detachKeyboard(43)
        pressKey(KeyEvent.KEYCODE_ENTER, 3550L)
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertFalse(getField<Boolean>(service, "symTogglePendingOnKeyUp"))
        assertFalse(symLayout().isSymActive())
    }

    @Test
    fun rejectedForwardedShiftCanStillDisableAutomaticCasing() {
        focusShortcutChat()
        val modifiers = modifierController()
        modifiers.requestShiftOneShotFromAutoCap()
        assertTrue(modifiers.shiftOneShotAutomatic)
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        val down = clicksKey(shift, KeyEvent.ACTION_DOWN)
        recorder.sendKeyEventResult = false
        assertFalse(service.dispatchClicksAccessibilityKeyEvent(down))
        assertTrue(modifiers.shiftOneShotAutomatic)
        recorder.sendKeyEventResult = true
        service.onKeyDown(shift, down)
        service.onKeyUp(shift, clicksKey(shift, KeyEvent.ACTION_UP))
        assertFalse(modifiers.shiftOneShot)
        assertFalse(modifiers.capsLockEnabled)
    }

    @Test
    fun declinedCtrlTapDisablesAnAlreadyActiveOneShotOnNativeRetry() {
        focusShortcutChat()
        SettingsManager.setBounceKeysEnabled(service, true)
        SettingsManager.setBounceKeysModifierKeysEnabled(service, true)
        val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
        service.onKeyDown(ctrl, clicksKey(ctrl, KeyEvent.ACTION_DOWN))
        service.onKeyUp(ctrl, clicksKey(ctrl, KeyEvent.ACTION_UP))
        assertTrue(modifierController().ctrlOneShot)
        val sym = KeyEvent.KEYCODE_SYM
        assertTrue(service.dispatchClicksAccessibilityKeyEvent(
            KeyEvent.changeTimeRepeat(clicksKey(sym, KeyEvent.ACTION_DOWN), 3900L, 0)))
        val down = KeyEvent.changeTimeRepeat(clicksKey(ctrl, KeyEvent.ACTION_DOWN), 3950L, 0)
        recorder.sendKeyEventResult = false
        assertFalse(service.dispatchClicksAccessibilityKeyEvent(down))
        service.cancelClicksKeys(42)
        recorder.sendKeyEventResult = true
        service.onKeyDown(ctrl, down)
        service.onKeyUp(ctrl, KeyEvent.changeTimeRepeat(clicksKey(ctrl, KeyEvent.ACTION_UP), 4020L, 0))
        pressKey(KeyEvent.KEYCODE_ENTER, 4500L)
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertFalse(modifierController().ctrlOneShot)
    }

    @Test
    fun canceledFilteredBounceCannotStealAFutureNativeRelease() {
        focusShortcutChat()
        SettingsManager.setBounceKeysEnabled(service, true)
        SettingsManager.setBounceKeysModifierKeysEnabled(service, true)
        SettingsManager.setBounceKeysDelayMs(service, 100)
        val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
        fun event(action: Int, time: Long) = KeyEvent.changeTimeRepeat(clicksKey(ctrl, action), time, 0)
        service.onKeyDown(ctrl, event(KeyEvent.ACTION_DOWN, 3000L))
        service.onKeyUp(ctrl, KeyEvent.changeFlags(event(KeyEvent.ACTION_UP, 3020L), KeyEvent.FLAG_CANCELED))
        assertTrue(service.dispatchClicksAccessibilityKeyEvent(event(KeyEvent.ACTION_DOWN, 3050L)))
        assertFalse(modifierController().ctrlPhysicallyPressed)
        service.cancelClicksKeys(42)
        service.onKeyDown(ctrl, event(KeyEvent.ACTION_DOWN, 3800L))
        assertTrue(modifierController().ctrlPhysicallyPressed)
        assertFalse(service.onKeyUp(ctrl, event(KeyEvent.ACTION_UP, 4200L)))
        assertFalse(modifierController().ctrlPhysicallyPressed)
        pressKey(KeyEvent.KEYCODE_ENTER, 4500L)
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("\n"), recorder.committedTexts)
    }

    @Test
    fun symCopyConsumesHeldCtrlAndShiftBeforeEnter() {
        focusShortcutChat()
        SettingsManager.setSymEditShortcutsEnabled(service, true)
        val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        val sym = KeyEvent.KEYCODE_SYM
        fun press(code: Int, time: Long) = service.onKeyDown(code,
            KeyEvent.changeTimeRepeat(clicksKey(code, KeyEvent.ACTION_DOWN), time, 0))
        fun release(code: Int, time: Long) = service.onKeyUp(code,
            KeyEvent.changeTimeRepeat(clicksKey(code, KeyEvent.ACTION_UP), time, 0))
        press(sym, 3000L)
        press(shift, 3030L)
        press(ctrl, 3070L)
        press(KeyEvent.KEYCODE_C, 3100L)
        release(KeyEvent.KEYCODE_C, 3120L)
        release(ctrl, 3160L)
        release(sym, 3200L)
        release(shift, 3450L)
        assertEquals(listOf(android.R.id.copy), recorder.contextMenuActions)
        pressKey(KeyEvent.KEYCODE_ENTER, 3700L)
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertFalse(modifierController().ctrlOneShot)
    }

    @Test
    fun cancelForwardedKeyBeforeLongPressKeepsTheOriginalLetter() {
        useLayout("german_multitap_qwertz")
        SettingsManager.setLongPressModifier(service, "shift")
        SettingsManager.setLongPressThreshold(service, 50L)
        val a = KeyEvent.KEYCODE_A
        assertTrue(service.dispatchClicksAccessibilityKeyEvent(clicksKey(a, KeyEvent.ACTION_DOWN)))
        assertEquals("a", recorder.textBeforeCursor)
        val manager = getField<AlternateCharacterManager>(service, "alternateCharacterManager")
        assertTrue(manager.hasPendingPress(a))
        service.cancelClicksKeys(43)
        assertTrue(manager.hasPendingPress(a))
        service.cancelClicksKeys(42)
        shadowOf(android.os.Looper.getMainLooper()).idleFor(60, java.util.concurrent.TimeUnit.MILLISECONDS)
        assertFalse(manager.hasPendingPress(a))
        assertEquals("a", recorder.textBeforeCursor)
    }

    @Test
    fun ctrlShiftShortcutLeavesTheNextEnterUnderManualControl() {
        SettingsManager.setAutoCapitalizeFirstLetter(service, false)
        for (manual in listOf(false, true)) {
            SettingsManager.setAppEnterBehaviorOverride(service, "chat.test",
                SettingsManager.ENTER_BEHAVIOR_ENTER_SEND_SHIFT_NEWLINE)
            focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                "chat.test", EditorInfo.IME_ACTION_SEND)
            recorder.performEditorActionResult = true
            val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
            val shift = KeyEvent.KEYCODE_SHIFT_LEFT
            fun dispatch(code: Int, action: Int, time: Long, meta: Int = 0) {
                val key = KeyEvent(time, time, action, code, 0, meta, 42, 0, 0, android.view.InputDevice.SOURCE_KEYBOARD)
                if (action == KeyEvent.ACTION_DOWN) service.onKeyDown(code, key) else service.onKeyUp(code, key)
            }
            assertFalse(modifierController().shiftOneShot)
            dispatch(ctrl, KeyEvent.ACTION_DOWN, 3000L)
            dispatch(shift, KeyEvent.ACTION_DOWN, 3040L, KeyEvent.META_CTRL_ON)
            val meta = KeyEvent.META_SHIFT_ON or KeyEvent.META_CTRL_ON
            dispatch(KeyEvent.KEYCODE_V, KeyEvent.ACTION_DOWN, 3080L, meta)
            dispatch(KeyEvent.KEYCODE_V, KeyEvent.ACTION_UP, 3100L, meta)
            dispatch(shift, KeyEvent.ACTION_UP, 3180L, KeyEvent.META_CTRL_ON)
            dispatch(ctrl, KeyEvent.ACTION_UP, 3210L)
            if (manual) {
                dispatch(shift, KeyEvent.ACTION_DOWN, 4200L)
                dispatch(shift, KeyEvent.ACTION_UP, 4310L)
            }
            pressKey(KeyEvent.KEYCODE_ENTER, 4650L)
            if (manual) {
                assertTrue(recorder.editorActions.isEmpty())
                assertEquals("\n", recorder.committedTexts.last())
            } else {
                assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
            }
        }
    }

    @Test
    fun symCopyConsumesReleasedCtrlBeforeEnter() {
        focusShortcutChat()
        SettingsManager.setSymEditShortcutsEnabled(service, true)
        val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
        val sym = KeyEvent.KEYCODE_SYM
        fun press(code: Int, time: Long) = service.onKeyDown(code,
            KeyEvent.changeTimeRepeat(clicksKey(code, KeyEvent.ACTION_DOWN), time, 0))
        fun release(code: Int, time: Long) = service.onKeyUp(code,
            KeyEvent.changeTimeRepeat(clicksKey(code, KeyEvent.ACTION_UP), time, 0))
        press(sym, 3000L)
        press(ctrl, 3030L)
        release(ctrl, 3070L)
        press(KeyEvent.KEYCODE_C, 3100L)
        release(KeyEvent.KEYCODE_C, 3120L)
        release(sym, 3200L)
        assertEquals(listOf(android.R.id.copy), recorder.contextMenuActions)
        pressKey(KeyEvent.KEYCODE_ENTER, 3700L)
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertFalse(modifierController().ctrlOneShot)
    }

    @Test
    fun freshShiftTapWhileCtrlIsStillHeldBelongsToTheNextEnter() {
        SettingsManager.setAutoCapitalizeFirstLetter(service, false)
        for (manual in listOf(false, true)) {
            SettingsManager.setAppEnterBehaviorOverride(service, "chat.test",
                SettingsManager.ENTER_BEHAVIOR_ENTER_SEND_SHIFT_NEWLINE)
            focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                "chat.test", EditorInfo.IME_ACTION_SEND)
            recorder.performEditorActionResult = true
            val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
            val shift = KeyEvent.KEYCODE_SHIFT_LEFT
            fun dispatch(code: Int, action: Int, time: Long, meta: Int = 0) {
                val key = KeyEvent(time, time, action, code, 0, meta, 42, 0, 0, android.view.InputDevice.SOURCE_KEYBOARD)
                if (action == KeyEvent.ACTION_DOWN) service.onKeyDown(code, key) else service.onKeyUp(code, key)
            }
            assertFalse(modifierController().shiftOneShot)
            dispatch(ctrl, KeyEvent.ACTION_DOWN, 3000L)
            dispatch(shift, KeyEvent.ACTION_DOWN, 3040L, KeyEvent.META_CTRL_ON)
            val meta = KeyEvent.META_SHIFT_ON or KeyEvent.META_CTRL_ON
            dispatch(KeyEvent.KEYCODE_V, KeyEvent.ACTION_DOWN, 3080L, meta)
            dispatch(KeyEvent.KEYCODE_V, KeyEvent.ACTION_UP, 3100L, meta)
            dispatch(shift, KeyEvent.ACTION_UP, 3180L, KeyEvent.META_CTRL_ON)
            if (manual) {
                dispatch(shift, KeyEvent.ACTION_DOWN, 3220L, KeyEvent.META_CTRL_ON)
            }
            dispatch(ctrl, KeyEvent.ACTION_UP, 3300L)
            if (manual) {
                dispatch(shift, KeyEvent.ACTION_UP, 3350L)
            }
            pressKey(KeyEvent.KEYCODE_ENTER, 4650L)
            if (manual) {
                assertTrue(recorder.editorActions.isEmpty())
                assertEquals("\n", recorder.committedTexts.last())
            } else {
                assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
            }
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun normalizedForwardedKeyIsCancelledUsingTheSamePhysicalPosition() {
        try {
            connectClicks()
            useLayout("german_multitap_qwertz")
            SettingsManager.setLongPressModifier(service, "shift")
            SettingsManager.setLongPressThreshold(service, 50L)
            val key = KeyEvent(3000, 3000, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_Q, 0,
                0, 42, 30, 0, android.view.InputDevice.SOURCE_KEYBOARD)
            assertTrue(service.dispatchClicksAccessibilityKeyEvent(key))
            assertEquals("a", recorder.textBeforeCursor)
            val manager = getField<AlternateCharacterManager>(service, "alternateCharacterManager")
            assertTrue(manager.hasPendingPress(KeyEvent.KEYCODE_A))
            service.cancelClicksKeys(42)
            assertFalse(manager.hasPendingPress(KeyEvent.KEYCODE_A))
            shadowOf(android.os.Looper.getMainLooper()).idleFor(60, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals("a", recorder.textBeforeCursor)
        } finally {
            ShadowConnectedInputDevices.devices = emptyMap()
        }
    }

    @Test
    fun canceledAcceptedPressStillFiltersBothEdgesOfTheNextBounce() {
        focusShortcutChat()
        SettingsManager.setBounceKeysEnabled(service, true)
        SettingsManager.setBounceKeysModifierKeysEnabled(service, true)
        SettingsManager.setBounceKeysDelayMs(service, 100)
        val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
        fun event(action: Int, time: Long) = KeyEvent.changeTimeRepeat(clicksKey(ctrl, action), time, 0)
        assertTrue(service.dispatchClicksAccessibilityKeyEvent(event(KeyEvent.ACTION_DOWN, 3000L)))
        service.cancelClicksKeys(42)
        assertFalse(modifierController().ctrlPhysicallyPressed)
        assertTrue(service.onKeyDown(ctrl, event(KeyEvent.ACTION_DOWN, 3050L)))
        assertTrue(service.onKeyUp(ctrl, event(KeyEvent.ACTION_UP, 3060L)))
        assertFalse(modifierController().ctrlPhysicallyPressed)
    }

    @Test
    fun declinedSecondShiftPreservesTheDoubleTapOnNativeRetry() {
        SettingsManager.setAutoCapitalizeFirstLetter(service, false)
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        fun event(action: Int, time: Long) = KeyEvent.changeTimeRepeat(clicksKey(shift, action), time, 0)
        assertTrue(service.dispatchClicksAccessibilityKeyEvent(event(KeyEvent.ACTION_DOWN, 3000L)))
        assertTrue(service.dispatchClicksAccessibilityKeyEvent(event(KeyEvent.ACTION_UP, 3020L)))
        assertFalse(getField<Boolean>(service, "shiftLayerLatched"))
        recorder.sendKeyEventResult = false
        val second = event(KeyEvent.ACTION_DOWN, 3120L)
        assertFalse(service.dispatchClicksAccessibilityKeyEvent(second))
        recorder.sendKeyEventResult = true
        service.onKeyDown(shift, second)
        service.onKeyUp(shift, event(KeyEvent.ACTION_UP, 3140L))
        assertTrue(getField<Boolean>(service, "shiftLayerLatched"))
        assertTrue(modifierController().capsLockEnabled)
    }

    @Test
    fun abortedSecondTapCannotOverwriteAnAcceptedVariant() {
        SettingsManager.setAutoCapitalizeFirstLetter(service, false)
        SettingsManager.setBounceKeysEnabled(service, false)
        useLayout("german_multitap_qwertz")
        val key = KeyEvent.KEYCODE_A
        fun event(action: Int, time: Long) = KeyEvent.changeTimeRepeat(clicksKey(key, action), time, 0)
        for (forwarded in listOf(false, true)) {
            val field = android.widget.EditText(RuntimeEnvironment.getApplication())
            inputConnection = checkNotNull(field.onCreateInputConnection(EditorInfo()))
            setField(service, "mInputConnection", inputConnection)
            setField(service, "mStartedInputConnection", inputConnection)
            fun dispatch(e: KeyEvent) {
                if (forwarded) assertTrue(service.dispatchClicksAccessibilityKeyEvent(e))
                else if (e.action == KeyEvent.ACTION_DOWN) service.onKeyDown(key, e) else service.onKeyUp(key, e)
            }
            dispatch(event(KeyEvent.ACTION_DOWN, 3000L))
            dispatch(event(KeyEvent.ACTION_UP, 3020L))
            dispatch(event(KeyEvent.ACTION_DOWN, 3100L))
            assertEquals("ä", field.text.toString())
            val cycle = getField<MultiTapController>(service, "multiTapController")
            assertTrue(cycle.state.active)
            if (forwarded) service.cancelClicksKeys(42)
            else dispatch(KeyEvent.changeFlags(event(KeyEvent.ACTION_UP, 3110L), KeyEvent.FLAG_CANCELED))
            assertFalse(cycle.state.active)
            service.onKeyDown(key, event(KeyEvent.ACTION_DOWN, 3200L))
            service.onKeyUp(key, event(KeyEvent.ACTION_UP, 3220L))
            assertEquals("äa", field.text.toString())
        }
    }

    @Test
    fun holdingShiftDoesNotRestoreExplicitlyDisabledCtrl() {
        focusShortcutChat()
        val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        fun event(code: Int, action: Int, time: Long) =
            KeyEvent.changeTimeRepeat(clicksKey(code, action), time, 0)
        service.onKeyDown(ctrl, event(ctrl, KeyEvent.ACTION_DOWN, 3000L))
        service.onKeyUp(ctrl, event(ctrl, KeyEvent.ACTION_UP, 3100L))
        assertTrue(modifierController().ctrlOneShot)
        service.onKeyDown(ctrl, event(ctrl, KeyEvent.ACTION_DOWN, 3900L))
        service.onKeyDown(shift, event(shift, KeyEvent.ACTION_DOWN, 3940L))
        service.onKeyUp(ctrl, event(ctrl, KeyEvent.ACTION_UP, 3990L))
        assertFalse(modifierController().ctrlOneShot)
        service.onKeyUp(shift, event(shift, KeyEvent.ACTION_UP, 4400L))
        pressKey(KeyEvent.KEYCODE_ENTER, 4600L)
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertFalse(modifierController().ctrlOneShot)
    }

    @Test
    fun freshCtrlHoldDuringShiftDoesNotRestoreTheEarlierOneShotInEitherReleaseOrder() {
        val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        SettingsManager.setAutoCapitalizeFirstLetter(service, false)
        for (shiftFirst in listOf(false, true)) {
            focusShortcutChat()
            service.onKeyDown(ctrl, keyEvent(KeyEvent.ACTION_DOWN, ctrl, 3000L, 3000L))
            service.onKeyUp(ctrl, keyEvent(KeyEvent.ACTION_UP, ctrl, 3000L, 3100L))
            assertTrue(modifierController().ctrlOneShot)
            service.onKeyDown(ctrl, keyEvent(KeyEvent.ACTION_DOWN, ctrl, 3900L, 3900L))
            service.onKeyDown(shift, keyEvent(KeyEvent.ACTION_DOWN, shift, 3940L, 3940L))
            service.onKeyUp(ctrl, keyEvent(KeyEvent.ACTION_UP, ctrl, 3900L, 3990L))
            assertFalse(modifierController().ctrlOneShot)
            assertTrue(modifierController().shiftPhysicallyPressed)

            service.onKeyDown(ctrl, keyEvent(KeyEvent.ACTION_DOWN, ctrl, 4800L, 4800L))
            assertTrue(modifierController().ctrlPhysicallyPressed)
            if (shiftFirst) {
                service.onKeyUp(shift, keyEvent(KeyEvent.ACTION_UP, shift, 3940L, 5200L))
                service.onKeyUp(ctrl, keyEvent(KeyEvent.ACTION_UP, ctrl, 4800L, 5300L))
            } else {
                service.onKeyUp(ctrl, keyEvent(KeyEvent.ACTION_UP, ctrl, 4800L, 5200L))
                service.onKeyUp(shift, keyEvent(KeyEvent.ACTION_UP, shift, 3940L, 5300L))
            }
            assertFalse(modifierController().ctrlOneShot)
            assertFalse(modifierController().ctrlPhysicallyPressed)
            assertFalse(modifierController().shiftPhysicallyPressed)
            pressKey(KeyEvent.KEYCODE_ENTER, 5500L)
            assertTrue("Unexpected send with shiftFirst=$shiftFirst", recorder.editorActions.isEmpty())
            assertEquals(listOf("\n"), recorder.committedTexts)
        }
    }

    @Test
    fun addingCtrlToAHeldNewlineCannotSendUntilAFreshEnterPress() {
        val enter = KeyEvent.KEYCODE_ENTER
        fun event(action: Int, down: Long, time: Long, repeats: Int = 0, meta: Int = 0) =
            KeyEvent(down, time, action, enter, repeats, meta, 42, 28, 0, android.view.InputDevice.SOURCE_KEYBOARD)

        val behaviors = listOf(
            SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE_CTRL_SEND,
            SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE
        )
        for (behavior in behaviors) {
            SettingsManager.setAppEnterBehaviorOverride(service, "chat.test", behavior)
            focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
                "chat.test", EditorInfo.IME_ACTION_SEND)
            recorder.performEditorActionResult = true
            assertTrue(service.onKeyDown(enter, event(KeyEvent.ACTION_DOWN, 3000L, 3000L)))
            assertEquals(listOf("\n"), recorder.committedTexts)
            val repeat = event(KeyEvent.ACTION_DOWN, 3000L, 3500L, 1, KeyEvent.META_CTRL_ON)
            assertTrue(service.onKeyDown(enter, repeat))
            assertTrue(service.onKeyLongPress(enter, repeat))
            assertTrue(service.onKeyUp(enter, event(KeyEvent.ACTION_UP, 3000L, 3600L)))
            assertTrue(behavior, recorder.editorActions.isEmpty())
            assertEquals(behavior, listOf("\n"), recorder.committedTexts)

            assertTrue(service.onKeyDown(enter, event(KeyEvent.ACTION_DOWN, 4000L, 4000L, meta = KeyEvent.META_CTRL_ON)))
            assertTrue(service.onKeyUp(enter, event(KeyEvent.ACTION_UP, 4000L, 4100L)))
            if (behavior == SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE_CTRL_SEND) {
                assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
                assertEquals(listOf("\n"), recorder.committedTexts)
            } else {
                assertTrue(recorder.editorActions.isEmpty())
                assertEquals(listOf("\n", "\n"), recorder.committedTexts)
            }
        }
    }

    @Test
    fun ctrlShiftPasteLeavesPlainEnterAsNewlineRegardlessOfReleaseOrder() {
        for (shiftFirst in listOf(true, false)) {
            focusShortcutChat()
            val ctrl = KeyEvent.KEYCODE_CTRL_LEFT
            val shift = KeyEvent.KEYCODE_SHIFT_LEFT
            service.onKeyDown(ctrl, clicksKey(ctrl, KeyEvent.ACTION_DOWN))
            service.onKeyDown(shift, clicksKey(shift, KeyEvent.ACTION_DOWN))
            val meta = KeyEvent.META_SHIFT_ON or KeyEvent.META_CTRL_ON
            pressKey(KeyEvent.KEYCODE_V, 3050L, meta)
            val first = if (shiftFirst) shift else ctrl
            val last = if (shiftFirst) ctrl else shift
            service.onKeyUp(first, KeyEvent.changeTimeRepeat(clicksKey(first, KeyEvent.ACTION_UP), 3180L, 0))
            service.onKeyUp(last, KeyEvent.changeTimeRepeat(clicksKey(last, KeyEvent.ACTION_UP), 3520L, 0))
            assertFalse(modifierController().shiftOneShot)
            pressKey(KeyEvent.KEYCODE_ENTER, 3800L)
            assertTrue("Unexpected editor action after releasing $first first", recorder.editorActions.isEmpty())
            assertEquals("\n", recorder.committedTexts.last())
            assertFalse(modifierController().ctrlOneShot)
            assertFalse(modifierController().ctrlPhysicallyPressed)
        }
    }

    @Test
    fun clicksRestartAfterReleasedCtrlSpaceDoesNotSend() {
        SettingsManager.setAppEnterBehaviorOverride(service, "chat.test",
            SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE_CTRL_SEND)
        SettingsManager.setCtrlSpaceLayoutSwitchEnabled(service, true)
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            "chat.test", EditorInfo.IME_ACTION_SEND)
        recorder.performEditorActionResult = true
        val ctrl = KeyEvent.KEYCODE_CTRL_RIGHT
        service.onKeyDown(ctrl, clicksKey(ctrl, KeyEvent.ACTION_DOWN, 43))
        pressKey(KeyEvent.KEYCODE_SPACE, 3100L)
        service.onKeyUp(ctrl, clicksKey(ctrl, KeyEvent.ACTION_UP, 43))
        assertFalse(modifierController().ctrlPhysicallyPressed)
        cancelClicksChord(KeyEvent.KEYCODE_CTRL_LEFT, restart = true)
        pressKey(KeyEvent.KEYCODE_ENTER, 3600L)
        assertTrue(recorder.editorActions.isEmpty())
        assertEquals(listOf("\n"), recorder.committedTexts)
    }

    @Test
    fun clicksInterruptPreservesSameSideShiftOnAnotherDevice() {
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        service.onKeyDown(shift, clicksKey(shift, KeyEvent.ACTION_DOWN, 43))
        assertTrue(modifierController().shiftPhysicallyPressed)
        cancelClicksChord(shift, restart = false)
        assertTrue(modifierController().shiftPhysicallyPressed)
        service.onKeyUp(shift, clicksKey(shift, KeyEvent.ACTION_UP, 43))
        assertFalse(modifierController().shiftPhysicallyPressed)
    }

    @Test
    fun softwareAltEnterChangesLayoutWithoutSending() {
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT, "chat.test", EditorInfo.IME_ACTION_SEND)
        recorder.performEditorActionResult = true
        SettingsManager.setAltEnterLayoutSwitchEnabled(service, true)
        val bar = getField<CandidatesBarController>(service, "candidatesBarController")
        val key = KeyEvent.KEYCODE_ALT_LEFT
        service.onKeyDown(key, clicksKey(key, KeyEvent.ACTION_DOWN))
        assertTrue(modifierController().altPhysicallyPressed)
        val snapshot = StatusBarController.StatusSnapshot(
            capsLockEnabled = false, shiftPhysicallyPressed = false, shiftOneShot = false,
            ctrlLatchActive = false, ctrlPhysicallyPressed = false, ctrlOneShot = false,
            ctrlLatchFromNavMode = false, altLatchActive = false, altPhysicallyPressed = true,
            altOneShot = false, symPage = 0, activeKeyboardLayoutName = "qwerty"
        )
        assertTrue(bar.onSoftwareKeyboardTextInput!!.invoke("\n", inputConnection, snapshot))
        assertTrue(recorder.editorActions.isEmpty())
        assertTrue(recorder.committedTexts.isEmpty())
        assertFalse(modifierController().altPhysicallyPressed)
        assertTrue(getField<Set<*>>(service, "consumedEnterKeys").isEmpty())
        service.onKeyUp(key, clicksKey(key, KeyEvent.ACTION_UP))
        pressKey(KeyEvent.KEYCODE_ENTER, 3500L)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEND), recorder.editorActions)
    }

    private fun cancelClicksChord(modifier: Int, restart: Boolean) {
        val accessibility = ClicksLauncherButtonAccessibilityService()
        val filter = getField<ClicksKeyFilter>(accessibility, "filter")
        val mapper = getField<ClicksLauncherAccessibilityKeyMapper>(accessibility, "mapper")
        val native = SettingsManager.ClicksPowerButtonMode.NATIVE
        fun dispatch(code: Int, action: Int) {
            val key = clicksKey(code, action)
            val mapped = mapper.map(key, true, native, SettingsManager.ClicksPowerButtonMode.SYM, native, native)
            assertTrue(filter.dispatch(key, mapped))
        }
        val previous = ClicksAccessibilityKeyBridge.onEditorClosed
        ClicksAccessibilityKeyBridge.onEditorClosed = filter::endEditor
        try {
            dispatch(KeyEvent.KEYCODE_META_LEFT, KeyEvent.ACTION_DOWN)
            dispatch(modifier, KeyEvent.ACTION_DOWN)
            assertTrue(getField<Boolean>(service, "symPhysicallyPressed"))
            val state = modifierController()
            assertTrue(if (modifier == KeyEvent.KEYCODE_SHIFT_LEFT) state.shiftPhysicallyPressed else state.ctrlPhysicallyPressed)
            if (restart) service.onStartInput(editorInfo, true) else accessibility.onInterrupt()
            dispatch(modifier, KeyEvent.ACTION_UP)
            dispatch(KeyEvent.KEYCODE_META_LEFT, KeyEvent.ACTION_UP)
            assertFalse(getField<Boolean>(service, "symTogglePendingOnKeyUp"))
            assertFalse(symLayout().isSymActive())
        } finally {
            ClicksAccessibilityKeyBridge.onEditorClosed = previous
        }
    }

    @Test
    fun clicksInterruptReleasesShiftBeforeSearchEnter() {
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT, "search.test", EditorInfo.IME_ACTION_SEARCH)
        recorder.performEditorActionResult = true
        cancelClicksChord(KeyEvent.KEYCODE_SHIFT_LEFT, restart = false)
        assertFalse(modifierController().shiftPhysicallyPressed)
        assertFalse(modifierController().shiftOneShot)
        pressKey(KeyEvent.KEYCODE_ENTER, 3500L)
        assertEquals(listOf(EditorInfo.IME_ACTION_SEARCH), recorder.editorActions)
        assertFalse("\n" in recorder.committedTexts)
    }

    @Test
    fun clicksRestartReleasesCtrlBeforeNewlineEnter() {
        SettingsManager.setAppEnterBehaviorOverride(service, "chat.test",
            SettingsManager.ENTER_BEHAVIOR_ENTER_NEWLINE_CTRL_SEND)
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            "chat.test", EditorInfo.IME_ACTION_SEND)
        recorder.performEditorActionResult = true
        cancelClicksChord(KeyEvent.KEYCODE_CTRL_LEFT, restart = true)
        assertFalse(modifierController().ctrlPhysicallyPressed)
        assertFalse(modifierController().ctrlOneShot)
        assertFalse(modifierController().ctrlLatchActive)
        pressKey(KeyEvent.KEYCODE_ENTER, 3500L)
        assertEquals(listOf("\n"), recorder.committedTexts)
        assertTrue(recorder.editorActions.isEmpty())
    }

    @Test
    fun clicksInterruptPreservesIndependentRightShift() {
        val right = KeyEvent.KEYCODE_SHIFT_RIGHT
        service.onKeyDown(right, clicksKey(right, KeyEvent.ACTION_DOWN, deviceId = 43))
        assertTrue(modifierController().shiftPhysicallyPressed)
        cancelClicksChord(KeyEvent.KEYCODE_SHIFT_LEFT, restart = false)
        assertTrue(modifierController().shiftPhysicallyPressed)
        service.onKeyUp(right, clicksKey(right, KeyEvent.ACTION_UP, deviceId = 43))
        assertFalse(modifierController().shiftPhysicallyPressed)
    }

    private fun visibilityController(): KeyboardVisibilityController =
        getField(service, "keyboardVisibilityController")

    private fun symLayout(): rocks.pkb.plektra.core.SymLayoutController =
        getField(service, "symLayoutController")

    private fun focusNewField(
        newRecorder: RecordingInputConnection,
        inputType: Int = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES,
        packageName: String = "rocks.pkb.plektra.test",
        imeOptions: Int = 0,
        actionId: Int = 0
    ) {
        recorder = newRecorder
        inputConnection = recorder.asProxy()
        editorInfo = EditorInfo().apply {
            this.inputType = inputType
            this.packageName = packageName
            this.imeOptions = imeOptions
            this.actionId = actionId
        }
        setField(service, "mInputConnection", inputConnection)
        setField(service, "mStartedInputConnection", inputConnection)
        setField(service, "mInputEditorInfo", editorInfo)
        service.onStartInput(editorInfo, false)
    }

    private fun configureAppEnterOverride(
        packageName: String,
        strategy: String,
        imeOptions: Int = 0,
        actionId: Int = 0
    ) {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setAppEnterBehaviorEnabled(context, true)
        SettingsManager.setAppEnterBehaviorOverrides(
            context,
            listOf(
                SettingsManager.AppEnterBehaviorOverride(
                    packageName = packageName,
                    behavior = SettingsManager.ENTER_BEHAVIOR_ENTER_SEND_SHIFT_NEWLINE,
                    sendStrategy = strategy
                )
            )
        )
        focusNewField(
            newRecorder = RecordingInputConnection(),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE,
            packageName = packageName,
            imeOptions = imeOptions,
            actionId = actionId
        )
    }

    private fun keyEvent(
        action: Int,
        keyCode: Int,
        downTime: Long,
        eventTime: Long,
        metaState: Int = 0,
        repeatCount: Int = 0
    ): KeyEvent {
        return KeyEvent(downTime, eventTime, action, keyCode, repeatCount, metaState)
    }

    private fun modifierController(): ModifierStateController {
        return getField(service, "modifierStateController")
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> getField(target: Any, fieldName: String): T {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val field = cls.getDeclaredField(fieldName)
                field.isAccessible = true
                return field.get(target) as T
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        error("Field not found: $fieldName")
    }

    private fun setField(target: Any, fieldName: String, value: Any?) {
        var cls: Class<*>? = target.javaClass
        while (cls != null) {
            try {
                val field: Field = cls.getDeclaredField(fieldName)
                field.isAccessible = true
                field.set(target, value)
                return
            } catch (_: NoSuchFieldException) {
                cls = cls.superclass
            }
        }
        error("Field not found: $fieldName")
    }

    @Test
    fun blackberryCurrencyKeyCommitsConfiguredCurrencyOnceThroughRealServiceRouting() {
        val context = RuntimeEnvironment.getApplication()
        SettingsManager.setPhysicalKeyboardProfileOverride(context, "Q25")
        SettingsManager.setPhysicalKeyboardCurrencySymbol(context, "£")
        setField(service, "physicalKeyboardProfileOverride", "Q25")
        recorder.committedTexts.clear()
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_GRAVE, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_GRAVE)))
        assertEquals(listOf("£"), recorder.committedTexts)
    }

    private class RecordingInputConnection {
        var commitAttempts = 0
        var commitResult = true
        var dropCommittedText = false
        var onCommitted: (() -> Unit)? = null
        var provideExtractedText = true
        var extractedSelection: Int? = null
        var extractedOffset = 0
        var textBeforeCursor: String = ""
        var sendKeyEventResult: Boolean = true
        var performEditorActionResult: Boolean = false
        val committedTexts = mutableListOf<String>()
        val sentKeyEvents = mutableListOf<KeyEvent>()
        val editorActions = mutableListOf<Int>()
        val contextMenuActions = mutableListOf<Int>()
        val deleteSurroundingTextCalls = mutableListOf<Pair<Int, Int>>()

        fun asProxy(): InputConnection {
            return Proxy.newProxyInstance(
                InputConnection::class.java.classLoader,
                arrayOf(InputConnection::class.java)
            ) { _, method, args ->
                if (method.name == "commitText") commitAttempts++
                when (method.name) {
                    "commitText" -> if (!commitResult) false else {
                        val text = args?.getOrNull(0)?.toString()
                        if (text != null && !dropCommittedText) {
                            committedTexts += text
                            textBeforeCursor += text
                        }
                        onCommitted?.invoke()
                        true
                    }
                    "deleteSurroundingText" -> {
                        val before = (args?.getOrNull(0) as? Int) ?: 0
                        val after = (args?.getOrNull(1) as? Int) ?: 0
                        deleteSurroundingTextCalls += before to after
                        if (before > 0 && textBeforeCursor.isNotEmpty()) {
                            val keep = (textBeforeCursor.length - before).coerceAtLeast(0)
                            textBeforeCursor = textBeforeCursor.take(keep)
                        }
                        true
                    }
                    "sendKeyEvent" -> {
                        val event = args?.getOrNull(0) as? KeyEvent
                        if (event != null) sentKeyEvents += event
                        sendKeyEventResult
                    }
                    "performEditorAction" -> {
                        val action = args?.getOrNull(0) as? Int
                        if (action != null) editorActions += action
                        performEditorActionResult
                    }
                    "performContextMenuAction" -> {
                        val id = args?.getOrNull(0) as? Int
                        if (id != null) contextMenuActions += id
                        true
                    }
                    "setComposingRegion" -> true
                    "getTextBeforeCursor" -> {
                        val count = (args?.getOrNull(0) as? Int) ?: textBeforeCursor.length
                        textBeforeCursor.takeLast(count)
                    }
                    "getExtractedText" -> if (!provideExtractedText) null else ExtractedText().apply {
                        text = textBeforeCursor
                        startOffset = extractedOffset
                        selectionStart = extractedSelection ?: textBeforeCursor.length
                        selectionEnd = extractedSelection ?: textBeforeCursor.length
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

    @Test
    fun longPress_realBoundaryCallbackRejectedCommit_doesNotReportAlternate() {
        checkFrenchLongPress(accept = false)
    }

    @Test
    fun longPress_realBoundaryCallbackReplacesTheWholeLetterWithFormattedPunctuation() {
        checkFrenchLongPress(accept = true)
    }

    private fun checkFrenchLongPress(accept: Boolean) {
        useLayout("uyghur")
        SettingsManager.setLongPressModifier(service, "alt")
        SettingsManager.setLongPressThreshold(service, 50L)
        SettingsManager.setFrenchPunctuationSpacing(service, true)
        SettingsManager.setFrenchPunctuationOnlyFrenchLayouts(service, false)
        val field = android.widget.EditText(RuntimeEnvironment.getApplication())
        val editor = checkNotNull(field.onCreateInputConnection(EditorInfo()))
        editor.commitText("ب", 1)
        val attempts = mutableListOf<String>()
        val deletes = mutableListOf<Pair<Int, Int>>()
        inputConnection = object : android.view.inputmethod.InputConnectionWrapper(editor, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                attempts += text.toString()
                if (attempts.size == 2) {
                    assertEquals("بلا", field.text.toString())
                    if (!accept) return false
                }
                return super.commitText(text, newCursorPosition)
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                deletes += beforeLength to afterLength
                return super.deleteSurroundingText(beforeLength, afterLength)
            }
        }
        setField(service, "mInputConnection", inputConnection)
        setField(service, "mStartedInputConnection", inputConnection)
        val manager = getField<AlternateCharacterManager>(service, "alternateCharacterManager")
        manager.addAltKeyMapping(KeyEvent.KEYCODE_L, "?")
        val alternates = mutableListOf<Char>()
        val applied = mutableListOf<Int>()
        val normal = mutableListOf<String>()
        manager.onAltCharInserted = { alternates += it }
        manager.onLongPressApplied = { applied += it }
        manager.onNormalCharCommitted = { normal += it }
        manager.handleKeyWithAltMapping(KeyEvent.KEYCODE_L,
            KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_L, 0, KeyEvent.META_SHIFT_ON), false, inputConnection)
        assertEquals("بلا", field.text.toString())
        shadowOf(android.os.Looper.getMainLooper()).idleFor(60, java.util.concurrent.TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, false)
        assertEquals(if (accept) "ب\u202F?" else "بلا", field.text.toString())
        assertEquals(listOf("لا", "\u202F?"), attempts)
        assertTrue(deletes.isEmpty())
        assertEquals(-1, android.view.inputmethod.BaseInputConnection.getComposingSpanStart(field.text))
        assertEquals(if (accept) listOf('?') else emptyList(), alternates)
        assertEquals(if (accept) listOf(KeyEvent.KEYCODE_L) else emptyList(), applied)
        assertEquals(if (accept) emptyList() else listOf("لا"), normal)
    }

    @Test
    fun longPressCommaWithSpacingCommitsOnlyTheMissingSuffixOrKeepsTheLetterOnRejection() {
        useLayout("qwerty")
        SettingsManager.setCommaSpace(service, true)
        SettingsManager.setExperimentalSuggestionsEnabled(service, true)
        SettingsManager.setLongPressModifier(service, "alt")
        SettingsManager.setLongPressThreshold(service, 50L)
        val manager = getField<AlternateCharacterManager>(service, "alternateCharacterManager")
        val key = KeyEvent.KEYCODE_N
        val applied = mutableListOf<Int>()
        val alternates = mutableListOf<Char>()
        manager.onLongPressApplied = { applied += it }
        manager.onAltCharInserted = { alternates += it }
        for (prefix in listOf("Test,", "Test")) {
            for (reject in listOf(true, false)) {
                val editor = object : RefuseFirstEdit(prefix, false) {
                    override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                        if (attempts.size == 1 && reject) {
                            attempts += text.toString()
                            return false
                        }
                        return super.commitText(text, newCursorPosition)
                    }
                    override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean =
                        error("The held letter must not be deleted before commit")
                }
                attachBoundaryEditor(editor)
                manager.addAltKeyMapping(key, ",")
                applied.clear()
                alternates.clear()
                manager.handleKeyWithAltMapping(key, KeyEvent(KeyEvent.ACTION_DOWN, key), false, editor)
                assertEquals(prefix + "n", editor.text)
                shadowOf(android.os.Looper.getMainLooper()).idleFor(60, java.util.concurrent.TimeUnit.MILLISECONDS)
                manager.handleKeyUp(key, false)
                assertEquals(listOf("n", if (prefix.endsWith(',')) " " else ", "), editor.attempts)
                assertEquals(if (reject) prefix + "n" else "Test, ", editor.text)
                assertEquals(if (reject) emptyList() else listOf(key), applied)
                assertEquals(if (reject) emptyList() else listOf(','), alternates)
                assertEquals(-1, android.view.inputmethod.BaseInputConnection.getComposingSpanStart(editor.field.text))
            }
        }
    }

    @Test
    fun longPress_deferredSpaceMustNotSwallowOpeningBracket() {
        useLayout("uyghur")
        SettingsManager.setLongPressModifier(service, "alt")
        SettingsManager.setLongPressThreshold(service, 50L)
        SettingsManager.setFrenchPunctuationSpacing(service, false)
        SettingsManager.setAutoCorrectEnabled(service, false)
        SettingsManager.setSpaceAfterPunctuation(service, ".")
        rocks.pkb.plektra.core.DeferredPunctuationSpaceTracker.clear()
        editorInfo.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
        setField(service, "inputContextState", InputContextState.fromEditorInfo(editorInfo))
        val field = android.widget.EditText(RuntimeEnvironment.getApplication())
        inputConnection = checkNotNull(field.onCreateInputConnection(EditorInfo()))
        setField(service, "mInputConnection", inputConnection)
        setField(service, "mStartedInputConnection", inputConnection)
        inputConnection.commitText("ب", 1)
        val manager = getField<AlternateCharacterManager>(service, "alternateCharacterManager")
        manager.addAltKeyMapping(KeyEvent.KEYCODE_PERIOD, "(")
        val alternates = mutableListOf<Char>()
        manager.onAltCharInserted = { alternates += it }
        service.onKeyDown(KeyEvent.KEYCODE_PERIOD, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_PERIOD))
        assertEquals("ب.", field.text.toString())
        shadowOf(android.os.Looper.getMainLooper()).idleFor(60, java.util.concurrent.TimeUnit.MILLISECONDS)
        service.onKeyUp(KeyEvent.KEYCODE_PERIOD, KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_PERIOD))
        assertEquals("ب (", field.text.toString())
        assertEquals(listOf('('), alternates)
    }


    @Test
    fun emojiSearchHeldInSearchIsConsumed() {
        val picker = openEmojiPickerSearch()
        val modifier = modifierController()
        modifier.clearShiftState(resetPressedState = true)
        val meta = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
        service.onKeyDown(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SHIFT_LEFT, 10000L, 10000L, meta))
        pressKey(KeyEvent.KEYCODE_A, 10050L, meta)
        service.onKeyUp(KeyEvent.KEYCODE_SHIFT_LEFT, keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SHIFT_LEFT, 10000L, 10450L))
        assertEquals("A", searchText(picker))
        pressKey(KeyEvent.KEYCODE_B, 10500L)
        assertEquals("Ab", searchText(picker))
    }

    @Test
    fun emojiSearchSoftOneShotInSearchIsConsumed() {
        val picker = openEmojiPickerSearch()
        val modifier = modifierController()
        modifier.clearShiftState(resetPressedState = true)
        modifier.shiftOneShot = true
        pressKey(KeyEvent.KEYCODE_A, 10000L)
        assertEquals("A", searchText(picker))
        pressKey(KeyEvent.KEYCODE_B, 10100L)
        assertEquals("Ab", searchText(picker))
    }

    @Test
    fun emojiSearchOnUyghur_softOneShotTypesTheWholeMultiCharacterLetter() {
        useLayout("uyghur")
        val picker = openEmojiPickerSearch()
        val modifier = modifierController()
        modifier.clearShiftState(resetPressedState = true)
        modifier.shiftOneShot = true
        pressKey(KeyEvent.KEYCODE_L, 10000L)
        assertEquals("لا", searchText(picker))
        assertFalse(modifier.shiftOneShot)
        pressKey(KeyEvent.KEYCODE_L, 10100L)
        assertEquals("لال", searchText(picker))
    }

    @Test
    fun emojiSearchManualLatchSurvivesSearch() {
        val picker = openEmojiPickerSearch()
        val modifier = modifierController()
        modifier.clearShiftState(resetPressedState = true)
        modifier.capsLockEnabled = true
        pressKey(KeyEvent.KEYCODE_A,10000L)
        pressKey(KeyEvent.KEYCODE_B,10100L)
        assertTrue(modifier.capsLockEnabled)
    }

    private fun useCalculatorInput() {
        editorInfo.packageName = "com.google.android.calculator"
        editorInfo.inputType = EditorInfo.TYPE_NULL
        setField(service, "inputContextState", InputContextState.fromEditorInfo(editorInfo))
        modifierController().clearAltState(resetPressedState = true)
        modifierController().altTapLatches = false
        setField(service, "isInputViewActive", false)
        setField(service, "requestedInputViewShown", false)
        getField<AlternateCharacterManager>(service, "alternateCharacterManager")
            .addAltKeyMapping(KeyEvent.KEYCODE_W, "1")
    }

    @Test
    fun calculatorAltLockSendsRepeatedDigitsAndConsumesOriginalKeyUps() {
        useCalculatorInput()
        pressKey(KeyEvent.KEYCODE_ALT_LEFT, 10000L)
        pressKey(KeyEvent.KEYCODE_ALT_LEFT, 10100L)
        assertTrue(modifierController().altLatchActive)
        pressKey(KeyEvent.KEYCODE_W, 10200L)
        pressKey(KeyEvent.KEYCODE_W, 10300L)
        assertEquals(listOf(KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_1, KeyEvent.KEYCODE_1),
            recorder.sentKeyEvents.map { it.keyCode })
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP, KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP),
            recorder.sentKeyEvents.map { it.action })
        assertTrue(modifierController().altLatchActive)
        pressKey(KeyEvent.KEYCODE_ALT_LEFT, 10400L)
        assertFalse(modifierController().altLatchActive)
    }

    @Test
    fun calculatorHeldAltDigitsTakePriorityOverLauncherShortcuts() {
        useCalculatorInput()
        SettingsManager.setQuickLauncherAltShortcutsOutsideTextFields(service, true)
        val meta = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        service.onKeyDown(KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, 10000L, 10000L, meta))
        pressKey(KeyEvent.KEYCODE_W, 10100L, meta)
        service.onKeyUp(KeyEvent.KEYCODE_ALT_LEFT,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT, 10000L, 10200L))
        assertEquals(2, recorder.sentKeyEvents.size)
        assertTrue(recorder.sentKeyEvents.all { it.keyCode == KeyEvent.KEYCODE_1 && it.metaState == 0 })
        assertFalse(modifierController().altOneShot)
        assertFalse(modifierController().altPressed)
        assertEquals(null, shadowOf(service).nextStartedActivity)
    }

    @Test
    fun otherTypeNullAppsKeepTheirExistingAltRouting() {
        useCalculatorInput()
        editorInfo.packageName = "com.example.other"
        SettingsManager.setQuickLauncherAltShortcutsOutsideTextFields(service, false)
        pressKey(KeyEvent.KEYCODE_ALT_LEFT, 10000L)
        pressKey(KeyEvent.KEYCODE_ALT_LEFT, 10100L)
        pressKey(KeyEvent.KEYCODE_W, 10200L)
        assertTrue(recorder.sentKeyEvents.isEmpty())
        assertFalse(modifierController().altLatchActive)
    }

    @Test
    fun calculatorOperatorsUseTheSameMappingsWithHeldAndLockedAlt() {
        val mappings = linkedMapOf(
            KeyEvent.KEYCODE_A to ("*" to KeyEvent.KEYCODE_NUMPAD_MULTIPLY),
            KeyEvent.KEYCODE_G to ("/" to KeyEvent.KEYCODE_NUMPAD_DIVIDE),
            KeyEvent.KEYCODE_O to ("+" to KeyEvent.KEYCODE_NUMPAD_ADD),
            KeyEvent.KEYCODE_I to ("-" to KeyEvent.KEYCODE_NUMPAD_SUBTRACT),
            KeyEvent.KEYCODE_T to ("(" to KeyEvent.KEYCODE_NUMPAD_LEFT_PAREN),
            KeyEvent.KEYCODE_Y to (")" to KeyEvent.KEYCODE_NUMPAD_RIGHT_PAREN),
            KeyEvent.KEYCODE_M to ("." to KeyEvent.KEYCODE_PERIOD),
            KeyEvent.KEYCODE_N to ("," to KeyEvent.KEYCODE_NUMPAD_COMMA)
        )
        for (locked in listOf(false, true)) {
            useCalculatorInput()
            SettingsManager.setQuickLauncherAltShortcutsOutsideTextFields(service, true)
            val manager = getField<AlternateCharacterManager>(service, "alternateCharacterManager")
            mappings.forEach { (key, mapping) -> manager.addAltKeyMapping(key, mapping.first) }
            recorder.sentKeyEvents.clear()
            val meta = if (locked) 0 else KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            if (locked) {
                pressKey(KeyEvent.KEYCODE_ALT_LEFT, 20000L)
                pressKey(KeyEvent.KEYCODE_ALT_LEFT, 20100L)
            } else {
                service.onKeyDown(KeyEvent.KEYCODE_ALT_LEFT,
                    keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, 20000L, 20000L, meta))
            }
            mappings.keys.forEachIndexed { i, key ->
                val time = 20200L + i * 100
                assertTrue(service.onKeyDown(key, keyEvent(KeyEvent.ACTION_DOWN, key, time, time, meta)))
                // Firmware can report a different modifier state when the character key is released.
                assertTrue(service.onKeyUp(key, keyEvent(KeyEvent.ACTION_UP, key, time, time + 30, 0)))
            }
            val expected = mappings.values.flatMap { listOf(it.second, it.second) }
            assertEquals(expected, recorder.sentKeyEvents.map { it.keyCode })
            assertTrue(recorder.sentKeyEvents.all { it.metaState == 0 })
            assertEquals(0, recorder.commitAttempts)
            assertFalse(getField<Boolean>(service, "isInputViewActive"))
            assertFalse(getField<Boolean>(service, "requestedInputViewShown"))
            assertEquals(null, shadowOf(service).nextStartedActivity)
            if (!locked) {
                service.onKeyUp(KeyEvent.KEYCODE_ALT_LEFT,
                    keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT, 20000L, 21500L))
                assertFalse(modifierController().altOneShot)
            }
        }
    }

    @Test
    fun calculatorOneShotRepeatsTheResolvedCharacterUntilKeyUp() {
        useCalculatorInput()
        pressKey(KeyEvent.KEYCODE_ALT_LEFT, 30000L)
        service.onKeyDown(KeyEvent.KEYCODE_W,
            keyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W, 30100L, 30100L))
        assertFalse(modifierController().altOneShot)
        val repeat = KeyEvent(30100L, 30200L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_W, 1)
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_W, repeat))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_W,
            keyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_W, 30100L, 30300L)))
        assertEquals(List(4) { KeyEvent.KEYCODE_1 }, recorder.sentKeyEvents.map { it.keyCode })
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun disconnectBeforeShiftLongPressKeepsTheLetterAndAllowsTheSameKeyOnTheBuiltInKeyboard() {
        useLayout("qwerty")
        SettingsManager.setLongPressModifier(service, "shift")
        SettingsManager.setLongPressThreshold(service, 50L)
        val listener = getField<android.hardware.input.InputManager.InputDeviceListener>(service, "inputDeviceListener")
        val manager = getField<AlternateCharacterManager>(service, "alternateCharacterManager")
        val key = KeyEvent.KEYCODE_A
        try {
            ShadowConnectedInputDevices.devices = mapOf(
                42 to ShadowConnectedInputDevices.externalKeyboard(42, "External keyboard")
            )
            listener.onInputDeviceAdded(42)
            service.onKeyDown(key, clicksKey(key, KeyEvent.ACTION_DOWN, deviceId = 42))
            assertEquals("a", recorder.textBeforeCursor)
            assertTrue(manager.hasPendingPress(key))
            listener.onInputDeviceRemoved(43)
            assertTrue(manager.hasPendingPress(key))
            ShadowConnectedInputDevices.reset()
            listener.onInputDeviceRemoved(42)
            assertFalse(manager.hasPendingPress(key))
            shadowOf(android.os.Looper.getMainLooper()).idleFor(60, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals("a", recorder.textBeforeCursor)
            fun builtIn(action: Int, time: Long) =
                KeyEvent(3500L, time, action, key, 0, 0, 0, 0, 0, android.view.InputDevice.SOURCE_KEYBOARD)
            service.onKeyDown(key, builtIn(KeyEvent.ACTION_DOWN, 3500L))
            service.onKeyUp(key, builtIn(KeyEvent.ACTION_UP, 3530L))
            shadowOf(android.os.Looper.getMainLooper()).idleFor(60, java.util.concurrent.TimeUnit.MILLISECONDS)
            assertEquals("aa", recorder.textBeforeCursor)
            assertEquals(listOf("a", "a"), recorder.committedTexts)
            assertFalse(manager.hasPendingPress(key))
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    private fun closeGreekShortcodeWithTappedShift(): android.widget.EditText {
        configureSearchComposer()
        useLayout("greek")
        enableEmojiBar()
        val field = android.widget.EditText(RuntimeEnvironment.getApplication())
        val editor = checkNotNull(field.onCreateInputConnection(EditorInfo()))
        setField(service, "mInputConnection", editor)
        setField(service, "mStartedInputConnection", editor)
        editor.commitText(":smile", 1)
        tapShift(3000L)
        assertTrue(modifierController().shiftOneShot)
        assertFalse(modifierController().shiftPhysicallyPressed)
        pressKey(KeyEvent.KEYCODE_Q, 3100L)
        assertEquals(":smile:", field.text.toString())
        assertFalse(modifierController().shiftOneShot)
        return field
    }

    @Test
    fun greekShortcodeConsumesTappedShiftBeforePlainEnter() {
        val field = closeGreekShortcodeWithTappedShift()
        pressKey(KeyEvent.KEYCODE_ENTER, 3200L)
        assertEquals("😀", field.text.toString())
    }

    @Test
    fun greekShortcodeStillAllowsAnExplicitShiftEnter() {
        val field = closeGreekShortcodeWithTappedShift()
        getField<TextExpansionController>(service, "textExpansionController").refresh()
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        service.onKeyDown(shift, keyEvent(KeyEvent.ACTION_DOWN, shift, 4000L, 4000L))
        pressKey(KeyEvent.KEYCODE_ENTER, 4100L, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON)
        service.onKeyUp(shift, keyEvent(KeyEvent.ACTION_UP, shift, 4000L, 4200L))
        assertEquals(":smile:\n", field.text.toString())
    }

    @Test
    fun variationClickUsesTheActiveSubtypeAndRechecksTheBaseAtTheCursor() {
        SettingsManager.setKeyboardLayout(service, "qwerty")
        SettingsManager.setKeyboardLayoutAutoByLocale(service, true)
        service.onStartInput(editorInfo, false)
        switchSubtype("en_US:qwertz")
        assertEquals("qwerty", SettingsManager.getKeyboardLayout(service))
        val bar = getField<CandidatesBarController>(service, "candidatesBarController")
        val listener = checkNotNull(bar.onVariationSelectedListener)
        val field = android.widget.EditText(RuntimeEnvironment.getApplication())
        val editor = checkNotNull(field.onCreateInputConnection(EditorInfo()))
        editor.commitText("TS", 1)
        val state = getField<VariationStateController>(service, "variationStateController")
        val offered = state.refreshFromCursor(editor, shouldDisableVariations = false).variations
        assertTrue("ẞ" in offered)
        val click = VariationButtonHandler.createVariationClickListener("ẞ", editor, service, listener)
        click.onClick(field)
        assertEquals("Tẞ", field.text.toString())
        field.setText("Ts")
        field.setSelection(2)
        click.onClick(field)
        assertEquals("Ts", field.text.toString())
    }

    private open class RefuseFirstEdit(initial: String, val rejectFirst: Boolean) :
        rocks.pkb.plektra.core.suggestions.ReplacementEditor(RuntimeEnvironment.getApplication(), initial) {
        val attempts = mutableListOf<String>()

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            attempts.add(text.toString())
            if (rejectFirst && attempts.size == 1) return false
            return super.commitText(text, newCursorPosition)
        }
    }

    private fun attachBoundaryEditor(editor: RefuseFirstEdit) {
        inputConnection = editor
        setField(service, "mInputConnection", editor)
        setField(service, "mStartedInputConnection", editor)
        service.onStartInput(editorInfo, false)
        modifierController().clearShiftState(resetPressedState = true)
    }

    @Test
    fun webEmailAddressNeverBecomesAPersonalizedSentenceStarter() {
        useLayout("qwerty")
        SettingsManager.setExperimentalSuggestionsEnabled(service, true)
        SettingsManager.setSuggestionsPersonalizationEnabled(service, true)
        val controller = getField<rocks.pkb.plektra.core.suggestions.SuggestionController>(service, "suggestionController")
        val predictor = getField<rocks.pkb.plektra.core.suggestions.NextWordPredictor>(controller, "nextWordPredictor")
        for ((variation, word) in listOf(
            InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS to "mustername",
            InputType.TYPE_TEXT_VARIATION_NORMAL to "normalword"
        )) {
            editorInfo.inputType = InputType.TYPE_CLASS_TEXT or variation
            val editor = RefuseFirstEdit("", false)
            attachBoundaryEditor(editor)
            val state = getField<InputContextState>(service, "inputContextState")
            assertEquals(variation != 0, state.shouldDisablePersonalizedLearning)
            controller.onContextReset()
            controller.readInitialContext(editor)
            assertTrue(editor.commitText(word, 1))
            controller.onCharacterCommitted(word, editor)
            assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_PERIOD, null, editor, boundaryCharOverride = '.').committed)
            controller.flushNextWordLearningForTests()
            val locale = getField<java.util.Locale>(controller, "currentLocale")
            assertEquals(variation == 0, predictor.predictSentenceStart(locale).any { it.candidate == word })
            assertEquals("$word.", editor.text)
        }
    }

    @Test
    fun passwordWebEmailAndRawModeKeepHardwareAndSoftCommasLiteral() {
        useLayout("qwerty")
        SettingsManager.setCommaSpace(service, true)
        SettingsManager.setExperimentalSuggestionsEnabled(service, true)
        val bar = getField<CandidatesBarController>(service, "candidatesBarController")
        val oldLayout = LayoutMappingRepository.getLayout()
        try {
            val code = KeyEvent.KEYCODE_COMMA
            for ((index, variation) in listOf(InputType.TYPE_TEXT_VARIATION_PASSWORD,
                InputType.TYPE_TEXT_VARIATION_WEB_EMAIL_ADDRESS, InputType.TYPE_TEXT_VARIATION_NORMAL).withIndex()) {
                SettingsManager.setRawModeApp(service, editorInfo.packageName, variation == 0)
                editorInfo.inputType = InputType.TYPE_CLASS_TEXT or variation
                val editor = RefuseFirstEdit("ab", false)
                attachBoundaryEditor(editor)
                val state = getField<InputContextState>(service, "inputContextState")
                assertTrue(state.shouldDisableSuggestions)
                LayoutMappingRepository.setLayout(oldLayout + (code to
                    rocks.pkb.plektra.data.layout.LayoutMapping(",", ",")))
                pressKey(code, 7000L + index * 1000L)
                assertEquals("ab,", editor.text)
                assertTrue(editor.commitText("cd", 1))
                val snapshot = StatusBarController.StatusSnapshot(
                    capsLockEnabled = false, shiftPhysicallyPressed = false, shiftOneShot = false,
                    ctrlLatchActive = false, ctrlPhysicallyPressed = false, ctrlOneShot = false,
                    ctrlLatchFromNavMode = false, altLatchActive = false, altPhysicallyPressed = false,
                    altOneShot = false, symPage = 0, activeKeyboardLayoutName = "qwerty",
                    shouldDisableSuggestions = state.shouldDisableSuggestions,
                    shouldDisableAutoCorrect = state.shouldDisableAutoCorrect
                )
                assertTrue(bar.onSoftwareKeyboardTextInput!!.invoke(",", editor, snapshot))
                assertEquals("ab,cd,", editor.text)
            }
        } finally {
            LayoutMappingRepository.setLayout(oldLayout)
        }
    }

    @Test
    fun mappedCommaDoesNotRetryTheFirstRejectedCommit() {
        useLayout("qwerty")
        SettingsManager.setCommaSpace(service, true)
        SettingsManager.setExperimentalSuggestionsEnabled(service, true)
        val oldLayout = LayoutMappingRepository.getLayout()
        try {
            for (reject in listOf(true, false)) {
                val editor = RefuseFirstEdit("hello next", reject)
                attachBoundaryEditor(editor)
                val code = KeyEvent.KEYCODE_COMMA
                LayoutMappingRepository.setLayout(oldLayout + (code to
                    rocks.pkb.plektra.data.layout.LayoutMapping(",", ",")))
                pressKey(code, if (reject) 4000L else 5000L)
                assertEquals(listOf(", "), editor.attempts)
                assertEquals(if (reject) "hello next" else "hello next, ", editor.text)
            }
        } finally {
            LayoutMappingRepository.setLayout(oldLayout)
        }
    }

    @Test
    fun altCommaInANewRawFieldNeverConsumesASpaceFromThatField() {
        useLayout("qwerty")
        SettingsManager.setCommaSpace(service, true)
        SettingsManager.setAutoSpacePunctuation(service, ",")
        val first = RefuseFirstEdit("say hel", false)
        attachBoundaryEditor(first)
        assertTrue(rocks.pkb.plektra.inputmethod.suggestions.SuggestionButtonHandler.commitSuggestion(
            service, first, "hello", shouldDisableAutoCapitalize = true, autoSpaceAfterSuggestion = true
        ))
        assertEquals("say hello ", first.text)
        assertTrue(rocks.pkb.plektra.core.AutoSpaceTracker.isPending())

        SettingsManager.setRawModeApp(service, editorInfo.packageName, true)
        val raw = RefuseFirstEdit("ab ", false)
        attachBoundaryEditor(raw)
        assertFalse(rocks.pkb.plektra.core.AutoSpaceTracker.isPending())
        val key = KeyEvent.KEYCODE_N
        getField<AlternateCharacterManager>(service, "alternateCharacterManager").addAltKeyMapping(key, ",")
        val alt = KeyEvent.KEYCODE_ALT_LEFT
        val meta = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        service.onKeyDown(alt, keyEvent(KeyEvent.ACTION_DOWN, alt, 7000L, 7000L, meta))
        pressKey(key, 7040L, meta)
        service.onKeyUp(alt, keyEvent(KeyEvent.ACTION_UP, alt, 7000L, 7100L))
        assertEquals(listOf(","), raw.attempts)
        assertEquals("ab ,", raw.text)
        assertEquals("say hello ", first.text)
    }

    @Test
    fun altBoundarySchedulesSpaceOnlyAfterAnAcceptedReplacement() {
        checkAltBoundary(supportsRegion = true)
    }

    @Test
    fun altBoundaryPreservesPlainPunctuationWhenTheEditorCannotReplace() {
        checkAltBoundary(supportsRegion = false)
    }

    private fun checkAltBoundary(supportsRegion: Boolean) {
        useLayout("qwerty")
        SettingsManager.setSpaceAfterPunctuation(service, "!")
        SettingsManager.setAutoCapitalizeAfterPeriod(service, false)
        SettingsManager.setAutoCorrectEnabled(service, true)
        SettingsManager.setExperimentalSuggestionsEnabled(service, true)
        SettingsManager.setFrenchPunctuationSpacing(service, false)
        val languages = setOf("en", "de")
        languages.forEach { SettingsManager.saveCustomAutoCorrections(service, it, mapOf("didnt" to "didn't")) }
        SettingsManager.setAutoCorrectEnabledLanguages(service, languages)
        AutoCorrector.loadCorrections(service.assets, service)
        val manager = getField<AlternateCharacterManager>(service, "alternateCharacterManager")
        for (reject in listOf(true, false)) {
            val editor = object : RefuseFirstEdit("didnt", reject) {
                override fun setComposingRegion(start: Int, end: Int): Boolean =
                    supportsRegion && super.setComposingRegion(start, end)
            }
            attachBoundaryEditor(editor)
            val key = KeyEvent.KEYCODE_Z
            manager.addAltKeyMapping(key, "!")
            val start = if (reject) 6500L else 7500L
            val alt = KeyEvent.KEYCODE_ALT_LEFT
            val meta = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            service.onKeyDown(alt, keyEvent(KeyEvent.ACTION_DOWN, alt, start, start, meta))
            pressKey(key, start + 40L, meta)
            service.onKeyUp(alt, keyEvent(KeyEvent.ACTION_UP, alt, start, start + 100L))
            assertEquals(listOf(if (supportsRegion) "didn't!" else "!"), editor.attempts)
            pressKey(KeyEvent.KEYCODE_X, if (reject) 7000L else 8000L)
            val expected = when {
                reject -> "didntx"
                supportsRegion -> "didn't! x"
                else -> "didnt! x"
            }
            assertEquals(expected, editor.text)
        }
    }

    @Test
    fun declinedAdjacentMarkPreservesSpaceAfterAnAcceptedPeriod() {
        SettingsManager.setRawModeApp(service, "rocks.pkb.plektra.test", true)
        SettingsManager.setSpaceAfterPunctuation(service, ".")
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        val listener = checkNotNull(getField<CandidatesBarController>(service, "candidatesBarController")
            .onVariationSelectedListener)
        recorder.textBeforeCursor = "Test"
        val view = android.view.View(service)
        for (text in listOf(".", "!", "\"")) {
            recorder.commitResult = text != "!"
            VariationButtonHandler.createStaticVariationClickListener(text, inputConnection, service, listener).onClick(view)
        }
        assertEquals("Test. \"", recorder.textBeforeCursor)
        assertEquals(listOf(".", " ", "\""), recorder.committedTexts)
    }

    @Test
    fun declinedRawPeriodDoesNotInsertASpaceBeforeTheNextQuote() {
        SettingsManager.setRawModeApp(service, "rocks.pkb.plektra.test", true)
        SettingsManager.setSpaceAfterPunctuation(service, ".")
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        val listener = checkNotNull(getField<CandidatesBarController>(service, "candidatesBarController")
            .onVariationSelectedListener)
        recorder.textBeforeCursor = "Test"
        val view = android.view.View(service)
        recorder.commitResult = false
        VariationButtonHandler.createStaticVariationClickListener(".", inputConnection, service, listener).onClick(view)
        recorder.commitResult = true
        VariationButtonHandler.createStaticVariationClickListener("\"", inputConnection, service, listener).onClick(view)
        assertEquals("Test\"", recorder.textBeforeCursor)
        assertEquals(listOf("\""), recorder.committedTexts)
    }

    @Test
    fun rawMultilineStaticQuoteFollowsTheDeferredSpaceAfterAPeriod() {
        SettingsManager.setRawModeApp(service, "rocks.pkb.plektra.test", true)
        SettingsManager.setSpaceAfterPunctuation(service, ".")
        focusNewField(RecordingInputConnection(), InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE)
        assertTrue(getField<InputContextState>(service, "inputContextState").isAppRawMode)
        val listener = checkNotNull(getField<CandidatesBarController>(service, "candidatesBarController")
            .onVariationSelectedListener)
        recorder.textBeforeCursor = "Test"
        val view = android.view.View(service)
        for (text in listOf(".", "\"")) {
            VariationButtonHandler.createStaticVariationClickListener(
                text, inputConnection, service, listener
            ).onClick(view)
        }
        assertEquals(listOf(".", " ", "\""), recorder.committedTexts)
        assertEquals("Test. \"", recorder.textBeforeCursor)
    }

    @Test
    fun calculatorUnmappedAltDoesNotOpenShortcutAssignment() {
        useCalculatorInput()
        SettingsManager.setQuickLauncherAltShortcutsOutsideTextFields(service, true)
        getField<AlternateCharacterManager>(service, "alternateCharacterManager").removeAltKeyMapping(KeyEvent.KEYCODE_A)
        pressKey(KeyEvent.KEYCODE_ALT_LEFT, 30000L)
        pressKey(KeyEvent.KEYCODE_A, 30100L)
        assertEquals(null, shadowOf(service).nextStartedActivity)
    }

}
