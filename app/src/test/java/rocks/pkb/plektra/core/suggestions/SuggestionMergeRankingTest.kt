package rocks.pkb.plektra.core.suggestions

import android.content.Context
import android.os.Looper
import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import rocks.pkb.plektra.SettingsManager
import rocks.pkb.plektra.inputmethod.suggestions.ui.FullSuggestionsBar

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SuggestionMergeRankingTest {

    private lateinit var context: Context
    private lateinit var store: UserNGramStore
    private val controllers = mutableListOf<SuggestionController>()

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        SettingsManager.getPreferences(context).edit().clear().commit()
        store = UserNGramStore(context).apply { clearAll() }
    }

    @After
    fun tearDown() {
        controllers.forEach { controller ->
            controller.flushNextWordLearningForTests()
            controller.destroy()
        }
        controllers.clear()
        store.clearAll()
        store.close()
        SettingsManager.getPreferences(context).edit().clear().commit()
    }

    @Test
    fun gestrenPlacesGesternInCenterSlotOfSuggestionsBar() {
        val deRepo = loadBundledGermanRepository()
        val snapshots = mutableListOf<List<SuggestionResult>>()
        val controller = newController(
            primaryLocale = Locale.GERMANY,
            primaryRepo = deRepo,
            onUpdated = { snapshots.add(it) }
        )

        typeWord(controller, "gestren")
        val latest = waitForNonEmptySuggestions(snapshots)
        assertEquals("gestern", latest.first().candidate)
        assertEquals(1, latest.first().distance)

        val bar = FullSuggestionsBar(context)
        val frame = bar.ensureView()
        bar.setContentEnabled(suggestions = true, menuButtons = false)
        bar.update(
            suggestions = latest.map { it.candidate },
            shouldShow = true,
            inputConnection = null,
            listener = null,
            shouldDisableSuggestions = false,
            addWordCandidate = controller.pendingAddWord(),
            onAddUserWord = null,
            onAddUserWordSubstitutionRequested = null,
            onSuggestionCommitted = null,
            onHideSuggestion = null,
            onDeleteUserSuggestion = null,
            canDeleteUserSuggestion = null
        )

        val suggestionRow = frame.getChildAt(0) as LinearLayout
        assertEquals(3, suggestionRow.childCount)
        val centerSlot = suggestionRow.getChildAt(1) as TextView
        assertEquals("gestern", centerSlot.text.toString())
    }

    @Test
    fun suggestionsBarAndAutoReplaceChooseSameTopCandidateForGestren() {
        val deRepo = loadBundledGermanRepository()
        val snapshots = mutableListOf<List<SuggestionResult>>()
        val controller = newController(
            primaryLocale = Locale.GERMANY,
            primaryRepo = deRepo,
            autoReplaceOnSpaceEnter = true,
            onUpdated = { snapshots.add(it) }
        )
        val input = FakeInputConnection(context)

        "gestren".forEach { ch ->
            input.commitText(ch.toString(), 1)
            controller.onCharacterCommitted(ch.toString(), input)
        }

        val published = waitForNonEmptySuggestions(snapshots)
        val replaceResult = controller.onBoundaryKey(KeyEvent.KEYCODE_SPACE, null, input)

        assertTrue(replaceResult.replaced)
        assertEquals("gestern", replaceResult.replacement)
        assertEquals("gestern ", input.text)
        assertEquals(replaceResult.replacement, published.first().candidate)
    }

    @Test
    fun singleLanguagePreservesEngineOrderWhenLowerDistanceHasLowerScore() {
        val deRepo = inMemoryRepository(
            locale = Locale.GERMAN,
            entries = listOf(
                DictionaryEntry("gestern", 88, SuggestionSource.MAIN),
                DictionaryEntry("gehören", 150, SuggestionSource.MAIN)
            )
        )
        val snapshots = mutableListOf<List<SuggestionResult>>()
        val controller = newController(
            primaryLocale = Locale.GERMANY,
            primaryRepo = deRepo,
            onUpdated = { snapshots.add(it) }
        )

        typeWord(controller, "gestren")
        val latest = waitForNonEmptySuggestions(snapshots)

        assertEquals(listOf("gestern", "gehören"), latest.map { it.candidate })
        assertEquals(listOf(1, 2), latest.map { it.distance })
    }

    @Test
    fun multilingualMergeRanksSecondaryDistanceOneAheadOfPrimaryDistanceTwo() {
        val enPrimaryRepo = inMemoryRepository(
            locale = Locale.ENGLISH,
            entries = listOf(
                // d=2 to "gestren" (insert 'u', delete 'n') with max frequency + PRIMARY_SUGGESTION_BOOST
                DictionaryEntry("gesture", 255, SuggestionSource.MAIN)
            )
        )
        val deSecondaryRepo = inMemoryRepository(
            locale = Locale.GERMAN,
            entries = listOf(
                // d=1 to "gestren" (adjacent transposition 'er' <-> 're') with lower frequency
                DictionaryEntry("gestern", 88, SuggestionSource.MAIN)
            )
        )
        val snapshots = mutableListOf<List<SuggestionResult>>()
        val controller = newController(
            primaryLocale = Locale.ENGLISH,
            primaryRepo = enPrimaryRepo,
            extraRepos = mapOf(Locale.GERMAN to deSecondaryRepo),
            onUpdated = { snapshots.add(it) }
        )

        typeWord(controller, "gestren")
        val latest = waitForSuggestionCount(snapshots, expectedSize = 2)

        assertEquals(listOf("gestern", "gesture"), latest.map { it.candidate })
        assertEquals(listOf(1, 2), latest.map { it.distance })
    }

    @Test
    fun multilingualMergeKeepsPrimaryBoostAtEqualDistance() {
        val dePrimaryRepo = inMemoryRepository(
            locale = Locale.GERMAN,
            entries = listOf(
                // d=1 to "morgn" (insert 'e')
                DictionaryEntry("morgen", 100, SuggestionSource.MAIN)
            )
        )
        val enSecondaryRepo = inMemoryRepository(
            locale = Locale.ENGLISH,
            entries = listOf(
                // d=1 to "morgn" (insert 'a'), slightly higher frequency but within PRIMARY_SUGGESTION_BOOST
                DictionaryEntry("morgan", 105, SuggestionSource.MAIN)
            )
        )
        val snapshots = mutableListOf<List<SuggestionResult>>()
        val controller = newController(
            primaryLocale = Locale.GERMANY,
            primaryRepo = dePrimaryRepo,
            extraRepos = mapOf(Locale.ENGLISH to enSecondaryRepo),
            onUpdated = { snapshots.add(it) }
        )

        typeWord(controller, "morgn")
        val latest = waitForSuggestionCount(snapshots, expectedSize = 2)

        assertEquals(listOf("morgen", "morgan"), latest.map { it.candidate })
        assertEquals(listOf(1, 1), latest.map { it.distance })
    }

    private fun loadBundledGermanRepository(): AndroidDictionaryRepository {
        val repository = AndroidDictionaryRepository(
            context = context,
            assets = context.assets,
            userDictionaryStore = UserDictionaryStore(),
            baseLocale = Locale.GERMAN
        )
        runBlocking(Dispatchers.IO) {
            repository.loadIfNeeded()
        }
        assertTrue("Bundled de_base.dict must load", repository.isReady)
        return repository
    }

    private fun inMemoryRepository(
        locale: Locale,
        entries: List<DictionaryEntry>
    ): AndroidDictionaryRepository {
        return AndroidDictionaryRepository(
            context = context,
            assets = context.assets,
            userDictionaryStore = UserDictionaryStore(),
            baseLocale = locale
        ).apply {
            index(entries)
            buildSymSpell()
            isReady = true
        }
    }

    private fun newController(
        primaryLocale: Locale,
        primaryRepo: DictionaryRepository,
        extraRepos: Map<Locale, DictionaryRepository> = emptyMap(),
        autoReplaceOnSpaceEnter: Boolean = false,
        onUpdated: (List<SuggestionResult>) -> Unit
    ): SuggestionController {
        val reposByLang = buildMap {
            put(primaryLocale.language.lowercase(Locale.ROOT), primaryRepo)
            extraRepos.forEach { (locale, repo) ->
                put(locale.language.lowercase(Locale.ROOT), repo)
            }
        }
        return SuggestionController(
            context = context,
            assets = context.assets,
            settingsProvider = {
                SuggestionSettings(
                    suggestionsEnabled = true,
                    autoReplaceOnSpaceEnter = autoReplaceOnSpaceEnter,
                    maxSuggestions = 3
                )
            },
            onSuggestionsUpdated = onUpdated,
            currentLocale = primaryLocale,
            dictionaryRepositoryFactory = { _, _, _, locale, _ ->
                reposByLang.getValue(locale.language.lowercase(Locale.ROOT))
            },
            nextWordPredictorOverride = NextWordPredictor(store),
            activeSuggestionLocalesProvider = if (extraRepos.isEmpty()) {
                null
            } else {
                { extraRepos.keys.toList() }
            }
        ).also { controllers.add(it) }
    }

    private fun typeWord(controller: SuggestionController, word: String) {
        word.forEach { ch ->
            controller.onCharacterCommitted(ch.toString(), null)
        }
    }

    private fun waitForNonEmptySuggestions(
        snapshots: List<List<SuggestionResult>>
    ): List<SuggestionResult> {
        return waitForSuggestionCount(snapshots, expectedSize = 1)
    }

    private fun waitForSuggestionCount(
        snapshots: List<List<SuggestionResult>>,
        expectedSize: Int
    ): List<SuggestionResult> {
        repeat(100) {
            shadowOf(Looper.getMainLooper()).idle()
            snapshots.lastOrNull()?.let { latest ->
                if (latest.size >= expectedSize) {
                    return latest
                }
            }
            Thread.sleep(15)
        }
        shadowOf(Looper.getMainLooper()).idle()
        return snapshots.lastOrNull().orEmpty()
    }

    private class FakeInputConnection(
        context: Context
    ) : BaseInputConnection(View(context), true) {
        private val buffer = StringBuilder()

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
