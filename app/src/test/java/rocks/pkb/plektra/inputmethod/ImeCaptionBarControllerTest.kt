package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.view.WindowInsets
import android.view.WindowInsetsController
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rocks.pkb.plektra.SettingsManager
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImeCaptionBarControllerTest {
    private val context: Context = RuntimeEnvironment.getApplication()
    private val calls = mutableListOf<String>()
    private fun window(name: String) = Proxy.newProxyInstance(
        WindowInsetsController::class.java.classLoader,
        arrayOf(WindowInsetsController::class.java)
    ) { _, method, args ->
        if (method.name == "hide" || method.name == "show") {
            assertEquals(WindowInsets.Type.captionBar(), args!![0])
            calls += "$name.${method.name}"
        }
        if (method.returnType == Int::class.javaPrimitiveType) 0 else null
    } as WindowInsetsController
    private val insets = window("a")

    @Before
    fun setUp() {
        prefs().edit().clear().commit()
    }

    @After
    fun tearDown() {
        prefs().edit().clear().commit()
    }

    @Test
    fun touchDevicesKeepTheBarUntilTheUserHidesIt() {
        DeviceSpecific.clearTestOverrides()
        assertFalse(SettingsManager.getHideImeCaptionBar(context))
        SettingsManager.setPhysicalKeyboardProfileOverride(context, "key2")
        assertFalse("a profile choice is no built-in keyboard", SettingsManager.getHideImeCaptionBar(context))
        assertFalse("the default is not persisted", prefs().contains(SettingsManager.KEY_HIDE_IME_CAPTION_BAR))
        SettingsManager.setHideImeCaptionBar(context, true)
        assertTrue(SettingsManager.getHideImeCaptionBar(context))
    }

    @Test
    fun builtInKeyboardDevicesHideTheBarUntilTheUserChoosesOtherwise() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "unihertz", manufacturer = "unihertz", model = "Titan 2 Elite",
            device = "titan2", product = "titan2", board = "G72BoardV1"
        )
        try {
            assertTrue(SettingsManager.getHideImeCaptionBar(context))
            assertFalse("the default is not persisted", prefs().contains(SettingsManager.KEY_HIDE_IME_CAPTION_BAR))
            SettingsManager.setHideImeCaptionBar(context, false)
            assertFalse("a stored opt-out wins", SettingsManager.getHideImeCaptionBar(context))
            SettingsManager.setHideImeCaptionBar(context, true)
            assertTrue(SettingsManager.getHideImeCaptionBar(context))
        } finally {
            DeviceSpecific.clearTestOverrides()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun connectedExternalHardwareKeyboardHidesTheBarByDefaultUntilDisconnectedOrOptedOut() {
        DeviceSpecific.clearTestOverrides()
        ShadowConnectedInputDevices.reset()
        val keyboard = ShadowConnectedInputDevices.externalKeyboard(42)
        try {
            assertFalse("without a connected keyboard the bar stays visible", SettingsManager.getHideImeCaptionBar(context))

            ShadowConnectedInputDevices.devices = mapOf(42 to keyboard)
            assertTrue("an active hardware keyboard hides the bar by default", SettingsManager.getHideImeCaptionBar(context))
            assertFalse("the default is not persisted", prefs().contains(SettingsManager.KEY_HIDE_IME_CAPTION_BAR))

            SettingsManager.setHideImeCaptionBar(context, false)
            assertFalse("a stored opt-out wins while connected", SettingsManager.getHideImeCaptionBar(context))

            SettingsManager.setImeCaptionBarChoice(context, SettingsManager.ImeCaptionBarChoice.AUTOMATIC)
            ShadowConnectedInputDevices.devices = emptyMap()
            assertFalse("disconnecting returns to the touch default", SettingsManager.getHideImeCaptionBar(context))
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun aDisabledExternalKeyboardIsNoHardwareKeyboard() {
        DeviceSpecific.clearTestOverrides()
        ShadowConnectedInputDevices.reset()
        try {
            ShadowConnectedInputDevices.devices = mapOf(43 to ShadowConnectedInputDevices.externalKeyboard(43))
            ShadowConnectedInputDevices.disabledIds = setOf(43)
            assertFalse(DeviceSpecific.hasConnectedHardwareKeyboard())
            assertFalse("a disabled keyboard keeps the bar", SettingsManager.getHideImeCaptionBar(context))
            assertEquals(ImeBottomInsetPolicy.CompactGestureClearance.HALF, ImeCaptionBarDefaults.compactClearance(false))

            ShadowConnectedInputDevices.disabledIds = emptySet()
            assertTrue(DeviceSpecific.hasConnectedHardwareKeyboard())
            assertTrue(SettingsManager.getHideImeCaptionBar(context))
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun fullSoftwareKeyboardModeKeepsTheBarForAnExternalKeyboardOnly() {
        DeviceSpecific.clearTestOverrides()
        ShadowConnectedInputDevices.reset()
        try {
            ShadowConnectedInputDevices.devices = mapOf(44 to ShadowConnectedInputDevices.externalKeyboard(44, "YubiKey OTP+FIDO+CCID"))
            SettingsManager.setSoftwareKeyboardMode(context, SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL)
            assertFalse("typing on the display keeps back and switch", SettingsManager.getHideImeCaptionBar(context))
            assertEquals(ImeBottomInsetPolicy.CompactGestureClearance.HALF, ImeCaptionBarDefaults.compactClearance(true))

            SettingsManager.setSoftwareKeyboardMode(context, SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE)
            assertTrue(SettingsManager.getHideImeCaptionBar(context))
            assertEquals(ImeBottomInsetPolicy.CompactGestureClearance.NONE, ImeCaptionBarDefaults.compactClearance(false))

            ShadowConnectedInputDevices.reset()
            titan2Elite()
            SettingsManager.setSoftwareKeyboardMode(context, SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL)
            assertTrue("a built-in keyboard keeps hiding the bar", SettingsManager.getHideImeCaptionBar(context))
            assertEquals("with half of the gesture zone as reserve",
                ImeBottomInsetPolicy.CompactGestureClearance.HALF, ImeCaptionBarDefaults.compactClearance(true))
        } finally {
            ShadowConnectedInputDevices.reset()
            DeviceSpecific.clearTestOverrides()
        }
    }

    @Test
    fun theChoiceKeepsStoredValuesAndReturnsToAutomatic() {
        DeviceSpecific.clearTestOverrides()
        assertEquals(SettingsManager.ImeCaptionBarChoice.AUTOMATIC, SettingsManager.getImeCaptionBarChoice(context))

        prefs().edit().putBoolean(SettingsManager.KEY_HIDE_IME_CAPTION_BAR, true).commit()
        assertEquals("a stored true stays a choice to hide", SettingsManager.ImeCaptionBarChoice.HIDE, SettingsManager.getImeCaptionBarChoice(context))
        prefs().edit().putBoolean(SettingsManager.KEY_HIDE_IME_CAPTION_BAR, false).commit()
        assertEquals("a stored false stays a choice to show", SettingsManager.ImeCaptionBarChoice.SHOW, SettingsManager.getImeCaptionBarChoice(context))

        SettingsManager.setImeCaptionBarChoice(context, SettingsManager.ImeCaptionBarChoice.HIDE)
        assertTrue(prefs().getBoolean(SettingsManager.KEY_HIDE_IME_CAPTION_BAR, false))
        assertTrue(SettingsManager.getHideImeCaptionBar(context))

        SettingsManager.setImeCaptionBarChoice(context, SettingsManager.ImeCaptionBarChoice.AUTOMATIC)
        assertFalse("automatic stores nothing", prefs().contains(SettingsManager.KEY_HIDE_IME_CAPTION_BAR))
        assertFalse("and follows the touch default again", SettingsManager.getHideImeCaptionBar(context))
    }

    private fun titan2Elite() = DeviceSpecific.setBuildFingerprintForTests(
        brand = "unihertz", manufacturer = "unihertz", model = "Titan 2 Elite",
        device = "titan2", product = "titan2", board = "G72BoardV1"
    )

    @Test
    fun showsTheBarAgainOnlyAfterHidingItItself() {
        val controller = ImeCaptionBarController()
        controller.update(insets, hide = false, captionBarVisible = true)
        assertEquals(emptyList<String>(), calls)

        assertFalse(controller.update(insets, hide = true, captionBarVisible = true))
        // Every window show applies the choice again; the bar is now hidden by Plektra.
        controller.update(insets, hide = true, captionBarVisible = false)
        assertTrue(controller.hiddenByPlektra)
        // A profile change or opt-out restores the bar once.
        controller.update(insets, hide = false, captionBarVisible = false)
        controller.update(insets, hide = false, captionBarVisible = true)
        assertEquals(listOf("a.hide", "a.hide", "a.show"), calls)
        assertFalse(controller.hiddenByPlektra)
    }

    @Test
    fun aBarHiddenBeforeStaysWithTheSystemOrOem() {
        val controller = ImeCaptionBarController()
        assertFalse(controller.update(insets, hide = true, captionBarVisible = false))
        assertFalse(controller.hiddenByPlektra)
        controller.update(insets, hide = false, captionBarVisible = false)
        assertEquals("neither taken over nor shown on opt-out", emptyList<String>(), calls)

        // Shown again by its owner: from then on the hide is Plektra's.
        controller.update(insets, hide = true, captionBarVisible = true)
        controller.update(insets, hide = false, captionBarVisible = false)
        assertEquals(listOf("a.hide", "a.show"), calls)
    }

    @Test
    fun ownershipStaysWithTheWindowPlektraHidItIn() {
        val controller = ImeCaptionBarController()
        val other = window("b")
        controller.update(insets, hide = true, captionBarVisible = true)
        // A new IME window: its bar was never Plektra's.
        controller.update(other, hide = false, captionBarVisible = false)
        assertFalse(controller.hiddenByPlektra)
        // Back on the first window the old hide is no longer claimed either.
        controller.update(insets, hide = false, captionBarVisible = false)
        assertEquals(listOf("a.hide"), calls)

        controller.update(other, hide = true, captionBarVisible = true)
        controller.update(other, hide = false, captionBarVisible = false)
        assertEquals(listOf("a.hide", "b.hide", "b.show"), calls)
    }

    @Test
    fun anUnknownBarStateWaitsInsteadOfClaimingTheHide() {
        val controller = ImeCaptionBarController()
        assertTrue("try again once attached", controller.update(insets, hide = true, captionBarVisible = null))
        assertFalse(controller.update(insets, hide = false, captionBarVisible = null))
        assertTrue(calls.isEmpty())
        assertFalse(controller.hiddenByPlektra)

        assertFalse(controller.update(insets, hide = true, captionBarVisible = true))
        // Owned already: unknown state does not stop re-applying or restoring.
        controller.update(insets, hide = true, captionBarVisible = null)
        controller.update(insets, hide = false, captionBarVisible = null)
        assertEquals(listOf("a.hide", "a.hide", "a.show"), calls)
    }

    @Test
    fun leavesTheBarAloneBeforeApi34OrWithoutAWindow() {
        ImeCaptionBarController(sdkInt = 33).update(insets, hide = true, captionBarVisible = true)
        ImeCaptionBarController().update(null, hide = true, captionBarVisible = true)
        assertTrue(calls.isEmpty())
    }

    private fun prefs() = context.getSharedPreferences("plektra_prefs", Context.MODE_PRIVATE)
}
