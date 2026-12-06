package rocks.pkb.plektra.core.suggestions

import android.content.Context
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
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
import rocks.pkb.plektra.AutoCorrectionSubstitutionStore
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.core.AutoSpaceTracker
import rocks.pkb.plektra.inputmethod.AutoCorrector
import java.util.Locale

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class TextReplacementLanguageScopeTest {

    private lateinit var context: Context
    private val controllers = mutableListOf<SuggestionController>()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        SettingsManager.getPreferences(context).edit().clear().commit()
        AutoSpaceTracker.clear()
        AutoCorrector.acceptLastCorrection()
        AutoCorrector.clearRejectedWords()
    }

    @After
    fun tearDown() {
        controllers.forEach(SuggestionController::destroy)
        controllers.clear()
        SettingsManager.getPreferences(context).edit().clear().commit()
        AutoSpaceTracker.clear()
        AutoCorrector.acceptLastCorrection()
        AutoCorrector.clearRejectedWords()
    }

    @Test
    fun germanActiveOnly_explicitSelectionAppliesCrossLanguageButProtectsExactKnownGermanWord() {
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("de", "en", "x-plektra"))
        AutoCorrector.loadCorrections(context.assets, context)

        val germanRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("im", 250)
        }
        val controller = newController(
            primaryLocale = Locale.GERMAN,
            reposByLanguage = mapOf("de" to germanRepo),
            extraLocales = emptyList()
        )

        val imInput = FakeInputConnection(context, "im")
        val imResult = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, imInput)
        assertFalse(imResult.replaced)
        assertEquals("im ", imInput.text)

        val dontInput = FakeInputConnection(context, "dont")
        val dontResult = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, dontInput)
        assertTrue(dontResult.replaced)
        assertEquals("don't ", dontInput.text)
    }

    @Test
    fun germanActiveOnly_imAndDontStayUnreplacedWhenEnabledLanguagesUnsetOnEnglishSystemLocale() {
        // Robolectric default system locale is en_US; KEY_AUTO_CORRECT_ENABLED_LANGUAGES is unset.
        AutoCorrector.loadCorrections(context.assets, context)

        val germanRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("im", 250)
        }
        val controller = newController(
            primaryLocale = Locale.GERMAN,
            reposByLanguage = mapOf("de" to germanRepo),
            extraLocales = emptyList()
        )
        val imInput = FakeInputConnection(context, "im")
        val imResult = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, imInput)
        assertFalse(imResult.replaced)
        assertEquals("im ", imInput.text)

        val dontInput = FakeInputConnection(context, "dont")
        val dontResult = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, dontInput)
        assertFalse(dontResult.replaced)
        assertEquals("dont ", dontInput.text)
    }

    @Test
    fun germanAndEnglishActive_imStaysImWhileEnglishOnlyContractionsStillWork() {
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("de", "en", "x-plektra"))
        AutoCorrector.loadCorrections(context.assets, context)

        val germanRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("im", 250)
        }
        val englishRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("I'm", 250)
            addTestEntry("don't", 250)
        }
        val controller = newController(
            primaryLocale = Locale.GERMAN,
            reposByLanguage = mapOf("de" to germanRepo, "en" to englishRepo),
            extraLocales = listOf(Locale.ENGLISH),
            autoReplaceOnSpaceEnter = true
        )

        val imInput = FakeInputConnection(context, "im")
        val imResult = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, imInput)
        assertFalse(imResult.replaced)
        assertEquals("im ", imInput.text)

        val dontInput = FakeInputConnection(context, "dont")
        val dontResult = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, dontInput)
        assertTrue(dontResult.replaced)
        assertEquals("don't ", dontInput.text)
    }

    @Test
    fun englishPrimaryWithGermanExtraActive_imStaysImBecauseValidInGerman() {
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("de", "en", "x-plektra"))
        AutoCorrector.loadCorrections(context.assets, context)

        val germanRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("im", 250)
        }
        val englishRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("I'm", 250)
        }
        val controller = newController(
            primaryLocale = Locale.ENGLISH,
            reposByLanguage = mapOf("en" to englishRepo, "de" to germanRepo),
            extraLocales = listOf(Locale.GERMAN),
            autoReplaceOnSpaceEnter = true
        )

        val input = FakeInputConnection(context, "im")
        val result = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertFalse(result.replaced)
        assertEquals("im ", input.text)
    }

    @Test
    fun englishOnlyActive_previousEnglishBehaviorRemainsUnchanged() {
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("en", "x-plektra"))
        AutoCorrector.loadCorrections(context.assets, context)

        val englishRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("I'm", 250)
            addTestEntry("ill", 200)
            addTestEntry("I'll", 250)
            addTestEntry("didn't", 250)
        }
        val controller = newController(
            primaryLocale = Locale.ENGLISH,
            reposByLanguage = mapOf("en" to englishRepo),
            extraLocales = emptyList()
        )

        val imInput = FakeInputConnection(context, "im")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, imInput).replaced)
        assertEquals("I'm ", imInput.text)

        val illInput = FakeInputConnection(context, "ill")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, illInput).replaced)
        assertEquals("I'll ", illInput.text)

        val didntInput = FakeInputConnection(context, "didnt")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, didntInput).replaced)
        assertEquals("didn't ", didntInput.text)
    }

    @Test
    fun userDefinedCustomReplacementsStayEffectiveWhileBundledDefaultsRemainScoped() {
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("de", "en", "x-plektra"))
        // Simulate editing English list (which saves bundled defaults + a new user-defined rule)
        SettingsManager.saveCustomAutoCorrections(
            context,
            "en",
            mapOf("im" to "I'm", "brb" to "be right back")
        )
        AutoCorrectionSubstitutionStore.addCustomSubstitution(
            context = context,
            languageCode = "de",
            trigger = "mfg",
            replacement = "Mit freundlichen Grüßen"
        )
        AutoCorrectionSubstitutionStore.addCustomSubstitution(
            context = context,
            languageCode = "x-plektra",
            trigger = "adr",
            replacement = "Musterstraße 1"
        )
        AutoCorrector.loadCorrections(context.assets, context)

        val germanRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("im", 250)
        }
        val controller = newController(
            primaryLocale = Locale.GERMAN,
            reposByLanguage = mapOf("de" to germanRepo),
            extraLocales = emptyList()
        )

        // Bundled English "im" -> "I'm" copied into auto_correct_custom_en must NOT fire in German
        val imInput = FakeInputConnection(context, "im")
        assertFalse(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, imInput).replaced)
        assertEquals("im ", imInput.text)

        // User-defined rules in de, x-plektra, and en stay effective
        val mfgInput = FakeInputConnection(context, "mfg")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, mfgInput).replaced)
        assertEquals("Mit freundlichen Grüßen ", mfgInput.text)

        val adrInput = FakeInputConnection(context, "adr")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, adrInput).replaced)
        assertEquals("Musterstraße 1 ", adrInput.text)

        val brbInput = FakeInputConnection(context, "brb")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, brbInput).replaced)
        assertEquals("be right back ", brbInput.text)
    }

    @Test
    fun symbolTriggerFilterRunsOnlyAfterMatchAndResolvesExtraEnginesOnce() {
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("fr", "de", "x-plektra"))
        AutoCorrector.loadCorrections(context.assets, context)

        var filterCalls = 0
        AutoCorrector.processText(
            textBeforeCursor = "bonjour ",
            locale = "fr",
            context = context,
            activeLanguages = setOf("fr", "de"),
            isKnownWordInOtherActiveLanguage = { _, _ ->
                filterCalls++
                false
            }
        )
        assertEquals(
            "Non-matching symbol triggers must not invoke other-language dictionary lookup",
            0,
            filterCalls
        )

        var activeLocalesProviderCalls = 0
        val frenchRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("bonjour", 200)
        }
        val germanRepo = FakeDictionaryRepository().apply {
            isReady = true
        }
        val controller = SuggestionController(
            context = context,
            assets = context.assets,
            settingsProvider = {
                SuggestionSettings(
                    textReplacementsEnabled = true,
                    suggestionsEnabled = false,
                    autoReplaceOnSpaceEnter = false
                )
            },
            isEnabled = { true },
            onSuggestionsUpdated = {},
            currentLocale = Locale.FRENCH,
            dictionaryRepositoryFactory = { _, _, _, locale, _ ->
                if (locale.language == "fr") frenchRepo else germanRepo
            },
            activeSuggestionLocalesProvider = {
                activeLocalesProviderCalls++
                listOf(Locale.GERMAN)
            }
        ).also { controllers += it }

        activeLocalesProviderCalls = 0
        val input = FakeInputConnection(context, "bonjour")
        controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertTrue(
            "Expected at most 1 activeSuggestionLocalesProvider lookup for boundary replacement, got $activeLocalesProviderCalls",
            activeLocalesProviderCalls <= 1
        )
    }

    @Test
    fun multiWordRuleStillAppliesWhileOtherActiveDictionaryIsLoading() {
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("it", "de", "en", "x-plektra"))
        AutoCorrector.loadCorrections(context.assets, context)

        // Multi-word Italian rule "cos e" -> "cos'è" must NOT be blocked while another active dictionary loads
        val directCorrection = AutoCorrector.processText(
            textBeforeCursor = "cos e ",
            locale = "it",
            context = context,
            activeLanguages = setOf("it", "en"),
            isKnownWordInOtherActiveLanguage = { _, _ -> true }
        )
        assertEquals("cos e", directCorrection?.first)
        assertEquals("cos'è", directCorrection?.second)

        // Single-word English rule "im" -> "I'm" still defers while German dictionary is still loading
        val loadingGermanRepo = object : DictionaryRepository by FakeDictionaryRepository() {
            override var isReady: Boolean = false
            override var isLoadStarted: Boolean = false
            override suspend fun loadIfNeeded() {
                isLoadStarted = true
            }
        }
        val englishRepo = FakeDictionaryRepository().apply { isReady = true }
        val controller = newController(
            primaryLocale = Locale.GERMAN,
            reposByLanguage = mapOf("de" to loadingGermanRepo, "en" to englishRepo),
            extraLocales = listOf(Locale.ENGLISH)
        )
        val input = FakeInputConnection(context, "im")
        assertFalse(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).replaced)
        assertEquals("im ", input.text)
    }

    @Test
    fun germanActiveWithExplicitEnglishSelectionAndDisabledSuggestions_protectsImAndReplacesDont() {
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("de", "en", "x-plektra"))
        AutoCorrector.loadCorrections(context.assets, context)

        val germanRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("im", 250)
        }
        val controller = newController(
            primaryLocale = Locale.GERMAN,
            reposByLanguage = mapOf("de" to germanRepo),
            extraLocales = emptyList(),
            experimentalSuggestionsEnabled = false
        )

        val imInput = FakeInputConnection(context, "im")
        assertFalse(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, imInput).replaced)
        assertEquals("im ", imInput.text)

        val dontInput = FakeInputConnection(context, "dont")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, dontInput).replaced)
        assertEquals("don't ", dontInput.text)
    }

    @Test
    fun automaticMode_modifiedBundledEnglishImDoesNotOverwriteGermanIm() {
        SettingsManager.saveCustomAutoCorrections(context, "en", mapOf("im" to "I am"))
        AutoCorrector.loadCorrections(context.assets, context)

        val germanRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("im", 250)
        }
        val germanController = newController(
            primaryLocale = Locale.GERMAN,
            reposByLanguage = mapOf("de" to germanRepo),
            extraLocales = emptyList()
        )
        val germanImInput = FakeInputConnection(context, "im")
        assertFalse(germanController.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, germanImInput).replaced)
        assertEquals("im ", germanImInput.text)

        val englishRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("I'm", 250)
        }
        val englishController = newController(
            primaryLocale = Locale.ENGLISH,
            reposByLanguage = mapOf("en" to englishRepo),
            extraLocales = emptyList()
        )
        val englishImInput = FakeInputConnection(context, "im")
        assertTrue(englishController.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, englishImInput).replaced)
        assertEquals("I am ", englishImInput.text)
    }

    private fun newController(
        primaryLocale: Locale,
        reposByLanguage: Map<String, DictionaryRepository>,
        extraLocales: List<Locale>,
        autoReplaceOnSpaceEnter: Boolean = false,
        experimentalSuggestionsEnabled: Boolean = true
    ): SuggestionController {
        return SuggestionController(
            context = context,
            assets = context.assets,
            settingsProvider = {
                SuggestionSettings(
                    textReplacementsEnabled = true,
                    suggestionsEnabled = experimentalSuggestionsEnabled,
                    autoReplaceOnSpaceEnter = autoReplaceOnSpaceEnter
                )
            },
            isEnabled = { experimentalSuggestionsEnabled },
            onSuggestionsUpdated = {},
            currentLocale = primaryLocale,
            dictionaryRepositoryFactory = { _, _, _, locale, _ ->
                reposByLanguage[locale.language.lowercase(Locale.ROOT)] ?: FakeDictionaryRepository().apply {
                    isReady = true
                }
            },
            activeSuggestionLocalesProvider = { extraLocales }
        ).also { controllers += it }
    }

    private class FakeInputConnection(
        context: Context,
        initialText: String
    ) : BaseInputConnection(View(context), true) {
        private val buffer = StringBuilder(initialText)

        val text: String
            get() = buffer.toString()

        override fun getTextBeforeCursor(n: Int, flags: Int): CharSequence = buffer.takeLast(n)

        override fun getTextAfterCursor(n: Int, flags: Int): CharSequence = ""

        override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
            val start = (buffer.length - beforeLength).coerceAtLeast(0)
            buffer.delete(start, buffer.length)
            return true
        }

        override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
            buffer.append(text ?: "")
            return true
        }

        override fun beginBatchEdit(): Boolean = true

        override fun endBatchEdit(): Boolean = true
    }
}
