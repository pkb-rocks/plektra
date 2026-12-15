package rocks.pkb.plektra

import android.content.Context
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Looper
import android.view.View
import android.widget.PopupWindow
import android.widget.ProgressBar
import android.widget.ScrollView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.clipboard.ClipboardHistoryManager
import rocks.pkb.plektra.inputmethod.DeviceSpecific
import rocks.pkb.plektra.inputmethod.DirectBootKeyboardConfig
import rocks.pkb.plektra.inputmethod.KeyboardMotionPolicy
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarAnimator
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarCallbacks
import rocks.pkb.plektra.inputmethod.statusbar.button.MicrophoneButtonFactory
import rocks.pkb.plektra.inputmethod.ui.ClipboardHistoryView
import rocks.pkb.plektra.inputmethod.ui.EmojiPickerView
import rocks.pkb.plektra.settings.ApplyPlanResult
import rocks.pkb.plektra.settings.EInkMode
import rocks.pkb.plektra.settings.EffectiveContext
import rocks.pkb.plektra.settings.InMemoryKeyValueBacking
import rocks.pkb.plektra.settings.PlektraSettingsCatalog
import rocks.pkb.plektra.settings.SettingsEngine
import java.time.Duration
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class EInkModeTest {

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        SettingsManager.getPreferences(context).edit().clear().commit()
        DeviceSpecific.clearTestOverrides()
    }

    @After
    fun tearDown() {
        DeviceSpecific.clearTestOverrides()
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    // --- 1. Device detection ---

    @Test
    fun detection_recognizesOnyxReferenceDeviceAndCaseVariants() {
        assertTrue(DeviceSpecific.isEInkDevice(manufacturer = "ONYX", brand = "Onyx"))
        assertTrue(DeviceSpecific.isEInkDevice(manufacturer = "onyx", brand = "Boox"))
        assertTrue(DeviceSpecific.isEInkDevice(manufacturer = "Other", brand = "ONYX"))
        assertTrue(DeviceSpecific.isEInkDevice(manufacturer = " Onyx ", brand = ""))

        DeviceSpecific.setBuildFingerprintForTests(
            brand = "Onyx",
            manufacturer = "ONYX",
            model = "Go103",
            device = "Go103",
            product = "Go103"
        )
        assertTrue(DeviceSpecific.isEInkDevice())
        // E-Ink detection stays decoupled from built-in hardware keyboard profiles.
        assertEquals("unknown", DeviceSpecific.physicalKeyboardName())
        assertFalse(DeviceSpecific.hasBuiltInHardwareKeyboard())
    }

    @Test
    fun detection_rejectsNonOnyxVendorsAndInvalidInputs() {
        assertFalse(DeviceSpecific.isEInkDevice(manufacturer = "samsung", brand = "samsung"))
        assertFalse(DeviceSpecific.isEInkDevice(manufacturer = "Hisense", brand = "Hisense"))
        assertFalse(DeviceSpecific.isEInkDevice(manufacturer = "Google", brand = "google"))
        assertFalse(DeviceSpecific.isEInkDevice(manufacturer = null, brand = null))
        assertFalse(DeviceSpecific.isEInkDevice(manufacturer = "", brand = "   "))
        assertFalse(DeviceSpecific.isEInkDevice(manufacturer = "OnyxClone", brand = "MyOnyx"))

        listOf(
            Triple("samsung", "samsung", "SM-S928B"),
            Triple("Hisense", "Hisense", "A9"),
            Triple("google", "Google", "Pixel 7a")
        ).forEach { (brand, manufacturer, model) ->
            DeviceSpecific.setBuildFingerprintForTests(
                brand = brand,
                manufacturer = manufacturer,
                model = model,
                device = model,
                product = model
            )
            assertFalse("Unexpected E-Ink detection for $manufacturer/$brand", DeviceSpecific.isEInkDevice())
        }
    }

    // --- 2. Setting resolution (Auto / On / Off x detected / not detected) and error paths ---

    @Test
    fun settingResolution_coversFullModeByDetectionMatrix() {
        // Default is AUTO
        assertEquals(EInkMode.AUTO, SettingsManager.getEInkMode(context))

        assertTrue(SettingsManager.resolveEInkModeActive(EInkMode.AUTO, isEInkDeviceDetected = true))
        assertFalse(SettingsManager.resolveEInkModeActive(EInkMode.AUTO, isEInkDeviceDetected = false))
        assertTrue(SettingsManager.resolveEInkModeActive(EInkMode.ON, isEInkDeviceDetected = true))
        assertTrue(SettingsManager.resolveEInkModeActive(EInkMode.ON, isEInkDeviceDetected = false))
        assertFalse(SettingsManager.resolveEInkModeActive(EInkMode.OFF, isEInkDeviceDetected = true))
        assertFalse(SettingsManager.resolveEInkModeActive(EInkMode.OFF, isEInkDeviceDetected = false))

        // Verify live resolution through DeviceSpecific + SettingsManager
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "Onyx",
            manufacturer = "ONYX",
            model = "Go103",
            device = "Go103",
            product = "Go103"
        )
        assertTrue(SettingsManager.isEInkModeActive(context))

        SettingsManager.setEInkMode(context, EInkMode.OFF)
        assertFalse(SettingsManager.isEInkModeActive(context))

        DeviceSpecific.setBuildFingerprintForTests(
            brand = "google",
            manufacturer = "Google",
            model = "Pixel 7a",
            device = "lynx",
            product = "lynx"
        )
        SettingsManager.setEInkMode(context, EInkMode.AUTO)
        assertFalse(SettingsManager.isEInkModeActive(context))

        SettingsManager.setEInkMode(context, EInkMode.ON)
        assertTrue(SettingsManager.isEInkModeActive(context))
    }

    @Test
    fun settingsEngine_validatesAndExplainsEInkModeAndRejectsInvalidValues() {
        val engine = SettingsEngine(
            registry = PlektraSettingsCatalog.createRegistry(),
            backing = InMemoryKeyValueBacking()
        )
        assertEquals("auto", engine.get(PlektraSettingsCatalog.eInkMode))

        val autoOnOnyx = engine.explainEffective(
            listOf(PlektraSettingsCatalog.eInkMode.id),
            EffectiveContext(isEInkDevice = true)
        ).getValue(PlektraSettingsCatalog.eInkMode.id)
        assertEquals("auto", autoOnOnyx.storedValue)
        assertEquals("on", autoOnOnyx.effectiveValue)
        assertTrue(autoOnOnyx.isEffective)

        val autoOnPixel = engine.explainEffective(
            listOf(PlektraSettingsCatalog.eInkMode.id),
            EffectiveContext(isEInkDevice = false)
        ).getValue(PlektraSettingsCatalog.eInkMode.id)
        assertEquals("off", autoOnPixel.effectiveValue)

        // Valid plan applies cleanly
        val validPlan = engine.planPatch(mapOf(PlektraSettingsCatalog.eInkMode.id to "on"), engine.revision)
        assertTrue(validPlan.isValid)
        assertTrue(engine.applyPlan(validPlan.planId) is ApplyPlanResult.Applied)
        assertEquals("on", engine.get(PlektraSettingsCatalog.eInkMode))

        // Error path: invalid enum value and invalid type are rejected
        val invalidValuePlan = engine.planPatch(mapOf(PlektraSettingsCatalog.eInkMode.id to "always"), engine.revision)
        assertFalse(invalidValuePlan.isValid)
        assertTrue(invalidValuePlan.errors.isNotEmpty())

        val invalidTypePlan = engine.planPatch(mapOf(PlektraSettingsCatalog.eInkMode.id to 42), engine.revision)
        assertFalse(invalidTypePlan.isValid)

        assertThrows(IllegalArgumentException::class.java) {
            engine.set(PlektraSettingsCatalog.eInkMode, "invalid_mode")
        }

        // Error path: corrupted persisted string falls back safely to AUTO
        SettingsManager.getPreferences(context).edit()
            .putString(SettingsManager.KEY_E_INK_MODE, "corrupted_value")
            .commit()
        assertEquals(EInkMode.AUTO, SettingsManager.getEInkMode(context))
    }

    // --- 3. Theme precedence ---

    @Test
    fun themePrecedence_usesEPaperByDefaultOnlyWhenEInkModeIsActive() {
        val ePaperHardware = ePaperKeyboardThemePreset().toSettingsTheme()
        val ePaperSoftware = ePaperKeyboardThemePreset().withSoftwareKeyboardDefaults().toSettingsTheme()

        // Non-E-Ink device with AUTO -> normal system default (not ePaper)
        DeviceSpecific.setBuildFingerprintForTests("google", "Google", "Pixel 7a", "lynx", "lynx")
        val normalHardware = SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.HARDWARE)
        assertNotEquals(ePaperHardware, normalHardware)

        // Onyx device with AUTO -> ePaper for both hardware and software targets, in light and dark system UI
        DeviceSpecific.setBuildFingerprintForTests("Onyx", "ONYX", "Go103", "Go103", "Go103")
        assertEquals(
            ePaperHardware,
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.HARDWARE)
        )
        assertEquals(
            ePaperSoftware,
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.SOFTWARE)
        )
        val darkContext = contextWithNightMode(Configuration.UI_MODE_NIGHT_YES)
        assertEquals(
            ePaperHardware,
            SettingsManager.getEffectiveKeyboardTheme(darkContext, SettingsManager.KeyboardThemeTarget.HARDWARE)
        )

        // Explicit OFF on Onyx reverts to normal system default
        SettingsManager.setEInkMode(context, EInkMode.OFF)
        assertNotEquals(
            ePaperHardware,
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.HARDWARE)
        )

        // Explicit ON on non-E-Ink activates ePaper default
        DeviceSpecific.setBuildFingerprintForTests("samsung", "samsung", "SM-S928B", "e3q", "e3q")
        SettingsManager.setEInkMode(context, EInkMode.ON)
        assertEquals(
            ePaperHardware,
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.HARDWARE)
        )
    }

    @Test
    fun themePrecedence_respectsExplicitUserThemeSelectionOverEPaper() {
        DeviceSpecific.setBuildFingerprintForTests("Onyx", "ONYX", "Go103", "Go103", "Go103")
        val dracula = keyboardThemePresets().single { it.name == "Dracula" }.toSettingsTheme()
        val highContrast = keyboardThemePresets().single { it.name == "High Contrast" }.toSettingsTheme()
        val nord = keyboardThemePresets().single { it.name == "Nord" }.toSettingsTheme()

        // 1. Explicit fixed theme wins
        SettingsManager.setKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.HARDWARE, dracula)
        assertEquals(
            dracula,
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.HARDWARE)
        )
        // Software target was not customized yet -> still uses ePaper
        assertEquals(
            ePaperKeyboardThemePreset().withSoftwareKeyboardDefaults().toSettingsTheme(),
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.SOFTWARE)
        )

        // 2. Explicit system slot wins
        SettingsManager.getPreferences(context).edit().clear().commit()
        SettingsManager.setKeyboardThemeSystemSlot(
            context,
            SettingsManager.KeyboardThemeTarget.HARDWARE,
            dark = SettingsManager.isSystemDarkTheme(context),
            theme = highContrast
        )
        assertEquals(
            highContrast,
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.HARDWARE)
        )

        // 3. Explicit follow-system assignment mode wins over ePaper default
        SettingsManager.getPreferences(context).edit().clear().commit()
        SettingsManager.setKeyboardThemeAssignmentMode(
            context,
            SettingsManager.KeyboardThemeTarget.HARDWARE,
            SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FOLLOW_SYSTEM
        )
        assertNotEquals(
            ePaperKeyboardThemePreset().toSettingsTheme(),
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.HARDWARE)
        )

        // 4. Explicit layout/locale override wins
        SettingsManager.getPreferences(context).edit().clear().commit()
        SettingsManager.upsertKeyboardThemeLayoutOverride(
            context,
            SettingsManager.KeyboardThemeTarget.HARDWARE,
            locale = "de-DE",
            layout = null,
            theme = nord
        )
        assertEquals(
            nord,
            SettingsManager.getEffectiveKeyboardTheme(
                context,
                SettingsManager.KeyboardThemeTarget.HARDWARE,
                locale = "de-DE",
                layout = "german_qwertz"
            )
        )

        // 5. Error path: corrupted system-slot JSON in E-Ink FOLLOW_SYSTEM mode falls back to ePaper
        SettingsManager.getPreferences(context).edit().clear().commit()
        val activeSlotKey = if (SettingsManager.isSystemDarkTheme(context)) {
            SettingsManager.KEY_KEYBOARD_THEME_DARK_HARDWARE
        } else {
            SettingsManager.KEY_KEYBOARD_THEME_LIGHT_HARDWARE
        }
        SettingsManager.getPreferences(context).edit()
            .putString(activeSlotKey, "{not-valid-json")
            .commit()
        assertEquals(
            ePaperKeyboardThemePreset().toSettingsTheme(),
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.HARDWARE)
        )
    }

    @Test
    fun themePrecedence_editorSystemSlotsMatchEffectiveEPaperThemeInEInkMode() {
        val ePaperHardware = ePaperKeyboardThemePreset().toSettingsTheme()
        val ePaperSoftware = ePaperKeyboardThemePreset().withSoftwareKeyboardDefaults().toSettingsTheme()

        // On Onyx BOOX without explicit theme selection, editor slots match the effective ePaper theme.
        DeviceSpecific.setBuildFingerprintForTests("Onyx", "ONYX", "Go103", "Go103", "Go103")
        assertEquals(
            ePaperHardware,
            SettingsManager.getKeyboardThemeSystemSlot(context, SettingsManager.KeyboardThemeTarget.HARDWARE, dark = false)
        )
        assertEquals(
            ePaperHardware,
            SettingsManager.getKeyboardThemeSystemSlot(context, SettingsManager.KeyboardThemeTarget.HARDWARE, dark = true)
        )
        assertEquals(
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.HARDWARE),
            SettingsManager.getKeyboardThemeSystemSlot(
                context,
                SettingsManager.KeyboardThemeTarget.HARDWARE,
                dark = SettingsManager.isSystemDarkTheme(context)
            )
        )
        assertEquals(
            ePaperSoftware,
            SettingsManager.getKeyboardThemeSystemSlot(context, SettingsManager.KeyboardThemeTarget.SOFTWARE, dark = false)
        )
        assertEquals(
            ePaperSoftware,
            SettingsManager.getKeyboardThemeSystemSlot(context, SettingsManager.KeyboardThemeTarget.SOFTWARE, dark = true)
        )
        assertEquals(
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.SOFTWARE),
            SettingsManager.getKeyboardThemeSystemSlot(
                context,
                SettingsManager.KeyboardThemeTarget.SOFTWARE,
                dark = SettingsManager.isSystemDarkTheme(context)
            )
        )

        // When E-Ink mode is OFF, system slots return the regular Plektra Light/Dark defaults.
        SettingsManager.setEInkMode(context, EInkMode.OFF)
        assertNotEquals(
            ePaperHardware,
            SettingsManager.getKeyboardThemeSystemSlot(context, SettingsManager.KeyboardThemeTarget.HARDWARE, dark = false)
        )
        assertNotEquals(
            ePaperHardware,
            SettingsManager.getKeyboardThemeSystemSlot(context, SettingsManager.KeyboardThemeTarget.HARDWARE, dark = true)
        )
    }

    // --- 4. Motion & decorative redraw suppression ---

    @Test
    fun motionPolicy_disablesAnimationsAndDecorativeRedrawsWhenEInkActive() {
        DeviceSpecific.setBuildFingerprintForTests("google", "Google", "Pixel 7a", "lynx", "lynx")
        assertTrue(KeyboardMotionPolicy.animationsEnabled(context))
        assertTrue(KeyboardMotionPolicy.decorativeRedrawsEnabled(context))

        SettingsManager.setEInkMode(context, EInkMode.ON)
        assertFalse(KeyboardMotionPolicy.animationsEnabled(context))
        assertFalse(KeyboardMotionPolicy.decorativeRedrawsEnabled(context))

        // StatusBarAnimator completes synchronously with no running animator
        val view = View(context).apply { visibility = View.GONE; alpha = 0f }
        val animator = StatusBarAnimator()
        var inDone = false
        animator.animateIn(view) { inDone = true }
        assertTrue(inDone)
        assertFalse(animator.isAnimating())
        assertEquals(View.VISIBLE, view.visibility)
        assertEquals(1f, view.alpha, 0.0001f)

        var outDone = false
        animator.animateOut(view, hideAfter = true) { outDone = true }
        assertTrue(outDone)
        assertFalse(animator.isAnimating())
        assertEquals(View.GONE, view.visibility)

        // PopupWindow animation disabled
        val popup = PopupWindow(context)
        KeyboardMotionPolicy.configurePopupWindow(popup, context)
        assertEquals(0, popup.animationStyle)

        // Indeterminate progress indicator suppressed
        val progress = ProgressBar(context)
        KeyboardMotionPolicy.configureLoadingIndicator(progress, context, visibleWhenEnabled = true)
        assertEquals(View.GONE, progress.visibility)

        SettingsManager.setEInkMode(context, EInkMode.OFF)
        KeyboardMotionPolicy.configureLoadingIndicator(progress, context, visibleWhenEnabled = true)
        assertEquals(View.VISIBLE, progress.visibility)
        SettingsManager.setEInkMode(context, EInkMode.ON)

        // Scrollable overscroll glow disabled in E-Ink mode and restored when E-Ink turns off
        KeyboardMotionPolicy.configureScrollableView(view, context)
        assertEquals(View.OVER_SCROLL_NEVER, view.overScrollMode)

        SettingsManager.setEInkMode(context, EInkMode.OFF)
        KeyboardMotionPolicy.configureScrollableView(view, context)
        assertEquals(View.OVER_SCROLL_ALWAYS, view.overScrollMode)
    }

    @Test
    fun motionPolicy_preservesStartDelayAndSupportsCancelWhenEInkActive() {
        SettingsManager.setEInkMode(context, EInkMode.ON)
        val view = View(context).apply {
            visibility = View.VISIBLE
            alpha = 0f
        }

        // Delayed alpha snap must not flash immediately before startDelayMs elapses.
        var cancelledEndFired = false
        KeyboardMotionPolicy.animateAlpha(
            view = view,
            targetAlpha = 0.7f,
            durationMs = 420L,
            startDelayMs = 1000L,
            onEnd = { cancelledEndFired = true }
        )
        assertEquals(0f, view.alpha, 0.0001f)

        // Cancelling before the delay completes prevents the snap and callback.
        view.animate().cancel()
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1200))
        assertEquals(0f, view.alpha, 0.0001f)
        assertFalse(cancelledEndFired)

        // Letting the delay elapse snaps cleanly to targetAlpha with duration 0.
        var completed = false
        KeyboardMotionPolicy.animateAlpha(
            view = view,
            targetAlpha = 0.7f,
            durationMs = 420L,
            startDelayMs = 1000L,
            onEnd = { completed = true }
        )
        assertEquals(0f, view.alpha, 0.0001f)
        shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(1200))
        assertEquals(0.7f, view.alpha, 0.0001f)
        assertTrue(completed)
    }

    @Test
    fun motionPolicy_keepsAsynchronousAnimationsWhenEInkInactive() {
        DeviceSpecific.setBuildFingerprintForTests("google", "Google", "Pixel 7a", "lynx", "lynx")
        SettingsManager.setEInkMode(context, EInkMode.OFF)
        assertTrue(KeyboardMotionPolicy.animationsEnabled(context))

        val view = View(context).apply {
            visibility = View.GONE
            alpha = 0f
        }
        val animator = StatusBarAnimator()
        var inDone = false
        animator.animateIn(view) { inDone = true }
        assertTrue(animator.isAnimating())
        assertFalse(inDone)
        animator.cancel()

        var outDone = false
        animator.animateOut(view, hideAfter = true) { outDone = true }
        assertTrue(animator.isAnimating())
        assertFalse(outDone)
        animator.cancel()

        // animateAlpha schedules asynchronously rather than snapping synchronously when animations are enabled.
        val alphaView = View(context).apply {
            visibility = View.VISIBLE
            alpha = 0f
        }
        var alphaDone = false
        KeyboardMotionPolicy.animateAlpha(
            view = alphaView,
            targetAlpha = 1f,
            durationMs = 200L,
            onEnd = { alphaDone = true }
        )
        assertEquals(0f, alphaView.alpha, 0.0001f)
        assertFalse(alphaDone)
        alphaView.animate().cancel()
    }

    @Test
    fun directBootSnapshot_mirrorsValidEInkModeAndRejectsInvalidValues() {
        val source = SettingsManager.getPreferences(context)
        val config = DirectBootKeyboardConfig(context)

        listOf("auto", "on", "off").forEach { validValue ->
            source.edit().putString(SettingsManager.KEY_E_INK_MODE, validValue).commit()
            assertTrue(config.refresh(source, context.filesDir))
            assertEquals(validValue, config.read()[SettingsManager.KEY_E_INK_MODE])
        }

        source.edit().putString(SettingsManager.KEY_E_INK_MODE, "invalid_value").commit()
        assertTrue(config.refresh(source, context.filesDir))
        assertFalse(config.read().containsKey(SettingsManager.KEY_E_INK_MODE))
    }

    @Test
    fun runtimeToggle_reconfiguresExistingClipboardAndEmojiViewsWithoutThemeColorChange() {
        DeviceSpecific.setBuildFingerprintForTests("google", "Google", "Pixel 7a", "lynx", "lynx")
        SettingsManager.setEInkMode(context, EInkMode.OFF)

        val clipboardManager = ClipboardHistoryManager(context)
        val clipboardView = ClipboardHistoryView(context, clipboardManager)
        val clipboardRecycler = findFirstViewOfType(clipboardView, RecyclerView::class.java)!!
        assertEquals(View.OVER_SCROLL_ALWAYS, clipboardRecycler.overScrollMode)
        assertNotNull(clipboardRecycler.itemAnimator)

        val emojiView = EmojiPickerView(context)
        val emojiRecycler = findFirstViewOfType(emojiView, RecyclerView::class.java)!!
        assertEquals(View.OVER_SCROLL_ALWAYS, emojiRecycler.overScrollMode)

        // Toggle E-Ink ON at runtime without changing theme colors
        SettingsManager.setEInkMode(context, EInkMode.ON)
        clipboardView.refreshMotionPolicy()
        emojiView.refreshMotionPolicy()
        assertEquals(View.OVER_SCROLL_NEVER, clipboardRecycler.overScrollMode)
        assertNull(clipboardRecycler.itemAnimator)
        assertEquals(View.OVER_SCROLL_NEVER, emojiRecycler.overScrollMode)

        // Toggle E-Ink OFF at runtime -> original overscroll and itemAnimator restored
        SettingsManager.setEInkMode(context, EInkMode.OFF)
        clipboardView.refreshMotionPolicy()
        emojiView.refreshMotionPolicy()
        assertEquals(View.OVER_SCROLL_ALWAYS, clipboardRecycler.overScrollMode)
        assertNotNull(clipboardRecycler.itemAnimator)
        assertEquals(View.OVER_SCROLL_ALWAYS, emojiRecycler.overScrollMode)
    }

    @Test
    fun configureScrollableView_drawsViewsWithAndWithoutScrollbarsSafelyAcrossEInkToggles() {
        // Programmatic RecyclerView without XML scrollbar attributes (same setup as EmojiPickerView / ClipboardHistoryView)
        val programmaticRecycler = RecyclerView(context).apply {
            layoutManager = LinearLayoutManager(context)
        }
        val scrollViewWithScrollbars = ScrollView(context).apply {
            isVerticalScrollBarEnabled = true
            addView(View(context).apply { minimumHeight = 1200 })
        }
        val emojiView = EmojiPickerView(context)
        val clipboardView = ClipboardHistoryView(context, ClipboardHistoryManager(context))
        val bitmap = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        fun layoutAndDraw(view: View) {
            val widthSpec = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
            val heightSpec = View.MeasureSpec.makeMeasureSpec(400, View.MeasureSpec.EXACTLY)
            view.measure(widthSpec, heightSpec)
            view.layout(0, 0, 400, 400)
            view.draw(canvas)
        }

        // E-Ink ON -> OFF -> ON must never crash in View.onDrawScrollBars / ScrollBarDrawable.mutate()
        for (mode in listOf(EInkMode.ON, EInkMode.OFF, EInkMode.ON)) {
            SettingsManager.setEInkMode(context, mode)
            KeyboardMotionPolicy.configureScrollableView(programmaticRecycler, context)
            KeyboardMotionPolicy.configureScrollableView(scrollViewWithScrollbars, context)
            emojiView.refreshMotionPolicy()
            clipboardView.refreshMotionPolicy()

            layoutAndDraw(programmaticRecycler)
            layoutAndDraw(scrollViewWithScrollbars)
            layoutAndDraw(emojiView)
            layoutAndDraw(clipboardView)

            val expectedOverScroll = if (mode == EInkMode.ON) View.OVER_SCROLL_NEVER else View.OVER_SCROLL_ALWAYS
            assertEquals(expectedOverScroll, programmaticRecycler.overScrollMode)
            assertEquals(expectedOverScroll, scrollViewWithScrollbars.overScrollMode)
        }

        // Scrollbar-less programmatic RecyclerView must not have ScrollabilityCache initialized by KeyboardMotionPolicy
        val scrollCacheField = View::class.java.getDeclaredField("mScrollCache").apply { isAccessible = true }
        assertNull(scrollCacheField.get(programmaticRecycler))
        bitmap.recycle()
    }

    @Test
    fun microphoneAudioLevel_quantizesToThreeStepsWithHysteresisAndSkipsUnchangedRedrawsInEInkMode() {
        // Pure 3-level quantization and hysteresis boundaries
        assertEquals(0, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.10f, null))
        assertEquals(1, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.50f, null))
        assertEquals(2, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.85f, null))
        // Hysteresis prevents flicker near 0.33 and 0.67
        assertEquals(0, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.36f, previousLevel = 0))
        assertEquals(1, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.40f, previousLevel = 0))
        assertEquals(1, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.30f, previousLevel = 1))
        assertEquals(0, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.25f, previousLevel = 1))
        assertEquals(1, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.70f, previousLevel = 1))
        assertEquals(2, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.75f, previousLevel = 1))
        assertEquals(2, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.64f, previousLevel = 2))
        assertEquals(1, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.60f, previousLevel = 2))
        // Direct jumps across two steps still work
        assertEquals(2, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.80f, previousLevel = 0))
        assertEquals(0, MicrophoneButtonFactory.quantizeEInkAudioLevel(0.10f, previousLevel = 2))

        // E-Ink active: redraws and invalidates only when the quantized step changes
        SettingsManager.setEInkMode(context, EInkMode.ON)
        val factory = MicrophoneButtonFactory()
        val button = factory.create(context, 48, StatusBarCallbacks()).view
        val renderedColors = mutableListOf<Int?>()
        factory.setBackgroundRenderer(button) { renderedColors += it }
        factory.setActive(button, true)
        renderedColors.clear()

        var invalidations = 0
        button.background?.callback = object : Drawable.Callback {
            override fun invalidateDrawable(who: Drawable) {
                invalidations++
            }
            override fun scheduleDrawable(who: Drawable, what: Runnable, `when`: Long) = Unit
            override fun unscheduleDrawable(who: Drawable, what: Runnable) = Unit
        }

        // First sample enters level 0 -> 1 redraw
        factory.updateAudioLevel(button, -9.0f)
        assertEquals(listOf<Int?>(Color.rgb(128, 0, 0)), renderedColors)
        assertEquals(1, invalidations)

        // Same level and hysteresis zone (< 0.39) -> no redraw, no invalidate
        factory.updateAudioLevel(button, -8.0f)
        factory.updateAudioLevel(button, -6.5f)
        assertEquals(1, renderedColors.size)
        assertEquals(1, invalidations)

        // Cross up into level 1 (>= 0.39) -> 1 redraw
        factory.updateAudioLevel(button, -5.5f)
        assertEquals(2, renderedColors.size)
        assertEquals(Color.rgb(191, 25, 25), renderedColors.last())
        assertEquals(2, invalidations)

        // Jitter near lower/upper hysteresis edges while in level 1 -> no redraw
        factory.updateAudioLevel(button, -6.8f) // 0.32 > 0.27
        factory.updateAudioLevel(button, -3.0f) // 0.70 < 0.73
        assertEquals(2, renderedColors.size)
        assertEquals(2, invalidations)

        // Cross up into level 2 (>= 0.73) -> 1 redraw
        factory.updateAudioLevel(button, -2.0f)
        assertEquals(3, renderedColors.size)
        assertEquals(Color.rgb(255, 50, 50), renderedColors.last())
        assertEquals(3, invalidations)

        // Stay in level 2 hysteresis zone (> 0.61) -> no redraw
        factory.updateAudioLevel(button, -3.5f) // 0.65
        assertEquals(3, renderedColors.size)
        assertEquals(3, invalidations)

        // Without E-Ink mode: continuous updates redraw on every sample
        SettingsManager.setEInkMode(context, EInkMode.OFF)
        renderedColors.clear()
        invalidations = 0
        factory.updateAudioLevel(button, -8.0f) // norm 0.2 -> intensity 0.04
        factory.updateAudioLevel(button, -7.0f) // norm 0.3 -> intensity 0.09
        factory.updateAudioLevel(button, -5.0f) // norm 0.5 -> intensity 0.25
        assertEquals(3, renderedColors.size)
        assertEquals(3, invalidations)
        assertEquals(3, renderedColors.toSet().size)
    }

    private fun <T : View> findFirstViewOfType(root: View, type: Class<T>): T? {
        if (type.isInstance(root)) return type.cast(root)
        if (root is android.view.ViewGroup) {
            for (i in 0 until root.childCount) {
                findFirstViewOfType(root.getChildAt(i), type)?.let { return it }
            }
        }
        return null
    }

    // --- 5. Deep link registration, resolution, search, and error paths ---

    @Test
    fun deepLink_isRegisteredResolvesTargetAndMatchesSearchInEnglishAndGerman() {
        val id = SettingLinkIds.APP_APPEARANCE_E_INK_MODE
        assertEquals(id, PlektraSettingsCatalog.eInkMode.deepLinkId)

        val entry = requireNotNull(SettingLinkRegistry.byId(id))
        assertEquals(SettingsDestination.AppAppearance, entry.route.destination)
        assertEquals(
            listOf(R.string.settings_title, R.string.app_appearance_title),
            SettingLinkRegistry.breadcrumbTitles(entry.route)
        )
        assertEquals(id, SettingLinkRegistry.visibleTarget(context, entry).id)
        assertTrue(SettingLinkRegistry.keywordsById.containsKey(id))

        val appUri = Uri.parse("plektra://setting/$id")
        val webUri = Uri.parse(SettingLinkRegistry.buildLink(id))
        assertEquals(id, SettingLinkRegistry.parseSettingLinkUri(appUri))
        assertEquals(id, SettingLinkRegistry.parseSettingLinkUri(webUri))

        // Search in English and German resolves to the same target ID
        listOf("E-Ink", "epaper", "boox").forEach { query ->
            assertTrue(
                "English search for '$query' should include $id",
                SettingLinkRegistry.search(context, query).any { it.id == id }
            )
        }
        val germanContext = contextWithLocale(Locale.GERMAN)
        listOf("E-Ink-Modus", "ePaper", "Onyx").forEach { query ->
            assertTrue(
                "German search for '$query' should include $id",
                SettingLinkRegistry.search(germanContext, query).any { it.id == id }
            )
        }

        // Error paths: malformed or foreign deep links must not resolve
        assertNull(SettingLinkRegistry.byId("app_appearance.e_ink_nonexistent"))
        assertNull(SettingLinkRegistry.parseSettingLinkUri(Uri.parse("http://pkb.rocks/settings/$id")))
        assertNull(SettingLinkRegistry.parseSettingLinkUri(Uri.parse("https://evil.example/settings/$id")))
        assertNull(SettingLinkRegistry.parseSettingLinkUri(Uri.parse("plektra://wronghost/$id")))
        assertNull(SettingLinkRegistry.parseSettingLinkUri(Uri.parse("plektra://setting/")))
        assertNotNull(SettingLinkRegistry.byId(SettingLinkIds.APP_APPEARANCE_THEME_MODE))
    }

    @Test
    fun eInkSettingDescription_isLocalizedAndWiredToLinkEntry() {
        val entry = SettingLinkRegistry.byId(SettingLinkIds.APP_APPEARANCE_E_INK_MODE)
        assertNotNull(entry)
        assertEquals(R.string.app_appearance_e_ink_mode_description, entry!!.summaryRes)

        val englishDescription = contextWithLocale(Locale.ENGLISH)
            .getString(R.string.app_appearance_e_ink_mode_description)
        assertEquals("Adapts the keyboard theme and motion for E-Ink displays", englishDescription)

        val germanDescription = contextWithLocale(Locale.GERMAN)
            .getString(R.string.app_appearance_e_ink_mode_description)
        assertEquals("Passt Tastatur-Theme und Bewegungen an E-Ink-Displays an", germanDescription)

        for (tag in listOf("de", "el", "es", "fr", "hy", "it", "pl", "ru", "uk", "vi")) {
            val localized = contextWithLocale(Locale.forLanguageTag(tag))
                .getString(R.string.app_appearance_e_ink_mode_description)
            assertTrue("Missing translation for locale $tag", localized.isNotBlank())
            assertNotEquals("Locale $tag should not fall back to English", englishDescription, localized)
        }
    }

    @Test
    fun ePaperPreset_usesSlightlyDarkerDividerWithoutMigratingSavedUserThemes() {
        val preset = ePaperKeyboardThemePreset()
        assertEquals(0xFF9E9E9E.toInt(), preset.divider)
        assertEquals(0xFFF2F2F2.toInt(), preset.background)
        assertEquals(0xFFFAFAFA.toInt(), preset.normalKey)
        assertEquals(0xFFDDDDDD.toInt(), preset.specialKey)
        assertEquals(0xFF111111.toInt(), preset.textAndIcons)
        assertEquals(0xFF9E9E9E.toInt(), preset.toKeyboardThemeColors().statusButtonBorder)
        assertEquals(0xFF9E9E9E.toInt(), preset.toAospThemeOverride().divider)

        // Previously saved user themes keep their persisted divider color without migration.
        val legacySavedTheme = preset.toSettingsTheme().copy(divider = 0xFFB8B8B8.toInt())
        SettingsManager.setKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.SOFTWARE, legacySavedTheme)
        SettingsManager.setEInkMode(context, EInkMode.ON)

        val effectiveSoftware = SettingsManager.getEffectiveKeyboardTheme(
            context,
            SettingsManager.KeyboardThemeTarget.SOFTWARE
        )
        assertEquals(0xFFB8B8B8.toInt(), effectiveSoftware.divider)
    }

    @Test
    fun reTappingActiveAssignmentMode_doesNotWritePreferenceOrLoseEPaperDefault() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "Onyx",
            manufacturer = "ONYX",
            model = "Go103",
            device = "Go103",
            product = "Go103"
        )
        val prefs = SettingsManager.getPreferences(context)
        prefs.edit().clear().commit()

        val ePaperHardware = ePaperKeyboardThemePreset().toSettingsTheme()
        val ePaperSoftware = ePaperKeyboardThemePreset().withSoftwareKeyboardDefaults().toSettingsTheme()

        // Re-tapping already-active FOLLOW_SYSTEM must be a no-op and preserve the ePaper default.
        assertFalse(
            applyKeyboardThemeAssignmentModeSelection(
                context = context,
                target = SettingsManager.KeyboardThemeTarget.HARDWARE,
                currentMode = SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FOLLOW_SYSTEM,
                selectedMode = SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FOLLOW_SYSTEM
            )
        )
        assertFalse(prefs.contains(SettingsManager.KEY_KEYBOARD_THEME_ASSIGNMENT_MODE_HARDWARE))
        assertEquals(
            ePaperHardware,
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.HARDWARE)
        )

        assertFalse(
            applyKeyboardThemeAssignmentModeSelection(
                context = context,
                target = SettingsManager.KeyboardThemeTarget.SOFTWARE,
                currentMode = SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FOLLOW_SYSTEM,
                selectedMode = SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FOLLOW_SYSTEM
            )
        )
        assertFalse(prefs.contains(SettingsManager.KEY_KEYBOARD_THEME_ASSIGNMENT_MODE_SOFTWARE))
        assertEquals(
            ePaperSoftware,
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.SOFTWARE)
        )

        // Switching to a different mode writes the selection as expected.
        assertTrue(
            applyKeyboardThemeAssignmentModeSelection(
                context = context,
                target = SettingsManager.KeyboardThemeTarget.HARDWARE,
                currentMode = SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FOLLOW_SYSTEM,
                selectedMode = SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FIXED
            )
        )
        assertEquals(
            SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FIXED,
            SettingsManager.getKeyboardThemeAssignmentMode(context, SettingsManager.KeyboardThemeTarget.HARDWARE)
        )
        assertFalse(
            applyKeyboardThemeAssignmentModeSelection(
                context = context,
                target = SettingsManager.KeyboardThemeTarget.HARDWARE,
                currentMode = SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FIXED,
                selectedMode = SettingsManager.KEYBOARD_THEME_ASSIGNMENT_MODE_FIXED
            )
        )
    }

    private fun contextWithLocale(locale: Locale): Context {
        val config = Configuration(context.resources.configuration)
        config.setLocale(locale)
        return context.createConfigurationContext(config)
    }

    private fun contextWithNightMode(nightMode: Int): Context {
        val config = Configuration(context.resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or nightMode
        return context.createConfigurationContext(config)
    }
}
