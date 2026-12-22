package rocks.pkb.plektra.inputmethod

import android.content.Context
import android.os.Looper
import android.view.KeyEvent
import android.view.inputmethod.ExtractedText
import android.view.inputmethod.InputConnection
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.data.layout.LayoutMappingRepository
import rocks.pkb.plektra.core.DeferredPunctuationSpaceTracker
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.lang.reflect.Proxy
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AlternateCharacterManagerTest {

    private lateinit var context: Context
    private lateinit var prefs: android.content.SharedPreferences
    private var previousFrenchSpacing = false
    private var previousFrenchOnly = true
    private var previousAutoSpacePunctuation = ""

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        previousFrenchSpacing = SettingsManager.getFrenchPunctuationSpacing(context)
        previousFrenchOnly = SettingsManager.getFrenchPunctuationOnlyFrenchLayouts(context)
        previousAutoSpacePunctuation = SettingsManager.getAutoSpacePunctuation(context)
        rocks.pkb.plektra.core.AutoSpaceTracker.clear()
        LayoutMappingRepository.loadLayout(context.assets, "qwerty", context)
        prefs = context.getSharedPreferences("alt_sym_manager_tests", Context.MODE_PRIVATE)
        prefs.edit().clear().putLong("long_press_threshold", 50L).commit()
        SettingsManager.setLongPressModifier(context, "variations")
        SettingsManager.saveVariations(
            context,
            variations = mapOf(
                "u" to listOf("ü"),
                "U" to listOf("Ü")
            )
        )
    }

    @After
    fun tearDown() {
        SettingsManager.setFrenchPunctuationSpacing(context, previousFrenchSpacing)
        SettingsManager.setFrenchPunctuationOnlyFrenchLayouts(context, previousFrenchOnly)
        SettingsManager.setAutoSpacePunctuation(context, previousAutoSpacePunctuation)
        rocks.pkb.plektra.core.AutoSpaceTracker.clear()
        LayoutMappingRepository.loadLayout(context.assets, "qwerty", context)
        SettingsManager.resetVariationsToDefault(context)
        SettingsManager.setLongPressModifier(context, "alt")
        SettingsManager.setLongPressCycleNext(context, "off")
        SettingsManager.setLongPressCycleEnd(context, "stop")
        SettingsManager.setSpaceAfterPunctuation(context, "")
        DeferredPunctuationSpaceTracker.clear()
    }

    private fun pressT(
        manager: AlternateCharacterManager,
        inputConnection: InputConnection,
        shiftOneShot: Boolean = false
    ) {
        manager.handleKeyWithAltMapping(
            keyCode = KeyEvent.KEYCODE_T,
            inputConnection = inputConnection,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_T),
            capsLockEnabled = false,
            shiftOneShot = shiftOneShot,
            layoutChar = 't'
        )
    }

    private fun pressU(
        manager: AlternateCharacterManager,
        inputConnection: InputConnection,
        shiftOneShot: Boolean = false
    ) {
        manager.handleKeyWithAltMapping(
            keyCode = KeyEvent.KEYCODE_U,
            inputConnection = inputConnection,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U),
            capsLockEnabled = false,
            shiftOneShot = shiftOneShot,
            layoutChar = 'u'
        )
    }

    /** Pins SYM page 1 (emoji) for [keyCode]: [lower] unshifted, [upper] shifted or none. */
    @Suppress("UNCHECKED_CAST")
    private fun setSymPageOne(
        manager: AlternateCharacterManager,
        keyCode: Int = KeyEvent.KEYCODE_T,
        lower: String,
        upper: String?
    ) {
        fun map(name: String): MutableMap<Int, String> {
            val field = AlternateCharacterManager::class.java.getDeclaredField(name)
            field.isAccessible = true
            return field.get(manager) as MutableMap<Int, String>
        }
        map("symKeyMap")[keyCode] = lower
        if (upper == null) map("symKeyMapUppercase").remove(keyCode) else map("symKeyMapUppercase")[keyCode] = upper
    }

    private fun cycleManager(first: String, next: String, end: String): AlternateCharacterManager {
        SettingsManager.setLongPressModifier(context, first)
        SettingsManager.setLongPressCycleNext(context, next)
        SettingsManager.setLongPressCycleEnd(context, end)
        return AlternateCharacterManager(context.assets, prefs, context).apply {
            addAltKeyMapping(KeyEvent.KEYCODE_T, "(")
        }
    }

    private fun idle(ms: Long) {
        shadowOf(Looper.getMainLooper()).idleFor(ms, TimeUnit.MILLISECONDS)
    }

    @Test
    fun longPressCycle_stepsThroughShiftThenAltAndStops() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "shift", next = "alt", end = "stop")

        pressT(manager, inputConnection)
        assertEquals("t", recorder.text)
        idle(60)
        assertEquals("T", recorder.text)
        idle(50)
        assertEquals("(", recorder.text)
        idle(500)
        assertEquals("(", recorder.text)
    }

    @Test
    fun longPressCycle_altThenShiftReturnsToTypedCharacterAndStops() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "alt", next = "shift", end = "original")
        val normalCommits = mutableListOf<String>()
        manager.onNormalCharCommitted = { normalCommits += it }

        pressT(manager, inputConnection)
        idle(60)
        assertEquals("(", recorder.text)
        idle(50)
        assertEquals("T", recorder.text)
        idle(50)
        assertEquals("t", recorder.text)
        idle(500)
        assertEquals("t", recorder.text)

        manager.handleKeyUp(KeyEvent.KEYCODE_T, symKeyActive = false)
        assertEquals(listOf("t"), normalCommits)
    }

    @Test
    fun longPressCycle_loopKeepsCyclingWhileHeld() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "shift", next = "alt", end = "loop")

        pressT(manager, inputConnection)
        idle(60)
        assertEquals("T", recorder.text)
        idle(50)
        assertEquals("(", recorder.text)
        idle(50)
        assertEquals("t", recorder.text)
        idle(50)
        assertEquals("T", recorder.text)
    }

    @Test
    fun longPressCycle_earlierHeldKeyReplacementKeepsLaterHeldCycleAnchorValid() {
        // Two keys held together: when the earlier key's cycle replaces its own text, the
        // later key's already-started cycle must keep advancing instead of stopping because
        // its anchor (including the recorded prefix) went stale.
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "alt", next = "shift", end = "loop").apply {
            addAltKeyMapping(KeyEvent.KEYCODE_U, ")")
        }

        pressT(manager, inputConnection)
        pressU(manager, inputConnection)
        assertEquals("tu", recorder.text)

        // First round: T -> "(", U -> ")".
        idle(50)
        assertEquals("()", recorder.text)

        // Second round: T replaces "(" with "T", rewriting the prefix recorded in U's
        // anchor; U must still advance ")" -> "U" rather than stopping.
        idle(50)
        assertEquals("TU", recorder.text)

        manager.handleKeyUp(KeyEvent.KEYCODE_T, symKeyActive = false)
        manager.handleKeyUp(KeyEvent.KEYCODE_U, symKeyActive = false)
    }

    @Test
    fun longPressCycle_releaseKeepsShownCharacter() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "shift", next = "alt", end = "loop")
        val altInserted = mutableListOf<Char>()
        manager.onAltCharInserted = { altInserted += it }

        pressT(manager, inputConnection)
        idle(60)
        manager.handleKeyUp(KeyEvent.KEYCODE_T, symKeyActive = false)
        idle(500)

        assertEquals("T", recorder.text)
        assertEquals(listOf('T'), altInserted)
    }

    @Test
    fun longPressCycle_punctuationIsRecommittedThroughAltPathOnRelease() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        inputConnection.commitText("a ", 1)
        val manager = cycleManager(first = "shift", next = "alt", end = "stop")
        val altInserted = mutableListOf<Char>()
        manager.onAltCharInserted = { altInserted += it }

        pressT(manager, inputConnection)
        idle(110)
        assertEquals("a (", recorder.text)
        manager.handleKeyUp(KeyEvent.KEYCODE_T, symKeyActive = false)

        assertEquals("a (", recorder.text)
        assertEquals(listOf(1 to 0), recorder.deleteCalls)
        assertEquals(listOf('('), altInserted)
    }

    @Test
    fun longPressCycle_punctuationFinalizationWhenDeletionFailsDoesNotDuplicatePunctuation() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        inputConnection.commitText("a ", 1)
        val manager = cycleManager(first = "shift", next = "alt", end = "stop")
        val altInserted = mutableListOf<Char>()
        manager.onAltCharInserted = { altInserted += it }

        pressT(manager, inputConnection)
        idle(110)
        assertEquals("a (", recorder.text)
        val commitsBeforeRelease = recorder.commitAttempts
        recorder.deleteResult = false
        manager.handleKeyUp(KeyEvent.KEYCODE_T, symKeyActive = false)

        assertEquals("a (", recorder.text)
        assertTrue("rejected deletion must not report the punctuation", altInserted.isEmpty())
        assertEquals(
            "rejected deletion must not re-commit punctuation",
            commitsBeforeRelease,
            recorder.commitAttempts
        )
    }

    @Test
    fun longPressCycle_releaseAtAnotherMatchingCharacterDoesNotRecommitIt() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        inputConnection.commitText("(x", 1)
        val manager = cycleManager(first = "shift", next = "alt", end = "stop")
        val altInserted = mutableListOf<Char>()
        manager.onAltCharInserted = { altInserted += it }

        pressT(manager, inputConnection)
        idle(110)
        assertEquals("(x(", recorder.text)
        inputConnection.setSelection(1, 1)
        manager.handleKeyUp(KeyEvent.KEYCODE_T, symKeyActive = false)

        assertEquals("(x(", recorder.text)
        assertTrue(recorder.deleteCalls.isEmpty())
        assertTrue(altInserted.isEmpty())
    }

    @Test
    fun longPressCycle_changedAnchorDoesNotNotifyCommitOnRelease() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        inputConnection.commitText("a", 1)
        val manager = cycleManager(first = "shift", next = "alt", end = "stop")
        val altInserted = mutableListOf<Char>()
        manager.onAltCharInserted = { altInserted += it }

        pressT(manager, inputConnection)
        idle(110)
        recorder.replaceTextDirectly(0, 1, "b")
        manager.handleKeyUp(KeyEvent.KEYCODE_T, symKeyActive = false)

        assertEquals("b(", recorder.text)
        assertTrue(recorder.deleteCalls.isEmpty())
        assertTrue(altInserted.isEmpty())
    }

    @Test
    fun longPressCycle_boundedSnapshotStillFinalizesAtOriginalAnchor() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val prefix = "a".repeat(1000)
        inputConnection.commitText(prefix, 1)
        val manager = cycleManager(first = "shift", next = "alt", end = "stop")
        val altInserted = mutableListOf<Char>()
        manager.onAltCharInserted = { altInserted += it }

        pressT(manager, inputConnection)
        idle(110)
        recorder.honorExtractedTextHint = true
        manager.handleKeyUp(KeyEvent.KEYCODE_T, symKeyActive = false)

        assertEquals(prefix + "(", recorder.text)
        assertEquals(listOf(1 to 0), recorder.deleteCalls)
        assertEquals(listOf('('), altInserted)
    }

    @Test
    fun longPressCycle_colonRecommitIsOneBatchEditAndKeepsDeferredSpace() {
        SettingsManager.setSpaceAfterPunctuation(context, ":")
        DeferredPunctuationSpaceTracker.clear()
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        inputConnection.commitText("a", 1)
        val manager = cycleManager(first = "shift", next = "alt", end = "stop").apply {
            addAltKeyMapping(KeyEvent.KEYCODE_H, ":")
        }
        // Same as the service: a long-press character counts as committed text.
        manager.onAltCharInserted = { DeferredPunctuationSpaceTracker.onTextCommitted(context, it.toString()) }

        manager.handleKeyWithAltMapping(
            keyCode = KeyEvent.KEYCODE_H,
            inputConnection = inputConnection,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_H),
            capsLockEnabled = false,
            layoutChar = 'h'
        )
        idle(110)
        assertEquals("a:", recorder.text)
        manager.handleKeyUp(KeyEvent.KEYCODE_H, symKeyActive = false)

        assertEquals("a:", recorder.text)
        assertEquals(listOf(1 to 0), recorder.deleteCalls)
        assertEquals("delete and re-commit must share one batch edit", listOf(1), recorder.deleteBatchDepths)
        assertTrue(DeferredPunctuationSpaceTracker.isPending())
        // Anchored reads keep the whole-document request; only the final-choice check is bounded.
        assertTrue(0 in recorder.extractedHints)
        assertTrue(512 in recorder.extractedHints)

        DeferredPunctuationSpaceTracker.prepareForTextCommit(context, inputConnection, "b")
        inputConnection.commitText("b", 1)
        assertEquals("a: b", recorder.text)
    }

    @Test
    fun longPressCycle_autoCapitalizedOriginalLoopsThroughLowercase() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "shift", next = "alt", end = "loop")

        pressT(manager, inputConnection, shiftOneShot = true)
        assertEquals("T", recorder.text)
        idle(60)
        assertEquals("t", recorder.text)
        idle(50)
        assertEquals("(", recorder.text)
        idle(50)
        assertEquals("T", recorder.text)
        idle(50)
        assertEquals("t", recorder.text)
    }

    @Test
    fun longPressCycle_autoCapitalizedOriginalShiftThenSymStopsOnSym() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "shift", next = "alt", end = "stop")

        pressT(manager, inputConnection, shiftOneShot = true)
        assertEquals("T", recorder.text)
        // The first step is a real change (T -> t), not a pause on T.
        idle(60)
        assertEquals("t", recorder.text)
        idle(50)
        assertEquals("(", recorder.text)
        idle(500)
        assertEquals("(", recorder.text)
    }

    @Test
    fun longPressCycle_variationsThenShiftAddsCombinedStep() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "variations", next = "shift", end = "stop")

        pressU(manager, inputConnection)
        idle(60)
        assertEquals("ü", recorder.text)
        idle(50)
        assertEquals("U", recorder.text)
        idle(50)
        assertEquals("Ü", recorder.text)
        idle(500)
        assertEquals("Ü", recorder.text)
    }

    @Test
    fun longPressCycle_combinedStepJoinsTheLoopAndOriginal() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "variations", next = "shift", end = "loop")

        pressU(manager, inputConnection)
        idle(60)
        assertEquals("ü", recorder.text)
        idle(50)
        assertEquals("U", recorder.text)
        idle(50)
        assertEquals("Ü", recorder.text)
        idle(50)
        assertEquals("u", recorder.text)
        idle(50)
        assertEquals("ü", recorder.text)
    }

    @Test
    fun longPressCycle_autoCapitalizedOriginalCombinedStepGoesLowercase() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "variations", next = "shift", end = "stop")

        pressU(manager, inputConnection, shiftOneShot = true)
        assertEquals("U", recorder.text)
        idle(60)
        assertEquals("Ü", recorder.text)
        idle(50)
        assertEquals("u", recorder.text)
        idle(50)
        assertEquals("ü", recorder.text)
        idle(500)
        assertEquals("ü", recorder.text)
    }

    @Test
    fun longPressCycle_shiftThenSymAddsUppercaseSymStepWhenMapped() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "shift", next = "sym_emoji", end = "stop")
        setSymPageOne(manager, lower = "{", upper = "}")

        pressT(manager, inputConnection)
        idle(60)
        assertEquals("T", recorder.text)
        idle(50)
        assertEquals("{", recorder.text)
        idle(50)
        assertEquals("}", recorder.text)
        idle(500)
        assertEquals("}", recorder.text)
    }

    @Test
    fun longPressCycle_shiftThenSymWithoutUppercaseSymHasNoCombinedStep() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "shift", next = "sym_emoji", end = "original")
        setSymPageOne(manager, lower = "{", upper = null)

        pressT(manager, inputConnection)
        idle(60)
        assertEquals("T", recorder.text)
        idle(50)
        assertEquals("{", recorder.text)
        // The combined step would repeat "{", so the cycle goes back to the typed letter.
        idle(50)
        assertEquals("t", recorder.text)
        idle(500)
        assertEquals("t", recorder.text)
    }

    @Test
    fun longPressCycle_autoCapitalizedOriginalShiftThenSymCombinesWithLowercase() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "shift", next = "sym_emoji", end = "stop")
        setSymPageOne(manager, lower = "{", upper = "}")

        pressT(manager, inputConnection, shiftOneShot = true)
        assertEquals("T", recorder.text)
        idle(60)
        assertEquals("t", recorder.text)
        idle(50)
        assertEquals("}", recorder.text)
        idle(50)
        assertEquals("{", recorder.text)
    }

    @Test
    fun longPressCycle_shiftThenDeviceSymHasNoCombinedStep() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "shift", next = "alt", end = "original")

        pressT(manager, inputConnection)
        idle(60)
        assertEquals("T", recorder.text)
        idle(50)
        assertEquals("(", recorder.text)
        idle(50)
        assertEquals("t", recorder.text)
    }

    @Test
    fun longPressCycle_pairWithoutShiftKeepsTwoSteps() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "variations", next = "sym_emoji", end = "original")
        setSymPageOne(manager, keyCode = KeyEvent.KEYCODE_U, lower = "{", upper = "}")

        pressU(manager, inputConnection)
        idle(60)
        assertEquals("ü", recorder.text)
        idle(50)
        assertEquals("{", recorder.text)
        idle(50)
        assertEquals("u", recorder.text)
    }

    @Test
    fun longPressCycle_offKeepsSingleStepLongPress() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "alt", next = "off", end = "loop")

        pressT(manager, inputConnection)
        idle(60)
        assertEquals("(", recorder.text)
        idle(500)
        assertEquals("(", recorder.text)
    }

    @Test
    fun formattedCommitKeepsActualAnchorAfterLaterText() {
        SettingsManager.setLongPressModifier(context, "shift")
        val recorder = RecordingInputConnection()
        val manager = AlternateCharacterManager(context.assets, prefs, context)
        val editor = object : android.view.inputmethod.InputConnectionWrapper(recorder.asProxy(), false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean =
                super.commitText(if (text == "a") "-a" else text, newCursorPosition)
        }
        editor.commitText("123", 1)
        val a = KeyEvent.KEYCODE_A
        assertTrue(manager.handleKeyWithAltMapping(a, KeyEvent(KeyEvent.ACTION_DOWN, a), false, editor))
        editor.commitText("b", 1)
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        assertEquals("123-Ab", recorder.text)
    }

    @Test
    fun compositionMayAlreadyExistBeforeFirstSelectionCallback() {
        SettingsManager.setLongPressModifier(context, "shift")
        val recorder = RecordingInputConnection()
        val manager = AlternateCharacterManager(context.assets, prefs, context)
        val editor = recorder.asProxy()
        editor.setComposingText("draft", 1)
        val a = KeyEvent.KEYCODE_A
        assertTrue(manager.handleKeyWithAltMapping(a, KeyEvent(KeyEvent.ACTION_DOWN, a), false, editor))
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        assertEquals("A", recorder.text)
    }

    @Test
    fun keyWithoutLongPressDoesNotRequestEditorSnapshots() {
        val recorder = RecordingInputConnection()
        val manager = AlternateCharacterManager(context.assets, prefs, context)
        val a = KeyEvent.KEYCODE_A
        assertTrue(manager.handleKeyWithAltMapping(a, KeyEvent(KeyEvent.ACTION_DOWN, a), false, recorder.asProxy()))
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        assertEquals("a", recorder.text)
        assertEquals(0, recorder.extractedReads)
    }

    @Test
    fun uyghurAltLongPress_usesLayoutPunctuation() {
        SettingsManager.setLongPressModifier(context, "alt")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val manager = AlternateCharacterManager(context.assets, prefs, context)
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()

        listOf(KeyEvent.KEYCODE_N, KeyEvent.KEYCODE_V, KeyEvent.KEYCODE_J).forEach { key ->
            manager.handleKeyWithAltMapping(key, KeyEvent(KeyEvent.ACTION_DOWN, key), false, inputConnection)
            shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
            manager.handleKeyUp(key, symKeyActive = false)
        }

        assertEquals("،؟؛", recorder.text)
    }

    @Test
    fun longPress_withoutStoredThreshold_firesAfterTheSettingsDefault() {
        SettingsManager.setLongPressModifier(context, "alt")
        val unsetPrefs = context.getSharedPreferences("alt_sym_manager_tests_default", Context.MODE_PRIVATE)
        unsetPrefs.edit().clear().commit()
        val manager = AlternateCharacterManager(context.assets, unsetPrefs, context)
        manager.addAltKeyMapping(KeyEvent.KEYCODE_A, "x")
        val recorder = RecordingInputConnection()
        val defaultMs = SettingsManager.getDefaultLongPressThreshold()

        manager.handleKeyWithAltMapping(KeyEvent.KEYCODE_A, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A), false, recorder.asProxy())
        shadowOf(Looper.getMainLooper()).idleFor(defaultMs - 20L, TimeUnit.MILLISECONDS)
        assertEquals("a", recorder.text)
        shadowOf(Looper.getMainLooper()).idleFor(40L, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_A, symKeyActive = false)

        assertEquals("x", recorder.text)
    }

    @Test
    fun symLongPress_readsTheSymPageWhenItFires() {
        SettingsManager.setLongPressModifier(context, "sym_emoji")
        val manager = AlternateCharacterManager(context.assets, prefs, context)
        val recorder = RecordingInputConnection()

        manager.handleKeyWithAltMapping(KeyEvent.KEYCODE_A, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_A), false, recorder.asProxy())
        SettingsManager.setLongPressModifier(context, "sym_symbols")
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_A, symKeyActive = false)

        assertEquals(manager.getSymMappings2()[KeyEvent.KEYCODE_A], recorder.text)
    }

    /**
     * German multi-tap with an emoji long press at the default threshold, which lies inside the
     * multi-tap window: A held until 😢, released, A tapped again before the window ends.
     */
    private fun multiTapAfterEmojiLongPress(
        textBeforeCursorAvailable: Boolean,
        extractedTextAvailable: Boolean = true,
        wire: (AlternateCharacterManager, MultiTapController) -> Unit = { _, _ -> }
    ): String {
        SettingsManager.setLongPressModifier(context, "sym_emoji")
        LayoutMappingRepository.loadLayout(context.assets, "german_multitap_qwertz", context)
        val unsetPrefs = context.getSharedPreferences("alt_sym_manager_tests_default", Context.MODE_PRIVATE)
        unsetPrefs.edit().clear().commit()
        val manager = AlternateCharacterManager(context.assets, unsetPrefs, context)
        val controller = MultiTapController(android.os.Handler(Looper.getMainLooper()), MultiTapController.TIMEOUT_MS)
        wire(manager, controller)
        val recorder = RecordingInputConnection(
            extractedTextAvailable = extractedTextAvailable,
            textBeforeCursorAvailable = textBeforeCursorAvailable
        )
        val inputConnection = recorder.asProxy()
        val mapping = LayoutMappingRepository.getMapping(KeyEvent.KEYCODE_A)!!
        val emoji = manager.getSymMappings()[KeyEvent.KEYCODE_A]!!
        assertEquals(2, emoji.length)

        // As the IME does it: the tap commits, then the long press is scheduled on top.
        val first = controller.handleTap(KeyEvent.KEYCODE_A, mapping, false, inputConnection)
        manager.scheduleLongPressOnly(KeyEvent.KEYCODE_A, inputConnection, first.committedText!!, multiTap = controller)
        shadowOf(Looper.getMainLooper()).idleFor(SettingsManager.getDefaultLongPressThreshold() + 30L, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_A, symKeyActive = false)
        assertEquals(emoji, recorder.text)
        controller.handleTap(KeyEvent.KEYCODE_A, mapping, false, inputConnection)
        return recorder.text
    }

    @Test
    fun multiTapAfterEmojiLongPress_neverSplitsTheEmoji() {
        val emoji = AlternateCharacterManager(context.assets, prefs, context).getSymMappings()[KeyEvent.KEYCODE_A]

        assertEquals(emoji + "a", multiTapAfterEmojiLongPress(textBeforeCursorAvailable = true))
    }

    @Test
    fun emojiLongPress_endsTheMultiTapCycle_evenWithoutReadableText() {
        val emoji = AlternateCharacterManager(context.assets, prefs, context).getSymMappings()[KeyEvent.KEYCODE_A]

        for (extracted in listOf(true, false)) {
            val text = multiTapAfterEmojiLongPress(
                textBeforeCursorAvailable = false,
                extractedTextAvailable = extracted
            ) { manager, controller ->
                // The IME wires its multi-tap controller the same way.
                manager.onLongPressApplied = controller::endCycleFor
            }
            assertEquals(emoji + "a", text)
        }
    }

    @Test
    fun overlappingKeys_emojiLongPressIsNeverCutByTheNextTap() {
        checkUnreadableOverlap(emojiBeforeO = true)
    }

    @Test
    fun overlappingKeys_unreadableEditorKeepsBothLettersWhenOIsAlreadyAtTheCursor() {
        checkUnreadableOverlap(emojiBeforeO = false)
    }

    private fun checkUnreadableOverlap(emojiBeforeO: Boolean) {
        SettingsManager.setLongPressModifier(context, "sym_emoji")
        LayoutMappingRepository.loadLayout(context.assets, "german_multitap_qwertz", context)
        val unsetPrefs = context.getSharedPreferences("alt_sym_manager_tests_default", Context.MODE_PRIVATE)
        unsetPrefs.edit().clear().commit()
        val manager = AlternateCharacterManager(context.assets, unsetPrefs, context)
        val controller = MultiTapController(android.os.Handler(Looper.getMainLooper()), MultiTapController.TIMEOUT_MS)
        val recorder = RecordingInputConnection(extractedTextAvailable = false, textBeforeCursorAvailable = false)
        val inputConnection = recorder.asProxy()
        val mappingA = LayoutMappingRepository.getMapping(KeyEvent.KEYCODE_A)!!
        val mappingO = LayoutMappingRepository.getMapping(KeyEvent.KEYCODE_O)!!

        // As the IME does it per key down: end another key's cycle, tap, schedule the long press.
        fun press(keyCode: Int, mapping: rocks.pkb.plektra.data.layout.LayoutMapping) {
            controller.resetForNewKey(keyCode)
            val tap = controller.handleTap(keyCode, mapping, false, inputConnection)
            manager.scheduleLongPressOnly(keyCode, inputConnection, tap.committedText!!, multiTap = controller)
        }
        val emoji = checkNotNull(manager.getSymMappings()[KeyEvent.KEYCODE_A])
        assertEquals(2, emoji.length)
        assertTrue(Character.isSurrogatePair(emoji[0], emoji[1]))
        val looper = shadowOf(Looper.getMainLooper())
        val applied = mutableListOf<Int>()
        manager.onLongPressApplied = { key ->
            applied.add(key)
            controller.endCycleFor(key)
        }
        press(KeyEvent.KEYCODE_A, mappingA)
        assertEquals("a", recorder.text)
        if (emojiBeforeO) {
            // A is still held, but its own long press has already replaced the letter.
            looper.idleFor(SettingsManager.getDefaultLongPressThreshold() + 20L, TimeUnit.MILLISECONDS)
            assertEquals(emoji, recorder.text)
        } else {
            looper.idleFor(150L, TimeUnit.MILLISECONDS)
        }
        press(KeyEvent.KEYCODE_O, mappingO)
        if (!emojiBeforeO) {
            assertEquals("ao", recorder.text)
            // A's timer fires while O is down. Neither letter may be removed.
            looper.idleFor(170L, TimeUnit.MILLISECONDS)
            assertEquals("ao", recorder.text)
            assertTrue(recorder.deleteCalls.isEmpty())
        }
        manager.handleKeyUp(KeyEvent.KEYCODE_O, symKeyActive = false)
        manager.handleKeyUp(KeyEvent.KEYCODE_A, symKeyActive = false)
        assertEquals(if (emojiBeforeO) listOf(KeyEvent.KEYCODE_A) else emptyList(), applied)
        assertEquals(if (emojiBeforeO) emoji + "o" else "ao", recorder.text)
        // The second O still belongs to the current multi-tap cycle.
        press(KeyEvent.KEYCODE_O, mappingO)
        manager.handleKeyUp(KeyEvent.KEYCODE_O, symKeyActive = false)
        assertEquals(if (emojiBeforeO) emoji + "ö" else "aö", recorder.text)
    }

    @Test
    fun overlappingKeys_releasingTheNewerKeyDoesNotRestoreAnUnverifiedCursorTarget() {
        SettingsManager.setLongPressModifier(context, "shift")
        val manager = AlternateCharacterManager(context.assets, prefs, context)
        val recorder = RecordingInputConnection()
        val editor = recorder.asProxy()
        val normal = mutableListOf<String>()
        manager.onNormalCharCommitted = { normal.add(it) }
        manager.onLongPressApplied = { error("The earlier range cannot be verified") }
        for (key in listOf(KeyEvent.KEYCODE_A, KeyEvent.KEYCODE_O)) {
            manager.handleKeyWithAltMapping(key, KeyEvent(KeyEvent.ACTION_DOWN, key), false, editor)
        }
        manager.handleKeyUp(KeyEvent.KEYCODE_O, false)
        recorder.extractedTextAvailable = false
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_A, false)
        assertEquals("ao", recorder.text)
        assertEquals(listOf("o", "a"), normal)
        assertTrue(recorder.deleteCalls.isEmpty())
    }

    @Test
    fun overlappingKeys_inPlaceLongPressKeepsTheOtherKeysCycle() {
        // A readable editor: A's long press replaces its a at its anchor and leaves the o of O's
        // running cycle before the cursor, so a second O tap still cycles o to ö.
        SettingsManager.setLongPressModifier(context, "sym_emoji")
        LayoutMappingRepository.loadLayout(context.assets, "german_multitap_qwertz", context)
        val unsetPrefs = context.getSharedPreferences("alt_sym_manager_tests_default", Context.MODE_PRIVATE)
        unsetPrefs.edit().clear().commit()
        val manager = AlternateCharacterManager(context.assets, unsetPrefs, context)
        val controller = MultiTapController(android.os.Handler(Looper.getMainLooper()), MultiTapController.TIMEOUT_MS)
        // The IME wires its multi-tap controller the same way.
        manager.onAnchoredReplacement = controller::onAnchoredReplacement
        manager.onLongPressApplied = controller::endCycleFor
        val recorder = RecordingInputConnection(extractedTextAvailable = true, textBeforeCursorAvailable = true)
        val inputConnection = recorder.asProxy()
        val mappingA = LayoutMappingRepository.getMapping(KeyEvent.KEYCODE_A)!!
        val mappingO = LayoutMappingRepository.getMapping(KeyEvent.KEYCODE_O)!!
        val emoji = manager.getSymMappings()[KeyEvent.KEYCODE_A]!!

        fun press(keyCode: Int, mapping: rocks.pkb.plektra.data.layout.LayoutMapping) {
            controller.resetForNewKey(keyCode)
            val tap = controller.handleTap(keyCode, mapping, false, inputConnection)
            manager.scheduleLongPressOnly(keyCode, inputConnection, tap.committedText!!, multiTap = controller)
        }
        press(KeyEvent.KEYCODE_A, mappingA)
        shadowOf(Looper.getMainLooper()).idleFor(150L, TimeUnit.MILLISECONDS)
        // O is tapped briefly while A is still held.
        press(KeyEvent.KEYCODE_O, mappingO)
        shadowOf(Looper.getMainLooper()).idleFor(20L, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_O, symKeyActive = false)
        shadowOf(Looper.getMainLooper()).idleFor(150L, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_A, symKeyActive = false)
        assertEquals(emoji + "o", recorder.text)
        press(KeyEvent.KEYCODE_O, mappingO)
        manager.handleKeyUp(KeyEvent.KEYCODE_O, symKeyActive = false)

        assertEquals(emoji + "ö", recorder.text)
    }

    @Test
    fun multiTap_withoutReadableText_stillCycles() {
        LayoutMappingRepository.loadLayout(context.assets, "german_multitap_qwertz", context)
        val controller = MultiTapController(android.os.Handler(Looper.getMainLooper()), MultiTapController.TIMEOUT_MS)
        val recorder = RecordingInputConnection(extractedTextAvailable = false, textBeforeCursorAvailable = false)
        val mapping = LayoutMappingRepository.getMapping(KeyEvent.KEYCODE_A)!!

        controller.handleTap(KeyEvent.KEYCODE_A, mapping, false, recorder.asProxy())
        controller.handleTap(KeyEvent.KEYCODE_A, mapping, false, recorder.asProxy())

        assertEquals("ä", recorder.text)
    }

    @Test
    fun longPressAfterTapTimeoutNeedsTheOriginalLiveComposition() {
        LayoutMappingRepository.loadLayout(context.assets, "german_multitap_qwertz", context)
        SettingsManager.setLongPressModifier(context, "shift")
        val key = KeyEvent.KEYCODE_A
        val mapping = LayoutMappingRepository.getMapping(key)!!
        for (cancel in listOf(false, true)) {
            val controller = MultiTapController(android.os.Handler(Looper.getMainLooper()), 20L)
            val manager = AlternateCharacterManager(context.assets, prefs, context)
            manager.onLongPressApplied = controller::endCycleFor
            val recorder = RecordingInputConnection(extractedTextAvailable = false)
            val editor = recorder.asProxy()
            val tap = controller.handleTap(key, mapping, false, editor)
            manager.scheduleLongPressOnly(key, editor, tap.committedText!!, multiTap = controller)
            if (cancel) controller.finalizeCycle()
            shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
            manager.handleKeyUp(key, false)
            assertEquals(if (cancel) "a" else "A", recorder.text)
            assertEquals(if (cancel) 0 else 1, recorder.commitAttempts)
            assertTrue(recorder.deleteCalls.isEmpty())
            assertFalse(controller.state.active)
        }
    }

    @Test
    fun unreadableEditorWithoutCompositionKeepsThePlainTapWithoutAppendingAnAlternate() {
        LayoutMappingRepository.loadLayout(context.assets, "german_multitap_qwertz", context)
        SettingsManager.setLongPressModifier(context, "shift")
        val key = KeyEvent.KEYCODE_A
        val controller = MultiTapController(android.os.Handler(Looper.getMainLooper()), MultiTapController.TIMEOUT_MS)
        val manager = AlternateCharacterManager(context.assets, prefs, context)
        val recorder = RecordingInputConnection(extractedTextAvailable = false)
        val editor = object : android.view.inputmethod.InputConnectionWrapper(recorder.asProxy(), false) {
            override fun setComposingText(text: CharSequence?, newCursorPosition: Int) = false
        }
        val tap = controller.handleTap(key, LayoutMappingRepository.getMapping(key)!!, false, editor)
        manager.scheduleLongPressOnly(key, editor, tap.committedText!!, multiTap = controller)
        assertEquals("a", recorder.text)
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(key, false)
        assertEquals("a", recorder.text)
        assertEquals(1, recorder.commitAttempts)
        assertTrue(recorder.deleteCalls.isEmpty())
    }

    @Test
    fun shiftLongPress_replacesWholeMultiCharacterOutput() {
        SettingsManager.setLongPressModifier(context, "shift")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب")
        assertEquals("بلا", recorder.text)
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        assertEquals("بل", recorder.text)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
    }

    @Test
    fun altLongPress_replacesWholeMultiCharacterOutput() {
        SettingsManager.setLongPressModifier(context, "alt")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب") {
            addAltKeyMapping(KeyEvent.KEYCODE_L, "x")
        }
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        assertEquals("بx", recorder.text)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
    }

    @Test
    fun altLongPress_withoutExtractedTextReplacesOnlyTheComposedLetter() {
        SettingsManager.setLongPressModifier(context, "alt")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب", extractedTextAvailable = false) {
            addAltKeyMapping(KeyEvent.KEYCODE_L, "x")
        }
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        assertEquals("بx", recorder.text)
        assertTrue(recorder.deleteCalls.isEmpty())
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
    }

    @Test
    fun symLongPress_replacesWholeMultiCharacterOutput() {
        SettingsManager.setLongPressModifier(context, "sym")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب")
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        assertTrue(recorder.text, recorder.text.startsWith("ب"))
        assertTrue(recorder.text, recorder.text.length > 1)
        assertFalse(recorder.text, recorder.text.contains('ل') || recorder.text.contains('ا'))
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
    }

    private fun pressShiftedUyghurL(
        prefix: String,
        extractedTextAvailable: Boolean = true,
        configure: AlternateCharacterManager.() -> Unit = {}
    ): Pair<RecordingInputConnection, AlternateCharacterManager> {
        val recorder = RecordingInputConnection(extractedTextAvailable)
        val inputConnection = recorder.asProxy()
        inputConnection.commitText(prefix, 1)
        val manager = AlternateCharacterManager(context.assets, prefs, context).apply(configure)
        val event = KeyEvent(0L, 0L, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_L, 0, KeyEvent.META_SHIFT_ON)
        manager.handleKeyWithAltMapping(KeyEvent.KEYCODE_L, event, false, inputConnection)
        assertEquals(prefix + "لا", recorder.text)
        return recorder to manager
    }

    @Test
    fun shiftLongPress_afterLaterText_replacesAtInsertionInOneEdit() {
        SettingsManager.setLongPressModifier(context, "shift")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب")
        recorder.asProxy().commitText("د", 1)
        recorder.editsOutsideBatch = 0

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("بلد", recorder.text)
        assertEquals(3, recorder.selectionStart)
        assertEquals(3, recorder.selectionEnd)
        assertEquals(0, recorder.editsOutsideBatch)
        assertTrue(recorder.deleteCalls.isEmpty())
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
    }

    @Test
    fun altLongPress_afterLaterText_replacesAtInsertion() {
        SettingsManager.setLongPressModifier(context, "alt")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "") {
            addAltKeyMapping(KeyEvent.KEYCODE_L, "😀")
        }
        recorder.asProxy().commitText("د", 1)

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("😀د", recorder.text)
        assertEquals(3, recorder.selectionStart)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
    }

    @Test
    fun shiftLongPress_withCursorMovedBeforeInsertion_changesNothing() {
        SettingsManager.setLongPressModifier(context, "shift")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val committedNormally = mutableListOf<String>()
        val (recorder, manager) = pressShiftedUyghurL(prefix = "😀") {
            onNormalCharCommitted = { committedNormally += it }
        }
        recorder.asProxy().setSelection(2, 2)

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("😀لا", recorder.text)
        assertEquals(2, recorder.selectionStart)
        assertTrue(recorder.deleteCalls.isEmpty())
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
        assertEquals(listOf("لا"), committedNormally)
    }

    @Test
    fun altLongPress_withChangedInsertion_changesNothing() {
        SettingsManager.setLongPressModifier(context, "alt")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب") {
            addAltKeyMapping(KeyEvent.KEYCODE_L, "x")
        }
        recorder.replaceTextDirectly(1, 3, "دد")

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("بدد", recorder.text)
        assertTrue(recorder.deleteCalls.isEmpty())
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
    }

    @Test
    fun altLongPress_withoutExtractedText_usesTextBeforeCursor() {
        SettingsManager.setLongPressModifier(context, "alt")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب", extractedTextAvailable = false) {
            addAltKeyMapping(KeyEvent.KEYCODE_L, "x")
        }
        recorder.textBeforeCursorAvailable = true
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        assertEquals("بx", recorder.text)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
    }

    @Test
    fun altLongPress_withoutExtractedText_keepsTextWhenCursorTextDiffers() {
        SettingsManager.setLongPressModifier(context, "alt")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "😀", extractedTextAvailable = false) {
            addAltKeyMapping(KeyEvent.KEYCODE_L, "x")
        }
        recorder.textBeforeCursorAvailable = true
        recorder.asProxy().setSelection(2, 2)

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("😀لا", recorder.text)
        assertTrue(recorder.deleteCalls.isEmpty())
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
    }

    @Test
    fun shiftLongPress_whenEditorRejectsReplacement_insertsNothing() {
        SettingsManager.setLongPressModifier(context, "shift")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val committedNormally = mutableListOf<String>()
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب") {
            onNormalCharCommitted = { committedNormally += it }
        }
        recorder.asProxy().commitText("د", 1)
        recorder.composingRegionResult = false

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("بلاد", recorder.text)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
        assertEquals(listOf("لا"), committedNormally)
    }

    @Test
    fun rejectedInitialCommitCannotArmALongPressAgainstAnExistingIdenticalSuffix() {
        SettingsManager.setLongPressModifier(context, "alt")
        val key = KeyEvent.KEYCODE_A
        for ((snapshot, readable) in listOf(true to true, false to true, false to false)) {
            for (repeat in listOf(false, true)) {
                val recorder = RecordingInputConnection(snapshot, readable)
                val editor = recorder.asProxy()
                val manager = AlternateCharacterManager(context.assets, prefs, context).apply {
                    addAltKeyMapping(key, ":")
                    onBoundaryTextRequested = { _, _ -> false }
                    onLongPressApplied = { error("Rejected key triggered a replacement") }
                    onAltCharInserted = { error("Rejected key reported an alternate") }
                    onNormalCharCommitted = { error("Rejected key reported a normal commit") }
                }
                fun press() = assertTrue(manager.handleKeyWithAltMapping(
                    key, KeyEvent(KeyEvent.ACTION_DOWN, key), false, editor
                ))
                if (repeat) press() else editor.commitText("a", 1)
                assertEquals("a", recorder.text)
                recorder.commitResult = false
                press()
                val plainAttempts = if (repeat && !snapshot) 1 else 2
                val composingAttempts = if (snapshot) 0 else if (repeat) 2 else 1
                assertEquals(plainAttempts, recorder.commitAttempts)
                assertEquals(composingAttempts, recorder.composingAttempts)
                // Only the second 'a' was refused. The editor would accept deletion and a colon.
                recorder.commitResult = true
                shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
                assertTrue(manager.handleKeyUp(key, symKeyActive = false))
                assertFalse(manager.hasPendingPress(key))
                assertEquals("a", recorder.text)
                assertEquals(plainAttempts, recorder.commitAttempts)
                assertEquals(composingAttempts, recorder.composingAttempts)
                assertTrue(recorder.deleteCalls.isEmpty())
                assertTrue(recorder.composingRegions.isEmpty())
            }
        }
    }

    @Test
    fun rejectedDirectAltCommitDoesNotReportAnInsertionOrFallThrough() {
        val manager = AlternateCharacterManager(context.assets, prefs, context)
        val recorder = RecordingInputConnection().apply { commitResult = false }
        manager.onAltCharInserted = { error("Editor refused the mapped text") }
        val key = KeyEvent.KEYCODE_A
        assertTrue(manager.handleAltCombination(key, recorder.asProxy(), null, mapOf(key to "x")) { _, _ ->
            error("Must not retry the key")
        })
        assertEquals(1, recorder.commitAttempts)
        assertEquals("", recorder.text)
    }

    @Test
    fun altLongPress_whenEditorRejectsDeletion_replacesWithoutDeleting() {
        SettingsManager.setFrenchPunctuationSpacing(context, false)
        SettingsManager.setLongPressModifier(context, "alt")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب") {
            addAltKeyMapping(KeyEvent.KEYCODE_L, "?")
            onBoundaryTextRequested = { _, _ -> false }
        }
        recorder.deleteResult = false
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, false)
        assertEquals("ب?", recorder.text)
        assertEquals(listOf(1 to 3), recorder.composingRegions)
        assertTrue(recorder.deleteCalls.isEmpty())
    }

    @Test
    fun altLongPress_whenEditorRejectsComposingRegion_insertsNothing() {
        SettingsManager.setLongPressModifier(context, "alt")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب") {
            addAltKeyMapping(KeyEvent.KEYCODE_L, "?")
            onBoundaryTextRequested = { _, _ -> false }
        }
        recorder.composingRegionResult = false
        val attempts = recorder.commitAttempts

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("بلا", recorder.text)
        assertEquals(attempts, recorder.commitAttempts)
        assertTrue(recorder.deleteCalls.isEmpty())
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
    }

    @Test
    fun shiftLongPress_whenEditorRejectsCommit_keepsTextAndReportsNormalCommit() {
        SettingsManager.setLongPressModifier(context, "shift")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val committedNormally = mutableListOf<String>()
        val alternates = mutableListOf<Char>()
        val (recorder, manager) = pressShiftedUyghurL(prefix = "") {
            onNormalCharCommitted = { committedNormally += it }
            onAltCharInserted = { alternates += it }
        }
        recorder.commitResult = false

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)

        assertEquals("لا", recorder.text)
        assertTrue(recorder.deleteCalls.isEmpty())
        assertEquals(listOf("لا"), committedNormally)
        assertTrue(alternates.isEmpty())
    }

    @Test
    fun shiftLongPress_afterLaterText_whenEditorRejectsCommit_leavesNoComposingRegion() {
        SettingsManager.setLongPressModifier(context, "shift")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "")
        val inputConnection = recorder.asProxy()
        inputConnection.commitText("د", 1)
        recorder.commitResult = false

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        assertEquals("لاد", recorder.text)

        recorder.commitResult = true
        inputConnection.commitText("ب", 1)
        assertEquals("لادب", recorder.text)
        assertEquals(4, recorder.selectionStart)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
    }

    @Test
    fun shiftLongPress_whenCommitThrows_closesComposingRegionAndBatch() {
        SettingsManager.setLongPressModifier(context, "shift")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, _) = pressShiftedUyghurL(prefix = "")
        val inputConnection = recorder.asProxy()
        inputConnection.commitText("د", 1)
        recorder.commitThrows = true

        runCatching { shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS) }

        assertEquals(0, recorder.batchDepth)
        recorder.commitThrows = false
        inputConnection.commitText("ب", 1)
        assertEquals("لادب", recorder.text)
    }

    @Test
    fun shiftLongPress_withoutExtractedText_readableEmptyTextBeforeCursorChangesNothing() {
        SettingsManager.setLongPressModifier(context, "shift")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val committedNormally = mutableListOf<String>()
        val (recorder, manager) = pressShiftedUyghurL(prefix = "", extractedTextAvailable = false) {
            onNormalCharCommitted = { committedNormally += it }
        }
        recorder.textBeforeCursorAvailable = true
        recorder.asProxy().setSelection(0, 0)

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)

        assertEquals("لا", recorder.text)
        assertTrue(recorder.deleteCalls.isEmpty())
        assertEquals(listOf("لا"), committedNormally)
    }

    @Test
    fun shiftLongPress_withoutReadableText_keepsTheOriginalWhenReplacementIsRejected() {
        SettingsManager.setLongPressModifier(context, "shift")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val committedNormally = mutableListOf<String>()
        val alternates = mutableListOf<Char>()
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب", extractedTextAvailable = false) {
            onNormalCharCommitted = { committedNormally += it }
            onLongPressApplied = { error("Refused replacement activated long press") }
            onAltCharInserted = { alternates += it }
        }
        val attempts = recorder.commitAttempts
        recorder.commitResult = false

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)

        assertEquals(attempts + 1, recorder.commitAttempts)
        assertEquals("بلا", recorder.text)
        assertTrue(recorder.deleteCalls.isEmpty())
        assertEquals(listOf("لا"), committedNormally)
        assertTrue(alternates.isEmpty())
    }

    @Test
    fun altLongPress_replacesSurrogatePairBeforeLaterText() {
        SettingsManager.setLongPressModifier(context, "alt")
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = AlternateCharacterManager(context.assets, prefs, context).apply {
            addAltKeyMapping(KeyEvent.KEYCODE_E, "x")
        }
        inputConnection.commitText("a😀", 1)
        manager.scheduleLongPressOnly(KeyEvent.KEYCODE_E, inputConnection, "😀")
        inputConnection.commitText("b", 1)

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("axb", recorder.text)
        assertEquals(3, recorder.selectionStart)
        manager.handleKeyUp(KeyEvent.KEYCODE_E, symKeyActive = false)
    }

    @Test
    fun disconnectCancelsOnlyTheRemovedKeyboardsTimersIncludingMultiTap() {
        SettingsManager.setLongPressModifier(context, "shift")
        val manager = AlternateCharacterManager(context.assets, prefs, context)
        val recorder = RecordingInputConnection()
        val editor = recorder.asProxy()
        val a = KeyEvent.KEYCODE_A
        val b = KeyEvent.KEYCODE_B
        val c = KeyEvent.KEYCODE_C
        val applied = mutableListOf<Int>()
        manager.onLongPressApplied = { applied.add(it) }
        manager.onNormalCharCommitted = { error("Disconnect must not simulate key-up") }
        fun down(key: Int, device: Int) {
            val event = KeyEvent(100L, 100L, KeyEvent.ACTION_DOWN, key, 0, 0, device, 0)
            manager.handleKeyWithAltMapping(key, event, false, editor)
        }
        down(a, 42)
        editor.commitText("b", 1)
        manager.scheduleLongPressOnly(b, editor, "b", deviceId = 42)
        down(c, 43)
        assertEquals("abc", recorder.text)
        manager.cancelDevicePresses(42)
        assertFalse(manager.hasPendingPress(a))
        assertFalse(manager.hasPendingPress(b))
        assertTrue(manager.hasPendingPress(c))
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        assertEquals("abC", recorder.text)
        assertEquals(listOf(c), applied)
        assertFalse(manager.handleKeyUp(a, false))
        assertFalse(manager.handleKeyUp(b, false))
        assertTrue(manager.handleKeyUp(c, false))
    }

    @Test
    fun shiftLongPress_onOverlappingKeys_replacesEachInsertion() {
        SettingsManager.setLongPressModifier(context, "shift")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب")
        manager.handleKeyWithAltMapping(
            KeyEvent.KEYCODE_D, KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_D), false, recorder.asProxy()
        )
        assertEquals("بلاد", recorder.text)

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("بلژ", recorder.text)
        assertEquals(3, recorder.selectionStart)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, symKeyActive = false)
        manager.handleKeyUp(KeyEvent.KEYCODE_D, symKeyActive = false)
    }

    @Test
    fun variationsLongPress_replacesFirstCharacterUsingComposingRegion() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = AlternateCharacterManager(context.assets, prefs, context)

        val consumed = manager.handleKeyWithAltMapping(
            keyCode = KeyEvent.KEYCODE_U,
            inputConnection = inputConnection,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U),
            capsLockEnabled = false,
            shiftOneShot = false,
            layoutChar = 'u'
        )

        assertTrue(consumed)
        assertEquals("u", recorder.text)

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("ü", recorder.text)
        assertEquals(listOf(0 to 1), recorder.composingRegions)
        assertEquals(emptyList<Pair<Int, Int>>(), recorder.deleteCalls)
    }

    @Test
    fun variationsLongPress_replacesOriginalCharacterAndPreservesLaterInput() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = AlternateCharacterManager(context.assets, prefs, context)

        manager.handleKeyWithAltMapping(
            keyCode = KeyEvent.KEYCODE_U,
            inputConnection = inputConnection,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U),
            capsLockEnabled = false,
            layoutChar = 'u'
        )
        inputConnection.commitText("3", 1)

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("ü3", recorder.text)
        assertEquals(2, recorder.selectionStart)
        assertEquals(2, recorder.selectionEnd)
        assertEquals(listOf(0 to 1), recorder.composingRegions)
        assertEquals(emptyList<Pair<Int, Int>>(), recorder.deleteCalls)
    }

    @Test
    fun variationsLongPress_preservesLaterInputForShiftedCharacter() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = AlternateCharacterManager(context.assets, prefs, context)

        manager.handleKeyWithAltMapping(
            keyCode = KeyEvent.KEYCODE_U,
            inputConnection = inputConnection,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U),
            capsLockEnabled = false,
            shiftOneShot = true,
            layoutChar = 'u'
        )
        inputConnection.commitText("3", 1)

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("Ü3", recorder.text)
        assertEquals(2, recorder.selectionStart)
        assertEquals(2, recorder.selectionEnd)
    }

    @Test
    fun variationsLongPress_doesNotTouchLaterInputWhenOriginalCharacterChanged() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = AlternateCharacterManager(context.assets, prefs, context)

        manager.handleKeyWithAltMapping(
            keyCode = KeyEvent.KEYCODE_U,
            inputConnection = inputConnection,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U),
            capsLockEnabled = false,
            layoutChar = 'u'
        )
        inputConnection.commitText("3", 1)
        recorder.replaceTextDirectly(0, 1, "x")

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("x3", recorder.text)
        assertEquals(emptyList<Pair<Int, Int>>(), recorder.composingRegions)
        assertEquals(emptyList<Pair<Int, Int>>(), recorder.deleteCalls)
    }

    @Test
    fun variationsLongPress_withoutAnchorDoesNotReplaceLaterInput() {
        val recorder = RecordingInputConnection(extractedTextAvailable = false)
        val inputConnection = recorder.asProxy()
        val manager = AlternateCharacterManager(context.assets, prefs, context)

        manager.handleKeyWithAltMapping(
            keyCode = KeyEvent.KEYCODE_U,
            inputConnection = inputConnection,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_U),
            capsLockEnabled = false,
            layoutChar = 'u'
        )
        inputConnection.commitText("3", 1)
        recorder.extractedTextAvailable = true

        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)

        assertEquals("u3", recorder.text)
        assertEquals(emptyList<Pair<Int, Int>>(), recorder.composingRegions)
        assertEquals(emptyList<Pair<Int, Int>>(), recorder.deleteCalls)
    }

    @Test
    fun altMappedPunctuationIsOfferedToBoundaryHandlerBeforeDirectCommit() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        inputConnection.commitText("teh", 1)
        val requested = mutableListOf<String>()
        val manager = AlternateCharacterManager(context.assets, prefs, context).apply {
            onBoundaryTextRequested = { text, connection ->
                requested += text
                connection.commitText("?", 1)
                true
            }
        }

        val handled = manager.handleAltCombination(
            keyCode = KeyEvent.KEYCODE_X,
            inputConnection = inputConnection,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_X),
            mappingsOverride = mapOf(KeyEvent.KEYCODE_X to "?"),
            defaultHandler = { _, _ -> false }
        )

        assertTrue(handled)
        assertEquals(listOf("?"), requested)
        assertEquals("teh?", recorder.text)
    }

    @Test
    fun altMappedApostropheRemainsAnInWordCharacter() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        inputConnection.commitText("l", 1)
        val requested = mutableListOf<String>()
        val manager = AlternateCharacterManager(context.assets, prefs, context).apply {
            onBoundaryTextRequested = { text, _ ->
                requested += text
                true
            }
        }

        val handled = manager.handleAltCombination(
            keyCode = KeyEvent.KEYCODE_S,
            inputConnection = inputConnection,
            event = KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_S),
            mappingsOverride = mapOf(KeyEvent.KEYCODE_S to "'"),
            defaultHandler = { _, _ -> false }
        )

        assertTrue(handled)
        assertTrue(requested.isEmpty())
        assertEquals("l'", recorder.text)
    }

    @Test
    fun shiftLongPress_autoCapitalizedLetterTogglesToLowercase() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "shift", next = "off", end = "stop")

        // Auto-capitalization arrives as a one-shot Shift on the typed letter.
        pressT(manager, inputConnection, shiftOneShot = true)
        assertEquals("T", recorder.text)
        idle(60)
        assertEquals("t", recorder.text)
        idle(500)
        assertEquals("t", recorder.text)
    }

    @Test
    fun shiftLongPress_lowercaseLetterStillGivesUppercase() {
        val recorder = RecordingInputConnection()
        val inputConnection = recorder.asProxy()
        val manager = cycleManager(first = "shift", next = "off", end = "stop")

        pressT(manager, inputConnection)
        idle(60)
        assertEquals("T", recorder.text)
    }


    @Test
    fun shiftLongPress_togglesGermanMultiTapCharactersWithoutChangingTheLetter() {
        assertMultiTapCasePairs("german_multitap_qwertz", listOf(
            Triple(KeyEvent.KEYCODE_A, "ä", "Ä"),
            Triple(KeyEvent.KEYCODE_O, "ö", "Ö"),
            Triple(KeyEvent.KEYCODE_U, "ü", "Ü"),
            Triple(KeyEvent.KEYCODE_S, "ß", "ẞ")
        ))
    }

    @Test
    fun shiftLongPress_preservesTurkishMultiTapCasePairs() {
        assertMultiTapCasePairs("turkish_multitap", listOf(
            Triple(KeyEvent.KEYCODE_I, "i", "İ"),
            Triple(KeyEvent.KEYCODE_I, "ı", "I"),
            Triple(KeyEvent.KEYCODE_I, "î", "Î"),
            Triple(KeyEvent.KEYCODE_S, "ş", "Ş")
        ))
    }

    private fun assertMultiTapCasePairs(layoutName: String, pairs: List<Triple<Int, String, String>>) {
        val previousLayout = LayoutMappingRepository.getLayout()
        try {
            LayoutMappingRepository.loadLayout(context.assets, layoutName, context)
            SettingsManager.setLongPressModifier(context, "shift")
            for ((keyCode, lower, upper) in pairs) {
                for ((typed, expected) in listOf(lower to upper, upper to lower)) {
                    val recorder = RecordingInputConnection()
                    val inputConnection = recorder.asProxy()
                    val manager = AlternateCharacterManager(context.assets, prefs, context)
                    inputConnection.commitText(typed, 1)
                    manager.scheduleLongPressOnly(keyCode, inputConnection, typed)
                    shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
                    assertEquals("$layoutName: $typed", expected, recorder.text)
                    manager.handleKeyUp(keyCode, symKeyActive = false)
                }
            }
        } finally {
            LayoutMappingRepository.setLayout(previousLayout)
        }
    }

    private class RecordingInputConnection(
        var extractedTextAvailable: Boolean = true,
        var textBeforeCursorAvailable: Boolean = false
    ) {
        var extractedReads = 0
        var commitAttempts = 0
        var composingAttempts = 0
        var composingRegionResult = true
        var deleteResult = true
        var commitResult = true
        var commitThrows = false
        var batchDepth = 0
            private set
        /** Text edits made while no batch edit was open. */
        var editsOutsideBatch = 0
        val extractedHints = mutableListOf<Int>()
        var honorExtractedTextHint = false
        var text: String = ""
        var selectionStart: Int = 0
            private set
        var selectionEnd: Int = 0
            private set
        private var composingStart: Int = -1
        private var composingEnd: Int = -1
        val composingRegions = mutableListOf<Pair<Int, Int>>()
        val deleteCalls = mutableListOf<Pair<Int, Int>>()
        val deleteBatchDepths = mutableListOf<Int>()

        fun replaceTextDirectly(start: Int, end: Int, replacement: String) {
            text = text.replaceRange(start, end, replacement)
            val lengthDelta = replacement.length - (end - start)
            selectionStart += lengthDelta
            selectionEnd += lengthDelta
        }

        // One editor, one connection: the manager tells editors apart by connection identity.
        private val proxy: InputConnection by lazy { createProxy() }

        fun asProxy(): InputConnection = proxy

        private fun createProxy(): InputConnection {
            return Proxy.newProxyInstance(
                InputConnection::class.java.classLoader,
                arrayOf(InputConnection::class.java)
            ) { _, method, args ->
                if (method.name == "commitText") commitAttempts++
                if (method.name == "setComposingText") composingAttempts++
                if (method.name in setOf("commitText", "deleteSurroundingText", "setComposingRegion", "setSelection") &&
                    batchDepth == 0
                ) {
                    editsOutsideBatch++
                }
                when (method.name) {
                    "commitText", "setComposingText" -> if (commitThrows) {
                        throw IllegalStateException("editor gone")
                    } else if (!commitResult) false else {
                        val committed = args?.getOrNull(0)?.toString().orEmpty()
                        if (composingStart >= 0 && composingEnd >= composingStart) {
                            text = text.replaceRange(composingStart, composingEnd, committed)
                            selectionStart = composingStart + committed.length
                            selectionEnd = selectionStart
                            composingStart = -1
                            composingEnd = -1
                        } else {
                            text = text.substring(0, selectionStart) +
                                committed +
                                text.substring(selectionEnd)
                            selectionStart += committed.length
                            selectionEnd = selectionStart
                        }
                        if (method.name == "setComposingText") {
                            composingStart = selectionStart - committed.length
                            composingEnd = selectionStart
                        }
                        true
                    }
                    "setComposingRegion" -> if (!composingRegionResult) false else {
                        composingStart = args?.getOrNull(0) as Int
                        composingEnd = args.getOrNull(1) as Int
                        composingRegions += composingStart to composingEnd
                        true
                    }
                    "deleteSurroundingText" -> {
                        val before = args?.getOrNull(0) as Int
                        val after = args.getOrNull(1) as Int
                        deleteCalls += before to after
                        if (!deleteResult) return@newProxyInstance false
                        deleteBatchDepths += batchDepth
                        val start = (selectionStart - before).coerceAtLeast(0)
                        val end = (selectionEnd + after).coerceAtMost(text.length)
                        val selected = text.substring(selectionStart, selectionEnd)
                        text = text.substring(0, start) + selected + text.substring(end)
                        selectionStart = start
                        selectionEnd = start + selected.length
                        true
                    }
                    "finishComposingText" -> {
                        composingStart = -1
                        composingEnd = -1
                        true
                    }
                    "setSelection" -> {
                        selectionStart = args?.getOrNull(0) as Int
                        selectionEnd = args.getOrNull(1) as Int
                        true
                    }
                    "beginBatchEdit" -> {
                        batchDepth++
                        true
                    }
                    "endBatchEdit" -> {
                        if (batchDepth > 0) batchDepth--
                        batchDepth > 0
                    }
                    "getTextBeforeCursor" -> if (textBeforeCursorAvailable) {
                        val length = args?.getOrNull(0) as Int
                        text.substring((selectionStart - length).coerceAtLeast(0), selectionStart)
                    } else {
                        null
                    }
                    "getExtractedText" -> if (extractedTextAvailable) {
                        extractedReads++
                        val hint = (args?.getOrNull(0) as? android.view.inputmethod.ExtractedTextRequest)
                            ?.hintMaxChars ?: 0
                        extractedHints += hint
                        val start = if (honorExtractedTextHint && hint > 0) {
                            (selectionStart - hint).coerceAtLeast(0)
                        } else 0
                        ExtractedText().apply {
                            this.text = this@RecordingInputConnection.text.substring(start)
                            startOffset = start
                            selectionStart = this@RecordingInputConnection.selectionStart - start
                            selectionEnd = this@RecordingInputConnection.selectionEnd - start
                        }
                    } else {
                        null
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

    @Test
    fun longPress_frenchSpacingRejectedCommit_doesNotReportAlternate() {
        SettingsManager.setLongPressModifier(context, "alt")
        SettingsManager.setFrenchPunctuationSpacing(context, true)
        SettingsManager.setFrenchPunctuationOnlyFrenchLayouts(context, false)
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val alternates = mutableListOf<Char>()
        val normal = mutableListOf<String>()
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب") {
            addAltKeyMapping(KeyEvent.KEYCODE_L, "?")
            onBoundaryTextRequested = { _, _ -> false }
            onAltCharInserted = { alternates += it }
            onNormalCharCommitted = { normal += it }
        }
        recorder.textBeforeCursorAvailable = true
        val attemptsBeforeReplacement = recorder.commitAttempts
        recorder.commitResult = false
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, false)
        assertEquals("بلا", recorder.text)
        assertTrue(recorder.deleteCalls.isEmpty())
        assertEquals(listOf("لا"), normal)
        assertTrue("Rejected French punctuation reported as alternate: $alternates", alternates.isEmpty())
        assertEquals("only the handled replacement commit is attempted",
            attemptsBeforeReplacement + 1, recorder.commitAttempts)
    }

    @Test
    fun longPress_autoSpaceRejectedCommit_doesNotReportAlternate() {
        SettingsManager.setLongPressModifier(context, "alt")
        SettingsManager.setFrenchPunctuationSpacing(context, false)
        SettingsManager.setAutoSpacePunctuation(context, "?")
        LayoutMappingRepository.loadLayout(context.assets, "uyghur", context)
        val alternates = mutableListOf<Char>()
        val (recorder, manager) = pressShiftedUyghurL(prefix = "ب ") {
            addAltKeyMapping(KeyEvent.KEYCODE_L, "?")
            onBoundaryTextRequested = { _, _ -> false }
            onAltCharInserted = { alternates += it }
        }
        rocks.pkb.plektra.core.AutoSpaceTracker.markAutoSpace()
        recorder.textBeforeCursorAvailable = true
        val attemptsBeforeReplacement = recorder.commitAttempts
        recorder.commitResult = false
        shadowOf(Looper.getMainLooper()).idleFor(60, TimeUnit.MILLISECONDS)
        manager.handleKeyUp(KeyEvent.KEYCODE_L, false)
        assertEquals("ب لا", recorder.text)
        assertEquals(listOf(1 to 4), recorder.composingRegions)
        assertTrue(rocks.pkb.plektra.core.AutoSpaceTracker.isPending())
        assertTrue(recorder.deleteCalls.isEmpty())
        assertTrue("Rejected auto-space punctuation reported as alternate: $alternates", alternates.isEmpty())
        assertEquals("only the handled replacement commit is attempted",
            attemptsBeforeReplacement + 1, recorder.commitAttempts)
    }

}
