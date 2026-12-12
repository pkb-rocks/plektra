package rocks.pkb.plektra.core.suggestions

import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.min

internal fun Locale.usesCompoundIndex(): Boolean = language == "de"

/**
 * Stateless, fastpath German compound & subword autocorrect analyzer implementing [WordAnalyzer].
 *
 * Shared by both the IME and Android SpellCheckerService:
 * 1. Exact base/personal dictionary lookup -> [WordVerdict.KNOWN] (immediate effect for user words)
 * 2. DP compound decomposition with German Fugenlaute, e-elision & productive inflections -> [WordVerdict.VALID_COMPOUND]
 * 3. Extended dual prefix+suffix SymSpell + anchor-based Teilwort-SymSpell repair -> [WordVerdict.LIKELY_TYPO] or [WordVerdict.AMBIGUOUS]
 * 4. Optional Phase-2 [ContextLanguageModelReranker] hook (no-op in Phase 1).
 */
class GermanCompoundAnalyzer(
    private val primaryRepositoryProvider: () -> DictionaryRepository,
    private val extraRepositoriesProvider: () -> List<DictionaryRepository> = { emptyList() },
    private val lmRerankerProvider: () -> ContextLanguageModelReranker = { NoOpContextLanguageModelReranker },
    private val priorityArbiter: AnalysisPriorityArbiter = AnalysisPriorityArbiter.SHARED,
    private val thresholds: ConsumerDecisionThresholds = ConsumerDecisionThresholds.DEFAULT,
    private val minSegmentLength: Int = 3
) : WordAnalyzer {

    companion object {
        private const val BOUNDARY_HEAD_LIMIT = 2
        private const val MAX_EDIT_BONUS = 1.4
        private val candidateOrder = compareByDescending<WordCorrectionCandidate> { it.score }
            .thenBy { it.distance }.thenBy { it.word }

        private val FUGENLAUTE: List<Pair<String, Double>> = listOf(
            "" to 0.0,
            "s" to 0.25,
            "n" to 0.30,
            "en" to 0.35,
            "es" to 0.45,
            "er" to 0.55,
            "e" to 0.65
        )

        private val DUTCH_LINKS = listOf("" to 0.0, "s" to 0.25)

        private val GERMAN_INFLECTION_SUFFIXES: List<String> = listOf(
            "ungen", "innen", "liche", "lichen", "liches", "lichem", "licher",
            "ische", "ischen", "isches", "ischem", "ischer",
            "heit", "keit", "lich", "isch", "ung", "ler", "bar", "los", "sam", "haft",
            "ten", "tet", "test", "end", "ende", "enden", "endes",
            "en", "er", "es", "em", "te", "st", "in", "e", "n", "s", "t"
        )

        private val QWERTZ_COORDS: Map<Char, Pair<Int, Int>> = mapOf(
            'q' to (0 to 0), 'w' to (0 to 1), 'e' to (0 to 2), 'r' to (0 to 3), 't' to (0 to 4),
            'z' to (0 to 5), 'u' to (0 to 6), 'i' to (0 to 7), 'o' to (0 to 8), 'p' to (0 to 9), 'ü' to (0 to 10),
            'a' to (1 to 0), 's' to (1 to 1), 'd' to (1 to 2), 'f' to (1 to 3), 'g' to (1 to 4),
            'h' to (1 to 5), 'j' to (1 to 6), 'k' to (1 to 7), 'l' to (1 to 8), 'ö' to (1 to 9), 'ä' to (1 to 10),
            'y' to (2 to 0), 'x' to (2 to 1), 'c' to (2 to 2), 'v' to (2 to 3), 'b' to (2 to 4),
            'n' to (2 to 5), 'm' to (2 to 6)
        )

        private val QWERTY_COORDS: Map<Char, Pair<Int, Int>> = QWERTZ_COORDS + mapOf(
            'y' to (0 to 5),
            'z' to (2 to 0)
        )

        private val UMLAUT_PAIRS: Set<Pair<Char, Char>> = setOf(
            'a' to 'ä', 'ä' to 'a',
            'o' to 'ö', 'ö' to 'o',
            'u' to 'ü', 'ü' to 'u'
        )

        internal fun isValidFugenlaut(prevSeg: String, fuge: String): Boolean {
            if (fuge.isEmpty()) return true
            val last = prevSeg.lastOrNull() ?: return false
            if (fuge in setOf("e", "en", "er", "es") && last == 'e') return false
            if (fuge == "s" && last in setOf('s', 'ß', 'z', 'x')) return false
            if (fuge == "n" && last == 'n') return false
            return true
        }

        internal fun editProximityBonus(
            typed: String,
            cand: String,
            dist: Int,
            layout: String = "qwertz"
        ): Double {
            if (dist == 0) return 0.0
            val coords = if (layout.equals("qwerty", ignoreCase = true)) QWERTY_COORDS else QWERTZ_COORDS
            val lt = typed.length
            val lc = cand.length
            if (dist == 1 && lt == lc) {
                val diffs = ArrayList<Int>(2)
                for (i in 0 until lt) {
                    if (typed[i] != cand[i]) diffs.add(i)
                }
                if (diffs.size == 2 && diffs[1] == diffs[0] + 1) {
                    if (typed[diffs[0]] == cand[diffs[1]] && typed[diffs[1]] == cand[diffs[0]]) {
                        return 1.3
                    }
                }
                if (diffs.size == 1) {
                    val c1 = typed[diffs[0]]
                    val c2 = cand[diffs[0]]
                    if ((c1 to c2) in UMLAUT_PAIRS) return MAX_EDIT_BONUS
                    val p1 = coords[c1]
                    val p2 = coords[c2]
                    if (p1 != null && p2 != null) {
                        val kd = hypot((p1.first - p2.first).toDouble(), (p1.second - p2.second).toDouble())
                        return when {
                            kd <= 1.5 -> 1.1
                            kd <= 2.3 -> 0.3
                            else -> -1.4
                        }
                    }
                }
            }
            if (dist == 1 && abs(lt - lc) == 1) return 0.75
            if (dist == 2 && lt == lc) {
                val diffs = ArrayList<Int>(2)
                for (i in 0 until lt) {
                    if (typed[i] != cand[i]) diffs.add(i)
                }
                if (diffs.size == 2) {
                    var nearby = 0
                    for (idx in diffs) {
                        val c1 = typed[idx]
                        val c2 = cand[idx]
                        if ((c1 to c2) in UMLAUT_PAIRS) {
                            nearby++
                        } else {
                            val p1 = coords[c1]
                            val p2 = coords[c2]
                            if (p1 != null && p2 != null &&
                                hypot((p1.first - p2.first).toDouble(), (p1.second - p2.second).toDouble()) <= 1.6
                            ) {
                                nearby++
                            }
                        }
                    }
                    return when (nearby) {
                        2 -> 0.9
                        1 -> 0.0
                        else -> -1.8
                    }
                }
                return -0.3
            }
            return -0.5
        }

        internal fun restoreCasing(typed: String, candidateLower: String, locale: Locale): String {
            if (typed.isEmpty() || candidateLower.isEmpty()) return candidateLower
            if (typed.length > 1 && typed.all { !it.isLetter() || it.isUpperCase() } && typed.any { it.isLetter() }) {
                return candidateLower.uppercase(locale)
            }
            if (typed[0].isUpperCase()) {
                return candidateLower.replaceFirstChar { it.titlecase(locale) }
            }
            return candidateLower
        }

        private fun hasSingleRepeatedCharEdit(a: String, b: String): Boolean {
            val (shorter, longer) = when {
                a.length + 1 == b.length -> a to b
                b.length + 1 == a.length -> b to a
                else -> return false
            }
            var i = 0
            var j = 0
            var extraIdx = -1
            while (i < shorter.length && j < longer.length) {
                if (shorter[i] == longer[j]) {
                    i++
                    j++
                } else {
                    if (extraIdx != -1) return false
                    extraIdx = j
                    j++
                }
            }
            if (extraIdx == -1) extraIdx = longer.lastIndex
            val extra = longer[extraIdx]
            val prev = longer.getOrNull(extraIdx - 1)
            val next = longer.getOrNull(extraIdx + 1)
            return prev == extra || next == extra
        }

        private fun isProtectedTokenShape(word: String): Boolean {
            if (word.length <= 1) return true
            if (word.any { it.isDigit() || (!it.isLetter() && it != '\'') }) return true
            val letters = word.filter { it.isLetter() }
            // Protect ALL-CAPS acronyms (e.g. ONNX, API) and CamelCase (e.g. SymSpell, iPhone)
            val upperCount = letters.count { it.isUpperCase() }
            if (upperCount >= 2) return true
            if (letters.isNotEmpty() && letters[0].isLowerCase() && upperCount >= 1) return true
            return false
        }
    }

    private data class PrefixAnchor(
        val nextStartIdx: Int,
        val score: Double,
        val segments: List<String>,
        val rawPrefix: String,
        val linked: Boolean
    ) {
        fun repairScore(frequency: Int, distance: Int, proximity: Double, headLength: Int): Double {
            val parts = segments.size + 1
            val mean = (score + log10(frequency.toDouble() + 1.0)) / parts
            val shortPenalty = if (headLength <= 4 && parts >= 3) 0.8 else 0.0
            return mean * 1.45 - 3.6 * distance + proximity - 0.20 * (parts - 1) - shortPenalty
        }

        // Bound an unsearched one-edit head without another lookup. The dictionary
        // scales frequencies to 1600 and an insertion adds at most one character.
        fun repairCeiling(word: String): Double {
            val tailLength = word.length - nextStartIdx
            val direct = repairScore(1600, 1, MAX_EDIT_BONUS, tailLength + 1)
            // Path A also scores inferred -igung heads independently of frequency.
            return if (tailLength >= 8 && word.startsWith("ig", word.length - 5)) {
                maxOf(direct, score / segments.size - 1.0)
            } else direct
        }
    }

    private data class SuffixAnchor(
        val leftEndIdx: Int,
        val score: Double,
        val segments: List<String>,
        val fuge: String,
        val rawSuffixWithFuge: String
    )

    override fun analyzeWord(
        word: String,
        session: AnalysisSessionContext,
        maxCandidates: Int
    ): WordAnalysisResult = analyzeWordWithSnapshots(
        word = word,
        session = session,
        primaryRepository = primaryRepositoryProvider(),
        extraRepositories = extraRepositoriesProvider(),
        maxCandidates = maxCandidates
    )

    override fun analyzeWordWithSnapshots(
        word: String,
        session: AnalysisSessionContext,
        primaryRepository: DictionaryRepository,
        extraRepositories: List<DictionaryRepository>,
        maxCandidates: Int
    ): WordAnalysisResult {
        val startNs = System.nanoTime()
        val nfcWord = Normalizer.normalize(word, Normalizer.Form.NFC)
        if (nfcWord.isBlank() || maxCandidates <= 0) {
            return WordAnalysisResult(
                typed = nfcWord,
                verdict = WordVerdict.AMBIGUOUS,
                latencyMs = (System.nanoTime() - startNs) / 1_000_000.0
            )
        }

        // Cooperative IME preemption: background SpellChecker yields immediately if IME is active.
        if (session.priority == AnalysisPriority.SPELL_CHECKER_BACKGROUND && priorityArbiter.shouldDeferBackgroundWork()) {
            return WordAnalysisResult(
                typed = nfcWord,
                verdict = WordVerdict.AMBIGUOUS,
                latencyMs = (System.nanoTime() - startNs) / 1_000_000.0
            )
        }

        val primaryRepo = primaryRepository
        val extraRepos = extraRepositories
        val usePersonalization = session.usePersonalization
        val locale = session.locale

        // 1. Exact base or personal dictionary hit -> KNOWN (immediate effect for personal words!)
        val exactHit = findExactDictionaryEntry(nfcWord, primaryRepo, extraRepos, usePersonalization)
        if (exactHit != null) {
            return WordAnalysisResult(
                typed = nfcWord,
                verdict = WordVerdict.KNOWN,
                isPersonalWord = exactHit.source == SuggestionSource.USER || exactHit.source == SuggestionSource.DEFAULT_USER,
                latencyMs = (System.nanoTime() - startNs) / 1_000_000.0
            )
        }

        // Protect acronyms, CamelCase, digits, punctuation-bearing tech tokens -> AMBIGUOUS (never underline/replace)
        if (nfcWord.length > 48 || isProtectedTokenShape(nfcWord)) {
            return WordAnalysisResult(
                typed = nfcWord,
                verdict = WordVerdict.AMBIGUOUS,
                latencyMs = (System.nanoTime() - startNs) / 1_000_000.0
            )
        }

        val low = nfcWord.lowercase(locale)
        val isGerman = locale.usesCompoundIndex()

        // Dutch uses exact dictionary constituents only, optionally joined by s.
        val isDutch = locale.language == "nl"
        val prefixAnchors = LinkedHashMap<Int, PrefixAnchor>()
        val inferredStem = if (isGerman && low.length >= 11) {
            // A bound initial stem can lack its own entry. Require two independently
            // attested derivatives (e.g. Heizung and Heizer) and a substantial tail.
            (4..min(9, low.length - 6)).firstNotNullOfOrNull { end ->
                val stem = low.take(end)
                stem.takeIf {
                    primaryRepo.getExactWordFrequency(stem + "ung", usePersonalization) > 0 &&
                        primaryRepo.getExactWordFrequency(stem + "er", usePersonalization) > 0 &&
                        primaryRepo.getExactWordFrequency(stem, usePersonalization) == 0
                }
            }
        } else null
        if (isGerman || isDutch) {
            val exactSplit = splitExact(
                low, primaryRepo, extraRepos, locale, usePersonalization,
                anchors = prefixAnchors.takeIf { isGerman }, inferredStem = inferredStem
            )
            if (exactSplit != null) {
                // Short dictionary words can also be the start of a longer noun.
                // Avoid extending a complete head into unrelated words.
                val shortHead = exactSplit.second.last().substringAfterLast('+').length <= 4
                val completion = if (isGerman && session.includeCompoundCompletion && shortHead) {
                    completeCompound(nfcWord, low, prefixAnchors.values, primaryRepo, usePersonalization)
                        ?.takeIf { it.length - nfcWord.length <= 4 }
                } else null
                return WordAnalysisResult(
                    typed = nfcWord,
                    verdict = WordVerdict.VALID_COMPOUND,
                    exactSegments = exactSplit.second,
                    compoundCompletion = completion,
                    latencyMs = (System.nanoTime() - startNs) / 1_000_000.0
                )
            }
            // A productive ending is weaker evidence than an exact decomposition.
            // A frequent dictionary spelling one adjacent swap away may supersede it.
            if (isGerman && isValidInflectionOrDerivation(low, primaryRepo, extraRepos, locale, usePersonalization) &&
                !hasFrequentTransposition(low, primaryRepo, locale, usePersonalization)
            ) {
                return WordAnalysisResult(
                    typed = nfcWord,
                    verdict = WordVerdict.VALID_COMPOUND,
                    exactSegments = listOf("$low:inflected"),
                    latencyMs = (System.nanoTime() - startNs) / 1_000_000.0
                )
            }
        }

        // A plausible unfinished noun vetoes even a competing whole-word hit.
        val completion = if (isGerman && prefixAnchors.isNotEmpty()) {
            completeCompound(nfcWord, low, prefixAnchors.values, primaryRepo, usePersonalization)
        } else null

        val boundaryPrefixes = if (session.recognitionOnly) {
            val deep = prefixAnchors.values.filter { it.segments.size >= 3 }
            if (completion != null || low.length < 7 || deep.isEmpty()) {
                return WordAnalysisResult(
                    nfcWord, WordVerdict.AMBIGUOUS, autoReplaceBlocked = completion != null,
                    latencyMs = (System.nanoTime() - startNs) / 1e6
                )
            }
            // A possible linking element may actually begin the head. Search
            // unlinked starts first and retain omitted alternatives for the veto.
            deep.sortedWith(compareBy<PrefixAnchor> { it.linked }.thenByDescending { it.nextStartIdx })
        } else null

        // 3. Candidate generation: Extended Full-Word SymSpell + German Teilwort-SymSpell
        val candMap = LinkedHashMap<String, WordCorrectionCandidate>()

        fun registerCandidate(
            wordLower: String,
            dist: Int,
            score: Double,
            origin: CandidateOrigin,
            segments: List<String>,
            inferredHead: Boolean = false
        ) {
            if (wordLower == low || wordLower.isEmpty()) return
            val cased = restoreCasing(nfcWord, wordLower, locale)
            val proxFull = editProximityBonus(low, wordLower, dist, session.keyboardLayout)
            val leadingMismatch = wordLower[0] != low[0]
            val distantSub = dist == 1 && low.length == wordLower.length && proxFull < 0.5
            val lenChanged = low.length != wordLower.length
            val repeatedCharEdit = lenChanged && dist == 1 && hasSingleRepeatedCharEdit(low, wordLower)
            val blocked = isDutch || inferredHead || (inferredStem != null && segments.firstOrNull() == inferredStem) ||
                segments.size > 3 || completion != null
            val keyboardPlausible = if (origin == CandidateOrigin.ORTHOGRAPHIC_VARIANT) {
                true
            } else {
                !blocked && !leadingMismatch && !distantSub && dist == 1 && (!lenChanged || repeatedCharEdit)
            }

            // Map raw score + plausibility into calibrated [0.0, 1.0] confidence
            val confidence = computeConfidence(
                typedLower = low,
                candLower = wordLower,
                dist = dist,
                score = score,
                origin = origin,
                keyboardPlausible = keyboardPlausible
            )

            val candidate = WordCorrectionCandidate(
                word = cased,
                distance = dist,
                score = score,
                confidence = confidence,
                origin = origin,
                segments = segments,
                autoReplaceBlocked = blocked,
                keyboardPlausible = keyboardPlausible
            )
            val prev = candMap[wordLower]
            if (prev == null || candidate.score > prev.score) {
                candMap[wordLower] = candidate
            }
        }

        // Path E0: Exact orthographic (umlaut-folding) variant & German digraph folding (ae/oe/ue -> ä/ö/ü)
        val normLow = fastGermanNormalize(low, locale)
        val orthoEntry = primaryRepo.topByNormalized(normLow, limit = 8, usePersonalization = usePersonalization)
            .firstOrNull { entry ->
                entry.word.length == nfcWord.length &&
                    !entry.word.equals(nfcWord, ignoreCase = true) &&
                    fastGermanNormalize(entry.word.lowercase(locale), locale) == normLow
            }
        if (orthoEntry != null) {
            val eff = primaryRepo.effectiveFrequency(orthoEntry, usePersonalization)
            val orthoLow = orthoEntry.word.lowercase(locale)
            val d = damerauDistanceLimited(low, orthoLow, 2).coerceAtLeast(1)
            val score = log10(eff.toDouble() + 1.0) * 1.4 - 2.0 * d + 2.8
            registerCandidate(orthoLow, d, score, CandidateOrigin.ORTHOGRAPHIC_VARIANT, listOf(orthoLow))
        }
        if (isGerman && (low.contains("ae") || low.contains("oe") || low.contains("ue"))) {
            val digraphVariants = listOf(
                low.replace("ae", "ä"),
                low.replace("oe", "ö"),
                low.replace("ue", "ü"),
                low.replace("ae", "ä").replace("oe", "ö").replace("ue", "ü")
            ).distinct()
            for (dv in digraphVariants) {
                if (dv == low) continue
                val eff = exactSegmentEffectiveFreq(dv, primaryRepo, locale, usePersonalization) ?: continue
                val score = log10(eff.toDouble() + 1.0) * 1.4 + 1.8
                // Short capitalized words (<= 9 chars) may be intentional Kofferworte/names; require strong frequency
                val origin = if (nfcWord[0].isUpperCase() && low.length <= 9 && eff < 400) {
                    CandidateOrigin.FULL_SYMSPELL
                } else {
                    CandidateOrigin.ORTHOGRAPHIC_VARIANT
                }
                registerCandidate(dv, 1, score, origin, listOf(dv))
            }
        }

        val fullDistance = if (session.recognitionOnly) 1 else 2
        val fullHits = primaryRepo.symSpellLookupExtended(
            term = normLow,
            maxSuggestions = 6,
            usePersonalization = usePersonalization,
            includeSuffixIndex = isGerman && low.length > 7,
            maxEditDistance = fullDistance
        )
        for (hit in fullHits) {
            val resolvedList = primaryRepo.topByNormalized(hit.term, limit = 3, usePersonalization = usePersonalization)
            for (resolved in resolvedList) {
                val resolvedLow = resolved.word.lowercase(locale)
                val realDist = damerauDistanceLimited(low, resolvedLow, fullDistance)
                if (realDist !in 1..fullDistance) continue
                val eff = primaryRepo.effectiveFrequency(resolved, usePersonalization)
                val prox = editProximityBonus(low, resolvedLow, realDist, session.keyboardLayout)
                val score = log10(eff.toDouble() + 1.0) * 1.35 - 4.0 * realDist + prox + 1.8
                registerCandidate(resolvedLow, realDist, score, CandidateOrigin.FULL_SYMSPELL, listOf(resolvedLow))
            }
        }

        // Closed-compound subword repair for German (words >= 7 chars)
        if (isGerman && low.length >= 7) {
            val prefixes = boundaryPrefixes?.take(BOUNDARY_HEAD_LIMIT)
                ?: prefixAnchors.values.sortedByDescending { it.nextStartIdx }.take(12)
            val suffixes = if (session.recognitionOnly) {
                emptyList()
            } else {
                findValidSuffixes(low, primaryRepo, extraRepos, locale, usePersonalization)
            }

            // Hard tail-latency budget for expensive d=2 / dual-segment OOV fallbacks (protects mid-tier ARM64
            // from > 300 ms worst-case spikes on long unknown compounds while never cutting off fast d=1 hits).
            val fallbackDeadlineNs = startNs + 25_000_000L

            // The same slice can occur in several segmentations and seam checks.
            // Bound distinct searches independently of the size of the dictionary.
            val segmentHits = HashMap<Pair<String, Int>, List<Triple<String, Int, Int>>>()
            fun hits(part: String, distance: Int, limit: Int): List<Triple<String, Int, Int>> {
                val key = part to distance
                val cached = segmentHits[key]
                if (cached != null) return cached.take(limit)
                if (segmentHits.size >= 48) return emptyList()
                val found = lookupSegment(part, distance, 4, primaryRepo, locale, usePersonalization)
                segmentHits[key] = found
                return found.take(limit)
            }

            fun runAnchoredRepairs(maxDistCap: Int) {
                val enforceBudget = maxDistCap >= 2
                // Path A: Prefix-anchored repair (broken last segment)
                for (pref in prefixes) {
                    if (enforceBudget && System.nanoTime() >= fallbackDeadlineNs) return
                    if (enforceBudget && pref.segments.size > 2) continue
                    val rem = low.substring(pref.nextStartIdx)
                    if (rem.length < minSegmentLength) continue
                    if (maxDistCap == 1 && rem.length >= 8 && rem.startsWith("ig", rem.length - 5) &&
                        damerauDistanceLimited(rem.takeLast(3), "ung", 1) == 1
                    ) {
                        val head = rem.dropLast(3) + "ung"
                        if (isSupportedNominalization(head, primaryRepo, usePersonalization)) {
                            registerCandidate(pref.rawPrefix + head, 1, pref.score / pref.segments.size - 1.0,
                                CandidateOrigin.COMPOUND_PREFIX_ANCHORED, pref.segments + head, inferredHead = true)
                        }
                    }
                    val maxD = min(maxDistCap, if (rem.length >= 6) 2 else 1)
                    for ((termLow, dist, effFreq) in hits(rem, maxD, 4)) {
                        if (dist == 0 || termLow.length < minSegmentLength) continue
                        if (termLow.length == 3 && effFreq < 120) continue
                        val prox = editProximityBonus(rem, termLow, dist, session.keyboardLayout)
                        val repaired = pref.rawPrefix + termLow
                        val score = pref.repairScore(effFreq, dist, prox, termLow.length)
                        registerCandidate(repaired, dist, score, CandidateOrigin.COMPOUND_PREFIX_ANCHORED, pref.segments + termLow)
                    }
                }

                // Path B: Suffix-anchored repair (broken first segment)
                for (suf in suffixes) {
                    if (enforceBudget && System.nanoTime() >= fallbackDeadlineNs) return
                    val left = low.substring(0, suf.leftEndIdx)
                    if (left.length < minSegmentLength) continue
                    val maxD = min(maxDistCap, if (left.length >= 6) 2 else 1)
                    for ((termLow, dist, effFreq) in hits(left, maxD, 4)) {
                        if (dist == 0 || termLow.length < minSegmentLength) continue
                        if (!isValidFugenlaut(termLow, suf.fuge)) continue
                        if (termLow.length == 3 && effFreq < 120) continue
                        val prox = editProximityBonus(left, termLow, dist, session.keyboardLayout)
                        val repaired = termLow + suf.rawSuffixWithFuge
                        val nParts = suf.segments.size + 1
                        val meanLf = (suf.score + log10(effFreq.toDouble() + 1.0)) / nParts
                        val shortPartPenalty = if (termLow.length <= 4 && nParts >= 3) 0.8 else 0.0
                        val score = meanLf * 1.45 - 3.6 * dist + prox - 0.20 * (nParts - 1) - shortPartPenalty
                        registerCandidate(repaired, dist, score, CandidateOrigin.COMPOUND_SUFFIX_ANCHORED, listOf(termLow) + suf.segments)
                    }
                }

                // Path C: Middle-segment repair (valid prefix + broken middle + valid suffix)
                for (pref in prefixes) {
                    if (pref.segments.size > 1) continue
                    for (suf in suffixes) {
                        if (enforceBudget && System.nanoTime() >= fallbackDeadlineNs) return
                        if (suf.segments.size > 1) continue
                        if (suf.leftEndIdx - pref.nextStartIdx < minSegmentLength) continue
                        val mid = low.substring(pref.nextStartIdx, suf.leftEndIdx)
                        val maxD = min(maxDistCap, if (mid.length >= 6) 2 else 1)
                        for ((termLow, dist, effFreq) in hits(mid, maxD, 3)) {
                            if (dist == 0 || termLow.length < minSegmentLength) continue
                            if (!isValidFugenlaut(termLow, suf.fuge)) continue
                            if (termLow.length == 3 && effFreq < 120) continue
                            val prox = editProximityBonus(mid, termLow, dist, session.keyboardLayout)
                            val repaired = pref.rawPrefix + termLow + suf.rawSuffixWithFuge
                            val meanLf = (pref.score + log10(effFreq.toDouble() + 1.0) + suf.score) / 3.0
                            val score = meanLf * 1.45 - 3.6 * dist + prox - 0.40
                            registerCandidate(repaired, dist, score, CandidateOrigin.COMPOUND_MIDDLE_ANCHORED, pref.segments + termLow + suf.segments)
                        }
                        // Seam Fugenlaut transposition (e.g. beleuchtunsg + modus -> beleuchtungs + modus)
                        if (maxDistCap == 1 && suf.fuge.isEmpty() && mid.length >= 5) {
                            for ((cfuge, cfpen) in listOf("s" to 0.25, "n" to 0.30)) {
                                val queries = listOf(mid.dropLast(1), mid.dropLast(2) + mid.last())
                                for (q in queries) {
                                    if (q.length < 4) continue
                                    for ((termLow, _, effFreq) in hits(q, 1, 2)) {
                                        if (!isValidFugenlaut(termLow, cfuge)) continue
                                        val candMid = termLow + cfuge
                                        val td = damerauDistanceLimited(mid, candMid, 1)
                                        if (td == 1) {
                                            val prox = editProximityBonus(mid, candMid, 1, session.keyboardLayout)
                                            val repaired = pref.rawPrefix + candMid + suf.rawSuffixWithFuge
                                            val meanLf = (pref.score + log10(effFreq.toDouble() + 1.0) + suf.score) / 3.0
                                            val score = meanLf * 1.45 - 3.6 - cfpen + prox - 0.40
                                            registerCandidate(repaired, 1, score, CandidateOrigin.COMPOUND_SEAM_FUGE, pref.segments + candMid + suf.segments)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            runAnchoredRepairs(maxDistCap = 1)
            if (session.recognitionOnly) {
                val leading = candMap.values.minWithOrNull(candidateOrder)
                val unresolved = boundaryPrefixes.orEmpty().drop(BOUNDARY_HEAD_LIMIT).any { omitted ->
                    leading == null || omitted.repairCeiling(low) >= leading.score
                }
                return WordAnalysisResult(
                    nfcWord, WordVerdict.AMBIGUOUS,
                    autoReplaceBlocked = unresolved || leading?.autoReplaceBlocked == true,
                    latencyMs = (System.nanoTime() - startNs) / 1e6
                )
            }
            // Escalate only if the cheaper search found no plausible single edit.
            val hasPlausibleD1 = candMap.values.any { it.distance == 1 && it.keyboardPlausible }
            if (!hasPlausibleD1) {
                runAnchoredRepairs(maxDistCap = 2)
            }

            // Path D: Dual-segment 1+1 repair for 2-typo compounds (only if no d=1 candidate yet and within budget)
            val hasAnyD1 = candMap.values.any { it.distance == 1 }
            if (!hasAnyD1 && low.length >= 10 && low.length <= 28 && System.nanoTime() < fallbackDeadlineNs) {
                val dualBest = ArrayList<Triple<Double, String, List<String>>>()
                for (cut in 4..(low.length - 4)) {
                    if (System.nanoTime() >= fallbackDeadlineNs) break
                    val left = low.substring(0, cut)
                    val lHits = hits(left, 1, 2)
                    if (lHits.isEmpty()) continue
                    for ((fuge, fpen) in FUGENLAUTE.take(4)) {
                        if (fuge.isNotEmpty() && !low.startsWith(fuge, cut)) continue
                        val rStart = cut + fuge.length
                        if (low.length - rStart < 4) continue
                        val right = low.substring(rStart)
                        val rHits = hits(right, 1, 2)
                        if (rHits.isEmpty()) continue
                        for ((lt, ld, lf) in lHits) {
                            if (lt.length < 4 || !isValidFugenlaut(lt, fuge)) continue
                            for ((rt, rd, rf) in rHits) {
                                if (rt.length < 4) continue
                                val totalD = ld + rd
                                if (totalD !in 1..2) continue
                                val prox = editProximityBonus(left, lt, ld, session.keyboardLayout) +
                                    editProximityBonus(right, rt, rd, session.keyboardLayout)
                                val meanLf = (log10(lf.toDouble() + 1.0) + log10(rf.toDouble() + 1.0)) / 2.0
                                val score = meanLf * 1.3 - 3.8 * totalD + prox - fpen - 0.7
                                dualBest.add(Triple(score, lt + fuge + rt, listOf(lt, rt)))
                            }
                        }
                    }
                }
                dualBest.sortByDescending { it.first }
                for ((score, repaired, segs) in dualBest.take(4)) {
                    val d = damerauDistanceLimited(low, repaired, 2)
                    if (d in 1..2) {
                        registerCandidate(repaired, d, score, CandidateOrigin.COMPOUND_DUAL_SEGMENT, segs)
                    }
                }
            }
        }

        var ranked = candMap.values.sortedWith(candidateOrder)
        val localMargin = 0.45
        val guardedConfidence = 0.70
        var closeCompounds = emptySet<String>()

        // Margin guard: if top-1 and the best competing *keyboard-plausible* runner-up are nearly tied
        // in Phase 1 (no LM), downgrade confidence below silent auto-replace to avoid OOV damage.
        if (ranked.size >= 2) {
            val topCand = ranked[0]
            val plausibleRunnerUp = ranked.drop(1).firstOrNull { it.keyboardPlausible }
            if (plausibleRunnerUp != null) {
                val margin = topCand.score - plausibleRunnerUp.score
                if (topCand.origin != CandidateOrigin.ORTHOGRAPHIC_VARIANT && margin < localMargin) {
                    if (session.allowNeuralRerank && isGerman && topCand.keyboardPlausible && topCand.segments.size > 1) {
                        closeCompounds = ranked.take(maxCandidates).filter {
                            it.keyboardPlausible && it.segments.size > 1 && topCand.score - it.score < localMargin
                        }.mapTo(mutableSetOf()) { it.word }
                    }
                    if (topCand.confidence >= thresholds.autoReplaceMinConfidence) {
                        ranked = listOf(topCand.copy(confidence = guardedConfidence)) + ranked.drop(1)
                    }
                }
            }
        }

        ranked = ranked.take(maxCandidates)

        // The model may reorder candidates or reconstruct them without their flags.
        val blockedBeforeRerank = completion != null || ranked.firstOrNull()?.autoReplaceBlocked == true

        // Optional Phase-2 pluggable LM reranking (no-op in Phase 1; skipped on synchronous key boundaries)
        val reranker = lmRerankerProvider()
        if (session.allowNeuralRerank && reranker.isReady && ranked.isNotEmpty()) {
            session.onLocalCandidates?.invoke(ranked, completion.takeIf { session.includeCompoundCompletion })
            val elapsedMs = (System.nanoTime() - startNs) / 1_000_000.0
            val budgetLeft = (SuggestionEpochCoordinator.DEFAULT_COMPUTE_DEADLINE_MS - elapsedMs).toLong()
            if (budgetLeft > 4L) {
                ranked = reranker.rerankCandidates(session, nfcWord, ranked, budgetLeft).take(maxCandidates)
                // Confidence measures improvement over the typo and can saturate for both repairs.
                // Keep the model order, but require a clear lead to lift the local compound guard.
                val minCompoundConfidenceGap = 0.025
                val winner = ranked.firstOrNull()
                if (winner != null && winner.word in closeCompounds &&
                    winner.confidence >= thresholds.autoReplaceMinConfidence && ranked.drop(1).any {
                        it.word in closeCompounds && it.keyboardPlausible &&
                            it.confidence >= thresholds.autoReplaceMinConfidence &&
                            abs(winner.confidence - it.confidence) < minCompoundConfidenceGap
                    }
                ) {
                    ranked = listOf(winner.copy(confidence = guardedConfidence)) + ranked.drop(1)
                }
            }
        }

        val top = ranked.firstOrNull()
        val autoReplaceBlocked = blockedBeforeRerank || top?.autoReplaceBlocked == true ||
            (top != null && candMap[top.word.lowercase(locale)]?.autoReplaceBlocked == true)
        val bestConf = top?.confidence ?: 0.0
        val verdict = if (top != null && bestConf >= thresholds.spellCheckMarkMinConfidence) {
            WordVerdict.LIKELY_TYPO
        } else {
            WordVerdict.AMBIGUOUS
        }

        return WordAnalysisResult(
            typed = nfcWord,
            verdict = verdict,
            candidates = ranked,
            bestConfidence = bestConf,
            autoReplaceBlocked = autoReplaceBlocked,
            compoundCompletion = completion.takeIf { session.includeCompoundCompletion },
            latencyMs = (System.nanoTime() - startNs) / 1_000_000.0
        )
    }

    private fun computeConfidence(
        typedLower: String,
        candLower: String,
        dist: Int,
        score: Double,
        origin: CandidateOrigin,
        keyboardPlausible: Boolean
    ): Double {
        if (origin == CandidateOrigin.ORTHOGRAPHIC_VARIANT) return 0.92
        if (!keyboardPlausible) {
            // Still eligible for suggestion strip (0.28..0.52), NEVER for SpellChecker mark or Auto-Replace!
            return (0.38 + (score + 3.0) * 0.025).coerceIn(0.25, 0.52)
        }
        // Phase 1 (without LM): NEVER silently auto-replace dist >= 2 (suggestion strip only!)
        if (dist >= 2) {
            return (0.45 + (score + 4.0) * 0.02).coerceIn(0.25, 0.56)
        }
        // Protect short OOV words (<= 10 chars: Kofferworte like Staycation, names, chat slang) from compound splitting
        val isCompoundOrigin = origin != CandidateOrigin.FULL_SYMSPELL && origin != CandidateOrigin.FULL_SYMSPELL_SUFFIX
        if (isCompoundOrigin && typedLower.length < 11) {
            return 0.45
        }
        // Full-word d=1 nearby/transposition/repeated-char hit: require strong dictionary frequency (score >= 0.85 -> >= 0.78)
        if (!isCompoundOrigin) {
            return (0.71 + score * 0.085).coerceIn(0.45, 0.95)
        }
        // Compound subword d=1 repair: require unambiguous high-frequency stems (score >= 0.45 -> >= 0.78)
        return (0.745 + score * 0.08).coerceIn(0.45, 0.92)
    }

    private fun findExactDictionaryEntry(
        word: String,
        primaryRepo: DictionaryRepository,
        extraRepos: List<DictionaryRepository>,
        usePersonalization: Boolean
    ): DictionaryEntry? {
        val norm = WordNormalization.normalizeForDictionary(word, Locale.ROOT)
        fun searchRepo(repo: DictionaryRepository): DictionaryEntry? {
            if (repo.getExactWordFrequency(word, usePersonalization) <= 0) return null
            val match = repo.topByNormalized(norm, limit = 8, usePersonalization = usePersonalization)
                .firstOrNull { it.word.equals(word, ignoreCase = true) }
            return match ?: DictionaryEntry(word, repo.getExactWordFrequency(word, usePersonalization), SuggestionSource.MAIN)
        }
        searchRepo(primaryRepo)?.let { return it }
        for (extra in extraRepos) {
            searchRepo(extra)?.let { return it }
        }
        return null
    }

    private fun resolveExactWord(
        normalizedTerm: String,
        repo: DictionaryRepository,
        locale: Locale,
        usePersonalization: Boolean
    ): DictionaryEntry? {
        return repo.bestEntryForNormalized(normalizedTerm, usePersonalization)
    }

    private fun segmentScore(
        segLower: String,
        isFinal: Boolean,
        primaryRepo: DictionaryRepository,
        extraRepos: List<DictionaryRepository>,
        locale: Locale,
        usePersonalization: Boolean
    ): Double? {
        val n = segLower.length
        if (n < minSegmentLength) return null

        val primaryFreq = exactSegmentEffectiveFreq(segLower, primaryRepo, locale, usePersonalization)
        if (primaryFreq != null) {
            // Reject low-frequency 3-char junk splits while keeping frequent German morphemes (bus, tag, zug, uhr)
            if (n == 3 && primaryFreq < 120) return null
            if (n == 4 && primaryFreq < 25) return null
            return log10(primaryFreq.toDouble() + 1.0)
        }

        // Non-final German e-elision stem (e.g., schule -> schul, kirche -> kirch, sprache -> sprach)
        if (!isFinal && n >= 4) {
            val withE = segLower + "e"
            val elidedFreq = exactSegmentEffectiveFreq(withE, primaryRepo, locale, usePersonalization)
            if (elidedFreq != null && elidedFreq >= 80) {
                return log10(elidedFreq.toDouble() + 1.0) - 0.55
            }
        }

        // Secondary dictionary (e.g., English tech constituents like smartphone, cloud, server)
        if (n >= 4) {
            for (extra in extraRepos) {
                val extraFreq = exactSegmentEffectiveFreq(segLower, extra, Locale.ENGLISH, usePersonalization)
                if (extraFreq != null && extraFreq >= 120) {
                    return log10(extraFreq.toDouble() + 1.0) - 0.85
                }
            }
        }
        return null
    }

    private fun fastGermanNormalize(lowerWord: String, locale: Locale): String {
        var needsSlow = false
        var hasGerman = false
        for (i in 0 until lowerWord.length) {
            val ch = lowerWord[i]
            if (ch in 'a'..'z') continue
            if (ch == 'ä' || ch == 'ö' || ch == 'ü' || ch == 'ß') {
                hasGerman = true
            } else {
                needsSlow = true
                break
            }
        }
        if (needsSlow) return WordNormalization.normalizeForDictionary(lowerWord, locale)
        if (!hasGerman) return lowerWord
        val sb = StringBuilder(lowerWord.length)
        for (i in 0 until lowerWord.length) {
            when (val ch = lowerWord[i]) {
                'ä' -> sb.append('a')
                'ö' -> sb.append('o')
                'ü' -> sb.append('u')
                'ß' -> sb.append("ss")
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    private fun exactSegmentEffectiveFreq(
        segLower: String,
        repo: DictionaryRepository,
        locale: Locale,
        usePersonalization: Boolean
    ): Int? {
        if (repo.getExactWordFrequency(segLower, usePersonalization) <= 0) return null
        val norm = fastGermanNormalize(segLower, locale)
        val entry = repo.topByNormalized(norm, limit = 8, usePersonalization = usePersonalization)
            .firstOrNull { it.word.equals(segLower, ignoreCase = true) }
        return if (entry != null) {
            repo.effectiveFrequency(entry, usePersonalization)
        } else {
            repo.getExactWordFrequency(segLower, usePersonalization)
        }
    }

    private fun splitExact(
        wordLower: String,
        primaryRepo: DictionaryRepository,
        extraRepos: List<DictionaryRepository>,
        locale: Locale,
        usePersonalization: Boolean,
        anchors: MutableMap<Int, PrefixAnchor>? = null,
        inferredStem: String? = null
    ): Pair<Double, List<String>>? {
        val n = wordLower.length
        if (n < 2 * minSegmentLength) return null
        val dutch = locale.language == "nl"
        val dp = arrayOfNulls<Pair<Double, List<String>>>(n + 1)
        dp[0] = 0.0 to emptyList()
        if (inferredStem != null) dp[inferredStem.length] = 1.0 to listOf(inferredStem)

        for (i in 0..(n - minSegmentLength)) {
            val state = dp[i] ?: continue
            val (curScore, curSegs) = state
            if (curSegs.size >= 5) continue
            val prevSegStr = curSegs.lastOrNull()?.substringAfterLast('+') ?: ""
            val fugeOpts = when {
                i == 0 -> listOf("" to 0.0)
                dutch -> DUTCH_LINKS
                else -> FUGENLAUTE
            }
            for ((fuge, fpen) in fugeOpts) {
                if (fuge.isNotEmpty() && (!wordLower.startsWith(fuge, i) || (!dutch && !isValidFugenlaut(prevSegStr, fuge)))) {
                    continue
                }
                val start = i + fuge.length
                if (n - start < minSegmentLength) continue
                // Reuse reachable DP boundaries for repairs, including up to four intact
                // constituents. Prefer a single long anchor over many short fragments.
                if (anchors != null && i > 0) {
                    val score = curScore - fpen
                    val prev = anchors[start]
                    if (prev == null || curSegs.size < prev.segments.size ||
                        (curSegs.size == prev.segments.size && score > prev.score)
                    ) {
                        anchors[start] = PrefixAnchor(start, score, curSegs, wordLower.substring(0, start), fuge.isNotEmpty())
                    }
                }
                for (end in (start + minSegmentLength)..n) {
                    if (i == 0 && end == n) continue
                    val seg = wordLower.substring(start, end)
                    val sscore = if (dutch) {
                        val frequency = primaryRepo.getExactWordFrequency(seg, usePersonalization)
                        if (frequency <= 0) continue
                        log10(frequency + 1.0)
                    } else {
                        segmentScore(seg, end == n, primaryRepo, extraRepos, locale, usePersonalization)
                            ?: if (end == n && isSupportedNominalization(seg, primaryRepo, usePersonalization)) 1.0
                            else continue
                    }
                    val splitPen = if (i == 0) 0.0 else 0.85
                    val candScore = curScore + sscore - fpen - splitPen
                    val prev = dp[end]
                    if (prev == null || curSegs.size + 1 < prev.second.size ||
                        (curSegs.size + 1 == prev.second.size && candScore > prev.first)
                    ) {
                        val label = if (fuge.isEmpty()) seg else "$fuge+$seg"
                        dp[end] = candScore to (curSegs + label)
                    }
                }
            }
        }
        val res = dp[n] ?: return null
        if (res.second.size < 2) return null
        if (!dutch && res.first / res.second.size < 0.55) return null
        return res
    }

    // Productive -igen → -igung. Requiring both verb forms avoids accepting
    // arbitrary stems just because a short suffix looks German.
    private fun isSupportedNominalization(head: String, repo: DictionaryRepository, personalized: Boolean): Boolean {
        if (head.length < 8 || !head.endsWith("igung")) return false
        val stem = head.dropLast(3)
        return repo.getExactWordFrequency(stem + "en", personalized) > 0 &&
            repo.getExactWordFrequency(stem + "t", personalized) > 0
    }

    private fun hasFrequentTransposition(
        word: String, repo: DictionaryRepository, locale: Locale, personalized: Boolean
    ): Boolean {
        for (i in 1 until word.lastIndex) {
            if (word[i] == word[i + 1]) continue
            val swapped = word.replaceRange(i, i + 2, "${word[i + 1]}${word[i]}")
            if ((exactSegmentEffectiveFreq(swapped, repo, locale, personalized) ?: 0) >= 400) return true
        }
        return false
    }

    private fun isValidInflectionOrDerivation(
        wordLower: String,
        primaryRepo: DictionaryRepository,
        extraRepos: List<DictionaryRepository>,
        locale: Locale,
        usePersonalization: Boolean
    ): Boolean {
        if (wordLower.length < 6) return false
        for (suf in GERMAN_INFLECTION_SUFFIXES) {
            if (wordLower.endsWith(suf) && wordLower.length - suf.length >= 4) {
                val stem = wordLower.substring(0, wordLower.length - suf.length)
                val fStem = exactSegmentEffectiveFreq(stem, primaryRepo, locale, usePersonalization)
                if (fStem != null && fStem >= 25) return true
                val fEn = exactSegmentEffectiveFreq(stem + "en", primaryRepo, locale, usePersonalization)
                if (fEn != null && fEn >= 35) return true
                val fE = exactSegmentEffectiveFreq(stem + "e", primaryRepo, locale, usePersonalization)
                if (fE != null && fE >= 35) return true
                if (stem.length >= 8 && splitExact(stem, primaryRepo, extraRepos, locale, usePersonalization) != null) {
                    return true
                }
            }
        }
        return false
    }

    /** Only the suggestion bar consumes completions. Never send them to correction or LM ranking. */
    private fun completeCompound(
        typed: String,
        lower: String,
        anchors: Collection<PrefixAnchor>,
        repo: DictionaryRepository,
        personalized: Boolean
    ): String? {
        // Search only a few of the longest intact prefixes. German noun heads
        // normally begin with a capital in the dictionary, even mid-compound.
        val starts = anchors.asSequence().map { it.nextStartIdx }
            .filter { it >= 4 && lower.length - it in 4..16 }.sortedDescending().take(4)
        for (start in starts) {
            val tail = lower.substring(start)
            val match = repo.lookupByPrefixMerged(tail, 96, personalized).firstOrNull {
                it.word.length > tail.length && it.word.startsWith(tail, ignoreCase = true) &&
                    it.word.first().isUpperCase() && it.word.all(Char::isLetter) &&
                    repo.effectiveFrequency(it, personalized) >= 150
            } ?: continue
            return typed.substring(0, start) + match.word.lowercase(Locale.GERMAN)
        }
        return null
    }

    private fun findValidSuffixes(
        wordLower: String,
        primaryRepo: DictionaryRepository,
        extraRepos: List<DictionaryRepository>,
        locale: Locale,
        usePersonalization: Boolean
    ): List<SuffixAnchor> {
        val n = wordLower.length
        val onePart = ArrayList<Triple<Int, Double, List<String>>>()
        for (start in minSegmentLength..(n - minSegmentLength)) {
            val seg = wordLower.substring(start)
            val sc = segmentScore(seg, true, primaryRepo, extraRepos, locale, usePersonalization) ?: continue
            onePart.add(Triple(start, sc, listOf(seg)))
        }

        val twoPart = ArrayList<Triple<Int, Double, List<String>>>()
        for ((s2, sc2, segs2) in onePart) {
            for ((f2, fpen2) in FUGENLAUTE) {
                val e1 = s2 - f2.length
                if (f2.isNotEmpty() && (e1 < minSegmentLength || wordLower.substring(e1, s2) != f2)) continue
                for (s1 in minSegmentLength..(e1 - minSegmentLength)) {
                    val seg1 = wordLower.substring(s1, e1)
                    if (!isValidFugenlaut(seg1, f2)) continue
                    val sc1 = segmentScore(seg1, false, primaryRepo, extraRepos, locale, usePersonalization) ?: continue
                    val label2 = if (f2.isEmpty()) segs2[0] else "$f2+${segs2[0]}"
                    twoPart.add(Triple(s1, sc1 + sc2 - fpen2 - 0.85, listOf(seg1, label2)))
                }
            }
        }

        val bestByLeft = LinkedHashMap<Pair<Int, String>, SuffixAnchor>()
        for ((start, sc, segs) in onePart + twoPart) {
            for ((fuge, fpen) in FUGENLAUTE) {
                val leftEnd = start - fuge.length
                if (leftEnd < minSegmentLength) continue
                if (fuge.isNotEmpty() && wordLower.substring(leftEnd, start) != fuge) continue
                val key = leftEnd to fuge
                val cand = SuffixAnchor(leftEnd, sc - fpen, segs, fuge, wordLower.substring(leftEnd))
                val prev = bestByLeft[key]
                if (prev == null || segs.size < prev.segments.size ||
                    (segs.size == prev.segments.size && cand.score > prev.score)
                ) bestByLeft[key] = cand
            }
        }
        return bestByLeft.values.toList()
    }

    private fun lookupSegment(
        segLower: String,
        maxDist: Int,
        maxResults: Int,
        primaryRepo: DictionaryRepository,
        locale: Locale,
        usePersonalization: Boolean
    ): List<Triple<String, Int, Int>> {
        val norm = fastGermanNormalize(segLower, locale)
        val hits = primaryRepo.symSpellLookupExtended(
            term = norm,
            maxSuggestions = maxResults * 2,
            usePersonalization = usePersonalization,
            includeSuffixIndex = (segLower.length > 7),
            maxEditDistance = maxDist
        )
        val out = ArrayList<Triple<String, Int, Int>>(maxResults)
        val seen = HashSet<String>()
        for (h in hits) {
            val resolvedList = primaryRepo.topByNormalized(h.term, limit = 3, usePersonalization = usePersonalization)
            for (resolved in resolvedList) {
                val candLow = resolved.word.lowercase(locale)
                if (!seen.add(candLow)) continue
                val realDist = damerauDistanceLimited(segLower, candLow, maxDist)
                if (realDist in 0..maxDist) {
                    val eff = primaryRepo.effectiveFrequency(resolved, usePersonalization)
                    out.add(Triple(candLow, realDist, eff))
                }
            }
        }
        out.sortWith(compareBy<Triple<String, Int, Int>> { it.second }.thenByDescending { it.third })
        return out.take(maxResults)
    }
}
