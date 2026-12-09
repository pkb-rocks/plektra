package rocks.pkb.plektra.core.suggestions

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.text.Normalizer
import java.util.Locale
import kotlin.math.pow

/**
 * Real Kotlin-JVM ONNX KV-Cache End-to-End Evaluation (Phase 2).
 *
 * Evaluates [GermanCompoundAnalyzer] + [OnnxLmReranker] (backed by real `de_base.dict`, `en_base.dict`,
 * `bpe_de_en_8k_linkclean/tokenizer.json`, and `R05a_27M` KV-Cache INT8 ONNX) directly on:
 *   1. `compound_typo_de.jsonl` (200 cases) & `compound_valid_novel_de.jsonl` (150 strictly OOV cases)
 *   2. Task B `val.jsonl` (925 cases, 0 access to sealed_test.jsonl)
 *   3. Optional aggregate-only private OOD check (399 real typos / 712 valid OOV — NEVER logs raw text!)
 *   4. Warm vs Cold Kotlin-ONNX KV-Cache latency report (p50 / p95 ms).
 */
class KotlinPhase2OnnxEndToEndEvalTest {

    @OptIn(ExperimentalSerializationApi::class)
    private class SerializedDictRepo(
        dictFile: File,
        private val locale: Locale
    ) : DictionaryRepository {
        override var isReady: Boolean = true
        override var isLoadStarted: Boolean = true

        private val normalizedIndex: Map<String, List<DictionaryEntry>>
        private val symSpell: SymSpell

        init {
            val index = Cbor.decodeFromByteArray<DictionaryIndex>(dictFile.readBytes())
            val normMap = HashMap<String, List<DictionaryEntry>>(index.normalizedIndex.size)
            val terms = HashMap<String, Int>(index.normalizedIndex.size)
            for ((norm, entries) in index.normalizedIndex) {
                val mapped = entries.map { it.toDictionaryEntry() }
                normMap[norm] = mapped
                terms[norm] = mapped.maxOfOrNull { effectiveFrequency(it) } ?: 1
            }
            normalizedIndex = normMap
            val meta = index.symMeta
            symSpell = SymSpell(meta?.maxEditDistance ?: 2, meta?.prefixLength ?: 7)
            val deletesMap = index.symDeletes
            if (deletesMap != null) symSpell.loadSerialized(terms, deletesMap)
            else terms.forEach { (t, f) -> symSpell.addWord(t, f) }
        }

        override suspend fun loadIfNeeded() {}
        override suspend fun refreshUserEntries() {}
        override fun addUserEntryQuick(word: String) {}
        override fun removeUserEntry(word: String) {}
        override fun markUsed(word: String) {}
        override fun effectiveFrequency(entry: DictionaryEntry): Int =
            ((entry.frequency.coerceIn(0, 255) / 255.0).pow(0.75) * 1600.0).toInt().coerceAtLeast(1)

        override fun getExactWordFrequency(word: String): Int {
            val norm = WordNormalization.normalizeForDictionary(word, locale)
            return normalizedIndex[norm]?.filter { it.word.equals(word, ignoreCase = true) }?.maxOfOrNull { it.frequency } ?: 0
        }

        override fun lookupByPrefixMerged(prefix: String, maxSize: Int): List<DictionaryEntry> = emptyList()
        override fun symSpellLookup(term: String, maxSuggestions: Int): List<SymSpell.SuggestItem> =
            symSpell.lookup(term, maxSuggestions)

        override fun symSpellLookupExtended(
            term: String,
            maxSuggestions: Int,
            usePersonalization: Boolean,
            includeSuffixIndex: Boolean,
            maxEditDistance: Int
        ): List<SymSpell.SuggestItem> =
            symSpell.lookup(term, maxSuggestions, includeSuffixIndex, maxEditDistance)

        override fun bestEntryForNormalized(normalized: String): DictionaryEntry? =
            normalizedIndex[normalized]?.maxByOrNull { effectiveFrequency(it) }

        override fun topByNormalized(normalized: String, limit: Int): List<DictionaryEntry> =
            normalizedIndex[normalized]?.sortedByDescending { effectiveFrequency(it) }?.take(limit) ?: emptyList()

        override fun topCommonEntries(limit: Int): List<DictionaryEntry> = emptyList()
        override fun isKnownWord(word: String): Boolean =
            normalizedIndex.containsKey(WordNormalization.normalizeForDictionary(word, locale))

        override fun ensureLoadScheduled(background: () -> Unit) {}
    }

