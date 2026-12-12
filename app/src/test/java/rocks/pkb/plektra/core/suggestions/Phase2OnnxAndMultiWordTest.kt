package rocks.pkb.plektra.core.suggestions

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.Locale

class Phase2OnnxAndMultiWordTest {

    private val evalBase: File = System.getenv("PLEKTRA_BENCH_DIR")
        ?.takeIf { it.isNotBlank() }
        ?.let(::File)
        ?: listOf(File(".local-work/prediction-bench-v2"), File("../.local-work/prediction-bench-v2"))
            .firstOrNull { it.isDirectory }
        ?: File(".local-work/prediction-bench-v2")
    private val reference = if (!System.getenv("PLEKTRA_LM_BUNDLES_DIR").isNullOrBlank()) {
        germanLmReferenceDir()
    } else null
    private val tokenizerFile = File(evalBase, "tokenizers/bpe_de_en_8k_linkclean/tokenizer.json")
        .let { if (it.isFile || reference == null) it else File(reference, "tokenizer.json") }
    private val statelessReference = File(evalBase, "runs/R05a_compact30m_clean_s1/onnx_export/model_qint8_perchannel_nolmhead.onnx")
        .let { if (it.isFile || reference == null) it else File(reference, "R05a_27M_stateless_int8.onnx") }
    private val parityFixtureFile = File(evalBase, "compound_eval/bpe_parity_fixture.json")
    private val kvModelDir = File(evalBase, "compound_eval/onnx_kv/R05a_27M")

    @Test
    fun extremeLanguageModelMarginCannotPromoteDisplayOnlyCompounds() {
        OnnxLmReranker(OnnxLmConfig(File("."))).use { model ->
            val candidate = WordCorrectionCandidate(
                "Datenschutzbeauftragter", 1, 0.9, 0.4, CandidateOrigin.COMPOUND_SUFFIX_ANCHORED,
                segments = listOf("Daten", "schutz", "beauftragter"), keyboardPlausible = false
            )
            for (typed in listOf("Datenschutzbeauftragte", "Datenschutzbeauftragter")) {
                for (input in listOf(candidate, candidate.copy(keyboardPlausible = true, autoReplaceBlocked = true))) {
                    val ranked = model.calibrateWithLm(typed, input, 1_000.0, "qwertz")
                    assertFalse(ranked.keyboardPlausible)
                    assertEquals(input.autoReplaceBlocked, ranked.autoReplaceBlocked)
                    val analysis = WordAnalysisResult(typed, WordVerdict.LIKELY_TYPO, candidates = listOf(ranked))
                    assertEquals(null, analysis.safeAutoReplaceCandidate())
                }
            }
        }
    }

    @Test
    fun pureKotlinBpeTokenizerMatchesHuggingFace100PercentAndAvoidsOffByOne() {
        assumeTrue("Clean tokenizer.json not present", tokenizerFile.isFile && parityFixtureFile.isFile)
        val tok = ByteLevelBpeTokenizer.fromFile(tokenizerFile)
        assertEquals(8192, tok.vocabSize)

        val fixture = Json.parseToJsonElement(parityFixtureFile.readText()).jsonObject
        val samples = fixture["samples"]!!.jsonArray
        assertTrue(samples.size >= 15)

        for (item in samples) {
            val obj = item.jsonObject
            val text = obj["text"]!!.jsonPrimitive.content
            val expectedIds = obj["ids"]!!.jsonArray.map { it.jsonPrimitive.int }.toIntArray()
            val actualIds = tok.encode(text)
            assertArrayEquals("BPE token ID mismatch for: $text", expectedIds, actualIds)
            assertEquals("Round-trip decode mismatch for: $text", text, tok.decode(actualIds))
        }

        // Verify wordTokenSpan NEVER skips the leading `Ġ`-prefixed word token (WS-R4 regression test)
        val (fullIds, wordStart) = tok.wordTokenSpan("Ich sehe das ", "Haus")
        assertTrue("wordStart must leave >= 1 token for Haus", wordStart < fullIds.size)
        val decodedWord = tok.decode(fullIds.copyOfRange(wordStart, fullIds.size)).trim()
        assertEquals("Haus", decodedWord)

        val (fullIds2, wordStart2) = tok.wordTokenSpan("In der Firma sprechen alle nur ", "Denglisch")
        assertTrue(wordStart2 < fullIds2.size)
        assertEquals("Denglisch", tok.decode(fullIds2.copyOfRange(wordStart2, fullIds2.size)).trim())
    }

