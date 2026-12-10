package rocks.pkb.plektra.core.suggestions

import android.view.textservice.SuggestionsInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.Locale

class Phase1CompoundAndSpellCheckerTest {

    private lateinit var deRepo: FakeDictionaryRepository
    private lateinit var enRepo: FakeDictionaryRepository
    private lateinit var arbiter: AnalysisPriorityArbiter
    private lateinit var analyzer: GermanCompoundAnalyzer
    private lateinit var spellChecker: PlektraSpellCheckerCore

    @Before
    fun setUp() {
        deRepo = FakeDictionaryRepository().apply {
            isReady = true
            // High-frequency German base dictionary entries (1..255 scaled range)
            addTestEntry("kaffee", 190)
            addTestEntry("maschine", 195)
            addTestEntry("maschinen", 180)
            addTestEntry("reparatur", 160)
            addTestEntry("wochenende", 200)
            addTestEntry("wochenend", 140)
            addTestEntry("ausflug", 170)
            addTestEntry("planung", 185)
            addTestEntry("tastatur", 165)
            addTestEntry("beleuchtung", 165)
            addTestEntry("modus", 175)
            addTestEntry("steuer", 185)
            addTestEntry("erklärung", 190)
            addTestEntry("frist", 160)
            addTestEntry("schule", 210)
            addTestEntry("bus", 195)
            addTestEntry("fahrplan", 170)
            addTestEntry("klimawandel", 180)
            addTestEntry("urlaub", 205)
            addTestEntry("ein", 240)
            addTestEntry("nein", 230)
            addTestEntry("zombie", 150)
            addTestEntry("modernisierung", 145)
            addTestEntry("nebensächlich", 140)
            addTestEntry("haus", 220)
        }
        enRepo = FakeDictionaryRepository().apply {
            isReady = true
            addTestEntry("smartphone", 190)
            addTestEntry("cloud", 185)
        }
        arbiter = AnalysisPriorityArbiter()
        analyzer = GermanCompoundAnalyzer(
            primaryRepositoryProvider = { deRepo },
            extraRepositoriesProvider = { listOf(enRepo) },
            priorityArbiter = arbiter
        )
        spellChecker = PlektraSpellCheckerCore(analyzer)
    }

    private fun deSession(priority: AnalysisPriority = AnalysisPriority.IME_INTERACTIVE) =
        AnalysisSessionContext(
            sessionId = "test-session",
            locale = Locale.GERMAN,
            priority = priority,
            usePersonalization = true,
            keyboardLayout = "qwertz"
        )

    @Test
    fun personalUserWordTakesEffectImmediatelyWithoutRetraining() {
        val novelPersonalWord = "PlektraKoffer"
        // Before adding to user dictionary: not KNOWN
        val before = analyzer.analyzeWord(novelPersonalWord, deSession())
        assertTrue(before.verdict != WordVerdict.KNOWN)

        // Add to personal dictionary -> immediately KNOWN for both IME and SpellChecker!
        deRepo.addUserEntryQuick(novelPersonalWord)
        val afterIme = analyzer.analyzeWord(novelPersonalWord, deSession(AnalysisPriority.IME_INTERACTIVE))
        assertEquals(WordVerdict.KNOWN, afterIme.verdict)
        assertTrue(afterIme.isPersonalWord)
        assertNull(afterIme.safeAutoReplaceCandidate())

        val scSession = spellChecker.createSessionContext(Locale.GERMAN)
        val scDecision = spellChecker.evaluateWord(novelPersonalWord, scSession)
        assertEquals(WordVerdict.KNOWN, scDecision.verdict)
        assertFalse(scDecision.shouldMarkAsTypo)
        assertEquals(SuggestionsInfo.RESULT_ATTR_IN_THE_DICTIONARY, scDecision.suggestionsAttributes)
    }

    @Test
    fun validNovelCompoundsAndInflectionsAreProtectedFromMarkAndAutoReplace() {
        val validCases = listOf(
            "Kaffeemaschinenreparatur",
            "Wochenendausflugsplanung",
            "Tastaturbeleuchtungsmodus",
            "Schulbusfahrplan",
            "Modernisierungen",
            "Nebensächliches"
        )
        val scSession = spellChecker.createSessionContext(Locale.GERMAN)
        for (word in validCases) {
            val res = analyzer.analyzeWord(word, deSession())
            assertEquals("Expected VALID_COMPOUND for $word", WordVerdict.VALID_COMPOUND, res.verdict)
            assertNull("Must not auto-replace valid compound $word", res.safeAutoReplaceCandidate())
            assertFalse("Must not mark valid compound $word", res.shouldMarkAsSpellingError())

            val sc = spellChecker.evaluateWord(word, scSession)
            assertFalse("SpellChecker must not underline $word", sc.shouldMarkAsTypo)
            assertEquals(SuggestionsInfo.RESULT_ATTR_IN_THE_DICTIONARY, sc.suggestionsAttributes)
        }
    }

