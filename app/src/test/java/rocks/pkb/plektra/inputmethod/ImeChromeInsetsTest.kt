package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import android.view.View
import android.widget.LinearLayout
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
import rocks.pkb.plektra.inputmethod.aospkeyboard.AospKeyboardView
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
    @Config(qualifiers = "w1079dp-h485dp-land-356dpi")
    fun landscapeReservesEditorSpaceAcrossCaptionChangesAndKeepsAllFiveRows() {
        // Pixel 7a, 2400 x 1080 at 356 dpi. The original IME frame was 985 px high.
        val keys = AospKeyboardView(activity).apply {
            includeNumberRow = true
            themeOverride = AospKeyboardView.ThemeOverride(
                0, 0, 0, 0, 0, 0, 0, 0, 0, keyHeightScale = 1.35f, numberRowHeightScale = 0.85f
            )
        }
        val chrome = ImeChromeLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            softwareKeyboardModeActive = true
            addView(View(activity), -1, 68)
            addView(View(activity), -1, 111)
            addView(keys, -1, 742)
            surfaceView = keys
        }
        val metrics = activity.resources.displayMetrics
        fun measure(limit: Int, bottom: Int) {
            chrome.setPadding(0, 0, 0, bottom)
            chrome.measure(View.MeasureSpec.makeMeasureSpec(2282, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(limit, View.MeasureSpec.AT_MOST))
            chrome.layout(0, 0, chrome.measuredWidth, chrome.measuredHeight)
            assertEquals(179, keys.top)
            assertEquals(chrome.height - bottom, keys.bottom)
            val hits = keys.visibleAccessibilitySnapshots().map { it.bounds }
            assertEquals(5, hits.map { it.top }.distinct().size)
            assertTrue(hits.all { it.top >= 0 && it.bottom <= keys.height && it.height() > 0 })
        }
        measure(1080, 64)
        assertEquals(metrics.heightPixels - (144 * metrics.density).toInt(), chrome.height)
        assertTrue(keys.visibleAccessibilitySnapshots().first { it.resourceName == "plektra_key_q" }
            .bounds.height() >= 40 * metrics.density)
        measure(1080, 128)
        assertEquals((224 * metrics.density).toInt(), keys.height)
        measure(1080, 208)
        assertEquals(metrics.heightPixels - kotlin.math.ceil(96 * metrics.density).toInt(), chrome.height)
        measure(620, 64)
        assertEquals(620, chrome.height)
        measure(1080, 64)
        assertEquals(metrics.heightPixels - (144 * metrics.density).toInt(), chrome.height)
        assertEquals(742, keys.layoutParams.height)
        keys.layoutParams = LinearLayout.LayoutParams(-1, 460)
        measure(1080, 64)
        assertEquals(460, keys.height)

        chrome.softwareKeyboardModeActive = false
        keys.layoutParams = LinearLayout.LayoutParams(-1, 742)
        measure(1080, 64)
        assertEquals(985, chrome.height)
    }

    @Test
    @Config(qualifiers = "w960dp-h400dp-land-xhdpi")
    fun landscapeBoundsInlinePanelsAndClipboardOverlayToTheirActualHost() {
        SettingsManager.setSoftwareKeyboardMode(activity, SettingsManager.SoftwareKeyboardMode.FORCE_VIRTUAL)
        val controller = controller()
        val chrome = controller.getOrCreateLayout() as ImeChromeLayout
        controller.update(snapshot())
        for (state in listOf(snapshot().copy(symPage = 3), snapshot().copy(symPage = 4),
            snapshot(clipboardOverlay = true), snapshot())) {
            controller.update(state)
            dispatchImeInsets(chrome, captionVisible = true)
            chrome.measure(View.MeasureSpec.makeMeasureSpec(1920, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(540, View.MeasureSpec.AT_MOST))
            chrome.layout(0, 0, chrome.measuredWidth, chrome.measuredHeight)
            val host = chrome.expandedSurfaceView as ImeContentLayout
            assertTrue(chrome.softwareKeyboardModeActive)
            assertTrue(chrome.height <= 540)
            assertEquals(chrome.contentBottom, chrome.surfaceView!!.bottom)
            assertTrue(host.height > 0)
            assertEquals(host.height, host.getChildAt(0).height)
        }
    }

    @Test
    fun portraitKeepsPreferredSoftwareHeightEvenWithLittleEditorSpace() {
        val chrome = ImeChromeLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            softwareKeyboardModeActive = true
            surfaceView = View(activity).also { addView(it, -1, 1100) }
        }
        chrome.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.AT_MOST))
        assertEquals(1100, chrome.measuredHeight)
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

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun eliteCurvedLedDoesNotStealAnActiveSuggestionAndRemainsTouchableWhenItClears() {
        val (controller, chrome) = eliteBar(suggestions = true)
        val words = snapshot().copy(suggestions = listOf("again", "against", "age"))
        // A connected editor keeps the prediction row reserved between words.
        val editor = android.view.inputmethod.BaseInputConnection(chrome, true)
        fun render(state: StatusBarController.StatusSnapshot) {
            controller.updateStatusBars(state, "", editor, null)
            measureEliteBar(chrome)
        }
        render(words)
        val width = chrome.width.toFloat()
        val height = chrome.contentBottom.toFloat()
        val region = chrome.geometry.ledRegionCopy(width, height)
        val (x, y) = firstPoint(region, chrome.width / 2, chrome.contentBottom) { x, y ->
            chrome.geometry.ledBelongsToOuterKey(width, height, x, y) &&
                chrome.geometry.contains(width, height, x, y)
        }
        var ledDowns = 0
        requireNotNull(chrome.indicatorView).setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) ledDowns++
            true
        }
        sendTouch(chrome, x, y)
        assertEquals(0, ledDowns)
        render(snapshot())
        assertEquals(height, chrome.contentBottom.toFloat(), 0f)
        assertTrue(chrome.geometry.ledTouchContains(width, height, x, y))
        sendTouch(chrome, x, y)
        assertEquals(1, ledDowns)
        render(words)
        sendTouch(chrome, x, y)
        assertEquals(1, ledDowns)
    }

    @Test
    @GraphicsMode(GraphicsMode.Mode.NATIVE)
    fun eliteLedOnlyAcceptsTouchesOnVisibleArcsButLeavesTheEditorAndCaptionAlone() {
        val (controller, chrome) = eliteBar(suggestions = false)
        controller.updateStatusBars(snapshot(), "", null, null)
        measureEliteBar(chrome)
        val content = requireNotNull(controller.renderedContentInWindow())
        val origin = IntArray(2).also(chrome::getLocationInWindow)
        val insets = android.inputmethodservice.InputMethodService.Insets().apply {
            touchableRegion = android.graphics.Region()
        }
        ImeInsetsPolicy.applyRenderedContentInsets(insets, content.bounds, chrome.height, content.curvedLeds)
        val reserved = requireNotNull(chrome.ledOnlyReservedHeightPx)
        assertEquals(origin[1] + chrome.contentBottom - reserved, insets.contentTopInsets)
        val local = chrome.geometry.ledRegionCopy(chrome.width.toFloat(), chrome.contentBottom.toFloat())
        val (x, y) = firstPoint(local, chrome.width / 2, chrome.contentBottom - reserved) { _, _ -> true }
        val screenY = origin[1] + y.toInt()
        assertTrue(insets.touchableRegion.contains(origin[0] + x.toInt(), screenY))
        assertTrue(!insets.touchableRegion.contains(origin[0] + chrome.width / 2, screenY))
        assertTrue(!insets.touchableRegion.contains(origin[0] + 50, origin[1] + chrome.contentBottom + 2))
        var downs = 0
        requireNotNull(chrome.indicatorView).setOnTouchListener { _, event ->
            if (event.actionMasked == android.view.MotionEvent.ACTION_DOWN) downs++
            true
        }
        sendTouch(chrome, x, y)
        assertEquals(1, downs)
    }

    private fun eliteBar(suggestions: Boolean): Pair<CandidatesBarController, ImeChromeLayout> {
        titan2Elite()
        SettingsManager.setSoftwareKeyboardMode(activity, SettingsManager.SoftwareKeyboardMode.FORCE_HARDWARE)
        SettingsManager.setTitan2EliteRoundedCornerInsetsEnabled(activity, true)
        SettingsManager.setModifierIndicators(activity, setOf(SettingsManager.MODIFIER_INDICATOR_BOTTOM_STRIP))
        SettingsManager.setStatusBarVariationsEnabled(activity, false)
        SettingsManager.setStatusBarSlotsLeft(activity, emptyList())
        SettingsManager.setStatusBarSlotsRight(activity, emptyList())
        SettingsManager.setSuggestionsEnabled(activity, suggestions)
        val controller = CandidatesBarController(activity)
        val chrome = controller.getInputView() as ImeChromeLayout
        activity.setContentView(chrome)
        activity.window.decorView.apply {
            measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(1200, View.MeasureSpec.EXACTLY))
            layout(0, 0, 1080, 1200)
        }
        return controller to chrome
    }

    private fun measureEliteBar(chrome: ImeChromeLayout) {
        dispatchImeInsets(chrome, captionVisible = true, radius = 100)
        chrome.measure(View.MeasureSpec.makeMeasureSpec(1080, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        chrome.layout(0, 0, chrome.measuredWidth, chrome.measuredHeight)
    }

    private fun firstPoint(
        region: android.graphics.Region, width: Int, height: Int, matches: (Float, Float) -> Boolean
    ): Pair<Float, Float> {
        for (y in 1 until height) for (x in 1 until width) {
            if (region.contains(x, y) && matches(x + 0.5f, y + 0.5f)) return (x + 0.5f) to (y + 0.5f)
        }
        error("No LED gesture point in $width x $height within ${region.bounds}")
    }

    private fun sendTouch(chrome: ImeChromeLayout, x: Float, y: Float) {
        for (action in listOf(android.view.MotionEvent.ACTION_DOWN, android.view.MotionEvent.ACTION_CANCEL)) {
            val event = android.view.MotionEvent.obtain(0, 0, action, x, y, 0)
            try { chrome.dispatchTouchEvent(event) } finally { event.recycle() }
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