    @Test
    fun onnxRerankerDegradesSafelyWhenModelFilesMissing() {
        val missingDir = File("/tmp/plektra_nonexistent_model_dir_phase2")
        val reranker = OnnxLmReranker(OnnxLmConfig(modelDir = missingDir))
        assertFalse(reranker.load())
        assertFalse(reranker.isReady)

        val inputCands = listOf(
            WordCorrectionCandidate("Haus", 1, 1.0, 0.80, CandidateOrigin.FULL_SYMSPELL)
        )
        val session = AnalysisSessionContext("s-missing", Locale.GERMAN, precedingText = "Ich sehe das")
        val out = reranker.rerankCandidates(session, "Hais", inputCands, deadlineMs = 65L)
        assertEquals(inputCands, out)
        assertTrue(reranker.predictNextWords(session, 3, MultiWordSlotPolicy(enabled = true), 65L).isEmpty())
        reranker.close()
    }

    @Test
    fun onnxKvCacheRerankerHonorsTightDeadlineAndSupportsNextWordAndSlot2Phrase() {
        assumeTrue("Local R05a KV-Cache ONNX not present", tokenizerFile.isFile && kvModelDir.isDirectory)
        val reranker = OnnxLmReranker(
            OnnxLmConfig(
                modelDir = kvModelDir,
                tokenizerFile = tokenizerFile,
                intraOpThreads = 2
            )
        )
        try {
            assertTrue("Expected KV-Cache ONNX to load", reranker.load())
            assertTrue(reranker.isReady)
            assertTrue(reranker.isKvCacheActive)

            val session = AnalysisSessionContext(
                sessionId = "s-kv-test",
                locale = Locale.GERMAN,
                precedingText = "Ich möchte morgen früh"
            )
            val cands = listOf(
                WordCorrectionCandidate("einkaufen", 1, 1.0, 0.70, CandidateOrigin.FULL_SYMSPELL),
                WordCorrectionCandidate("einlaufen", 1, 1.0, 0.70, CandidateOrigin.FULL_SYMSPELL)
            )

            // 1. Tight deadline (1 ms) -> MUST immediately return Phase-1 candidates untouched (0% jump)
            val timedOutOut = reranker.rerankCandidates(session, "einkaufem", cands, deadlineMs = 1L)
            assertEquals(cands, timedOutOut)

            // 2. Normal 65 ms deadline -> reranks contextually and prefers "einkaufen"
            val reranked = reranker.rerankCandidates(session, "einkaufem", cands, deadlineMs = 65L)
            assertEquals("einkaufen", reranked.first().word)
            assertEquals(CandidateOrigin.LM_RERANKED, reranked.first().origin)

            // 3. KV-cached next-word prediction with Slot-2 multi-word policy (Slot 0 & 1 strictly 1-word!)
            val nwSlots = reranker.predictNextWords(
                session = AnalysisSessionContext("s-nw", Locale.GERMAN, precedingText = "Ich möchte"),
                maxSuggestions = 3,
                multiWordPolicy = MultiWordSlotPolicy(
                    enabled = true,
                    minFirstWordProb = 0.05,
                    minContinuationProb = 0.05,
                    maxPhraseChars = 22
                ),
                deadlineMs = 65L
            )
            assertTrue("Expected next-word slots", nwSlots.isNotEmpty())
            assertFalse("Slot 0 must strictly be 1-word", nwSlots[0].candidate.contains(' '))
            if (nwSlots.size >= 2) {
                assertFalse("Slot 1 must strictly be 1-word", nwSlots[1].candidate.contains(' '))
            }
            if (nwSlots.size == 3) {
                assertTrue("Slot 2 must fit <= 22 chars", nwSlots[2].candidate.length <= 22)
            }
        } finally {
            reranker.close()
        }
    }

