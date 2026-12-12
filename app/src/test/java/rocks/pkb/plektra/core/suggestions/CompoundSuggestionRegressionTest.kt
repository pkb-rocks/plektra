package rocks.pkb.plektra.core.suggestions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class CompoundSuggestionRegressionTest {
    private val german = FakeDictionaryRepository().apply {
        isReady = true
        for (word in listOf("Fahrrad", "Reifen", "Wechsel", "Termin", "Planung", "Schutz", "Zeit", "Raum")) {
            addTestEntry(word, 180)
        }
        addTestEntry("wechselte", 225)
        addTestEntry("sechs", 220)
    }
    private val english = FakeDictionaryRepository().apply {
        isReady = true
        addTestEntry("cloud", 210)
        addTestEntry("meeting", 170)
    }
    private val analyzer = GermanCompoundAnalyzer({ german }, { listOf(english) })
    private val session = AnalysisSessionContext("strip", Locale.GERMAN, includeCompoundCompletion = true)

    @Test
    fun nearTiedCompoundRepairsStayVisibleWithoutSilentReplacement() {
        for (runnerConfidence in listOf(0.96, 0.95)) {
            val result = analyzeModelChoice(runnerConfidence)
            assertEquals(listOf("Handballspielzeug", "Handballspielzeit"), result.candidates.map { it.word })
            assertTrue(result.shouldOfferInSuggestionBar())
            assertNull(result.safeAutoReplaceCandidate())
        }
    }

    @Test
    fun clearModelPreferenceCanResolveCloseCompoundRepairs() {
        val result = analyzeModelChoice(0.81)
        assertEquals("Handballspielzeug", result.safeAutoReplaceCandidate())
    }

    @Test
    fun saturatedConfidenceDoesNotDisableDistinctLocalCompoundsOrWholeWords() {
        val clear = analyzeModelChoice(0.96, timeFrequency = 1)
        assertEquals("Handballspielzeug", clear.safeAutoReplaceCandidate())
        val wholeWords = analyzeModelChoice(0.96, wholeWords = true)
        assertEquals("Handballspielzeug", wholeWords.safeAutoReplaceCandidate())
    }

    @Test
    fun tiedWeakRepairsDoNotGainPermissionFromTwoSaturatedScores() {
        val result = analyzeModelChoice(0.96, timeFrequency = 5, otherFrequency = 5, prefixFrequency = 5)
        assertEquals(2, result.candidates.size)
        assertNull(result.safeAutoReplaceCandidate())
    }

    private fun analyzeModelChoice(
        runnerConfidence: Double,
        timeFrequency: Int = 121,
        otherFrequency: Int = 84,
        prefixFrequency: Int = 95,
        wholeWords: Boolean = false
    ): WordAnalysisResult {
        val dictionary = FakeDictionaryRepository().apply {
            isReady = true
            if (wholeWords) {
                addTestEntry("Handballspielzeit", timeFrequency)
                addTestEntry("Handballspielzeug", 84)
            } else {
                addTestEntry("Handball", prefixFrequency)
                addTestEntry("Spielzeit", timeFrequency)
                addTestEntry("Spielzeug", otherFrequency)
            }
        }
        var modelCalled = false
        val model = object : ContextLanguageModelReranker {
            override val isReady = true
            override fun rerankCandidates(
                session: AnalysisSessionContext,
                typed: String,
                candidates: List<WordCorrectionCandidate>,
                deadlineMs: Long
            ): List<WordCorrectionCandidate> {
                modelCalled = true
                assertEquals(2, candidates.size)
                if (timeFrequency == 121) {
                    assertEquals("Handballspielzeit", candidates.first().word)
                    assertEquals(0.70, candidates.first().confidence, 0.001)
                }
                return candidates.sortedByDescending { it.word == "Handballspielzeug" }.map {
                    it.copy(
                        origin = CandidateOrigin.LM_RERANKED,
                        confidence = if (it.word == "Handballspielzeug") 0.96 else runnerConfidence
                    )
                }
            }
        }
        val checker = GermanCompoundAnalyzer({ dictionary }, lmRerankerProvider = { model })
        val result = checker.analyzeWord("Handballspielzeut", session.copy(precedingText = "meeting"))
        assertTrue(modelCalled)
        return result
    }

    @Test
    fun repairsAfterThreeIntactPartsAreSuggestionsOnly() {
        val expected = "Fahrradreifenwechseltermin"
        assertFalse(german.isKnownWord(expected))
        for (typed in listOf("Fahrradreifenwechselterimn", "Fahrradreifenwechseltermim", "Fahrradreifenwechselterxmin")) {
            val result = analyzer.analyzeWord(typed, session)
            assertEquals(typed, expected, result.candidates.firstOrNull()?.word)
            assertTrue(result.shouldOfferInSuggestionBar())
            assertNull(result.safeAutoReplaceCandidate())
        }
    }

    @Test
    fun nounCompletionsNeverBecomeCorrectionsEvenWhenAnotherRepairLooksPlausible() {
        for ((typed, target) in listOf(
            "Fahrradreifenwechs" to "Fahrradreifenwechsel",
            "Fahrradreifenwechselterm" to "Fahrradreifenwechseltermin",
            "Cloudschutzplan" to "Cloudschutzplanung"
        )) {
            val result = analyzer.analyzeWord(typed, session)
            assertEquals(typed, target, result.compoundCompletion)
            assertNull(result.safeAutoReplaceCandidate())
            val boundary = analyzer.analyzeWord(typed, session.copy(includeCompoundCompletion = false))
            assertNull(boundary.compoundCompletion)
            assertNull(boundary.safeAutoReplaceCandidate())
        }
    }

    @Test
    fun protectsActiveLanguagesAndNeverExtendsUnanchoredOrTechnicalTokens() {
        for (word in listOf("Cloudschutz", "Fahrradreifenwechseltermin", "Meeting", "Zeit")) {
            val result = analyzer.analyzeWord(word, session)
            assertTrue(word, result.verdict in listOf(WordVerdict.KNOWN, WordVerdict.VALID_COMPOUND))
            assertNull(result.safeAutoReplaceCandidate())
            assertFalse(result.shouldMarkAsSpellingError())
        }
        for (word in listOf("Xyzzwechs", "CloudWechs", "Cloud42wechs", "Cloudwec", "a".repeat(49))) {
            assertNull(word, analyzer.analyzeWord(word, session).compoundCompletion)
        }
    }

    @Test
    fun recognitionAtBoundaryDoesNotRunFuzzySearch() {
        val repo = object : DictionaryRepository by german {
            override fun symSpellLookupExtended(
                term: String, maxSuggestions: Int, usePersonalization: Boolean,
                includeSuffixIndex: Boolean, maxEditDistance: Int
            ): List<SymSpell.SuggestItem> = error("No fuzzy lookup during recognition")
        }
        val checker = GermanCompoundAnalyzer({ repo })
        val boundary = session.copy(recognitionOnly = true, includeCompoundCompletion = false)
        assertEquals(WordVerdict.VALID_COMPOUND, checker.analyzeWord("Fahrradreifen", boundary).verdict)
        assertEquals(WordVerdict.AMBIGUOUS, checker.analyzeWord("Fahrradreifne", boundary).verdict)
    }

    @Test
    fun dutchCompoundsUseOnlyExactPrimaryWordsAndAnOptionalLinkingS() {
        val repo = FakeDictionaryRepository().apply {
            isReady = true
            for (part in listOf("ziekenhuis", "bezoek", "arbeid", "markt", "dag", "kind", "waren", "schule")) {
                addTestEntry(part, 180)
            }
        }
        val checker = GermanCompoundAnalyzer({ repo }, { listOf(english) })
        val dutch = session.copy(locale = Locale.forLanguageTag("nl-NL"))
        for ((word, parts) in listOf(
            "ziekenhuisbezoek" to listOf("ziekenhuis", "bezoek"),
            "arbeidsmarkt" to listOf("arbeid", "s+markt"),
            "ziekenhuisbezoekdag" to listOf("ziekenhuis", "bezoek", "dag")
        )) {
            val result = checker.analyzeWord(word, dutch)
            assertEquals(word, WordVerdict.VALID_COMPOUND, result.verdict)
            assertEquals(word, parts, result.exactSegments)
            assertFalse(result.shouldMarkAsSpellingError())
            assertNull(result.compoundCompletion)
            assertTrue(result.candidates.isEmpty())
            assertNull(result.safeAutoReplaceCandidate())
        }
        for (word in listOf("kinderwaren", "schulmarkt", "marktlich", "cloudmarkt", "arbeidsmarkr")) {
            val result = checker.analyzeWord(word, dutch)
            assertFalse(word, result.verdict == WordVerdict.VALID_COMPOUND)
            assertNull(word, result.safeAutoReplaceCandidate())
        }
    }

    @Test
    fun germanLinkingElementsAndRepairsDoNotApplyToDutch() {
        val repo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("kind", 180)
            addTestEntry("waren", 180)
        }
        val result = GermanCompoundAnalyzer({ repo }).analyzeWord("kinderwagen", session.copy(locale = Locale.forLanguageTag("nl")))
        assertTrue(result.candidates.isEmpty())
        assertNull(result.safeAutoReplaceCandidate())
    }

    @Test
    fun exactCompoundsRemainProtectedWhenADerivationWouldHideATransposition() {
        for (word in listOf("unterscheiden", "unterschiedlich", "verbinden", "verbindet",
            "beschrieb", "Beschreibung", "Zeit", "Raum", "Zeitarum")) german.addTestEntry(word, 180)
        for ((word, target) in listOf("unterscheidlich" to "unterschiedlich", "verbindte" to "verbindet",
            "Beschriebung" to "Beschreibung")) {
            assertEquals(word, target, analyzer.analyzeWord(word, session).candidates.firstOrNull()?.word)
        }
        assertEquals(WordVerdict.VALID_COMPOUND, analyzer.analyzeWord("Zeitraum", session).verdict)
    }

    @Test
    fun inferredStemsAndNominalizationsNeedIndependentSupport() {
        for (word in listOf("Heizung", "Kosten", "Abrechnung", "Arbeitszeit", "bescheinigen")) german.addTestEntry(word, 160)
        val pairs = listOf("Heizkostenabrechnung" to "Heizkostenabrechnugn",
            "Arbeitszeitbescheinigung" to "Arbeitszeitbescheinignug")
        for ((word, _) in pairs) assertFalse(analyzer.analyzeWord(word, session).verdict == WordVerdict.VALID_COMPOUND)
        german.addTestEntry("Heizer", 160)
        german.addTestEntry("bescheinigt", 160)
        for ((word, typo) in pairs) {
            assertEquals(word, WordVerdict.VALID_COMPOUND, analyzer.analyzeWord(word, session).verdict)
            val result = analyzer.analyzeWord(typo, session)
            assertEquals(word, result.candidates.firstOrNull()?.word)
            assertTrue(result.autoReplaceBlocked)
            assertNull(result.safeAutoReplaceCandidate())
        }
    }
}
