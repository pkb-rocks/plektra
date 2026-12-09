package rocks.pkb.plektra.core.suggestions

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.cbor.Cbor
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.text.Normalizer
import java.util.Locale
import kotlin.math.pow

/**
 * End-to-end JVM evaluation of the REAL Kotlin production [GermanCompoundAnalyzer] +
 * [PlektraSpellCheckerCore] backed by Plektra's serialized `de_base.dict` and `en_base.dict`
 * against the deterministic offline strata (`compound_typo_de.jsonl`, `compound_valid_novel_de.jsonl`)
 * and Task B (`AC01_plektra_prod/results.jsonl` 925 val cases — 0 access to sealed_test.jsonl).
 */
class KotlinCompoundEndToEndEvalTest {

    @OptIn(ExperimentalSerializationApi::class)
    private class RealSerializedDictRepo(
        dictFile: File,
        private val locale: Locale
    ) : DictionaryRepository {
        override var isReady: Boolean = true
        override var isLoadStarted: Boolean = true

        private val normalizedIndex: Map<String, List<DictionaryEntry>>
        private val symSpell: SymSpell

        init {
            val bytes = dictFile.readBytes()
            val index = Cbor.decodeFromByteArray<DictionaryIndex>(bytes)
            val normMap = HashMap<String, List<DictionaryEntry>>(index.normalizedIndex.size)
            val terms = HashMap<String, Int>(index.normalizedIndex.size)
            for ((norm, entries) in index.normalizedIndex) {
                val mapped = entries.map { it.toDictionaryEntry() }
                normMap[norm] = mapped
                val maxEff = mapped.maxOfOrNull { effectiveFrequency(it) } ?: 1
                terms[norm] = maxEff
            }
            normalizedIndex = normMap
            val meta = index.symMeta
            symSpell = SymSpell(
                maxEditDistance = meta?.maxEditDistance ?: 2,
                prefixLength = meta?.prefixLength ?: 7
            )
            val deletesMap = index.symDeletes
            if (deletesMap != null) {
                symSpell.loadSerialized(terms, deletesMap)
            } else {
                terms.forEach { (t, f) -> symSpell.addWord(t, f) }
            }
        }

        override suspend fun loadIfNeeded() {}
        override suspend fun refreshUserEntries() {}
        override fun addUserEntryQuick(word: String) {}
        override fun removeUserEntry(word: String) {}
        override fun markUsed(word: String) {}

        override fun effectiveFrequency(entry: DictionaryEntry): Int {
            val raw = entry.frequency.coerceIn(0, 255)
            return ((raw / 255.0).pow(0.75) * 1600.0).toInt().coerceAtLeast(1)
        }

        override fun getExactWordFrequency(word: String): Int {
            val norm = WordNormalization.normalizeForDictionary(word, locale)
            return normalizedIndex[norm]
                ?.filter { it.word.equals(word, ignoreCase = true) }
                ?.maxOfOrNull { it.frequency } ?: 0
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
            symSpell.lookup(
                input = term,
                maxSuggestions = maxSuggestions,
                includeSuffixIndex = includeSuffixIndex,
                maxEditDistanceOverride = maxEditDistance
            )

        override fun bestEntryForNormalized(normalized: String): DictionaryEntry? =
            normalizedIndex[normalized]?.maxByOrNull { effectiveFrequency(it) }

        override fun topByNormalized(normalized: String, limit: Int): List<DictionaryEntry> =
            normalizedIndex[normalized]?.sortedByDescending { effectiveFrequency(it) }?.take(limit) ?: emptyList()

        override fun topCommonEntries(limit: Int): List<DictionaryEntry> = emptyList()

        override fun isKnownWord(word: String): Boolean {
            val norm = WordNormalization.normalizeForDictionary(word, locale)
            return normalizedIndex.containsKey(norm)
        }

        override fun ensureLoadScheduled(background: () -> Unit) {}
    }

    @Test
    fun evaluateRealKotlinCompoundCoreOnOfflineStrataAndTaskB() {
        val evalBase = System.getenv("PLEKTRA_BENCH_DIR")
            ?.takeIf { it.isNotBlank() }
            ?.let(::File)
            ?: listOf(File(".local-work/prediction-bench-v2"), File("../.local-work/prediction-bench-v2"))
                .firstOrNull { it.isDirectory }
            ?: File(".local-work/prediction-bench-v2")
        val typoFile = File(evalBase, "compound_eval/compound_typo_de.jsonl")
        val validFile = File(evalBase, "compound_eval/compound_valid_novel_de.jsonl")
        val taskBFile = File(evalBase, "eval_results_autocorrect/AC01_plektra_prod/results.jsonl")
        assumeTrue("Offline eval artifacts not present", typoFile.isFile && validFile.isFile)

        // Locate real bundled serialized dictionaries in worktree
        val dictDirCandidates = listOf(
            File("src/main/assets/common/dictionaries_serialized"),
            File("app/src/main/assets/common/dictionaries_serialized")
        )
        val dictDir = dictDirCandidates.firstOrNull { File(it, "de_base.dict").isFile }
        assumeTrue("Serialized de_base.dict not found", dictDir != null)

        val deRepo = RealSerializedDictRepo(File(dictDir!!, "de_base.dict"), Locale.GERMAN)
        val enRepo = RealSerializedDictRepo(File(dictDir, "en_base.dict"), Locale.ENGLISH)

        val analyzer = GermanCompoundAnalyzer(
            primaryRepositoryProvider = { deRepo },
            extraRepositoriesProvider = { listOf(enRepo) }
        )
        val spellChecker = PlektraSpellCheckerCore(analyzer)
        val imeSession = AnalysisSessionContext(
            sessionId = "jvm-eval-ime",
            locale = Locale.GERMAN,
            extraLocales = listOf(Locale.ENGLISH),
            priority = AnalysisPriority.IME_INTERACTIVE,
            keyboardLayout = "qwertz"
        )
        val scSession = spellChecker.createSessionContext(Locale.GERMAN, listOf(Locale.ENGLISH))

        // Warmup suffix index once so steady-state p50/p95 reflects warmed runtime
        analyzer.analyzeWord("Klimawandrl", imeSession)

        // 1. Evaluate compound_typo_de.jsonl (200 cases)
        var typoTotal = 0
        var typoFixExact = 0
        var typoRecall3 = 0
        var typoInDictTotal = 0
        var typoInDictFix = 0
        var typoOovTotal = 0
        var typoOovFix = 0
        var typoLateTotal = 0
        var typoLateFix = 0
        var scMarkedTypos = 0
        val typoLatencies = ArrayList<Double>(200)

        for (line in typoFile.readLines()) {
            if (line.isBlank()) continue
            val obj = Json.parseToJsonElement(line).jsonObject
            val typed = Normalizer.normalize(obj["typed"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
            val target = Normalizer.normalize(obj["target"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
            val inDict = obj["in_dict"]!!.jsonPrimitive.boolean
            val afterPrefix7 = obj["after_prefix7"]!!.jsonPrimitive.boolean

            val res = analyzer.analyzeWord(typed, imeSession, maxCandidates = 5)
            typoLatencies.add(res.latencyMs)
            typoTotal++

            val auto = res.safeAutoReplaceCandidate() ?: typed
            val fixed = auto == target
            val rec3 = res.candidates.take(3).any { it.word.equals(target, ignoreCase = true) }
            if (fixed) typoFixExact++
            if (rec3) typoRecall3++
            if (inDict) {
                typoInDictTotal++
                if (fixed) typoInDictFix++
            } else {
                typoOovTotal++
                if (fixed) typoOovFix++
            }
            if (afterPrefix7) {
                typoLateTotal++
                if (fixed) typoLateFix++
            }
            if (spellChecker.evaluateWord(typed, scSession).shouldMarkAsTypo) {
                scMarkedTypos++
            }
        }

        // 2. Evaluate compound_valid_novel_de.jsonl (150 strictly OOV cases)
        var validTotal = 0
        var validImeDamage = 0
        var validKofferTotal = 0
        var validKofferDamage = 0
        var validScFalseUnderlines = 0
        var validCompoundVerdicts = 0
        val validLatencies = ArrayList<Double>(150)

        for (line in validFile.readLines()) {
            if (line.isBlank()) continue
            val obj = Json.parseToJsonElement(line).jsonObject
            val typed = Normalizer.normalize(obj["typed"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
            val origin = obj["source_origin"]!!.jsonPrimitive.content
            val isKoffer = origin.contains("kofferwort")

            val res = analyzer.analyzeWord(typed, imeSession, maxCandidates = 5)
            validLatencies.add(res.latencyMs)
            validTotal++
            if (res.verdict == WordVerdict.VALID_COMPOUND || res.verdict == WordVerdict.KNOWN) {
                validCompoundVerdicts++
            }
            val auto = res.safeAutoReplaceCandidate()
            val damaged = auto != null && auto != typed
            if (damaged) validImeDamage++
            if (isKoffer) {
                validKofferTotal++
                if (damaged) validKofferDamage++
            }
            if (spellChecker.evaluateWord(typed, scSession).shouldMarkAsTypo) {
                validScFalseUnderlines++
            }
        }

        // 3. Spot-check Task B (925 val cases) for SpellChecker & Compound protection parity
        var taskBCleanTotal = 0
        var taskBCleanDamaged = 0
        var taskBTypoTotal = 0
        var taskBTypoFixedByKotlin = 0
        if (taskBFile.isFile) {
            for (line in taskBFile.readLines()) {
                if (line.isBlank()) continue
                val obj = Json.parseToJsonElement(line).jsonObject
                val lang = obj["language"]?.jsonPrimitive?.content ?: "de"
                val typed = Normalizer.normalize(obj["typed"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                val target = Normalizer.normalize(obj["target"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                val shouldReplace = obj["should_replace"]!!.jsonPrimitive.boolean
                val session = if (lang == "en") {
                    imeSession.copy(locale = Locale.ENGLISH, keyboardLayout = "qwerty")
                } else {
                    imeSession
                }
                val primaryForLang = if (lang == "en") enRepo else deRepo
                val langAnalyzer = GermanCompoundAnalyzer(
                    primaryRepositoryProvider = { primaryForLang },
                    extraRepositoriesProvider = { if (lang == "en") listOf(deRepo) else listOf(enRepo) }
                )
                val res = langAnalyzer.analyzeWord(typed, session, maxCandidates = 5)
                val auto = res.safeAutoReplaceCandidate()
                if (shouldReplace) {
                    taskBTypoTotal++
                    if (auto == target) taskBTypoFixedByKotlin++
                } else {
                    taskBCleanTotal++
                    if (auto != null && auto != typed) taskBCleanDamaged++
                }
            }
        }

        // 4. Optional aggregate-only OOD verification (if local private_telegram_bench exists; NEVER logs raw text!)
        val oodTypoFile = File(evalBase, "private_telegram_bench/tg_real_typo_bench.jsonl")
        val oodProtFile = File(evalBase, "private_telegram_bench/tg_real_protection_bench.jsonl")
        var oodTypoTotal = 0
        var oodTypoFix = 0
        var oodTypoRecall3 = 0
        var oodLongTotal = 0
        var oodLongFix = 0
        var oodProtTotal = 0
        var oodProtDamage = 0
        var oodProtLongTotal = 0
        var oodProtLongDamage = 0
        if (oodTypoFile.isFile && oodProtFile.isFile) {
            for (line in oodTypoFile.readLines()) {
                if (line.isBlank()) continue
                val obj = Json.parseToJsonElement(line).jsonObject
                val typed = Normalizer.normalize(obj["input_word"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                val target = Normalizer.normalize(obj["target_word"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                val res = analyzer.analyzeWord(typed, imeSession, maxCandidates = 5)
                val auto = res.safeAutoReplaceCandidate()
                val fixed = auto != null && auto.equals(target, ignoreCase = true)
                val rec3 = res.candidates.take(3).any { it.word.equals(target, ignoreCase = true) }
                oodTypoTotal++
                if (fixed) oodTypoFix++
                if (rec3) oodTypoRecall3++
                if (target.length >= 11) {
                    oodLongTotal++
                    if (fixed) oodLongFix++
                }
            }
            for (line in oodProtFile.readLines()) {
                if (line.isBlank()) continue
                val obj = Json.parseToJsonElement(line).jsonObject
                val typed = Normalizer.normalize(obj["input_word"]!!.jsonPrimitive.content, Normalizer.Form.NFC)
                val res = analyzer.analyzeWord(typed, imeSession, maxCandidates = 5)
                val auto = res.safeAutoReplaceCandidate()
                val damaged = auto != null && !auto.equals(typed, ignoreCase = true)
                oodProtTotal++
                if (damaged) oodProtDamage++
                if (typed.length >= 11) {
                    oodProtLongTotal++
                    if (damaged) oodProtLongDamage++
                }
            }
        }

        fun pct(n: Int, d: Int): Double = if (d == 0) 0.0 else Math.round(10000.0 * n / d) / 100.0
        fun p50(xs: List<Double>): Double = xs.sorted().let { it[it.size / 2] }
        fun p95(xs: List<Double>): Double = xs.sorted().let { it[((it.size - 1) * 0.95).toInt()] }

        val typoFixPct = pct(typoFixExact, typoTotal)
        val typoRecall3Pct = pct(typoRecall3, typoTotal)
        val validDamagePct = pct(validImeDamage, validTotal)
        val kofferDamagePct = pct(validKofferDamage, validKofferTotal)
        val typoP50 = Math.round(p50(typoLatencies) * 100.0) / 100.0
        val typoP95 = Math.round(p95(typoLatencies) * 100.0) / 100.0
        val validP50 = Math.round(p50(validLatencies) * 100.0) / 100.0
        val validP95 = Math.round(p95(validLatencies) * 100.0) / 100.0
        val oodProtDamagePct = pct(oodProtDamage, oodProtTotal)

        val jsonOut = """
            {
              "engine": "kotlin_prod_GermanCompoundAnalyzer_real_de_base_dict",
              "compound_typo_de": {
                "total": $typoTotal,
                "fix_exact_pct": $typoFixPct,
                "recall_at_3_pct": $typoRecall3Pct,
                "in_dict_fix_pct": ${pct(typoInDictFix, typoInDictTotal)},
                "oov_novel_fix_pct": ${pct(typoOovFix, typoOovTotal)},
                "pos_ge_7_fix_pct": ${pct(typoLateFix, typoLateTotal)},
                "spellchecker_marked_pct": ${pct(scMarkedTypos, typoTotal)},
                "latency_p50_ms": $typoP50,
                "latency_p95_ms": $typoP95
              },
              "compound_valid_novel_de": {
                "total": $validTotal,
                "ime_damage_pct": $validDamagePct,
                "ime_damage_count": $validImeDamage,
                "kofferwort_damage_pct": $kofferDamagePct,
                "kofferwort_damage_count": $validKofferDamage,
                "spellchecker_false_underline_pct": ${pct(validScFalseUnderlines, validTotal)},
                "spellchecker_false_underline_count": $validScFalseUnderlines,
                "valid_compound_or_known_pct": ${pct(validCompoundVerdicts, validTotal)},
                "latency_p50_ms": $validP50,
                "latency_p95_ms": $validP95
              },
              "task_b_val_925": {
                "typo_total": $taskBTypoTotal,
                "typo_fix_pct": ${pct(taskBTypoFixedByKotlin, taskBTypoTotal)},
                "clean_total": $taskBCleanTotal,
                "clean_damage_pct": ${pct(taskBCleanDamaged, taskBCleanTotal)},
                "clean_damage_count": $taskBCleanDamaged
              },
              "ood_real_chat_aggregate_only": {
                "typo_total": $oodTypoTotal,
                "typo_fix_caseless_pct": ${pct(oodTypoFix, oodTypoTotal)},
                "typo_recall_at_3_pct": ${pct(oodTypoRecall3, oodTypoTotal)},
                "typo_long_ge_11_fix_pct": ${pct(oodLongFix, oodLongTotal)},
                "valid_oov_total": $oodProtTotal,
                "valid_oov_damage_pct": $oodProtDamagePct,
                "valid_oov_damage_count": $oodProtDamage,
                "valid_oov_long_ge_11_damage_pct": ${pct(oodProtLongDamage, oodProtLongTotal)}
              }
            }
        """.trimIndent()

        val outFile = File(evalBase, "compound_eval/kotlin_prod_compound_eval.json")
        outFile.writeText(jsonOut)
        println("=== REAL KOTLIN PRODUCTION CORE JVM EVAL ===")
        println(jsonOut)

        // Hard engineering assertions for Phase 1 Kotlin Core (strict OOD-safe auto-replace gate + nonzero denominators)
        assertTrue("Expected nonzero typo cases", typoTotal == 200)
        assertTrue("Expected nonzero valid novel cases", validTotal == 150)
        assertTrue("Expected Kotlin compound Fix >= 30% under strict OOD gate, got $typoFixPct%", typoFixPct >= 30.0)
        assertTrue("Expected Kotlin compound Recall@3 >= 53%, got $typoRecall3Pct%", typoRecall3Pct >= 53.0)
        assertTrue("Expected 0% Kofferwort FCR, got $kofferDamagePct%", validKofferDamage == 0)
        assertTrue("Expected valid novel compound damage <= 5.0%, got $validDamagePct%", validDamagePct <= 5.0)
        assertTrue("Expected Task B clean damage <= 1.0%, got ${pct(taskBCleanDamaged, taskBCleanTotal)}%", pct(taskBCleanDamaged, taskBCleanTotal) <= 1.0)
        if (oodProtTotal > 0) {
            assertTrue("Expected OOD valid OOV damage <= 2.5%, got $oodProtDamagePct%", oodProtDamagePct <= 2.5)
        }
        assertTrue("Expected valid novel compound p50 < 1.0 ms, got ${validP50}ms", validP50 < 1.0)
        assertTrue("Expected compound typo p50 < 4.0 ms, got ${typoP50}ms", typoP50 < 4.0)
    }
}