    @Test
    fun multiWordSlotComposerNeverDilutesSlot0OrSlot1AndEnforcesMaxChars() {
        val oneWords = listOf(
            SuggestionResult("morgen", 0, 0.40, SuggestionSource.MAIN, SuggestionKind.NEXT_WORD),
            SuggestionResult("heute", 0, 0.25, SuggestionSource.MAIN, SuggestionKind.NEXT_WORD),
            SuggestionResult("gerne", 0, 0.15, SuggestionSource.MAIN, SuggestionKind.NEXT_WORD)
        )
        val goodPhrase = SuggestionResult("morgen früh", 0, 0.20, SuggestionSource.MAIN, SuggestionKind.NEXT_WORD)
        val tooLongPhrase = SuggestionResult("morgen frühzeitig einkaufen", 0, 0.20, SuggestionSource.MAIN, SuggestionKind.NEXT_WORD)

        // Policy enabled + fitting phrase -> Slot 0 & 1 preserved, Slot 2 gets phrase!
        val composed = MultiWordSlotComposer.composeNextWordSlots(
            oneWordCandidates = oneWords,
            phraseCandidate = goodPhrase,
            policy = MultiWordSlotPolicy(enabled = true, maxPhraseChars = 22),
            maxSuggestions = 3
        )
        assertEquals(listOf("morgen", "heute", "morgen früh"), composed.map { it.candidate })

        // Phrase > 22 chars -> rejected, falls back cleanly to 1-word Slot 2!
        val fallback = MultiWordSlotComposer.composeNextWordSlots(
            oneWordCandidates = oneWords,
            phraseCandidate = tooLongPhrase,
            policy = MultiWordSlotPolicy(enabled = true, maxPhraseChars = 22),
            maxSuggestions = 3
        )
        assertEquals(listOf("morgen", "heute", "gerne"), fallback.map { it.candidate })

        // Policy disabled -> strictly 1-word slots
        val disabled = MultiWordSlotComposer.composeNextWordSlots(
            oneWordCandidates = oneWords,
            phraseCandidate = goodPhrase,
            policy = MultiWordSlotPolicy(enabled = false),
            maxSuggestions = 3
        )
        assertEquals(listOf("morgen", "heute", "gerne"), disabled.map { it.candidate })

        // Fewer than 2 valid 1-word candidates -> NEVER put a phrase into Slot 0 or Slot 1!
        val singleOnly = MultiWordSlotComposer.composeNextWordSlots(
            oneWordCandidates = listOf(
                SuggestionResult("morgen", 0, 0.40, SuggestionSource.MAIN, SuggestionKind.NEXT_WORD),
                SuggestionResult("morgen\u00A0welt", 0, 0.30, SuggestionSource.MAIN, SuggestionKind.NEXT_WORD), // Unicode NBSP rejected
                SuggestionResult("morgen\u0085welt", 0, 0.25, SuggestionSource.MAIN, SuggestionKind.NEXT_WORD)  // U+0085 NEXT LINE rejected
            ),
            phraseCandidate = goodPhrase,
            policy = MultiWordSlotPolicy(enabled = true, maxPhraseChars = 22),
            maxSuggestions = 3
        )
        assertEquals(listOf("morgen"), singleOnly.map { it.candidate })

        // Even if policy configures maxPhraseChars > 22, hard 22-char ceiling is strictly enforced!
        val hardCapFallback = MultiWordSlotComposer.composeNextWordSlots(
            oneWordCandidates = oneWords,
            phraseCandidate = tooLongPhrase,
            policy = MultiWordSlotPolicy(enabled = true, maxPhraseChars = 40),
            maxSuggestions = 3
        )
        assertEquals(listOf("morgen", "heute", "gerne"), hardCapFallback.map { it.candidate })
    }