    @Test
    fun evaluateRealKotlinPhase2OnnxKvCacheEndToEnd() {
        val evalBase = System.getenv("PLEKTRA_BENCH_DIR")
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
            ?: listOf(File(".local-work/prediction-bench-v2"), File("../.local-work/prediction-bench-v2"))
                .firstOrNull { it.isDirectory }
            ?: File(".local-work/prediction-bench-v2")
        val typoFile = File(evalBase, "compound_eval/compound_typo_de.jsonl")
        val validFile = File(evalBase, "compound_eval/compound_valid_novel_de.jsonl")
        val taskBFile = File(evalBase, "eval_results_autocorrect/AC01_plektra_prod/results.jsonl")
        val tokenizerFile = File(evalBase, "tokenizers/bpe_de_en_8k_linkclean/tokenizer.json")
        val kvModelDir = File(evalBase, "compound_eval/onnx_kv/R05a_27M")

        assumeTrue(
            "Local Phase-2 ONNX KV-Cache artifacts not present",
            typoFile.isFile && validFile.isFile && tokenizerFile.isFile && kvModelDir.isDirectory
        )

        val dictDir = listOf(
            File("src/main/assets/common/dictionaries_serialized"),
            File("app/src/main/assets/common/dictionaries_serialized")
        ).firstOrNull { File(it, "de_base.dict").isFile }
        assumeTrue("Serialized de_base.dict not found", dictDir != null)

        val deRepo = SerializedDictRepo(File(dictDir!!, "de_base.dict"), Locale.GERMAN)
        val enRepo = SerializedDictRepo(File(dictDir, "en_base.dict"), Locale.ENGLISH)

        val tLoad0 = System.nanoTime()
        val reranker = OnnxLmReranker(
            OnnxLmConfig(
                modelDir = kvModelDir,
                tokenizerFile = tokenizerFile,
                intraOpThreads = 4
            )
        )
        assertTrue("Failed to load R05a KV-Cache ONNX", reranker.load())
        val modelLoadMs = (System.nanoTime() - tLoad0) / 1_000_000.0

        try {
            val deAnalyzer = GermanCompoundAnalyzer(
                primaryRepositoryProvider = { deRepo },
                extraRepositoriesProvider = { listOf(enRepo) },
                lmRerankerProvider = { reranker }
            )
            val enAnalyzer = GermanCompoundAnalyzer(
                primaryRepositoryProvider = { enRepo },
                extraRepositoriesProvider = { listOf(deRepo) },
                lmRerankerProvider = { reranker }
            )
            // Paired Phase-1 baseline (identical analyzer, NoOp LM reranker) for direct attribution!
            val deBaseline = GermanCompoundAnalyzer(
                primaryRepositoryProvider = { deRepo },
                extraRepositoriesProvider = { listOf(enRepo) },
                lmRerankerProvider = { NoOpContextLanguageModelReranker }
            )
            val enBaseline = GermanCompoundAnalyzer(
                primaryRepositoryProvider = { enRepo },
                extraRepositoriesProvider = { listOf(deRepo) },
                lmRerankerProvider = { NoOpContextLanguageModelReranker }
            )

            // Warmup ONNX + SymSpell suffix index once
            deAnalyzer.analyzeWord(
                "Klimawandrl",
                AnalysisSessionContext("warmup", Locale.GERMAN, precedingText = "Wir reden über den")
            )
            reranker.resetMetrics()

            // 0. Measure Cold vs Warm KV-Cache Next-Word Latency over 25 diverse prompts (valid p95!)
            val coldNextWordLats = ArrayList<Double>(25)
            val warmNextWordLats = ArrayList<Double>(25)
            var nextWordNonEmpty = 0
            val prompts = listOf(
                "Ich möchte morgen früh",
                "Kannst du mir bitte das",
                "Wir treffen uns heute um",
                "Das Wetter ist heute wirklich",
                "Bitte vergiss nicht die wichtige",
                "Vielen Dank für deine schnelle",
                "Ich bin gleich auf dem",
                "Können wir das morgen kurz",
                "Ich habe dir gerade eine",
                "Lass uns nächste Woche mal",
                "Das klingt nach einer sehr",
                "Ich melde mich später noch",
                "Hast du schon gesehen dass",
                "Wir müssen das unbedingt vor",
                "Ich wünsche dir ein schönes",
                "Kannst du bitte kurz prüfen",
                "Der Termin wurde leider auf",
                "Ich schicke dir gleich den",
                "Das Problem liegt vermutlich an",
                "Wir fahren am Wochenende nach",
                "Bitte gib mir kurz Bescheid",
                "Ich bin heute leider etwas",
                "Vielen lieben Dank für die",
                "Sag mir einfach wann es",
                "Wir sehen uns dann heute"
            )
            val mwPolicy = MultiWordSlotPolicy(enabled = true, minFirstWordProb = 0.20, minContinuationProb = 0.40, maxPhraseChars = 22)
            for ((idx, prompt) in prompts.withIndex()) {
                val sid = "lat-sess-$idx"
                reranker.clearSessionCache(sid)
                val sess = AnalysisSessionContext(sid, Locale.GERMAN, precedingText = prompt)
                val t0 = System.nanoTime()
                val coldOut = reranker.predictNextWords(sess, 3, mwPolicy, 65L)
                coldNextWordLats.add((System.nanoTime() - t0) / 1_000_000.0)
                if (coldOut.isNotEmpty()) nextWordNonEmpty++

                val t1 = System.nanoTime()
                val warmOut = reranker.predictNextWords(sess, 3, mwPolicy, 65L)
                warmNextWordLats.add((System.nanoTime() - t1) / 1_000_000.0)
                assertEquals("Warm KV cache must preserve identical top-1 output", coldOut.firstOrNull()?.candidate, warmOut.firstOrNull()?.candidate)
            }
            assertTrue("Expected next-word predictions on >= 20/25 prompts, got $nextWordNonEmpty", nextWordNonEmpty >= 20)

            // 1. compound_typo_de (200 cases, paired Phase-1 vs Phase-2)
            var typoTotal = 0
            var typoFixExact = 0
            var typoBaseFixExact = 0
            var typoRecall3 = 0
            var typoInDictTotal = 0
            var typoInDictFix = 0
            var typoOovTotal = 0
            var typoOovFix = 0
            var typoLateTotal = 0
            var typoLateFix = 0
            val typoLats = ArrayList<Double>(200)

            for ((idx, line) in typoFile.readLines().withIndex()) {
                if (line.isBlank()) continue
                val obj = Json.parseToJsonElement(line).jsonObject
                val ctx = obj["context"]?.jsonPrimitive?.content ?: ""
                val typed = Normalizer.normalize(obj["typed"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                val target = Normalizer.normalize(obj["target"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                val inDict = obj["in_dict"]!!.jsonPrimitive.boolean
                val afterPrefix7 = obj["after_prefix7"]!!.jsonPrimitive.boolean

                val sess = AnalysisSessionContext("cty-$idx", Locale.GERMAN, listOf(Locale.ENGLISH), ctx, keyboardLayout = "qwertz")
                val baseRes = deBaseline.analyzeWord(typed, sess, maxCandidates = 5)
                val res = deAnalyzer.analyzeWord(typed, sess, maxCandidates = 5)
                typoLats.add(res.latencyMs)
                typoTotal++
                if ((baseRes.safeAutoReplaceCandidate() ?: typed) == target) typoBaseFixExact++
                val auto = res.safeAutoReplaceCandidate() ?: typed
                val fixed = auto == target
                val rec3 = res.candidates.take(3).any { it.word.equals(target, ignoreCase = true) }
                if (fixed) typoFixExact++
                if (rec3) typoRecall3++
                if (inDict) { typoInDictTotal++; if (fixed) typoInDictFix++ }
                else { typoOovTotal++; if (fixed) typoOovFix++ }
                if (afterPrefix7) { typoLateTotal++; if (fixed) typoLateFix++ }
            }

            // 2. compound_valid_novel_de (150 strictly OOV cases, paired Phase-1 vs Phase-2)
            var validTotal = 0
            var validDamage = 0
            var validBaseDamage = 0
            var validKofferTotal = 0
            var validKofferDamage = 0
            val validLats = ArrayList<Double>(150)

            for ((idx, line) in validFile.readLines().withIndex()) {
                if (line.isBlank()) continue
                val obj = Json.parseToJsonElement(line).jsonObject
                val ctx = obj["context"]?.jsonPrimitive?.content ?: ""
                val typed = Normalizer.normalize(obj["typed"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                val isKoffer = (obj["source_origin"]?.jsonPrimitive?.content ?: "").contains("kofferwort")

                val sess = AnalysisSessionContext("cvn-$idx", Locale.GERMAN, listOf(Locale.ENGLISH), ctx, keyboardLayout = "qwertz")
                val baseRes = deBaseline.analyzeWord(typed, sess, maxCandidates = 5)
                val res = deAnalyzer.analyzeWord(typed, sess, maxCandidates = 5)
                validLats.add(res.latencyMs)
                validTotal++
                val baseAuto = baseRes.safeAutoReplaceCandidate()
                if (baseAuto != null && baseAuto != typed) validBaseDamage++
                val auto = res.safeAutoReplaceCandidate()
                val damaged = auto != null && auto != typed
                if (damaged) validDamage++
                if (isKoffer) { validKofferTotal++; if (damaged) validKofferDamage++ }
            }

            // 3. Task B val.jsonl (925 cases WITH reconstructed real document context from val.jsonl!)
            val valDocsFile = File(evalBase, "data/processed/val.jsonl")
            val valDocTexts = HashMap<String, String>()
            if (valDocsFile.isFile) {
                for (line in valDocsFile.readLines()) {
                    if (line.isBlank()) continue
                    val obj = Json.parseToJsonElement(line).jsonObject
                    val docId = obj["doc_id"]?.jsonPrimitive?.content ?: continue
                    val text = obj["text"]?.jsonPrimitive?.content ?: continue
                    valDocTexts[docId] = text
                }
            }
            val wordSpanRegex = Regex("[\\p{L}\\p{N}_-]+")

            var tbTypoTotal = 0
            var tbTypoFix = 0
            var tbBaseTypoFix = 0
            var tbCleanTotal = 0
            var tbCleanDamage = 0
            var tbBaseCleanDamage = 0
            var tbWithAlignedContext = 0
            var tbUnalignedSkipped = 0
            if (taskBFile.isFile) {
                for ((idx, line) in taskBFile.readLines().withIndex()) {
                    if (line.isBlank()) continue
                    val obj = Json.parseToJsonElement(line).jsonObject
                    val lang = obj["language"]?.jsonPrimitive?.content ?: "de"
                    val docId = obj["doc_id"]?.jsonPrimitive?.content
                    val pos = obj["position"]?.jsonPrimitive?.content?.toIntOrNull() ?: 0
                    val typed = Normalizer.normalize(obj["typed"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                    val target = Normalizer.normalize(obj["target"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                    val shouldReplace = obj["should_replace"]!!.jsonPrimitive.boolean
                    val docText = if (docId != null) valDocTexts[docId] else null
                    val ctx = if (docText != null && pos > 0) {
                        val matches = wordSpanRegex.findAll(docText).toList()
                        val directMatch = matches.getOrNull(pos)
                        val alignedMatch = if (
                            directMatch != null &&
                            Normalizer.normalize(directMatch.value, Normalizer.Form.NFC).equals(target, ignoreCase = true)
                        ) {
                            directMatch
                        } else {
                            // Fallback: locate nearest exact target token match in the same document
                            matches.withIndex()
                                .filter { (_, m) ->
                                    Normalizer.normalize(m.value, Normalizer.Form.NFC).equals(target, ignoreCase = true)
                                }
                                .minByOrNull { (i, _) -> kotlin.math.abs(i - pos) }
                                ?.value
                        }
                        if (alignedMatch != null) {
                            val prefix = docText.substring(0, alignedMatch.range.first).trimEnd()
                            if (prefix.isNotEmpty()) tbWithAlignedContext++
                            prefix
                        } else {
                            tbUnalignedSkipped++
                            ""
                        }
                    } else {
                        obj["context"]?.jsonPrimitive?.content ?: ""
                    }
                    val isEn = lang == "en"
                    val sess = AnalysisSessionContext(
                        sessionId = "tb-$idx",
                        locale = if (isEn) Locale.ENGLISH else Locale.GERMAN,
                        precedingText = ctx,
                        keyboardLayout = if (isEn) "qwerty" else "qwertz"
                    )
                    val baseRes = (if (isEn) enBaseline else deBaseline).analyzeWord(typed, sess, maxCandidates = 5)
                    val res = (if (isEn) enAnalyzer else deAnalyzer).analyzeWord(typed, sess, maxCandidates = 5)
                    val baseAuto = baseRes.safeAutoReplaceCandidate()
                    val auto = res.safeAutoReplaceCandidate()
                    if (shouldReplace) {
                        tbTypoTotal++
                        if (baseAuto == target) tbBaseTypoFix++
                        if (auto == target) tbTypoFix++
                    } else {
                        tbCleanTotal++
                        if (baseAuto != null && baseAuto != typed) tbBaseCleanDamage++
                        if (auto != null && auto != typed) tbCleanDamage++
                    }
                }
            }

            // 4. Private OOD aggregate-only check (paired Phase-1 vs Phase-2, NEVER logs raw private strings!)
            val oodTypoFile = File(evalBase, "private_telegram_bench/tg_real_typo_bench.jsonl")
            val oodProtFile = File(evalBase, "private_telegram_bench/tg_real_protection_bench.jsonl")
            var oodTypoTotal = 0
            var oodTypoFix = 0
            var oodBaseTypoFix = 0
            var oodTypoRecall3 = 0
            var oodLongTotal = 0
            var oodLongFix = 0
            var oodProtTotal = 0
            var oodProtDamage = 0
            var oodBaseProtDamage = 0
            var oodProtLongTotal = 0
            var oodProtLongDamage = 0
            if (oodTypoFile.isFile && oodProtFile.isFile) {
                for ((idx, line) in oodTypoFile.readLines().withIndex()) {
                    if (line.isBlank()) continue
                    val obj = Json.parseToJsonElement(line).jsonObject
                    val ctx = obj["context_before"]?.jsonPrimitive?.content ?: ""
                    val typed = Normalizer.normalize(obj["input_word"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                    val target = Normalizer.normalize(obj["target_word"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                    val sess = AnalysisSessionContext("ood-t-$idx", Locale.GERMAN, listOf(Locale.ENGLISH), ctx, keyboardLayout = "qwertz")
                    val baseRes = deBaseline.analyzeWord(typed, sess, maxCandidates = 5)
                    val res = deAnalyzer.analyzeWord(typed, sess, maxCandidates = 5)
                    val baseAuto = baseRes.safeAutoReplaceCandidate()
                    if (baseAuto != null && baseAuto.equals(target, ignoreCase = true)) oodBaseTypoFix++
                    val auto = res.safeAutoReplaceCandidate()
                    val fixed = auto != null && auto.equals(target, ignoreCase = true)
                    val rec3 = res.candidates.take(3).any { it.word.equals(target, ignoreCase = true) }
                    oodTypoTotal++
                    if (fixed) oodTypoFix++
                    if (rec3) oodTypoRecall3++
                    if (target.length >= 11) { oodLongTotal++; if (fixed) oodLongFix++ }
                }
                for ((idx, line) in oodProtFile.readLines().withIndex()) {
                    if (line.isBlank()) continue
                    val obj = Json.parseToJsonElement(line).jsonObject
                    val ctx = obj["context_before"]?.jsonPrimitive?.content ?: ""
                    val typed = Normalizer.normalize(obj["input_word"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                    val sess = AnalysisSessionContext("ood-p-$idx", Locale.GERMAN, listOf(Locale.ENGLISH), ctx, keyboardLayout = "qwertz")
                    val baseRes = deBaseline.analyzeWord(typed, sess, maxCandidates = 5)
                    val res = deAnalyzer.analyzeWord(typed, sess, maxCandidates = 5)
                    val baseAuto = baseRes.safeAutoReplaceCandidate()
                    if (baseAuto != null && !baseAuto.equals(typed, ignoreCase = true)) oodBaseProtDamage++
                    val auto = res.safeAutoReplaceCandidate()
                    val damaged = auto != null && !auto.equals(typed, ignoreCase = true)
                    oodProtTotal++
                    if (damaged) oodProtDamage++
                    if (typed.length >= 11) { oodProtLongTotal++; if (damaged) oodProtLongDamage++ }
                }
            }

            fun pct(n: Int, d: Int): Double = if (d == 0) 0.0 else Math.round(10000.0 * n / d) / 100.0
            fun r2(v: Double): Double = Math.round(v * 100.0) / 100.0
            fun p50(xs: List<Double>): Double = if (xs.isEmpty()) 0.0 else r2(xs.sorted()[xs.size / 2])
            fun p95(xs: List<Double>): Double = if (xs.isEmpty()) 0.0 else r2(xs.sorted()[((xs.size - 1) * 0.95).toInt()])

            val typoFixPct = pct(typoFixExact, typoTotal)
            val typoBaseFixPct = pct(typoBaseFixExact, typoTotal)
            val typoRec3Pct = pct(typoRecall3, typoTotal)
            val validDamPct = pct(validDamage, validTotal)
            val kofferDamPct = pct(validKofferDamage, validKofferTotal)
            val oodFixPct = pct(oodTypoFix, oodTypoTotal)
            val oodBaseFixPct = pct(oodBaseTypoFix, oodTypoTotal)
            val oodDamPct = pct(oodProtDamage, oodProtTotal)
            val oodBaseDamPct = pct(oodBaseProtDamage, oodProtTotal)

            val jsonOut = """
                {
                  "engine": "kotlin_phase2_GermanCompoundAnalyzer_plus_OnnxLmReranker_R05a_KV_INT8",
                  "model_load_ms": ${r2(modelLoadMs)},
                  "neural_execution_metrics": {
                    "neural_completed_count": ${reranker.neuralCompletedCount},
                    "deadline_fallback_count": ${reranker.deadlineFallbackCount}
                  },
                  "kv_cache_latency_ms": {
                    "prompts_evaluated": ${prompts.size},
                    "non_empty_predictions": $nextWordNonEmpty,
                    "next_word_cold_p50_ms": ${p50(coldNextWordLats)},
                    "next_word_cold_p95_ms": ${p95(coldNextWordLats)},
                    "next_word_warm_p50_ms": ${p50(warmNextWordLats)},
                    "next_word_warm_p95_ms": ${p95(warmNextWordLats)}
                  },
                  "compound_typo_de": {
                    "total": $typoTotal,
                    "phase1_baseline_fix_exact_pct": $typoBaseFixPct,
                    "fix_exact_pct": $typoFixPct,
                    "paired_gain_pp": ${r2(typoFixPct - typoBaseFixPct)},
                    "recall_at_3_pct": $typoRec3Pct,
                    "in_dict_fix_pct": ${pct(typoInDictFix, typoInDictTotal)},
                    "oov_novel_fix_pct": ${pct(typoOovFix, typoOovTotal)},
                    "pos_ge_7_fix_pct": ${pct(typoLateFix, typoLateTotal)},
                    "latency_p50_ms": ${p50(typoLats)},
                    "latency_p95_ms": ${p95(typoLats)}
                  },
                  "compound_valid_novel_de": {
                    "total": $validTotal,
                    "phase1_baseline_damage_count": $validBaseDamage,
                    "ime_damage_pct": $validDamPct,
                    "ime_damage_count": $validDamage,
                    "kofferwort_damage_pct": $kofferDamPct,
                    "kofferwort_damage_count": $validKofferDamage,
                    "latency_p50_ms": ${p50(validLats)},
                    "latency_p95_ms": ${p95(validLats)}
                  },
                  "task_b_val_925": {
                    "rows_with_verified_aligned_context": $tbWithAlignedContext,
                    "rows_unaligned_skipped_context": $tbUnalignedSkipped,
                    "typo_total": $tbTypoTotal,
                    "phase1_baseline_typo_fix_pct": ${pct(tbBaseTypoFix, tbTypoTotal)},
                    "typo_fix_pct": ${pct(tbTypoFix, tbTypoTotal)},
                    "clean_total": $tbCleanTotal,
                    "phase1_baseline_clean_damage_count": $tbBaseCleanDamage,
                    "clean_damage_pct": ${pct(tbCleanDamage, tbCleanTotal)},
                    "clean_damage_count": $tbCleanDamage
                  },
                  "ood_real_chat_aggregate_only": {
                    "typo_total": $oodTypoTotal,
                    "phase1_baseline_typo_fix_caseless_pct": $oodBaseFixPct,
                    "typo_fix_caseless_pct": $oodFixPct,
                    "paired_typo_gain_pp": ${r2(oodFixPct - oodBaseFixPct)},
                    "typo_recall_at_3_pct": ${pct(oodTypoRecall3, oodTypoTotal)},
                    "typo_long_ge_11_fix_pct": ${pct(oodLongFix, oodLongTotal)},
                    "valid_oov_total": $oodProtTotal,
                    "phase1_baseline_valid_oov_damage_pct": $oodBaseDamPct,
                    "valid_oov_damage_pct": $oodDamPct,
                    "valid_oov_damage_count": $oodProtDamage,
                    "valid_oov_long_ge_11_damage_pct": ${pct(oodProtLongDamage, oodProtLongTotal)}
                  }
                }
            """.trimIndent()

            File(evalBase, "compound_eval/kotlin_phase2_onnx_eval.json").writeText(jsonOut)
            println("=== REAL KOTLIN PHASE-2 ONNX KV-CACHE JVM EVAL ===")
            println(jsonOut)

            assertTrue("Expected nonzero typo total", typoTotal == 200)
            assertTrue("Expected nonzero valid total", validTotal == 150)
            assertTrue("Expected real neural passes executed", reranker.neuralCompletedCount > 500L)
            assertTrue("Expected Task B verified aligned context reconstructed", tbWithAlignedContext > 500)
            assertTrue("Expected Phase-2 compound Fix > paired Phase-1 baseline", typoFixPct > typoBaseFixPct)
            assertTrue("Expected Phase-2 compound Fix >= 40%, got $typoFixPct%", typoFixPct >= 40.0)
            assertTrue("Expected 0% Kofferwort FCR, got $kofferDamPct%", validKofferDamage == 0)
            assertTrue("Expected valid novel damage <= 3.5%, got $validDamPct%", validDamPct <= 3.5)
            if (oodProtTotal > 0) {
                assertTrue("Expected Phase-2 OOD Typo Fix > paired Phase-1 ($oodBaseFixPct%), got $oodFixPct%", oodFixPct > oodBaseFixPct)
                assertTrue("Expected Phase-2 OOD Valid Damage <= 2.5%, got $oodDamPct%", oodDamPct <= 2.5)
            }
        } finally {
            reranker.close()
        }
    }
}
