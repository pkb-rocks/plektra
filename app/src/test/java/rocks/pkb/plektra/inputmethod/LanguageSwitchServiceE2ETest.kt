package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.os.Binder
import android.os.IBinder
import android.os.Looper
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.view.inputmethod.InputMethodInfo
import android.view.inputmethod.InputMethodManager
import android.view.inputmethod.InputMethodSubtype
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.InputContextState
import rocks.pkb.plektra.core.ModifierStateController
import rocks.pkb.plektra.inputmethod.subtype.AdditionalSubtypeUtils
import org.junit.Assert.*
import org.junit.Before
import org.junit.After
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowInputMethodManager
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [LanguageSwitchServiceE2ETest.LanguageImeShadow::class])
class LanguageSwitchServiceE2ETest {
    @Implements(InputMethodManager::class)
    class LanguageImeShadow : ShadowInputMethodManager() {
        companion object {
            var enabled = emptyList<InputMethodSubtype>()
            val switches = mutableListOf<InputMethodSubtype>()
            val explicitlyEnabled = mutableListOf<List<Int>>()
            val reads = mutableListOf<InputMethodSubtype?>()
            var autoApplySubtype = true
            var failSwitch = false
        }
        @Implementation protected override fun getCurrentInputMethodSubtype(): InputMethodSubtype? =
            super.getCurrentInputMethodSubtype().also { reads.add(it) }
        @Implementation protected fun getEnabledInputMethodSubtypeList(info: InputMethodInfo, implicit: Boolean): List<InputMethodSubtype> = enabled
        @Implementation protected fun setExplicitlyEnabledInputMethodSubtypes(id: String, hashes: IntArray) {
            explicitlyEnabled += hashes.toList()
        }
        @Implementation protected fun setInputMethodAndSubtype(token: IBinder, id: String, subtype: InputMethodSubtype) {
            if (failSwitch) throw SecurityException("simulated subtype switch failure")
            switches += subtype
            if (autoApplySubtype) {
                setCurrentInputMethodSubtype(subtype)
            }
        }
    }
    private lateinit var context: Context
    private lateinit var service: PhysicalKeyboardInputMethodService
    private lateinit var connection: InputConnection
    private lateinit var imm: InputMethodManager
    private lateinit var english: InputMethodSubtype
    private lateinit var german: InputMethodSubtype
    private lateinit var italian: InputMethodSubtype

