package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.view.InputDevice
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.core.ModifierStateController
import rocks.pkb.plektra.core.NavModeController
import rocks.pkb.plektra.core.SymLayoutController
import rocks.pkb.plektra.core.TextInputController
import rocks.pkb.plektra.core.AutoSpaceTracker
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.SymPagesConfig
import rocks.pkb.plektra.data.layout.LayoutMapping
import rocks.pkb.plektra.data.layout.TapMapping
import rocks.pkb.plektra.data.mappings.KeyMappingLoader
import rocks.pkb.plektra.data.mappings.DeviceSymProfileResolver
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.RuntimeEnvironment
import java.lang.reflect.Proxy

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class InputEventRouterModifierE2ETest {

    private lateinit var context: Context
    private lateinit var modifierStateController: ModifierStateController
    private lateinit var router: InputEventRouter
    private lateinit var alternateCharacterManager: AlternateCharacterManager
    private lateinit var symLayoutController: SymLayoutController
    private lateinit var variationStateController: VariationStateController
    private lateinit var ctrlKeyMap: Map<Int, KeyMappingLoader.CtrlMapping>
    private lateinit var inputConnectionRecorder: RecordingInputConnection
    private lateinit var inputConnection: InputConnection
    private lateinit var prefs: android.content.SharedPreferences
    private var shiftLayerLatchedForTest: Boolean = false

    private val doubleTapThreshold = 300L

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(context.assets, "qwerty", context)
        SettingsManager.setSymPagesConfig(context, SymPagesConfig())
        SettingsManager.resetSymMappings(context)
        SettingsManager.resetSymMappingsPage2(context)
        SettingsManager.resetVariationsToDefault(context)
        SettingsManager.setLongPressModifier(context, "alt")
        SettingsManager.setPhysicalKeyboardCurrencySymbol(context, "€")
        SettingsManager.setAltLatchStaysOnSpace(context, false)
        SettingsManager.setFrenchPunctuationSpacing(context, false)
        AutoSpaceTracker.clear()
        prefs = context.getSharedPreferences("router_e2e_modifier_tests", Context.MODE_PRIVATE)
        prefs.edit().clear().commit()

        modifierStateController = ModifierStateController(doubleTapThreshold)
        val navModeController = NavModeController(context, modifierStateController)
        router = InputEventRouter(context, navModeController)

        alternateCharacterManager = AlternateCharacterManager(context.assets, prefs, context)
        alternateCharacterManager.reloadSymMappings()
        alternateCharacterManager.reloadSymMappings2()
        symLayoutController = SymLayoutController(context, prefs, alternateCharacterManager)
        variationStateController = VariationStateController(emptyMap())
        ctrlKeyMap = KeyMappingLoader.loadCtrlKeyMappings(context.assets, context)

        inputConnectionRecorder = RecordingInputConnection()
        inputConnection = inputConnectionRecorder.asProxy()
    }

    @After
    fun tearDown() {
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(context.assets, "qwerty", context)
        DeviceSpecific.clearTestOverrides()
        SettingsManager.resetVariationsToDefault(context)
        SettingsManager.setLongPressModifier(context, "alt")
        SettingsManager.setPhysicalKeyboardCurrencySymbol(context, "€")
        SettingsManager.setAltLatchStaysOnSpace(context, false)
        SettingsManager.setMidWordQuoteToApostrophe(context, false)
        SettingsManager.setAutoSpacePunctuation(context, "")
        SettingsManager.setFrenchPunctuationSpacing(context, false)
        SettingsManager.setSmartAltOffAfterOpening(context, false)
        SettingsManager.setSmartCtrlOffAfterShortcut(context, false)
        SettingsManager.setCtrlTapLatches(context, false)
        SettingsManager.setLayoutAwareCtrlShortcutsEnabled(context, false)
        SettingsManager.setSpaceAfterPunctuation(context, "")
        rocks.pkb.plektra.core.DeferredPunctuationSpaceTracker.clear()
        AutoSpaceTracker.clear()
    }

    @Test
    fun variationsLongPress_path_respectsShiftLayerLatch_forInitialCommit() {
        SettingsManager.setLongPressModifier(context, "variations")
        SettingsManager.saveVariations(
            context,
            variations = mapOf(
                "a" to listOf("á"),
                "A" to listOf("Á")
            )
        )
        variationStateController = VariationStateController(
            mapOf(
                'a' to listOf("á"),
                'A' to listOf("Á")
            )
        )
        shiftLayerLatchedForTest = true

        val callbacks = TestCallbacks(modifierStateController)
        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = keyDown(KeyEvent.KEYCODE_A),
            callbacks = callbacks
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        // Regression guard: with old code this was "a" because shift latch
        // was ignored by the long-press behavior path.
        assertEquals("A", inputConnectionRecorder.committedTexts.first())
    }

    @Test
    fun stickyAltThenA_consumesOneShot_andCleansStateOnRelease() {
        val callbacks = TestCallbacks(modifierStateController)

        val altDownResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_ALT_LEFT,
            event = keyDown(KeyEvent.KEYCODE_ALT_LEFT),
            callbacks = callbacks
        )
        assertTrue(altDownResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertTrue(modifierStateController.altOneShot)
        assertTrue(modifierStateController.altPressed)

        modifierStateController.handleAltKeyUp(KeyEvent.KEYCODE_ALT_LEFT, now = EVENT_TIME + 30L)
        assertTrue(modifierStateController.altOneShot)
        assertFalse(modifierStateController.altPressed)
        assertFalse(modifierStateController.altPhysicallyPressed)

        val aResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = keyDown(KeyEvent.KEYCODE_A),
            callbacks = callbacks
        )
        assertTrue(aResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(1, callbacks.clearAltOneShotCalls)
        assertFalse(modifierStateController.altOneShot)
        assertTrue(inputConnectionRecorder.commitTextCalls > 0)
    }

    @Test
    fun holdAltThenA_consumesDuringHold_andCleansPressedFlagsOnAltRelease() {
        val callbacks = TestCallbacks(modifierStateController)

        val altDownResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_ALT_LEFT,
            event = keyDown(KeyEvent.KEYCODE_ALT_LEFT),
            callbacks = callbacks
        )
        assertTrue(altDownResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertTrue(modifierStateController.altPressed)
        assertTrue(modifierStateController.altOneShot)

        val aWhileHeldResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = keyDown(KeyEvent.KEYCODE_A, metaState = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON),
            callbacks = callbacks
        )
        assertTrue(aWhileHeldResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(1, callbacks.clearAltOneShotCalls)

        modifierStateController.handleAltKeyUp(KeyEvent.KEYCODE_ALT_LEFT, now = EVENT_TIME + 30L)
        assertFalse(modifierStateController.altPressed)
        assertFalse(modifierStateController.altPhysicallyPressed)
        assertFalse(modifierStateController.altOneShot)
    }

    @Test
    fun latchedAltThenSpace_clearsLatchByDefaultAndLetsSpacePassThrough() {
        modifierStateController.altLatchActive = true
        val callbacks = TestCallbacks(modifierStateController)

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_SPACE,
            event = keyDown(KeyEvent.KEYCODE_SPACE),
            callbacks = callbacks,
            clearAltOnSpaceEnabled = true
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.CallSuper)
        assertFalse(modifierStateController.altLatchActive)
        assertTrue(inputConnectionRecorder.committedTexts.isEmpty())
    }

    @Test
    fun latchedAltThenSpace_canKeepLatchWhenConfigured() {
        SettingsManager.setAltLatchStaysOnSpace(context, true)
        modifierStateController.altLatchActive = true
        val callbacks = TestCallbacks(modifierStateController)

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_SPACE,
            event = keyDown(KeyEvent.KEYCODE_SPACE),
            callbacks = callbacks,
            clearAltOnSpaceEnabled = true
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.CallSuper)
        assertTrue(modifierStateController.altLatchActive)
        assertTrue(inputConnectionRecorder.committedTexts.isEmpty())
    }

    @Test
    fun stickyCtrlThenA_consumesOneShot_andPerformsMappedAction() {
        val callbacks = TestCallbacks(modifierStateController)

        val ctrlDownResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_CTRL_LEFT,
            event = keyDown(KeyEvent.KEYCODE_CTRL_LEFT),
            callbacks = callbacks
        )
        assertTrue(ctrlDownResult is InputEventRouter.EditableFieldRoutingResult.CallSuper)
        assertTrue(modifierStateController.ctrlOneShot)
        assertTrue(modifierStateController.ctrlPressed)

        modifierStateController.handleCtrlKeyUp(KeyEvent.KEYCODE_CTRL_LEFT, now = EVENT_TIME + 30L)
        assertTrue(modifierStateController.ctrlOneShot)
        assertFalse(modifierStateController.ctrlPressed)
        assertFalse(modifierStateController.ctrlPhysicallyPressed)

        val aResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = keyDown(KeyEvent.KEYCODE_A),
            callbacks = callbacks
        )
        assertTrue(aResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(1, callbacks.clearCtrlOneShotCalls)
        assertFalse(modifierStateController.ctrlOneShot)
    }

    @Test
    fun holdCtrlThenAThenRelease_routerPathBypassesOneShotConsumeButKeepsPressedCleanup() {
        val callbacks = TestCallbacks(modifierStateController)

        val ctrlDownResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_CTRL_LEFT,
            event = keyDown(KeyEvent.KEYCODE_CTRL_LEFT),
            callbacks = callbacks
        )
        assertTrue(ctrlDownResult is InputEventRouter.EditableFieldRoutingResult.CallSuper)
        assertTrue(modifierStateController.ctrlPressed)
        assertTrue(modifierStateController.ctrlOneShot)

        val aWhileHeldResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = keyDown(KeyEvent.KEYCODE_A, metaState = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON),
            callbacks = callbacks
        )
        assertTrue(aWhileHeldResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(0, callbacks.clearCtrlOneShotCalls)
        assertTrue(inputConnectionRecorder.sentKeyEvents.isNotEmpty())

        modifierStateController.handleCtrlKeyUp(KeyEvent.KEYCODE_CTRL_LEFT, now = EVENT_TIME + 30L)
        assertFalse(modifierStateController.ctrlPressed)
        assertFalse(modifierStateController.ctrlPhysicallyPressed)

        // Router-level path does not perform the service's release cleanup for stale one-shot state.
        // The service-level E2E test covers the actual runtime regression/fix.
        assertFalse(modifierStateController.ctrlLatchActive)
    }

    @Test
    fun heldCtrlVInNumericField_performsPasteInsteadOfCommittingAltDigitOrNativeKey() {
        val callbacks = TestCallbacks(modifierStateController)
        modifierStateController.ctrlPressed = true
        modifierStateController.ctrlPhysicallyPressed = true

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_V,
            event = keyDown(KeyEvent.KEYCODE_V, metaState = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON),
            callbacks = callbacks,
            isNumericField = true
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(listOf(android.R.id.paste), inputConnectionRecorder.contextMenuActions)
        assertTrue(inputConnectionRecorder.committedTexts.isEmpty())
        assertTrue(inputConnectionRecorder.sentKeyEvents.isEmpty())
    }

    @Test
    fun nativeCtrlMappingInNumericField_stillPassesNativeCtrlInsteadOfForcingPaste() {
        ctrlKeyMap = mapOf(
            KeyEvent.KEYCODE_V to KeyMappingLoader.CtrlMapping("native_ctrl", "")
        )
        val callbacks = TestCallbacks(modifierStateController)
        modifierStateController.ctrlPressed = true
        modifierStateController.ctrlPhysicallyPressed = true

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_V,
            event = keyDown(KeyEvent.KEYCODE_V, metaState = KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON),
            callbacks = callbacks,
            isNumericField = true
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertTrue(inputConnectionRecorder.contextMenuActions.isEmpty())
        assertTrue(inputConnectionRecorder.committedTexts.isEmpty())
        val sentEvent = inputConnectionRecorder.sentKeyEvents.single()
        assertEquals(KeyEvent.KEYCODE_V, sentEvent.keyCode)
        assertTrue(sentEvent.isCtrlPressed)
    }

    @Test
    fun titan2AltQuote_midWordQuoteToApostrophe_replacesAfterFollowingLetter() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "unihertz",
            manufacturer = "unihertz",
            model = "Titan 2",
            device = "titan2",
            product = "titan2"
        )
        SettingsManager.setMidWordQuoteToApostrophe(context, true)
        SettingsManager.setAutoSpacePunctuation(context, "\"")
        alternateCharacterManager.reloadModifierAndDeviceSymMappings()
        inputConnectionRecorder.textBeforeCursor = "qu"
        val callbacks = TestCallbacks(modifierStateController)
        modifierStateController.altOneShot = true

        val quoteResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_K,
            event = keyDown(KeyEvent.KEYCODE_K),
            callbacks = callbacks
        )
        val letterResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_O,
            event = keyDown(KeyEvent.KEYCODE_O),
            callbacks = callbacks
        )

        assertTrue(quoteResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertTrue(letterResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(listOf("\"", "'o"), inputConnectionRecorder.committedTexts)
        assertEquals("qu'o", inputConnectionRecorder.textBeforeCursor)
        assertEquals(1, callbacks.clearAltOneShotCalls)
    }

    @Test
    fun titan2AltQuote_midWordQuoteToApostrophe_keepsOpeningQuoteBeforeFollowingLetter() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "unihertz",
            manufacturer = "unihertz",
            model = "Titan 2",
            device = "titan2",
            product = "titan2"
        )
        SettingsManager.setMidWordQuoteToApostrophe(context, true)
        alternateCharacterManager.reloadModifierAndDeviceSymMappings()
        inputConnectionRecorder.textBeforeCursor = ""
        val callbacks = TestCallbacks(modifierStateController)
        modifierStateController.altOneShot = true

        val quoteResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_K,
            event = keyDown(KeyEvent.KEYCODE_K),
            callbacks = callbacks
        )
        val letterResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_W,
            event = keyDown(KeyEvent.KEYCODE_W),
            callbacks = callbacks
        )

        assertTrue(quoteResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertTrue(letterResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(listOf("\"", "w"), inputConnectionRecorder.committedTexts)
        assertEquals("\"w", inputConnectionRecorder.textBeforeCursor)
        assertEquals(1, callbacks.clearAltOneShotCalls)
    }

    @Test
    fun titan2AltQuestion_addsFrenchPunctuationSpacing() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "unihertz",
            manufacturer = "unihertz",
            model = "Titan 2",
            device = "titan2",
            product = "titan2"
        )
        SettingsManager.setFrenchPunctuationSpacing(context, true)
        alternateCharacterManager.reloadModifierAndDeviceSymMappings()
        inputConnectionRecorder.textBeforeCursor = "bonjour"
        val callbacks = TestCallbacks(modifierStateController)
        modifierStateController.altOneShot = true

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_M,
            event = keyDown(KeyEvent.KEYCODE_M),
            callbacks = callbacks
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(listOf(" ?"), inputConnectionRecorder.committedTexts)
        assertEquals("bonjour ?", inputConnectionRecorder.textBeforeCursor)
        assertEquals(1, callbacks.clearAltOneShotCalls)
    }

    @Test
    fun symDevicePage_newDefault_mapsA_andConsumes() {
        val callbacks = TestCallbacks(modifierStateController)
        symLayoutController.toggleSymPage() // opens Device SYM in the new default config
        assertTrue(symLayoutController.isSymActive())

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = keyDown(KeyEvent.KEYCODE_A),
            callbacks = callbacks
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertTrue(inputConnectionRecorder.committedTexts.isNotEmpty())
        assertTrue(
            "commits=${inputConnectionRecorder.committedTexts}",
            inputConnectionRecorder.committedTexts.contains("@")
        )
    }

    @Test
    fun symSymbolsPage_defaultLayout_mapsA_andConsumes() {
        val callbacks = TestCallbacks(modifierStateController)
        if (!alternateCharacterManager.getSymMappings2().containsKey(KeyEvent.KEYCODE_A)) {
            SettingsManager.saveSymMappingsPage2(context, mapOf(KeyEvent.KEYCODE_A to "="))
            alternateCharacterManager.reloadSymMappings2()
        }
        symLayoutController.openSymbolsPage()
        assertTrue(symLayoutController.isSymActive())

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = keyDown(KeyEvent.KEYCODE_A),
            callbacks = callbacks
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertTrue(inputConnectionRecorder.committedTexts.isNotEmpty())
        assertTrue(
            "commits=${inputConnectionRecorder.committedTexts}",
            inputConnectionRecorder.committedTexts.contains("=")
        )
    }

    @Test
    fun symEmojiPage_customMapping_isUsed() {
        val callbacks = TestCallbacks(modifierStateController)
        SettingsManager.saveSymMappings(context, mapOf(KeyEvent.KEYCODE_A to "🧪"))
        alternateCharacterManager.reloadSymMappings()
        symLayoutController.openEmojiPage()

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = keyDown(KeyEvent.KEYCODE_A),
            callbacks = callbacks
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals("🧪", inputConnectionRecorder.committedTexts.last())
    }

    @Test
    fun symSymbolsPage_customMapping_isUsed() {
        val callbacks = TestCallbacks(modifierStateController)
        SettingsManager.saveSymMappingsPage2(context, mapOf(KeyEvent.KEYCODE_A to "#"))
        alternateCharacterManager.reloadSymMappings2()
        symLayoutController.openSymbolsPage()

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = keyDown(KeyEvent.KEYCODE_A),
            callbacks = callbacks
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals("#", inputConnectionRecorder.committedTexts.last())
    }

    @Test
    fun symSymbolsPage_boundaryMapping_usesBoundaryHandlerBeforeCommit() {
        SettingsManager.saveSymMappingsPage2(context, mapOf(KeyEvent.KEYCODE_S to ";"))
        alternateCharacterManager.reloadSymMappings2()
        symLayoutController.openSymbolsPage()
        val boundaryTexts = mutableListOf<String>()
        val callbacks = TestCallbacks(
            modifierStateController = modifierStateController,
            boundaryTextHandler = { text, _ ->
                boundaryTexts += text
                true
            }
        )

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_S,
            event = keyDown(KeyEvent.KEYCODE_S),
            callbacks = callbacks
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(listOf(";"), boundaryTexts)
        assertTrue(inputConnectionRecorder.committedTexts.isEmpty())
    }

    @Test
    fun altMapping_q25Profile_usesQ25AssetAndCommitsMappedChar() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "zinwa",
            manufacturer = "zinwa",
            model = "Q25",
            device = "Q25",
            product = "q25"
        )
        rebuildAltSymControllers()
        assertEquals("Q25", DeviceSymProfileResolver.resolve(context))

        val callbacks = TestCallbacks(modifierStateController)
        primeAltOneShot(callbacks)

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_K,
            event = keyDown(KeyEvent.KEYCODE_K),
            callbacks = callbacks
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals("'", inputConnectionRecorder.committedTexts.last())
    }

    @Test
    fun altMapping_q25Profile_mapsReportedZeroAndCurrencyKeys() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "zinwa",
            manufacturer = "zinwa",
            model = "Q25",
            device = "Q25",
            product = "q25"
        )
        rebuildAltSymControllers()
        assertEquals("Q25", DeviceSymProfileResolver.resolve(context))

        val callbacks = TestCallbacks(modifierStateController)
        primeAltOneShot(callbacks)

        val zeroResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_0,
            event = keyDown(KeyEvent.KEYCODE_0),
            callbacks = callbacks
        )

        assertTrue(zeroResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals("0", inputConnectionRecorder.committedTexts.last())

        primeAltOneShot(callbacks)

        val currencyResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_GRAVE,
            event = keyDown(KeyEvent.KEYCODE_GRAVE),
            callbacks = callbacks
        )

        assertTrue(currencyResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals("€", inputConnectionRecorder.committedTexts.last())
    }

    @Test
    fun altMapping_q25Profile_usesConfiguredCurrencySymbol() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "zinwa",
            manufacturer = "zinwa",
            model = "Q25",
            device = "Q25",
            product = "q25"
        )
        SettingsManager.setPhysicalKeyboardCurrencySymbol(context, "$")
        rebuildAltSymControllers()

        val callbacks = TestCallbacks(modifierStateController)
        primeAltOneShot(callbacks)

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_GRAVE,
            event = keyDown(KeyEvent.KEYCODE_GRAVE),
            callbacks = callbacks
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals("$", inputConnectionRecorder.committedTexts.last())
    }

    @Test
    fun altMapping_key2Profile_usesKey2AssetAndCommitsMappedChar() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "blackberry",
            manufacturer = "blackberry",
            model = "bbf100-1",
            device = "athena",
            product = "lineage_athena"
        )
        rebuildAltSymControllers()
        assertEquals("key2", DeviceSymProfileResolver.resolve(context))

        val callbacks = TestCallbacks(modifierStateController)
        primeAltOneShot(callbacks)

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_K,
            event = keyDown(KeyEvent.KEYCODE_K),
            callbacks = callbacks
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals("'", inputConnectionRecorder.committedTexts.last())
    }

    @Test
    fun altMapping_titan2EliteQwertyOverride_usesEliteAssetAndCommitsMappedChar() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "unihertz",
            manufacturer = "unihertz",
            model = "Titan 2",
            device = "titan2",
            product = "titan2"
        )
        SettingsManager.setPhysicalKeyboardProfileOverride(context, "titan2elite_qwerty")
        rebuildAltSymControllers()
        assertEquals("titan2elite_qwerty", DeviceSymProfileResolver.resolve(context))

        val callbacks = TestCallbacks(modifierStateController)
        primeAltOneShot(callbacks)

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_J,
            event = keyDown(KeyEvent.KEYCODE_J),
            callbacks = callbacks
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals("#", inputConnectionRecorder.committedTexts.last())
    }

    @Test
    fun altMapping_unknownProfile_fallsBackToDefaultMappings() {
        DeviceSpecific.setBuildFingerprintForTests(
            brand = "unknown",
            manufacturer = "unknown",
            model = "unknown",
            device = "unknown",
            product = "unknown"
        )
        rebuildAltSymControllers()
        assertEquals("virtual", DeviceSymProfileResolver.resolve(context))

        val callbacks = TestCallbacks(modifierStateController)
        primeAltOneShot(callbacks)

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_T,
            event = keyDown(KeyEvent.KEYCODE_T),
            callbacks = callbacks
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals("(", inputConnectionRecorder.committedTexts.last())
    }

    @Test
    fun swipeToDelete_handlesBothKnownSwipeKeyCodes() {
        SettingsManager.setSwipeToDelete(context, true)
        SettingsManager.setSwipeToDeleteProvider(
            context,
            SettingsManager.SWIPE_TO_DELETE_PROVIDER_TITAN2_KEYCODE
        )
        inputConnectionRecorder.textBeforeCursor = "hello world"
        val callbacks = TestCallbacks(modifierStateController)

        listOf(322, 404).forEach { keyCode ->
            inputConnectionRecorder.deleteSurroundingTextCalls = 0
            val result = routeKeyDown(
                keyCode = keyCode,
                event = keyDown(keyCode),
                callbacks = callbacks
            )

            assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
            assertTrue(inputConnectionRecorder.deleteSurroundingTextCalls > 0)
        }
    }

    @Test
    fun swipeToDelete_disabledStillConsumesBothKnownSwipeKeyCodes() {
        SettingsManager.setSwipeToDelete(context, false)
        inputConnectionRecorder.textBeforeCursor = "hello world"
        val callbacks = TestCallbacks(modifierStateController)

        listOf(322, 404).forEach { keyCode ->
            inputConnectionRecorder.deleteSurroundingTextCalls = 0
            val result = routeKeyDown(
                keyCode = keyCode,
                event = keyDown(keyCode),
                callbacks = callbacks
            )

            assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
            assertEquals(0, inputConnectionRecorder.deleteSurroundingTextCalls)
        }
    }

    @Test
    fun shiftOnGermanMultiTapQwertz_commitsUppercaseWithoutCyclingVariants() {
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(
            context.assets,
            "german_multitap_qwertz",
            context
        )
        SettingsManager.setLongPressModifier(context, "variations")
        val multiTapController = MultiTapController(
            handler = Handler(Looper.getMainLooper()),
            timeoutMs = 400L
        )
        val callbacks = callbacksWithCurrentLayout(
            multiTapCommitHandler = { code, mapping, uppercase, inputConnection, _ ->
                inputConnection != null &&
                    multiTapController.handleTap(code, mapping, uppercase, inputConnection).handled
            }
        )

        repeat(2) {
            val result = routeKeyDown(
                keyCode = KeyEvent.KEYCODE_S,
                event = keyDown(
                    KeyEvent.KEYCODE_S,
                    metaState = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
                ),
                callbacks = callbacks
            )

            assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
            symLayoutController.handleKeyUp(KeyEvent.KEYCODE_S, shiftPressed = true)
        }

        assertEquals(listOf("S", "S"), inputConnectionRecorder.committedTexts)
        assertEquals(0, inputConnectionRecorder.deleteSurroundingTextCalls)
    }

    @Test
    fun shiftedRealMultiTapLayout_cyclesUppercaseAccentVariants() {
        val italianStyleMapping = LayoutMapping(
            lowercase = "e",
            uppercase = "E",
            multiTapEnabled = true,
            taps = listOf(
                TapMapping(lowercase = "e", uppercase = "E"),
                TapMapping(lowercase = "è", uppercase = "È"),
                TapMapping(lowercase = "é", uppercase = "É")
            )
        )
        val multiTapController = MultiTapController(
            handler = Handler(Looper.getMainLooper()),
            timeoutMs = 400L
        )
        val callbacks = TestCallbacks(
            modifierStateController = modifierStateController,
            mappingProvider = { key ->
                if (key == KeyEvent.KEYCODE_E) italianStyleMapping else null
            },
            multiTapCommitHandler = { code, mapping, uppercase, inputConnection, _ ->
                inputConnection != null &&
                    multiTapController.handleTap(code, mapping, uppercase, inputConnection).handled
            }
        )

        repeat(3) {
            val result = routeKeyDown(
                keyCode = KeyEvent.KEYCODE_E,
                event = keyDown(
                    KeyEvent.KEYCODE_E,
                    metaState = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
                ),
                callbacks = callbacks
            )

            assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        }

        assertEquals(listOf("E", "È", "É"), inputConnectionRecorder.committedTexts)
        assertEquals("É", inputConnectionRecorder.textBeforeCursor)
        assertEquals(0, inputConnectionRecorder.deleteSurroundingTextCalls)
    }

    @Test
    fun latchedShiftOnGermanMultiTapQwertz_keepsDoubleSInWords() {
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(
            context.assets,
            "german_multitap_qwertz",
            context
        )
        inputConnectionRecorder.textBeforeCursor = "foo"
        shiftLayerLatchedForTest = true
        val multiTapController = MultiTapController(
            handler = Handler(Looper.getMainLooper()),
            timeoutMs = 400L
        )
        val callbacks = callbacksWithCurrentLayout(
            multiTapCommitHandler = { code, mapping, uppercase, inputConnection, _ ->
                inputConnection != null &&
                    multiTapController.handleTap(code, mapping, uppercase, inputConnection).handled
            }
        )

        repeat(2) {
            val result = routeKeyDown(
                keyCode = KeyEvent.KEYCODE_S,
                event = keyDown(KeyEvent.KEYCODE_S),
                callbacks = callbacks
            )

            assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
            symLayoutController.handleKeyUp(KeyEvent.KEYCODE_S, shiftPressed = false)
        }

        assertEquals(listOf("S", "S"), inputConnectionRecorder.committedTexts)
        assertEquals(0, inputConnectionRecorder.deleteSurroundingTextCalls)
    }

    @Test
    fun shiftOnPlainQwertz_commitsUppercaseWithoutMultitapSideEffects() {
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(
            context.assets,
            "qwertz",
            context
        )
        SettingsManager.setLongPressModifier(context, "variations")
        val callbacks = callbacksWithCurrentLayout()

        repeat(2) {
            val result = routeKeyDown(
                keyCode = KeyEvent.KEYCODE_S,
                event = keyDown(
                    KeyEvent.KEYCODE_S,
                    metaState = KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON
                ),
                callbacks = callbacks
            )

            assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        }

        assertEquals(listOf("S", "S"), inputConnectionRecorder.committedTexts)
        assertEquals(0, inputConnectionRecorder.deleteSurroundingTextCalls)
    }

    @Test
    fun uyghurLayout_typesWordInLogicalOrderAndShiftLetters() {
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        SettingsManager.setLongPressModifier(context, "variations")
        val callbacks = callbacksWithCurrentLayout()
        val wordKeys = listOf(
            KeyEvent.KEYCODE_SLASH, KeyEvent.KEYCODE_U, KeyEvent.KEYCODE_Y, KeyEvent.KEYCODE_C,
            KeyEvent.KEYCODE_U, KeyEvent.KEYCODE_R, KeyEvent.KEYCODE_Q, KeyEvent.KEYCODE_G
        )
        wordKeys.forEach { key ->
            assertTrue(routeKeyDown(key, keyDown(key), callbacks) is InputEventRouter.EditableFieldRoutingResult.Consume)
        }
        assertEquals("ئۇيغۇرچە", inputConnectionRecorder.committedTexts.joinToString(""))

        inputConnectionRecorder.committedTexts.clear()
        listOf(KeyEvent.KEYCODE_D, KeyEvent.KEYCODE_F, KeyEvent.KEYCODE_G, KeyEvent.KEYCODE_H,
            KeyEvent.KEYCODE_J, KeyEvent.KEYCODE_K, KeyEvent.KEYCODE_L, KeyEvent.KEYCODE_M,
            KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_X).forEach { key ->
            routeKeyDown(key, keyDown(key, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON), callbacks)
        }
        assertEquals(listOf("ژ", "ف", "گ", "خ", "ج", "ۆ", "لا", "ئ", "ن", "ۈ", "ش"), inputConnectionRecorder.committedTexts)
    }

    @Test
    fun uyghurLayout_compactPunctuationConsumesOneShotAlt() {
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val callbacks = callbacksWithCurrentLayout()
        listOf(KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_J).forEach { key ->
            primeAltOneShot(callbacks)
            // The IME service records intervening letters before calling the router.
            modifierStateController.registerNonModifierKey()
            assertTrue(routeKeyDown(key, keyDown(key), callbacks) is InputEventRouter.EditableFieldRoutingResult.Consume)
            assertFalse(modifierStateController.altOneShot)
        }
        assertEquals(listOf("؟", "،", "؛"), inputConnectionRecorder.committedTexts)
    }

    @Test
    fun uyghurAltPunctuation_followsLayoutSwitchesForHardwareAndSoftwareInput() {
        DeviceSpecific.setBuildFingerprintForTests("zinwa", "zinwa", "Q25", "Q25", "q25")
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        // Initialize the cached device map while Uyghur is selected to catch
        // overrides leaking into English after a language switch.
        rebuildAltSymControllers()
        val callbacks = callbacksWithCurrentLayout()
        val altMeta = KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON

        listOf("uyghur", "qwerty", "uyghur").forEach { layout ->
            rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(context.assets, layout, context)
            val expected = if (layout == "uyghur") listOf("،", "؟", "؛") else listOf(",", "?", ";")
            listOf(false, true).forEach { softwareInput ->
                inputConnectionRecorder.committedTexts.clear()
                val override = if (softwareInput) {
                    rocks.pkb.plektra.data.mappings.AltModifierMappingResolver.resolve(context.assets, context)
                } else null
                listOf(KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_J).forEach { key ->
                    assertTrue(routeKeyDown(key, keyDown(key, altMeta), callbacks,
                        altMappingsOverride = override) is InputEventRouter.EditableFieldRoutingResult.Consume)
                }
                assertEquals(expected, inputConnectionRecorder.committedTexts)
            }
        }
    }

    @Test
    fun uyghurLayout_fullKeyboardPunctuationUsesMappedOutput() {
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val callbacks = callbacksWithCurrentLayout()
        listOf(KeyEvent.KEYCODE_COMMA, KeyEvent.KEYCODE_PERIOD, KeyEvent.KEYCODE_SEMICOLON,
            KeyEvent.KEYCODE_MINUS).forEach { key -> routeKeyDown(key, keyDown(key), callbacks) }
        listOf(KeyEvent.KEYCODE_SLASH, KeyEvent.KEYCODE_SEMICOLON, KeyEvent.KEYCODE_1).forEach { key ->
            routeKeyDown(key, keyDown(key, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON), callbacks)
        }
        assertEquals(listOf("،", ".", "؛", "-", "؟", ":", "!"), inputConnectionRecorder.committedTexts)
    }

    @Test
    fun uyghurLayout_preservesQ25AltNumbersAndSymbols() {
        DeviceSpecific.setBuildFingerprintForTests("zinwa", "zinwa", "Q25", "Q25", "q25")
        rebuildAltSymControllers()
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val callbacks = callbacksWithCurrentLayout()
        listOf(KeyEvent.KEYCODE_R, KeyEvent.KEYCODE_H, KeyEvent.KEYCODE_B,
            KeyEvent.KEYCODE_I, KeyEvent.KEYCODE_M).forEach { key ->
            routeKeyDown(key, keyDown(key, KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON), callbacks)
        }
        assertEquals(listOf("3", ":", "!", "-", "."), inputConnectionRecorder.committedTexts)
    }

    @Test
    fun softwareCtrlSelectAll_beatsActiveAltOneShot() {
        val callbacks = callbacksWithCurrentLayout()
        primeAltOneShot(callbacks)
        modifierStateController.ctrlOneShot = true
        val result = routeKeyDown(
            KeyEvent.KEYCODE_A,
            keyDown(
                KeyEvent.KEYCODE_A,
                KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or
                    KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON,
                flags = KeyEvent.FLAG_SOFT_KEYBOARD
            ),
            callbacks
        )
        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(listOf(android.R.id.selectAll), inputConnectionRecorder.contextMenuActions)
        assertTrue(inputConnectionRecorder.committedTexts.isEmpty())
        assertFalse(modifierStateController.altOneShot)
    }

    @Test
    fun softwareHeldCtrl_beatsPersistentAltLatchWithoutClearingLatch() {
        val callbacks = callbacksWithCurrentLayout()
        modifierStateController.altLatchActive = true
        modifierStateController.ctrlPressed = true
        val result = routeKeyDown(
            KeyEvent.KEYCODE_A,
            keyDown(
                KeyEvent.KEYCODE_A,
                KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON,
                flags = KeyEvent.FLAG_SOFT_KEYBOARD
            ),
            callbacks
        )
        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(listOf(android.R.id.selectAll), inputConnectionRecorder.contextMenuActions)
        assertTrue(inputConnectionRecorder.committedTexts.isEmpty())
        assertTrue(modifierStateController.altLatchActive)
    }

    @Test
    fun softwareNativeCtrl_stripsAltBitsAndPreservesShift_forAltOneShotAndLatch() {
        ctrlKeyMap = mapOf(
            KeyEvent.KEYCODE_A to KeyMappingLoader.CtrlMapping("native_ctrl", "")
        )
        val callbacks = callbacksWithCurrentLayout()
        primeAltOneShot(callbacks)
        modifierStateController.ctrlOneShot = true
        val oneShotResult = routeKeyDown(
            KeyEvent.KEYCODE_A,
            keyDown(
                KeyEvent.KEYCODE_A,
                KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or
                    KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON or
                    KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON,
                flags = KeyEvent.FLAG_SOFT_KEYBOARD
            ),
            callbacks
        )
        assertTrue(oneShotResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertTrue(inputConnectionRecorder.committedTexts.isEmpty())
        assertFalse(modifierStateController.altOneShot)
        val oneShotSent = inputConnectionRecorder.sentKeyEvents.single()
        assertEquals(KeyEvent.KEYCODE_A, oneShotSent.keyCode)
        assertTrue(oneShotSent.isCtrlPressed)
        assertTrue(oneShotSent.isShiftPressed)
        assertEquals(0, oneShotSent.metaState and KeyEvent.META_ALT_MASK)

        inputConnectionRecorder.sentKeyEvents.clear()
        modifierStateController.altLatchActive = true
        modifierStateController.ctrlPressed = true
        val latchResult = routeKeyDown(
            KeyEvent.KEYCODE_A,
            keyDown(
                KeyEvent.KEYCODE_A,
                KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or
                    KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON or
                    KeyEvent.META_ALT_ON or KeyEvent.META_ALT_RIGHT_ON,
                flags = KeyEvent.FLAG_SOFT_KEYBOARD
            ),
            callbacks
        )
        assertTrue(latchResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertTrue(inputConnectionRecorder.committedTexts.isEmpty())
        assertTrue(modifierStateController.altLatchActive)

        val sentEvent = inputConnectionRecorder.sentKeyEvents.single()
        assertEquals(KeyEvent.KEYCODE_A, sentEvent.keyCode)
        assertTrue(sentEvent.isCtrlPressed)
        assertTrue(sentEvent.isShiftPressed)
        assertEquals(0, sentEvent.metaState and KeyEvent.META_ALT_MASK)
    }

    @Test
    fun softwareUnmappedCtrl_declinedCallSuper_preservesAltOneShotAndCommitsLetter() {
        ctrlKeyMap = emptyMap()
        val callbacks = callbacksWithCurrentLayout()
        primeAltOneShot(callbacks)
        modifierStateController.ctrlOneShot = true
        val result = routeKeyDown(
            KeyEvent.KEYCODE_Q,
            keyDown(
                KeyEvent.KEYCODE_Q,
                KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or
                    KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON,
                flags = KeyEvent.FLAG_SOFT_KEYBOARD
            ),
            callbacks
        )
        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(listOf("q"), inputConnectionRecorder.committedTexts)
        assertTrue(inputConnectionRecorder.sentKeyEvents.isEmpty())
        assertTrue(modifierStateController.altOneShot)
        assertEquals(0, callbacks.clearAltOneShotCalls)
    }

    @Test
    fun physicalAltCtrl_keepsCtrlPrecedenceAndAltMeta() {
        val callbacks = callbacksWithCurrentLayout()
        primeAltOneShot(callbacks)
        modifierStateController.ctrlPressed = true
        modifierStateController.ctrlPhysicallyPressed = true
        val ctrlResult = routeKeyDown(
            KeyEvent.KEYCODE_A,
            keyDown(
                KeyEvent.KEYCODE_A,
                KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or
                    KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            ),
            callbacks
        )
        assertTrue(ctrlResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertTrue(inputConnectionRecorder.committedTexts.isEmpty())
        val firstSent = inputConnectionRecorder.sentKeyEvents.single()
        assertEquals(KeyEvent.KEYCODE_A, firstSent.keyCode)
        assertTrue(firstSent.isCtrlPressed)
        assertTrue(firstSent.isAltPressed)

        // Physical Alt+Ctrl keeps original Alt meta bits on native Ctrl passthrough.
        inputConnectionRecorder.sentKeyEvents.clear()
        alternateCharacterManager.removeAltKeyMapping(KeyEvent.KEYCODE_Q)
        ctrlKeyMap = mapOf(
            KeyEvent.KEYCODE_Q to KeyMappingLoader.CtrlMapping("native_ctrl", "")
        )
        inputConnectionRecorder.committedTexts.clear()
        val unmappedAltResult = routeKeyDown(
            KeyEvent.KEYCODE_Q,
            keyDown(
                KeyEvent.KEYCODE_Q,
                KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or
                    KeyEvent.META_ALT_ON or KeyEvent.META_ALT_LEFT_ON
            ),
            callbacks
        )
        assertTrue(unmappedAltResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        val sentEvent = inputConnectionRecorder.sentKeyEvents.single()
        assertEquals(KeyEvent.KEYCODE_Q, sentEvent.keyCode)
        assertTrue(sentEvent.isCtrlPressed)
        assertTrue(sentEvent.isAltPressed)
    }

    @Test
    fun letterKeyMappedToPunctuation_keepsAltLongPressAndCommitsLayoutText() {
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(context.assets, "greek", context)
        val callbacks = callbacksWithCurrentLayout()
        assertTrue(alternateCharacterManager.hasAltMapping(KeyEvent.KEYCODE_Q))
        assertTrue(routeKeyDown(KeyEvent.KEYCODE_Q, keyDown(KeyEvent.KEYCODE_Q), callbacks) is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(listOf(";"), inputConnectionRecorder.committedTexts)
        assertTrue(alternateCharacterManager.hasPendingPress(KeyEvent.KEYCODE_Q))
    }

    @Test
    fun letterKeyMappedToPunctuation_withoutLongPressCommitsLayoutText() {
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(context.assets, "greek", context)
        SettingsManager.setLongPressModifier(context, "variations")
        val callbacks = callbacksWithCurrentLayout()
        assertTrue(routeKeyDown(KeyEvent.KEYCODE_Q, keyDown(KeyEvent.KEYCODE_Q), callbacks) is InputEventRouter.EditableFieldRoutingResult.Consume)
        routeKeyDown(KeyEvent.KEYCODE_Q, keyDown(KeyEvent.KEYCODE_Q, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON), callbacks)
        assertEquals(listOf(";", ":"), inputConnectionRecorder.committedTexts)
    }

    @Test
    fun smartAlt_latchedAltOpeningBracket_switchesAltOff() {
        SettingsManager.setSmartAltOffAfterOpening(context, true)
        modifierStateController.altLatchActive = true
        inputConnectionRecorder.textBeforeCursor = "say "

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_J,
            event = keyDown(KeyEvent.KEYCODE_J),
            callbacks = TestCallbacks(modifierStateController),
            altMappingsOverride = mapOf(KeyEvent.KEYCODE_J to "(")
        )

        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertEquals(listOf("("), inputConnectionRecorder.committedTexts)
        assertFalse(modifierStateController.altLatchActive)
    }

    @Test
    fun smartAlt_offByDefault_andAClosingQuoteKeepsAltLatched() {
        modifierStateController.altLatchActive = true
        routeKeyDown(
            keyCode = KeyEvent.KEYCODE_J,
            event = keyDown(KeyEvent.KEYCODE_J),
            callbacks = TestCallbacks(modifierStateController),
            altMappingsOverride = mapOf(KeyEvent.KEYCODE_J to "(")
        )
        assertTrue(modifierStateController.altLatchActive)

        // A straight quote after a word closes it: words don't come next
        SettingsManager.setSmartAltOffAfterOpening(context, true)
        inputConnectionRecorder.textBeforeCursor = "word"
        routeKeyDown(
            keyCode = KeyEvent.KEYCODE_K,
            event = keyDown(KeyEvent.KEYCODE_K),
            callbacks = TestCallbacks(modifierStateController),
            altMappingsOverride = mapOf(KeyEvent.KEYCODE_K to "\"")
        )
        assertTrue(modifierStateController.altLatchActive)
    }

    @Test
    fun smartCtrl_tapLatchedCtrl_switchesOffAfterAShortcutButNotAfterACursorMove() {
        SettingsManager.setCtrlTapLatches(context, true)
        SettingsManager.setSmartCtrlOffAfterShortcut(context, true)
        modifierStateController.ctrlLatchActive = true

        // Ctrl+S moves the cursor left (DPAD_LEFT): the latch stays for the next move
        routeKeyDown(
            keyCode = KeyEvent.KEYCODE_S,
            event = keyDown(KeyEvent.KEYCODE_S),
            callbacks = TestCallbacks(modifierStateController)
        )
        assertTrue(modifierStateController.ctrlLatchActive)

        // Ctrl+A selects all: one shortcut was what the tap was for
        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = keyDown(KeyEvent.KEYCODE_A),
            callbacks = TestCallbacks(modifierStateController)
        )
        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertFalse(modifierStateController.ctrlLatchActive)
    }

    @Test
    fun smartCtrl_neverEndsADoubleTapLockWhenTapLatchesAreOff() {
        SettingsManager.setSmartCtrlOffAfterShortcut(context, true)
        modifierStateController.ctrlLatchActive = true

        routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = keyDown(KeyEvent.KEYCODE_A),
            callbacks = TestCallbacks(modifierStateController)
        )

        assertTrue(modifierStateController.ctrlLatchActive)
    }

    @Test
    fun smartCtrl_onScreenKeyboardShortcutWithLatchedCtrl_switchesOff() {
        SettingsManager.setCtrlTapLatches(context, true)
        SettingsManager.setSmartCtrlOffAfterShortcut(context, true)
        modifierStateController.ctrlLatchActive = true

        // On-screen keys carry the latched Ctrl in their meta state, as the service builds them
        routeKeyDown(
            keyCode = KeyEvent.KEYCODE_S,
            event = softwareKeyDown(KeyEvent.KEYCODE_S),
            callbacks = TestCallbacks(modifierStateController)
        )
        assertTrue(modifierStateController.ctrlLatchActive)

        val result = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = softwareKeyDown(KeyEvent.KEYCODE_A),
            callbacks = TestCallbacks(modifierStateController)
        )
        assertTrue(result is InputEventRouter.EditableFieldRoutingResult.Consume)
        assertFalse(modifierStateController.ctrlLatchActive)
    }

    @Test
    fun smartCtrl_heldPhysicalCtrlChordLeavesTheLatchAlone() {
        SettingsManager.setCtrlTapLatches(context, true)
        SettingsManager.setSmartCtrlOffAfterShortcut(context, true)
        modifierStateController.ctrlLatchActive = true

        routeKeyDown(
            keyCode = KeyEvent.KEYCODE_A,
            event = keyDown(KeyEvent.KEYCODE_A, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON),
            callbacks = TestCallbacks(modifierStateController)
        )

        assertTrue(modifierStateController.ctrlLatchActive)
    }

    @Test
    fun smartCtrl_layoutAwareShortcut_followsTheShortcutThatRuns() {
        rocks.pkb.plektra.data.layout.LayoutMappingRepository.loadLayout(context.assets, "azerty", context)
        SettingsManager.setLayoutAwareCtrlShortcutsEnabled(context, true)
        SettingsManager.setCtrlTapLatches(context, true)
        SettingsManager.setSmartCtrlOffAfterShortcut(context, true)
        modifierStateController.ctrlLatchActive = true

        // AZERTY: the physical Z key types "w", so Ctrl on it extends the selection: the latch stays
        routeKeyDown(
            keyCode = KeyEvent.KEYCODE_Z,
            event = keyDown(KeyEvent.KEYCODE_Z),
            callbacks = TestCallbacks(modifierStateController)
        )
        assertTrue(modifierStateController.ctrlLatchActive)

        // The physical W key types "z", so Ctrl on it undoes: one shortcut, the latch ends
        routeKeyDown(
            keyCode = KeyEvent.KEYCODE_W,
            event = keyDown(KeyEvent.KEYCODE_W),
            callbacks = TestCallbacks(modifierStateController)
        )
        assertEquals(listOf(android.R.id.undo), inputConnectionRecorder.contextMenuActions)
        assertFalse(modifierStateController.ctrlLatchActive)
    }

    @Test
    fun smartAlt_closingQuoteKeepsAltWhenTheEditorReturnsNoText() {
        SettingsManager.setSmartAltOffAfterOpening(context, true)
        modifierStateController.altLatchActive = true
        inputConnectionRecorder.textBeforeCursor = "word"
        inputConnectionRecorder.textBeforeCursorLimit = 0

        routeKeyDown(
            keyCode = KeyEvent.KEYCODE_K,
            event = keyDown(KeyEvent.KEYCODE_K),
            callbacks = TestCallbacks(modifierStateController),
            altMappingsOverride = mapOf(KeyEvent.KEYCODE_K to "\"")
        )

        assertTrue(modifierStateController.altLatchActive)
    }

    @Test
    fun smartAlt_closingQuoteKeepsAltWhenTheEditorReturnsOnlyOneCharacter() {
        SettingsManager.setSmartAltOffAfterOpening(context, true)
        modifierStateController.altLatchActive = true
        inputConnectionRecorder.textBeforeCursor = "word"
        inputConnectionRecorder.textBeforeCursorLimit = 1

        routeKeyDown(
            keyCode = KeyEvent.KEYCODE_K,
            event = keyDown(KeyEvent.KEYCODE_K),
            callbacks = TestCallbacks(modifierStateController),
            altMappingsOverride = mapOf(KeyEvent.KEYCODE_K to "\"")
        )

        assertTrue(modifierStateController.altLatchActive)
    }

    @Test
    fun smartAlt_openingQuoteAtTextStartSwitchesAltOff() {
        SettingsManager.setSmartAltOffAfterOpening(context, true)
        modifierStateController.altLatchActive = true
        inputConnectionRecorder.textBeforeCursor = ""

        routeKeyDown(
            keyCode = KeyEvent.KEYCODE_K,
            event = keyDown(KeyEvent.KEYCODE_K),
            callbacks = TestCallbacks(modifierStateController),
            altMappingsOverride = mapOf(KeyEvent.KEYCODE_K to "\"")
        )

        assertFalse(modifierStateController.altLatchActive)
    }

    @Test
    fun smartAlt_quoteAfterADeferredPunctuationSpaceOpens() {
        SettingsManager.setSpaceAfterPunctuation(context, ",")
        SettingsManager.setSmartAltOffAfterOpening(context, true)
        modifierStateController.altLatchActive = true
        inputConnectionRecorder.textBeforeCursor = "Er sagte,"
        // The comma was typed with its space deferred until more text follows
        rocks.pkb.plektra.core.DeferredPunctuationSpaceTracker.onTextCommitted(context, ",")

        routeKeyDown(
            keyCode = KeyEvent.KEYCODE_K,
            event = keyDown(KeyEvent.KEYCODE_K),
            callbacks = TestCallbacks(modifierStateController),
            altMappingsOverride = mapOf(KeyEvent.KEYCODE_K to "\"")
        )

        assertEquals("Er sagte, \"", inputConnectionRecorder.textBeforeCursor)
        assertFalse(modifierStateController.altLatchActive)
    }

    @Test
    fun smartAlt_readsNoExtraTextForABracketOrInAPasswordField() {
        fun textReadsFor(typed: String, smart: Boolean, passwordField: Boolean): Int {
            SettingsManager.setSmartAltOffAfterOpening(context, smart)
            modifierStateController.altLatchActive = true
            inputConnectionRecorder.textBeforeCursor = "say "
            inputConnectionRecorder.textBeforeCursorCalls = 0
            routeKeyDown(
                keyCode = KeyEvent.KEYCODE_K,
                event = keyDown(KeyEvent.KEYCODE_K),
                callbacks = TestCallbacks(modifierStateController),
                altMappingsOverride = mapOf(KeyEvent.KEYCODE_K to typed),
                isPasswordField = passwordField
            )
            return inputConnectionRecorder.textBeforeCursorCalls
        }

        assertEquals(textReadsFor("(", smart = false, passwordField = false), textReadsFor("(", smart = true, passwordField = false))
        assertFalse(modifierStateController.altLatchActive)
        assertEquals(textReadsFor("\"", smart = false, passwordField = true), textReadsFor("\"", smart = true, passwordField = true))
        assertTrue(modifierStateController.altLatchActive)
    }

    private fun softwareKeyDown(keyCode: Int): KeyEvent = KeyEvent(
        0L,
        EVENT_TIME,
        KeyEvent.ACTION_DOWN,
        keyCode,
        0,
        KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON,
        android.view.KeyCharacterMap.VIRTUAL_KEYBOARD,
        0,
        KeyEvent.FLAG_SOFT_KEYBOARD,
        android.view.InputDevice.SOURCE_KEYBOARD
    )

    private fun routeKeyDown(
        keyCode: Int,
        event: KeyEvent,
        callbacks: TestCallbacks,
        clearAltOnSpaceEnabled: Boolean = false,
        isNumericField: Boolean = false,
        altMappingsOverride: Map<Int, String>? = null,
        isPasswordField: Boolean = false
    ): InputEventRouter.EditableFieldRoutingResult {
        return router.routeEditableFieldKeyDown(
            keyCode = keyCode,
            event = event,
            params = buildParams(clearAltOnSpaceEnabled, isNumericField).copy(
                altMappingsOverride = altMappingsOverride,
                isPasswordField = isPasswordField
            ),
            controllers = InputEventRouter.EditableFieldKeyDownControllers(
                modifierStateController = modifierStateController,
                symLayoutController = symLayoutController,
                alternateCharacterManager = alternateCharacterManager,
                variationStateController = variationStateController,
                textInputController = TextInputController(context, modifierStateController, 500L)
            ),
            callbacks = callbacks.asRouterCallbacks()
        )
    }

    private fun buildParams(
        clearAltOnSpaceEnabled: Boolean = false,
        isNumericField: Boolean = false
    ): InputEventRouter.EditableFieldKeyDownHandlingParams {
        return InputEventRouter.EditableFieldKeyDownHandlingParams(
            inputConnection = inputConnection,
            isNumericField = isNumericField,
            isInputViewActive = true,
            shiftPressed = modifierStateController.shiftPressed,
            shiftLayerLatched = shiftLayerLatchedForTest,
            ctrlPressed = modifierStateController.ctrlPressed,
            ctrlPhysicallyPressed = modifierStateController.ctrlPhysicallyPressed,
            altPressed = modifierStateController.altPressed,
            ctrlLatchActive = modifierStateController.ctrlLatchActive,
            altLatchActive = modifierStateController.altLatchActive,
            ctrlLatchFromNavMode = modifierStateController.ctrlLatchFromNavMode,
            ctrlKeyMap = ctrlKeyMap,
            ctrlOneShot = modifierStateController.ctrlOneShot,
            altOneShot = modifierStateController.altOneShot,
            clearAltOnSpaceEnabled = clearAltOnSpaceEnabled,
            shiftOneShot = modifierStateController.shiftOneShot,
            capsLockEnabled = modifierStateController.capsLockEnabled
        )
    }

    private fun keyDown(keyCode: Int, metaState: Int = 0, flags: Int = 0): KeyEvent {
        // Explicit uptime-base time: the modifier latch compares it with the release time.
        return KeyEvent(
            0L,
            EVENT_TIME,
            KeyEvent.ACTION_DOWN,
            keyCode,
            0,
            metaState,
            KeyCharacterMap.VIRTUAL_KEYBOARD,
            0,
            flags,
            InputDevice.SOURCE_KEYBOARD
        )
    }

    private fun callbacksWithCurrentLayout(
        multiTapCommitHandler: (Int, rocks.pkb.plektra.data.layout.LayoutMapping, Boolean, InputConnection?, Boolean) -> Boolean = { _, _, _, _, _ -> false }
    ): TestCallbacks {
        return TestCallbacks(
            modifierStateController,
            mappingProvider = { key ->
                rocks.pkb.plektra.data.layout.LayoutMappingRepository.getMapping(key)
            },
            multiTapCommitHandler = multiTapCommitHandler
        )
    }

    private fun rebuildAltSymControllers() {
        alternateCharacterManager = AlternateCharacterManager(context.assets, prefs, context)
        alternateCharacterManager.reloadSymMappings()
        alternateCharacterManager.reloadSymMappings2()
        symLayoutController = SymLayoutController(context, prefs, alternateCharacterManager)
        inputConnectionRecorder.committedTexts.clear()
    }

    private fun primeAltOneShot(callbacks: TestCallbacks) {
        val altDownResult = routeKeyDown(
            keyCode = KeyEvent.KEYCODE_ALT_LEFT,
            event = keyDown(KeyEvent.KEYCODE_ALT_LEFT),
            callbacks = callbacks
        )
        assertTrue(altDownResult is InputEventRouter.EditableFieldRoutingResult.Consume)
        modifierStateController.handleAltKeyUp(KeyEvent.KEYCODE_ALT_LEFT, now = EVENT_TIME + 30L)
    }

    private class TestCallbacks(
        private val modifierStateController: ModifierStateController,
        private val mappingProvider: (Int) -> rocks.pkb.plektra.data.layout.LayoutMapping? = { null },
        private val multiTapCommitHandler: (Int, rocks.pkb.plektra.data.layout.LayoutMapping, Boolean, InputConnection?, Boolean) -> Boolean = { _, _, _, _, _ -> false },
        private val boundaryTextHandler: (String, InputConnection?) -> Boolean = { _, _ -> false }
    ) {
        var updateStatusBarCalls = 0
        var refreshStatusBarCalls = 0
        var clearAltOneShotCalls = 0
        var clearCtrlOneShotCalls = 0

        fun asRouterCallbacks(): InputEventRouter.EditableFieldKeyDownHandlingCallbacks {
            return InputEventRouter.EditableFieldKeyDownHandlingCallbacks(
                scheduleCursorRefresh = { updateStatusBarCalls++ },
                updateStatusBar = { updateStatusBarCalls++ },
                refreshStatusBar = { refreshStatusBarCalls++ },
                disableShiftOneShot = { modifierStateController.shiftOneShot = false },
                clearAltOneShot = {
                    clearAltOneShotCalls++
                    modifierStateController.altOneShot = false
                },
                clearCtrlOneShot = {
                    clearCtrlOneShotCalls++
                    modifierStateController.ctrlOneShot = false
                },
                getCharacterFromLayout = { _, _, _ -> null },
                isAlphabeticKey = { key -> key in KeyEvent.KEYCODE_A..KeyEvent.KEYCODE_Z },
                callSuper = { false },
                callSuperWithKey = { _, _ -> false },
                startSpeechRecognition = { },
                getMapping = mappingProvider,
                handleMultiTapCommit = multiTapCommitHandler,
                isLongPressSuppressed = { false },
                toggleMinimalUi = { },
                handleBoundaryText = boundaryTextHandler
            )
        }
    }

    private class RecordingInputConnection {
        var commitTextCalls = 0
        var deleteSurroundingTextCalls = 0
        var textBeforeCursor: String = ""
        private var composingStart: Int? = null
        /** Most characters the editor returns before the cursor; 0 returns null. */
        var textBeforeCursorLimit: Int = Int.MAX_VALUE
        var textBeforeCursorCalls = 0
        val committedTexts = mutableListOf<String>()
        val sentKeyEvents = mutableListOf<KeyEvent>()
        val contextMenuActions = mutableListOf<Int>()

        fun asProxy(): InputConnection {
            return Proxy.newProxyInstance(
                InputConnection::class.java.classLoader,
                arrayOf(InputConnection::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "commitText" -> {
                        commitTextCalls++
                        val text = args?.getOrNull(0)?.toString()
                        if (text != null) {
                            committedTexts += text
                            textBeforeCursor = textBeforeCursor.take(composingStart ?: textBeforeCursor.length) + text
                            composingStart = null
                        }
                        true
                    }
                    "deleteSurroundingText" -> {
                        deleteSurroundingTextCalls++
                        val before = (args?.getOrNull(0) as? Int) ?: 0
                        if (before > 0 && textBeforeCursor.isNotEmpty()) {
                            val keep = (textBeforeCursor.length - before).coerceAtLeast(0)
                            textBeforeCursor = textBeforeCursor.take(keep)
                        }
                        true
                    }
                    "sendKeyEvent" -> {
                        val event = args?.getOrNull(0) as? KeyEvent
                        if (event != null) {
                            sentKeyEvents += event
                        }
                        true
                    }
                    "performContextMenuAction" -> {
                        val id = args?.getOrNull(0) as? Int
                        if (id != null) {
                            contextMenuActions += id
                        }
                        true
                    }
                    "getTextBeforeCursor" -> {
                        textBeforeCursorCalls++
                        val n = minOf((args?.getOrNull(0) as? Int) ?: 0, textBeforeCursorLimit)
                        if (textBeforeCursorLimit == 0) null else textBeforeCursor.takeLast(n)
                    }
                    "getTextAfterCursor" -> ""
                    "setComposingRegion" -> {
                        composingStart = args?.get(0) as Int
                        true
                    }
                    "finishComposingText" -> {
                        composingStart = null
                        true
                    }
                    "getExtractedText" -> ExtractedText().apply {
                        text = textBeforeCursor
                        selectionStart = textBeforeCursor.length
                        selectionEnd = selectionStart
                    }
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

// Explicit KeyEvent-time base (uptime-like) shared by the router tests.
private const val EVENT_TIME = 5_000L