    @Test
    fun bpeTokenizerHandlesAddedTokensUnicodeWhitespaceAndWordBoundaryTruncation() {
        assumeTrue("Clean tokenizer.json not present", tokenizerFile.isFile)
        val tok = ByteLevelBpeTokenizer.fromFile(tokenizerFile)

        // 1. Literal added tokens must map directly to their exact special IDs without BPE splitting
        val specialIds = tok.encode("<|eos|>Hallo<|pad|>")
        assertTrue(specialIds.isNotEmpty())
        assertEquals(tok.eosTokenId, specialIds.first())
        assertEquals(tok.padTokenId, specialIds.last())

        // 2. Unicode whitespace (\u00A0 NBSP) round-trips cleanly under UNICODE_CHARACTER_CLASS
        val nbspText = "Hallo\u00A0Welt"
        assertEquals(nbspText, tok.decode(tok.encode(nbspText)))

        // 3. Truncation through long context ALWAYS preserves >= 1 context token and the full target word!
        val longCtx = "Das ist ein sehr langer deutscher Satz mit vielen Wörtern vor dem eigentlichen Zielwort"
        val (truncIds, truncStart) = tok.wordTokenSpan(longCtx, "Datenschutzbeauftragter", maxTotalTokens = 10)
        assertTrue("Expected non-empty truncated span", truncIds.isNotEmpty())
        assertTrue("Expected >= 1 conditioning context token", truncStart >= 1)
        assertTrue("Expected total tokens <= 10", truncIds.size <= 10)
        assertEquals("Datenschutzbeauftragter", tok.decode(truncIds.copyOfRange(truncStart, truncIds.size)).trim())

        // 4. Target word that cannot fit with a conditioning token is cleanly rejected (never corrupted!)
        val (rejectIds, rejectStart) = tok.wordTokenSpan("Kontext", "Datenschutzbeauftragter", maxTotalTokens = 2)
        assertEquals(0, rejectIds.size)
        assertEquals(0, rejectStart)
    }

    @Test
    fun onnxRerankerEnforcesBoundedLockContentionAndPostInferenceDeadlineGate() {
        assumeTrue("Local R05a KV-Cache ONNX not present", tokenizerFile.isFile && kvModelDir.isDirectory)

        // 1. Contended lock held by another thread past deadline -> immediate baseline fallback!
        val contendedReranker = OnnxLmReranker(
            OnnxLmConfig(modelDir = kvModelDir, tokenizerFile = tokenizerFile, intraOpThreads = 1)
        )
        try {
            assertTrue(contendedReranker.load())
            val session = AnalysisSessionContext("s-contend", Locale.GERMAN, precedingText = "Ich möchte morgen")
            val cands = listOf(
                WordCorrectionCandidate("einkaufen", 1, 1.0, 0.70, CandidateOrigin.FULL_SYMSPELL)
            )
            val lockHeld = java.util.concurrent.CountDownLatch(1)
            val releaseLock = java.util.concurrent.CountDownLatch(1)
            val holder = Thread {
                contendedReranker.stateLock.lock()
                try {
                    lockHeld.countDown()
                    releaseLock.await(5, java.util.concurrent.TimeUnit.SECONDS)
                } finally {
                    contendedReranker.stateLock.unlock()
                }
            }
            holder.start()
            assertTrue(lockHeld.await(2, java.util.concurrent.TimeUnit.SECONDS))
            try {
                val t0 = System.nanoTime()
                val res = contendedReranker.rerankCandidates(session, "einkaufem", cands, deadlineMs = 15L)
                val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
                assertEquals("Contended lock must return baseline untouched", cands, res)
                assertTrue("Contended lock must respect deadline (was ${elapsedMs}ms)", elapsedMs < 80.0)
                assertTrue("Expected deadlineFallbackCount >= 1", contendedReranker.deadlineFallbackCount >= 1L)
            } finally {
                releaseLock.countDown()
                holder.join(2000)
            }
        } finally {
            contendedReranker.close()
        }

        // 2. Simulated late-finishing inference (clock advances past deadline mid-call) -> MUST discard late result!
        var fakeClockNs = 1_000_000_000L
        var calls = 0
        val lateClockReranker = OnnxLmReranker(
            config = OnnxLmConfig(modelDir = kvModelDir, tokenizerFile = tokenizerFile, intraOpThreads = 1),
            clockNanos = {
                calls++
                // Advance clock by 25ms on every check after the first 2 so final inference exceeds 40ms deadline!
                if (calls > 2) fakeClockNs += 25_000_000L
                fakeClockNs
            }
        )
        try {
            assertTrue(lateClockReranker.load())
            val session = AnalysisSessionContext("s-late", Locale.GERMAN, precedingText = "Ich möchte morgen")
            val cands = listOf(
                WordCorrectionCandidate("einkaufen", 1, 1.0, 0.70, CandidateOrigin.FULL_SYMSPELL)
            )
            val res = lateClockReranker.rerankCandidates(session, "einkaufem", cands, deadlineMs = 40L)
            assertEquals("Late-finishing inference must be discarded in favor of baseline", cands, res)
            assertTrue("Expected deadlineFallbackCount >= 1", lateClockReranker.deadlineFallbackCount >= 1L)
        } finally {
            lateClockReranker.close()
        }
    }