    @Test
    fun kofferworteAndAcronymsAreProtectedFromSpellCheckAndAutoReplace() {
        val protectedWords = listOf("Jein", "Kurlaub", "Smombie", "Workation", "ONNX", "SymSpell")
        val scSession = spellChecker.createSessionContext(Locale.GERMAN)
        for (word in protectedWords) {
            val res = analyzer.analyzeWord(word, deSession())
            assertEquals("Expected AMBIGUOUS for $word", WordVerdict.AMBIGUOUS, res.verdict)
            assertNull("Must not auto-replace $word", res.safeAutoReplaceCandidate())

            val sc = spellChecker.evaluateWord(word, scSession)
            assertFalse("SpellChecker must not underline $word", sc.shouldMarkAsTypo)
        }
    }

    @Test
    fun brokenGermanCompoundsAreRepairedAcrossPrefixMiddleSuffixAndSeam() {
        val cases = listOf(
            Triple("Kaffeemaschienenreparatur", "Kaffeemaschinenreparatur", false), // non-repeated insertion -> Top-1 suggestion bar (OOD-safe!)
            Triple("Wochenendausflugsplanunh", "Wochenendausflugsplanung", true),
            Triple("Steuererklarungsfrist", "Steuererklärungsfrist", true),
            Triple("Tastaturbeleuchtunsgmodus", "Tastaturbeleuchtungsmodus", true),
            Triple("Klimawandrl", "Klimawandel", true)
        )
        val scSession = spellChecker.createSessionContext(Locale.GERMAN)
        for ((typed, expected, requireAutoReplace) in cases) {
            val res = analyzer.analyzeWord(typed, deSession())
            assertNotNull("Expected candidate for $typed", res.candidates.firstOrNull())
            assertEquals("Expected Top-1 repair for $typed", expected, res.candidates.first().word)
            assertTrue("Should offer repair in suggestion bar for $typed", res.shouldOfferInSuggestionBar())
            if (requireAutoReplace) {
                assertEquals("Expected LIKELY_TYPO for $typed", WordVerdict.LIKELY_TYPO, res.verdict)
                assertEquals("Expected safe auto-replace for $typed", expected, res.safeAutoReplaceCandidate())
                val sc = spellChecker.evaluateWord(typed, scSession)
                assertTrue("SpellChecker should mark broken compound $typed", sc.shouldMarkAsTypo)
                assertEquals(expected, sc.suggestions.first())
                assertTrue((sc.suggestionsAttributes and SuggestionsInfo.RESULT_ATTR_LOOKS_LIKE_TYPO) != 0)
            }
        }
    }

    @Test
    fun separateConsumerThresholdsEnforceSuggestLessThanMarkLessThanAutoReplace() {
        val thresholds = ConsumerDecisionThresholds(
            suggestMinConfidence = 0.25,
            spellCheckMarkMinConfidence = 0.62,
            autoReplaceMinConfidence = 0.78
        )
        // Candidate with confidence 0.70 -> Suggest YES, SpellChecker mark YES, IME auto-replace NO!
        val mediumTypo = WordAnalysisResult(
            typed = "Testworr",
            verdict = WordVerdict.LIKELY_TYPO,
            candidates = listOf(
                WordCorrectionCandidate("Testwort", 1, 0.5, 0.70, CandidateOrigin.FULL_SYMSPELL, keyboardPlausible = true)
            ),
            bestConfidence = 0.70
        )
        assertTrue(mediumTypo.shouldOfferInSuggestionBar(thresholds))
        assertTrue(mediumTypo.shouldMarkAsSpellingError(thresholds))
        assertNull(mediumTypo.safeAutoReplaceCandidate(thresholds))

        // Ambiguous word with weak candidate 0.40 -> Suggest YES, SpellChecker mark NO, IME auto-replace NO!
        val ambiguous = WordAnalysisResult(
            typed = "Kurlaub",
            verdict = WordVerdict.AMBIGUOUS,
            candidates = listOf(
                WordCorrectionCandidate("Urlaub", 1, 1.0, 0.40, CandidateOrigin.FULL_SYMSPELL, keyboardPlausible = false)
            ),
            bestConfidence = 0.40
        )
        assertTrue(ambiguous.shouldOfferInSuggestionBar(thresholds))
        assertFalse(ambiguous.shouldMarkAsSpellingError(thresholds))
        assertNull(ambiguous.safeAutoReplaceCandidate(thresholds))
    }

