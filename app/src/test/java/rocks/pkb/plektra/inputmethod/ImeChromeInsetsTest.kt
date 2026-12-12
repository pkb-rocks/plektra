package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import java.util.concurrent.TimeUnit
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.clipboard.ClipboardHistoryManager

/**
 * The real keyboard chrome listener: bottom padding for visible and hidden caption bars, and the
 * display corners it hands to the rounded-corner layout.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w540dp-h600dp-xhdpi")
class ImeChromeInsetsTest {
    private val activity by lazy { Robolectric.buildActivity(android.app.Activity::class.java).setup().get() }

    @Before
    fun setUp() {
        DeviceSpecific.clearTestOverrides()
        prefs().edit().clear().commit()
    }

    @After
    fun tearDown() {
        chrome(captionVisible = true)
        prefs().edit().clear().commit()
        DeviceSpecific.clearTestOverrides()
    }

    @Test
    fun touchDevicesThatHideTheCaptionKeepHalfOfTheGestureZone() {
        SettingsManager.setHideImeCaptionBar(activity, true)
        assertEquals(32, chrome(captionVisible = false).paddingBottom)
        assertEquals("a visible caption keeps the stable area", 96, chrome(captionVisible = true).paddingBottom)
    }

    @Test
    fun builtInKeyboardDevicesReachTheDisplayEdgeBelowAHiddenCaption() {
        titan2Elite()
        val chrome = chrome(captionVisible = false, radius = 60)
        assertEquals("no reserve below a hidden caption", 0, chrome.paddingBottom)
        assertEquals("the contour still follows the corners", 60 to 60, chrome.bottomCornerRadiiPx)
        assertEquals("a visible caption keeps the stable area", 96, chrome(captionVisible = true).paddingBottom)
    }

    @Test
    fun aStoredOptOutKeepsTheStableAreaOnBuiltInKeyboardDevices() {
        titan2Elite()
        SettingsManager.setHideImeCaptionBar(activity, false)
        assertEquals(96, chrome(captionVisible = false).paddingBottom)
    }

    @Test
    @Config(shadows = [ShadowConnectedInputDevices::class])
    fun connectedExternalHardwareKeyboardReachesTheDisplayEdgeBelowAHiddenCaption() {
        try {
            ShadowConnectedInputDevices.devices = mapOf(61 to ShadowConnectedInputDevices.externalKeyboard(61))
            assertEquals("no reserve below a hidden caption with an active hardware keyboard", 0, chrome(captionVisible = false).paddingBottom)
            assertEquals("a visible caption keeps the stable area", 96, chrome(captionVisible = true).paddingBottom)
            assertEquals("three-button navigation stays protected", 120, chrome(captionVisible = false, navigationBottom = 120).paddingBottom)
        } finally {
            ShadowConnectedInputDevices.reset()
        }
    }

    @Test
    fun softwareKeyboardModeOnHardwareKeyboardDevicesKeepsHalfOfTheGestureZone() {
        titan2Elite()
        SettingsManager.setSoftwareKeyboardMode(activity, SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL)
        val controller = controller()
        val chrome = controller.getOrCreateLayout() as ImeChromeLayout
        controller.update(snapshot())
        assertEquals("software keyboard mode keeps half of the mandatory gesture zone free", 32,
            dispatchImeInsets(chrome, captionVisible = false).paddingBottom)
        assertEquals("a visible caption still keeps the stable area", 96, dispatchImeInsets(chrome, captionVisible = true).paddingBottom)
    }

    @Test
    fun theSoftwareKeyboardReserveStaysWhileTheClipboardCoversTheKeys() {
        titan2Elite()
        SettingsManager.setSoftwareKeyboardMode(activity, SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL)
        val controller = controller()
        val chrome = controller.getOrCreateLayout() as ImeChromeLayout
        controller.update(snapshot())
        assertEquals(32, dispatchImeInsets(chrome, captionVisible = false).paddingBottom)

        controller.update(snapshot(clipboardOverlay = true))
        assertEquals("opening the clipboard keeps the reserve", 32, dispatchImeInsets(chrome, captionVisible = false).paddingBottom)
        controller.update(snapshot())
        assertEquals(32, dispatchImeInsets(chrome, captionVisible = false).paddingBottom)
    }

    @Test
    fun switchingTheSoftwareKeyboardModeRequestsFreshInsetsAndMovesTheReserve() {
        titan2Elite()
        SettingsManager.setSoftwareKeyboardMode(activity, SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE)
        val controller = controller()
        val chrome = controller.getOrCreateLayout() as ImeChromeLayout
        val parent = InsetsRequestRecorder(activity).apply { addView(chrome) }
        controller.update(snapshot())
        assertEquals("hardware typing reaches the display edge", 0, dispatchImeInsets(chrome, captionVisible = false).paddingBottom)

        parent.requests = 0
        SettingsManager.setSoftwareKeyboardMode(activity, SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL)
        controller.update(snapshot())
        assertTrue("the mode switch asks for fresh insets", parent.requests > 0)
        assertEquals(32, dispatchImeInsets(chrome, captionVisible = false).paddingBottom)

        parent.requests = 0
        controller.update(snapshot(clipboardOverlay = true))
        assertEquals("a surface inside the same mode asks for nothing", 0, parent.requests)

        SettingsManager.setSoftwareKeyboardMode(activity, SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE)
        controller.update(snapshot())
        assertTrue(parent.requests > 0)
        assertEquals(0, dispatchImeInsets(chrome, captionVisible = false).paddingBottom)
    }

    @Test
    fun aBarHiddenByOthersKeepsTheStableAreaAfterOptOut() {
        SettingsManager.setHideImeCaptionBar(activity, false)
        assertEquals(96, chrome(captionVisible = false).paddingBottom)
    }

    @Test
    fun rectangularDisplaysGetNoArtificialCorners() {
        SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, true)
        assertNull(chrome(captionVisible = false).bottomCornerRadiiPx)
    }

    @Test
    fun reportedCornersWinAndAKnownPanelFillsMissingOnes() {
        val reported = chrome(captionVisible = false, radius = 60)
        assertEquals("on by default with reported corners", 60 to 60, reported.bottomCornerRadiiPx)

        titan2Elite()
        // xhdpi: 50 dp fallback = 100 px.
        assertEquals(100 to 100, chrome(captionVisible = false).bottomCornerRadiiPx)
        assertEquals(60 to 60, chrome(captionVisible = false, radius = 60).bottomCornerRadiiPx)
    }

    @Test
    fun cornersThatAppearLaterReachTheSameProcess() {
        assertNull("rectangular first configuration", chrome(captionVisible = false).bottomCornerRadiiPx)
        assertEquals(60 to 60, chrome(captionVisible = false, radius = 60).bottomCornerRadiiPx)
    }

    @Test
    fun aStoredOptOutDisablesTheContourOnRoundedDisplays() {
        titan2Elite()
        SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, false)
        assertNull(chrome(captionVisible = false, radius = 60).bottomCornerRadiiPx)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun titan2CtrlAndAltRemainDistinctWhenTheCaptionChanges() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "unihertz", manufacturer = "unihertz", model = "Titan 2",
            device = "titan2", product = "titan2"
        )
        verifyCtrlAndAlt(radius = 48)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun eliteCtrlAndAltRemainVisibleOnFirstRenderAndAfterCaptionChanges() {
        titan2Elite()
        verifyCtrlAndAlt(radius = 100)
    }

    private fun verifyCtrlAndAlt(radius: Int) {
        SettingsManager.setSoftwareKeyboardMode(activity, SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE)
        SettingsManager.setHideImeCaptionBar(activity, true)
        SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, true)
        SettingsManager.setModifierIndicators(activity, setOf(SettingsManager.MODIFIER_INDICATOR_BOTTOM_STRIP))
        SettingsManager.setStatusBarVariationsEnabled(activity, true)
        SettingsManager.setSuggestionsEnabled(activity, false)
        val controller = controller()
        val chrome = controller.getOrCreateLayout() as ImeChromeLayout
        activity.setContentView(chrome)
        controller.update(snapshot().copy(ctrlPhysicallyPressed = true, altLatchActive = true))
        shadowOf(Looper.getMainLooper()).idleFor(350, TimeUnit.MILLISECONDS)
        val (active, locked) = controller.modifierIndicatorColors()
        var barHeight: Int? = null
        for (caption in listOf(true, false, true)) {
            dispatchImeInsets(chrome, captionVisible = caption, radius = radius, captionHeight = 144)
            chrome.measure(
                View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED)
            )
            chrome.layout(0, 0, chrome.measuredWidth, chrome.measuredHeight)
            assertEquals(if (caption) 144 else 0, chrome.paddingBottom)
            if (barHeight == null) barHeight = chrome.contentBottom
            assertEquals("The caption must not stretch the keys", barHeight, chrome.contentBottom)
            val bitmap = Bitmap.createBitmap(chrome.width, chrome.height, Bitmap.Config.ARGB_8888)
            chrome.draw(Canvas(bitmap))
            val pixels = IntArray(chrome.width * chrome.contentBottom)
            bitmap.getPixels(pixels, 0, chrome.width, 0, 0, chrome.width, chrome.contentBottom)
            bitmap.recycle()
            assertTrue("Fn/Ctrl must be visible above caption=$caption", active in pixels)
            assertTrue("Alt must be visible above caption=$caption", locked in pixels)
        }
    }

    private fun controller() = StatusBarController(activity, clipboardHistoryManager = ClipboardHistoryManager(activity))

    private fun chrome(captionVisible: Boolean, radius: Int = 0, navigationBottom: Int = 0): ImeChromeLayout =
        dispatchImeInsets(controller().getOrCreateLayout() as ImeChromeLayout, captionVisible, radius, navigationBottom)

    private fun snapshot(clipboardOverlay: Boolean = false) = StatusBarController.StatusSnapshot(
        capsLockEnabled = false, shiftPhysicallyPressed = false, shiftOneShot = false,
        ctrlLatchActive = false, ctrlPhysicallyPressed = false, ctrlOneShot = false,
        ctrlLatchFromNavMode = false, altLatchActive = false, altPhysicallyPressed = false,
        altOneShot = false, symPage = 0, clipboardOverlay = clipboardOverlay
    )

    private fun titan2Elite() = DeviceSpecific.setBuildFingerprintForTests(
        brand = "unihertz", manufacturer = "unihertz", model = "Titan 2 Elite",
        device = "titan2", product = "titan2", board = "G72BoardV1"
    )

    private fun prefs() = activity.getSharedPreferences("plektra_prefs", Context.MODE_PRIVATE)
}