    @Test
    fun onnxRerankerFallsBackToStatelessWhenKvDecodeFails() {
        val statelessFile = statelessReference
        val prefillFile = File(kvModelDir, "R05a_27M_kv_prefill_int8.onnx")
        assumeTrue("Local stateless & prefill ONNX not present", tokenizerFile.isFile && statelessFile.isFile && prefillFile.isFile)

        // Point decode to a corrupted/non-ONNX file (tokenizer.json) so KV load throws after prefill opens!
        val reranker = OnnxLmReranker(
            OnnxLmConfig(
                modelDir = kvModelDir,
                tokenizerFile = tokenizerFile,
                kvPrefillFile = prefillFile,
                kvDecodeFile = tokenizerFile, // invalid ONNX -> forces KV load failure after prefill creation!
                statelessFallbackFile = statelessFile,
                intraOpThreads = 1
            )
        )
        try {
            assertTrue("Expected stateless fallback to succeed after KV load failure", reranker.load())
            assertTrue(reranker.isReady)
            assertFalse("KV cache must be inactive in stateless fallback mode", reranker.isKvCacheActive)

            val session = AnalysisSessionContext("s-stateless", Locale.GERMAN, precedingText = "Ich möchte morgen")
            val nextWords = reranker.predictNextWords(session, maxSuggestions = 3, MultiWordSlotPolicy(enabled = false), deadlineMs = 200L)
            assertTrue("Stateless fallback should still predict next words", nextWords.isNotEmpty())
        } finally {
            reranker.close()
        }
    }

    @Test
    fun germanEnglishBaseModelLeavesOtherLanguagesUntouched() {
        val modelFile = statelessReference
        assumeTrue("Local R05a model not present", tokenizerFile.isFile && modelFile.isFile)
        val reranker = OnnxLmReranker(OnnxLmConfig(
            modelDir = requireNotNull(modelFile.parentFile),
            tokenizerFile = tokenizerFile,
            statelessFallbackFile = modelFile
        ))
        try {
            assertTrue(reranker.load())
            val candidates = listOf(WordCorrectionCandidate("bonjour", 1, 1.0, 0.8, CandidateOrigin.FULL_SYMSPELL))
            for (locale in listOf(Locale.FRENCH, Locale.forLanguageTag("es"), Locale.ROOT)) {
                val session = AnalysisSessionContext("unsupported", locale, precedingText = "bonjour")
                assertEquals(candidates, reranker.rerankCandidates(session, "bonjor", candidates, 200L))
                assertTrue(reranker.predictNextWords(session, 3, MultiWordSlotPolicy(), 200L).isEmpty())
            }
            assertEquals(0L, reranker.neuralCompletedCount)
        } finally {
            reranker.close()
        }
    }

    @Test
    fun onnxRerankerCloseIsNonBlockingWhenLockContended() {
        val reranker = OnnxLmReranker(OnnxLmConfig(modelDir = File("/tmp/plektra_nonexistent_close_test")))
        val held = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val holder = Thread {
            reranker.stateLock.lock()
            try {
                held.countDown()
                release.await(2, java.util.concurrent.TimeUnit.SECONDS)
            } finally {
                reranker.stateLock.unlock()
            }
        }
        holder.start()
        assertTrue(held.await(1, java.util.concurrent.TimeUnit.SECONDS))
        try {
            val t0 = System.nanoTime()
            reranker.close()
            val elapsedMs = (System.nanoTime() - t0) / 1_000_000.0
            assertTrue("close() must return non-blockingly under contention (was ${elapsedMs}ms)", elapsedMs < 200.0)
            assertFalse(reranker.isReady)
        } finally {
            release.countDown()
            holder.join(2000)
        }
    }
}