    @Before fun setUp() {
        context = RuntimeEnvironment.getApplication()
        SettingsManager.getPreferences(context).edit().clear().commit()
        DeviceSpecific.clearTestOverrides()
        SettingsManager.setAltShiftLayoutSwitchEnabled(context, false)
        SettingsManager.setAltSpacePreviousLanguageEnabled(context, true)
        SettingsManager.setCtrlSpaceLayoutSwitchEnabled(context, true)
        SettingsManager.setToastOnLayoutSwitchEnabled(context, false)
        service = Robolectric.buildService(PhysicalKeyboardInputMethodService::class.java).create().get()
        connection = mock(InputConnection::class.java)
        `when`(connection.sendKeyEvent(any(KeyEvent::class.java))).thenReturn(true)
        val info = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT; packageName = "plektra.test" }
        field("mInputConnection", connection)
        field("mStartedInputConnection", connection)
        field("mInputEditorInfo", info)
        field("isInputViewActive", true)
        field("inputContextState", InputContextState.fromEditorInfo(info))
        service.window.window!!.attributes = service.window.window!!.attributes.apply { token = Binder() }
        imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        val shadow = shadowOf(imm)
        shadow.setInputMethodInfoList(listOf(InputMethodInfo(context.packageName, PhysicalKeyboardInputMethodService::class.java.name, "Plektra", null)))
        english = subtype("en_US", "qwerty")
        german = subtype("de_DE", "qwertz")
        italian = subtype("it_IT", "qwerty")
        LanguageImeShadow.enabled = listOf(english, german, italian)
        LanguageImeShadow.switches.clear()
        LanguageImeShadow.explicitlyEnabled.clear()
        LanguageImeShadow.autoApplySubtype = true
        LanguageImeShadow.failSwitch = false
        shadow.setCurrentInputMethodSubtype(english)
    }
    @Test fun oneHiddenStyleReadPerCycleListAndNextRequestSeesChanges() {
        var reads = 0
        val origin = SettingsManager.getPreferences(context)
        val counting = object : android.content.SharedPreferences by origin {
            override fun getString(key: String?, defValue: String?): String? {
                if (key == "hidden_system_input_styles") reads++
                return origin.getString(key, defValue)
            }
        }
        val host = object : android.content.ContextWrapper(context) {
            override fun getSharedPreferences(name: String?, mode: Int) = counting
        }
        val extra = subtype("en_CA", "qwerty", additional = true)
        val choices = listOf(english, german, italian, extra, german)
        SettingsManager.hideSystemInputStyle(context, "en_GB", "qwerty")
        assertEquals(listOf(german, italian, extra), SubtypeCycler.getCycleableSubtypes(host, context.assets, choices))
        assertEquals(1, reads)
        SettingsManager.showSystemInputStyle(context, "en_GB", "qwerty")
        assertEquals(listOf(english, german, italian, extra), SubtypeCycler.getCycleableSubtypes(host, context.assets, choices))
        assertEquals(2, reads)
    }

    @Test fun layoutChangeAndShortcutShareOneCursorRefresh() {
        service.onCreateInputView()
        service.onCreateCandidatesView()
        notifySubtypeChanged(english)
        var reads = 0
        `when`(connection.getTextBeforeCursor(1, 0)).thenAnswer { reads++; "a" }
        val layouts = listOf("qwertz", "qwerty", "qwerty")
        layouts.forEachIndexed { index, layout ->
            reads = 0
            tapCtrlSpace(2_000L + index * 50L)
            assertEquals(layout, getActiveLayoutName())
            assertEquals("Cursor reads on switch to $layout", 1, reads)
        }
    }

    @Test fun oneSubtypeReadPerSynchronousRender() {
        service.onCreateInputView()
        service.onCreateCandidatesView()
        val render = service.javaClass.getDeclaredMethod("updateStatusBarText").apply { isAccessible = true }
        render.invoke(service)
        for (next in listOf(english, german, english)) {
            shadowOf(imm).setCurrentInputMethodSubtype(next)
            LanguageImeShadow.reads.clear()
            field("lastRenderedStatusSnapshot", null)
            render.invoke(service)
            assertEquals(listOf(next), LanguageImeShadow.reads)
        }
    }
    @After fun tearDown() {
        LanguageImeShadow.reads.clear()
        LanguageImeShadow.autoApplySubtype = true
        LanguageImeShadow.failSwitch = false
        service.onDestroy()
        DeviceSpecific.clearTestOverrides()
    }
    private fun subtype(locale: String, layout: String, additional: Boolean = false) = InputMethodSubtype.InputMethodSubtypeBuilder()
        .setSubtypeLocale(locale).setSubtypeMode("keyboard")
        .setSubtypeExtraValue("KeyboardLayoutSet=$layout" + if (additional) ",isAdditionalSubtype" else "").build()
    private fun field(name: String, value: Any?) {
        var cls: Class<*>? = service.javaClass
        while (cls != null) {
            try { cls.getDeclaredField(name).apply { isAccessible = true }.set(service, value); return }
            catch (_: NoSuchFieldException) { cls = cls.superclass }
        }
        error(name)
    }
    private fun modifiers(): ModifierStateController = service.javaClass.getDeclaredField("modifierStateController")
        .apply { isAccessible = true }.get(service) as ModifierStateController
    private fun event(action: Int, key: Int, meta: Int = 0, repeat: Int = 0, deviceId: Int = 1, downTime: Long = 1000L, eventTime: Long = 1100L) =
        KeyEvent(downTime, eventTime, action, key, repeat, meta, deviceId, key)
    private fun altSpace(meta: Int = KeyEvent.META_ALT_ON) {
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, meta)))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, meta)))
        shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)
    }

    private fun withStandardKeyboard(test: () -> Unit) {
        ShadowConnectedInputDevices.fullKeyboardIds = setOf(17)
        ShadowConnectedInputDevices.devices = mapOf(17 to ShadowConnectedInputDevices.externalKeyboard(17))
        try {
            test()
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [LanguageImeShadow::class, ShadowConnectedInputDevices::class])
    fun switchingStyleOnOneKeyboardOverridesAnUnchangedGermanAndroidLayout() = withStandardKeyboard {
        val norwegian = subtype("nb_NO", "norwegian_multitap_qwerty", additional = true)
        LanguageImeShadow.enabled = listOf(english, german, norwegian)
        val edits = inOrder(connection)
        for ((style, expected) in listOf(german to "zü", norwegian to "yå", english to "y[")) {
            val space = KeyEvent.KEYCODE_SPACE
            assertTrue(service.onKeyDown(space, externalKey(space, 32, KeyEvent.META_CTRL_ON, scan = 57)))
            assertTrue(service.onKeyUp(space, externalKey(space, 0, action = KeyEvent.ACTION_UP, scan = 57)))
            assertEquals(style, imm.currentInputMethodSubtype)
            // Robolectric's input manager records the switch but does not deliver the IME callback.
            service.javaClass.getDeclaredMethod("onCurrentInputMethodSubtypeChanged", InputMethodSubtype::class.java)
                .apply { isAccessible = true }.invoke(service, style)
            for ((index, scan) in listOf(21, 26).withIndex()) {
                val key = if (index == 0) KeyEvent.KEYCODE_Z else KeyEvent.KEYCODE_LEFT_BRACKET
                assertTrue(service.onKeyDown(key, externalKey(key, "zü"[index].code, scan = scan)))
                assertTrue(service.onKeyUp(key, externalKey(key, 0, action = KeyEvent.ACTION_UP, scan = scan)))
                edits.verify(connection).commitText(expected[index].toString(), 1)
            }
            shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)
        }
    }

    @Test
    @Config(shadows = [LanguageImeShadow::class, ShadowConnectedInputDevices::class])
    fun externalKeyboardCyclesBothWaysWithoutTypingOrRepeating() = withStandardKeyboard {
        val space = KeyEvent.KEYCODE_SPACE
        assertTrue(service.onKeyDown(space, externalKey(space, 32, KeyEvent.META_CTRL_ON)))
        assertEquals(german, imm.currentInputMethodSubtype)
        shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)
        val repeat = KeyEvent.changeTimeRepeat(externalKey(space, 32), 400L, 1)
        assertTrue(service.onKeyDown(space, repeat))
        assertTrue(service.onKeyUp(space, externalKey(space, 0, action = KeyEvent.ACTION_UP)))
        assertTrue(service.onKeyDown(space, externalKey(space, 32, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON)))
        assertTrue(service.onKeyUp(space, externalKey(space, 0, action = KeyEvent.ACTION_UP)))
        assertEquals(listOf(german, english), LanguageImeShadow.switches)
        verify(connection, never()).commitText(any(CharSequence::class.java), anyInt())
    }

    @Test
    @Config(shadows = [LanguageImeShadow::class, ShadowConnectedInputDevices::class])
    fun externalKeyboardHonorsOptionalShortcutsAndReservesRightAltForAltGr() = withStandardKeyboard {
        val alt = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
        val altGr = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        val enter = KeyEvent.KEYCODE_ENTER
        val shift = KeyEvent.KEYCODE_SHIFT_LEFT
        SettingsManager.setAltEnterLayoutSwitchEnabled(context, false)
        service.onKeyDown(enter, externalKey(enter, 10, alt))
        service.onKeyUp(enter, externalKey(enter, 0, action = KeyEvent.ACTION_UP))
        SettingsManager.setAltShiftLayoutSwitchEnabled(context, true)
        SettingsManager.setAltEnterLayoutSwitchEnabled(context, true)
        service.onKeyDown(shift, externalKey(shift, 0, altGr or KeyEvent.META_SHIFT_ON))
        service.onKeyDown(KeyEvent.KEYCODE_ALT_RIGHT, externalKey(KeyEvent.KEYCODE_ALT_RIGHT, 0, KeyEvent.META_SHIFT_ON))
        service.onKeyDown(KeyEvent.KEYCODE_Q, externalKey(KeyEvent.KEYCODE_Q, '@'.code, altGr))
        assertTrue(LanguageImeShadow.switches.isEmpty())
        verify(connection).commitText("@", 1)
        assertTrue(service.onKeyDown(enter, externalKey(enter, 10, alt)))
        assertTrue(service.onKeyUp(enter, externalKey(enter, 0, action = KeyEvent.ACTION_UP)))
        shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)
        assertTrue(service.onKeyDown(shift, externalKey(shift, 0, alt or KeyEvent.META_SHIFT_ON)))
        assertTrue(service.onKeyUp(shift, externalKey(shift, 0, action = KeyEvent.ACTION_UP)))
        assertEquals(listOf(german, italian), LanguageImeShadow.switches)
    }

    @Test
    @Config(shadows = [LanguageImeShadow::class, ShadowConnectedInputDevices::class])
    fun externalKeyboardLeavesAltGrSpaceAndDisabledShortcutsAlone() = withStandardKeyboard {
        val space = KeyEvent.KEYCODE_SPACE
        val altGr = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON
        service.onKeyDown(space, externalKey(space, 0xa0, altGr))
        service.onKeyUp(space, externalKey(space, 0, action = KeyEvent.ACTION_UP))
        verify(connection).commitText("\u00a0", 1)
        SettingsManager.setCtrlSpaceLayoutSwitchEnabled(context, false)
        service.onKeyDown(space, externalKey(space, 32, KeyEvent.META_CTRL_ON))
        service.onKeyUp(space, externalKey(space, 0, action = KeyEvent.ACTION_UP))
        SettingsManager.setAltSpacePreviousLanguageEnabled(context, false)
        service.onKeyDown(space, externalKey(space, 0, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON))
        service.onKeyUp(space, externalKey(space, 0, action = KeyEvent.ACTION_UP))
        assertTrue(LanguageImeShadow.switches.isEmpty())
    }

    @Test fun altSpaceCyclesBackwardsWrapsAndDoesNotInsertSpace() {
        altSpace()
        assertEquals(italian, imm.currentInputMethodSubtype)
        altSpace()
        assertEquals(german, imm.currentInputMethodSubtype)
        assertEquals(listOf(italian, german), LanguageImeShadow.switches)
        verify(connection, never()).commitText(any(CharSequence::class.java), anyInt())
        verify(connection, never()).sendKeyEvent(any(KeyEvent::class.java))
    }
    @Test fun repeatsAndReleaseAfterAltReleaseDoNotSwitchTwiceOrLeakToEditor() {
        service.onKeyDown(KeyEvent.KEYCODE_ALT_LEFT, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT))
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON)))
        service.onKeyUp(KeyEvent.KEYCODE_ALT_LEFT, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT))
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, repeat = 1)))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE)))
        assertEquals(listOf(italian), LanguageImeShadow.switches)
        assertFalse(modifiers().altOneShot)
        verify(connection, never()).commitText(any(CharSequence::class.java), anyInt())
    }
    @Test fun altSpaceMarksNonModifierInteractionSoNextAltTapDoesNotDoubleLatch() {
        service.onKeyDown(KeyEvent.KEYCODE_ALT_LEFT, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT))
        service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON))
        service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON))
        service.onKeyUp(KeyEvent.KEYCODE_ALT_LEFT, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT))
        service.onKeyDown(KeyEvent.KEYCODE_ALT_LEFT, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT))
        assertFalse(modifiers().altLatchActive)
    }

    @Test fun autoShiftDoesNotChangeDirection() {
        modifiers().shiftOneShot = true
        altSpace(KeyEvent.META_ALT_ON or KeyEvent.META_SHIFT_ON)
        assertEquals(italian, imm.currentInputMethodSubtype)
    }
    @Test fun ctrlSpaceKeepsForwardDirectionEvenWithAutoShiftAndConsumesRepeats() {
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE,
            KeyEvent.META_CTRL_ON or KeyEvent.META_SHIFT_ON)))
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, repeat = 1)))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE)))
        assertEquals(listOf(german), LanguageImeShadow.switches)
        verify(connection, never()).commitText(any(CharSequence::class.java), anyInt())
    }
    @Test fun hiddenRegionalSystemLanguageAndDuplicateDisappearFromBothDirectionsAndAvailableList() {
        SettingsManager.hideSystemInputStyle(context, "en_GB", "qwerty")
        val duplicate = subtype("en_GB", "qwerty", additional = true)
        LanguageImeShadow.enabled = listOf(english, duplicate, german, italian)
        assertEquals(listOf(german, italian), SubtypeCycler.getAvailableSubtypes(service, service.javaClass))
        shadowOf(imm).setCurrentInputMethodSubtype(german)
        altSpace()
        assertEquals(italian, imm.currentInputMethodSubtype)
        assertTrue(SubtypeCycler.cycleToNextSubtype(service, service.javaClass, service.assets, false))
        assertEquals(german, imm.currentInputMethodSubtype)
        assertFalse(AdditionalSubtypeUtils.shouldKeepSubtype(context, context.assets, english, setOf("en_GB"), setOf("en")))
        assertFalse(AdditionalSubtypeUtils.shouldKeepSubtype(context, context.assets, duplicate, setOf("en_GB"), setOf("en")))
        assertTrue(AdditionalSubtypeUtils.createAdditionalSubtypesArray("en_GB:qwerty", context.assets, context).isEmpty())
        SettingsManager.showSystemInputStyle(context, "en_GB", "qwerty")
        assertTrue(SubtypeCycler.getAvailableSubtypes(service, service.javaClass).contains(english))
    }
    @Test
    @Config(sdk = [34])
    fun hidingSystemLanguageUpdatesAndroidPickerRegistrationWhileImeIsRunning() {
        val visibleGerman = subtype("de_DE", "qwertz", additional = true)
        val visibleItalian = subtype("it_IT", "qwerty", additional = true)
        val info = imm.inputMethodList.single()
        val arrayClass = Class.forName("android.view.inputmethod.InputMethodSubtypeArray")
        val subtypeArray = arrayClass.getConstructor(List::class.java)
            .newInstance(listOf(english, visibleGerman, visibleItalian))
        info.javaClass.getDeclaredField("mSubtypes").apply { isAccessible = true }.set(info, subtypeArray)
        LanguageImeShadow.enabled = listOf(english, visibleGerman, visibleItalian)
        SettingsManager.hideSystemInputStyle(context, "en_GB", "qwerty")
        shadowOf(Looper.getMainLooper()).idleFor(600, TimeUnit.MILLISECONDS)
        assertTrue(LanguageImeShadow.explicitlyEnabled.isNotEmpty())
        assertEquals(setOf(visibleGerman.hashCode(), visibleItalian.hashCode()),
            LanguageImeShadow.explicitlyEnabled.last().toSet())
        assertFalse(LanguageImeShadow.explicitlyEnabled.last().contains(english.hashCode()))
    }

    @Test fun quickLauncherAndLanguageShortcutAreMutuallyExclusiveInBothDirections() {
        SettingsManager.setQuickLauncherAltSpaceInTextFields(context, true)
        assertFalse(SettingsManager.isAltSpacePreviousLanguageEnabled(context))
        assertTrue(SettingsManager.getQuickLauncherAltSpaceInTextFields(context))
        service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON))
        assertTrue(LanguageImeShadow.switches.isEmpty())
        SettingsManager.setAltSpacePreviousLanguageEnabled(context, true)
        assertFalse(SettingsManager.getQuickLauncherAltSpaceInTextFields(context))
        altSpace()
        assertEquals(listOf(italian), LanguageImeShadow.switches)
    }
    @Test fun enablingLauncherAltSpaceRoutesToLauncherAndEnablingLanguageRoutesBackToCycler() {
        SettingsManager.setQuickLauncherShortcut(context, KeyEvent.KEYCODE_SPACE)
        SettingsManager.setQuickLauncherAltShortcutsOutsideTextFields(context, true)
        SettingsManager.setQuickLauncherAltSpaceInTextFields(context, true)
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.META_ALT_ON)))
        assertTrue(LanguageImeShadow.switches.isEmpty())
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        SettingsManager.setAltSpacePreviousLanguageEnabled(context, true)
        altSpace()
        assertEquals(listOf(italian), LanguageImeShadow.switches)
        assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
    }
    @Test fun disabledSoftwareReverseOptionKeepsForwardCycle() {
        SettingsManager.setCtrlLanguagePreviousEnabled(context, false)
        modifiers().ctrlOneShot = true
        val controller = service.javaClass.getDeclaredField("candidatesBarController").apply { isAccessible = true }
            .get(service) as CandidatesBarController
        controller.onLanguageSwitchRequested!!.invoke()
        assertEquals(german, imm.currentInputMethodSubtype)
    }

    @Test fun reverseLanguageShortcutPreservesOtherAssignedAltShortcuts() {
        SettingsManager.setQuickLauncherAltShortcutsOutsideTextFields(context, true)
        SettingsManager.setQuickLauncherAltShortcutsInTextFields(context, true)
        SettingsManager.setQuickLauncherShortcut(context, KeyEvent.KEYCODE_A)
        SettingsManager.setAltSpacePreviousLanguageEnabled(context, true)
        assertTrue(SettingsManager.getQuickLauncherAltShortcutsInTextFields(context))
        assertFalse(SettingsManager.getQuickLauncherAltSpaceInTextFields(context))
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_A, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, KeyEvent.META_ALT_ON)))
        assertNotNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
        assertTrue(LanguageImeShadow.switches.isEmpty())
    }
    @Test fun missingVisibleLanguagesConsumesChordWithoutEditorInput() {
        LanguageImeShadow.enabled = emptyList()
        altSpace()
        assertTrue(LanguageImeShadow.switches.isEmpty())
        verify(connection, never()).commitText(any(CharSequence::class.java), anyInt())
        verify(connection, never()).sendKeyEvent(any(KeyEvent::class.java))
    }

    @Test fun unrelatedCtrlAltAndMetaChordsDoNotSwitchLanguage() {
        listOf(KeyEvent.META_ALT_ON or KeyEvent.META_CTRL_ON, KeyEvent.META_ALT_ON or KeyEvent.META_META_ON, KeyEvent.META_ALT_ON or KeyEvent.META_SYM_ON).forEach { meta ->
            service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, meta))
            service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, meta))
        }
        assertTrue(LanguageImeShadow.switches.isEmpty())
    }
    @Test fun softwareLanguageCallbackWithCtrlUsesSameFilteredReverseCycle() {
        SettingsManager.hideSystemInputStyle(context, "en_US", "qwerty")
        shadowOf(imm).setCurrentInputMethodSubtype(german)
        modifiers().ctrlOneShot = true
        val controller = service.javaClass.getDeclaredField("candidatesBarController").apply { isAccessible = true }
            .get(service) as CandidatesBarController
        controller.onLanguageSwitchRequested!!.invoke()
        assertEquals(italian, imm.currentInputMethodSubtype)
        assertFalse(modifiers().ctrlOneShot)
    }

    @Test
    @Config(shadows = [LanguageImeShadow::class, ShadowConnectedInputDevices::class])
    fun rapidCtrlSpaceOnExternalKeyboardCountsEachPressExactlyOnce() = withStandardKeyboard {
        val space = KeyEvent.KEYCODE_SPACE
        LanguageImeShadow.enabled = listOf(english, german)
        repeat(2) {
            assertTrue(service.onKeyDown(space, externalKey(space, 32, KeyEvent.META_CTRL_ON, scan = 57)))
            assertTrue(service.onKeyUp(space, externalKey(space, 0, action = KeyEvent.ACTION_UP, scan = 57)))
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
        }
        assertEquals(listOf(german, english), LanguageImeShadow.switches)
        verify(connection, never()).commitText(any(CharSequence::class.java), anyInt())
    }

    @Test fun rapidReverseAndForwardSwitchesAcrossFiveSubtypesWithoutCooldownDropNoClicks() {
        val french = subtype("fr_FR", "azerty", additional = true)
        val spanish = subtype("es_ES", "qwerty", additional = true)
        LanguageImeShadow.enabled = listOf(english, german, italian, french, spanish)
        shadowOf(imm).setCurrentInputMethodSubtype(english)

        // Five rapid reverse switches (50 ms apart, no 350 ms wait) must each switch once.
        var t = 2000L
        repeat(5) {
            tapSpace(t, KeyEvent.META_ALT_ON)
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            t += 50L
        }
        assertEquals(listOf(spanish, french, italian, german, english), LanguageImeShadow.switches)

        // Five rapid forward switches (50 ms apart) must each switch once.
        LanguageImeShadow.switches.clear()
        repeat(5) {
            tapSpace(t, KeyEvent.META_CTRL_ON)
            shadowOf(Looper.getMainLooper()).idleFor(50, TimeUnit.MILLISECONDS)
            t += 50L
        }
        assertEquals(listOf(german, italian, french, spanish, english), LanguageImeShadow.switches)
        verify(connection, never()).commitText(any(CharSequence::class.java), anyInt())
    }

    @Test fun heldAltSupportsMultipleSpaceTapsWithoutMetaAltOnAndCleansUpOnRelease() {
        val french = subtype("fr_FR", "azerty", additional = true)
        val spanish = subtype("es_ES", "qwerty", additional = true)
        LanguageImeShadow.enabled = listOf(english, german, italian, french, spanish)
        shadowOf(imm).setCurrentInputMethodSubtype(english)

        // Hold Alt physically once, then tap Space 3 times even without META_ALT_ON on subsequent taps.
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_ALT_LEFT, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, downTime = 3000L, eventTime = 3000L)))
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, meta = 0, downTime = 3030L, eventTime = 3030L)))
        // Repeat while held must not switch again.
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, meta = 0, repeat = 1, downTime = 3030L, eventTime = 3050L)))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, meta = 0, downTime = 3030L, eventTime = 3060L)))

        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, meta = 0, downTime = 3100L, eventTime = 3100L)))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, meta = 0, downTime = 3100L, eventTime = 3120L)))

        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, meta = 0, downTime = 3160L, eventTime = 3160L)))
        // Release Alt before releasing Space (other release order).
        service.onKeyUp(KeyEvent.KEYCODE_ALT_LEFT, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT, downTime = 3000L, eventTime = 3180L))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, meta = 0, downTime = 3160L, eventTime = 3200L)))

        assertEquals(listOf(spanish, french, italian), LanguageImeShadow.switches)
        assertFalse(modifiers().altPressed)
        assertFalse(modifiers().altPhysicallyPressed)
        assertFalse(modifiers().altOneShot)
        assertFalse(modifiers().altLatchActive)
        verify(connection, never()).commitText(any(CharSequence::class.java), anyInt())
    }

    @Test fun delayedSubtypeVisibilityAndStaleCallbacksDoNotDuplicateOrRevertSwitches() {
        val french = subtype("fr_FR", "azerty", additional = true)
        val spanish = subtype("es_ES", "qwerty", additional = true)
        LanguageImeShadow.enabled = listOf(english, german, italian, french, spanish)
        LanguageImeShadow.autoApplySubtype = false
        shadowOf(imm).setCurrentInputMethodSubtype(english)

        // Trigger 3 rapid forward switches before Android updates currentInputMethodSubtype.
        repeat(3) { i ->
            val t = 4000L + i * 40L
            tapSpace(t, KeyEvent.META_CTRL_ON)
        }
        assertEquals(listOf(german, italian, french), LanguageImeShadow.switches)
        assertEquals("azerty", SettingsManager.getKeyboardLayout(context))

        // Stale intermediate callback for German arrives late -> must NOT revert layout from azerty to qwertz.
        shadowOf(imm).setCurrentInputMethodSubtype(german)
        notifySubtypeChanged(german)
        assertEquals("azerty", SettingsManager.getKeyboardLayout(context))
        assertEquals("azerty", getActiveLayoutName())

        // Final expected callback for French arrives -> clears pending state and keeps azerty.
        shadowOf(imm).setCurrentInputMethodSubtype(french)
        notifySubtypeChanged(french)
        assertEquals("azerty", getActiveLayoutName())

        // External switch (e.g. from IME picker) to German must be honored normally.
        shadowOf(imm).setCurrentInputMethodSubtype(german)
        notifySubtypeChanged(german)
        assertEquals("qwertz", getActiveLayoutName())
    }

    private fun tapCtrlSpace(time: Long) = tapSpace(time, KeyEvent.META_CTRL_ON)

    private fun tapSpace(time: Long, meta: Int) {
        val space = KeyEvent.KEYCODE_SPACE
        assertTrue(service.onKeyDown(space, event(KeyEvent.ACTION_DOWN, space, meta,
            downTime = time, eventTime = time)))
        assertTrue(service.onKeyUp(space, event(KeyEvent.ACTION_UP, space, meta,
            downTime = time, eventTime = time + 10)))
    }

    @Test fun revisitingTheSameTargetDoesNotLetIntermediateCallbacksRollBackTheLayout() {
        LanguageImeShadow.enabled = listOf(english, german)
        repeat(3) { tapCtrlSpace(4000L + it * 40L) }
        assertEquals(listOf(german, english, german), LanguageImeShadow.switches)
        for (callback in LanguageImeShadow.switches.toList()) {
            notifySubtypeChanged(callback)
            assertEquals("qwertz", getActiveLayoutName())
            assertEquals("qwertz", SettingsManager.getKeyboardLayout(context))
        }
    }

    @Test fun delayedSystemStepsThroughRepeatedTargetsWithoutEatingTheNextTap() {
        LanguageImeShadow.enabled = listOf(english, german)
        LanguageImeShadow.autoApplySubtype = false
        repeat(3) { tapCtrlSpace(4000L + it * 40L) }
        assertEquals(listOf(german, english, german), LanguageImeShadow.switches)

        // The system is still applying the first two requests. Its live value
        // changes along with each callback, unlike a delayed callback alone.
        for (step in listOf(german, english)) {
            shadowOf(imm).setCurrentInputMethodSubtype(step)
            notifySubtypeChanged(step)
            assertEquals("qwertz", getActiveLayoutName())
        }
        tapCtrlSpace(4120L)
        assertEquals(listOf(german, english, german, english), LanguageImeShadow.switches)
        for (step in listOf(german, english)) {
            shadowOf(imm).setCurrentInputMethodSubtype(step)
            notifySubtypeChanged(step)
            assertEquals("qwerty", getActiveLayoutName())
        }
    }

    @Test fun coalescedRepeatedTargetAppliesItsDictionaryOnceWithoutWaitingForTimeout() {
        val applied = mutableListOf<InputMethodSubtype>()
        var live = english
        val sequence = SubtypeCycler.Sequence(android.os.Handler(Looper.getMainLooper()), { live }, { applied += it })
        sequence.requested(english, german, live)
        sequence.requested(german, english, live)
        sequence.requested(english, german, live)
        live = german
        sequence.onChanged(german)
        assertEquals(listOf(german), applied)
        shadowOf(Looper.getMainLooper()).idleFor(2001, TimeUnit.MILLISECONDS)
        assertEquals(listOf(german), applied)
    }

    @Test fun pickerAfterCoalescedCycleTakesPrecedenceOverRemainingSteps() {
        LanguageImeShadow.enabled = listOf(english, german)
        LanguageImeShadow.autoApplySubtype = false
        repeat(3) { tapCtrlSpace(4000L + it * 40L) }
        shadowOf(imm).setCurrentInputMethodSubtype(german)
        notifySubtypeChanged(german)
        assertEquals("qwertz", getActiveLayoutName())
        ImeSwitcher.openForTests = {
            shadowOf(imm).setCurrentInputMethodSubtype(english)
            notifySubtypeChanged(english)
        }
        try {
            ImeSwitcher.open(android.content.ContextWrapper(service))
        } finally {
            ImeSwitcher.openForTests = null
        }
        assertEquals("qwerty", getActiveLayoutName())
        tapCtrlSpace(4130L)
        assertEquals(listOf(german, english, german, german), LanguageImeShadow.switches)
    }

    @Test fun cancellingPickerStillReconcilesARequestWithoutACallback() {
        val applied = mutableListOf<InputMethodSubtype>()
        var live = english
        val sequence = SubtypeCycler.Sequence(android.os.Handler(Looper.getMainLooper()), { live }, { applied += it })
        sequence.requested(english, german)
        sequence.onPickerOpening()
        live = german
        shadowOf(Looper.getMainLooper()).idleFor(2001, TimeUnit.MILLISECONDS)
        assertEquals(listOf(german), applied)
    }

    @Test fun pickerCanReturnToStartingLanguageBeforePendingSwitchIsConfirmed() {
        tapCtrlSpace(4000L)
        assertEquals("qwertz", getActiveLayoutName())
        shadowOf(imm).setCurrentInputMethodSubtype(english)
        notifySubtypeChanged(english)
        assertEquals("qwerty", getActiveLayoutName())
        notifySubtypeChanged(german)
        assertEquals("qwerty", getActiveLayoutName())
        tapCtrlSpace(4080L)
        assertEquals(listOf(german, german), LanguageImeShadow.switches)
    }

    @Test fun pickerCanReturnToTheOriginAfterAFullCycle() {
        LanguageImeShadow.enabled = listOf(english, german)
        repeat(3) { tapCtrlSpace(4000L + it * 40L) }
        assertEquals("qwertz", getActiveLayoutName())
        shadowOf(imm).setCurrentInputMethodSubtype(english)
        notifySubtypeChanged(english)
        assertEquals("qwerty", getActiveLayoutName())
    }

    @Test fun pickerCanSelectAnAlreadyConfirmedStepBeforeTheFinalCallback() {
        tapCtrlSpace(4000L)
        tapCtrlSpace(4050L)
        assertEquals(italian, imm.currentInputMethodSubtype)
        shadowOf(imm).setCurrentInputMethodSubtype(german)
        notifySubtypeChanged(german)
        assertEquals("qwertz", getActiveLayoutName())
    }

    @Test fun lateAcknowledgementOfThePreviousLiveLanguagePreservesTheNextRequest() {
        val applied = mutableListOf<InputMethodSubtype>()
        var live = english
        val sequence = SubtypeCycler.Sequence(android.os.Handler(Looper.getMainLooper()), { live }, { applied += it })
        val enabled = listOf(english, german, italian)
        sequence.requested(english, german)
        live = german
        assertEquals(german, sequence.current(live, enabled))
        sequence.requested(german, italian)
        sequence.onChanged(german)
        assertEquals(italian, sequence.current(live, enabled))
        assertTrue(applied.isEmpty())
        live = italian
        sequence.onChanged(italian)
        assertEquals(listOf(italian), applied)
    }

    @Test fun reversingOntoAnIntermediateLiveLanguageStillAppliesItsDictionary() {
        val applied = mutableListOf<InputMethodSubtype>()
        var live = english
        val sequence = SubtypeCycler.Sequence(android.os.Handler(Looper.getMainLooper()), { live }, { applied += it })
        sequence.requested(english, german)
        sequence.requested(german, italian)
        live = german
        sequence.onChanged(german)
        assertTrue(applied.isEmpty())
        sequence.requested(italian, german)
        shadowOf(Looper.getMainLooper()).idleFor(2001, TimeUnit.MILLISECONDS)
        assertEquals(listOf(german), applied)
    }

    @Test fun unresolvedIntermediateCallbackEventuallyFollowsThePickerWithoutAnotherKey() {
        LanguageImeShadow.autoApplySubtype = false
        tapCtrlSpace(4000L)
        tapCtrlSpace(4050L)
        shadowOf(imm).setCurrentInputMethodSubtype(german)
        notifySubtypeChanged(german)
        assertEquals("qwerty", getActiveLayoutName())
        val manualLayout = SettingsManager.getKeyboardLayout(context)
        shadowOf(Looper.getMainLooper()).idleFor(2001, TimeUnit.MILLISECONDS)
        assertEquals("qwertz", getActiveLayoutName())
        assertEquals("y", rocks.pkb.plektra.data.layout.LayoutMappingRepository
            .getCharacterStringWithModifiers(KeyEvent.KEYCODE_Z, false, false, false))
        // System picker changes the active subtype, not the manual layout preference.
        assertEquals(manualLayout, SettingsManager.getKeyboardLayout(context))
    }

    @Test fun pickerCallbackBeforeSystemUpdateEventuallyAppliesTheNewLanguage() {
        val applied = mutableListOf<InputMethodSubtype>()
        var live = english
        val sequence = SubtypeCycler.Sequence(android.os.Handler(Looper.getMainLooper()), { live }, { applied += it })
        sequence.requested(english, german)
        live = german
        sequence.onChanged(german)
        shadowOf(Looper.getMainLooper()).idleFor(2001, TimeUnit.MILLISECONDS)
        sequence.onChanged(italian)
        assertEquals(listOf(german), applied)
        live = italian
        shadowOf(Looper.getMainLooper()).idleFor(2001, TimeUnit.MILLISECONDS)
        assertEquals(listOf(german, italian), applied)
    }

    @Test fun lateCallbackCannotRollBackTheConfirmedLayoutAfterTimeout() {
        tapCtrlSpace(4000L)
        tapCtrlSpace(4050L)
        shadowOf(Looper.getMainLooper()).idleFor(2001, TimeUnit.MILLISECONDS)
        assertEquals(italian, imm.currentInputMethodSubtype)
        notifySubtypeChanged(german)
        assertEquals("qwerty", getActiveLayoutName())
    }

    private fun getActiveLayoutName(): String = service.javaClass.getDeclaredField("activeKeyboardLayoutName")
        .apply { isAccessible = true }.get(service) as String

    private fun notifySubtypeChanged(subtype: InputMethodSubtype) {
        service.javaClass.getDeclaredMethod("onCurrentInputMethodSubtypeChanged", InputMethodSubtype::class.java)
            .apply { isAccessible = true }.invoke(service, subtype)
    }

    @Test fun subtypeSwitchLoadsLayoutOnceAndImmediatelyTypesTargetLayoutLetter() {
        LanguageImeShadow.enabled = listOf(english, german, italian)
        shadowOf(imm).setCurrentInputMethodSubtype(english)
        notifySubtypeChanged(english)
        val revBefore = rocks.pkb.plektra.data.layout.LayoutMappingRepository.layoutRevision

        // Switch EN (qwerty) -> DE (qwertz): preference listener + subtype callback must load qwertz only once.
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON)))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON)))
        notifySubtypeChanged(german)
        assertEquals("qwertz", getActiveLayoutName())
        assertEquals(revBefore + 1L, rocks.pkb.plektra.data.layout.LayoutMappingRepository.layoutRevision)
        assertEquals("y", rocks.pkb.plektra.data.layout.LayoutMappingRepository.getCharacterStringWithModifiers(KeyEvent.KEYCODE_Z, false, false, false))

        // Switch DE (qwertz) -> IT (qwerty) -> EN (qwerty): EN shares qwerty, so no redundant layout reload on IT->EN.
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON)))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON)))
        notifySubtypeChanged(italian)
        val revOnItalian = rocks.pkb.plektra.data.layout.LayoutMappingRepository.layoutRevision
        assertEquals(revBefore + 2L, revOnItalian)
        assertEquals("z", rocks.pkb.plektra.data.layout.LayoutMappingRepository.getCharacterStringWithModifiers(KeyEvent.KEYCODE_Z, false, false, false))

        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON)))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON)))
        notifySubtypeChanged(english)
        assertEquals(revOnItalian, rocks.pkb.plektra.data.layout.LayoutMappingRepository.layoutRevision)
    }

    @Test fun failedSubtypeSwitchDoesNotAdvancePendingStateOrCorruptNextSwitch() {
        LanguageImeShadow.enabled = listOf(english, german, italian)
        LanguageImeShadow.autoApplySubtype = false
        shadowOf(imm).setCurrentInputMethodSubtype(english)

        LanguageImeShadow.failSwitch = true
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON)))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON)))
        assertTrue(LanguageImeShadow.switches.isEmpty())

        LanguageImeShadow.failSwitch = false
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON)))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_SPACE, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_SPACE, KeyEvent.META_CTRL_ON)))
        assertEquals(listOf(german), LanguageImeShadow.switches)
    }

    @Test fun staleCallbackAfterSynchronousImmUpdateDoesNotRevertFinalLayout() {
        val french = subtype("fr_FR", "azerty", additional = true)
        val spanish = subtype("es_ES", "qwerty", additional = true)
        LanguageImeShadow.enabled = listOf(english, german, italian, french, spanish)
        LanguageImeShadow.autoApplySubtype = true
        shadowOf(imm).setCurrentInputMethodSubtype(english)
        notifySubtypeChanged(english)

        // Five rapid reverse switches where IMM updates currentInputMethodSubtype synchronously,
        // ending back on English (qwerty), before Android delivers delayed callbacks for earlier steps.
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_ALT_LEFT, event(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_ALT_LEFT, downTime = 5000L, eventTime = 5000L)))
        repeat(5) { i ->
            val t = 5020L + i * 30L
            tapSpace(t, meta = 0)
        }
        service.onKeyUp(KeyEvent.KEYCODE_ALT_LEFT, event(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ALT_LEFT, downTime = 5000L, eventTime = 5200L))
        assertEquals(english, imm.currentInputMethodSubtype)
        assertEquals("qwerty", getActiveLayoutName())

        // Delayed callback for switch #2 (French/azerty) arrives while live subtype is already English/qwerty.
        notifySubtypeChanged(french)
        assertEquals("qwerty", getActiveLayoutName())
        assertEquals("z", rocks.pkb.plektra.data.layout.LayoutMappingRepository.getCharacterStringWithModifiers(KeyEvent.KEYCODE_Z, false, false, false))
        assertEquals("q", rocks.pkb.plektra.data.layout.LayoutMappingRepository.getCharacterStringWithModifiers(KeyEvent.KEYCODE_Q, false, false, false))

        // Final callback for English arrives and clears pending state cleanly.
        notifySubtypeChanged(english)
        assertEquals("qwerty", getActiveLayoutName())
    }
}
