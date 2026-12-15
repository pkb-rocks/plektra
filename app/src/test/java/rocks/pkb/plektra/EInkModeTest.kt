package rocks.pkb.plektra

import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.view.View
import android.widget.PopupWindow
import android.widget.ProgressBar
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
import org.robolectric.annotation.Config
import rocks.pkb.plektra.inputmethod.DeviceSpecific
import rocks.pkb.plektra.inputmethod.KeyboardMotionPolicy
import rocks.pkb.plektra.inputmethod.statusbar.StatusBarAnimator
import rocks.pkb.plektra.settings.ApplyPlanResult
import rocks.pkb.plektra.settings.EInkMode
import rocks.pkb.plektra.settings.EffectiveContext
import rocks.pkb.plektra.settings.InMemoryKeyValueBacking
import rocks.pkb.plektra.settings.PlektraSettingsCatalog
import rocks.pkb.plektra.settings.SettingsEngine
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

        // 5. Error path: corrupted theme JSON falls back cleanly without crashing
        SettingsManager.getPreferences(context).edit().clear().commit()
        SettingsManager.getPreferences(context).edit()
            .putString(SettingsManager.KEY_KEYBOARD_THEME_HARDWARE, "{not-valid-json")
            .commit()
        assertEquals(
            SettingsManager.defaultKeyboardTheme(),
            SettingsManager.getEffectiveKeyboardTheme(context, SettingsManager.KeyboardThemeTarget.HARDWARE)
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

        // Scrollable overscroll glow & fading scrollbar disabled
        KeyboardMotionPolicy.configureScrollableView(view, context)
        assertEquals(View.OVER_SCROLL_NEVER, view.overScrollMode)
        assertFalse(view.isScrollbarFadingEnabled)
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
