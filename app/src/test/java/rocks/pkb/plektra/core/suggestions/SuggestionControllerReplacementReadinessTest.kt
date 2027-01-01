package rocks.pkb.plektra.core.suggestions

import android.content.Context
import android.os.Looper
import android.text.InputType
import android.view.inputmethod.EditorInfo
import rocks.pkb.plektra.core.InputContextState
import android.view.KeyEvent
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.AutoCorrector
import rocks.pkb.plektra.inputmethod.PhysicalKeyboardInputMethodService
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.awaitCancellation
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SuggestionControllerReplacementReadinessTest {

    private lateinit var context: Context
    private val controllers = mutableListOf<SuggestionController>()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        SettingsManager.getPreferences(context).edit().clear().commit()
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("en"))
        AutoCorrector.loadCorrections(context.assets, context)
    }

    @After
    fun tearDown() {
        controllers.forEach(SuggestionController::destroy)
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @Test
    fun switchingToALoadingSecondaryDictionaryReadsTheActiveEditorWhenReady() {
        checkPreloadedLanguageSwitch(readyBeforeSwitch = false, changeEditor = false)
    }

    @Test
    fun switchingAfterTheSecondaryDictionaryLoadedRefreshesOnlyOnce() {
        checkPreloadedLanguageSwitch(readyBeforeSwitch = true, changeEditor = false)
    }

    @Test
    fun switchingToALoadingSecondaryDictionaryRemembersOnlyTheNewEditor() {
        checkPreloadedLanguageSwitch(readyBeforeSwitch = false, changeEditor = true)
    }

    private fun checkPreloadedLanguageSwitch(readyBeforeSwitch: Boolean, changeEditor: Boolean) {
        val germanWords = FakeDictionaryRepository().apply {
            isReady = false
            addTestEntry("Fahrrad", 180)
            addTestEntry("Reifen", 180)
            addTestEntry("Wechsel", 180)
            addTestEntry("Stadtplan", 180)
        }
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val loaded = CountDownLatch(1)
        val german = object : DictionaryRepository by germanWords {
            @Volatile override var isReady = false
            @Volatile override var isLoadStarted = false
            override suspend fun loadIfNeeded() {
                isLoadStarted = true
                started.countDown()
                if (!release.await(5, TimeUnit.SECONDS)) return
                germanWords.isReady = true
                isReady = true
                loaded.countDown()
            }
        }
        val english = FakeDictionaryRepository().apply { isReady = true }
        val seen = mutableListOf<String>()
        val controller = SuggestionController(
            context, context.assets,
            settingsProvider = { SuggestionSettings(starterWordsEnabled = false, compoundSuggestionsEnabled = true) },
            onSuggestionsUpdated = { list -> list.firstOrNull()?.let { seen.add(it.candidate) } },
            currentLocale = Locale.ENGLISH,
            activeSuggestionLocalesProvider = { listOf(Locale.ENGLISH, Locale.GERMAN) },
            dictionaryRepositoryFactory = { _, _, _, locale, _ -> if (locale.language == "de") german else english }
        ).also { controllers.add(it) }
        val main = shadowOf(Looper.getMainLooper())
        try {
            controller.preloadDictionary()
            assertTrue(started.await(2, TimeUnit.SECONDS))
            if (readyBeforeSwitch) {
                release.countDown()
                assertTrue(loaded.await(2, TimeUnit.SECONDS))
                main.idle()
            }
            controller.updateLocale(Locale.GERMAN)
            controller.readInitialContext(ReplacementEditor(context, "Fahrradreifenwechs"))
            if (changeEditor) {
                controller.onInputFinished()
                controller.readInitialContext(ReplacementEditor(context, "Stadtpla"))
            }
            release.countDown()
            assertTrue(loaded.await(2, TimeUnit.SECONDS))
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            // Drain the worker's publication before advancing the fallback timer.
            // Advancing virtual time while the real worker is still running can
            // force the empty timeout result even when the dictionary is ready.
            while (seen.isEmpty() && System.nanoTime() < until) {
                main.idle()
                Thread.sleep(5)
            }
            main.idleFor(100, TimeUnit.MILLISECONDS)
            assertEquals(listOf(if (changeEditor) "Stadtplan" else "Fahrradreifenwechsel"), seen)
        } finally {
            release.countDown()
        }
    }

    @Test
    fun cursorAndSuggestionReadsUseOnePrefixPerUpdate() {
        val controller = newController(
            ControlledDictionaryRepository(ready = true, loadFails = false),
            experimentalSuggestionsEnabled = true,
            suggestionsEnabled = true
        )
        val reads = mutableListOf<Int>()
        val input = object : ReplacementEditor(context, "keyboard ") {
            override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence? {
                reads.add(n)
                return super.getTextBeforeCursor(n, flags)
            }
        }
        controller.onSuggestionCommitted(input)
        assertEquals(listOf(128), reads)
        reads.clear()
        controller.onCursorMoved(input)
        shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
        assertEquals(listOf(128), reads)
        assertEquals("keyboard ", input.text)
    }

    @Test
    fun cursorReadsRetryWithShortContextWhenLongReadsAreUnavailable() {
        val controller = newController(
            ControlledDictionaryRepository(ready = true, loadFails = false),
            experimentalSuggestionsEnabled = true,
            suggestionsEnabled = true
        )
        val reads = mutableListOf<Int>()
        val input = object : ReplacementEditor(context, "keyboard ") {
            override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence? {
                reads.add(n)
                return if (n > 64) null else super.getTextBeforeCursor(n, flags)
            }
        }
        controller.onSuggestionCommitted(input)
        assertEquals(listOf(128, 64), reads)
        reads.clear()
        controller.onCursorMoved(input)
        shadowOf(Looper.getMainLooper()).idleFor(150, TimeUnit.MILLISECONDS)
        assertEquals(listOf(128, 1), reads)
        assertEquals("keyboard ", input.text)
    }

    @Test
    fun spaceUsesOnePreCommitWordReadAndStillVerifiesTheInsertion() {
        val controller = newController(
            ControlledDictionaryRepository(ready = false, loadFails = false),
            experimentalSuggestionsEnabled = false,
            suggestionsEnabled = false
        )
        val before = mutableListOf<Int>()
        val after = mutableListOf<Int>()
        val input = object : ReplacementEditor(context, "keyboard") {
            override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence? {
                if (text == "keyboard") before.add(n) else after.add(n)
                return super.getTextBeforeCursor(n, flags)
            }
        }
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).committed)
        assertEquals("keyboard ", input.text)
        assertEquals(listOf(128), before)
        assertTrue(2 in after)
    }

    @Test
    fun builtInReplacementDoesNotWaitForDictionaryWhenSuggestionsAreDisabled() {
        val repository = ControlledDictionaryRepository(ready = false, loadFails = false)
        val controller = newController(
            repository,
            experimentalSuggestionsEnabled = false,
            suggestionsEnabled = false
        )
        val input = ReplacementEditor(context, "im")

        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertTrue(result.replaced)
        assertEquals("I'm ", input.text)
    }

    @Test
    fun customReplacementDoesNotWaitForDictionaryWhenSuggestionsAreDisabled() {
        SettingsManager.saveCustomAutoCorrections(context, "en", mapOf("brb" to "be right back"))
        AutoCorrector.loadCorrections(context.assets, context)
        val controller = newController(
            ControlledDictionaryRepository(ready = false, loadFails = false),
            experimentalSuggestionsEnabled = false,
            suggestionsEnabled = false
        )
        val input = ReplacementEditor(context, "brb")

        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertTrue(result.replaced)
        assertEquals("be right back ", input.text)
    }

    @Test
    fun replacementSurvivesDictionaryLoadFailure() {
        val controller = newController(
            ControlledDictionaryRepository(ready = false, loadFails = true),
            experimentalSuggestionsEnabled = false,
            suggestionsEnabled = false
        )
        val input = ReplacementEditor(context, "ill")

        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertTrue(result.replaced)
        assertEquals("I'll ", input.text)
    }

    @Test
    fun warmDictionaryUsesTheSameExactReplacementPath() {
        val controller = newController(
            ControlledDictionaryRepository(ready = true, loadFails = false),
            experimentalSuggestionsEnabled = false,
            suggestionsEnabled = false
        )
        val input = ReplacementEditor(context, "didnt")

        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertTrue(result.replaced)
        assertEquals("didn't ", input.text)
    }

    @Test
    fun suggestionsEnabledOnlyAddsTrackerUpdatesAndDoesNotChangeReplacementSemantics() {
        val controller = newController(
            ControlledDictionaryRepository(ready = false, loadFails = false),
            experimentalSuggestionsEnabled = true,
            suggestionsEnabled = true
        )
        val input = ReplacementEditor(context, "ill")
        "ill".forEach { controller.onCharacterCommitted(it.toString(), input) }

        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertTrue(result.replaced)
        assertEquals("I'll ", input.text)
    }

    @Test
    fun multipleBoundariesRemainIndependentWhileDictionaryIsLoading() {
        val controller = newController(
            ControlledDictionaryRepository(ready = false, loadFails = false),
            experimentalSuggestionsEnabled = false,
            suggestionsEnabled = false
        )
        val input = ReplacementEditor(context, "im")

        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).replaced)
        input.appendFromEditor("ill")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).replaced)

        assertEquals("I'm I'll ", input.text)
    }

    @Test
    fun readinessTransitionDoesNotChangeExactReplacementSemantics() {
        val repository = ControlledDictionaryRepository(ready = false, loadFails = false)
        val controller = newController(
            repository,
            experimentalSuggestionsEnabled = false,
            suggestionsEnabled = false
        )
        val input = ReplacementEditor(context, "im")

        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).replaced)
        repository.isReady = true
        input.appendFromEditor("didnt")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).replaced)

        assertEquals("I'm didn't ", input.text)
    }

    @Test
    fun replacementWorksImmediatelyAfterControllerRebind() {
        newController(
            ControlledDictionaryRepository(ready = true, loadFails = false),
            experimentalSuggestionsEnabled = true,
            suggestionsEnabled = true
        ).destroy()
        val reboundController = newController(
            ControlledDictionaryRepository(ready = false, loadFails = false),
            experimentalSuggestionsEnabled = false,
            suggestionsEnabled = false
        )
        val input = ReplacementEditor(context, "ill")

        val result = reboundController.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertTrue(result.replaced)
        assertEquals("I'll ", input.text)
    }

    @Test
    fun enterBoundaryDoesNotWaitForDictionaryReadiness() {
        val controller = newController(
            ControlledDictionaryRepository(ready = false, loadFails = false),
            experimentalSuggestionsEnabled = false,
            suggestionsEnabled = false
        )
        val input = ReplacementEditor(context, "didnt")

        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_ENTER, null, input)

        assertTrue(result.replaced)
        assertEquals("didn't\n", input.text)
    }

    @Test
    fun disabledLanguageDoesNotCreateAnEnglishReplacement() {
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("de"))
        AutoCorrector.loadCorrections(context.assets, context)
        val controller = newController(
            ControlledDictionaryRepository(ready = false, loadFails = false),
            experimentalSuggestionsEnabled = false,
            suggestionsEnabled = false
        )
        val input = ReplacementEditor(context, "im")

        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertFalse(result.replaced)
        assertEquals("im ", input.text)
    }

    private fun correctionController(
        primary: Locale = Locale.GERMAN,
        dictionaries: Map<Locale, DictionaryRepository> = mapOf(primary to FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("Problem", 220)
        }),
        personalized: () -> Boolean = { true },
        showStrip: Boolean = true
    ): SuggestionController = SuggestionController(
        context, context.assets,
        settingsProvider = {
            SuggestionSettings(
                textReplacementsEnabled = false, autoReplaceOnSpaceEnter = true,
                personalizationEnabled = personalized(), compoundAutocorrectEnabled = true, suggestionsEnabled = showStrip
            )
        },
        onSuggestionsUpdated = {},
        currentLocale = primary,
        activeSuggestionLocalesProvider = { dictionaries.keys.toList() },
        dictionaryRepositoryFactory = { _, _, _, locale, _ -> dictionaries.getValue(locale) }
    ).also { controllers += it }

    private fun SuggestionController.finishWord(input: ReplacementEditor, enter: Boolean = false): Boolean {
        val key = if (enter) KeyEvent.KEYCODE_ENTER else KeyEvent.KEYCODE_SPACE
        val result = onBoundaryKey(key, null, input)
        assertTrue(result.committed)
        return result.replaced
    }

    @Test
    fun caseCorrectionHonorsAllBundledLanguagesAndNeverCreatesAnAcronym() {
        val dictionaries = listOf(Locale.GERMAN, Locale.ENGLISH).associateWith { locale ->
            AndroidDictionaryRepository(context, context.assets, UserDictionaryStore(), locale).also { repo ->
                kotlinx.coroutines.runBlocking(kotlinx.coroutines.Dispatchers.IO) { repo.loadIfNeeded() }
                assertTrue(repo.isReady)
            }
        }
        assertTrue(dictionaries.getValue(Locale.GERMAN).containsSpelling("AS"))
        assertTrue(dictionaries.getValue(Locale.ENGLISH).containsSpelling("as"))
        for (primary in dictionaries.keys) {
            val both = correctionController(primary, dictionaries)
            val only = correctionController(primary, mapOf(primary to dictionaries.getValue(primary)))
            for (enter in listOf(false, true)) {
                for (word in listOf("as", "As", "AS", "problem", "ist")) {
                    val input = ReplacementEditor(context, word)
                    assertFalse("$primary $word", both.finishWord(input, enter))
                    assertEquals(word + if (enter) "\n" else " ", input.text)
                }
                val input = ReplacementEditor(context, "as")
                assertFalse(only.finishWord(input, enter))
                assertEquals("as" + if (enter) "\n" else " ", input.text)
            }
        }
    }

    @Test
    fun loadingSecondaryDictionaryDefersPrimaryCaseCorrection() {
        val loaded = CountDownLatch(1)
        val secondary = object : DictionaryRepository by FakeDictionaryRepository() {
            @Volatile override var isReady = false
            override suspend fun loadIfNeeded() {
                isReady = true
                loaded.countDown()
            }
        }
        val primary = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("Problem", 200)
        }
        val controller = correctionController(
            dictionaries = mapOf(Locale.GERMAN to primary, Locale.ENGLISH to secondary),
            showStrip = false
        )
        val input = ReplacementEditor(context, "problem")
        assertFalse(controller.finishWord(input))
        assertEquals("problem ", input.text)
        assertTrue(loaded.await(2, TimeUnit.SECONDS))
        input.appendFromEditor("problem")
        assertTrue(controller.finishWord(input))
        assertEquals("problem Problem ", input.text)
    }

    @Test
    fun undoSurvivesTypingAndReloadAndOnlyASecondIndependentOverridePersists() {
        val controller = correctionController()
        val editor = ReplacementEditor(context, "problem")
        assertTrue(controller.finishWord(editor))
        assertEquals("Problem ", editor.text)
        assertTrue(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, editor))
        assertEquals("problem", editor.text)
        assertFalse(controller.finishWord(editor))
        for (word in listOf("test", "problem")) {
            for (letter in word) {
                editor.appendFromEditor(letter.toString())
                controller.onCharacterCommitted(letter.toString(), editor)
            }
            assertFalse(controller.finishWord(editor))
        }
        assertEquals("problem test problem ", editor.text)
        controller.reloadDictionaries()
        controller.onInputFinished(endSession = false)
        assertFalse(controller.finishWord(ReplacementEditor(context, "problem")))

        controller.onInputFinished()
        val next = ReplacementEditor(context, "problem")
        assertTrue(controller.finishWord(next, enter = true))
        assertTrue(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, next))
        controller.onInputFinished()
        val restarted = correctionController()
        assertFalse(restarted.finishWord(ReplacementEditor(context, "problem")))
        assertTrue(correctionController(personalized = { false }).finishWord(ReplacementEditor(context, "problem")))
        val prefs = context.getSharedPreferences(AutoReplaceExceptions.FILE, Context.MODE_PRIVATE)
        assertFalse(prefs.all.toString().contains("problem", ignoreCase = true))
        SettingsManager.resetAutoReplaceExceptions(context)
        assertTrue(prefs.all.isEmpty())
        assertTrue(restarted.finishWord(ReplacementEditor(context, "problem")))
    }

    @Test
    fun manualRetypingMustRestoreTheOriginalAtTheSamePosition() {
        val controller = correctionController()
        val input = ReplacementEditor(context, "ein problem")
        assertTrue(controller.finishWord(input))
        input.appendFromEditor("problem")
        assertTrue(controller.finishWord(input))
        assertEquals("ein Problem Problem ", input.text)
        val start = "ein Problem ".length
        input.field.setSelection(start, input.text.length)
        controller.onSelectionChanged(input, start, input.text.length)
        for (letter in "problem") {
            assertTrue(input.commitText(letter.toString(), 1))
            controller.onCharacterCommitted(letter.toString(), input)
        }
        assertFalse(controller.finishWord(input))
        assertEquals("ein Problem problem ", input.text)
        assertFalse(controller.finishWord(ReplacementEditor(context, "problem")))
        controller.onInputFinished()

        val next = ReplacementEditor(context, "problem")
        assertTrue(controller.finishWord(next))
        assertTrue(next.deleteSurroundingText(next.text.length, 0))
        next.appendFromEditor("problem")
        assertFalse(controller.finishWord(next, enter = true))
        controller.onInputFinished()
        assertFalse(correctionController().finishWord(ReplacementEditor(context, "problem")))
    }

    @Test
    fun privateOrDisabledPersonalizationAndAddressPartsNeverConfirmAnException() {
        var personalized = false
        val controller = correctionController(personalized = { personalized })
        for (prefix in listOf("", "mail@", "https://", "")) {
            personalized = prefix.isNotEmpty()
            val input = ReplacementEditor(context, prefix + "problem")
            val replaced = controller.finishWord(input)
            if (prefix.isEmpty()) assertTrue(replaced)
            if (replaced) {
                assertTrue(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, input))
                assertFalse(controller.finishWord(input))
            }
            controller.onInputFinished()
        }
        assertTrue(context.getSharedPreferences(AutoReplaceExceptions.FILE, Context.MODE_PRIVATE).all.isEmpty())
        personalized = true
        assertTrue(controller.finishWord(ReplacementEditor(context, "problem")))
    }

    @Test
    fun restrictedFieldsSuppressReplacementAndPrivateEditorsDoNotTeachTheService() {
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("Problem", 220)
        }
        val field = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT }
        val password = EditorInfo().apply { inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD }
        for (restricted in listOf(InputContextState.fromEditorInfo(password), InputContextState.fromEditorInfo(field, true))) {
            val controller = newServiceSettingsController(repository, restricted)
            assertFalse(controller.finishWord(ReplacementEditor(context, "problem")))
        }
        field.imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        val privateController = newServiceSettingsController(repository, InputContextState.fromEditorInfo(field))
        repeat(2) {
            val input = ReplacementEditor(context, "problem")
            assertTrue(privateController.finishWord(input))
            assertTrue(privateController.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, input))
            privateController.onInputFinished()
        }
        assertTrue(context.getSharedPreferences(AutoReplaceExceptions.FILE, Context.MODE_PRIVATE).all.isEmpty())
        val normal = newServiceSettingsController(repository)
        assertTrue(normal.finishWord(ReplacementEditor(context, "problem")))
        SettingsManager.setAutoReplaceOnSpaceEnter(context, false)
        assertFalse(normal.finishWord(ReplacementEditor(context, "problem")))
    }

    @Test
    fun explicitZeroDistanceProtectsEvenDictionaryCaseCorrections() {
        SettingsManager.setMaxAutoReplaceDistance(context, 0)
        SettingsManager.setAutoReplaceOnSpaceEnter(context, true)
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("Problem", 220)
        }
        val controller = newServiceSettingsController(repository)
        val input = ReplacementEditor(context, "problem")
        assertFalse(controller.finishWord(input))
        assertEquals("problem ", input.text)
    }

    @Test
    fun readinessIndependentReplacementStillSupportsUndoWhenSuggestionsAreEnabled() {
        val controller = newController(
            ControlledDictionaryRepository(ready = false, loadFails = false),
            experimentalSuggestionsEnabled = true,
            suggestionsEnabled = true,
            autoReplaceOnSpaceEnter = true
        )
        val input = ReplacementEditor(context, "im")

        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).replaced)
        assertTrue(controller.handleBackspaceUndo(KeyEvent.KEYCODE_DEL, input))

        assertEquals("im", input.text)
    }

    @Test
    fun replacementWhileRepositoryIsUnreadyIsIndependentOfBothSuggestionToggles() {
        val combinations = listOf(
            false to false,
            false to true,
            true to false,
            true to true
        )

        combinations.forEach { (experimentalEnabled, normalEnabled) ->
            val repository = ControlledDictionaryRepository(ready = false, loadFails = false)
            val controller = newController(
                repository = repository,
                experimentalSuggestionsEnabled = experimentalEnabled,
                suggestionsEnabled = normalEnabled
            )
            val input = ReplacementEditor(context, "didnt")

            val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

            val combination =
                "experimental_suggestions_enabled=$experimentalEnabled, suggestions_enabled=$normalEnabled"
            assertTrue(combination, result.replaced)
            assertEquals(combination, "didn't ", input.text)
            assertFalse(combination, repository.isReady)
        }
    }

    @Test
    fun replacementIsImmediateWhileBlockedDictionaryLoadRemainsCancellable() {
        val repository = BlockingDictionaryRepository()
        val controller = newController(
            repository = repository,
            experimentalSuggestionsEnabled = false,
            suggestionsEnabled = true
        )
        val input = ReplacementEditor(context, "im")

        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertTrue(result.replaced)
        assertEquals("I'm ", input.text)
        assertTrue(repository.awaitLoadStarted())

        controller.destroy()

        assertTrue(repository.awaitLoadCancellation())
        assertFalse(repository.isReady)
    }

    @Test
    fun serviceKeepsDictionaryCorrectionOffWhileExperimentalSuggestionsAreOff() {
        SettingsManager.setAutoCorrectEnabled(context, false)
        SettingsManager.setAutoReplaceOnSpaceEnter(context, true)
        SettingsManager.setExperimentalSuggestionsEnabled(context, false)
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("word", frequency = 250, source = SuggestionSource.MAIN)
        }
        val controller = newServiceSettingsController(repository)
        val input = ReplacementEditor(context, "wird")

        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertFalse(result.replaced)
        assertEquals("wird ", input.text)
    }

    @Test
    fun serviceCorrectsFromTheDictionaryOnceExperimentalSuggestionsAreOn() {
        SettingsManager.setAutoCorrectEnabled(context, false)
        SettingsManager.setAutoReplaceOnSpaceEnter(context, true)
        SettingsManager.setExperimentalSuggestionsEnabled(context, true)
        val repository = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("word", frequency = 250, source = SuggestionSource.MAIN)
        }
        val controller = newServiceSettingsController(repository)
        val input = ReplacementEditor(context, "wird")

        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertTrue(result.replaced)
        assertEquals("word ", input.text)
    }

    @Test
    fun spaceKeepsKnownDutchCompoundDespiteMoreFrequentParts() {
        assertKnownWordSurvivesSpace(
            language = "nl",
            sentence = "Mijn fiets staat in de fietsenstalling",
            primaryWords = listOf("fiets", "fietsen", "stalling", "fietsenstalling"),
            englishWords = listOf("stalling")
        )
    }

    @Test
    fun spaceKeepsEnglishMeetingWhenOnlyTheSecondaryDictionaryKnowsIt() {
        assertKnownWordSurvivesSpace(
            language = "pt",
            sentence = "Hoje temos um meeting",
            primaryWords = listOf("momento"),
            englishWords = listOf("meetings", "meeting")
        )
    }

    @Test
    fun secondaryGermanProtectsHandballAtSpaceBeforeAnyWorkerResult() {
        for (repairs in listOf(false, true)) {
            val english = FakeDictionaryRepository().apply {
                isReady = true
                addTestEntry("handbell", 240)
            }
            val german = FakeDictionaryRepository().apply {
                isReady = true
                addTestEntry("Hand", 180)
                addTestEntry("Ball", 180)
            }
            var languages = listOf(Locale.ENGLISH, Locale.GERMAN)
            val controller = SuggestionController(
                context, context.assets,
                settingsProvider = {
                    SuggestionSettings(
                        autoReplaceOnSpaceEnter = true,
                        compoundSuggestionsEnabled = false,
                        compoundAutocorrectEnabled = repairs
                    )
                },
                onSuggestionsUpdated = {},
                currentLocale = Locale.ENGLISH,
                activeSuggestionLocalesProvider = { languages },
                dictionaryRepositoryFactory = { _, _, _, locale, _ ->
                    if (locale.language == "de") german else english
                }
            )
            controllers.add(controller)
            fun checkSpace(word: String, expected: String) {
                val input = ReplacementEditor(context, "We play $word")
                val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)
                assertEquals("repairs=$repairs, languages=$languages", "We play $expected ", input.text)
                assertTrue(result.committed)
                assertEquals(word != expected, result.replaced)
            }

            checkSpace("Handball", "Handball")
            checkSpace("Handbxll", "Handbell")
            languages = listOf(Locale.ENGLISH)
            checkSpace("Handball", "Handbell")
        }
    }

    @Test
    fun englishContextKeepsGermanCompoundSuggestionsWithGermanPrimary() {
        checkCompoundSwitch(Locale.GERMAN, Locale.ENGLISH)
    }

    @Test
    fun englishContextKeepsGermanCompoundSuggestionsWithGermanSecondary() {
        checkCompoundSwitch(Locale.ENGLISH, Locale.GERMAN)
    }

    @Test
    fun ambiguousMeetingKeepsLocalCompletionWithoutWaitingForModel() {
        checkCompoundSwitch(Locale.GERMAN, Locale.ENGLISH, "Fahrradreifenwechs" to "Fahrradreifenwechsel")
    }

    @Test
    fun ambiguousMeetingKeepsLocalDeepRepairWithoutWaitingForModel() {
        checkCompoundSwitch(Locale.GERMAN, Locale.ENGLISH,
            "Fahrradreifenwechselterimn" to "Fahrradreifenwechseltermin")
    }

    @Test
    fun blockedLeadingRepairRetainsVetoDespiteUnblockedFullWord() {
        checkMixedVeto("Handballspielzeut", "Handballspielzeut", expectRerank = false)
    }

    @Test
    fun unprotectedCorrectionStillReachesModelAndReplacesAtSpace() {
        checkMixedVeto("Schulzeot", "Schulzeit", expectRerank = true)
    }

    @Test
    fun slowModelPublishesLocalCompoundOnceWithoutPromotingItAtSpace() {
        checkCompoundDeadline(timeout = true)
    }

    @Test
    fun fastModelCanStillReorderLocalCompounds() {
        checkCompoundDeadline(timeout = false)
    }

    @Test
    fun editorSwitchDiscardsBothLocalFallbackAndLateModelResult() {
        checkCompoundDeadline(timeout = true, switchEditor = true)
    }

    @Test
    fun timeoutVetoesEvenACompoundAboveTheLocalReplacementThreshold() {
        checkCompoundDeadline(timeout = true, typed = "Handballspielzeut")
    }

    @Test
    fun deadlineDuringLocalLookupDoesNotRunTheRepairAgainOnSpace() {
        val dictionary = FakeDictionaryRepository().apply {
            isReady = true
            for (part in listOf("Handball", "Spiel", "Zeit", "Zelt")) addTestEntry(part, 255)
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val headLookups = java.util.concurrent.atomic.AtomicInteger()
        val repo = object : DictionaryRepository by dictionary {
            override fun symSpellLookupExtended(
                term: String, maxSuggestions: Int, usePersonalization: Boolean,
                includeSuffixIndex: Boolean, maxEditDistance: Int
            ): List<SymSpell.SuggestItem> {
                if (term == "zeut" && headLookups.incrementAndGet() == 1) {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                }
                return dictionary.symSpellLookupExtended(
                    term, maxSuggestions, usePersonalization, includeSuffixIndex, maxEditDistance
                )
            }
        }
        val publications = mutableListOf<List<SuggestionResult>>()
        val controller = SuggestionController(
            context, context.assets,
            onSuggestionsUpdated = { publications += it },
            settingsProvider = {
                SuggestionSettings(
                    textReplacementsEnabled = false, autoReplaceOnSpaceEnter = true,
                    compoundSuggestionsEnabled = true, compoundAutocorrectEnabled = true
                )
            },
            currentLocale = Locale.GERMAN,
            dictionaryRepositoryFactory = { _, _, _, _, _ -> repo }
        ).also { controllers.add(it) }
        val typed = "Handballspielzeut"
        val input = ReplacementEditor(context, typed)
        try {
            controller.onCharacterCommitted(typed, input)
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            publications.clear()
            shadowOf(Looper.getMainLooper()).idleFor(controller.epochCoordinator.computeDeadlineMs + 1, TimeUnit.MILLISECONDS)
            assertEquals(1, publications.size)
            val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)
            assertTrue(result.committed)
            assertFalse(result.replaced)
            assertEquals("$typed ", input.text)
            assertEquals(1, headLookups.get())
        } finally {
            release.countDown()
        }
    }

    @Test
    fun timeoutPreservesWinningWholeWordDespiteWeakerCompound() {
        checkCompoundDeadline(timeout = true, typed = "Bundesstaxt", expected = "Bundesstaat")
    }

    private fun checkCompoundDeadline(
        timeout: Boolean,
        switchEditor: Boolean = false,
        typed: String = "Handballspielzeot",
        expected: String = typed
    ) {
        val german = FakeDictionaryRepository().apply {
            isReady = true
            for (part in listOf("Handball", "Spiel", "Zeit", "Zelt")) addTestEntry(part, 255)
            addTestEntry("Bundes", 111)
            addTestEntry("Stadt", 158)
            addTestEntry("Bundesstaat", 116)
        }
        val foreign = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("meeting", 140)
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val finished = CountDownLatch(1)
        val calls = java.util.concurrent.atomic.AtomicInteger()
        var local = emptyList<String>()
        val model = object : ContextLanguageModelReranker {
            override val isReady = true
            override fun rerankCandidates(
                session: AnalysisSessionContext, typed: String,
                candidates: List<WordCorrectionCandidate>, deadlineMs: Long
            ): List<WordCorrectionCandidate> {
                calls.incrementAndGet()
                local = candidates.map { it.word }
                entered.countDown()
                if (timeout) release.await(3, TimeUnit.SECONDS)
                finished.countDown()
                return candidates.reversed()
            }
        }
        var editor = 1L
        val published = mutableListOf<List<String>>()
        val controller = SuggestionController(
            context, context.assets,
            settingsProvider = {
                SuggestionSettings(
                    textReplacementsEnabled = false, autoReplaceOnSpaceEnter = true,
                    compoundSuggestionsEnabled = true, compoundAutocorrectEnabled = true,
                    neuralLmRerankEnabled = true
                )
            },
            onSuggestionsUpdated = { published.add(it.map { item -> item.candidate }) },
            currentLocale = Locale.GERMAN,
            activeSuggestionLocalesProvider = { listOf(Locale.GERMAN, Locale.ENGLISH, Locale.FRENCH) },
            dictionaryRepositoryFactory = { _, _, _, locale, _ ->
                if (locale.language == "de") german else foreign
            },
            editorSessionGenerationProvider = { editor },
            contextLmReranker = model
        ).also { controllers.add(it) }
        val input = ReplacementEditor(context, "meeting")
        controller.onCharacterCommitted("meeting", input)
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).committed)
        input.appendFromEditor(typed)
        controller.onCharacterCommitted(typed, input)
        val main = shadowOf(Looper.getMainLooper())
        val epoch = controller.epochCoordinator
        try {
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            if (expected != typed) {
                assertEquals(expected, local.first())
                assertTrue("Missing competing compound: $local", "Bundesstadt" in local)
            } else {
                assertTrue(local.containsAll(listOf("Handballspielzeit", "Handballspielzelt")))
            }
            published.clear()
            if (switchEditor) editor++
            if (timeout) {
                main.idleFor(epoch.computeDeadlineMs + 1, TimeUnit.MILLISECONDS)
                if (switchEditor) assertTrue(published.isEmpty())
                else assertEquals(listOf(local), published)
            }
        } finally {
            release.countDown()
        }
        assertTrue(finished.await(2, TimeUnit.SECONDS))
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
        while (!timeout && published.isEmpty() && System.nanoTime() < until) {
            main.idle()
            Thread.sleep(5)
        }
        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertEquals(1, calls.get())
        if (switchEditor) {
            assertTrue(published.isEmpty())
            assertTrue(controller.currentSuggestions().isEmpty())
        } else {
            assertEquals(listOf(if (timeout) local else local.reversed()), published)
            if (timeout) {
                val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)
                assertTrue(result.committed)
                assertEquals(expected != typed, result.replaced)
                assertEquals("meeting $expected ", input.text)
            }
        }
    }

    private fun checkMixedVeto(typed: String, expected: String, expectRerank: Boolean) {
        val german = FakeDictionaryRepository().apply {
            isReady = true
            for (part in listOf("Hand", "Ball", "Spiel", "Zeit")) addTestEntry(part, 255)
            addTestEntry("Handballspielzelt", 1)
            addTestEntry("Schulzeit", 185)
            addTestEntry("Schulzelt", 5)
        }
        val foreign = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("meeting", 140)
        }
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val model = object : ContextLanguageModelReranker {
            override val isReady = true
            override fun rerankCandidates(
                session: AnalysisSessionContext, typed: String,
                candidates: List<WordCorrectionCandidate>, deadlineMs: Long
            ): List<WordCorrectionCandidate> {
                entered.countDown()
                if (!expectRerank) release.await(3, TimeUnit.SECONDS)
                return candidates
            }
        }
        val controller = SuggestionController(
            context, context.assets,
            settingsProvider = {
                SuggestionSettings(
                    textReplacementsEnabled = false, autoReplaceOnSpaceEnter = true,
                    compoundSuggestionsEnabled = true, compoundAutocorrectEnabled = true,
                    neuralLmRerankEnabled = true
                )
            },
            onSuggestionsUpdated = {},
            currentLocale = Locale.GERMAN,
            activeSuggestionLocalesProvider = { listOf(Locale.GERMAN, Locale.ENGLISH, Locale.FRENCH) },
            dictionaryRepositoryFactory = { _, _, _, locale, _ ->
                if (locale.language == "de") german else foreign
            },
            contextLmReranker = model
        ).also { controllers.add(it) }
        val input = ReplacementEditor(context, "meeting")
        controller.onCharacterCommitted("meeting", input)
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).committed)
        input.appendFromEditor(typed)
        controller.onCharacterCommitted(typed, input)
        val coordinator = controller.epochCoordinator
        val epoch = coordinator.currentEpoch
        val main = shadowOf(Looper.getMainLooper())
        try {
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (coordinator.lastCommittedEpoch < epoch && System.nanoTime() < until) {
                if (!expectRerank && entered.count == 0L) {
                    // Hold inference across the fallback without relying on wall-clock timing.
                    main.idleFor(coordinator.computeDeadlineMs + 1, TimeUnit.MILLISECONDS)
                } else {
                    main.idle()
                }
                Thread.sleep(5)
            }
            assertEquals(epoch, coordinator.lastCommittedEpoch)
            val strip = controller.currentSuggestions().map { it.candidate }
            val boundary = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)
            assertTrue(boundary.committed)
            assertEquals("meeting $expected ", input.text)
            assertEquals(typed != expected, boundary.replaced)
            assertEquals(expectRerank, entered.count == 0L)
            if (!expectRerank) {
                assertTrue("Mixed candidates missing: $strip", strip.containsAll(
                    listOf("Handballspielzeit", "Handballspielzelt")
                ))
            }
        } finally {
            release.countDown()
        }
    }

    private fun checkCompoundSwitch(
        primary: Locale,
        secondary: Locale,
        ambiguousCase: Pair<String, String>? = null
    ) {
        // With two matches the preceding word cannot uniquely select English.
        val french = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("meeting", 140)
        }
        val languages = if (ambiguousCase == null) listOf(primary, secondary)
            else listOf(primary, secondary, Locale.FRENCH)
        val german = FakeDictionaryRepository().apply {
            isReady = true
            for (part in listOf("Fahrrad", "Reifen", "Wechsel", "Termin", "Planung", "Schutz", "Zeit", "Raum")) {
                addTestEntry(part, 180)
            }
            addTestEntry("wechselte", 225)
            addTestEntry("sechs", 220)
        }
        val english = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("cloud", 210)
            addTestEntry("meeting", 170)
        }
        val cases = if (ambiguousCase != null) listOf(ambiguousCase) else listOf(
            "Fahrradreifenwechs" to "Fahrradreifenwechsel",
            "Fahrradreifenwechselterimn" to "Fahrradreifenwechseltermin"
        )
        for ((typed, target) in cases) {
            val reranked = CountDownLatch(1)
            val predicted = CountDownLatch(1)
            var route: AnalysisSessionContext? = null
            val model = object : ContextLanguageModelReranker {
                override val isReady = true
                override fun predictNextWords(
                    session: AnalysisSessionContext, maxSuggestions: Int,
                    multiWordPolicy: MultiWordSlotPolicy, deadlineMs: Long
                ): List<SuggestionResult> {
                    route = session
                    predicted.countDown()
                    return emptyList()
                }

                override fun rerankCandidates(
                    session: AnalysisSessionContext, typed: String,
                    candidates: List<WordCorrectionCandidate>, deadlineMs: Long
                ): List<WordCorrectionCandidate> {
                    reranked.countDown()
                    return candidates
                }
            }
            val controller = SuggestionController(
                context, context.assets,
                settingsProvider = {
                    SuggestionSettings(
                        textReplacementsEnabled = false,
                        starterWordsEnabled = false,
                        autoReplaceOnSpaceEnter = true,
                        compoundSuggestionsEnabled = true,
                        compoundAutocorrectEnabled = true,
                        neuralLmRerankEnabled = true
                    )
                },
                onSuggestionsUpdated = {},
                currentLocale = primary,
                activeSuggestionLocalesProvider = { languages },
                dictionaryRepositoryFactory = { _, _, _, locale, _ ->
                    when (locale.language) {
                        "de" -> german
                        "fr" -> french
                        else -> english
                    }
                },
                contextLmReranker = model
            ).also { controllers.add(it) }
            val input = ReplacementEditor(context, "meeting")
            controller.onCharacterCommitted("meeting", input)
            assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).committed)
            assertTrue(predicted.await(2, TimeUnit.SECONDS))
            assertEquals(if (ambiguousCase == null) Locale.ENGLISH else Locale.GERMAN, route?.locale)
            assertEquals("meeting", route?.precedingText)

            input.appendFromEditor(typed)
            controller.onCharacterCommitted(typed, input)
            val epoch = controller.epochCoordinator.currentEpoch
            val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
            while (controller.epochCoordinator.lastCommittedEpoch < epoch && System.nanoTime() < until) {
                shadowOf(Looper.getMainLooper()).idle()
                Thread.sleep(5)
            }
            assertEquals(epoch, controller.epochCoordinator.lastCommittedEpoch)
            val strip = controller.currentSuggestions()
            assertTrue("$primary: $typed -> $strip", strip.any {
                it.kind == SuggestionKind.CURRENT_WORD && it.candidate == target
            })
            if (ambiguousCase != null) {
                assertEquals(target, strip.first().candidate)
                assertEquals("Display-only compounds must not wait for inference", 1L, reranked.count)
            }
            val boundary = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)
            assertTrue(boundary.committed)
            assertFalse(boundary.replaced)
            assertEquals("meeting $typed ", input.text)
            controller.destroy()
        }
    }

    private fun assertKnownWordSurvivesSpace(
        language: String,
        sentence: String,
        primaryWords: List<String>,
        englishWords: List<String>
    ) {
        val word = sentence.substringAfterLast(' ')
        val locale = Locale.forLanguageTag(language)
        fun dictionary(words: List<String>) = FakeDictionaryRepository().apply {
            isReady = true
            for (entry in words) addTestEntry(entry, if (entry == word) 50 else 200)
        }
        val primary = dictionary(primaryWords)
        val english = dictionary(englishWords)
        val analysis = GermanCompoundAnalyzer({ primary }, { listOf(english) }).analyzeWord(
            word, AnalysisSessionContext("strip", locale, precedingText = sentence.substringBeforeLast(' '))
        )
        assertEquals(WordVerdict.KNOWN, analysis.verdict)
        assertTrue(analysis.candidates.isEmpty())

        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf(language, "en"))
        AutoCorrector.loadCorrections(context.assets, context)
        val controller = SuggestionController(
            context, context.assets,
            settingsProvider = {
                SuggestionSettings(
                    autoReplaceOnSpaceEnter = true,
                    compoundAutocorrectEnabled = true,
                    neuralLmRerankEnabled = true
                )
            },
            onSuggestionsUpdated = {},
            currentLocale = locale,
            activeSuggestionLocalesProvider = { listOf(locale, Locale.ENGLISH) },
            dictionaryRepositoryFactory = { _, _, _, requested, _ ->
                if (requested.language == "en") english else primary
            }
        )
        controllers.add(controller)
        assertTrue(controller.isKnownWordInActiveDictionaries(word))
        val input = ReplacementEditor(context, sentence)

        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertTrue(result.committed)
        assertFalse(result.replaced)
        assertEquals("$sentence ", input.text)
    }

    /** Uses the settings the input method service hands its suggestion controller. */
    private fun newServiceSettingsController(
        repository: DictionaryRepository,
        field: InputContextState = InputContextState.EMPTY
    ): SuggestionController {
        val service = Robolectric.buildService(PhysicalKeyboardInputMethodService::class.java).get()
        PhysicalKeyboardInputMethodService::class.java.getDeclaredField("inputContextState").apply {
            isAccessible = true
            set(service, field)
        }
        val serviceSettings = PhysicalKeyboardInputMethodService::class.java
            .getDeclaredMethod("getSuggestionSettings")
            .apply { isAccessible = true }
        return SuggestionController(
            context = context,
            assets = context.assets,
            settingsProvider = { serviceSettings.invoke(service) as SuggestionSettings },
            isEnabled = { SettingsManager.isExperimentalSuggestionsEnabled(context) },
            onSuggestionsUpdated = {},
            currentLocale = Locale.ENGLISH,
            dictionaryRepositoryFactory = { _, _, _, _, _ -> repository }
        ).also { controllers += it }
    }

    private fun newController(
        repository: DictionaryRepository,
        experimentalSuggestionsEnabled: Boolean,
        suggestionsEnabled: Boolean,
        autoReplaceOnSpaceEnter: Boolean = false
    ): SuggestionController {
        return SuggestionController(
            context = context,
            assets = context.assets,
            settingsProvider = {
                SuggestionSettings(
                    textReplacementsEnabled = true,
                    suggestionsEnabled = suggestionsEnabled,
                    autoReplaceOnSpaceEnter = autoReplaceOnSpaceEnter
                )
            },
            isEnabled = { experimentalSuggestionsEnabled },
            onSuggestionsUpdated = {},
            currentLocale = Locale.ENGLISH,
            dictionaryRepositoryFactory = { _, _, _, _, _ -> repository }
        ).also { controllers += it }
    }

    private class ControlledDictionaryRepository(
        ready: Boolean,
        private val loadFails: Boolean
    ) : DictionaryRepository by FakeDictionaryRepository() {
        @Volatile
        override var isReady: Boolean = ready

        @Volatile
        override var isLoadStarted: Boolean = false

        override suspend fun loadIfNeeded() {
            isLoadStarted = true
            if (loadFails) throw IllegalStateException("controlled load failure")
        }
    }

    private class BlockingDictionaryRepository :
        DictionaryRepository by FakeDictionaryRepository() {
        private val loadStarted = CountDownLatch(1)
        private val loadCancelled = CountDownLatch(1)

        @Volatile
        override var isReady: Boolean = false

        @Volatile
        override var isLoadStarted: Boolean = false

        override suspend fun loadIfNeeded() {
            isLoadStarted = true
            loadStarted.countDown()
            try {
                awaitCancellation()
            } finally {
                loadCancelled.countDown()
            }
        }

        fun awaitLoadStarted(): Boolean = loadStarted.await(2, TimeUnit.SECONDS)

        fun awaitLoadCancellation(): Boolean = loadCancelled.await(2, TimeUnit.SECONDS)
    }
}
