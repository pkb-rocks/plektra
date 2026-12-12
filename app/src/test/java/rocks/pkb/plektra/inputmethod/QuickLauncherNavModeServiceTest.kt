package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.text.InputType
import android.view.KeyEvent
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.android.controller.ActivityController
import org.robolectric.android.controller.ServiceController
import org.robolectric.annotation.Config
import rocks.pkb.plektra.BuildConfig
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.InputContextState
import rocks.pkb.plektra.core.ModifierStateController
import rocks.pkb.plektra.core.NavModeController
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QuickLauncherNavModeServiceTest {

    private lateinit var context: Context
    private lateinit var serviceController: ServiceController<PhysicalKeyboardInputMethodService>
    private lateinit var service: PhysicalKeyboardInputMethodService
    private val openLaunchers = mutableListOf<ActivityController<QuickLauncherActivity>>()
    private var eventClockMs = 10_000L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        DeviceSpecific.clearTestOverrides()
        SettingsManager.getPreferences(context).edit().clear().commit()
        SettingsManager.setNavModeEnabled(context, true)
        SettingsManager.setQuickLauncherAnimationDurationMs(context, 0)
        SettingsManager.setQuickLauncherShortcut(context, KeyEvent.KEYCODE_SPACE)
        SettingsManager.setQuickLauncherTextFieldShortcuts(context, true)

        serviceController = Robolectric.buildService(PhysicalKeyboardInputMethodService::class.java).create()
        service = serviceController.get()
    }

    @After
    fun tearDown() {
        openLaunchers.asReversed().forEach { controller ->
            runCatching {
                if (!controller.get().isDestroyed) {
                    controller.pause().stop().destroy()
                }
            }
        }
        openLaunchers.clear()
        runCatching {
            if (::serviceController.isInitialized) serviceController.destroy()
        }
        QuickLauncherSession.resetForTests()
        DeviceSpecific.clearTestOverrides()
    }

    @Test
    fun doubleTapCtrlInQuickLauncher_doesNotActivateNavMode() {
        val launcher = openQuickLauncher()
        startNonEditableInput(context.packageName)

        val firstDown = ctrlKeyDown(KeyEvent.KEYCODE_CTRL_LEFT)
        val firstUp = ctrlKeyUp(KeyEvent.KEYCODE_CTRL_LEFT)
        val secondDown = ctrlKeyDown(KeyEvent.KEYCODE_CTRL_LEFT)
        val secondUp = ctrlKeyUp(KeyEvent.KEYCODE_CTRL_LEFT)

        assertFalse("First Ctrl down must not be consumed by nav mode", firstDown)
        assertFalse("First Ctrl up must not be consumed by nav mode", firstUp)
        assertFalse("Second Ctrl down must not be consumed by nav mode", secondDown)
        assertFalse("Second Ctrl up must not be consumed by nav mode", secondUp)
        assertFalse(navModeController().isNavModeActive())
        assertFalse(modifierStateController().ctrlLatchActive)
        assertFalse(modifierStateController().ctrlLatchFromNavMode)
        assertNull(getField<Int?>("lastSystemStatusIconResId"))
        assertFalse(launcher.get().isFinishing)
    }

    @Test
    fun closeAndReopenQuickLauncher_doesNotSaveOrRestoreNavMode() {
        startEditableInput("com.example.chat")

        // Open QuickLauncher from an editable field and double-tap Ctrl inside it.
        val firstLauncher = openQuickLauncher()
        service.onFinishInput()
        startNonEditableInput(context.packageName)

        doubleTapCtrl()
        assertFalse(navModeController().isNavModeActive())

        // Close QuickLauncher back to the editable field.
        closeQuickLauncher(firstLauncher)
        service.onFinishInput()
        startEditableInput("com.example.chat")
        assertFalse(navModeController().isNavModeActive())

        // Reopen QuickLauncher: nav mode must NOT appear.
        openQuickLauncher()
        service.onFinishInput()
        startNonEditableInput(context.packageName)
        assertFalse(navModeController().isNavModeActive())
        assertFalse(modifierStateController().ctrlLatchActive)
        assertFalse(modifierStateController().ctrlLatchFromNavMode)
        assertNull(getField<Int?>("lastSystemStatusIconResId"))
    }

    @Test
    fun activeNavModeInOtherApp_isNotCarriedIntoQuickLauncher_andRestoresAfterClosing() {
        startNonEditableInput("com.example.browser")
        doubleTapCtrl()
        assertTrue("Nav mode should activate in another non-editable app", navModeController().isNavModeActive())

        // Open QuickLauncher while nav mode is active in the browser.
        val launcher = openQuickLauncher()
        service.onFinishInput()
        startNonEditableInput(context.packageName)

        assertFalse("Active nav mode must not carry into QuickLauncher", navModeController().isNavModeActive())
        assertFalse(modifierStateController().ctrlLatchActive)
        assertFalse(modifierStateController().ctrlLatchFromNavMode)
        assertNull(getField<Int?>("lastSystemStatusIconResId"))

        // Double-tapping Ctrl inside QuickLauncher still does not activate nav mode.
        doubleTapCtrl()
        assertFalse(navModeController().isNavModeActive())

        // Closing QuickLauncher restores nav mode in the underlying app.
        closeQuickLauncher(launcher)
        service.onFinishInput()
        startNonEditableInput("com.example.browser")

        assertTrue("Nav mode must be restored after closing QuickLauncher", navModeController().isNavModeActive())
    }

    @Test
    fun launcherMetaKeyOpeningQuickLauncher_doesNotOpenNavMode() {
        installClicksPowerKeyboard(CLICKS_DEVICE_ID)
        SettingsManager.setClicksMetaButtonMode(context, SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER)

        // Activate nav mode on the home screen, then focus an editable text field (which suspends
        // nav mode into navModeWasActiveBeforeEditableField = true).
        startNonEditableInput("com.example.home")
        doubleTapCtrl()
        assertTrue(navModeController().isNavModeActive())

        startEditableInput("com.example.chat")
        assertFalse(navModeController().isNavModeActive())

        // Press the Launcher/Meta key configured to open QuickLauncher.
        val downTime = nextTime()
        val metaDown = KeyEvent(
            downTime,
            downTime,
            KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_META_LEFT,
            0,
            KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON,
            CLICKS_DEVICE_ID,
            125
        )
        val metaUp = KeyEvent(
            downTime,
            nextTime(),
            KeyEvent.ACTION_UP,
            KeyEvent.KEYCODE_META_LEFT,
            0,
            0,
            CLICKS_DEVICE_ID,
            125
        )
        if (!BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) {
            assertFalse(service.onKeyDown(KeyEvent.KEYCODE_META_LEFT, metaDown))
            assertFalse(service.onKeyUp(KeyEvent.KEYCODE_META_LEFT, metaUp))
            assertNull(shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity)
            return
        }
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_META_LEFT, metaDown))
        assertTrue(service.onKeyUp(KeyEvent.KEYCODE_META_LEFT, metaUp))

        val launchedIntent = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertEquals(QuickLauncherActivity::class.java.name, launchedIntent?.component?.className)

        // QuickLauncher comes to the foreground and the editable field finishes.
        openQuickLauncher()
        service.onFinishInput()
        startNonEditableInput(context.packageName)

        assertFalse(
            "Opening QuickLauncher via Launcher/Meta key must not activate nav mode",
            navModeController().isNavModeActive()
        )
        assertNull(getField<Int?>("lastSystemStatusIconResId"))
    }

    @Test
    fun outsideQuickLauncher_navModeWorksInOtherAppsAndOtherPlektraWindowsAndEditableFields() {
        // 1. Non-editable other app: double-tap Ctrl toggles nav mode on, single-tap turns it off.
        startNonEditableInput("com.example.browser")
        doubleTapCtrl()
        assertTrue(navModeController().isNavModeActive())

        // 2. Entering an editable field suspends nav mode; leaving it restores nav mode.
        startEditableInput("com.example.notes")
        assertFalse(navModeController().isNavModeActive())

        service.onFinishInput()
        startNonEditableInput("com.example.browser")
        assertTrue(navModeController().isNavModeActive())

        // Single Ctrl tap exits nav mode.
        ctrlKeyDown(KeyEvent.KEYCODE_CTRL_LEFT)
        ctrlKeyUp(KeyEvent.KEYCODE_CTRL_LEFT)
        assertFalse(navModeController().isNavModeActive())

        // 3. Own package WITHOUT QuickLauncherActivity in foreground still allows nav mode.
        startNonEditableInput(context.packageName)
        doubleTapCtrl()
        assertTrue(
            "Non-QuickLauncher Plektra windows without an editable field must keep nav mode",
            navModeController().isNavModeActive()
        )
    }

    @Test
    fun quickLauncherKeyRules_ctrlSelectAllDelAltEnterBackAndSymSpaceWorkWithNavModeEnabled() {
        val launcherController = openQuickLauncher()
        val activity = launcherController.get()
        startNonEditableInput(context.packageName)

        // Type "ab" into QuickLauncher (IME does not swallow keys because nav mode is off).
        val aEvent = plainKeyDown(KeyEvent.KEYCODE_A)
        assertFalse(service.onKeyDown(KeyEvent.KEYCODE_A, aEvent))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, aEvent))
        val bEvent = plainKeyDown(KeyEvent.KEYCODE_B)
        assertFalse(service.onKeyDown(KeyEvent.KEYCODE_B, bEvent))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_B, bEvent))
        assertEquals("ab", activity.debugQueryText())

        // Ctrl+A selects all without activating nav mode.
        assertFalse(ctrlKeyDown(KeyEvent.KEYCODE_CTRL_LEFT))
        val ctrlA = KeyEvent(
            nextTime(),
            eventClockMs,
            KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_A,
            0,
            KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON
        )
        assertFalse(service.onKeyDown(KeyEvent.KEYCODE_A, ctrlA))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, ctrlA))
        assertFalse(ctrlKeyUp(KeyEvent.KEYCODE_CTRL_LEFT))
        assertEquals(0, activity.debugQuerySelectionStart())
        assertEquals(2, activity.debugQuerySelectionEnd())
        assertFalse(navModeController().isNavModeActive())

        // DEL clears selection.
        val delEvent = plainKeyDown(KeyEvent.KEYCODE_DEL)
        assertFalse(service.onKeyDown(KeyEvent.KEYCODE_DEL, delEvent))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_DEL, delEvent))
        assertEquals("", activity.debugQueryText())

        // Alt+key still reaches QuickLauncher.
        val altA = KeyEvent(nextTime(), eventClockMs, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A, 0, KeyEvent.META_ALT_ON)
        assertFalse(service.onKeyDown(KeyEvent.KEYCODE_A, altA))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_A, altA))
        assertFalse(navModeController().isNavModeActive())

        // Enter reaches QuickLauncher without nav mode remapping it to DPAD_CENTER.
        val enterDown = plainKeyDown(KeyEvent.KEYCODE_ENTER)
        assertFalse(service.onKeyDown(KeyEvent.KEYCODE_ENTER, enterDown))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_ENTER, enterDown))

        // Escape dismisses QuickLauncher on key up.
        val escDown = plainKeyDown(KeyEvent.KEYCODE_ESCAPE)
        val escUp = KeyEvent(escDown.downTime, nextTime(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_ESCAPE, 0)
        assertFalse(service.onKeyDown(KeyEvent.KEYCODE_ESCAPE, escDown))
        assertTrue(activity.onKeyDown(KeyEvent.KEYCODE_ESCAPE, escDown))
        assertFalse(service.onKeyUp(KeyEvent.KEYCODE_ESCAPE, escUp))
        assertTrue(activity.onKeyUp(KeyEvent.KEYCODE_ESCAPE, escUp))
        assertTrue(activity.isFinishing)
        assertFalse(navModeController().isNavModeActive())
    }

    @Test
    fun symSpaceOpeningAndTogglingQuickLauncher_suspendsAndRestoresOtherAppNavMode() {
        SettingsManager.setPowerShortcutsEnabled(context, true)
        startNonEditableInput("com.example.browser")
        doubleTapCtrl()
        assertTrue(navModeController().isNavModeActive())

        // SYM+Space triggers QuickLauncher shortcut from a non-editable window.
        val symDown = plainKeyDown(KeyEvent.KEYCODE_SYM)
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SYM, symDown))
        val symSpaceDown = KeyEvent(
            nextTime(),
            eventClockMs,
            KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_SPACE,
            0,
            KeyEvent.META_SYM_ON
        )
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, symSpaceDown))
        val launchedIntent = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertEquals(QuickLauncherActivity::class.java.name, launchedIntent?.component?.className)

        // QuickLauncher comes up: nav mode must be off inside QuickLauncher.
        val launcher = openQuickLauncher()
        service.onFinishInput()
        startNonEditableInput(context.packageName)
        assertFalse(navModeController().isNavModeActive())

        // SYM+Space inside QuickLauncher toggles it closed via toggle intent.
        val closeSymSpaceDown = KeyEvent(
            nextTime(),
            eventClockMs,
            KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_SPACE,
            0,
            KeyEvent.META_SYM_ON
        )
        assertTrue(service.onKeyDown(KeyEvent.KEYCODE_SPACE, closeSymSpaceDown))
        val toggleIntent = shadowOf(RuntimeEnvironment.getApplication()).nextStartedActivity
        assertEquals(QuickLauncherActivity::class.java.name, toggleIntent?.component?.className)
        assertTrue(toggleIntent.getBooleanExtra(QuickLauncherActivity.EXTRA_TOGGLE_REQUEST, false))

        launcher.newIntent(toggleIntent)
        assertTrue(launcher.get().isFinishing)
        closeQuickLauncher(launcher)
        service.onFinishInput()
        startNonEditableInput("com.example.browser")

        assertTrue(navModeController().isNavModeActive())
    }

    @Test
    fun plainMetaKey_doesNotActivateNavModeWhenOpeningQuickLauncher() {
        startNonEditableInput("com.example.home")
        val downTime = nextTime()
        val metaDown = KeyEvent(
            downTime,
            downTime,
            KeyEvent.ACTION_DOWN,
            KeyEvent.KEYCODE_META_LEFT,
            0,
            KeyEvent.META_META_ON or KeyEvent.META_META_LEFT_ON
        )
        val metaUp = KeyEvent(downTime, nextTime(), KeyEvent.ACTION_UP, KeyEvent.KEYCODE_META_LEFT, 0, 0)

        assertFalse(service.onKeyDown(KeyEvent.KEYCODE_META_LEFT, metaDown))
        assertFalse(service.onKeyUp(KeyEvent.KEYCODE_META_LEFT, metaUp))
        assertFalse(navModeController().isNavModeActive())

        openQuickLauncher()
        service.onFinishInput()
        startNonEditableInput(context.packageName)
        assertFalse(navModeController().isNavModeActive())
    }

    @Test
    fun restoredAndRecommendedLauncherModeRespectsTheBuild() {
        val expected = if (BuildConfig.ENABLE_ACCESSIBILITY_SERVICE) {
            SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER
        } else SettingsManager.ClicksPowerButtonMode.NATIVE
        SettingsManager.getPreferences(context).edit()
            .putString("clicks_meta_button_mode", "quick_launcher").commit()
        assertEquals(expected, SettingsManager.getClicksMetaButtonMode(context))
        assertTrue(SettingsManager.applyClicksRecommendedButtonModes(context))
        assertEquals(expected.persistedValue,
            SettingsManager.getPreferences(context).getString("clicks_meta_button_mode", null))
        assertEquals(SettingsManager.ClicksPowerButtonMode.QUICK_LAUNCHER, SettingsManager.getClicksButtonMode(context))
    }

    @Test
    fun forwardedModifiersCancelWithoutTappingOrAffectingAnotherDevice() {
        startEditableInput("com.example.chat")
        fun down(code: Int) = KeyEvent(100L, 100L, KeyEvent.ACTION_DOWN, code, 0, 0, CLICKS_DEVICE_ID, 0)
        assertTrue(service.dispatchClicksAccessibilityKeyEvent(down(KeyEvent.KEYCODE_SYM)))
        assertTrue(getField<Boolean>("symTogglePendingOnKeyUp"))
        service.cancelClicksKeys(CLICKS_DEVICE_ID + 1)
        assertTrue(getField<Boolean>("symPhysicallyPressed"))
        service.cancelClicksKeys(CLICKS_DEVICE_ID)
        assertFalse(getField<Boolean>("symTogglePendingOnKeyUp"))
        assertFalse(getField<Boolean>("symPhysicallyPressed"))
        assertTrue(service.dispatchClicksAccessibilityKeyEvent(down(KeyEvent.KEYCODE_ALT_LEFT)))
        assertTrue(modifierStateController().altPhysicallyPressed)
        service.onFinishInput()
        assertFalse(modifierStateController().altPhysicallyPressed)
        assertFalse(modifierStateController().altPressed)
        assertFalse(modifierStateController().altOneShot)
        assertFalse(service.dispatchClicksDirectAction(ClicksButtonDirectAction.TOGGLE_EMOJI_PICKER))
    }

    @Test
    fun forwardedTabReachesTheEditorAndRejectionIsReported() {
        startEditableInput("com.example.chat")
        val tab = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)
        assertFalse(service.dispatchClicksAccessibilityKeyEvent(tab))
        val received = mutableListOf<Int>()
        val editor = dummyInputConnection { event -> received.add(event.action) }
        setField("mInputConnection", editor)
        setField("mStartedInputConnection", editor)
        assertTrue(service.dispatchClicksAccessibilityKeyEvent(tab))
        assertTrue(service.dispatchClicksAccessibilityKeyEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_TAB)))
        assertEquals(listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP), received)
    }

    @Test
    fun editorReplacementCancelsTabOnItsOriginalConnectionOnly() {
        val delivery = ClicksImeKeyDelivery()
        val events = mutableListOf<KeyEvent>()
        val first = dummyInputConnection { events.add(it) }
        val next = dummyInputConnection { error("Unexpected key in replacement editor") }
        val tab = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_TAB)
        assertTrue(delivery.dispatch(tab, first) { false })
        assertFalse(delivery.dispatch(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_TAB), next) {
            error("Unexpected dispatch to replacement IME session")
        })
        delivery.cancel(null) {}
        delivery.cancel(null) {}
        assertEquals(2, events.size)
        assertEquals(KeyEvent.ACTION_UP, events.last().action)
        assertTrue(events.last().isCanceled)
    }

    private fun openQuickLauncher(): ActivityController<QuickLauncherActivity> {
        val controller = Robolectric.buildActivity(QuickLauncherActivity::class.java).setup()
        openLaunchers += controller
        return controller
    }

    private fun closeQuickLauncher(controller: ActivityController<QuickLauncherActivity>) {
        controller.get().finish()
        controller.pause().stop().destroy()
        openLaunchers.remove(controller)
    }

    private fun startNonEditableInput(packageName: String) {
        val info = EditorInfo().apply {
            this.packageName = packageName
            inputType = EditorInfo.TYPE_NULL
        }
        setField("mInputConnection", null)
        setField("mStartedInputConnection", null)
        setField("mInputEditorInfo", info)
        service.onStartInput(info, false)
    }

    private fun startEditableInput(packageName: String) {
        val info = EditorInfo().apply {
            this.packageName = packageName
            inputType = InputType.TYPE_CLASS_TEXT
        }
        val ic = dummyInputConnection()
        setField("mInputConnection", ic)
        setField("mStartedInputConnection", ic)
        setField("mInputEditorInfo", info)
        setField("inputContextState", InputContextState.fromEditorInfo(info))
        service.onStartInput(info, false)
    }

    private fun doubleTapCtrl() {
        ctrlKeyDown(KeyEvent.KEYCODE_CTRL_LEFT)
        ctrlKeyUp(KeyEvent.KEYCODE_CTRL_LEFT)
        ctrlKeyDown(KeyEvent.KEYCODE_CTRL_LEFT)
        ctrlKeyUp(KeyEvent.KEYCODE_CTRL_LEFT)
    }

    private fun ctrlKeyDown(keyCode: Int): Boolean {
        val t = nextTime()
        return service.onKeyDown(
            keyCode,
            KeyEvent(t, t, KeyEvent.ACTION_DOWN, keyCode, 0, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
        )
    }

    private fun ctrlKeyUp(keyCode: Int): Boolean {
        val t = nextTime()
        return service.onKeyUp(
            keyCode,
            KeyEvent(t, t, KeyEvent.ACTION_UP, keyCode, 0, 0)
        )
    }

    private fun plainKeyDown(keyCode: Int): KeyEvent {
        val t = nextTime()
        return KeyEvent(t, t, KeyEvent.ACTION_DOWN, keyCode, 0, 0)
    }

    private fun nextTime(): Long {
        eventClockMs += 50L
        return eventClockMs
    }

    private fun installClicksPowerKeyboard(deviceId: Int) {
        val connected = getField<MutableSet<Int>>("connectedClicksInputDeviceIds")
        connected += deviceId
    }

    private fun dummyInputConnection(send: (KeyEvent) -> Boolean = { false }): InputConnection = Proxy.newProxyInstance(
        InputConnection::class.java.classLoader,
        arrayOf(InputConnection::class.java)
    ) { _, method, args ->
        if (method.name == "sendKeyEvent") return@newProxyInstance send(args!![0] as KeyEvent)
        when (method.returnType) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            else -> null
        }
    } as InputConnection

    private fun navModeController(): NavModeController = getField("navModeController")

    private fun modifierStateController(): ModifierStateController = getField("modifierStateController")

    @Suppress("UNCHECKED_CAST")
    private fun <T> getField(name: String): T = findField(name).get(service) as T

    private fun setField(name: String, value: Any?) {
        findField(name).set(service, value)
    }

    private fun findField(name: String): java.lang.reflect.Field {
        var cls: Class<*>? = service.javaClass
        while (cls != null) {
            runCatching { return cls!!.getDeclaredField(name).apply { isAccessible = true } }
            cls = cls.superclass
        }
        error("Field not found: $name")
    }

    private companion object {
        const val CLICKS_DEVICE_ID = 42
    }
}
