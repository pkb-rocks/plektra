package rocks.pkb.plektra.core.suggestions

import java.security.MessageDigest
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import rocks.pkb.plektra.dictionaries.DictionaryRepositoryManager
import rocks.pkb.plektra.dictionaries.StreamingDictionaryValidator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class GermanBaseDictionaryEverydayWordsTest {

    @Test
    fun vprgesternSuggestsVorgesternFirstAndRecognizesVorgesternAsKnown() {
        val context = RuntimeEnvironment.getApplication()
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

        // Core target words and everyday additions are recognized as known words.
        assertTrue("vorgestern should be known", repository.isKnownWord("vorgestern"))
        assertTrue("übermorgen should be known", repository.isKnownWord("übermorgen"))
        for (word in listOf("danke", "hallo", "Abend", "Minute", "überhaupt", "ändern", "öffnen", "machst")) {
            assertTrue("$word should be known", repository.isKnownWord(word))
        }
        assertFalse("naja is non-standard orthography and should not be included", repository.isKnownWord("naja"))

        // Existing higher-priority words keep precedence on normalized collisions.
        assertEquals("Horst", repository.topByNormalized("horst", limit = 1).first().word)
        assertEquals("musst", repository.topByNormalized("musst", limit = 1).first().word)
        assertEquals("andere", repository.topByNormalized("andere", limit = 1).first().word)
        assertEquals("alter", repository.topByNormalized("alter", limit = 1).first().word)

        // Typo "vprgestern" suggests "vorgestern" in rank 1 on both QWERTZ and QWERTY layouts.
        for (layout in listOf("qwertz", "qwerty")) {
            val engine = SuggestionEngine(repository, locale = Locale.GERMAN).apply {
                setKeyboardLayout(layout)
            }
            val suggestions = engine.suggest("vprgestern", limit = 3)
            assertTrue("Expected suggestions for vprgestern ($layout)", suggestions.isNotEmpty())
            assertEquals("vorgestern", suggestions.first().candidate)
            assertEquals(1, suggestions.first().distance)

            val ubermorgenSuggestions = engine.suggest("ubermorgen", limit = 3)
            assertEquals("übermorgen", ubermorgenSuggestions.first().candidate)

            // High-frequency everyday additions rank competitively under default suggestion settings.
            val hallpCandidates = engine.suggest(
                "hallp",
                limit = 3,
                useKeyboardProximity = false,
                useEditTypeRanking = false
            ).map { it.candidate }
            assertEquals("hallo", hallpCandidates.first())

            val abndCandidates = engine.suggest(
                "Abnd",
                limit = 3,
                useKeyboardProximity = false,
                useEditTypeRanking = false
            ).map { it.candidate }
            assertTrue("Expected Abend in Abnd suggestions: $abndCandidates", "Abend" in abndCandidates)
            assertTrue(
                "Expected Abend ahead of 'and' for Abnd: $abndCandidates",
                abndCandidates.indexOf("Abend") < abndCandidates.indexOf("and")
            )
        }
    }

    @Test
    fun bundledDictionariesSeparateNovelCompoundsTyposAndUnfinishedHeads() {
        val context = RuntimeEnvironment.getApplication()
        fun load(locale: Locale) = AndroidDictionaryRepository(
            context, context.assets, UserDictionaryStore(), locale
        ).also { repo ->
            runBlocking(Dispatchers.IO) { repo.loadIfNeeded() }
            assertTrue(repo.isReady)
        }
        val german = load(Locale.GERMAN)
        val english = load(Locale.ENGLISH)
        val analyzer = GermanCompoundAnalyzer({ german }, { listOf(english) })
        val session = AnalysisSessionContext("mixed", Locale.GERMAN, includeCompoundCompletion = true)
        for ((target, typo, prefix) in listOf(
            Triple("Donaudampfschifffahrtsgesellschaft", "Donaudampfschifffahrtsgesellschfat", "Donaudampfschifffahrtsgesellsch"),
            Triple("Fahrradreifenwechseltermin", "Fahrradreifenwechselterimn", "Fahrradreifenwechselterm"),
            Triple("Heizkostenabrechnung", "Heizkostenabrechnugn", "Heizkostenabrech"),
            Triple("Abrechnungszeitraum", "Abrechungszeitraum", "Abrechnungszeitr")
        )) {
            assertFalse(target, german.isKnownWord(target))
            assertEquals(target, WordVerdict.VALID_COMPOUND, analyzer.analyzeWord(target, session).verdict)
            val repair = analyzer.analyzeWord(typo, session)
            assertEquals(typo, target, repair.candidates.firstOrNull()?.word)
            assertEquals(typo, null, repair.safeAutoReplaceCandidate())
            val unfinished = analyzer.analyzeWord(prefix, session)
            assertEquals(prefix, target, unfinished.compoundCompletion)
            assertEquals(prefix, null, unfinished.safeAutoReplaceCandidate())
        }
        assertTrue(german.hasLongWordIndex)
        assertFalse(english.hasLongWordIndex)
        val englishAnalyzer = GermanCompoundAnalyzer({ english })
        val en = AnalysisSessionContext("boundary", Locale.ENGLISH, allowNeuralRerank = false)
        assertEquals("development", englishAnalyzer.analyzeWord("developmetn", en).candidates.first().word)
        assertFalse(english.hasLongWordIndex)
        for ((word, expected) in listOf(
            "unterscheidlich" to "unterschiedlich", "verbindte" to "verbindet", "Beschriebung" to "Beschreibung",
            "Arbeitsunfähigkeitsbescheinignug" to "Arbeitsunfähigkeitsbescheinigung"
        )) {
            assertEquals(word, expected, analyzer.analyzeWord(word, session).candidates.firstOrNull()?.word)
            assertFalse(expected, analyzer.analyzeWord(expected, session).shouldMarkAsSpellingError())
        }
        for (word in listOf("fur", "schon", "development", "Meeting")) {
            assertEquals(word, WordVerdict.KNOWN, analyzer.analyzeWord(word, session).verdict)
        }
    }

    @Test
    fun bundledGermanDictionaryMatchesOfflineCatalogAndPassesStreamingValidation() {
        val context = RuntimeEnvironment.getApplication()
        val assetPath = "common/dictionaries_serialized/de_base.dict"

        val foundKeys = context.assets.open(assetPath).use { stream ->
            StreamingDictionaryValidator.validate(stream, setOf("vorgestern", "ubermorgen"))
        }
        assertEquals(setOf("vorgestern", "ubermorgen"), foundKeys)

        val bytes = context.assets.open(assetPath).use { it.readBytes() }
        val sha256 = MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

        val catalog = DictionaryRepositoryManager.offlineCatalog(context)
        val deEntry = catalog.items.first { it.id == "de_base" }
        assertEquals(bytes.size.toLong(), deEntry.bytes)
        assertEquals(sha256, deEntry.sha256)
        assertEquals(
            "https://github.com/pkb-rocks/plektra-dict/releases/download/v2/de_base.dict",
            deEntry.url
        )
    }
}