    @Test
    fun epochCoordinatorEnforcesRealDeadlineWithBlockedRefinerAndSingleCommit() = kotlinx.coroutines.runBlocking {
        val coordinator = SuggestionEpochCoordinator(computeDeadlineMs = 45L)
        val committed = mutableListOf<SuggestionSnapshot>()

        // 1. Fast refiner within deadline -> exactly ONE commit (the refined snapshot)
        val e1 = coordinator.nextEpoch()
        val fastSlots = listOf(SuggestionResult("fast", 1, 1.0, SuggestionSource.MAIN))
        val refinedSlots = listOf(SuggestionResult("refined", 1, 2.0, SuggestionSource.MAIN))
        coordinator.executeWithDeadline(
            epoch = e1,
            fastpathProvider = { fastSlots },
            slowRefinerProvider = { _, _ ->
                kotlinx.coroutines.delay(5L)
                refinedSlots
            },
            onCommit = { committed.add(it) }
        )
        assertEquals(1, committed.size)
        assertEquals("refined", committed[0].slots.first().candidate)
        assertFalse(committed[0].timedOut)

        // Duplicate commit for same epoch e1 MUST be rejected (0% jumping!)
        val dupAccepted = coordinator.commitOnce(SuggestionSnapshot(e1, fastSlots)) { committed.add(it) }
        assertFalse(dupAccepted)
        assertEquals(1, committed.size)

        // 2. Blocked refiner (500 ms) -> MUST publish fastpath AT the 45 ms deadline, NOT wait 500 ms!
        val e2 = coordinator.nextEpoch()
        val t0 = System.nanoTime()
        coordinator.executeWithDeadline(
            epoch = e2,
            fastpathProvider = { fastSlots },
            slowRefinerProvider = { _, _ ->
                kotlinx.coroutines.delay(500L)
                refinedSlots
            },
            onCommit = { committed.add(it) }
        )
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
        assertEquals(2, committed.size)
        assertEquals("fast", committed[1].slots.first().candidate)
        assertTrue(committed[1].timedOut)
        assertTrue("Expected deadline fallback well under 250 ms, took ${elapsedMs}ms", elapsedMs < 250.0)

        // 3. Stale epoch commit after a newer keystroke MUST be dropped
        val e3 = coordinator.nextEpoch()
        val e4 = coordinator.nextEpoch()
        assertFalse(coordinator.commitOnce(SuggestionSnapshot(e3, fastSlots)) { committed.add(it) })
        assertTrue(coordinator.commitOnce(SuggestionSnapshot(e4, refinedSlots)) { committed.add(it) })
        assertEquals(3, committed.size)
        assertEquals(e4, committed.last().inputEpoch)
    }

    @Test
    fun symSpellConcurrentWarmupLookupAndAddWordIsThreadSafe() {
        val sym = SymSpell(maxEditDistance = 2, prefixLength = 7)
        val seedWords = listOf(
            "klimawandel", "kaffeemaschine", "tastaturbeleuchtung", "wochenendausflug",
            "steuererklärung", "fahrradwerkstatt", "datensicherung", "wohnungstür"
        )
        seedWords.forEachIndexed { idx, w -> sym.addWord(w, 1000 - idx * 10) }

        val errors = java.util.concurrent.CopyOnWriteArrayList<Throwable>()
        val threads = (0 until 4).map { tid ->
            Thread {
                try {
                    repeat(60) { iter ->
                        val res = sym.lookup("klimawandrl", maxSuggestions = 5, includeSuffixIndex = (iter % 2 == 0))
                        assertTrue(res.isNotEmpty())
                        if (tid == 0 && iter % 5 == 0) {
                            sym.addWord("neueskompositum$iter", 500)
                        }
                    }
                } catch (t: Throwable) {
                    errors.add(t)
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(10_000) }
        assertTrue("Concurrent SymSpell errors: $errors", errors.isEmpty())
    }

    @Test(expected = IllegalArgumentException::class)
    fun thresholdsEnforceStrictOrdering() {
        ConsumerDecisionThresholds(0.50, 0.50, 0.80)
    }

    @Test
    fun priorityArbiterCooperativelyPreemptsBackgroundSpellCheckerAndSupportsPluggableLmHook() {
        assertFalse(arbiter.isImeBusy)
        arbiter.runImeInteractive {
            assertTrue(arbiter.isImeBusy)
            assertTrue(arbiter.shouldDeferBackgroundWork())
            // Background spell-checker cooperatively defers while IME is active!
            val bgRes = analyzer.analyzeWord("Klimawandrl", deSession(AnalysisPriority.SPELL_CHECKER_BACKGROUND))
            assertEquals(WordVerdict.AMBIGUOUS, bgRes.verdict)
            assertTrue(bgRes.candidates.isEmpty())
        }
        assertFalse(arbiter.isImeBusy)

        var lmCalled = false
        val stubLm = object : ContextLanguageModelReranker {
            override val isReady: Boolean = true
            override fun rerankCandidates(
                session: AnalysisSessionContext,
                typed: String,
                candidates: List<WordCorrectionCandidate>,
                deadlineMs: Long
            ): List<WordCorrectionCandidate> {
                lmCalled = true
                return candidates.map { it.copy(origin = CandidateOrigin.LM_RERANKED) }
            }
        }
        val lmAnalyzer = GermanCompoundAnalyzer(
            primaryRepositoryProvider = { deRepo },
            lmRerankerProvider = { stubLm }
        )
        val res = lmAnalyzer.analyzeWord("Klimawandrl", deSession())
        assertTrue(lmCalled)
        assertEquals(CandidateOrigin.LM_RERANKED, res.candidates.first().origin)
    }
}
