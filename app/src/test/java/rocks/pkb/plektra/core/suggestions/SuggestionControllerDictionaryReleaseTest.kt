package rocks.pkb.plektra.core.suggestions

import android.content.Context
import android.os.Looper
import android.view.KeyEvent
import rocks.pkb.plektra.KeyboardBarConfiguration
import rocks.pkb.plektra.KeyboardBarProfile
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.AutoCorrector
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.ensureActive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Dictionaries stay in memory only while a feature needs them (#296). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SuggestionControllerDictionaryReleaseTest {

    private lateinit var context: Context
    private val main get() = shadowOf(Looper.getMainLooper())
    private val controllers = mutableListOf<SuggestionController>()
    private val created = mutableListOf<TestRepository>()
    private val published = mutableListOf<List<String>>()
    private var softwareKeyboardInUse = false
    private var loadGate: CountDownLatch? = null
    private var lookupGate: CountDownLatch? = null
    private val lookupEntered = CountDownLatch(1)

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        SettingsManager.getPreferences(context).edit().clear().commit()
        // Isolate demand from the visible strip and explicit text rules.
        SettingsManager.setAutoReplaceOnSpaceEnter(context, false)
        SettingsManager.setAutoCorrectEnabledLanguages(context, setOf("en"))
        AutoCorrector.loadCorrections(context.assets, context)
    }

    @After
    fun tearDown() {
        loadGate?.countDown()
        lookupGate?.countDown()
        controllers.forEach(SuggestionController::destroy)
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @Test
    fun coldStartWithoutDemandNeverLoadsAndStillAppliesExactReplacements() {
        SettingsManager.setSuggestionsEnabled(context, false)
        val controller = newController()
        val input = ReplacementEditor(context)

        controller.updateDictionaryDemand()
        controller.readInitialContext(input)
        type(controller, input, "im")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).replaced)
        type(controller, input, "didnt")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_ENTER, null, input).replaced)
        controller.onCursorMoved(input)
        controller.refreshUserDictionary()
        controller.reloadDictionaries()
        settle(10_000)

        assertEquals("I'm didn't\n", input.text)
        assertEquals(emptyList<String>(), created.filter { it.isLoadStarted }.map { it.language })
        assertNull(controller.nextCharWeights("pal"))
    }

    @Test
    fun dictionariesOfAllLanguagesAreReplacedFiveSecondsAfterDemandEnds() {
        SettingsManager.setAutoCorrectEnabled(context, false)
        val controller = newController(Locale.ENGLISH, extras = listOf(Locale.GERMAN))
        val input = ReplacementEditor(context)
        controller.updateDictionaryDemand()
        type(controller, input, "pal")
        awaitSuggestion("paladin")
        awaitSuggestion("palme")
        val loaded = created.toList()
        assertEquals(listOf("en", "de"), loaded.map { it.language })

        SettingsManager.setSuggestionsEnabled(context, false)
        controller.onSettingsChanged(input)
        published.clear()
        main.idleFor(SuggestionController.DICTIONARY_RELEASE_DELAY_MS - 100, TimeUnit.MILLISECONDS)
        assertNotNull("still loaded before the delay ends", controller.nextCharWeights("pal"))

        main.idleFor(200, TimeUnit.MILLISECONDS)
        assertNull(controller.nextCharWeights("pal"))
        type(controller, input, "a")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).committed)
        settle(1_000)

        assertTrue(created.size > loaded.size)
        assertEquals(emptyList<String>(), created.drop(loaded.size).filter { it.isLoadStarted }.map { it.language })
        assertEquals(emptyList<List<String>>(), published.filter { it.isNotEmpty() })
    }

    @Test
    fun demandReturningBeforeTheDelayKeepsTheLoadedDictionaries() {
        val controller = newController()
        val input = ReplacementEditor(context)
        controller.updateDictionaryDemand()
        type(controller, input, "pal")
        awaitSuggestion("paladin")

        SettingsManager.setSuggestionsEnabled(context, false)
        controller.onSettingsChanged(input)
        main.idleFor(SuggestionController.DICTIONARY_RELEASE_DELAY_MS - 100, TimeUnit.MILLISECONDS)
        SettingsManager.setSuggestionsEnabled(context, true)
        controller.onSettingsChanged(input)
        settle(10_000)

        assertEquals(1, created.size)
        assertNotNull(controller.nextCharWeights("pal"))
    }

    @Test
    fun releaseDuringPrimaryAndExtraLoadsPublishesNothingAndStaysUnloaded() {
        SettingsManager.setAutoCorrectEnabled(context, false)
        loadGate = CountDownLatch(1)
        val controller = newController(Locale.ENGLISH, extras = listOf(Locale.GERMAN), uncancellable = setOf("de"))
        val input = ReplacementEditor(context)
        controller.updateDictionaryDemand()
        type(controller, input, "pal")
        val loading = created.toList()
        assertEquals(listOf("en", "de"), loading.map { it.language })
        loading.forEach { assertTrue(it.started.await(2, TimeUnit.SECONDS)) }

        SettingsManager.setSuggestionsEnabled(context, false)
        controller.onSettingsChanged(input)
        published.clear()
        main.idleFor(SuggestionController.DICTIONARY_RELEASE_DELAY_MS + 100, TimeUnit.MILLISECONDS)

        // The primary load honours cancellation; the extra one finishes late on its detached repository.
        assertTrue(loading[0].cancelled.await(2, TimeUnit.SECONDS))
        loadGate!!.countDown()
        assertTrue(loading[1].finished.await(2, TimeUnit.SECONDS))
        type(controller, input, "a")
        settle(1_000)

        assertFalse(loading[0].isReady)
        assertNull(controller.nextCharWeights("pal"))
        assertEquals(emptyList<String>(), created.drop(loading.size).filter { it.isLoadStarted }.map { it.language })
        assertEquals(emptyList<List<String>>(), published.filter { it.isNotEmpty() })
    }

    @Test
    fun releaseDuringARunningSearchDiscardsItsResult() {
        lookupGate = CountDownLatch(1)
        val controller = newController()
        val input = ReplacementEditor(context)
        controller.updateDictionaryDemand()
        assertTrue(created.single().finished.await(2, TimeUnit.SECONDS))
        type(controller, input, "pal")
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (lookupEntered.count > 0 && System.nanoTime() < until) {
            main.idleFor(10, TimeUnit.MILLISECONDS)
            Thread.sleep(5)
        }
        assertEquals("search reached the dictionary", 0, lookupEntered.count)

        SettingsManager.setSuggestionsEnabled(context, false)
        controller.onSettingsChanged(input)
        published.clear()
        main.idleFor(SuggestionController.DICTIONARY_RELEASE_DELAY_MS + 100, TimeUnit.MILLISECONDS)
        lookupGate!!.countDown()
        settle(1_000)

        assertNull(controller.nextCharWeights("pal"))
        assertEquals(emptyList<String>(), created.drop(1).filter { it.isLoadStarted }.map { it.language })
        assertEquals(emptyList<List<String>>(), published.filter { it.isNotEmpty() })
    }

    @Test
    fun reenablingAfterReleaseReloadsAndShowsTheCurrentWordAgain() {
        SettingsManager.setAutoCorrectEnabled(context, false)
        val controller = newController(Locale.ENGLISH, extras = listOf(Locale.GERMAN))
        val input = ReplacementEditor(context)
        controller.updateDictionaryDemand()
        type(controller, input, "pal")
        awaitSuggestion("paladin")
        val released = created.toList()
        SettingsManager.setSuggestionsEnabled(context, false)
        controller.onSettingsChanged(input)
        main.idleFor(SuggestionController.DICTIONARY_RELEASE_DELAY_MS + 100, TimeUnit.MILLISECONDS)
        assertNull(controller.nextCharWeights("pal"))
        published.clear()

        SettingsManager.setSuggestionsEnabled(context, true)
        controller.onSettingsChanged(input)

        // Loading is asynchronous: nothing may block the caller or publish from a released repository.
        awaitSuggestion("paladin")
        awaitSuggestion("palme")
        assertNotNull(controller.nextCharWeights("pal"))
        assertEquals(setOf("en", "de"), created.filter { it.isReady && it !in released }.map { it.language }.toSet())
    }

    @Test
    fun autoReplaceKeepsDictionariesWhileSuggestionsAreHidden() {
        SettingsManager.setSuggestionsEnabled(context, false)
        SettingsManager.getPreferences(context).edit().remove("auto_replace_on_space_enter").commit()
        assertTrue(SettingsManager.isAutoReplaceOnSpaceEnterActive(context))
        val controller = newController()
        controller.updateDictionaryDemand()
        assertTrue(created.single().finished.await(2, TimeUnit.SECONDS))
        settle(10_000)

        assertEquals(1, created.size)
        assertNotNull(controller.nextCharWeights("pal"))

        // The correction follows the suggestion engine: without it nothing needs the dictionary.
        SettingsManager.setExperimentalSuggestionsEnabled(context, false)
        controller.onSettingsChanged(null)
        settle(SuggestionController.DICTIONARY_RELEASE_DELAY_MS + 100)
        assertNull(controller.nextCharWeights("pal"))
    }

    @Test
    fun keyCorrectionKeepsDictionariesOnlyWhileTheOnScreenKeyboardIsInUse() {
        SettingsManager.setExperimentalSuggestionsEnabled(context, false)
        SettingsManager.setSoftwareKeyboardKeyCorrectionEnabled(context, true)
        softwareKeyboardInUse = true
        val controller = newController()
        controller.updateDictionaryDemand()
        assertTrue(created.single().finished.await(2, TimeUnit.SECONDS))
        settle(10_000)
        assertNotNull(controller.nextCharWeights("pal"))

        softwareKeyboardInUse = false
        controller.updateDictionaryDemand()
        settle(SuggestionController.DICTIONARY_RELEASE_DELAY_MS + 100)
        assertNull(controller.nextCharWeights("pal"))

        softwareKeyboardInUse = true
        controller.updateDictionaryDemand()
        assertTrue(created.last().finished.await(2, TimeUnit.SECONDS))
        assertNotNull(controller.nextCharWeights("pal"))
    }

    @Test
    fun theActiveBarProfileDecidesWhetherSuggestionsNeedDictionaries() {
        // Suggestions in the normal profile only.
        KeyboardBarConfiguration.setSlimProfile(context, KeyboardBarProfile(false, false, false, false, false))
        val controller = newController()
        controller.updateDictionaryDemand()
        assertTrue(created.single().finished.await(2, TimeUnit.SECONDS))

        SettingsManager.setSlimModeActive(context, true)
        controller.onSettingsChanged(null)
        settle(SuggestionController.DICTIONARY_RELEASE_DELAY_MS + 100)
        assertNull(controller.nextCharWeights("pal"))

        SettingsManager.setSlimModeActive(context, false)
        controller.onSettingsChanged(null)
        assertTrue(created.last().finished.await(2, TimeUnit.SECONDS))
        assertNotNull(controller.nextCharWeights("pal"))
    }

    @Test
    fun replacementRulesOfAnotherLanguageKeepDictionariesForTheirKnownWordGuard() {
        // English rules while writing German: "im" is a German word and must stay.
        SettingsManager.setSuggestionsEnabled(context, false)
        val controller = newController(Locale.GERMAN)
        val input = ReplacementEditor(context)
        controller.updateDictionaryDemand()
        assertTrue(created.single().finished.await(2, TimeUnit.SECONDS))
        settle(10_000)

        type(controller, input, "im")
        assertFalse(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).replaced)
        type(controller, input, "didnt")
        assertTrue(controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input).replaced)

        assertEquals("im didn't ", input.text)
        assertEquals(1, created.size)
    }

    private fun type(controller: SuggestionController, input: ReplacementEditor, text: String) {
        text.forEach {
            input.appendFromEditor(it.toString())
            controller.onCharacterCommitted(it.toString(), input)
        }
    }

    /** Lets delayed main-thread work and background loads or searches run to their end. */
    private fun settle(milliseconds: Long) {
        main.idleFor(milliseconds, TimeUnit.MILLISECONDS)
        repeat(20) {
            Thread.sleep(10)
            main.idle()
        }
    }

    private fun awaitSuggestion(candidate: String) {
        val until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (System.nanoTime() < until) {
            main.idleFor(20, TimeUnit.MILLISECONDS)
            if (published.lastOrNull().orEmpty().contains(candidate)) return
            Thread.sleep(10)
        }
        fail("Expected suggestion $candidate; got ${published.lastOrNull()}")
    }

    /** Settings, engine switch and demand are wired as in PhysicalKeyboardInputMethodService. */
    private fun newController(
        locale: Locale = Locale.ENGLISH,
        extras: List<Locale> = emptyList(),
        uncancellable: Set<String> = emptySet()
    ): SuggestionController {
        fun activeExtras() = if (SettingsManager.isExperimentalSuggestionsEnabled(context)) extras else emptyList()
        return SuggestionController(
            context = context,
            assets = context.assets,
            settingsProvider = {
                SuggestionSettings(
                    textReplacementsEnabled = SettingsManager.getAutoCorrectEnabled(context),
                    suggestionsEnabled = KeyboardBarConfiguration.activePresentation(context).suggestions,
                    starterWordsEnabled = false,
                    compoundSuggestionsEnabled = false,
                    autoReplaceOnSpaceEnter = SettingsManager.isAutoReplaceOnSpaceEnterActive(context)
                )
            },
            isEnabled = { SettingsManager.isExperimentalSuggestionsEnabled(context) },
            onSuggestionsUpdated = { list -> published.add(list.map { it.candidate }) },
            currentLocale = locale,
            activeSuggestionLocalesProvider = { activeExtras() },
            dictionaryRepositoryFactory = { _, _, _, repositoryLocale, _ ->
                TestRepository(repositoryLocale.language, repositoryLocale.language !in uncancellable)
                    .also { created.add(it) }
            },
            dictionariesNeeded = {
                dictionariesNeeded(context, { softwareKeyboardInUse }, locale, activeExtras())
            }
        ).also { controllers.add(it) }
    }

    private inner class TestRepository(
        val language: String,
        private val cancellable: Boolean,
        private val words: FakeDictionaryRepository = FakeDictionaryRepository().apply {
            when (language) {
                "de" -> listOf("palme", "im")
                else -> listOf("paladin")
            }.forEach { addTestEntry(it, 200) }
        }
    ) : DictionaryRepository by words {
        val started = CountDownLatch(1)
        val cancelled = CountDownLatch(1)
        val finished = CountDownLatch(1)
        @Volatile override var isReady = false
        @Volatile override var isLoadStarted = false

        override suspend fun loadIfNeeded() {
            isLoadStarted = true
            started.countDown()
            val gate = loadGate
            while (gate != null && !gate.await(10, TimeUnit.MILLISECONDS)) {
                if (!cancellable) continue
                try {
                    coroutineContext.ensureActive()
                } catch (cancellation: kotlinx.coroutines.CancellationException) {
                    isLoadStarted = false
                    cancelled.countDown()
                    throw cancellation
                }
            }
            isReady = true
            finished.countDown()
        }

        override fun lookupByPrefixMerged(prefix: String, maxSize: Int, usePersonalization: Boolean): List<DictionaryEntry> {
            // Only the suggestion worker waits; key correction reads on the main thread.
            if (Looper.myLooper() != Looper.getMainLooper()) {
                lookupEntered.countDown()
                lookupGate?.await(5, TimeUnit.SECONDS)
            }
            return words.lookupByPrefixMerged(prefix, maxSize, usePersonalization)
        }
    }
}
